package ai.quranlab.tajweedformer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The microphone's audio reaches the engine whole when the engine stalls (SDK 4.1.1).
 *
 * [Recorder] behaves as Android's AudioRecord does: audio arrives on the wall clock, a read blocks until 20 ms are
 * there, and what arrives while the recorder's buffer is full is lost. The engine stand-in takes 20 ms a 160 ms chunk
 * and stalls for [STALL_MS] on two chunks, as the Galaxy S22's engine did (1.8 s and 1.5 s).
 */
class MicBacklogTest : OpenChecked() {
    private class Recorder(val rate: Int, bufferMs: Int) {
        private val capacity = rate.toLong() * bufferMs / 1000
        private val t0 = System.nanoTime()
        private var consumed = 0L

        /** Samples that arrived while the buffer was full. */
        var lost = 0L
            private set

        private fun arrived(): Long = (System.nanoTime() - t0) / 1000 * rate / 1_000_000

        /** 20 ms; each sample is its index in what arrived, so the reader can tell a gap. */
        fun read(): FloatArray {
            val n = rate / 50
            while (true) {
                val waiting = arrived() - consumed - lost
                if (waiting > capacity) lost += waiting - capacity
                if (arrived() - consumed - lost >= n) break
                Thread.sleep(1)
            }
            val out = FloatArray(n) { (consumed + lost + it).toFloat() }
            consumed += n
            return out
        }
    }

    /** 20 ms a chunk of 160 ms, and [STALL_MS] for the chunks in [stalls]. */
    private class SlowEngine(val rate: Int, val stalls: Set<Int>) {
        private var pending = 0
        var chunks = 0
        var samples = 0L
        var gaps = 0
        private var next = 0f

        fun push(p: FloatArray, n: Int) {
            for (i in 0 until n) {
                if (p[i] != next) gaps++
                next = p[i] + 1f
            }
            samples += n
            pending += n
            while (pending >= rate * 160 / 1000) {
                pending -= rate * 160 / 1000
                Thread.sleep(if (chunks in stalls) STALL_MS else 20L)
                chunks++
            }
        }
    }

    @Test
    fun aStalledEngineLosesNoMicrophoneAudio() = runBlocking {
        val rate = 16_000
        val takeMs = 3_000L
        val stalls = setOf(4, 9)

        // SDK 4.1.0's shape: read 20 ms, run the engine on it, read again (an 80 ms recorder buffer, as it was opened)
        val before = Recorder(rate, 80)
        val inline = SlowEngine(rate, stalls)
        val end0 = System.nanoTime() + takeMs * 1_000_000
        while (System.nanoTime() < end0) {
            val b = before.read()
            inline.push(b, b.size)
        }
        assertTrue("the inline loop loses what came while the engine stalled: ${before.lost}", before.lost > rate.toLong() * STALL_MS / 1000)
        assertTrue("and the engine sees the gap", inline.gaps > 0)

        // now: the capture only reads (into the backlog), the engine takes from the backlog; the same 80 ms recorder
        val after = Recorder(rate, 80)
        val engine = SlowEngine(rate, stalls)
        val kept = MicBacklog(rate)
        val consumer = launch(Dispatchers.IO) {
            while (true) {
                val p = kept.take() ?: break
                engine.push(p.samples, p.length)
            }
        }
        val capture = async(Dispatchers.IO) {
            val end = System.nanoTime() + takeMs * 1_000_000
            var read = 0L
            while (System.nanoTime() < end) {
                val b = after.read()
                read += b.size
                kept.put(b, 0)
            }
            kept.close()
            read
        }
        val read = withTimeout(30_000) { capture.await() }
        withTimeout(30_000) { consumer.join() }
        println("capture backlog stall test: inline loop lost ${before.lost * 1000 / rate} ms of ${takeMs} ms (engine gaps ${inline.gaps}); " +
            "with the backlog lost ${after.lost * 1000 / rate} ms, the engine got $read of $read samples read")
        assertEquals("nothing arrived while the recorder was full", 0L, after.lost)
        assertEquals("the engine got every sample read", read, engine.samples)
        assertEquals("in order, with no gap", 0, engine.gaps)
        assertEquals(0L, kept.dropped.get())
        assertEquals(0L, kept.waiting)
    }

    @Test
    fun anEngineThatFellBehindCatchesUpInLargerPieces() = runBlocking {
        val kept = MicBacklog(16_000)
        for (i in 0 until 100) assertTrue(kept.put(FloatArray(320) { (i * 320 + it).toFloat() }, i.toLong()))
        val first = kept.take()!!
        assertEquals("one second at most, in whole buffers", 16_000, first.length)
        assertEquals(49L, first.takenAtMs)
        for (k in 0 until first.length) assertEquals(k.toFloat(), first.samples[k])
        val second = kept.take()!!
        assertEquals(16_000, second.length)
        assertEquals(16_000f, second.samples[0])
        kept.close()
        assertTrue("a closed backlog keeps nothing more", !kept.put(FloatArray(320), 0))
        assertNull(kept.take())
        assertEquals(32_000L, kept.captured.get())
    }

    @Test
    fun audioBeyondTheBoundIsCountedNotKept() = runBlocking {
        val kept = MicBacklog(16_000, maxMs = 100)
        for (i in 0 until 10) kept.put(FloatArray(320), i.toLong())
        assertEquals("100 ms kept", 1_600L, kept.waiting)
        assertEquals("the rest counted", 1_600L, kept.dropped.get())
        assertEquals(1_600, kept.take()!!.length)
        assertEquals(0L, kept.waiting)
    }

    private companion object {
        const val STALL_MS = 600L
    }
}
