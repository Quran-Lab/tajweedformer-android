package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.TakeAudio
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * SDK 4.0.5: [TakeAudio], the take's audio kept in fixed blocks outside the Java heap, with blocks of
 * 1, 2, 3, 7 and 16 floats so that every path that crosses a block runs (a released build's block is a million floats,
 * which no test reaches). Appends of every length, copies of every range and piece-by-piece reads against the same
 * samples kept in one array; clear, then the same again from the first sample; every block given back exactly once.
 * Then a platform that cannot give a block (the heap takes over for it) and a heap that cannot either (nothing is kept,
 * everything given back, the reason said).
 */
class TakeAudioTest : OpenChecked() {
    /** Blocks that count what is given and given back; [failAt]: the allocations (from 1) that throw. */
    private class Counting(private val failAt: Set<Int> = emptySet(), private val error: () -> Throwable = { java.io.IOException("ENFILE") }) :
        TakeAudio.Blocks {
        var given = 0
        var freed = 0
        var calls = 0
        val live = HashSet<Int>()

        override fun allocate(bytes: Int): Pair<ByteBuffer, () -> Unit> {
            calls++
            if (calls in failAt) throw error()
            val id = ++given
            live.add(id)
            var done = false
            return ByteBuffer.allocate(bytes) to {
                assertFalse("block $id given back twice", done)
                done = true
                freed++
                live.remove(id)
            }
        }
    }

    private fun samples(n: Int, seed: Int): FloatArray = FloatArray(n) { i -> (seed * 1000 + i) / 7f }

    /** The appends [lengths] of [x] in turn, then every check against [x]'s first [total] samples. */
    private fun fill(a: TakeAudio, x: FloatArray, lengths: List<Int>): Int {
        var at = 0
        for (k in lengths) {
            assertTrue(a.append(x, at, k))
            at += k
            assertEquals(at.toLong(), a.size)
        }
        return at
    }

    private fun check(a: TakeAudio, x: FloatArray, n: Int, block: Int) {
        assertEquals(n.toLong(), a.size)
        assertEquals("blocks for $n samples of $block", (n + block - 1) / block, a.blockCount)
        // every range, its ends on and off the blocks' edges
        for (from in 0..n) for (to in from..n) {
            assertArrayEquals("block $block: $from to $to", x.copyOfRange(from, to), a.copyRange(from.toLong(), to.toLong()), 0f)
        }
        // piece by piece, every piece size, the pieces never crossing a block and covering every sample once, in order
        for (piece in 1..(n + 2)) {
            val got = ArrayList<Float>()
            a.forEachPiece(piece) { buf, k ->
                assertTrue("piece $k of $piece", k in 1..minOf(piece, block))
                for (i in 0 until k) got.add(buf[i])
            }
            assertEquals("block $block, pieces of $piece", x.copyOf(n).toList(), got)
        }
    }

    @Test
    fun tinyBlocksAcrossEveryEdge() {
        for (block in listOf(1, 2, 3, 7, 16)) {
            val c = Counting()
            val a = TakeAudio(blockFloats = block, alloc = c)
            val x = samples(200, block)
            // appends of 0, 1, a block, more than a block, and lengths that end on, before and after an edge
            val lengths = listOf(0, 1, block, block + 1, 2 * block - 1, 3, 0, 5, block * 2)
            val n = fill(a, x, lengths)
            check(a, x, n, block)
            assertEquals(0, a.heapBlocks)
            assertNull(a.failure)
            assertEquals("no block given back yet", 0, c.freed)
            // clear: every block given back once, and the audio kept again from its first sample
            val held = c.given
            a.clear()
            assertEquals(0L, a.size)
            assertEquals(0, a.blockCount)
            assertEquals(held, c.freed)
            assertTrue(c.live.isEmpty())
            val y = samples(200, block + 100)
            val m = fill(a, y, listOf(block + 2, 1, 2 * block, 7))
            check(a, y, m, block)
            a.clear()
            assertEquals("every block given back exactly once", c.given, c.freed)
            assertTrue(c.live.isEmpty())
        }
    }

    @Test
    fun anAppendOfOneSampleAtATimeAndOfOneLongPiece() {
        for (block in listOf(1, 2, 3, 7, 16)) {
            val c = Counting()
            val x = samples(50, 7 * block)
            val one = TakeAudio(blockFloats = block, alloc = c)
            fill(one, x, List(50) { 1 })
            val whole = TakeAudio(blockFloats = block, alloc = c)
            fill(whole, x, listOf(50))
            assertArrayEquals(one.copyRange(0, 50), whole.copyRange(0, 50), 0f)
            check(whole, x, 50, block)
            one.clear()
            whole.clear()
            assertEquals(c.given, c.freed)
        }
    }

    @Test
    fun aBlockThePlatformCannotGiveComesFromTheHeap() {
        for (block in listOf(1, 2, 3, 7, 16)) {
            // the platform's second and fourth blocks fail (a file handle or memory short): the heap gives those two
            val c = Counting(failAt = setOf(2, 4))
            val heap = Counting()
            val a = TakeAudio(blockFloats = block, alloc = c, fallback = heap)
            val x = samples(6 * block, block)
            val n = fill(a, x, listOf(6 * block))
            check(a, x, n, block)
            assertEquals(2, a.heapBlocks)
            assertEquals(2, heap.given)
            assertEquals(4, c.given)
            assertNull(a.failure)
            a.clear()
            assertEquals(c.given, c.freed)
            assertEquals(heap.given, heap.freed)
        }
    }

    @Test
    fun whenTheHeapCannotEitherNothingIsKeptAndTheTakeIsToldWhy() {
        for (block in listOf(1, 2, 3, 7, 16)) {
            val c = Counting(failAt = setOf(3))
            val heap = Counting(failAt = setOf(1), error = { OutOfMemoryError("test") })
            val a = TakeAudio(blockFloats = block, alloc = c, fallback = heap)
            val x = samples(5 * block, block)
            // two blocks fill; the third neither the platform nor the heap can give
            assertTrue(a.append(x, 0, 2 * block))
            assertFalse(a.append(x, 2 * block, 2 * block))
            assertEquals("everything let go", 0L, a.size)
            assertEquals(0, a.blockCount)
            assertEquals("every block given back", c.given, c.freed)
            assertEquals(0, heap.given)
            assertEquals("IOException, then OutOfMemoryError on the heap", a.failure)
        }
    }

    @Test
    fun theDefaultBlocksAreOutsideTheHeapOnTheDesktop() {
        val a = TakeAudio(blockFloats = 4)
        val x = samples(10, 3)
        assertTrue(a.append(x, 0, 10))
        assertArrayEquals(x, a.copyRange(0, 10), 0f)
        assertEquals(0, a.heapBlocks)
        a.clear()
    }
}
