package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.AcceleratorRecords
import ai.quranlab.tajweedformer.core.Core
import ai.quranlab.tajweedformer.core.CoreException
import ai.quranlab.tajweedformer.core.LiveConditions
import ai.quranlab.tajweedformer.core.LiveConstants
import ai.quranlab.tajweedformer.core.LiveDecide
import ai.quranlab.tajweedformer.core.LiveDiagnosis
import ai.quranlab.tajweedformer.core.LiveEnd
import ai.quranlab.tajweedformer.core.LiveEngine
import ai.quranlab.tajweedformer.core.LiveHooks
import ai.quranlab.tajweedformer.core.LiveInput
import ai.quranlab.tajweedformer.core.LiveRunner
import ai.quranlab.tajweedformer.core.RawStream
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Contract 30 on Android (SDK 4.0.5, 30.11 and 30.13): live promotion through [LiveRunner], the engine-thread runner
 * of the real decide ([ai.quranlab.tajweedformer.core.LiveTake], whose vectors LiveVectorsTest replays), with stand-in
 * engines: a CPU stream and an accelerator stream that turn each 40 ms frame of audio into the token it encodes, so a
 * stand-in accelerator gives the CPU's chunks (and one that differs, other tokens). The accelerator runs on the
 * runner's own NPU thread as on a phone. Each chunk names the engine that made it (`boundary`: CPU 0, accelerator 1,
 * the failover's CPU 2), so the tests see which engine every chunk handed out came from.
 *
 * - a take that becomes ready mid-take swaps at the first pause after one window; the chunks before the swap are the
 *   CPU's, the ones after the accelerator's, nothing is handed out twice, `fromChunk` is said once; at the cap with no
 *   pause; the word bar is a pause; a replay that is not exact (a take over 30 s), at 16 and 48 kHz;
 * - `mismatch`, `mismatch_inexact`, `accel_failed` (NaN, an exception), `stalled`, `aborted`, `config_off`, `thermal`:
 *   the take stays on the CPU engine, every chunk the CPU's, and the record and the tally are as 30.6 and 30.9 say;
 * - the 2.0.2 failover after a swap: the whole take again on a CPU stream, every chunk from 0 replaced;
 * - the take's audio is let go when no build can become ready, and after an attempt that did not swap;
 * - through a Session: one `BackendChanged` with `fromChunk`, each chunk once, the Heads of `finish()` hold every chunk;
 * - the records' rules (30.6), the telemetry's `live` object (30.9), the flag (30.8) and diagnose's `live` (30.10).
 */
class LivePromotionTest : OpenChecked() {
    private val dirs = ArrayList<File>()

    @After
    fun cleanUp() {
        dirs.forEach { it.deleteRecursively() }
        LiveDiagnosis.resetForTests()
    }

    private fun temp(): File = Files.createTempDirectory("tj-live-").toFile().also { dirs += it }

    // ---------------------------------------------------------------- the stand-ins

    /** A stream of the stand-in engine: chunk i of its own input is the 8 frames (320 ms) from sample i x advance on,
     *  each frame's token the one its audio encodes (value x 100), shifted by [shift] (an engine that differs). */
    private class Stand(
        val rate: Int,
        val tag: Float,
        val shift: Int = 0,
        val nanAt: Int = -1,
        val throwAtChunk: Int = -1,
        val slowMs: Long = 0,
        /** The push that makes this chunk sleeps [hangMs] first (an accelerator call that does not come back in time). */
        val hangAtChunk: Int = -1,
        val hangMs: Long = 0,
        /** Every feed of the take's journal, of every stream, in order: this stream's [tag] and what it fed. */
        val log: MutableList<String>? = null,
    ) : RawStream {
        val adv = 320 * rate / 1000
        val frame = 40 * rate / 1000
        private var buf = FloatArray(rate)
        private var n = 0
        var made = 0
        @Volatile var closed = false
        /** The recited journal fed from this stream: the chunks it had made then, and on which thread. */
        val feeds = java.util.Collections.synchronizedList(ArrayList<Pair<Int, String>>())

        /** The units appended to the journal from this stream, and on which thread. */
        val appended = java.util.Collections.synchronizedList(ArrayList<Pair<List<Int>, String>>())

        override fun fed() {
            feeds.add(made to Thread.currentThread().name)
            log?.add("$tag:stream")
        }

        override fun feedUnits(units: IntArray) {
            appended.add(units.toList() to Thread.currentThread().name)
            log?.add("$tag:units")
        }

        override fun push(x: FloatArray, off: Int, n: Int): List<HeadValues> {
            if (this.n + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, this.n + n))
            System.arraycopy(x, off, buf, this.n, n)
            this.n += n
            val out = ArrayList<HeadValues>()
            while (this.n >= (made + 1) * adv) {
                if (made == throwAtChunk) throw CoreException(Core.E_ENGINE, 0, "qlc_stream_push")
                if (made == hangAtChunk) Thread.sleep(hangMs)
                out.add(chunk(made++, 8))
                if (slowMs > 0) Thread.sleep(slowMs)
            }
            return out
        }

        override fun finish(): List<HeadValues> {
            val left = (n - made * adv) / frame
            return if (left > 0) listOf(chunk(made++, left)) else emptyList()
        }

        fun chunk(i: Int, frames: Int): HeadValues {
            val w = HeadId.LOG_PROBS.width
            val lp = FloatArray(frames * w) { -10f }
            for (f in 0 until frames) {
                var t = Math.round(buf[i * adv + f * frame + frame / 2] * 100)
                if (t != 0 && shift != 0) t = 1 + (t + shift) % (w - 1)
                lp[f * w + t] = 0f
            }
            if (i == nanAt) lp[0] = Float.NaN
            return HeadValues(frames, mapOf(HeadId.LOG_PROBS to lp, HeadId.BOUNDARY to FloatArray(2 * frames) { tag }))
        }

        override fun close() {
            closed = true
        }
    }

    private class Eng(val acc: () -> Stand, val again: () -> Stand) : LiveEngine {
        @Volatile var isReady = false
        @Volatile var isLoading = true
        val accs = java.util.Collections.synchronizedList(ArrayList<Stand>())
        val failovers = ArrayList<String>()
        var cpuAgain: Stand? = null
        override val ready: Boolean get() = isReady
        override val loading: Boolean get() = isLoading
        override fun openAccelerator(heads: Int): RawStream = acc().also { accs.add(it) }
        override fun openCpu(heads: Int): RawStream = again().also { cpuAgain = it }
        override fun failedOver(why: String) {
            failovers.add(why)
        }
    }

    /** One take through a [LiveRunner]: [pattern] has one character a chunk, `l` a letter open at its end, `p` a pause
     *  (the blank), `b` the word bar; fed in pieces of [pieceMs], ready once [readyAt] chunks were handed out. */
    private inner class Rig(
        val rate: Int = 16_000,
        flag: Any? = null,
        acc: (Int) -> Stand = { r -> Stand(r, 1f) },
        again: (Int) -> Stand = { r -> Stand(r, 2f) },
        constants: LiveConstants = LiveConstants.RELEASED,
        audio: ai.quranlab.tajweedformer.core.TakeAudio = ai.quranlab.tajweedformer.core.TakeAudio(),
    ) {
        var clock = 1_000_000L
        var late = false
        @Volatile var conditions = LiveConditions()
        val cpu = Stand(rate, 0f)
        val eng = Eng({ acc(rate) }, { again(rate) })
        val ends = ArrayList<LiveEnd>()
        val tallies = ArrayList<Map<String, Any?>>()
        val input = LiveInput().apply { source = "realtime" }
        var left: RawStream? = null
        var closed = false
        val runner = LiveRunner(cpu, rate, 320, 0, LiveHooks("c16_l64", BAR, null, flag = { flag }, conditions = { conditions },
            ended = { ends += it }, tally = { tallies += it }, constants = constants, clock = { clock }, conditionsEveryMs = 0),
            input, eng, audio) { l -> left = l; closed = true }
        val handed = ArrayList<HeadValues>()
        val swaps = ArrayList<Int>()
        var redos = 0

        fun push(x: FloatArray, wait: Boolean = true) {
            clock += x.size * 1000L / rate
            input.takenAtMs = if (late) clock - 2_000 else clock
            got(runner.pushAudio(x, 0, x.size))
            if (wait) assertTrue("the accelerator ran what was queued", runner.awaitAccelerator(10_000))
        }

        private fun got(out: List<HeadValues>) {
            val r = runner.takeRedo()
            if (r >= 0) {
                redos++
                while (handed.size > r) handed.removeAt(handed.size - 1)
            }
            handed.addAll(out)
            runner.takeLiveSwap().let { if (it >= 0) swaps.add(it) }
        }

        fun finish() {
            got(runner.finish())
            runner.close()
        }

        fun run(pattern: String, readyAt: Int, pieceMs: Int = 160, wait: Boolean = true, each: (Rig) -> Unit = {}) {
            val audio = audio(pattern, rate)
            val piece = pieceMs * rate / 1000
            var at = 0
            while (at < audio.size) {
                if (handed.size >= readyAt) eng.isReady = true
                each(this)
                val k = minOf(piece, audio.size - at)
                push(audio.copyOfRange(at, at + k), wait)
                at += k
            }
        }

        /** The engine of chunk i as handed out (0 the CPU, 1 the accelerator, 2 the failover's CPU). */
        fun tag(i: Int): Float = handed[i][HeadId.BOUNDARY]!![0]

        fun tokens(i: Int): List<Int> = (0 until handed[i].n40).map { f -> top(handed[i][HeadId.LOG_PROBS]!!, f) }
    }

    private fun top(lp: FloatArray, f: Int): Int {
        val w = HeadId.LOG_PROBS.width
        var b = 0
        for (k in 1 until w) if (lp[f * w + k] > lp[f * w + b]) b = k
        return b
    }

    /** Each 40 ms frame holds the value of its token / 100. */
    private fun audio(pattern: String, rate: Int): FloatArray {
        val frame = 40 * rate / 1000
        val out = FloatArray(pattern.length * 8 * frame)
        for ((c, ch) in pattern.withIndex()) {
            val toks = expected(ch)
            for (f in 0 until 8) java.util.Arrays.fill(out, (c * 8 + f) * frame, (c * 8 + f + 1) * frame, toks[f] / 100f)
        }
        return out
    }

    private fun expected(ch: Char): List<Int> {
        val end = when (ch) {
            'p' -> 0
            'b' -> BAR
            else -> 8
        }
        return listOf(5, 5, 6, 6, 7, 7, end, end)
    }

    /** Every chunk once, in order, with the tokens its audio holds; those before [from] the CPU's, the rest [tagAfter]'s. */
    private fun checkHanded(r: Rig, pattern: String, from: Int, tagAfter: Float = 1f) {
        assertEquals("every chunk handed out once", pattern.length, r.handed.size)
        for (i in pattern.indices) {
            assertEquals("chunk $i's tokens", expected(pattern[i]), r.tokens(i))
            assertEquals("chunk $i's engine", if (i < from) 0f else tagAfter, r.tag(i))
        }
    }

    private fun pattern(n: Int, pauses: Set<Int>, bars: Set<Int> = emptySet()): String =
        String(CharArray(n) { i -> if (i in pauses) 'p' else if (i in bars) 'b' else 'l' })

    // ---------------------------------------------------------------- the swap

    @Test
    fun anExactReplaySwapsAtTheFirstPauseAfterItsWindow() {
        val p = pattern(40, setOf(24, 33))
        val r = Rig()
        r.run(p, readyAt = 10)
        r.finish()
        assertEquals("fromChunk said once", listOf(25), r.swaps)
        checkHanded(r, p, 25)
        val e = r.ends.single()
        assertEquals("swapped", e.outcome)
        assertTrue("the whole take was replayed", e.exact)
        assertEquals(25, e.fromChunk)
        assertNull(e.record)
        assertTrue("the CPU stream closed at the swap", r.cpu.closed)
        assertNull("nothing of the CPU engine left to keep", r.left)
        assertEquals(Backend.NPU, r.runner.backend)
        val t = r.tallies.single()
        assertEquals(1L, t["attempts"])
        assertEquals(1L, t["swapped"])
        assertNotNull(t["latency_ms"])
        assertEquals("the accelerator served chunks 25 to 39 (4.8 s)", 4.8, t["seconds_after_swap"] as Double, 1e-9)
        assertTrue("the accelerator's stream ended with the take", r.eng.accs.single().closed)
        assertEquals("swapped", LiveDiagnosis.json()!!["last"])
        assertEquals(25, LiveDiagnosis.json()!!["lastFromChunk"])
    }

    @Test
    fun withNoPauseTheSwapComesAtTheCap() {
        val p = pattern(60, emptySet())
        val r = Rig()
        r.run(p, readyAt = 5)
        r.finish()
        val from = r.swaps.single()
        // the cap: 25 chunks (8 s) from the commit's chunk on, its own included; the commit comes within a few chunks
        assertTrue("fromChunk $from", from in 5 + 25..5 + 25 + 6)
        checkHanded(r, p, from)
        assertEquals("swapped", r.ends.single().outcome)
    }

    @Test
    fun theWordBarIsAPause() {
        val p = pattern(40, emptySet(), bars = setOf(20))
        val r = Rig()
        r.run(p, readyAt = 8)
        r.finish()
        assertEquals(listOf(21), r.swaps)
        checkHanded(r, p, 21)
    }

    @Test
    fun aReplayThatIsNotExactCommitsAtItsFirstWindowAndSwaps() {
        // 44.8 s; ready after 40 s: the replay starts 30 s back (take chunk 32), compared from 33 chunks after it
        val p = pattern(140, setOf(131, 135))
        val r = Rig()
        r.run(p, readyAt = 125, pieceMs = 320)
        r.finish()
        val e = r.ends.single()
        assertEquals("swapped", e.outcome)
        assertFalse(e.exact)
        assertEquals(listOf(132), r.swaps)
        checkHanded(r, p, 132)
    }

    @Test
    fun at48kHzTheReplayAndTheSwapStayInStep() {
        // the decide's samples are 16 kHz ones; the take's audio is kept at 48 kHz: both plans line up chunk for chunk
        val p = pattern(40, setOf(24))
        val r = Rig(rate = 48_000)
        r.run(p, readyAt = 10)
        r.finish()
        assertEquals(listOf(25), r.swaps)
        checkHanded(r, p, 25)
        val q = pattern(140, setOf(131))
        val r2 = Rig(rate = 48_000)
        r2.run(q, readyAt = 125, pieceMs = 320)
        r2.finish()
        assertFalse(r2.ends.single().exact)
        assertEquals(listOf(132), r2.swaps)
        checkHanded(r2, q, 132)
    }

    // ---------------------------------------------------------------- outcomes that keep the take on the CPU engine

    @Test
    fun anExactReplayOutsideTheToleranceIsAMismatch() {
        val p = pattern(40, setOf(24))
        val r = Rig(acc = { rate -> Stand(rate, 1f, shift = 1) })
        r.run(p, readyAt = 10)
        r.finish()
        assertTrue(r.swaps.isEmpty())
        checkHanded(r, p, 40)
        val e = r.ends.single()
        assertEquals("mismatch", e.outcome)
        assertEquals("disagreement", e.record)
        assertEquals(mapOf("attempts" to 1L, "mismatch" to 1L), r.tallies.single())
        assertTrue("the accelerator's stream released at once", r.eng.accs.single().closed)
        assertEquals("nothing kept after the attempt", 0, r.runner.keptSamples)
        assertNotNull("the CPU stream is kept for the next take", r.left)
    }

    @Test
    fun threeWindowsOutsideAfterAReplayThatIsNotExactAreMismatchInexact() {
        val p = pattern(175, setOf(160))
        val r = Rig(acc = { rate -> Stand(rate, 1f, shift = 1) })
        r.run(p, readyAt = 125, pieceMs = 320)
        r.finish()
        assertTrue(r.swaps.isEmpty())
        checkHanded(r, p, 175)
        val e = r.ends.single()
        assertEquals("mismatch_inexact", e.outcome)
        assertEquals("deadline_miss", e.record)
        assertFalse(e.exact)
    }

    @Test
    fun aNonFiniteChunkInTheReplayIsAccelFailed() {
        val p = pattern(40, setOf(24))
        val r = Rig(acc = { rate -> Stand(rate, 1f, nanAt = 3) })
        r.run(p, readyAt = 10)
        r.finish()
        assertTrue(r.swaps.isEmpty())
        checkHanded(r, p, 40)
        val e = r.ends.single()
        assertEquals("accel_failed", e.outcome)
        assertEquals("by_cause", e.record)
        assertEquals("non_finite", e.cause)
    }

    @Test
    fun anExceptionInTheReplayIsAccelFailed() {
        val p = pattern(40, setOf(24))
        val r = Rig(acc = { rate -> Stand(rate, 1f, throwAtChunk = 2) })
        r.run(p, readyAt = 10)
        r.finish()
        checkHanded(r, p, 40)
        assertEquals("accel_failed", r.ends.single().outcome)
        assertEquals("exception", r.ends.single().cause)
    }

    @Test
    fun aTakeLateForTwentySecondsFromTheCommitIsStalled() {
        val p = pattern(100, setOf(30, 40, 50, 60))
        val r = Rig()
        // on time when the attempt starts, then every chunk late: the swap is kept off until the stall bound
        r.run(p, readyAt = 10) { rig -> if (rig.handed.size >= 12) rig.late = true }
        r.finish()
        assertTrue("no swap in a stall", r.swaps.isEmpty())
        checkHanded(r, p, 100)
        assertEquals("stalled", r.ends.single().outcome)
        assertNull(r.ends.single().record)
    }

    @Test
    fun aTakeThatEndsDuringTheReplayAbortsIt() {
        val p = pattern(30, setOf(25))
        val r = Rig(acc = { rate -> Stand(rate, 1f, slowMs = 300) })
        r.run(p, readyAt = 20, wait = false)
        r.finish()
        assertTrue(r.swaps.isEmpty())
        checkHanded(r, p, 30)
        assertEquals("aborted", r.ends.single().outcome)
        assertEquals(mapOf("attempts" to 1L, "aborted" to 1L), r.tallies.single())
        // close() waits for the NPU thread to end: the replay's stream was made and closed, or the take ended before
        // the replay ran on that thread (it checks the cancel first) and none was ever made; never one left open
        assertTrue("the accelerator's stream is gone once the take is closed: ${r.eng.accs.size}", r.eng.accs.size <= 1 && r.eng.accs.all { it.closed })
    }

    @Test
    fun theFlagOffHoldsTheTake() {
        val p = pattern(30, setOf(20))
        val r = Rig(flag = false)
        r.run(p, readyAt = 5)
        r.finish()
        assertTrue(r.eng.accs.isEmpty())
        assertTrue(r.ends.isEmpty())
        assertEquals(mapOf("held" to "config_off"), r.tallies.single())
        checkHanded(r, p, 30)
    }

    @Test
    fun aHotPhoneHoldsTheTakeAndEndsAnAttemptThatRuns() {
        val p = pattern(30, setOf(25))
        val r = Rig()
        r.conditions = LiveConditions(thermal = "serious")
        r.run(p, readyAt = 5)
        r.finish()
        assertEquals(mapOf("held" to "thermal"), r.tallies.single())
        // a phone that gets hot during the attempt: aborted, the take on the CPU
        val r2 = Rig(acc = { rate -> Stand(rate, 1f, slowMs = 100) })
        r2.run(pattern(40, setOf(35)), readyAt = 5, wait = false) { rig -> if (rig.handed.size >= 7) rig.conditions = LiveConditions(thermal = "critical") }
        r2.finish()
        assertEquals("aborted", r2.ends.single().outcome)
        assertTrue(r2.swaps.isEmpty())
    }

    // ---------------------------------------------------------------- after the swap

    @Test
    fun aFailureAfterTheSwapRedoesTheWholeTakeOnTheCpu() {
        val p = pattern(40, setOf(24))
        // the accelerator's own chunk 32 is the take's chunk 32 (an exact replay): it throws there
        val r = Rig(acc = { rate -> Stand(rate, 1f, throwAtChunk = 32) })
        r.run(p, readyAt = 10)
        r.finish()
        assertEquals(listOf(25), r.swaps)
        assertEquals("every chunk from 0 handed out again once", 1, r.redos)
        checkHanded(r, p, 0, tagAfter = 2f)
        assertEquals(1, r.eng.failovers.size)
        assertEquals(Backend.CPU, r.runner.backend)
        val t = r.tallies.single()
        assertEquals(1L, t["swapped"])
        // the accelerator served chunks 25 to 31 before it failed: 7 x 0.32 s
        assertEquals(2.2, t["seconds_after_swap"] as Double, 1e-9)
    }

    // ---------------------------------------------------------------- the audio

    @Test
    fun theTakesAudioIsKeptOnlyWhileItCanServe() {
        // no build loading or ready: nothing kept
        val r = Rig()
        r.eng.isLoading = false
        r.push(FloatArray(5120))
        assertEquals(0, r.runner.keptSamples)
        r.finish()
        // a build loading: the whole take from its first sample, at the take's rate
        val r2 = Rig(rate = 48_000)
        r2.push(FloatArray(15_360))
        r2.push(FloatArray(15_360))
        assertEquals(30_720, r2.runner.keptSamples)
        // the load ended without a build: let go
        r2.eng.isLoading = false
        r2.push(FloatArray(15_360))
        assertEquals(0, r2.runner.keptSamples)
        r2.finish()
        // after a swap the whole take stays (the failover needs it)
        val r3 = Rig()
        r3.run(pattern(40, setOf(24)), readyAt = 10)
        assertEquals(40 * 5120, r3.runner.keptSamples)
        r3.finish()
    }

    // ---------------------------------------------------------------- the take's audio when memory runs short

    /** Blocks of [floats] floats from a platform that gives [platform] blocks and then none, and a heap that gives
     *  [heap] and then none (an OutOfMemoryError). */
    private fun shortAudio(floats: Int, platform: Int, heap: Int): ai.quranlab.tajweedformer.core.TakeAudio {
        var p = 0
        var h = 0
        return ai.quranlab.tajweedformer.core.TakeAudio(floats,
            { n -> if (++p > platform) throw java.io.IOException("ENFILE") else java.nio.ByteBuffer.allocate(n) to {} },
            { n -> if (++h > heap) throw OutOfMemoryError("test") else java.nio.ByteBuffer.allocate(n) to {} })
    }

    @Test
    fun aBlockFromTheHeapKeepsTheTakeAndItsPromotion() {
        // the platform gives no block after the second: the heap does, the take swaps as it would anyway
        val p = pattern(40, setOf(24))
        val r = Rig(audio = shortAudio(5120 * 4, platform = 2, heap = 100))
        r.run(p, readyAt = 10)
        r.finish()
        assertEquals(listOf(25), r.swaps)
        checkHanded(r, p, 25)
        assertEquals(1L, (LiveDiagnosis.json()!!["audio"] as Map<*, *>)["heapTakes"])
    }

    @Test
    fun audioThatCannotBeKeptEndsNoTakeAndNoAttemptStarts() {
        // neither the platform nor the heap gives a third block: the take goes on on the CPU engine and keeps nothing
        val p = pattern(40, setOf(24))
        val r = Rig(audio = shortAudio(5120 * 4, platform = 1, heap = 1))
        r.run(p, readyAt = 30)
        r.finish()
        checkHanded(r, p, 40)
        assertTrue("no attempt", r.eng.accs.isEmpty())
        assertTrue(r.ends.isEmpty())
        assertEquals(0, r.runner.keptSamples)
        val audio = LiveDiagnosis.json()!!["audio"] as Map<*, *>
        assertEquals(1L, audio["droppedTakes"])
        assertEquals("IOException, then OutOfMemoryError on the heap", audio["lastDropped"])
    }

    @Test
    fun audioThatCannotBeKeptDuringAnAttemptEndsIt() {
        // the attempt starts at chunk 5 (its replay has its own copy); the blocks run out at chunk 16: aborted
        val p = pattern(40, setOf(38))
        val r = Rig(acc = { rate -> Stand(rate, 1f, slowMs = 200) }, audio = shortAudio(5120 * 8, platform = 1, heap = 1))
        r.run(p, readyAt = 5, wait = false)
        r.finish()
        assertTrue(r.swaps.isEmpty())
        checkHanded(r, p, 40)
        assertEquals("aborted", r.ends.single().outcome)
        assertTrue(r.ends.single().detail, r.ends.single().detail.contains("could not be kept"))
        assertTrue(r.eng.accs.all { it.closed })
        assertEquals(1L, (LiveDiagnosis.json()!!["audio"] as Map<*, *>)["droppedTakes"])
    }

    // ---------------------------------------------------------------- through a Session

    @Test
    fun aSessionSaysTheSwapOnceAndHandsOutEachChunkOnce() = runBlocking {
        val dir = temp()
        val files = TestKit.v4Files()
        TestKit.writeDecoded(dir, files, TestKit.sign(TestKit.manifest(files)))
        val eng = Eng({ Stand(16_000, 1f) }, { Stand(16_000, 2f) })
        var runner: LiveRunner? = null
        val engine = object : TajweedEngine {
            override val chunkMs: Int get() = 320
            override fun createStream(): TajweedEngineStream = throw UnsupportedOperationException()
            override fun createStream(heads: Set<HeadId>, accelerator: Boolean, input: LiveInput): TajweedEngineStream =
                LiveRunner(Stand(16_000, 0f), 16_000, 320, 0, LiveHooks("c16_l64", BAR, null), input, eng) {}.also { runner = it }
            override fun close() {}
        }
        val m = TajweedModel.of(ModelFolder.open(dir, TestKit.verifier), ModelHost(verifier = TestKit.verifier, engine = { _, _, _ -> engine }))
        try {
            withTimeout(60_000) {
                val s = m.session(TajweedSessionOptions(heads = listOf("log_probs", "boundary")))
                val chunks = ArrayList<TajweedChunk>()
                val events = ArrayList<TajweedEvent>()
                val jc = launch { s.chunks.collect { chunks.add(it) } }
                val je = launch { s.events.collect { events.add(it) } }
                val p = pattern(40, setOf(24))
                val a = audio(p, 16_000)
                var at = 0
                var pushes = 0
                while (at < a.size) {
                    if (++pushes > 20) eng.isReady = true
                    s.push(a.copyOfRange(at, at + 2560))
                    at += 2560
                    runner?.awaitAccelerator(10_000)
                }
                val heads = s.finish()
                jc.join()
                je.join()
                val changed = events.filterIsInstance<TajweedEvent.BackendChanged>()
                assertEquals("one BackendChanged", 1, changed.size)
                assertEquals(25, changed.single().fromChunk)
                assertEquals(TajweedBackend.Kind.ACCELERATOR, changed.single().backend.kind)
                val real = chunks.filter { it.heads.raw.n40 > 0 }
                assertEquals("each chunk once, in order", (0 until 40).toList(), real.map { it.index })
                for (c in real) assertEquals("chunk ${c.index}", if (c.index < 25) TajweedBackend.Kind.CPU else TajweedBackend.Kind.ACCELERATOR, c.backend.kind)
                assertEquals("the Heads of finish() hold every chunk once", 40 * 8, heads.raw.n40)
            }
        } finally {
            m.close()
        }
    }

    @Test
    fun aTakeTheEngineFallsBehindOnIsInAStall() = runBlocking {
        // 30.1 by the audio's schedule: a clip at real-time pace whose CPU engine needs 450 ms for 320 ms of audio hands
        // out every chunk late (the feeder is held by the engine, so the time of its calls would look on time)
        val dir = temp()
        val files = TestKit.v4Files()
        TestKit.writeDecoded(dir, files, TestKit.sign(TestKit.manifest(files)))
        val eng = Eng({ Stand(16_000, 1f) }, { Stand(16_000, 2f) })
        val tallies = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val engine = object : TajweedEngine {
            override val chunkMs: Int get() = 320
            override fun createStream(): TajweedEngineStream = throw UnsupportedOperationException()
            override fun createStream(heads: Set<HeadId>, accelerator: Boolean, input: LiveInput): TajweedEngineStream =
                LiveRunner(Stand(16_000, 0f, slowMs = 450), 16_000, 320, 0, LiveHooks("c16_l64", BAR, null, tally = { tallies += it }), input, eng) {}
            override fun close() {}
        }
        val m = TajweedModel.of(ModelFolder.open(dir, TestKit.verifier), ModelHost(verifier = TestKit.verifier, engine = { _, _, _ -> engine }))
        try {
            withTimeout(60_000) {
                val ready = Thread { Thread.sleep(1_500); eng.isReady = true }.apply { start() }
                val s = m.listen(audio(pattern(12, setOf(5, 9)), 16_000), 16_000, TajweedSessionOptions(pace = TajweedSessionOptions.Pace.REAL_TIME))
                s.chunks.toList()
                s.finish()
                ready.join()
            }
            assertTrue("no attempt in a stall", eng.accs.isEmpty())
            assertEquals(mapOf("held" to "stall"), tallies.single())
        } finally {
            m.close()
        }
    }

    // ---------------------------------------------------------------- the record, the telemetry, the flag, diagnose

    @Test
    fun theRecordFollowsTheFailoversRules() {
        val r = AcceleratorRecords(File(temp(), "accel.json"))
        val key = "b:npu:exynos2600:c16_l64"
        val h = 3_600_000L
        r.end(key, AcceleratorRecords.PASSED, extra = mapOf("dispatch" to "lib:1:1"))
        // a disagreement: demoted for 6 h, the pass kept (no golden test after it)
        assertEquals("demoted", r.liveTrouble(key, "disagreement", 0))
        assertTrue(r.held(key, "4.0.5", "os", 5 * h))
        assertFalse(r.held(key, "4.0.5", "os", 6 * h))
        assertTrue(r.passedWith(key, "lib:1:1"))
        // the counts survive a prepare and its verdict
        assertTrue(r.begin(key, "lib:1:1"))
        r.end(key, AcceleratorRecords.PASSED, extra = mapOf("dispatch" to "lib:1:1"))
        // a second one: off for good
        assertEquals("failed", r.liveTrouble(key, "disagreement", 7 * h))
        assertTrue(r.blocked(key))
        // misses of 3 takes within 24 h demote; older ones do not count
        val k2 = "b:npu:exynos2600:c24_l72"
        r.end(k2, AcceleratorRecords.PASSED)
        assertNull(r.liveTrouble(k2, "deadline_miss", 0))
        assertNull(r.liveTrouble(k2, "deadline_miss", 25 * h))
        assertNull(r.liveTrouble(k2, "deadline_miss", 26 * h))
        assertFalse(r.held(k2, "4.0.5", "os", 26 * h))
        assertEquals("demoted", r.liveTrouble(k2, "deadline_miss", 27 * h))
        assertTrue(r.held(k2, "4.0.5", "os", 28 * h))
        // NaN or out of range: off for good; an exception: this process only
        val k3 = "b:npu:tensor_g5:c16_l64"
        r.end(k3, AcceleratorRecords.PASSED)
        assertEquals("process", r.liveTrouble(k3, "exception", 0))
        assertFalse(r.blocked(k3))
        assertEquals("failed", r.liveTrouble(k3, "out_of_range", 0))
        assertTrue(r.blocked(k3))
    }

    @Test
    fun theTelemetryCarriesTheDaysLiveObject() {
        val dir = File(temp(), "telemetry")
        var now = 20_000L * 86_400_000L + 3_600_000L
        val ctx = ai.quranlab.tajweedformer.cloud.TelemetryContext(ai.quranlab.tajweedformer.cloud.AppIdentity("org.example.recite", "1.0"),
            ai.quranlab.tajweedformer.cloud.DeviceProfile("SM-S942B", "exynos2600", 36, "16"))
        val before = ai.quranlab.tajweedformer.cloud.Promo.sendLive
        ai.quranlab.tajweedformer.cloud.Promo.sendLive = true
        try {
            val t = ai.quranlab.tajweedformer.cloud.Telemetry(dir) { now }
            t.liveTally("4.0.0", "c16_l64", "b1", mapOf("attempts" to 1L, "swapped" to 1L, "latency_ms" to "le_2000", "seconds_after_swap" to 41.2))
            t.liveTally("4.0.0", "c16_l64", "b1", mapOf("attempts" to 1L, "mismatch" to 1L))
            t.liveTally("4.0.0", "c16_l64", "b2", mapOf("held" to "thermal"))
            @Suppress("UNCHECKED_CAST")
            fun entries(day: Map<String, Any?>) = (day["promotions"] as List<Map<String, Any?>>).associateBy { it["build"] }
            val day = t.peek(ctx)!!
            val b1 = entries(day)["b1"]!!["live"] as Map<*, *>
            // the body as it is sent (every number a Double once written)
            assertEquals(mapOf("attempts" to 2.0, "swapped" to 1.0, "latency_ms" to mapOf("le_2000" to 1.0), "seconds_after_swap" to 41.2,
                "mismatch" to 1.0), b1)
            assertEquals("an entry with only held is sent", mapOf("held" to mapOf("thermal" to 1.0), "attempts" to 0.0), entries(day)["b2"]!!["live"])
            assertEquals("whole numbers on the wire", true, Json.write(b1).contains("\"attempts\":2"))
            for (e in entries(day).values) assertNull(LiveDecide.liveProblem(e["live"]))
            // the day file keeps it whole: read again, the same day
            val again = ai.quranlab.tajweedformer.cloud.Telemetry(dir) { now }
            assertEquals(Json.write(day["promotions"]), Json.write(again.peek(ctx)!!["promotions"]))
            // never sent from an SDK before 4.0.5 (the server refuses the whole delta then)
            ai.quranlab.tajweedformer.cloud.Promo.sendLive = false
            @Suppress("UNCHECKED_CAST")
            val off = (again.peek(ctx)?.get("promotions") as? List<Map<String, Any?>>).orEmpty()
            assertTrue(off.none { it.containsKey("live") })
            assertTrue("an entry left with its names only is not sent", off.none { it["build"] == "b2" })
        } finally {
            ai.quranlab.tajweedformer.cloud.Promo.sendLive = before
        }
    }

    @Test
    fun onlyFalseTurnsItOff() {
        val f = ai.quranlab.tajweedformer.cloud.RemoteConfig.Flags
        assertEquals(false, f.parse(mapOf("live_promotion" to false)).livePromotion)
        assertNull(f.parse(emptyMap<String, Any?>()).livePromotion)
        assertFalse(LiveDecide.configValue(f.parse(mapOf("live_promotion" to false)).livePromotion))
        assertTrue(LiveDecide.configValue(f.parse(emptyMap<String, Any?>()).livePromotion))
        assertTrue(LiveDecide.configValue(f.parse(mapOf("live_promotion" to "no")).livePromotion))
    }

    @Test
    fun diagnoseSaysTheLastAttempt() {
        assertNull(LiveDiagnosis.json())
        LiveDiagnosis.started()
        assertEquals(mapOf("attempts" to 1L, "swaps" to 0L, "last" to "running"), LiveDiagnosis.json())
        LiveDiagnosis.ended("swapped", 41)
        LiveDiagnosis.started()
        LiveDiagnosis.ended("aborted", null)
        assertEquals(mapOf("attempts" to 2L, "swaps" to 1L, "last" to "aborted", "lastFromChunk" to 41), LiveDiagnosis.json())
    }

    companion object {
        /** The stand-ins' word bar. */
        const val BAR = 3
    }
    /**
     * The recited journal of a live-promoted take (the Apple SDK feeds only its CPU stream). Up
     * to the swap the CPU stream feeds it; from the swap the accelerator's stream does, on the accelerator's thread
     * (never the audio's), and its last feed covers the whole take: the take's units after the swap reach the journal.
     */
    @Test
    fun theJournalIsFedFromTheAcceleratorAfterTheSwap() {
        val p = pattern(40, setOf(24, 33))
        val r = Rig()
        r.run(p, readyAt = 10)
        r.finish()
        assertEquals(listOf(25), r.swaps)
        val acc = r.eng.accs.single()
        assertTrue("the accelerator's stream fed the journal after the swap", acc.feeds.isNotEmpty())
        assertTrue("on the accelerator's thread: ${acc.feeds.map { it.second }.toSet()}", acc.feeds.all { it.second == "tajweedformer-npu" })
        assertEquals("its last feed has every chunk of the take", 40, acc.feeds.last().first)
        assertTrue("the CPU stream fed up to the swap only", r.cpu.feeds.isNotEmpty() && r.cpu.feeds.last().first <= 25 + 1)
    }

    /** CTC greedy units of tokens, from [prev] on: repeats collapsed, blanks (0) dropped. */
    private fun units(tokens: List<Int>, prev: Int): List<Int> {
        val out = ArrayList<Int>()
        var last = prev
        for (t in tokens) {
            if (t != last && t != 0) out.add(t)
            last = t
        }
        return out
    }

    /**
     * After a replay that is not the whole take (a take over 30 s: the accelerator's stream holds
     * the ring's last 30 s only), the accelerator's transcript never replaces the journal's, which would lose the take's
     * start. The CPU stream's units stay up to the swap, and the accelerator's units of the chunks after the CPU stream's
     * last fed chunk are appended, on the accelerator's thread.
     */
    @Test
    fun aReplayThatIsNotExactKeepsTheCpuUnitsAndAppendsTheAcceleratorsAfter() {
        val p = pattern(140, setOf(131, 135))
        val r = Rig()
        r.run(p, readyAt = 125, pieceMs = 320)
        r.finish()
        assertFalse(r.ends.single().exact)
        assertEquals(listOf(132), r.swaps)
        val acc = r.eng.accs.single()
        assertTrue("the accelerator's transcript never replaced the journal's: ${acc.feeds}", acc.feeds.isEmpty())
        val cpuThrough = r.cpu.feeds.last().first - 1
        assertTrue("the CPU stream fed up to the swap: $cpuThrough", cpuThrough in 131..132)
        assertTrue("on the accelerator's thread", acc.appended.isNotEmpty() && acc.appended.all { it.second == "tajweedformer-npu" })
        val tokens = (cpuThrough + 1 until p.length).flatMap { expected(p[it]) }
        assertEquals("the units of every chunk after the CPU's, once", units(tokens, expected(p[cpuThrough]).last()), acc.appended.flatMap { it.first })
    }

    /** After an exact replay the accelerator's transcript (the whole take) is the journal's from the swap on; nothing is
     *  appended. */
    @Test
    fun anExactReplayFeedsTheAcceleratorsTranscript() {
        val p = pattern(40, setOf(24, 33))
        val r = Rig()
        r.run(p, readyAt = 10)
        r.finish()
        assertTrue(r.ends.single().exact)
        val acc = r.eng.accs.single()
        assertTrue(acc.feeds.isNotEmpty())
        assertTrue("nothing appended", acc.appended.isEmpty())
    }

    /**
     * An accelerator call that does not come back in time fails over to the CPU (a deadline)
     * after the swap; when it does come back, its stream feeds nothing: the failover's CPU stream is the journal's from
     * then on.
     */
    @Test
    fun aLateAcceleratorCallFeedsNothingAfterADeadlineFailover() {
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        val p = pattern(40, setOf(24, 33))
        val r = Rig(acc = { rate -> Stand(rate, 1f, hangAtChunk = 30, hangMs = 4_000, log = log) }, again = { rate -> Stand(rate, 2f, log = log) })
        r.run(p, readyAt = 10)
        r.finish()
        val again = r.eng.cpuAgain
        assertNotNull("failed over", again)
        assertTrue(r.eng.failovers.isNotEmpty())
        val acc = r.eng.accs.single()
        assertTrue("the hung call came back", r.runner.awaitAccelerator(10_000))
        val until = System.currentTimeMillis() + 6_000
        while (!acc.closed && System.currentTimeMillis() < until) Thread.sleep(20)
        val firstCpu = log.indexOfFirst { it.startsWith("2.0") }
        assertTrue("the failover's CPU stream fed: $log", firstCpu >= 0)
        assertTrue("no accelerator feed after it: $log", log.drop(firstCpu).none { it.startsWith("1.0") })
    }

    /** A failover after the swap feeds from the CPU stream from there on. */
    @Test
    fun aFailoverAfterTheSwapFeedsFromTheCpuAgain() {
        val p = pattern(40, setOf(24, 33))
        val r = Rig(acc = { rate -> Stand(rate, 1f, throwAtChunk = 32) })
        r.run(p, readyAt = 10)
        r.finish()
        val again = r.eng.cpuAgain
        assertNotNull("failed over", again)
        assertTrue("the CPU stream of the failover feeds", again!!.feeds.isNotEmpty())
        assertEquals("with every chunk of the take at the end", 40, again.feeds.last().first)
    }
}
