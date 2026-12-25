package com.fvlaenix.duplicate

import duplicate.database.ImageHashConnector
import duplicate.database.ImageHashTable
import duplicate.database.getHash
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.select
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.random.Random

/** The search must return exactly what the previous one did: the intersection of a scan for each of the 8 column groups. */
class SingleScanSearchTest {
  private class Row(val id: Long, val group: String, val timestamp: Long, val height: Int, val width: Int, val hash: List<List<Int>>)

  private val distance = 24
  private val queryTime = 1000L

  private fun withConnector(body: (Database, ImageHashConnector) -> Unit) {
    val database = Database.connect("jdbc:h2:mem:single-scan-${System.nanoTime()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
    body(database, ImageHashConnector(database))
  }

  private fun insert(database: Database, rows: List<Row>) = transaction(database) {
    ImageHashTable.batchInsert(rows) { row ->
      this[ImageHashTable.id] = row.id
      this[ImageHashTable.group] = row.group
      this[ImageHashTable.timestamp] = row.timestamp
      this[ImageHashTable.height] = row.height
      this[ImageHashTable.width] = row.width
      ImageHashTable.hashes.flatten().forEach { this[it.hashColumn] = row.hash[it.width][it.height] }
    }
  }

  private fun previousSearch(database: Database, group: String, image: BufferedImage): Set<Long> = transaction(database) {
    val hash = image.getHash()
    ImageHashTable.columnGroups.map { columns ->
      ImageHashTable.select {
        columns.fold(
          (ImageHashTable.height eq image.height) and (ImageHashTable.width eq image.width) and
              (ImageHashTable.group eq group) and (ImageHashTable.timestamp less queryTime)
        ) { condition, column ->
          val value = hash[column.width][column.height]
          condition and (column.hashColumn lessEq value + distance) and (column.hashColumn greaterEq value - distance)
        }
      }.map { it[ImageHashTable.id] }.toSet()
    }.reduce { a, b -> a intersect b }
  }

  private fun randomImage(random: Random, height: Int) = BufferedImage(8, height, BufferedImage.TYPE_INT_RGB).apply {
    val base = random.nextInt(256)
    for (x in 0 until 8) for (y in 0 until height) {
      val gray = (base + random.nextInt(-30, 31)).coerceIn(0, 255)
      setRGB(x, y, Color(gray, gray, gray).rgb)
    }
  }

  @Test
  fun `same candidates as the previous search`() = withConnector { database, connector ->
    val random = Random(32)
    val images = List(40) { randomImage(random, if (it % 2 == 0) 8 else 16) }
    var id = 0L
    // Most rows are near one of the images, so that they fall on both sides of the limit of 24 in one or several values.
    val rows = images.flatMap { image ->
      val hash = image.getHash()
      List(100) {
        val changed = random.nextInt(65)
        val limit = random.nextInt(20, 28)
        Row(
          id = id++,
          group = if (random.nextInt(5) == 0) "other" else "group",
          timestamp = listOf(1L, queryTime - 1, queryTime, queryTime + 1)[random.nextInt(4)],
          height = if (random.nextInt(5) == 0) 24 - image.height else image.height,
          width = if (random.nextInt(10) == 0) 9 else 8,
          hash = hash.mapIndexed { x, column ->
            column.mapIndexed { y, value -> if (x * 8 + y < changed) value + (if (random.nextBoolean()) limit else -limit) else value }
          }
        )
      }
    }
    insert(database, rows)

    var found = 0
    var onlyFirstGroupMatches = 0
    for (group in listOf("group", "other")) for (image in images) {
      val hash = image.getHash()
      val expected = previousSearch(database, group, image)
      val actual = connector.imageCheck(group, queryTime, image, distance)
      assertEquals(actual.size, actual.toSet().size)
      assertEquals(expected, actual.toSet())
      found += expected.size
      onlyFirstGroupMatches += rows.count { row ->
        row.group == group && row.timestamp < queryTime && row.height == image.height && row.width == image.width && row.id !in expected &&
            ImageHashTable.columnGroups[0].all { kotlin.math.abs(row.hash[it.width][it.height] - hash[it.width][it.height]) <= distance }
      }
    }
    assertTrue(found > 100, "too few candidates to compare: $found")
    assertTrue(onlyFirstGroupMatches > 100, "too few rows rejected after the scan: $onlyFirstGroupMatches")
  }

  @Test
  fun `more survivors of the scan than one batch`() = withConnector { database, connector ->
    val image = randomImage(Random(1), 8)
    val hash = image.getHash()
    val last = ImageHashTable.columnGroups.last().last()
    val rows = List(2501) { i ->
      Row(i.toLong(), "group", 1, 8, 8, hash.mapIndexed { x, column ->
        column.mapIndexed { y, value -> if (i % 2 == 1 && x == last.width && y == last.height) value + distance + 1 else value }
      })
    }
    insert(database, rows)
    val actual = connector.imageCheck("group", queryTime, image, distance)
    assertEquals((0L..2500L step 2).toSet(), actual.toSet())
    assertEquals(1251, actual.size)
  }
}
