package com.fvlaenix.duplicate

import com.fvlaenix.duplicate.protobuf.addImageRequest
import com.fvlaenix.duplicate.protobuf.checkImageRequest
import com.fvlaenix.image.protobuf.image
import com.google.protobuf.kotlin.toByteString
import duplicate.database.getHash
import duplicate.utils.HashUtils
import duplicate.utils.ImageUtils
import net.coobird.thumbnailator.Thumbnails
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import kotlin.random.Random

/**
 * QUEEMPORIUM-21: fixes the current behavior for a resized copy of an already stored picture
 * (see doc/duplicate-search-research.md). If the search is ever changed to find resized copies,
 * this test is expected to be changed on purpose.
 */
class ResizedCopyTest {

  /** A picture with smooth large-scale structure and a little noise, so the 8x8 hash is not flat. */
  private fun structuredImage(size: Int): BufferedImage {
    val random = Random(42)
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until size) {
      for (x in 0 until size) {
        val r = (x * 255 / size + random.nextInt(-3, 4)).coerceIn(0, 255)
        val g = (y * 255 / size + random.nextInt(-3, 4)).coerceIn(0, 255)
        val b = (((x + y) * 255 / (2 * size)) + random.nextInt(-3, 4)).coerceIn(0, 255)
        image.setRGB(x, y, (r shl 16) or (g shl 8) or b)
      }
    }
    return image
  }

  private fun resized(image: BufferedImage, size: Int): BufferedImage =
    Thumbnails.of(image).forceSize(size, size).asBufferedImage()

  @Test
  fun `hash of a resized copy is close, but it is not a candidate because of different size`() {
    val original = structuredImage(400)
    val half = resized(original, 200)
    // The 8x8 gray hash itself is robust to the resize (the distance is far less than the real threshold of 24)...
    val distance = HashUtils.distance(original.getHash(), half.getHash())
    assertTrue(distance <= 24, "hash distance of a resized copy is $distance")
  }

  @Test
  fun `identical picture is found, resized copy is not`() = Context.withComparingMachine { machine ->
    val original = structuredImage(400)
    val half = resized(original, 200)

    fun content(image: BufferedImage) =
      image { this.fileName = "file.png"; this.content = ImageUtils.getByteArray(image, "PNG").toByteString() }

    val added = machine.addImageWithCheck(addImageRequest {
      this.group = "group"
      this.messageId = "original"
      this.numberInMessage = 0
      this.image = content(original)
      this.timestamp = 1
    })
    assertTrue(added.responseOk.isAdded)

    fun check(image: BufferedImage) = machine.checkImage(checkImageRequest {
      this.group = "group"
      this.image = content(image)
      this.timestamp = 2
    }).imageInfo.imagesCount

    assertEquals(1, check(original), "the same picture must be found")
    // ...but the SQL query requires the exact height and width, so the resized copy is never even a candidate
    assertEquals(0, check(half), "a resized copy is not found by the current algorithm")
  }
}
