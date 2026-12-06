package com.fvlaenix.duplicate

import duplicate.image.GroupLocks
import duplicate.metrics.ServiceMetrics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroupLocksTest {
  @Test
  fun `same group is serialized`() = runBlocking {
    val locks = GroupLocks()
    val inside = AtomicInteger(0)
    val maxInside = AtomicInteger(0)

    (0 until 20).map {
      async(Dispatchers.Default) {
        locks.withLock("group") {
          val current = inside.incrementAndGet()
          maxInside.updateAndGet { maxOf(it, current) }
          delay(5)
          inside.decrementAndGet()
        }
      }
    }.awaitAll()

    assertEquals(1, maxInside.get(), "Only one holder of the same group at a time")
  }

  @Test
  fun `different groups do not block each other`() = runBlocking {
    val locks = GroupLocks()
    val firstEntered = CompletableDeferred<Unit>()
    val secondDone = CompletableDeferred<Unit>()

    val first = async(Dispatchers.Default) {
      locks.withLock("first") {
        firstEntered.complete(Unit)
        // can only finish if another group can take its lock while this one is held
        withTimeout(10_000) { secondDone.await() }
      }
    }
    firstEntered.await()
    locks.withLock("second") { secondDone.complete(Unit) }
    first.await()
  }

  @Test
  fun `waiting for the lock is recorded`() = runBlocking {
    val metrics = ServiceMetrics()
    val locks = GroupLocks(metrics)
    val firstEntered = CompletableDeferred<Unit>()
    val first = async(Dispatchers.Default) {
      locks.withLock("group") {
        firstEntered.complete(Unit)
        delay(200)
      }
    }
    firstEntered.await()
    locks.withLock("group") { }
    first.await()

    val timer = metrics.groupLockWait()
    assertEquals(2L, timer.count())
    // the second one waited for the first, which held the lock for 200 ms
    assertTrue(timer.max(java.util.concurrent.TimeUnit.MILLISECONDS) >= 100.0, "max wait was ${timer.max(java.util.concurrent.TimeUnit.MILLISECONDS)} ms")
  }
}
