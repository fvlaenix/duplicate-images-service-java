package duplicate

import duplicate.config.ServiceConfig
import duplicate.database.DatabaseConnection
import duplicate.image.ComparingMachine
import duplicate.s3.S3Storage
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
  /** Everything to close in the order of closing, the server is first. */
  private val resources: List<AutoCloseable>
) : AutoCloseable {
  private val closed = AtomicBoolean(false)

  /** The real port of the server. */
  val port: Int get() = server.port

  fun start() = server.start()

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
        val s3Storage = S3Storage.create(config.s3).also { resources.addFirst(it) }
        val databaseConnection = DatabaseConnection(config.database).also { resources.addFirst(it) }
        val comparingMachine = ComparingMachine(databaseConnection.database, s3Storage, config.comparing)
          .also { resources.addFirst(it) }
        val server = DuplicateImagesServer(config.server.port, DuplicateImagesService(comparingMachine))
          .also { resources.addFirst(it) }
        return ServiceApplication(server, resources.toList())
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
