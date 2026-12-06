package com.fvlaenix.duplicate

import com.fvlaenix.duplicate.protobuf.addImageRequest
import com.fvlaenix.duplicate.protobuf.checkImageRequest
import com.fvlaenix.image.protobuf.image
import com.google.protobuf.kotlin.toByteString
import duplicate.config.ComparingConfig
import duplicate.metrics.ServiceMetrics
import duplicate.utils.ImageUtils
import io.micrometer.prometheus.PrometheusConfig
import io.micrometer.prometheus.PrometheusMeterRegistry
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** QUEEMPORIUM-33: the counters of the search grow when images are added and checked (real S3 on LocalStack, H2). */
class SearchMetricsTest {
  private fun structured(seed: Int, size: Int = 100): BufferedImage {
    val random = Random(seed)
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until size) for (x in 0 until size) {
      val r = (x * 255 / size + random.nextInt(-3, 4)).coerceIn(0, 255)
      val g = (y * 255 / size + random.nextInt(-3, 4)).coerceIn(0, 255)
      image.setRGB(x, y, (r shl 16) or (g shl 8) or 64)
    }
    return image
  }

  private fun solid(color: Int, size: Int = 100) = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB).also {
    for (y in 0 until size) for (x in 0 until size) it.setRGB(x, y, color)
  }

  private fun content(image: BufferedImage) =
    image { this.fileName = "file.png"; this.content = ImageUtils.getByteArray(image, "PNG").toByteString() }

  private fun add(machine: duplicate.image.ComparingMachine, message: String, picture: BufferedImage, timestamp: Long) =
    machine.addImageWithCheck(addImageRequest {
      this.group = "metrics-group"
      this.messageId = message
      this.numberInMessage = 0
      this.image = content(picture)
      this.timestamp = timestamp
    })

  @Test
  fun `search counters grow after add and check`() {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    val metrics = ServiceMetrics(registry)
    Context.withComparingMachine(metrics = metrics) { machine ->
      val original = structured(1)

      // the first image has no candidates
      assertTrue(add(machine, "m1", original, 1).responseOk.isAdded)
      assertEquals(1L, metrics.candidates("add").count())
      assertEquals(0.0, metrics.candidates("add").totalAmount())
      assertEquals(0.0, metrics.s3Downloads("add").totalAmount())
      assertEquals(1L, metrics.searchTimer("add", "sql").count())
      assertEquals(1L, metrics.requestTimer("add").count())
      assertEquals(1L, metrics.addTransaction().count())
      assertEquals(1L, metrics.groupLockWait().count())

      // the same picture again: one candidate, one download, one duplicate
      val duplicate = add(machine, "m2", original, 2)
      assertEquals(1, duplicate.responseOk.imageInfo.imagesCount)
      assertEquals(2L, metrics.candidates("add").count())
      assertEquals(1.0, metrics.candidates("add").totalAmount())
      assertEquals(1.0, metrics.found("add").totalAmount())
      assertEquals(1.0, metrics.s3Downloads("add").totalAmount())
      assertEquals(1L, metrics.searchTimer("add", "s3").count(), "s3 and compare are recorded for requests with candidates")
      assertEquals(1L, metrics.searchTimer("add", "compare").count())
      assertEquals(2L, metrics.hashed().count().toLong())

      // a read-only check is counted separately
      val checked = machine.checkImage(checkImageRequest {
        this.group = "metrics-group"
        this.image = content(original)
        this.timestamp = 3
      })
      assertEquals(2, checked.imageInfo.imagesCount)
      assertEquals(1L, metrics.candidates("check").count())
      assertEquals(2.0, metrics.candidates("check").totalAmount())
      assertEquals(2.0, metrics.s3Downloads("check").totalAmount())
      assertEquals(1L, metrics.requestTimer("check").count())
      assertEquals(3L, metrics.hashed().count().toLong())
      assertEquals(0.0, metrics.flat().count())

      // a solid picture has a flat 8x8 grid
      add(machine, "m3", solid(0x808080), 4)
      assertEquals(1.0, metrics.flat().count())
      assertEquals(4L, metrics.hashed().count().toLong())

      // sizes of the groups
      machine.refreshGroupSizes()
      val scraped = registry.scrape().replace(",}", "}") // the format has a comma before }
      assertTrue(scraped.contains("duplicate_group_rows{group=\"metrics-group\"} 3.0"), scraped)
    }
    registry.close()
  }

  @Test
  fun `unreadable and scaled images are counted`() {
    val metrics = ServiceMetrics()
    Context.withComparingMachine(config = ComparingConfig(maxWidth = 50), metrics = metrics) { machine ->
      val notAnImage = machine.addImageWithCheck(addImageRequest {
        this.group = "metrics-group"
        this.messageId = "broken"
        this.numberInMessage = 0
        this.image = image { this.fileName = "file.png"; this.content = "this is not a picture".toByteArray().toByteString() }
        this.timestamp = 1
      })
      assertTrue(notAnImage.hasError())
      assertEquals(1.0, metrics.decodeFailures(ServiceMetrics.REASON_UNSUPPORTED_FORMAT).count())
      assertEquals(0.0, metrics.scaled(ServiceMetrics.LIMIT_WIDTH).count())

      add(machine, "wide", structured(2, size = 100), 2)
      assertEquals(1.0, metrics.scaled(ServiceMetrics.LIMIT_WIDTH).count(), "100 px is above the limit of 50")
      assertEquals(0.0, metrics.scaled(ServiceMetrics.LIMIT_HEIGHT).count())
    }
  }
}
