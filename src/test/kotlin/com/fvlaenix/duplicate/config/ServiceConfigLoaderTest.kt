package com.fvlaenix.duplicate.config

import duplicate.config.ComparingConfig
import duplicate.config.ConfigException
import duplicate.config.DatabaseConfig
import duplicate.config.ServerConfig
import duplicate.config.ServiceConfigLoader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServiceConfigLoaderTest {
  private val database = """
    url=jdbc:h2:mem:cfg
    driver=org.h2.Driver
    user=u
    password=secret-db-password
  """.trimIndent()
  private val comparing = "width=400\nheight=-1"
  private val s3 = """
    accessKey=secret-access-key
    secretKey=secret-secret-key
    region=eu-north-1
    bucketName=bucket
  """.trimIndent()

  private fun resources(vararg files: Pair<String, String>): ServiceConfigLoader.ResourceOpener {
    val map = files.toMap()
    return ServiceConfigLoader.ResourceOpener { name -> map[name]?.let { ByteArrayInputStream(it.toByteArray()) } }
  }

  private val allResources get() = resources(
    "/database.properties" to database,
    "/comparing.properties" to comparing,
    "/s3.properties" to s3
  )

  @Test
  fun `properties files from resources are read as before`() {
    val config = ServiceConfigLoader.load(emptyMap(), allResources)

    assertEquals("jdbc:h2:mem:cfg", config.database.url)
    assertEquals("org.h2.Driver", config.database.driver)
    assertEquals("u", config.database.user)
    assertEquals(ComparingConfig(maxWidth = 400, maxHeight = null), config.comparing)
    assertEquals("bucket", config.s3.bucketName)
    assertNull(config.s3.endpoint)
    assertFalse(config.s3.pathStyleAccess)
  }

  @Test
  fun `defaults are the same as the old hardcoded values`() {
    val config = ServiceConfigLoader.load(emptyMap(), allResources)

    assertEquals(50055, config.server.port)
    assertEquals(10, config.database.maximumPoolSize)
    assertEquals(600_000, config.database.maxLifetimeMs)
    assertEquals(180_000, config.database.keepaliveTimeMs)
    assertEquals(5_000, config.database.validationTimeoutMs)
  }

  @Test
  fun `pool lifetime settings are read from database properties`(@TempDir dir: Path) {
    val dbFile = dir.resolve("db.properties").also {
      it.writeText(database + "\nmaxLifetimeMs=120000\nkeepaliveTimeMs=60000\nvalidationTimeoutMs=2000")
    }
    val config = ServiceConfigLoader.load(mapOf(ServiceConfigLoader.DATABASE_PATH_VARIABLE to dbFile.toString()), allResources)

    assertEquals(120_000, config.database.maxLifetimeMs)
    assertEquals(60_000, config.database.keepaliveTimeMs)
    assertEquals(2_000, config.database.validationTimeoutMs)
  }

  @Test
  fun `inconsistent pool lifetime settings are rejected`() {
    fun db(maxLifetimeMs: Long = 600_000, keepaliveTimeMs: Long = 180_000, validationTimeoutMs: Long = 5_000) =
      DatabaseConfig("u", "d", "user", "pw", maxLifetimeMs = maxLifetimeMs, keepaliveTimeMs = keepaliveTimeMs, validationTimeoutMs = validationTimeoutMs)
    assertFailsWith<ConfigException> { db(keepaliveTimeMs = 600_000) }
    assertFailsWith<ConfigException> { db(maxLifetimeMs = 1_000, keepaliveTimeMs = 0) }
    assertFailsWith<ConfigException> { db(keepaliveTimeMs = 5) }
    assertFailsWith<ConfigException> { db(validationTimeoutMs = 100) }
    db(maxLifetimeMs = 0, keepaliveTimeMs = 0) // both disabled is fine
  }

  @Test
  fun `files from environment have priority over resources`(@TempDir dir: Path) {
    val dbFile = dir.resolve("db.properties").also { it.writeText(database.replace("jdbc:h2:mem:cfg", "jdbc:h2:mem:env") + "\nmaximumPoolSize=3\nconnectionTimeoutMs=1000") }
    val comparingFile = dir.resolve("comparing.properties").also { it.writeText("width=-1\nheight=300") }

    val config = ServiceConfigLoader.load(
      mapOf(
        ServiceConfigLoader.DATABASE_PATH_VARIABLE to dbFile.toString(),
        ServiceConfigLoader.COMPARING_PATH_VARIABLE to comparingFile.toString()
      ),
      allResources
    )

    assertEquals("jdbc:h2:mem:env", config.database.url)
    assertEquals(3, config.database.maximumPoolSize)
    assertEquals(1000, config.database.connectionTimeoutMs)
    assertEquals(ComparingConfig(maxWidth = null, maxHeight = 300), config.comparing)
    assertEquals("bucket", config.s3.bucketName, "s3 is still from resources")
  }

  @Test
  fun `port from environment, then from server properties, then default`(@TempDir dir: Path) {
    val serverFile = dir.resolve("server.properties").also { it.writeText("port=6000") }
    val withFile = mapOf(ServiceConfigLoader.SERVER_PATH_VARIABLE to serverFile.toString())

    assertEquals(6000, ServiceConfigLoader.load(withFile, allResources).server.port)
    assertEquals(7000, ServiceConfigLoader.load(withFile + (ServiceConfigLoader.SERVER_PORT_VARIABLE to "7000"), allResources).server.port)
    assertEquals(7001, ServiceConfigLoader.load(mapOf(ServiceConfigLoader.SERVER_PORT_VARIABLE to "7001"), allResources).server.port)
    val inResource = resources(
      "/database.properties" to database, "/comparing.properties" to comparing, "/s3.properties" to s3,
      "/server.properties" to "port=6001"
    )
    assertEquals(6001, ServiceConfigLoader.load(emptyMap(), inResource).server.port)
  }

  @Test
  fun `metrics port is 9090 by default and is set by the environment or the server properties`() {
    assertEquals(9090, ServiceConfigLoader.load(emptyMap(), allResources).server.metricsPort)
    val inResource = resources(
      "/database.properties" to database, "/comparing.properties" to comparing, "/s3.properties" to s3,
      "/server.properties" to "metricsPort=9100"
    )
    assertEquals(9100, ServiceConfigLoader.load(emptyMap(), inResource).server.metricsPort)
    assertEquals(9200, ServiceConfigLoader.load(mapOf(ServiceConfigLoader.METRICS_PORT_VARIABLE to "9200"), inResource).server.metricsPort)
    val off = ServiceConfigLoader.load(mapOf(ServiceConfigLoader.METRICS_PORT_VARIABLE to "-1"), allResources).server
    assertFalse(off.metricsEnabled)
    assertTrue(ServerConfig().metricsEnabled)
    assertFailsWith<ConfigException> { ServerConfig(metricsPort = 70000) }
    assertFailsWith<ConfigException> { ServerConfig(metricsPort = -2) }
    val e = assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(mapOf(ServiceConfigLoader.METRICS_PORT_VARIABLE to "http"), allResources)
    }
    assertTrue(e.message!!.contains(ServiceConfigLoader.METRICS_PORT_VARIABLE), e.message)
  }

  @Test
  fun `invalid port is a config error`() {
    val e = assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(mapOf(ServiceConfigLoader.SERVER_PORT_VARIABLE to "http"), allResources)
    }
    assertTrue(e.message!!.contains(ServiceConfigLoader.SERVER_PORT_VARIABLE), e.message)
    assertFailsWith<ConfigException> { ServerConfig(70000) }
  }

  @Test
  fun `missing environment file is a clear error`() {
    val e = assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(mapOf(ServiceConfigLoader.S3_PATH_VARIABLE to "/definitely/not/there.properties"), allResources)
    }
    assertTrue(e.message!!.contains(ServiceConfigLoader.S3_PATH_VARIABLE), e.message)
    assertTrue(e.message!!.contains("/definitely/not/there.properties"), e.message)
  }

  @Test
  fun `no properties anywhere is a clear error`() {
    val e = assertFailsWith<ConfigException> { ServiceConfigLoader.load(emptyMap(), resources()) }
    assertTrue(e.message!!.contains("database"), e.message)
    assertTrue(e.message!!.contains(ServiceConfigLoader.DATABASE_PATH_VARIABLE), e.message)
  }

  @Test
  fun `missing property names the key and the source`() {
    val e = assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(
        emptyMap(),
        resources("/database.properties" to database.replace("user=u\n", ""), "/comparing.properties" to comparing, "/s3.properties" to s3)
      )
    }
    assertTrue(e.message!!.contains("'user'"), e.message)
    assertTrue(e.message!!.contains("/database.properties"), e.message)
  }

  @Test
  fun `not a number is a config error`() {
    val e = assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(
        emptyMap(),
        resources("/database.properties" to database, "/comparing.properties" to "width=big\nheight=-1", "/s3.properties" to s3)
      )
    }
    assertTrue(e.message!!.contains("'width'"), e.message)
  }

  @Test
  fun `both size limits at once are rejected`() {
    assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(
        emptyMap(),
        resources("/database.properties" to database, "/comparing.properties" to "width=400\nheight=300", "/s3.properties" to s3)
      )
    }
  }

  @Test
  fun `secrets are not in error messages and not in toString`() {
    val config = ServiceConfigLoader.load(emptyMap(), allResources)
    val text = config.toString()
    listOf("secret-db-password", "secret-access-key", "secret-secret-key").forEach {
      assertFalse(text.contains(it), "$it should be hidden")
    }
    val e = assertFailsWith<ConfigException> {
      ServiceConfigLoader.load(emptyMap(), resources("/database.properties" to database + "\nmaximumPoolSize=0", "/comparing.properties" to comparing, "/s3.properties" to s3))
    }
    assertFalse(e.message!!.contains("secret-db-password"))
  }
}
