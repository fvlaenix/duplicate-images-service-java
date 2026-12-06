package duplicate

import duplicate.config.ServiceConfig
import duplicate.database.DatabaseConnection
import duplicate.image.ComparingMachine
import duplicate.metrics.GrpcMetricsInterceptor
import duplicate.metrics.JvmMetrics
import duplicate.metrics.MetricsHttpServer
import duplicate.metrics.PeriodicTask
import duplicate.metrics.ServiceMetrics
import duplicate.s3.S3Storage
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The whole service: S3, the database pool, the comparing machine and the gRPC server, built from [ServiceConfig].
 * [close] stops the server first (waiting for running calls) and then releases everything it uses,
 * in the reverse order of creation. It is idempotent, so it can be called both by the main thread and a shutdown hook.
 */
class ServiceApplication private constructor(
  private val server: DuplicateImagesServer,
  private val metricsServer: MetricsHttpServer?,
  private val groupSizes: PeriodicTask,
  /** Everything to close in the order of closing, the server is first. */
  private val resources: List<AutoCloseable>
) : AutoCloseable {
  private val closed = AtomicBoolean(false)

  /** The real port of the server. */
  val port: Int get() = server.port

  /** The real port of the `/metrics` endpoint, null when it is switched off. */
  val metricsPort: Int? get() = metricsServer?.port

  fun start() {
    metricsServer?.start()
    groupSizes.start()
    server.start()
  }

  fun blockUntilShutdown() = server.blockUntilShutdown()

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    closeAll(resources)
    LOGGER.info("Service stopped")
  }

  companion object {
    private val LOGGER = Logger.getLogger(ServiceApplication::class.java.name)

    /** Creates the service, the server is not started. Nothing stays open if creating fails. */
    fun create(config: ServiceConfig): ServiceApplication {
      // the last created is closed first
      val resources = ArrayDeque<AutoCloseable>()
      try {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT).also { resources.addFirst(AutoCloseable { it.close() }) }
        JvmMetrics(registry).also { resources.addFirst(it) }
        val metrics = ServiceMetrics(registry)
        val s3Storage = S3Storage.create(config.s3).also { resources.addFirst(it) }
        val databaseConnection = DatabaseConnection(config.database, registry).also { resources.addFirst(it) }
        val comparingMachine = ComparingMachine(databaseConnection.database, s3Storage, config.comparing, metrics)
          .also { resources.addFirst(it) }
        // the sizes of the groups: read at start and once a day, a failure is logged and does not stop the service
        val groupSizes = PeriodicTask("group-sizes") { comparingMachine.refreshGroupSizes() }
          .also { resources.addFirst(it) }
        val metricsServer = if (config.server.metricsEnabled) {
          MetricsHttpServer(config.server.metricsPort) { registry.scrape() }.also { resources.addFirst(it) }
        } else {
          LOGGER.info("Metrics endpoint is disabled")
          null
        }
        val server = DuplicateImagesServer(
          config.server.port, DuplicateImagesService(comparingMachine),
          interceptors = listOf(GrpcMetricsInterceptor(registry))
        ).also { resources.addFirst(it) }
        return ServiceApplication(server, metricsServer, groupSizes, resources.toList())
      } catch (e: Throwable) {
        closeAll(resources)
        throw e
      }
    }

    private fun closeAll(resources: List<AutoCloseable>) {
      resources.forEach {
        try {
          it.close()
        } catch (e: Exception) {
          LOGGER.log(Level.WARNING, "Can't close ${it::class.simpleName}", e)
        }
      }
    }
  }
}
