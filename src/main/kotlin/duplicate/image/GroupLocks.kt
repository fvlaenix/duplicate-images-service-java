package duplicate.image

import duplicate.metrics.ServiceMetrics
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Coroutine mutexes keyed by image group: operations of one group are serialized,
 * operations of different groups do not block each other. Waiting suspends, it does not block a thread.
 *
 * Works inside one process only. The set of groups is small (one per Discord guild/channel set),
 * so mutexes are kept forever instead of being reference-counted.
 * The time spent waiting for the lock is recorded to `duplicate_group_lock_wait_seconds`.
 */
class GroupLocks(metrics: ServiceMetrics = ServiceMetrics()) {
  private val waitTimer = metrics.groupLockWait()
  private val locks = ConcurrentHashMap<String, Mutex>()

  suspend fun <T> withLock(group: String, body: suspend () -> T): T {
    val start = System.nanoTime()
    return locks.computeIfAbsent(group) { Mutex() }.withLock {
      waitTimer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
      body()
    }
  }
}
