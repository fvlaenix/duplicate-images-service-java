package bench

/** Growable list of ints without boxing. */
class IntBuf(capacity: Int = 64) {
  var data = IntArray(capacity)
  var size = 0
  fun add(v: Int) {
    if (size == data.size) data = data.copyOf(size * 2)
    data[size++] = v
  }
  fun clear() { size = 0 }
  fun sorted(): IntArray = data.copyOf(size).also { it.sort() }
}

/** Exact search of all hashes within Hamming distance `r`. All implementations must return the same set. */
interface HammingIndex {
  val name: String
  fun build(hashes: LongArray)
  fun query(q: Long, r: Int, out: IntBuf)

  /** How many hashes the last query had to compare (a measure of the work done). */
  val examined: Int
}

class LinearHamming : HammingIndex {
  override val name = "scan"
  private var h = LongArray(0)
  override var examined = 0
    private set

  override fun build(hashes: LongArray) { h = hashes }

  override fun query(q: Long, r: Int, out: IntBuf) {
    out.clear()
    val h = h
    for (i in h.indices) if (java.lang.Long.bitCount(h[i] xor q) <= r) out.add(i)
    examined = h.size
  }
}

/**
 * BK-tree in flat arrays: a node is a hash index, children are a linked list keyed by the distance to the parent.
 * About 17 bytes per hash.
 */
class BkTree : HammingIndex {
  override val name = "bk-tree"
  private var h = LongArray(0)
  private var firstChild = IntArray(0)
  private var nextSibling = IntArray(0)
  private var edge = ByteArray(0)
  private var stack = IntArray(1024)
  override var examined = 0
    private set

  override fun build(hashes: LongArray) {
    val n = hashes.size
    h = hashes
    firstChild = IntArray(n) { -1 }
    nextSibling = IntArray(n) { -1 }
    edge = ByteArray(n)
    for (i in 1 until n) {
      var cur = 0
      while (true) {
        val d = java.lang.Long.bitCount(h[i] xor h[cur])
        var c = firstChild[cur]
        while (c != -1 && edge[c].toInt() != d) c = nextSibling[c]
        if (c == -1) {
          edge[i] = d.toByte()
          nextSibling[i] = firstChild[cur]
          firstChild[cur] = i
          break
        }
        cur = c
      }
    }
  }

  override fun query(q: Long, r: Int, out: IntBuf) {
    out.clear()
    if (h.isEmpty()) return
    var sp = 0
    stack[sp++] = 0
    var visited = 0
    while (sp > 0) {
      val node = stack[--sp]
      visited++
      val d = java.lang.Long.bitCount(h[node] xor q)
      if (d <= r) out.add(node)
      var c = firstChild[node]
      while (c != -1) {
        val e = edge[c].toInt()
        if (e >= d - r && e <= d + r) {
          if (sp == stack.size) stack = stack.copyOf(sp * 2)
          stack[sp++] = c
        }
        c = nextSibling[c]
      }
    }
    examined = visited
  }
}

/**
 * Multi-index hashing (Norouzi et al.): the 64 bits are cut into [m] substrings, each has an exact-match table.
 * If two hashes differ in at most r bits, they differ in at most r / m bits in one of the substrings.
 * Tables are in CSR layout (offsets + ids): about 4 * m bytes per hash.
 */
class MultiIndexHashing(private val m: Int) : HammingIndex {
  override val name = "mih-$m"
  private val shift = IntArray(m)
  private val width = IntArray(m)
  private var h = LongArray(0)
  private lateinit var offsets: Array<IntArray>
  private lateinit var ids: Array<IntArray>
  private var seen = IntArray(0)
  private var stamp = 0
  private val masksByRadius = HashMap<Pair<Int, Int>, IntArray>()
  override var examined = 0
    private set

  init {
    var pos = 0
    for (j in 0 until m) {
      width[j] = 64 / m + if (j < 64 % m) 1 else 0
      shift[j] = pos
      pos += width[j]
    }
  }

  private fun key(x: Long, j: Int): Int = ((x ushr shift[j]) and ((1L shl width[j]) - 1)).toInt()

  /** All bit masks of the given width with at most [radius] bits set. */
  private fun masks(width: Int, radius: Int): IntArray = masksByRadius.getOrPut(width to radius) {
    val list = IntBuf()
    fun rec(start: Int, left: Int, mask: Int) {
      list.add(mask)
      if (left == 0) return
      for (bit in start until width) rec(bit + 1, left - 1, mask or (1 shl bit))
    }
    rec(0, radius, 0)
    list.sorted()
  }

  override fun build(hashes: LongArray) {
    h = hashes
    seen = IntArray(h.size)
    offsets = Array(m) { j -> IntArray((1 shl width[j]) + 1) }
    ids = Array(m) { IntArray(h.size) }
    for (j in 0 until m) {
      val off = offsets[j]
      for (x in h) off[key(x, j) + 1]++
      for (k in 1 until off.size) off[k] += off[k - 1]
      val fill = off.copyOf()
      for (i in h.indices) ids[j][fill[key(h[i], j)]++] = i
    }
  }

  override fun query(q: Long, r: Int, out: IntBuf) {
    out.clear()
    stamp++
    var candidates = 0
    val radius = r / m
    for (j in 0 until m) {
      val qk = key(q, j)
      val off = offsets[j]
      val idj = ids[j]
      for (mask in masks(width[j], radius)) {
        val k = qk xor mask
        for (p in off[k] until off[k + 1]) {
          val id = idj[p]
          if (seen[id] == stamp) continue
          seen[id] = stamp
          candidates++
          if (java.lang.Long.bitCount(h[id] xor q) <= r) out.add(id)
        }
      }
    }
    examined = candidates
  }
}
