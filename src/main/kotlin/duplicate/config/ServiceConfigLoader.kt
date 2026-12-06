package duplicate.config

import java.io.IOException
import java.io.InputStream
import java.util.Properties
import java.util.logging.Logger
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.inputStream

/**
 * Reads [ServiceConfig]. Every part is searched the same way as before:
 *  1. the file whose path is in the environment variable (it should exist, otherwise it is an error);
 *  2. the classpath resource (the file inside the jar / `src/main/resources`).
 *
 * | part     | environment variable          | resource             | required |
 * |----------|-------------------------------|----------------------|----------|
 * | database | `PATH_TO_DATABASE_PROPERTIES` | `/database.properties` | yes      |
 * | comparing| `PATH_TO_COMPARING_PROPERTIES`| `/comparing.properties`| yes      |
 * | s3       | `PATH_TO_S3_PROPERTIES`       | `/s3.properties`       | yes      |
 * | server   | `PATH_TO_SERVER_PROPERTIES`   | `/server.properties`   | no       |
 *
 * The server port is `SERVER_PORT` environment variable, then `port` of the server properties, then 50055.
 * The port of the metrics endpoint is `METRICS_PORT`, then `metricsPort`, then 9090 (-1 switches it off).
 */
object ServiceConfigLoader {
  private val LOGGER = Logger.getLogger(ServiceConfigLoader::class.java.name)

  const val DATABASE_PATH_VARIABLE = "PATH_TO_DATABASE_PROPERTIES"
  const val COMPARING_PATH_VARIABLE = "PATH_TO_COMPARING_PROPERTIES"
  const val S3_PATH_VARIABLE = "PATH_TO_S3_PROPERTIES"
  const val SERVER_PATH_VARIABLE = "PATH_TO_SERVER_PROPERTIES"
  const val SERVER_PORT_VARIABLE = "SERVER_PORT"
  const val METRICS_PORT_VARIABLE = "METRICS_PORT"

  /** Opens classpath resource by its absolute name (`/database.properties`) or returns null. */
  fun interface ResourceOpener {
    fun open(name: String): InputStream?
  }

  private val CLASSPATH_RESOURCES = ResourceOpener { ServiceConfigLoader::class.java.getResourceAsStream(it) }

  fun load(
    env: Map<String, String> = System.getenv(),
    resources: ResourceOpener = CLASSPATH_RESOURCES
  ): ServiceConfig {
    val database = loadProperties("database", DATABASE_PATH_VARIABLE, "/database.properties", true, env, resources)
    val comparing = loadProperties("comparing", COMPARING_PATH_VARIABLE, "/comparing.properties", true, env, resources)
    val s3 = loadProperties("s3", S3_PATH_VARIABLE, "/s3.properties", true, env, resources)
    val server = loadProperties("server", SERVER_PATH_VARIABLE, "/server.properties", false, env, resources)

    return ServiceConfig(
      server = loadServerConfig(server, env),
      database = DatabaseConfig.fromProperties(database!!.properties, database.source),
      comparing = ComparingConfig.fromProperties(comparing!!.properties, comparing.source),
      s3 = S3Config.fromProperties(s3!!.properties, s3.source)
    )
  }

  private fun loadServerConfig(server: Loaded?, env: Map<String, String>): ServerConfig {
    val fromEnv = env[SERVER_PORT_VARIABLE]?.trim()?.takeIf { it.isNotEmpty() }?.let {
      it.toIntOrNull() ?: throw ConfigException("Environment variable $SERVER_PORT_VARIABLE should be an integer, got '$it'")
    }
    val port = fromEnv ?: server?.properties?.optionalInt("port", server.source) ?: ServerConfig.DEFAULT_PORT
    val metricsFromEnv = env[METRICS_PORT_VARIABLE]?.trim()?.takeIf { it.isNotEmpty() }?.let {
      it.toIntOrNull() ?: throw ConfigException("Environment variable $METRICS_PORT_VARIABLE should be an integer, got '$it'")
    }
    val metricsPort = metricsFromEnv ?: server?.properties?.optionalInt("metricsPort", server.source)
      ?: ServerConfig.DEFAULT_METRICS_PORT
    return ServerConfig(port, metricsPort)
  }

  private class Loaded(val properties: Properties, val source: String)

  private fun loadProperties(
    name: String,
    variable: String,
    resource: String,
    required: Boolean,
    env: Map<String, String>,
    resources: ResourceOpener
  ): Loaded? {
    val envPath = env[variable]?.trim()?.takeIf { it.isNotEmpty() }
    if (envPath != null) {
      val path = Path(envPath)
      if (!path.exists()) throw ConfigException("File from environment variable $variable does not exist: $path")
      val properties = try {
        Properties().apply { path.inputStream().use { load(it) } }
      } catch (e: IOException) {
        throw ConfigException("Can't read $name properties from $variable=$path: ${e.message}", e)
      }
      LOGGER.info("Using $name properties from $variable")
      return Loaded(properties, "$name properties ($variable=$path)")
    }
    val stream = resources.open(resource)
    if (stream != null) {
      val properties = try {
        Properties().apply { stream.use { load(it) } }
      } catch (e: IOException) {
        throw ConfigException("Can't read $name properties from resource $resource: ${e.message}", e)
      }
      LOGGER.info("Using $name properties from resource $resource")
      return Loaded(properties, "$name properties (resource $resource)")
    }
    if (required) {
      throw ConfigException("No $name properties: set environment variable $variable to a file or put $resource into the classpath")
    }
    return null
  }
}
