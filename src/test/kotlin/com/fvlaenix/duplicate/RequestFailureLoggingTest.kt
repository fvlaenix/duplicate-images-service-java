package com.fvlaenix.duplicate

import duplicate.logRequestFailure
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class RequestFailureLoggingTest {
  private fun capture(block: (Logger) -> Unit): List<LogRecord> {
    val logger = Logger.getLogger("request-failure-logging-test").apply { useParentHandlers = false; level = Level.ALL }
    val records = mutableListOf<LogRecord>()
    val handler = object : Handler() {
      override fun publish(record: LogRecord) { records += record }
      override fun flush() {}
      override fun close() {}
    }
    logger.addHandler(handler)
    try { block(logger) } finally { logger.removeHandler(handler) }
    return records
  }

  @Test
  fun `cancellation is one INFO line without stack trace and is rethrown`() {
    val cancellation = CancellationException("Cancellation received from client")
    val records = capture { logger ->
      assertSame(cancellation, assertFailsWith<CancellationException> { logRequestFailure(logger, "Exception on add image with check", cancellation) })
    }
    assertEquals(1, records.size)
    assertEquals(Level.INFO, records[0].level)
    assertNull(records[0].thrown)
  }

  @Test
  fun `real errors stay SEVERE with stack trace`() {
    val error = IllegalStateException("boom")
    val records = capture { logger -> logRequestFailure(logger, "Exception on add image with check", error) }
    assertEquals(1, records.size)
    assertEquals(Level.SEVERE, records[0].level)
    assertSame(error, records[0].thrown)
  }
}
