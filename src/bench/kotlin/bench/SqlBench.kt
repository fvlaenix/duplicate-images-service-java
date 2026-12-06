package bench

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import duplicate.database.ImageHashConnector
import duplicate.database.ImageHashTable
import duplicate.database.MAX_HEIGHT
import duplicate.database.MAX_WIDTH
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.transactions.transaction
import java.lang.reflect.Method
import java.util.SplittableRandom

/**
 * Query time of the CURRENT search (the real, unchanged `ImageHashConnector.selectSimilarImageConnected`, called by
 * reflection) on a database filled with synthetic hashes; on MySQL also two candidate designs:
 * `BIT_COUNT` over a 64-bit column and multi-index hashing with 4 indexed 16-bit columns.
 */
object SqlBench {
  private const val GROUP = "bench-group"
  private const val LIMIT = 24
  private val DIM_CLASSES = listOf(
    1920 to 1080, 1280 to 720, 1024 to 1024, 800 to 600, 1080 to 1920, 2048 to 1536, 640 to 480, 1200 to 675,
    1500 to 1500, 720 to 1280, 3840 to 2160, 500 to 500, 900 to 1200, 1600 to 900, 2000 to 1333, 1000 to 1500,
    700 to 700, 1366 to 768, 1440 to 1080, 768 to 1024, 512 to 512, 1800 to 1200, 960 to 540, 1700 to 2400
  )
  private val DIM_WEIGHTS = DIM_CLASSES.indices.map { 1.0 / (it + 1) }.let { w -> w.map { it / w.sum() } }

  private fun dimOf(rnd: SplittableRandom, realistic: Boolean): Int {
    if (!realistic) return 0
    var x = rnd.nextDouble()
    for (i in DIM_WEIGHTS.indices) { x -= DIM_WEIGHTS[i]; if (x <= 0) return i }
    return DIM_WEIGHTS.size - 1
  }

  private fun dataSource(url: String, user: String, password: String, driver: String) = HikariDataSource(HikariConfig().apply {
    jdbcUrl = url; username = user; this.password = password; driverClassName = driver; maximumPoolSize = 4
  })

  fun run(kind: String, sizes: List<Int>, seed: Long, queryCount: Int, options: Map<String, String>) {
    val ds = if (kind == "h2") dataSource("jdbc:h2:mem:bench;DB_CLOSE_DELAY=-1", "sa", "", "org.h2.Driver")
    else dataSource(
      options["mysql-url"] ?: "jdbc:mysql://127.0.0.1:3307/bench?rewriteBatchedStatements=true&useSSL=false&allowPublicKeyRetrieval=true",
      "root", options["mysql-password"] ?: "bench", "com.mysql.cj.jdbc.Driver"
    )
    ds.use {
      val db = Database.connect(it)
      println("\n## Текущий SQL-поиск на ${if (kind == "h2") "H2 (в памяти)" else "MySQL 8.0 (docker)"}, seed=$seed\n")
      for (n in sizes) for (realistic in listOf(false, true)) runOne(kind, db, ds, n, seed, queryCount, realistic)
    }
  }

  private fun runOne(kind: String, db: Database, ds: HikariDataSource, n: Int, seed: Long, queryCount: Int, realistic: Boolean) {
    val scenario = if (realistic) "24 разных размера картинок (Zipf, самый частый ≈ 26%)" else "все картинки одного размера (худший случай)"
    println("\n### N = $n, $scenario\n")
    val corpus = CorpusGenerator.generate(n, seed, 0.03)
    val rnd = SplittableRandom(seed + 5)
    val dims = IntArray(n) { dimOf(SplittableRandom(seed * 13 + it), realistic) }

    transaction(db) { SchemaUtils.drop(ImageHashTable) }
    val connector = ImageHashConnector(db)
    val t0 = System.nanoTime()
    var i = 0
    while (i < n) {
      val chunk = (i until minOf(n, i + 5_000)).toList()
      transaction(db) {
        ImageHashTable.batchInsert(chunk, shouldReturnGeneratedValues = false) { id ->
          this[ImageHashTable.id] = id.toLong()
          this[ImageHashTable.group] = GROUP
          this[ImageHashTable.timestamp] = id.toLong() + 1
          this[ImageHashTable.height] = DIM_CLASSES[dims[id]].second
          this[ImageHashTable.width] = DIM_CLASSES[dims[id]].first
          for (x in 0 until MAX_WIDTH) for (y in 0 until MAX_HEIGHT) {
            this[ImageHashTable.hashes[x][y].hashColumn] = corpus.gray[id * 64 + x * 8 + y].toInt() and 0xff
          }
        }
      }
      i += chunk.size
    }
    println("Вставка $n строк: ${(System.nanoTime() - t0) / 1_000_000_000} с")
    if (kind == "mysql") {
      ds.connection.use { c -> c.createStatement().use { s ->
        s.execute("ANALYZE TABLE ${ImageHashTable.nameInDatabaseCase()}")
        s.executeQuery("SELECT data_length/1048576, index_length/1048576 FROM information_schema.tables WHERE table_schema='bench' AND table_name='${ImageHashTable.nameInDatabaseCase()}'").use { rs ->
          if (rs.next()) println("Размер таблицы: данные ${"%.0f".format(rs.getDouble(1))} МБ, индексы ${"%.0f".format(rs.getDouble(2))} МБ (8 составных индексов)")
        }
      } }
    }

    if (kind == "mysql") explainCurrentQuery(ds, n)

    val method: Method = ImageHashConnector::class.java.declaredMethods.first { it.name == "selectSimilarImageConnected" }
    method.isAccessible = true
    val timestamp = n.toLong() + 1 // all stored images are older: the worst case of the `timestamp <` filter

    // queries: half are modified copies of stored images (same size class), half are fresh pictures
    class Q(val gray: ByteArray, val dim: Int)
    val queries = (0 until queryCount).map { qi ->
      if (qi % 2 == 0) {
        val origin = rnd.nextInt(n)
        val img = Synth.variant(Synth.Kind.RECOMPRESS, Synth.coefsOf(origin, seed), rnd)
        Q(Hashing.gray8(img), dims[origin])
      } else Q(Hashing.gray8(Synth.render(Synth.coefsOf(n + qi, seed))), dimOf(rnd, realistic))
    }

    fun sqlQuery(q: Q): List<Long> {
      val hash = (0 until MAX_WIDTH).map { x -> (0 until MAX_HEIGHT).map { y -> q.gray[x * 8 + y].toInt() and 0xff } }
      @Suppress("UNCHECKED_CAST")
      return transaction(db) {
        method.invoke(connector, this, GROUP, timestamp, DIM_CLASSES[q.dim].second, DIM_CLASSES[q.dim].first, hash, LIMIT) as List<Long>
      }
    }
    fun expected(q: Q): List<Long> = (0 until n).filter { id ->
      dims[id] == q.dim && Hashing.chebyshevWithin(corpus.gray, id * 64, q.gray, 0, LIMIT)
    }.map { it.toLong() }

    // warm-up and verification: the real code must give exactly the criterion "same size and max|Δ| ≤ 24"
    queries.take(4).forEach { sqlQuery(it) }
    val times = LongArray(queries.size)
    var results = 0L
    queries.forEachIndexed { qi, q ->
      val s = System.nanoTime()
      val found = sqlQuery(q)
      times[qi] = System.nanoTime() - s
      results += found.size
      check(found.sorted() == expected(q)) { "SQL result differs from the expected criterion, query $qi" }
    }
    times.sort()
    println("Текущий алгоритм (реальный `selectSimilarImageConnected`), $queryCount запросов: среднее ${"%.1f".format(times.average() / 1e6)} мс, " +
        "p50 ${pct(times, .5) / 1_000_000} мс, p95 ${pct(times, .95) / 1_000_000} мс, макс ${times.last() / 1_000_000} мс; " +
        "кандидатов в среднем ${"%.1f".format(results.toDouble() / queries.size)}. Результаты совпали с ожидаемым критерием.")

    if (kind == "mysql" && !realistic) mysqlAlternatives(ds, corpus, n, queries.map { it.gray }, timestamp)
    transaction(db) { SchemaUtils.drop(ImageHashTable) }
  }

  /** EXPLAIN of the first of the 8 range queries of the current algorithm (the other seven look the same). */
  private fun explainCurrentQuery(ds: HikariDataSource, n: Int) {
    val table = ImageHashTable.nameInDatabaseCase()
    val ranges = ImageHashTable.columnGroups[0].joinToString(" AND ") { "`${it.hashColumn.name}` BETWEEN 100 AND 148" }
    val sql = "EXPLAIN SELECT id FROM `$table` WHERE height = 1080 AND width = 1920 AND `group` = '$GROUP' AND `timestamp` < ${n + 1} AND $ranges"
    ds.connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { rs ->
      while (rs.next()) println("EXPLAIN первого из 8 запросов: type=${rs.getString("type")}, key=${rs.getString("key")}, key_len=${rs.getString("key_len")}, " +
          "rows=${rs.getString("rows")}, filtered=${rs.getString("filtered")}, Extra=${rs.getString("Extra")}")
    } } }
  }

  private fun Long.signedLow16(shift: Int) = ((this ushr shift) and 0xFFFF).toInt()

  /** `BIT_COUNT` scan and MIH over indexed columns, on the same corpus, without the size filter (a resized copy must be found). */
  private fun mysqlAlternatives(ds: HikariDataSource, corpus: Corpus, n: Int, queryGrays: List<ByteArray>, timestamp: Long) {
    val r = 10
    ds.connection.use { c ->
      c.createStatement().use { s ->
        s.execute("DROP TABLE IF EXISTS ph_bits")
        s.execute("CREATE TABLE ph_bits (id BIGINT PRIMARY KEY, grp VARCHAR(40) NOT NULL, ts BIGINT NOT NULL, hash BIGINT NOT NULL, " +
            "s0 INT NOT NULL, s1 INT NOT NULL, s2 INT NOT NULL, s3 INT NOT NULL, KEY k_grp_ts (grp, ts), " +
            "KEY k_s0 (grp, s0), KEY k_s1 (grp, s1), KEY k_s2 (grp, s2), KEY k_s3 (grp, s3)) ENGINE=InnoDB")
      }
      val t0 = System.nanoTime()
      c.prepareStatement("INSERT INTO ph_bits VALUES (?,?,?,?,?,?,?,?)").use { ps ->
        for (id in 0 until n) {
          val h = corpus.phash[id]
          ps.setLong(1, id.toLong()); ps.setString(2, GROUP); ps.setLong(3, id + 1L); ps.setLong(4, h)
          for (j in 0 until 4) ps.setInt(5 + j, h.signedLow16(16 * j))
          ps.addBatch()
          if (id % 5_000 == 4_999) ps.executeBatch()
        }
        ps.executeBatch()
      }
      println("Вставка в ph_bits (64-битный pHash + 4 индексируемые подстроки): ${(System.nanoTime() - t0) / 1_000_000_000} с")
      c.createStatement().use { s ->
        s.execute("ANALYZE TABLE ph_bits")
        s.executeQuery("SELECT data_length/1048576, index_length/1048576 FROM information_schema.tables WHERE table_schema='bench' AND table_name='ph_bits'").use { rs ->
          if (rs.next()) println("Размер ph_bits: данные ${"%.0f".format(rs.getDouble(1))} МБ, индексы ${"%.0f".format(rs.getDouble(2))} МБ")
        }
      }

      // the query hashes are pHashes of the same pictures as the gray queries: regenerate them from the gray hash is
      // impossible, so draw query pHashes from the corpus with a few flipped bits (a near copy) or a random one
      val rnd = SplittableRandom(99)
      val qHashes = LongArray(queryGrays.size) { qi ->
        if (qi % 2 == 0) { var x = corpus.phash[rnd.nextInt(n)]; repeat(rnd.nextInt(7)) { x = x xor (1L shl rnd.nextInt(64)) }; x } else rnd.nextLong()
      }
      val linear = LinearHamming().also { it.build(corpus.phash) }
      val buf = IntBuf()
      fun expected(q: Long): List<Int> { linear.query(q, r, buf); return buf.sorted().filter { it + 1L < timestamp }.toList() }

      fun measure(title: String, sql: (Long) -> String) {
        val times = LongArray(qHashes.size)
        var found = 0L
        for (pass in 0..1) qHashes.forEachIndexed { qi, q ->
          val s = System.nanoTime()
          val ids = ArrayList<Int>()
          val text = sql(q)
          c.prepareStatement(text).use { ps ->
            for (p in 1..text.count { it == '?' }) ps.setString(p, GROUP)
            ps.executeQuery().use { rs -> while (rs.next()) ids.add(rs.getInt(1)) }
          }
          if (pass == 1) {
            times[qi] = System.nanoTime() - s
            found += ids.size
            check(ids.sorted() == expected(q)) { "$title: result differs from the linear scan, query $qi" }
          }
        }
        times.sort()
        println("$title: среднее ${"%.1f".format(times.average() / 1e6)} мс, p50 ${pct(times, .5) / 1_000_000} мс, p95 ${pct(times, .95) / 1_000_000} мс, " +
            "ответов в среднем ${"%.2f".format(found.toDouble() / qHashes.size)} (r=$r, совпало с полным перебором)")
      }

      measure("MySQL `BIT_COUNT(hash ^ ?) <= $r` по группе (полный перебор группы)") { q ->
        "SELECT id FROM ph_bits WHERE grp = ? AND ts < $timestamp AND BIT_COUNT(hash ^ ${java.lang.Long.toUnsignedString(q)}) <= $r"
      }

      // masks with at most r / 4 = 2 bits of 16: 1 + 16 + 120 = 137 values per substring
      val masks = ArrayList<Int>().also { list ->
        list.add(0)
        for (a in 0 until 16) { list.add(1 shl a); for (b in a + 1 until 16) list.add((1 shl a) or (1 shl b)) }
      }
      measure("MySQL multi-index hashing (4 × 16 бит, ${masks.size} значений на подстроку, UNION и BIT_COUNT)") { q ->
        val parts = (0 until 4).joinToString(" UNION ") { j ->
          val qk = q.signedLow16(16 * j)
          "SELECT id, hash, ts FROM ph_bits WHERE grp = ? AND s$j IN (${masks.joinToString(",") { (qk xor it).toString() }})"
        }
        "SELECT id FROM ($parts) t WHERE ts < $timestamp AND BIT_COUNT(hash ^ ${java.lang.Long.toUnsignedString(q)}) <= $r"
      }
      c.createStatement().use { it.execute("DROP TABLE ph_bits") }
    }
  }
}
