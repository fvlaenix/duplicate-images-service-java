package duplicate.config

import java.util.Properties

/** Thrown for any problem with the service configuration. The message never contains secret values. */
class ConfigException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * gRPC server settings. [metricsPort] is the port of the HTTP `/metrics` endpoint for Prometheus,
 * [METRICS_DISABLED] (-1) switches the endpoint off; 0 means a free port (tests).
 */
data class ServerConfig(val port: Int = DEFAULT_PORT, val metricsPort: Int = DEFAULT_METRICS_PORT) {
  init {
    if (port !in 0..65535) throw ConfigException("Server port should be in 0..65535, got $port")
    if (metricsPort !in METRICS_DISABLED..65535) {
      throw ConfigException("Metrics port should be in 0..65535 or $METRICS_DISABLED to disable, got $metricsPort")
    }
  }

  val metricsEnabled: Boolean get() = metricsPort != METRICS_DISABLED

  companion object {
    const val DEFAULT_PORT = 50055
    const val DEFAULT_METRICS_PORT = 9090
    const val METRICS_DISABLED = -1
  }
}

/** Database connection and connection pool settings. */
data class DatabaseConfig(
  val url: String,
  val driver: String,
  val user: String,
  val password: String,
  val maximumPoolSize: Int = DEFAULT_MAXIMUM_POOL_SIZE,
  val connectionTimeoutMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
  val maxLifetimeMs: Long = DEFAULT_MAX_LIFETIME_MS,
  val keepaliveTimeMs: Long = DEFAULT_KEEPALIVE_TIME_MS,
  val validationTimeoutMs: Long = DEFAULT_VALIDATION_TIMEOUT_MS
) {
  init {
    if (maximumPoolSize < 1) throw ConfigException("Database maximumPoolSize should be positive, got $maximumPoolSize")
    if (connectionTimeoutMs < 250) throw ConfigException("Database connectionTimeoutMs should be at least 250, got $connectionTimeoutMs")
    // 0 means "no limit" for maxLifetime and "no keepalive" for keepaliveTime; the lower bounds are HikariCP's own
    if (maxLifetimeMs != 0L && maxLifetimeMs < 30_000) throw ConfigException("Database maxLifetimeMs should be 0 or at least 30000, got $maxLifetimeMs")
    if (keepaliveTimeMs != 0L && keepaliveTimeMs < 10_000) throw ConfigException("Database keepaliveTimeMs should be 0 or at least 10000, got $keepaliveTimeMs")
    if (maxLifetimeMs != 0L && keepaliveTimeMs >= maxLifetimeMs) {
      throw ConfigException("Database keepaliveTimeMs ($keepaliveTimeMs) should be less than maxLifetimeMs ($maxLifetimeMs)")
    }
    if (validationTimeoutMs < 250) throw ConfigException("Database validationTimeoutMs should be at least 250, got $validationTimeoutMs")
  }

  override fun toString(): String = "DatabaseConfig(url=$url, driver=$driver, user=$user, password=***, " +
    "maximumPoolSize=$maximumPoolSize, connectionTimeoutMs=$connectionTimeoutMs, maxLifetimeMs=$maxLifetimeMs, keepaliveTimeMs=$keepaliveTimeMs, " +
    "validationTimeoutMs=$validationTimeoutMs)"

  companion object {
    const val DEFAULT_MAXIMUM_POOL_SIZE = 10
    const val DEFAULT_CONNECTION_TIMEOUT_MS = 30_000L

    /** Connections are recycled every 10 minutes, well before an idle TCP connection can be dropped by the network. */
    const val DEFAULT_MAX_LIFETIME_MS = 600_000L

    /** An idle connection is pinged every 3 minutes, so the network never sees it idle for long. */
    const val DEFAULT_KEEPALIVE_TIME_MS = 180_000L
    const val DEFAULT_VALIDATION_TIMEOUT_MS = 5_000L

    fun fromProperties(properties: Properties, source: String) = DatabaseConfig(
      url = properties.required("url", source),
      driver = properties.required("driver", source),
      user = properties.required("user", source),
      password = properties.required("password", source),
      maximumPoolSize = properties.optionalInt("maximumPoolSize", source) ?: DEFAULT_MAXIMUM_POOL_SIZE,
      connectionTimeoutMs = properties.optionalLong("connectionTimeoutMs", source) ?: DEFAULT_CONNECTION_TIMEOUT_MS,
      maxLifetimeMs = properties.optionalLong("maxLifetimeMs", source) ?: DEFAULT_MAX_LIFETIME_MS,
      keepaliveTimeMs = properties.optionalLong("keepaliveTimeMs", source) ?: DEFAULT_KEEPALIVE_TIME_MS,
      validationTimeoutMs = properties.optionalLong("validationTimeoutMs", source) ?: DEFAULT_VALIDATION_TIMEOUT_MS
    )
  }
}

/**
 * Max size of the images used for comparing: bigger images are scaled down. Not positive value (the old `-1` of
 * comparing.properties) or absence means "no limit" for this dimension. Only one of the limits can be set.
 */
data class ComparingConfig(val maxWidth: Int? = null, val maxHeight: Int? = null) {
  init {
    if (maxWidth != null && maxHeight != null) {
      throw ConfigException("Only one of width and height limits can be set at the same time")
    }
  }

  companion object {
    fun fromProperties(properties: Properties, source: String): ComparingConfig {
      val width = properties.requiredInt("width", source)
      val height = properties.requiredInt("height", source)
      return ComparingConfig(
        maxWidth = width.takeIf { it > 0 },
        maxHeight = height.takeIf { it > 0 }
      )
    }
  }
}

/** S3 storage settings. [endpoint] is for S3 compatible storages (LocalStack, MinIO). */
data class S3Config(
  val accessKey: String,
  val secretKey: String,
  val region: String,
  val bucketName: String,
  val endpoint: String? = null,
  val pathStyleAccess: Boolean = false
) {
  override fun toString(): String = "S3Config(accessKey=***, secretKey=***, region=$region, bucketName=$bucketName, " +
    "endpoint=$endpoint, pathStyleAccess=$pathStyleAccess)"

  companion object {
    fun fromProperties(properties: Properties, source: String) = S3Config(
      accessKey = properties.required("accessKey", source),
      secretKey = properties.required("secretKey", source),
      region = properties.required("region", source),
      bucketName = properties.required("bucketName", source),
      endpoint = properties.getProperty("endpoint")?.trim()?.takeIf { it.isNotEmpty() },
      pathStyleAccess = properties.getProperty("pathStyleAccess")?.trim()?.toBoolean() ?: false
    )
  }
}

/** The whole configuration of the service. It is read once in `main` by [ServiceConfigLoader]. */
data class ServiceConfig(
  val server: ServerConfig,
  val database: DatabaseConfig,
  val comparing: ComparingConfig,
  val s3: S3Config
)

internal fun Properties.required(key: String, source: String): String =
  getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }
    ?: throw ConfigException("Property '$key' should exist in $source")

internal fun Properties.requiredInt(key: String, source: String): Int =
  required(key, source).let {
    it.toIntOrNull() ?: throw ConfigException("Property '$key' in $source should be an integer, got '$it'")
  }

internal fun Properties.optionalInt(key: String, source: String): Int? =
  getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }?.let {
    it.toIntOrNull() ?: throw ConfigException("Property '$key' in $source should be an integer, got '$it'")
  }

internal fun Properties.optionalLong(key: String, source: String): Long? =
  getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }?.let {
    it.toLongOrNull() ?: throw ConfigException("Property '$key' in $source should be a number, got '$it'")
  }
