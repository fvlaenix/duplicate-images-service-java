package duplicate

import io.grpc.BindableService
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * gRPC server. [close] stops accepting new calls, waits [shutdownTimeoutSeconds] for the running ones
 * and cancels the rest. It is safe to call it several times.
 */
class DuplicateImagesServer(
  port: Int,
  service: BindableService,
  private val shutdownTimeoutSeconds: Long = DEFAULT_SHUTDOWN_TIMEOUT_SECONDS,
  interceptors: List<ServerInterceptor> = emptyList()
) : AutoCloseable {
  private val logger = Logger.getLogger(DuplicateImagesServer::class.java.name)

  private val server: Server = ServerBuilder.forPort(port)
    .addService(ServerInterceptors.intercept(service, interceptors))
    .build()

  /** The port the server listens on (the real one, when it was created with port 0). Available after [start]. */
  val port: Int get() = server.port

  fun start() {
    server.start()
    logger.log(Level.INFO, "Server started on port $port")
  }

  fun blockUntilShutdown() {
    server.awaitTermination()
  }

  override fun close() {
    if (server.isTerminated) return
    logger.log(Level.INFO, "Stopping server")
    server.shutdown()
    try {
      if (!server.awaitTermination(shutdownTimeoutSeconds, TimeUnit.SECONDS)) {
        logger.log(Level.WARNING, "Server did not stop in $shutdownTimeoutSeconds seconds, cancelling running calls")
        server.shutdownNow()
        server.awaitTermination(FORCED_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      }
    } catch (e: InterruptedException) {
      server.shutdownNow()
      Thread.currentThread().interrupt()
    }
  }

  companion object {
    const val DEFAULT_SHUTDOWN_TIMEOUT_SECONDS = 30L
    private const val FORCED_SHUTDOWN_TIMEOUT_SECONDS = 5L
  }
}
