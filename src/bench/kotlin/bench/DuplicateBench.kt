package bench

import java.util.SplittableRandom
import java.util.stream.IntStream

/**
 * Research benchmark of the duplicate search (QUEEMPORIUM-21). Not a part of the service, tests or CI.
 *
 *   ./gradlew duplicateBench -PbenchArgs="selfcheck quality scale sql-h2 sql-mysql --sizes=10000,100000,1000000"
 *
 * Modes: selfcheck, quality, scale, sql-h2, sql-mysql. Options: --sizes=, --seed=, --queries=, --quality-n=,
 * --mysql-url=, --mysql-password=, --sql-queries=. All the data are synthetic (see [Synth]).
 */
fun main(args: Array<String>) {
  val modes = args.filter { !it.startsWith("--") }.ifEmpty { listOf("selfcheck", "quality", "scale") }
  val options = args.filter { it.startsWith("--") }.associate {
    val (k, v) = it.removePrefix("--").split("=", limit = 2).let { p -> p[0] to p.getOrElse(1) { "" } }
    k to v
  }
  val seed = options["seed"]?.toLong() ?: 20261206L
  val sizes = options["sizes"]?.split(",")?.map { it.trim().toInt() } ?: listOf(10_000, 100_000, 1_000_000)

  if ("selfcheck" in modes) selfCheck(seed)
  if ("quality" in modes) Quality.run(options["quality-n"]?.toInt() ?: 100_000, seed)
  if ("scale" in modes) Scale.run(sizes, seed, options["queries"]?.toInt() ?: 2000)
  if ("sql-h2" in modes) SqlBench.run("h2", sizes, seed, options["sql-queries"]?.toInt() ?: 100, options)
  if ("sql-mysql" in modes) SqlBench.run("mysql", sizes, seed, options["sql-queries"]?.toInt() ?: 100, options)
}

/** BK-tree and multi-index hashing must return exactly the same set as the linear scan. */
fun selfCheck(seed: Long) {
  val r = SplittableRandom(seed)
  val n = 30_000
  // random hashes plus clusters of near copies, so that there are non-empty answers
  val hashes = LongArray(n)
  for (i in 0 until n) {
    hashes[i] = if (i > 0 && r.nextInt(4) == 0) {
      var x = hashes[r.nextInt(i)]
      repeat(r.nextInt(12)) { x = x xor (1L shl r.nextInt(64)) }
      x
    } else r.nextLong()
  }
  val linear = LinearHamming().also { it.build(hashes) }
  val indexes = listOf(BkTree(), MultiIndexHashing(3), MultiIndexHashing(4), MultiIndexHashing(6), MultiIndexHashing(8))
  indexes.forEach { it.build(hashes) }
  val expected = IntBuf()
  val actual = IntBuf()
  var nonEmpty = 0
  repeat(300) {
    val q = hashes[r.nextInt(n)] xor (1L shl r.nextInt(64))
    for (radius in intArrayOf(0, 3, 8, 10, 13, 16)) {
      linear.query(q, radius, expected)
      if (expected.size > 0) nonEmpty++
      for (index in indexes) {
        index.query(q, radius, actual)
        check(expected.sorted().contentEquals(actual.sorted())) { "${index.name} differs from the linear scan at r=$radius" }
      }
    }
  }
  println("selfcheck OK: bk-tree and mih-3/4/6/8 are equal to the linear scan ($nonEmpty non-empty answers)")
}

internal fun pct(sortedNs: LongArray, p: Double) = sortedNs[((sortedNs.size - 1) * p).toInt()]

/** Quality of the candidate search: what is found, what extra candidates come, relative to the current criterion. */
object Quality {
  private val RADII = intArrayOf(4, 6, 8, 10, 12, 14, 16)
  private const val CURRENT_LIMIT = 24 // PIXEL_DISTANCE of ImageHashConnector
  private val METHODS = listOf("pHash 32×32", "dHash 9×8", "pHash из 8×8")

  private class QueryStat(
    val kind: Synth.Kind?, val flat: Boolean,
    val curCount: Int, val curFound: Boolean,
    val hist: Array<IntArray>,      // [method][distance] over the whole corpus
    val origin: IntArray,           // [method] distance to the original, -1 if the query has none
    val curAnd: Array<IntArray>     // [method][radius index] candidates that the current criterion also gives
  )

  private fun returned(h: IntArray, r: Int) = (0..r).sumOf { h[it] }
  private fun f1(x: Double) = "%.1f".format(x)

  fun run(n: Int, seed: Long) {
    println("\n## Качество поиска кандидатов (синтетика, корпус $n картинок, seed=$seed)\n")
    val corpus = CorpusGenerator.generate(n, seed, 0.0)
    val hashes = listOf(corpus.phash, corpus.dhash, corpus.p8)
    val perKind = 1500
    val negatives = 3000
    // (kind, origin) pairs; origin = -1 for fresh pictures that are not in the corpus
    val specs = ArrayList<Pair<Synth.Kind?, Int>>()
    val pick = SplittableRandom(seed + 1)
    for (kind in Synth.Kind.values()) repeat(perKind) { specs.add(kind to pick.nextInt(n)) }
    repeat(negatives) { specs.add(null to -1) }

    val stats = arrayOfNulls<QueryStat>(specs.size)
    IntStream.range(0, specs.size).parallel().forEach { qi ->
      val (kind, origin) = specs[qi]
      val r = SplittableRandom(seed * 31 + qi)
      val coefs = Synth.coefsOf(if (kind != null) origin else n + qi, seed) // fresh pictures are not in the corpus
      val img = if (kind != null) Synth.variant(kind, coefs, r) else Synth.render(coefs)
      val q = Hashing.all(img)
      val qh = longArrayOf(q.phash, q.dhash, q.p8)
      val hist = Array(METHODS.size) { IntArray(65) }
      val curAnd = Array(METHODS.size) { IntArray(RADII.size) }
      var curCount = 0
      var curFound = false
      for (i in 0 until n) {
        val d = IntArray(METHODS.size) { m -> java.lang.Long.bitCount(hashes[m][i] xor qh[m]) }
        for (m in d.indices) hist[m][d[m]]++
        if (Hashing.chebyshevWithin(corpus.gray, i * 64, q.gray, 0, CURRENT_LIMIT)) {
          curCount++
          if (i == origin) curFound = true
          for (m in d.indices) for ((ri, rad) in RADII.withIndex()) if (d[m] <= rad) curAnd[m][ri]++
        }
      }
      val originDist = IntArray(METHODS.size) { m -> if (origin >= 0) java.lang.Long.bitCount(hashes[m][origin] xor qh[m]) else -1 }
      stats[qi] = QueryStat(kind, Synth.stdOf(coefs) < Synth.FLAT_STD, curCount, curFound, hist, originDist, curAnd)
    }
    val all = stats.map { it!! }

    // 1. recall of planted copies
    val shown = intArrayOf(6, 10, 14)
    println("### Полнота: доля подложенных копий, у которых оригинал попал в кандидаты\n")
    println("| Искажение | текущий (хеш 8×8, ≤24) | текущий в проде (с учётом размера) |" + shown.joinToString("") { r -> METHODS.joinToString("") { " ${it} ≤$r |" } })
    println("|---|---|---|" + "---|".repeat(shown.size * METHODS.size))
    for (kind in Synth.Kind.values()) {
      val s = all.filter { it.kind == kind }
      val cur = s.count { it.curFound } * 100.0 / s.size
      val row = StringBuilder("| ${kind.title} | ${f1(cur)}% | ${if (kind.resizesPicture) "0.0% (размер другой)" else "${f1(cur)}%"} |")
      for (r in shown) for (m in METHODS.indices) row.append(" ${f1(s.count { it.origin[m] in 0..r } * 100.0 / s.size)}% |")
      println(row)
    }

    // 2. flat pictures
    println("\n### Плоские картинки (σ пикселей < ${Synth.FLAT_STD.toInt()}, ${(Synth.FLAT_RATE * 100).toInt()}% корпуса)\n")
    println("| Метод | порог | полнота копии (перекодирование) | среднее кандидатов на чужой плоский запрос | среднее кандидатов на чужой обычный запрос |")
    println("|---|---|---|---|---|")
    val flatCopies = all.filter { it.kind == Synth.Kind.RECOMPRESS && it.flat }
    val negFlat = all.filter { it.kind == null && it.flat }
    val negNormal = all.filter { it.kind == null && !it.flat }
    println("| текущий (8×8, ≤24) | — | ${f1(flatCopies.count { it.curFound } * 100.0 / flatCopies.size)}% | ${f1(negFlat.map { it.curCount }.average())} | ${"%.2f".format(negNormal.map { it.curCount }.average())} |")
    for (r in shown) for ((m, name) in METHODS.withIndex()) {
      println("| $name | ≤$r | ${f1(flatCopies.count { it.origin[m] in 0..r } * 100.0 / flatCopies.size)}% | ${f1(negFlat.map { returned(it.hist[m], r) }.average())} | ${"%.2f".format(negNormal.map { returned(it.hist[m], r) }.average())} |")
    }
    println("\n(плоских запросов-копий: ${flatCopies.size}, плоских чужих запросов: ${negFlat.size}, обычных чужих: ${negNormal.size})")

    // 3. false candidates for pictures that are not in the corpus (every answer is wrong)
    val neg = all.filter { it.kind == null }
    println("\n### Лишние кандидаты на запрос (картинки, которых нет в корпусе; все найденные — ложные), корпус $n\n")
    println("| Метод | порог | среднее число кандидатов | p99 | доля запросов с ≥1 кандидатом |")
    println("|---|---|---|---|---|")
    run {
      val counts = neg.map { it.curCount }.sorted()
      println("| текущий критерий (8×8, max\\|Δ\\| ≤ 24) | — | ${"%.2f".format(counts.average())} | ${counts[(counts.size * 0.99).toInt()]} | ${f1(counts.count { it > 0 } * 100.0 / counts.size)}% |")
    }
    for ((m, name) in METHODS.withIndex()) for (r in RADII) {
      val counts = neg.map { returned(it.hist[m], r) }.sorted()
      println("| $name | ≤$r | ${"%.2f".format(counts.average())} | ${counts[(counts.size * 0.99).toInt()]} | ${f1(counts.count { it > 0 } * 100.0 / counts.size)}% |")
    }

    // 4. agreement with the current criterion; the flat pictures are reported apart, they dominate the current answers
    for ((title, subset) in listOf("обычные картинки" to all.filter { !it.flat }, "плоские картинки" to all.filter { it.flat })) {
      println("\n### Согласованность с текущим критерием: $title (${subset.size} запросов)\n")
      println("Точность = доля кандидатов метода, которые есть и у текущего критерия; полнота = доля кандидатов текущего критерия, которые находит метод.\n")
      println("| Метод | порог | точность | полнота | кандидатов метода | кандидатов текущего |")
      println("|---|---|---|---|---|---|")
      val totalCur = subset.sumOf { it.curCount.toLong() }
      for ((m, name) in METHODS.withIndex()) for ((ri, r) in RADII.withIndex()) {
        val total = subset.sumOf { returned(it.hist[m], r).toLong() }
        val inter = subset.sumOf { it.curAnd[m][ri].toLong() }
        println("| $name | ≤$r | ${f1(inter * 100.0 / maxOf(total, 1))}% | ${f1(inter * 100.0 / maxOf(totalCur, 1))}% | $total | $totalCur |")
      }
    }
    println("\nПримечание: «текущий критерий» здесь — только предфильтр по хешу 8×8 без учёта размера картинки и без финального попиксельного сравнения.")
  }
}

/** Query time and memory of the in-memory indexes on hash corpora of different sizes. */
object Scale {
  private val RADII = intArrayOf(6, 10, 14)

  private fun usedHeap(): Long {
    repeat(3) { System.gc() }
    return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
  }

  fun run(sizes: List<Int>, seed: Long, queryCount: Int) {
    println("\n## Время запроса и память индексов в памяти (синтетика, seed=$seed, одиночный поток)\n")
    for (n in sizes) {
      val t0 = System.nanoTime()
      val corpus = CorpusGenerator.generate(n, seed, 0.03)
      println("\n### N = $n (корпус сгенерирован за ${(System.nanoTime() - t0) / 1_000_000} мс)\n")

      // half of the queries are modified copies of corpus items, half are fresh pictures
      val pick = SplittableRandom(seed + 2)
      val queries = LongArray(queryCount)
      val queryGray = ByteArray(queryCount * 64)
      for (qi in 0 until queryCount) {
        val img = if (qi % 2 == 0) {
          val kinds = arrayOf(Synth.Kind.RECOMPRESS, Synth.Kind.BRIGHT_20, Synth.Kind.CONTRAST_LOW)
          Synth.variant(kinds[pick.nextInt(kinds.size)], Synth.coefsOf(pick.nextInt(n), seed), pick)
        } else Synth.render(Synth.coefsOf(n + qi, seed))
        val h = Hashing.all(img)
        queries[qi] = h.phash
        System.arraycopy(h.gray, 0, queryGray, qi * 64, 64)
      }

      // baseline: the current criterion (max |Δ| ≤ 24 on 64 gray values) as a linear scan in memory
      run {
        val times = LongArray(queryCount)
        var found = 0L
        repeat(2) { pass ->
          for (qi in 0 until queryCount) {
            val s = System.nanoTime()
            var c = 0
            for (i in 0 until n) if (Hashing.chebyshevWithin(corpus.gray, i * 64, queryGray, qi * 64, 24)) c++
            if (pass == 1) { times[qi] = System.nanoTime() - s; found += c }
          }
        }
        times.sort()
        println("Текущий критерий (8×8 gray, max|Δ|≤24) полным перебором в памяти, ${n * 64 / 1_000_000} МБ: " +
            "среднее ${"%.2f".format(times.average() / 1e6)} мс, p50 ${pct(times, .5) / 1000} мкс, p95 ${pct(times, .95) / 1000} мкс; " +
            "кандидатов в среднем ${"%.1f".format(found.toDouble() / queryCount)}\n")
      }

      val linear = LinearHamming().also { it.build(corpus.phash) }
      val candidates = listOf<HammingIndex>(linear, BkTree(), MultiIndexHashing(3), MultiIndexHashing(4), MultiIndexHashing(6))
      println("| Индекс | порог r | построение, с | память индекса, МБ | среднее, мкс | p50, мкс | p95, мкс | p99, мкс | сравнений на запрос | ответов на запрос |")
      println("|---|---|---|---|---|---|---|---|---|---|")
      val expectedByRadius = HashMap<Int, Array<IntArray>>()
      for (index in candidates) {
        val before = usedHeap()
        val b0 = System.nanoTime()
        if (index !== linear) index.build(corpus.phash)
        val buildSeconds = (System.nanoTime() - b0) / 1e9
        val memoryMb = if (index === linear) 0.0 else (usedHeap() - before) / 1e6
        val out = IntBuf()
        for (r in RADII) {
          val results = Array(queryCount) { IntArray(0) }
          val times = LongArray(queryCount)
          var examined = 0L
          var answers = 0L
          repeat(2) { pass ->
            for (qi in 0 until queryCount) {
              val s = System.nanoTime()
              index.query(queries[qi], r, out)
              val t = System.nanoTime() - s
              if (pass == 1) {
                times[qi] = t
                examined += index.examined
                answers += out.size
                results[qi] = out.sorted()
              }
            }
          }
          if (index === linear) expectedByRadius[r] = results
          else for (qi in 0 until queryCount) {
            check(results[qi].contentEquals(expectedByRadius.getValue(r)[qi])) { "${index.name} differs from the linear scan, r=$r, query $qi" }
          }
          times.sort()
          println("| ${index.name} | $r | ${if (r == RADII[0]) "%.2f".format(buildSeconds) else ""} | ${if (r == RADII[0]) "%.1f".format(memoryMb) else ""} | " +
              "${"%.1f".format(times.average() / 1000)} | ${pct(times, .5) / 1000} | ${pct(times, .95) / 1000} | ${pct(times, .99) / 1000} | " +
              "${examined / queryCount} | ${"%.2f".format(answers.toDouble() / queryCount)} |")
        }
      }
    }
  }
}
