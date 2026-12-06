package bench

import java.util.SplittableRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Synthetic "photo-like" pictures for the benchmark (no real data is used).
 *
 * A picture is a 32x32 gray image generated from random low-frequency DCT coefficients with a 1/f spectrum
 * (the standard model of natural images), a random mean brightness and a log-normal contrast. So, like in real life,
 * a part of the pictures is low-contrast and is "similar" to many others by a plain pixel comparison.
 * Because the field is a sum of cosines, it can be evaluated on a shifted/scaled grid, which models crops.
 *
 * Known limits (see the document): there are no clusters of unrelated-but-alike pictures (memes, screenshots,
 * same series of an artist) that exist in a real Discord archive, so candidate counts here are optimistic.
 */
object Synth {
  const val G = 32          // size of the canonical grid
  const val K = 16          // number of frequencies used per axis
  const val GRAY_SIDE = 8   // the current hash is 8x8 gray pixels

  /** Orthonormal DCT-II basis, `basis[u][x]`, for the regular grid. */
  private val regularBasis: Array<DoubleArray> = basis(0.0)

  /** `K x G` cosine basis evaluated at positions shifted by [offset] pixels from each border (a crop). */
  fun basis(offset: Double): Array<DoubleArray> = Array(K) { u ->
    DoubleArray(G) { x ->
      val pos = offset + (x + 0.5) * (G - 2 * offset) / G
      cos(PI * pos * u / G) * (if (u == 0) sqrt(1.0 / G) else sqrt(2.0 / G))
    }
  }

  private val cropBasis1 = basis(1.0)   // ~3% from each side
  private val cropBasis2 = basis(2.5)   // ~8% from each side

  fun gauss(r: SplittableRandom): Double {
    var u: Double
    do { u = r.nextDouble() } while (u == 0.0)
    return sqrt(-2.0 * ln(u)) * cos(2 * PI * r.nextDouble())
  }

  /** Coefficients `c[u * K + v]` (u - vertical frequency, v - horizontal) of one random picture. */
  fun randomCoefs(r: SplittableRandom): DoubleArray {
    val c = DoubleArray(K * K)
    var energy = 0.0
    for (u in 0 until K) for (v in 0 until K) {
      if ((u == 0 && v == 0) || u + v > K - 1) continue
      val x = gauss(r) / sqrt((u * u + v * v).toDouble())
      c[u * K + v] = x
      energy += x * x
    }
    // FLAT_RATE of the pictures are almost flat (dark/light backgrounds, screenshots, solid fills)
    val flat = r.nextDouble() < FLAT_RATE
    val std = if (flat) 1.0 + 7.0 * r.nextDouble() else exp(ln(45.0) + 0.55 * gauss(r)).coerceIn(6.0, 120.0)
    val scale = std * G / sqrt(energy)
    for (i in c.indices) c[i] *= scale
    val mean = if (flat) doubleArrayOf(20.0, 128.0, 235.0)[r.nextInt(3)] + 10 * gauss(r) else 40 + 175 * r.nextDouble()
    c[0] = mean.coerceIn(5.0, 250.0) * G
    return c
  }

  const val FLAT_RATE = 0.05
  const val FLAT_STD = 8.0

  /** Standard deviation of the pixels of the picture with the coefficients [c]. */
  fun stdOf(c: DoubleArray): Double {
    var e = 0.0
    for (i in 1 until c.size) e += c[i] * c[i]
    return sqrt(e) / G
  }

  fun render(c: DoubleArray, b: Array<DoubleArray> = regularBasis): DoubleArray {
    val tmp = DoubleArray(K * G)
    for (u in 0 until K) for (v in 0 until K) {
      val coef = c[u * K + v]
      if (coef == 0.0) continue
      val bv = b[v]
      for (x in 0 until G) tmp[u * G + x] += coef * bv[x]
    }
    val out = DoubleArray(G * G)
    for (u in 0 until K) {
      val bu = b[u]
      for (y in 0 until G) {
        val w = bu[y]
        val row = y * G
        for (x in 0 until G) out[row + x] += w * tmp[u * G + x]
      }
    }
    for (i in out.indices) out[i] = Math.rint(out[i]).coerceIn(0.0, 255.0)
    return out
  }

  enum class Kind(val title: String, val resizesPicture: Boolean = false) {
    RECOMPRESS("Перекодирование (шум σ=3)"),
    BRIGHT_20("Яркость +20"),
    BRIGHT_40("Яркость +40"),
    CONTRAST_LOW("Контраст ×0.7"),
    CONTRAST_HIGH("Контраст ×1.3"),
    RESIZE("Ресайз (другой размер, шум интерполяции σ=1.5)", resizesPicture = true),
    CROP_3("Кадрирование ~3% с каждой стороны", resizesPicture = true),
    CROP_8("Кадрирование ~8% с каждой стороны", resizesPicture = true),
    WATERMARK("Водяной знак (плашка 8×6 из 1024 пикселей)"),
  }

  fun variant(kind: Kind, c: DoubleArray, r: SplittableRandom): DoubleArray {
    return when (kind) {
      Kind.RECOMPRESS -> noise(render(c), 3.0, r)
      Kind.BRIGHT_20 -> render(c).also { shift(it, 20.0) }
      Kind.BRIGHT_40 -> render(c).also { shift(it, 40.0) }
      Kind.CONTRAST_LOW -> contrast(render(c), 0.7)
      Kind.CONTRAST_HIGH -> contrast(render(c), 1.3)
      Kind.RESIZE -> noise(render(c), 1.5, r)
      Kind.CROP_3 -> noise(render(c, cropBasis1), 1.0, r)
      Kind.CROP_8 -> noise(render(c, cropBasis2), 1.0, r)
      Kind.WATERMARK -> render(c).also { img ->
        for (y in G - 6 until G) for (x in G - 8 until G) img[y * G + x] = 255.0
      }
    }
  }

  private fun noise(img: DoubleArray, sigma: Double, r: SplittableRandom): DoubleArray {
    for (i in img.indices) img[i] = Math.rint(img[i] + sigma * gauss(r)).coerceIn(0.0, 255.0)
    return img
  }

  private fun shift(img: DoubleArray, delta: Double) {
    for (i in img.indices) img[i] = (img[i] + delta).coerceIn(0.0, 255.0)
  }

  private fun contrast(img: DoubleArray, k: Double): DoubleArray {
    val mean = img.average()
    for (i in img.indices) img[i] = Math.rint(mean + (img[i] - mean) * k).coerceIn(0.0, 255.0)
    return img
  }

  fun coefsOf(index: Int, seed: Long): DoubleArray = randomCoefs(SplittableRandom(seed * 1_000_003L + index))
}

/** All three hashes of one picture. */
class Hashes(val gray: ByteArray, val phash: Long, val dhash: Long, val p8: Long)

object Hashing {
  private const val G = Synth.G
  private val dct8: Array<DoubleArray> = Array(8) { u ->
    DoubleArray(G) { x -> cos(PI * (x + 0.5) * u / G) * (if (u == 0) sqrt(1.0 / G) else sqrt(2.0 / G)) }
  }

  private val basis8: Array<DoubleArray> = Array(8) { u ->
    DoubleArray(8) { x -> cos(PI * (x + 0.5) * u / 8) * (if (u == 0) sqrt(1.0 / 8) else sqrt(2.0 / 8)) }
  }

  /** The current hash of the service: 8x8 gray values (index `x * 8 + y`, like `hash[width][height]`). */
  fun gray8(img: DoubleArray): ByteArray {
    val out = ByteArray(64)
    val block = G / Synth.GRAY_SIDE
    for (x in 0 until 8) for (y in 0 until 8) {
      var sum = 0.0
      for (dy in 0 until block) for (dx in 0 until block) sum += img[(y * block + dy) * G + x * block + dx]
      out[x * 8 + y] = Math.rint(sum / (block * block)).toInt().toByte()
    }
    return out
  }

  /** pHash: low 8x8 DCT coefficients, bit = coefficient > median of the 63 AC ones; DC bit is always 0. */
  fun phash(img: DoubleArray): Long {
    val tmp = Array(8) { DoubleArray(G) }
    for (u in 0 until 8) for (y in 0 until G) {
      val w = dct8[u][y]
      for (x in 0 until G) tmp[u][x] += w * img[y * G + x]
    }
    val coef = DoubleArray(64)
    for (u in 0 until 8) for (v in 0 until 8) {
      var s = 0.0
      for (x in 0 until G) s += tmp[u][x] * dct8[v][x]
      coef[u * 8 + v] = s
    }
    val ac = coef.copyOfRange(1, 64).also { it.sort() }
    val median = ac[31]
    var h = 0L
    for (i in 1 until 64) if (coef[i] > median) h = h or (1L shl i)
    return h
  }

  /** dHash: 9x8 area resample, bit = left pixel brighter than the right one. */
  fun dhash(img: DoubleArray): Long {
    val w = 9
    val h = 8
    val small = Array(h) { DoubleArray(w) }
    for (oy in 0 until h) for (ox in 0 until w) {
      val x0 = ox * G.toDouble() / w
      val x1 = (ox + 1) * G.toDouble() / w
      val y0 = oy * G.toDouble() / h
      val y1 = (oy + 1) * G.toDouble() / h
      var sum = 0.0
      var area = 0.0
      var y = y0.toInt()
      while (y < y1) {
        val wy = minOf(y + 1.0, y1) - maxOf(y.toDouble(), y0)
        var x = x0.toInt()
        while (x < x1) {
          val wx = minOf(x + 1.0, x1) - maxOf(x.toDouble(), x0)
          sum += img[y * G + x] * wx * wy
          area += wx * wy
          x++
        }
        y++
      }
      small[oy][ox] = sum / area
    }
    var bits = 0L
    for (oy in 0 until h) for (ox in 0 until 8) if (small[oy][ox] > small[oy][ox + 1]) bits = bits or (1L shl (oy * 8 + ox))
    return bits
  }

  /**
   * "pHash from the stored grid": the same DCT idea, but computed from the 8x8 gray grid that the service ALREADY stores
   * (no pixels needed, so existing rows can be converted in SQL/app code without S3). 63 AC coefficients vs the median.
   */
  fun phash8(gray: ByteArray): Long {
    val coef = DoubleArray(64)
    for (u in 0 until 8) for (v in 0 until 8) {
      var s = 0.0
      for (x in 0 until 8) for (y in 0 until 8) s += (gray[x * 8 + y].toInt() and 0xff) * basis8[u][x] * basis8[v][y]
      coef[u * 8 + v] = s
    }
    val ac = coef.copyOfRange(1, 64).also { it.sort() }
    val median = ac[31]
    var h = 0L
    for (i in 1 until 64) if (coef[i] > median) h = h or (1L shl i)
    return h
  }

  fun all(img: DoubleArray): Hashes {
    val g = gray8(img)
    return Hashes(g, phash(img), dhash(img), phash8(g))
  }

  /** The pre-filter of the service: max abs difference of the 64 gray values (the SQL ranges are exactly this). */
  fun chebyshevWithin(a: ByteArray, aOff: Int, b: ByteArray, bOff: Int, limit: Int): Boolean {
    for (i in 0 until 64) {
      val d = (a[aOff + i].toInt() and 0xff) - (b[bOff + i].toInt() and 0xff)
      if (d > limit || d < -limit) return false
    }
    return true
  }
}

/** A corpus of hashes in flat arrays: `gray` is `n * 64` bytes. */
class Corpus(val n: Int, val gray: ByteArray, val phash: LongArray, val dhash: LongArray, val p8: LongArray)

object CorpusGenerator {
  /**
   * Item [i] is either a fresh picture or (with probability [plantRate]) a modified copy of a random earlier one,
   * so the archive contains some real duplicates, like the real one does.
   */
  fun item(i: Int, seed: Long, plantRate: Double): DoubleArray {
    val r = SplittableRandom(seed * 7_919L + i)
    if (i > 0 && r.nextDouble() < plantRate) {
      val source = r.nextInt(i)
      val kinds = arrayOf(Synth.Kind.RECOMPRESS, Synth.Kind.BRIGHT_20, Synth.Kind.CONTRAST_LOW, Synth.Kind.RESIZE)
      return Synth.variant(kinds[r.nextInt(kinds.size)], Synth.coefsOf(source, seed), r)
    }
    return Synth.render(Synth.coefsOf(i, seed))
  }

  fun generate(n: Int, seed: Long, plantRate: Double): Corpus {
    val gray = ByteArray(n * 64)
    val ph = LongArray(n)
    val dh = LongArray(n)
    val p8 = LongArray(n)
    java.util.stream.IntStream.range(0, n).parallel().forEach { i ->
      val img = item(i, seed, plantRate)
      val g = Hashing.gray8(img)
      System.arraycopy(g, 0, gray, i * 64, 64)
      ph[i] = Hashing.phash(img)
      dh[i] = Hashing.dhash(img)
      p8[i] = Hashing.phash8(g)
    }
    return Corpus(n, gray, ph, dh, p8)
  }
}
