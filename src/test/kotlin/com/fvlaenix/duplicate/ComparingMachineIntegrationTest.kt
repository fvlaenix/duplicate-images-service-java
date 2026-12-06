package com.fvlaenix.duplicate

import com.fvlaenix.duplicate.protobuf.addImageRequest
import com.fvlaenix.duplicate.protobuf.checkImageRequest
import com.fvlaenix.duplicate.protobuf.deleteImageRequest
import com.fvlaenix.image.protobuf.image
import com.google.protobuf.kotlin.toByteString
import duplicate.database.ImageConnector
import duplicate.database.ImageHashConnector
import duplicate.image.ComparingMachine
import duplicate.image.ComparingPictures
import duplicate.s3.S3Storage
import duplicate.utils.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.Database
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.awt.Color
import java.awt.image.BufferedImage
import java.util.*
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ComparingMachineIntegrationTest {
  private val logger = Logger.getLogger(ComparingMachineIntegrationTest::class.java.name)
  private lateinit var database: Database
  private lateinit var comparingMachine: ComparingMachine

  @BeforeAll
  fun setup() {
    logger.info("Setting up test environment")

    // Set up LocalStack for S3
    S3TestUtils.startLocalStack()
    val testProperties = S3TestUtils.createTestS3Properties()

    // Configure S3Storage to use test environment
    S3Storage.setTestingMode(testProperties)

    // Set up database (using in-memory H2 database for tests)
    val properties = Properties().apply {
      load(Context::class.java.getResourceAsStream("/database/testDatabase.properties")!!)
    }

    database = Database.connect(
      url = properties.getProperty("url")!!,
      driver = properties.getProperty("driver")!!,
      user = properties.getProperty("user")!!,
      password = properties.getProperty("password")!!
    )

    // Create comparing machine
    comparingMachine = ComparingMachine(database, S3Storage.getInstance())

    logger.info("Test setup complete")
  }

  @AfterAll
  fun tearDown() {
    logger.info("Tearing down test environment")

    comparingMachine.close()

    // Reset S3Storage testing mode
    S3Storage.resetTestingMode()

    // Stop the LocalStack container
    S3TestUtils.stopLocalStack()

    logger.info("Test teardown complete")
  }

  /**
   * Helper function to create a simple test image with varying color
   */
  private fun createTestImage(color: Color): BufferedImage {
    val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    g.color = color
    g.fillRect(0, 0, 100, 100)
    g.dispose()
    return image
  }

  @Test
  fun `test add and retrieve image`() {
    // Create test image (red)
    val image1 = createTestImage(Color.RED)

    // Add image
    val addResponse = comparingMachine.addImageWithCheck(addImageRequest {
      group = "testGroup"
      messageId = "test1"
      numberInMessage = 1
      additionalInfo = "Test image 1"
      image = image {
        fileName = "test1.png"
        content = ImageUtils.getByteArray(image1, "png").toByteString()
      }
      timestamp = System.currentTimeMillis() / 1000
    })

    // Check response
    assertTrue(addResponse.hasResponseOk(), "Should have successful response")
    assertTrue(addResponse.responseOk.isAdded, "Image should be added")
    assertEquals(0, addResponse.responseOk.imageInfo.imagesCount, "Should have no similar images")

    // Now check if exists
    val existsResponse = comparingMachine.existsImage(com.fvlaenix.duplicate.protobuf.existsImageRequest {
      group = "testGroup"
      messageId = "test1"
      numberInMessage = 1
    })

    assertTrue(existsResponse.isExists, "Image should exist after adding")
  }

  @Test
  fun `test duplicate detection`() {
    // Create similar images (both blue)
    val image1 = createTestImage(Color.BLUE)
    val image2 = createTestImage(Color.BLUE)

    // Set test tolerance to ensure they match
    ComparingPictures.TEST_TOLERANCE = 10

    // Add first image
    comparingMachine.addImageWithCheck(addImageRequest {
      group = "testDupes"
      messageId = "dupe1"
      numberInMessage = 1
      additionalInfo = "Duplicate test 1"
      image = image {
        fileName = "dupe1.png"
        content = ImageUtils.getByteArray(image1, "png").toByteString()
      }
      timestamp = System.currentTimeMillis() / 1000
    })

    // Check second image for duplicates
    val checkResponse = comparingMachine.checkImage(checkImageRequest {
      group = "testDupes"
      image = image {
        fileName = "dupe2.png"
        content = ImageUtils.getByteArray(image2, "png").toByteString()
      }
      timestamp = System.currentTimeMillis() / 1000 + 10  // Later timestamp
    })

    // We should find the first image as a duplicate
    assertEquals(1, checkResponse.imageInfo.imagesCount, "Should find one duplicate")
    assertEquals("dupe1", checkResponse.imageInfo.imagesList[0].messageId, "Duplicate should be first image")
  }

  @Test
  fun `test add and delete image`() {
    // Create test image (green)
    val image = createTestImage(Color.GREEN)

    // Add image
    comparingMachine.addImageWithCheck(addImageRequest {
      group = "deleteTest"
      messageId = "toDelete"
      numberInMessage = 1
      additionalInfo = "To be deleted"
      this.image = image {
        fileName = "delete.png"
        content = ImageUtils.getByteArray(image, "png").toByteString()
      }
      timestamp = System.currentTimeMillis() / 1000
    })

    // Verify it exists
    val existsBeforeDelete = comparingMachine.existsImage(com.fvlaenix.duplicate.protobuf.existsImageRequest {
      group = "deleteTest"
      messageId = "toDelete"
      numberInMessage = 1
    })

    assertTrue(existsBeforeDelete.isExists, "Image should exist before deletion")

    // Delete the image
    val deleteResponse = comparingMachine.deleteImage(deleteImageRequest {
      messageId = "toDelete"
      numberInMessage = 1
    })

    assertTrue(deleteResponse.isDeleted, "Delete operation should succeed")

    // Verify it no longer exists
    val existsAfterDelete = comparingMachine.existsImage(com.fvlaenix.duplicate.protobuf.existsImageRequest {
      group = "deleteTest"
      messageId = "toDelete"
      numberInMessage = 1
    })

    assertFalse(existsAfterDelete.isExists, "Image should not exist after deletion")
  }

  private fun addRequest(group: String, messageId: String, color: Color, timestamp: Long, fileName: String = "$messageId.png") =
    addImageRequest {
      this.group = group
      this.messageId = messageId
      numberInMessage = 1
      additionalInfo = "info $messageId"
      image = image {
        this.fileName = fileName
        content = ImageUtils.getByteArray(createTestImage(color), "png").toByteString()
      }
      this.timestamp = timestamp
    }

  @Test
  fun `s3 upload failure leaves no database record and returns error`() {
    // Storage whose bucket is removed after creation: every upload fails
    val brokenProperties = S3TestUtils.createTestS3Properties().apply { setProperty("bucketName", "broken-bucket") }
    val brokenStorage = S3Storage.createWithProperties(brokenProperties)
    S3TestUtils.getTestS3Client().deleteBucket("broken-bucket")
    val machine = ComparingMachine(database, brokenStorage)

    val response = machine.addImageWithCheck(addRequest("s3FailGroup", "s3fail1", Color.CYAN, 1_000_000))

    assertTrue(response.hasError(), "Upload failure should be returned to the client as error")
    assertFalse(response.hasResponseOk())
    assertNull(ImageConnector(database).getMetadataByMessage("s3fail1", 1), "No metadata without file in S3")
    val existsResponse = machine.existsImage(com.fvlaenix.duplicate.protobuf.existsImageRequest {
      group = "s3FailGroup"
      messageId = "s3fail1"
      numberInMessage = 1
    })
    assertFalse(existsResponse.isExists, "Image should not exist after failed upload")
    machine.close()
    brokenStorage.close()
  }

  @Test
  fun `database failure after upload rolls back and removes uploaded file`() {
    val storage = S3Storage.getInstance()
    // fileName does not take part in S3 key (only extension does), but it is too long for the database column
    val longFileName = "a".repeat(300) + ".png"
    val request = addRequest("dbFailGroup", "dbfail1", Color.MAGENTA, 1_000_000, longFileName)
    val s3Key = storage.generateS3Key("dbFailGroup", "dbfail1", 1, longFileName, 1_000_000)

    assertFailsWith<Exception> { comparingMachine.addImageWithCheck(request) }

    assertFalse(storage.isObjectExists(s3Key), "Uploaded file should be removed when database write fails")
    assertNull(ImageConnector(database).getMetadataByMessage("dbfail1", 1), "Metadata should be rolled back")
    assertEquals(0, ImageHashConnector(database).imageCheck("dbFailGroup", 2_000_000, createTestImage(Color.MAGENTA)).size,
      "Hash should be rolled back")
  }

  @Test
  fun `parallel adds of duplicates see each other`() {
    ComparingPictures.TEST_TOLERANCE = 10
    val imageConnector = ImageConnector(database)
    var foundRelations = 0

    repeat(5) { round ->
      val group = "parallelGroup$round"
      val count = 12
      val baseTimestamp = 1_000_000L
      fun messageId(i: Int) = "par$round-$i"

      val responses = runBlocking {
        (0 until count).map { i ->
          async(Dispatchers.Default) {
            comparingMachine.addImageWithCheckSuspend(addRequest(group, messageId(i), Color.ORANGE, baseTimestamp + i))
          }
        }.awaitAll()
      }
      assertTrue(responses.all { it.hasResponseOk() }, "All adds should succeed")

      // Database ids are assigned in commit order. Every image must find every image that was committed before it
      // and is older by timestamp. Without the group lock a parallel transaction does not see the other one.
      val ids = (0 until count).map { imageConnector.getId(messageId(it), 1)!! }
      responses.forEachIndexed { i, response ->
        val expected = (0 until count).filter { j -> ids[j] < ids[i] && j < i }.map { messageId(it) }.toSet()
        val actual = response.responseOk.imageInfo.imagesList.map { it.messageId }.toSet()
        assertEquals(expected, actual, "Image ${messageId(i)} should find all earlier committed duplicates")
        foundRelations += actual.size
      }
    }
    assertTrue(foundRelations > 0, "At least some duplicates should be found")
  }

  @Test
  fun `many candidates are loaded and compared in parallel`() {
    ComparingPictures.TEST_TOLERANCE = 10
    val group = "manyCandidates"
    val count = 40 // more than the S3 download parallelism limit
    repeat(count) { i ->
      comparingMachine.addImageWithCheck(addRequest(group, "many$i", Color.PINK, 1_000_000L + i))
    }

    val response = comparingMachine.checkImage(checkImageRequest {
      this.group = group
      image = image {
        fileName = "query.png"
        content = ImageUtils.getByteArray(createTestImage(Color.PINK), "png").toByteString()
      }
      timestamp = 2_000_000L
    })

    assertEquals(count, response.imageInfo.imagesCount, "All candidates should be found")
    assertEquals((0 until count).map { "many$it" }.toSet(), response.imageInfo.imagesList.map { it.messageId }.toSet())
  }

  @Test
  fun `candidate without file in s3 is skipped`() {
    ComparingPictures.TEST_TOLERANCE = 10
    val group = "danglingCandidate"
    val storage = S3Storage.getInstance()
    comparingMachine.addImageWithCheck(addRequest(group, "dangling1", Color.YELLOW, 1_000_000L))
    comparingMachine.addImageWithCheck(addRequest(group, "dangling2", Color.YELLOW, 1_000_001L))
    // Emulates a record left by the old write order: metadata and hash without file
    storage.deleteImage(storage.generateS3Key(group, "dangling1", 1, "dangling1.png", 1_000_000L))

    val response = comparingMachine.checkImage(checkImageRequest {
      this.group = group
      image = image {
        fileName = "query.png"
        content = ImageUtils.getByteArray(createTestImage(Color.YELLOW), "png").toByteString()
      }
      timestamp = 2_000_000L
    })

    assertEquals(listOf("dangling2"), response.imageInfo.imagesList.map { it.messageId })
  }
}