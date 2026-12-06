package com.fvlaenix.duplicate

import duplicate.config.DatabaseConfig
import duplicate.database.DatabaseConnection
import duplicate.database.ImageConnector
import duplicate.database.ImageTable
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DatabaseConnectionTest {
  private fun config(name: String, maximumPoolSize: Int = 2, connectionTimeoutMs: Long = 30_000) = DatabaseConfig(
    url = "jdbc:h2:mem:$name;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver", user = "test", password = "test",
    maximumPoolSize = maximumPoolSize, connectionTimeoutMs = connectionTimeoutMs
  )

  @Test
  fun `connectors work through the pool`() {
    DatabaseConnection(config("pool-works")).use { connection ->
      val connector = ImageConnector(connection.database)
      val id = connector.new("group", "message", 1, "info", "file.png")
      assertEquals(id, connector.getId("message", 1))
      transaction(connection.database) { SchemaUtils.drop(ImageTable) }
    }
  }

  @Test
  fun `connections are reused and limited by pool size`() {
    DatabaseConnection(config("pool-limit", maximumPoolSize = 1, connectionTimeoutMs = 500)).use { connection ->
      val database = connection.database
      val holding = CountDownLatch(1)
      val release = CountDownLatch(1)
      val executor = Executors.newSingleThreadExecutor()
      try {
        // the only connection of the pool is busy
        executor.submit {
          transaction(database) {
            exec("SELECT 1") // Exposed takes the connection from the pool on the first statement
            holding.countDown()
            release.await(10, TimeUnit.SECONDS)
          }
        }
        assertTrue(holding.await(5, TimeUnit.SECONDS))

        // the second transaction can't get the connection and fails by the pool timeout instead of opening a new one
        assertFailsWith<Exception> { transaction(database) { exec("SELECT 1") } }
        release.countDown()
      } finally {
        release.countDown()
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
      }
      // the connection is back to the pool, many transactions one after another use it
      repeat(20) { transaction(database) { exec("SELECT 1") } }
    }
  }

  @Test
  fun `close closes the pool`() {
    val connection = DatabaseConnection(config("pool-close"))
    val database = connection.database
    transaction(database) { exec("SELECT 1") }

    connection.close()
    connection.close() // twice is fine

    assertFailsWith<Exception> { transaction(database) { exec("SELECT 1") } }
    assertNotNull(connection)
  }
}
