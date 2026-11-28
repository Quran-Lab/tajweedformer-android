package ai.quranlab.tajweedformer.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * A take's audio kept from its first sample, at the take's rate, for the 2.0.2 failover (the whole take again on a CPU
 * stream) and for a live promotion's replay. Kept in fixed blocks outside the Java heap where the
 * platform has such memory: a take of 20 minutes from a 48 kHz microphone is 230 MB of float samples, more than an app's
 * heap is allowed (often 256 MB), and one array that doubles as it grows would need half as much again at its last
 * copy. On Android 8.1 (API 27) and later the blocks are anonymous shared memory ([Blocks] set by the platform, see
 * AndroidPlatform); ART backs a direct buffer with an array on the Java heap, so Android 8.0 and the default keep them
 * there. The desktop JVM's direct buffers are outside its heap. [clear] lets the blocks go at once.
 *
 * Keeping the audio never ends a take: a block the platform cannot give (no file handle or memory left) is taken from
 * the Java heap instead ([heapBlocks]); when the heap cannot give one either, everything kept is let go, [append] says
 * false and [failure] says why. The caller then stops keeping (no live promotion for the take; no failover after it).
 *
 * Not thread safe: the engine thread only (a replay gets its own copy, [copyRange]).
 */
internal class TakeAudio(
    private val blockFloats: Int = BLOCK,
    private val alloc: Blocks = allocator,
    /** Where a block comes from when [alloc] cannot give one: the Java heap ([HEAP]); tests replace it. */
    private val fallback: Blocks = HEAP,
) {
    init {
        require(blockFloats > 0) { "blockFloats $blockFloats" }
    }

    private val blocks = ArrayList<FloatBuffer>()
    private val frees = ArrayList<() -> Unit>()

    /** Samples kept. */
    var size = 0L
        private set

    /** Blocks of this take taken from the heap because [alloc] could not give them. */
    var heapBlocks = 0
        private set

    /** Why the audio could not be kept (the error's class), or null. Set when [append] said false. */
    var failure: String? = null
        private set

    /** Blocks held now (tests). */
    val blockCount: Int get() = blocks.size

    /**
     * [n] samples of [x] from [off] kept after the others. False when they could not be kept: no block from the platform
     * nor from the heap. Everything kept is then let go ([clear]), [failure] says why, and nothing more should be appended.
     */
    fun append(x: FloatArray, off: Int, n: Int): Boolean {
        var at = off
        var left = n
        while (left > 0) {
            val inBlock = (size % blockFloats).toInt()
            if (inBlock == 0 && blocks.size.toLong() * blockFloats <= size) {
                val got = block() ?: return false
                blocks.add(got.first.order(ByteOrder.nativeOrder()).asFloatBuffer())
                frees.add(got.second)
            }
            val b = blocks[(size / blockFloats).toInt()]
            val k = minOf(left, blockFloats - inBlock)
            val d = b.duplicate()
            d.position(inBlock)
            d.put(x, at, k)
            at += k
            left -= k
            size += k
        }
        return true
    }

    /** One block: the platform's, else the heap's; null (everything let go, [failure] set) when neither can give one. */
    private fun block(): Pair<ByteBuffer, () -> Unit>? {
        val first = try {
            return alloc.allocate(blockFloats * 4)
        } catch (e: OutOfMemoryError) {
            e
        } catch (e: Exception) {
            e
        }
        return try {
            fallback.allocate(blockFloats * 4).also { heapBlocks++ }
        } catch (e: OutOfMemoryError) {
            failed("${first.javaClass.simpleName}, then ${e.javaClass.simpleName} on the heap")
        } catch (e: Exception) {
            failed("${first.javaClass.simpleName}, then ${e.javaClass.simpleName} on the heap")
        }
    }

    private fun failed(why: String): Pair<ByteBuffer, () -> Unit>? {
        clear()
        failure = why
        return null
    }

    /** Samples [from] to [to] as one array (a replay: 30 s at most). */
    fun copyRange(from: Long, to: Long): FloatArray {
        require(from in 0..to && to <= size) { "$from to $to of $size" }
        val n = (to - from).toInt()
        val out = FloatArray(n)
        var at = from
        var o = 0
        while (o < n) {
            val b = blocks[(at / blockFloats).toInt()]
            val inBlock = (at % blockFloats).toInt()
            val k = minOf(n - o, blockFloats - inBlock)
            val d = b.duplicate()
            d.position(inBlock)
            d.get(out, o, k)
            o += k
            at += k
        }
        return out
    }

    /** Every sample in order, [piece] at a time, through one reused array: [f] gets (array, count). */
    fun forEachPiece(piece: Int, f: (FloatArray, Int) -> Unit) {
        require(piece > 0) { "piece $piece" }
        val buf = FloatArray(piece)
        var at = 0L
        while (at < size) {
            val b = blocks[(at / blockFloats).toInt()]
            val inBlock = (at % blockFloats).toInt()
            val k = minOf(piece.toLong(), size - at, (blockFloats - inBlock).toLong()).toInt()
            val d = b.duplicate()
            d.position(inBlock)
            d.get(buf, 0, k)
            f(buf, k)
            at += k
        }
    }

    /** Every block let go; the audio can be kept again from its first sample. */
    fun clear() {
        blocks.clear()
        for (f in frees) try { f() } catch (_: Exception) {}
        frees.clear()
        size = 0
    }

    /** Where a block's bytes live: the buffer and what lets it go. */
    fun interface Blocks {
        fun allocate(bytes: Int): Pair<ByteBuffer, () -> Unit>
    }

    companion object {
        /** 4 MB a block: 21.8 s of audio at 48 kHz. */
        const val BLOCK = 1 shl 20

        /** A direct buffer: outside the heap on the desktop JVM (on Android ART keeps it on the Java heap). */
        @JvmField val DIRECT = Blocks { n -> ByteBuffer.allocateDirect(n) to {} }

        /** A block on the Java heap: what is left when the platform's memory is not. */
        @JvmField val HEAP = Blocks { n -> ByteBuffer.allocate(n) to {} }

        /** The blocks of every take (AndroidPlatform sets shared memory where the OS has it). */
        @JvmField @Volatile var allocator: Blocks = DIRECT
    }
}
