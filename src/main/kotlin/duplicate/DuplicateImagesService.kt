package duplicate

import com.fvlaenix.alive.protobuf.IsAliveRequest
import com.fvlaenix.alive.protobuf.IsAliveResponse
import com.fvlaenix.alive.protobuf.isAliveResponse
import duplicate.image.ComparingMachine
import com.fvlaenix.duplicate.protobuf.*
import java.util.concurrent.CancellationException
import java.util.logging.Level
import java.util.logging.Logger

private val LOG = Logger.getLogger(DuplicateImagesService::class.java.name)

/**
 * Logs a failed request. A cancellation (the client cancelled the gRPC call or went away) is not an error of the
 * service: it is logged as one INFO line without the stack trace and rethrown, so the coroutine is really cancelled
 * and no response is built for the cancelled call. Anything else is logged as SEVERE with the stack trace.
 */
internal fun logRequestFailure(logger: Logger, message: String, throwable: Throwable) {
  if (throwable is CancellationException) {
    logger.info("$message: cancelled by client (${throwable.message})")
    throw throwable
  }
  logger.log(Level.SEVERE, message, throwable)
}

class DuplicateImagesService(
  private val comparingMachine: ComparingMachine
) : DuplicateImagesServiceGrpcKt.DuplicateImagesServiceCoroutineImplBase() {

  override suspend fun addImageWithCheck(request: AddImageRequest): AddImageResponse =
    runCatching { comparingMachine.addImageWithCheckSuspend(request) }.getOrElse { throwable ->
      logRequestFailure(LOG, "Exception on add image with check", throwable)
      addImageResponse { this.error = "Exception on add image with check: ${throwable.localizedMessage}" }
    }
    

  override suspend fun existsImage(request: ExistsImageRequest): ExistsImageResponse =
    runCatching { comparingMachine.existsImage(request) }.getOrElse { throwable ->
      logRequestFailure(LOG, "Exception on exists image", throwable)
      existsImageResponse { this.error = "Exception on exists image: ${throwable.localizedMessage}" }
    }

  override suspend fun checkImage(request: CheckImageRequest): CheckImageResponse =
    runCatching { comparingMachine.checkImageSuspend(request) }.getOrElse { throwable ->
      logRequestFailure(LOG, "Exception on check image", throwable)
      checkImageResponse { this.error = "Exception on check image: ${throwable.localizedMessage}" }
    }

  override suspend fun deleteImage(request: DeleteImageRequest): DeleteImageResponse =
    runCatching { comparingMachine.deleteImage(request) }.getOrElse { throwable ->
      logRequestFailure(LOG, "Exception on delete image", throwable)
      deleteImageResponse { this.error = "Exception on delete image: ${throwable.localizedMessage}" }
    }

  override suspend fun getImageCompressionSize(request: GetCompressionSizeRequest): GetCompressionSizeResponse =
    runCatching { comparingMachine.getImageCompressionSize() }.getOrElse { throwable ->
      logRequestFailure(LOG, "Exception on get compression size", throwable)
      getCompressionSizeResponse { this.error = "Exception on get compression size: ${throwable.localizedMessage}" }
    }

  override suspend fun isAlive(request: IsAliveRequest): IsAliveResponse {
    return isAliveResponse {  }
  }
}