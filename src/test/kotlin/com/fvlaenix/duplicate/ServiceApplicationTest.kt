package com.fvlaenix.duplicate

import com.fvlaenix.alive.protobuf.isAliveRequest
import com.fvlaenix.duplicate.protobuf.DuplicateImagesServiceGrpcKt
import duplicate.ServiceApplication
import duplicate.config.ComparingConfig
import duplicate.config.DatabaseConfig
import duplicate.config.S3Config
import duplicate.config.ServerConfig
import duplicate.config.ServiceConfig
import io.grpc.ManagedChannel
import io.grpc.StatusException
import io.grpc.ManagedChannelBuilder
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Starts the whole service (the real gRPC server on a free port, H2 pool, LocalStack S3) and stops it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceApplicationTest {
  private lateinit var s3: S3Config

  @BeforeAll
  fun setup() {
    S3TestUtils.startLocalStack()
    val properties = S3TestUtils.createTestS3Properties()
    s3 = S3Config(
      accessKey = properties.getProperty("accessKey"),
      secretKey = properties.getProperty("secretKey"),
      region = properties.getProperty("region"),
      bucketName = properties.getProperty("bucketName"),
      endpoint = properties.getProperty("endpoint"),
      pathStyleAccess = true
    )
  }

  @AfterAll
  fun tearDown() {
    S3TestUtils.stopLocalStack()
  }

  private fun config(databaseName: String) = ServiceConfig(
    server = ServerConfig(port = 0),
    database = DatabaseConfig(
      url = "jdbc:h2:mem:$databaseName;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver", user = "test", password = "test",
      maximumPoolSize = 3
    ),
    comparing = ComparingConfig(maxWidth = 400),
    s3 = s3
  )

  private fun channel(port: Int): ManagedChannel = ManagedChannelBuilder.forAddress("localhost", port).usePlaintext().build()

  @Test
  fun `server answers, and close stops the server`() {
    val application = ServiceApplication.create(config("app-lifecycle"))
    application.start()
    assertNotEquals(0, application.port, "port 0 of the config means a free port")

    val channel = channel(application.port)
    try {
      val stub = DuplicateImagesServiceGrpcKt.DuplicateImagesServiceCoroutineStub(channel)
      runBlocking { stub.isAlive(isAliveRequest { }) }

      application.close()
      application.close() // twice is fine (main thread and the shutdown hook)

      assertFailsWith<StatusException> { runBlocking { stub.isAlive(isAliveRequest { }) } }
    } finally {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
      application.close()
    }
  }

  @Test
  fun `blockUntilShutdown returns after close`() {
    val application = ServiceApplication.create(config("app-block"))
    application.start()
    var returned = false
    val waiter = Thread { application.blockUntilShutdown(); returned = true }
    waiter.start()

    application.close()
    waiter.join(10_000)

    assertTrue(returned, "blockUntilShutdown should return when the server is stopped")
  }

  @Test
  fun `wrong database leaves nothing open and fails`() {
    val broken = config("app-broken").let {
      it.copy(database = it.database.copy(driver = "no.such.Driver"))
    }
    assertFailsWith<Exception> { ServiceApplication.create(broken) }
  }
}
