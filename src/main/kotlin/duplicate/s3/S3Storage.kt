package duplicate.s3

import com.amazonaws.auth.AWSStaticCredentialsProvider
import com.amazonaws.auth.BasicAWSCredentials
import com.amazonaws.client.builder.AwsClientBuilder
import com.amazonaws.services.s3.AmazonS3
import com.amazonaws.services.s3.AmazonS3ClientBuilder
import com.amazonaws.services.s3.model.ObjectMetadata
import com.amazonaws.services.s3.model.S3Object
import duplicate.config.S3Config
import duplicate.utils.ImageUtils
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.logging.Level
import java.util.logging.Logger
import javax.imageio.ImageIO

/**
 * Class for managing image storage in S3
 */
class S3Storage private constructor(s3Config: S3Config) : AutoCloseable {
  private val logger = Logger.getLogger(S3Storage::class.java.name)

  private val s3Client: AmazonS3
  private val bucketName: String

  init {
    bucketName = s3Config.bucketName
    val accessKey = s3Config.accessKey
    val secretKey = s3Config.secretKey
    val region = s3Config.region

    // Check if custom endpoint is specified (for testing)
    val endpoint = s3Config.endpoint
    val pathStyleAccess = s3Config.pathStyleAccess

    // Create S3 client
    s3Client = if (endpoint != null) {
      // Custom endpoint configuration (for LocalStack)
      logger.info("Using custom S3 endpoint: $endpoint")
      AmazonS3ClientBuilder.standard()
        .withEndpointConfiguration(AwsClientBuilder.EndpointConfiguration(endpoint, region))
        .withCredentials(AWSStaticCredentialsProvider(BasicAWSCredentials(accessKey, secretKey)))
        .withPathStyleAccessEnabled(pathStyleAccess)
        .build()
    } else {
      // Standard AWS endpoint
      AmazonS3ClientBuilder.standard()
        .withRegion(region)
        .withCredentials(AWSStaticCredentialsProvider(BasicAWSCredentials(accessKey, secretKey)))
        .build()
    }

    logger.info("S3 storage initialized, region: $region, bucket: $bucketName")

    // Ensure bucket exists if using custom endpoint
    if (endpoint != null && !s3Client.doesBucketExistV2(bucketName)) {
      logger.info("Creating bucket: $bucketName")
      s3Client.createBucket(bucketName)
    }
  }

  /**
   * Converts timestamp to date string in yyyy-MM-dd format using UTC timezone
   */
  fun timestampToDateString(timestamp: Long): String {
    // Convert seconds to milliseconds
    val timestampMs = timestamp * 1000
    val instant = Instant.ofEpochMilli(timestampMs)
    val localDate = instant.atZone(ZoneId.of("UTC")).toLocalDate()
    return localDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
  }

  /**
   * Gets extension from filename
   */
  fun getExtension(fileName: String): String {
    return fileName.substringAfterLast('.', "jpg")
  }

  /**
   * Generate S3 key for an image
   */
  fun generateS3Key(group: String, messageId: String, numberInMessage: Int, fileName: String, timestamp: Long): String {
    val extension = getExtension(fileName)
    val date = timestampToDateString(timestamp)
    return "${group}/$date/${messageId}/${numberInMessage}.$extension"
  }

  /**
   * Checks if object exists in S3
   */
  fun isObjectExists(s3Key: String): Boolean {
    return try {
      s3Client.doesObjectExist(bucketName, s3Key)
    } catch (e: Exception) {
      logger.log(Level.WARNING, "Error checking if object $s3Key exists in S3", e)
      false
    }
  }

  /**
   * Gets image from S3 with caching
   */
  fun getImage(s3Key: String): BufferedImage? {
    try {
      val s3Object: S3Object = s3Client.getObject(bucketName, s3Key)
      s3Object.use { obj ->
        obj.objectContent.use { content ->
          return ImageIO.read(content)
        }
      }
    } catch (e: Exception) {
      logger.log(Level.SEVERE, "Error getting image from S3: $s3Key", e)
      return null
    }
  }

  /**
   * Uploads image to S3
   */
  fun uploadImage(s3Key: String, image: BufferedImage, extension: String): Boolean {
    try {
      val byteArray = ImageUtils.getByteArray(image, extension)
      val inputStream = ByteArrayInputStream(byteArray)
      val metadata = ObjectMetadata()
      metadata.contentLength = byteArray.size.toLong()
      metadata.contentType = "image/$extension"

      s3Client.putObject(bucketName, s3Key, inputStream, metadata)

      return true
    } catch (e: Exception) {
      logger.log(Level.SEVERE, "Error uploading image to S3: $s3Key", e)
      return false
    }
  }

  /**
   * Deletes image from S3
   */
  fun deleteImage(s3Key: String): Boolean {
    return try {
      s3Client.deleteObject(bucketName, s3Key)

      true
    } catch (e: Exception) {
      logger.log(Level.SEVERE, "Error deleting image from S3: $s3Key", e)
      false
    }
  }

  /**
   * Get S3 client - exposed for testing purposes
   */
  fun getS3Client(): AmazonS3 {
    return s3Client
  }

  /**
   * Get bucket name
   */
  fun getBucketName(): String {
    return bucketName
  }

  /** Releases the connections of the S3 client. */
  override fun close() {
    s3Client.shutdown()
  }

  companion object {
    /** Creates the storage from the configuration read in `main`. The caller owns it and should [close] it. */
    fun create(config: S3Config): S3Storage = S3Storage(config)

    // The instance below is used by tests only, in production the storage is created from ServiceConfig
    private var instance: S3Storage? = null
    private var testProperties: Properties? = null

    /**
     * Set testing mode with custom properties
     * This should be called before getInstance() in test setup
     */
    @Synchronized
    fun setTestingMode(properties: Properties) {
      testProperties = properties
      // Reset instance to ensure it's recreated with test properties
      instance?.close()
      instance = null
    }

    /**
     * Reset testing mode
     * This should be called in test teardown
     */
    @Synchronized
    fun resetTestingMode() {
      testProperties = null
      instance?.close()
      instance = null
    }

    /**
     * Returns the singleton instance of the testing mode, see [setTestingMode]
     */
    @Synchronized
    fun getInstance(): S3Storage {
      if (instance == null) {
        val properties = testProperties
          ?: throw IllegalStateException("S3Storage singleton is available in testing mode only, use S3Storage.create(config)")
        instance = S3Storage(S3Config.fromProperties(properties, "test s3 properties"))
      }
      return instance!!
    }

    /**
     * Create a new instance with the given properties (for testing)
     */
    fun createWithProperties(properties: Properties): S3Storage {
      return S3Storage(S3Config.fromProperties(properties, "s3 properties"))
    }
  }
}
