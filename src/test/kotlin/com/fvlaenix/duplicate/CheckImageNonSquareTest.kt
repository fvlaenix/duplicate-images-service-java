package com.fvlaenix.duplicate

import com.fvlaenix.duplicate.protobuf.addImageRequest
import com.fvlaenix.duplicate.protobuf.checkImageRequest
import com.fvlaenix.image.protobuf.image
import com.google.protobuf.kotlin.toByteString
import duplicate.utils.ImageUtils
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QUEEMPORIUM-30: RPC `CheckImage` used to fail with `ArrayIndexOutOfBoundsException` on non-square pictures,
 * because the hash was built with a proportion-preserving thumbnail (400x300 -> 8x6) but read as a full 8x8 grid.
 * The check must build the hash exactly as `AddImage` does.
 */
class CheckImageNonSquareTest {

  /** A picture with a smooth gradient and a little noise, so the 8x8 hash is not flat. */
  private fun structuredImage(width: Int, height: Int): BufferedImage {
    val random = Random(width * 31 + height)
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until height) {
      for (x in 0 until width) {
        val r = (x * 255 / width + random.nextInt(-3, 4)).coerceIn(0, 255)
        val g = (y * 255 / height + random.nextInt(-3, 4)).coerceIn(0, 255)
        val b = (((x * 255 / width) + (y * 255 / height)) / 2 + random.nextInt(-3, 4)).coerceIn(0, 255)
        image.setRGB(x, y, (r shl 16) or (g shl 8) or b)
      }
    }
    return image
  }

  private fun content(image: BufferedImage) =
    image { this.fileName = "file.png"; this.content = ImageUtils.getByteArray(image, "PNG").toByteString() }

  private fun checkNonSquareAndSquare(width: Int, height: Int) = Context.withComparingMachine { machine ->
    val original = structuredImage(width, height)
    // the negative of the original: the same size, but a clearly different hash
    val other = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also { negative ->
      for (y in 0 until height) for (x in 0 until width) negative.setRGB(x, y, original.getRGB(x, y).inv() and 0xFFFFFF)
    }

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
    })

    val found = check(original)
    assertEquals("", found.error, "CheckImage must not fail on ${width}x$height")
    assertEquals(1, found.imageInfo.imagesCount, "the same ${width}x$height picture must be found")
    assertEquals(0, check(other).imageInfo.imagesCount, "a different ${width}x$height picture must not be found")
  }

  @Test
  fun `CheckImage finds the same non-square picture`() = checkNonSquareAndSquare(400, 300)

  @Test
  fun `CheckImage finds the same portrait picture`() = checkNonSquareAndSquare(300, 400)

  @Test
  fun `CheckImage still works on a square picture`() = checkNonSquareAndSquare(300, 300)

  @Test
  fun `imageCheck at connector level agrees with addImageWithCheck on non-square pictures`() =
    Context.withImageHashContext { connector ->
      val picture = structuredImage(400, 300)
      connector.addImageWithCheck(id = 1, group = "g", timestamp = 1, image = picture)
      assertEquals(listOf(1L), connector.imageCheck(group = "g", timestamp = 2, image = picture))
    }
}
