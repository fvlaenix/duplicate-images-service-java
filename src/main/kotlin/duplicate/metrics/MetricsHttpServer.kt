package duplicate.metrics

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * The `/metrics` endpoint for Prometheus on its own port (not the gRPC one), on the JDK's built-in HTTP server.
 * [scrape] returns the metrics in the Prometheus text format. Only `GET`/`HEAD` of `/metrics` are served.
 */
class MetricsHttpServer(port: Int, private val scrape: () -> String) : AutoCloseable {
  private val logger = Logger.getLogger(MetricsHttpServer::class.java.name)

  private val threadNumber = AtomicInteger()
  private val executor = Executors.newFixedThreadPool(2) { task ->
    Thread(task, "metrics-http-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
  }

  private val server: HttpServer = HttpServer.create(InetSocketAddress(port), 0).apply {
    createContext(PATH) { exchange -> handle(exchange) }
    executor = this@MetricsHttpServer.executor
  }

  /** The real port (when it was created with port 0). */
  val port: Int get() = server.address.port

  fun start() {
    server.start()
    logger.log(Level.INFO, "Metrics endpoint started on port $port, path $PATH")
  }

  private fun handle(exchange: HttpExchange) {
    try {
      try {
        val method = exchange.requestMethod
        if (exchange.requestURI.path != PATH) {
          exchange.sendResponseHeaders(404, -1)
        } else if (method != "GET" && method != "HEAD") {
          exchange.responseHeaders.add("Allow", "GET, HEAD")
          exchange.sendResponseHeaders(405, -1)
        } else {
          val body = scrape().toByteArray(Charsets.UTF_8)
          exchange.responseHeaders.add("Content-Type", CONTENT_TYPE)
          if (method == "HEAD") {
            exchange.sendResponseHeaders(200, -1)
          } else {
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
          }
        }
      } catch (e: Exception) {
        logger.log(Level.WARNING, "Can't serve $PATH", e)
        try {
          exchange.sendResponseHeaders(500, -1)
        } catch (ignored: Exception) {
          // the response was already started or the client is gone
        }
      }
    } finally {
      exchange.close() // HttpExchange is not AutoCloseable before JDK 18
    }
  }

  override fun close() {
    server.stop(1)
    executor.shutdown()
    executor.awaitTermination(2, TimeUnit.SECONDS)
  }

  companion object {
    const val PATH = "/metrics"
    const val CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8"
  }
}
