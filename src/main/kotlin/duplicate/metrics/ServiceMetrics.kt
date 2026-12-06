package duplicate.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * All the metrics of the duplicate search (QUEEMPORIUM-33), see doc/metrics.md for the list and PromQL examples.
 *
 * Label values are always from small fixed sets (operation, phase, reason, limit, gRPC method) except `group`
 * of [updateGroupRows], which is capped at [MAX_GROUPS]. Ids of images or messages are never used as labels.
 *
 * The default registry is a throwaway in-memory one, so the classes that take [ServiceMetrics] work in tests
 * without any setup; the service passes the Prometheus registry.
 */
class ServiceMetrics(val registry: MeterRegistry = SimpleMeterRegistry()) {
  private val groupRows = MultiGauge.builder("duplicate.group.rows")
    .description("Number of images (rows of ImageHash) per group; refreshed at start and once a day")
    .register(registry)
  private val groupRowsUpdated = AtomicLong(0)

  init {
    Gauge.builder("duplicate.group.rows.updated", groupRowsUpdated) { it.get().toDouble() }
      .description("Unix time of the last successful refresh of duplicate_group_rows, 0 = never")
      .baseUnit("seconds")
      .register(registry)
    // Register everything at start so that the series exist (with zero) before the first request:
    // rate() and the "no data" alerts behave, and the endpoint always lists the key metrics.
    OPERATIONS.forEach { operation ->
      PHASES.forEach { searchTimer(operation, it) }
      requestTimer(operation)
      candidates(operation)
      found(operation)
      s3Downloads(operation)
    }
    DECODE_REASONS.forEach { decodeFailures(it) }
    LIMITS.forEach { scaled(it) }
    CANDIDATE_FAILURE_REASONS.forEach { candidateLoadFailures(it) }
    hashed()
    flat()
    groupLockWait()
    addTransaction()
  }

  fun searchTimer(operation: String, phase: String): Timer =
    Timer.builder("duplicate.search")
      .description("Time of one phase of the duplicate search for one request. sql: the candidate query; " +
        "s3 and compare: the sum over the candidates of the request (they run in parallel, so it can exceed the wall time)")
      .tags("operation", operation, "phase", phase)
      .serviceLevelObjectives(*SEARCH_BUCKETS)
      .register(registry)

  fun requestTimer(operation: String): Timer =
    Timer.builder("duplicate.request")
      .description("Wall time of the whole add/check request inside the service (decode, S3 upload, search, compare)")
      .tags("operation", operation)
      .serviceLevelObjectives(*SEARCH_BUCKETS)
      .register(registry)

  fun candidates(operation: String): DistributionSummary = summary(
    "duplicate.candidates", "Number of candidates returned by the SQL query (before S3 and compare)", operation
  )

  fun found(operation: String): DistributionSummary = summary(
    "duplicate.found", "Number of duplicates found after comparing the candidates", operation
  )

  fun s3Downloads(operation: String): DistributionSummary = summary(
    "duplicate.s3.downloads", "Number of candidate images downloaded from S3 for one request", operation
  )

  private fun summary(name: String, description: String, operation: String): DistributionSummary =
    DistributionSummary.builder(name)
      .description(description)
      .tags("operation", operation)
      .serviceLevelObjectives(*COUNT_BUCKETS)
      .register(registry)

  /** [reason]: [REASON_IO_EXCEPTION] or [REASON_UNSUPPORTED_FORMAT]. */
  fun decodeFailures(reason: String): Counter =
    Counter.builder("duplicate.image.decode.failures")
      .description("Incoming images that can not be decoded, so no duplicates are searched for them")
      .tag("reason", reason)
      .register(registry)

  /** [limit]: `width` or `height`, the configured limit that made the image be scaled down. */
  fun scaled(limit: String): Counter =
    Counter.builder("duplicate.image.scaled")
      .description("Incoming images scaled down because of the maxWidth/maxHeight limit")
      .tag("limit", limit)
      .register(registry)

  fun candidateLoadFailures(reason: String): Counter =
    Counter.builder("duplicate.candidate.load.failures")
      .description("Candidates that could not be loaded for comparing and were skipped")
      .tag("reason", reason)
      .register(registry)

  fun hashed(): Counter = Counter.builder("duplicate.image.hashed")
    .description("Images whose 8x8 hash was calculated (the denominator for duplicate_image_flat_total)")
    .register(registry)

  fun flat(): Counter = Counter.builder("duplicate.image.flat")
    .description("Hashed images whose 8x8 grid has a standard deviation below $FLAT_SIGMA, they match too many candidates")
    .register(registry)

  fun groupLockWait(): Timer = Timer.builder("duplicate.group.lock.wait")
    .description("Time spent waiting for the per-group lock before the add transaction")
    .serviceLevelObjectives(*SEARCH_BUCKETS)
    .register(registry)

  fun addTransaction(): Timer = Timer.builder("duplicate.add.transaction")
    .description("Duration of the add transaction (candidate query + insert) under the group lock")
    .serviceLevelObjectives(*SEARCH_BUCKETS)
    .register(registry)

  /** Counts a hashed image and whether it is flat. */
  fun recordHash(hash: List<List<Int>>) {
    hashed().increment()
    if (standardDeviation(hash) < FLAT_SIGMA) flat().increment()
  }

  /**
   * Replaces the values of `duplicate_group_rows`. At most [MAX_GROUPS] biggest groups get their own series,
   * the rest is summed into `group="other"`, so the number of series can not grow without limit.
   */
  fun updateGroupRows(rows: Map<String, Long>, nowSeconds: Long = System.currentTimeMillis() / 1000) {
    val sorted = rows.entries.sortedByDescending { it.value }
    val own = sorted.take(MAX_GROUPS)
    val otherSum = sorted.drop(MAX_GROUPS).sumOf { it.value }
    val gaugeRows = own.map { MultiGauge.Row.of(Tags.of("group", it.key), it.value) } +
      if (otherSum > 0) listOf(MultiGauge.Row.of(Tags.of("group", "other"), otherSum)) else emptyList()
    groupRows.register(gaugeRows, true)
    groupRowsUpdated.set(nowSeconds)
  }

  companion object {
    /** Population standard deviation below this: the picture is "flat" (a screenshot of one color, a black frame...). */
    const val FLAT_SIGMA = 8.0
    const val MAX_GROUPS = 100

    const val OPERATION_ADD = "add"
    const val OPERATION_CHECK = "check"
    val OPERATIONS = listOf(OPERATION_ADD, OPERATION_CHECK)

    const val PHASE_SQL = "sql"
    const val PHASE_S3 = "s3"
    const val PHASE_COMPARE = "compare"
    val PHASES = listOf(PHASE_SQL, PHASE_S3, PHASE_COMPARE)

    const val REASON_IO_EXCEPTION = "io_exception"
    const val REASON_UNSUPPORTED_FORMAT = "unsupported_format"
    val DECODE_REASONS = listOf(REASON_IO_EXCEPTION, REASON_UNSUPPORTED_FORMAT)

    const val LIMIT_WIDTH = "width"
    const val LIMIT_HEIGHT = "height"
    val LIMITS = listOf(LIMIT_WIDTH, LIMIT_HEIGHT)

    const val CANDIDATE_METADATA_MISSING = "metadata_missing"
    const val CANDIDATE_S3_UNREADABLE = "s3_unreadable"
    val CANDIDATE_FAILURE_REASONS = listOf(CANDIDATE_METADATA_MISSING, CANDIDATE_S3_UNREADABLE)

    private val SEARCH_BUCKETS: Array<Duration> = arrayOf(
      Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
      Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
      Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(30)
    )

    // 0.5 holds only the zeros (the values are integers, and 0 itself is not allowed); the 50 bucket is what "more than 50 candidates" queries use
    private val COUNT_BUCKETS: DoubleArray = doubleArrayOf(0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0)

    /** Standard deviation of all the values of the hash grid. */
    fun standardDeviation(hash: List<List<Int>>): Double {
      val values = hash.flatten()
      if (values.isEmpty()) return 0.0
      val mean = values.average()
      return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }
  }
}

/** Runs [block] and records its duration in [timer], also when it throws. */
inline fun <T> Timer.timed(block: () -> T): T {
  val start = System.nanoTime()
  try {
    return block()
  } finally {
    record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
  }
}
