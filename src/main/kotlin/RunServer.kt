import duplicate.ServiceApplication
import duplicate.config.ConfigException
import duplicate.config.ServiceConfig
import duplicate.config.ServiceConfigLoader
import java.util.logging.Level
import java.util.logging.LogManager
import java.util.logging.Logger
import kotlin.system.exitProcess

const val LOGGING_PATH = "/logging.properties"

class RunServer

fun main() {
  try {
    LogManager.getLogManager().readConfiguration(RunServer::class.java.getResourceAsStream(LOGGING_PATH))
  } catch (e: Exception) {
    throw IllegalStateException("Failed while trying to read logs", e)
  }
  val runServerLog = Logger.getLogger(RunServer::class.java.name)

  // the whole configuration is read here, before anything is started
  val config: ServiceConfig = try {
    ServiceConfigLoader.load()
  } catch (e: ConfigException) {
    runServerLog.log(Level.SEVERE, "Invalid configuration: ${e.message}")
    exitProcess(2)
  }

  runServerLog.log(Level.INFO, "Starting server")
  val application = ServiceApplication.create(config)
  // SIGTERM / SIGINT: stop the server, then the pools
  Runtime.getRuntime().addShutdownHook(Thread({ application.close() }, "shutdown-hook"))
  application.start()
  application.blockUntilShutdown()
  application.close()
}
