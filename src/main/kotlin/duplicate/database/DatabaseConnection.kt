package duplicate.database

import duplicate.config.DatabaseConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory
import io.micrometer.core.instrument.MeterRegistry
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.util.logging.Logger

/**
 * Pool of database connections (HikariCP) with the Exposed [database] on top of it.
 * Tables are created lazily by the connectors, so nothing is done with the database here except opening the pool.
 * With a [meterRegistry] the pool metrics (`hikaricp_*`) are published to it.
 * Should be [close]d on shutdown.
 */
class DatabaseConnection(config: DatabaseConfig, meterRegistry: MeterRegistry? = null) : AutoCloseable {
  private val logger = Logger.getLogger(DatabaseConnection::class.java.name)

  private val dataSource = HikariDataSource(HikariConfig().apply {
    poolName = "duplicate-images-db"
    jdbcUrl = config.url
    driverClassName = config.driver
    username = config.user
    password = config.password
    maximumPoolSize = config.maximumPoolSize
    connectionTimeout = config.connectionTimeoutMs
    maxLifetime = config.maxLifetimeMs
    keepaliveTime = config.keepaliveTimeMs
    validationTimeout = minOf(config.validationTimeoutMs, config.connectionTimeoutMs) // HikariCP requires it not to exceed connectionTimeout
    if (meterRegistry != null) metricsTrackerFactory = MicrometerMetricsTrackerFactory(meterRegistry)
  })

  val database: Database = try {
    Database.connect(dataSource)
  } catch (e: Throwable) {
    dataSource.close()
    throw e
  }

  override fun close() {
    if (dataSource.isClosed) return
    logger.info("Closing database connection pool")
    TransactionManager.closeAndUnregister(database)
    dataSource.close()
  }
}
