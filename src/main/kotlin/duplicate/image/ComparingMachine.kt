package duplicate.image

import com.fvlaenix.duplicate.protobuf.*
import com.fvlaenix.duplicate.protobuf.CheckImageResponseImagesInfoKt.checkImageResponseImageInfo
import com.fvlaenix.image.protobuf.Image
import duplicate.config.ComparingConfig
import duplicate.database.DuplicateInfoConnector
import duplicate.database.ImageConnector
import duplicate.database.ImageHashConnector
import duplicate.metrics.ServiceMetrics
import duplicate.metrics.timed
import duplicate.s3.S3Storage
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import net.coobird.thumbnailator.Thumbnails
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import java.awt.image.BufferedImage
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import javax.imageio.IIOException
import javax.imageio.ImageIO

private val LOGGER: Logger = Logger.getLogger(ComparingMachine::class.java.simpleName)

/**
 * Owns the pool of threads for comparing, so it should be [close]d when the service is stopped.
 */
class ComparingMachine(
  private val database: Database,
  private val s3Storage: S3Storage,
  private val config: ComparingConfig = ComparingConfig(),
  private val metrics: ServiceMetrics = ServiceMetrics()
) : AutoCloseable {

  /** Images bigger than that are scaled down, null means no limit. Can be changed between launches only. */
  private val maxWidth: Int? get() = config.maxWidth
  private val maxHeight: Int? get() = config.maxHeight

  /** CPU pool for comparing the pictures. */
  @OptIn(DelicateCoroutinesApi::class)
  private val comparingContext = newFixedThreadPoolContext(COMPARING_THREADS, "Comparing machine context")

  private val imageConnector = ImageConnector(database)
  private val imageHashConnector = ImageHashConnector(database, metrics)
  private val duplicateInfoConnector = DuplicateInfoConnector(database)

  /** Serializes "search similar + insert" for images of the same group, see [addImageWithCheckSuspend]. */
  private val groupLocks = GroupLocks(metrics)
  private val addTransactionTimer = metrics.addTransaction()

  companion object {
    private const val COMPARING_THREADS = 16

    /**
     * Max number of candidates being downloaded from S3 (and compared) at the same time,
     * shared by all in-flight requests. Also bounds the number of decoded candidate images in memory.
     */
    private const val CANDIDATES_PARALLELISM = 16

    private val candidatesSemaphore = Semaphore(CANDIDATES_PARALLELISM)
  }

  override fun close() {
    comparingContext.close()
  }

  /** Reads the current size of every group to `duplicate_group_rows`. Called at start and then once a day. */
  fun refreshGroupSizes() {
    metrics.updateGroupRows(imageHashConnector.countByGroup())
  }

  private fun readImage(image: Image): BufferedImage? {
    val byteString = image.content
    val fileName = image.fileName
    val bufferedImage = try {
      byteString.toByteArray().inputStream().use { stream ->
        ImageIO.read(stream)
      }
    } catch (e: IIOException) {
      metrics.decodeFailures(ServiceMetrics.REASON_IO_EXCEPTION).increment()
      LOGGER.log(Level.SEVERE, "Exception while trying read image with name $fileName", e)
      return null
    }
    if (bufferedImage == null) {
      metrics.decodeFailures(ServiceMetrics.REASON_UNSUPPORTED_FORMAT).increment()
      LOGGER.log(Level.SEVERE, "Can't read image with data $fileName")
      return null
    }
    val maxWidth = maxWidth
    val maxHeight = maxHeight
    if (maxWidth != null && bufferedImage.width > maxWidth) {
      metrics.scaled(ServiceMetrics.LIMIT_WIDTH).increment()
      LOGGER.log(Level.WARNING, "Can't read image with incompatible size: width needed: $maxWidth. Found: ${bufferedImage.width}")
      return Thumbnails.of(bufferedImage).width(maxWidth).asBufferedImage()
    }
    if (maxHeight != null && bufferedImage.height > maxHeight) {
      metrics.scaled(ServiceMetrics.LIMIT_HEIGHT).increment()
      LOGGER.log(Level.WARNING, "Can't read image with incompatible size: height needed: $maxHeight. Found: ${bufferedImage.height}")
      return Thumbnails.of(bufferedImage).height(maxHeight).asBufferedImage()
    }
    return bufferedImage
  }

  /**
   * Blocking wrapper over [addImageWithCheckSuspend] for callers that are not in a coroutine (mostly tests).
   */
  fun addImageWithCheck(request: AddImageRequest): AddImageResponse = runBlocking { addImageWithCheckSuspend(request) }

  /**
   * Order of operations (see QUEEMPORIUM-19):
   *  1. the image is uploaded to S3 first; if that fails nothing is written to the database and an error response is returned;
   *  2. metadata and hash are written to the database in ONE transaction, together with the search of similar images,
   *     under the per-group lock. If this step fails, the transaction is rolled back and the uploaded object is removed.
   * So a database record never exists without its file in S3 (the opposite, an orphan S3 object, is harmless).
   */
  suspend fun addImageWithCheckSuspend(request: AddImageRequest): AddImageResponse =
    metrics.requestTimer(ServiceMetrics.OPERATION_ADD).timed { doAddImage(request) }

  private suspend fun doAddImage(request: AddImageRequest): AddImageResponse {
    LOGGER.log(Level.FINE, "Got addImageRequest: ${request.messageId}-${request.numberInMessage}")
    val image = readImage(request.image) ?: return addImageResponse {
      this.error = "Can't read image with id ${request.messageId}-${request.numberInMessage}"
    }

    val s3Key = s3Storage.generateS3Key(
      group = request.group,
      messageId = request.messageId,
      numberInMessage = request.numberInMessage,
      fileName = request.image.fileName,
      timestamp = request.timestamp
    )

    // Already stored images (e.g. a retried request) have their file from the original add, do not touch it
    val alreadyStored = withContext(Dispatchers.IO) { imageConnector.getId(request.messageId, request.numberInMessage) != null }
    val uploaded = !alreadyStored
    if (uploaded) {
      val success = withContext(Dispatchers.IO) {
        s3Storage.uploadImage(s3Key, image, s3Storage.getExtension(request.image.fileName))
      }
      if (!success) {
        LOGGER.log(Level.SEVERE, "Failed to upload image to S3, nothing is written to database: $s3Key")
        return addImageResponse {
          this.error = "Can't upload image ${request.messageId}-${request.numberInMessage} to storage"
        }
      }
      LOGGER.log(Level.FINE, "Successfully uploaded image to S3: $s3Key")
    }

    // The lock covers "search similar images + insert hash" so that two parallel adds of the same group
    // can not both miss each other (check-then-insert race). It is released before the slow S3 comparing part.
    val (imageId, added) = try {
      groupLocks.withLock(request.group) {
        // the wait for the lock is recorded by GroupLocks, this is the time under the lock
        addTransactionTimer.timed {
          withContext(Dispatchers.IO) {
            transaction(database) {
              val id = imageConnector.getId(request.messageId, request.numberInMessage)
                ?: imageConnector.new(
                  group = request.group,
                  messageId = request.messageId,
                  numberInMessage = request.numberInMessage,
                  additionalInfo = request.additionalInfo,
                  fileName = request.image.fileName
                )
              id to imageHashConnector.addImageWithCheck(
                id = id,
                group = request.group,
                timestamp = request.timestamp,
                image = image
              )
            }
          }
        }
      }
    } catch (e: Exception) {
      if (uploaded) compensateUpload(request, s3Key)
      throw e
    }

    val checkResult = checkImageCandidates(image, added.similarIds, ServiceMetrics.OPERATION_ADD)
    withContext(Dispatchers.IO) {
      checkResult.forEach { original ->
        duplicateInfoConnector.add(
          request.group,
          original.id,
          imageId,
          original.info.level
        )
      }
    }

    return addImageResponse {
      this.responseOk = addImageResponseOk {
        this.isAdded = added.isAdded
        this.imageInfo = CheckImageResponseImagesInfo.newBuilder().addAllImages(checkResult.map { it.info }).build()
      }
    }
  }

  /**
   * The database part of the add failed after the file was uploaded: remove the file, unless
   * a concurrent request for the same message has stored its record in the meantime.
   */
  private suspend fun compensateUpload(request: AddImageRequest, s3Key: String) = withContext(NonCancellable + Dispatchers.IO) {
    try {
      groupLocks.withLock(request.group) {
        if (imageConnector.getId(request.messageId, request.numberInMessage) == null) {
          if (!s3Storage.deleteImage(s3Key)) {
            LOGGER.log(Level.WARNING, "Can't remove orphan object from S3 after failed database write: $s3Key")
          }
        }
      }
    } catch (e: Exception) {
      LOGGER.log(Level.WARNING, "Can't compensate failed database write for $s3Key", e)
    }
  }

  fun existsImage(request: ExistsImageRequest): ExistsImageResponse {
    LOGGER.log(Level.FINE, "Got ExistsImageRequest: ${request.messageId}-${request.numberInMessage}")
    return existsImageResponse {
      this.isExists = imageConnector.getId(request.messageId, request.numberInMessage) != null
    }
  }

  class ResultCheck(
    val id: Long,
    val info: CheckImageResponseImagesInfo.CheckImageResponseImageInfo
  )

  /** What one search request spent on the candidates, see [checkImageCandidates]. */
  private class SearchStats {
    val s3Downloads = AtomicInteger()
    val s3Nanos = AtomicLong()
    val compareNanos = AtomicLong()
  }

  private fun findImageById(id: Long, stats: SearchStats): duplicate.image.Image? {
    // Get metadata from database
    val metadata = imageConnector.getMetadataById(id)
    // Get timestamp from hash table
    val imageHash = if (metadata != null) imageHashConnector.getById(id) else null
    if (metadata == null || imageHash == null) {
      metrics.candidateLoadFailures(ServiceMetrics.CANDIDATE_METADATA_MISSING).increment()
      return null
    }

    // Build S3 key and fetch image from S3
    val s3Key = s3Storage.generateS3Key(
      group = metadata.group,
      messageId = metadata.messageId,
      numberInMessage = metadata.numberInMessage,
      fileName = metadata.fileName,
      timestamp = imageHash.timestamp
    )

    val s3Start = System.nanoTime()
    val image = s3Storage.getImage(s3Key)
    stats.s3Downloads.incrementAndGet()
    stats.s3Nanos.addAndGet(System.nanoTime() - s3Start)
    if (image == null) {
      metrics.candidateLoadFailures(ServiceMetrics.CANDIDATE_S3_UNREADABLE).increment()
      return null
    }

    // Create complete Image object
    return Image(
      id = metadata.id,
      group = metadata.group,
      messageId = metadata.messageId,
      numberInMessage = metadata.numberInMessage,
      additionalInfo = metadata.additionalInfo,
      fileName = metadata.fileName,
      image = image
    )
  }

  /**
   * Downloads the candidates from S3 in parallel (at most [CANDIDATES_PARALLELISM] at once, across all requests)
   * and compares them on the CPU pool. Candidates without a file in S3 are skipped with a warning.
   */
  private suspend fun checkImageCandidates(
    image: BufferedImage,
    ids: List<Long>,
    operation: String
  ): List<ResultCheck> {
    metrics.candidates(operation).record(ids.size.toDouble())
    val stats = SearchStats()
    val result = checkCandidates(image, ids, stats)
    metrics.found(operation).record(result.size.toDouble())
    metrics.s3Downloads(operation).record(stats.s3Downloads.get().toDouble())
    if (ids.isNotEmpty()) {
      // the s3 and compare phases are summed over the candidates, they run in parallel
      metrics.searchTimer(operation, ServiceMetrics.PHASE_S3).record(stats.s3Nanos.get(), TimeUnit.NANOSECONDS)
      metrics.searchTimer(operation, ServiceMetrics.PHASE_COMPARE).record(stats.compareNanos.get(), TimeUnit.NANOSECONDS)
    }
    return result
  }

  private suspend fun checkCandidates(image: BufferedImage, ids: List<Long>, stats: SearchStats): List<ResultCheck> = coroutineScope {
    ids.map { id ->
      async(Dispatchers.IO) {
        candidatesSemaphore.withPermit {
          val candidate = findImageById(id, stats)
          if (candidate == null) {
            LOGGER.log(Level.WARNING, "Can't load candidate image with id $id (metadata or S3 object is missing), skipping")
            return@withPermit null
          }
          val checkResult = withContext(comparingContext) {
            val compareStart = System.nanoTime()
            try {
              ComparingPictures.comparePictures(candidate.image, image)
            } finally {
              stats.compareNanos.addAndGet(System.nanoTime() - compareStart)
            }
          } ?: return@withPermit null
          ResultCheck(
            id = candidate.id,
            info = checkImageResponseImageInfo {
              this.messageId = candidate.messageId
              this.numberInMessage = candidate.numberInMessage
              this.additionalInfo = candidate.additionalInfo
              this.level = checkResult
            }
          )
        }
      }
    }.awaitAll().filterNotNull()
  }

  /**
   * Blocking wrapper over [checkImageSuspend] for callers that are not in a coroutine (mostly tests).
   */
  fun checkImage(request: CheckImageRequest): CheckImageResponse = runBlocking { checkImageSuspend(request) }

  suspend fun checkImageSuspend(request: CheckImageRequest): CheckImageResponse =
    metrics.requestTimer(ServiceMetrics.OPERATION_CHECK).timed { doCheckImage(request) }

  private suspend fun doCheckImage(request: CheckImageRequest): CheckImageResponse {
    LOGGER.log(Level.FINE, "Got CheckImageRequest")
    val image = readImage(request.image) ?: return checkImageResponse { this.error = "Can't read image" }
    val ids = withContext(Dispatchers.IO) { imageHashConnector.imageCheck(request.group, request.timestamp, image) }
    val result = checkImageCandidates(image, ids, ServiceMetrics.OPERATION_CHECK)
    return checkImageResponse {
      this.imageInfo = CheckImageResponseImagesInfo.newBuilder().addAllImages(result.map { it.info }).build()
    }
  }

  fun deleteImage(request: DeleteImageRequest): DeleteImageResponse {
    LOGGER.log(Level.FINE, "Got DeleteImageRequest: ${request.messageId}-${request.numberInMessage}")

    // Get the image ID
    val imageId = imageConnector.getId(request.messageId, request.numberInMessage)
    if (imageId == null) {
      return deleteImageResponse { this.isDeleted = false }
    }

    // Get the metadata needed for S3 key
    val metadata = imageConnector.getMetadataById(imageId)
    val imageHash = imageHashConnector.getById(imageId)

    var s3DeleteSuccess = false

    // Delete from S3 if we have enough metadata
    if (metadata != null && imageHash != null) {
      val s3Key = s3Storage.generateS3Key(
        group = metadata.group,
        messageId = metadata.messageId,
        numberInMessage = metadata.numberInMessage,
        fileName = metadata.fileName,
        timestamp = imageHash.timestamp
      )

      s3DeleteSuccess = s3Storage.deleteImage(s3Key)
      if (!s3DeleteSuccess) {
        LOGGER.log(Level.WARNING, "Failed to delete image from S3: $s3Key")
      }
    }

    val dbDeletedRows = imageConnector.deleteById(imageId)
    imageHashConnector.deleteById(imageId)
    duplicateInfoConnector.removeById(imageId)

    // If S3 delete failed but database delete worked, consider it successful
    s3DeleteSuccess = s3DeleteSuccess || dbDeletedRows > 0

    return deleteImageResponse {
      this.isDeleted = s3DeleteSuccess
    }
  }

  fun getImageCompressionSize(): GetCompressionSizeResponse {
    return getCompressionSizeResponse {
      maxWidth?.let { this.x = it }
      maxHeight?.let { this.y = it }
    }
  }
}