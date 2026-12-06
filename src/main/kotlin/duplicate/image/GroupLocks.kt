package duplicate.image

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Coroutine mutexes keyed by image group: operations of one group are serialized,
 * operations of different groups do not block each other. Waiting suspends, it does not block a thread.
 *
 * Works inside one process only. The set of groups is small (one per Discord guild/channel set),
 * so mutexes are kept forever instead of being reference-counted.
 */
class GroupLocks {
  private val locks = ConcurrentHashMap<String, Mutex>()

  suspend fun <T> withLock(group: String, body: suspend () -> T): T =
    locks.computeIfAbsent(group) { Mutex() }.withLock { body() }
}
