package duplicate.metrics

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Runs [task] right after [start] and then every [periodHours] hours on a daemon thread; used to refresh
 * `duplicate_group_rows`. A failing run is only logged (the gauge keeps its previous value and
 * `duplicate_group_rows_updated_seconds` shows that it is stale), the next run happens as scheduled.
 */
class PeriodicTask(
  private val name: String,
  private val periodHours: Long = 24,
  private val task: () -> Unit
) : AutoCloseable {
  private val logger = Logger.getLogger(PeriodicTask::class.java.name)
  private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, name).apply { isDaemon = true } }

  fun start() {
    executor.scheduleAtFixedRate({
      try {
        task()
      } catch (e: Exception) {
        logger.log(Level.WARNING, "Periodic task $name failed", e)
      }
    }, 0, periodHours, TimeUnit.HOURS)
  }

  override fun close() {
    executor.shutdownNow()
  }
}
