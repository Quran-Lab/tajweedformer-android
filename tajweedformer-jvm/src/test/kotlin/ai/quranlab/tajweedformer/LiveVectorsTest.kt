package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.LiveAction
import ai.quranlab.tajweedformer.core.LiveConditions
import ai.quranlab.tajweedformer.core.LiveConstants
import ai.quranlab.tajweedformer.core.LiveDecide
import ai.quranlab.tajweedformer.core.LiveStartCheck
import ai.quranlab.tajweedformer.core.LiveTake
import ai.quranlab.tajweedformer.core.LiveVerdict
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Contract 30.11 (SDK 4.0.5): `live_41.json` (format 2, contract 9fa3085, byte for byte) replayed through [LiveDecide]
 * and [LiveTake]: every rule section (`start`, `replay`, `window`, `shadow`, `swap`, `record`, `config`, `telemetry`)
 * case by case, and every take of `takes` built from its `init`, its `events` fed in order, the actions after each event
 * compared with the case's `actions` (no entry: none), then the day of the takes' tallies with `day_of_the_takes`. Each
 * section fails when it reads fewer cases than the file holds, or the file fewer than the contract's 30.11 counts.
 */
class LiveVectorsTest : OpenChecked() {
    private val bytes: ByteArray by lazy { javaClass.getResourceAsStream("/steering/live_41.json")!!.use { it.readBytes() } }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any?> by lazy { Json.parse(String(bytes, Charsets.UTF_8)) as Map<String, Any?> }

    /** Every number as a Double, as [Json] reads the file (no truncation: 4.4 stays 4.4). */
    private fun num(v: Any?): Any? = when (v) {
        is Number -> v.toDouble()
        is IntArray -> v.map { it.toDouble() }
        is List<*> -> v.map { num(it) }
        is Map<*, *> -> v.entries.associate { it.key to num(it.value) }
        else -> v
    }

    @Suppress("UNCHECKED_CAST")
    private fun cases(section: String, contract: Int): List<Map<String, Any?>> {
        val cases = doc[section] as List<Map<String, Any?>>
        assertEquals("live_41.json `$section` holds $contract cases", contract, cases.size)
        return cases
    }

    private fun ints(v: Any?): IntArray = (v as List<*>).map { (it as Number).toInt() }.toIntArray()

    @Test
    fun theCopyIsTheContractsByteForByte() {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("b7416e2d914bc9deaebcfc668d1264bda33aeb20411daab8f7d7877124aa81e4", sha)
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "live_41.json").takeIf { it.isFile } ?: return
        assertArrayEquals(theirs.readBytes(), bytes)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theConstantsAreTheContracts() {
        assertEquals(2.0, doc["format"])
        val c = LiveConstants.RELEASED
        val mine = mapOf("RING_SECONDS" to c.ringSeconds, "LATEST_START_SECONDS" to c.latestStartSeconds,
            "SOURCE_LEFT_MIN_SECONDS" to c.sourceLeftMinSeconds, "SHADOW_MS" to c.shadowMs,
            "SHADOW_MIN_CHUNKS" to c.shadowMinChunks, "INEXACT_WINDOWS" to c.inexactWindows,
            "STEADY_CHUNKS" to c.steadyChunks, "PAUSE_FRAMES" to c.pauseFrames, "SWAP_CAP_MS" to c.swapCapMs,
            "STALL_WAIT_MS" to c.stallWaitMs, "BLANK" to c.blank)
        assertEquals(doc["constants"], num(mine))
        assertEquals(doc["reasons"], LiveConstants.REASONS)
        assertEquals(doc["held"], LiveConstants.HELD)
        assertEquals(doc["outcomes"], LiveConstants.OUTCOMES)
        assertEquals(doc["latency_ms"], LiveConstants.LATENCY_KEYS)
        val contexts = doc["contexts"] as Map<String, Any?>
        assertEquals(contexts.keys.toList(), LiveConstants.CONTEXTS.keys.toList())
        for ((name, row) in contexts) {
            val ms = LiveDecide.chunkMs(name)
            val table = mapOf("chunk_ms" to ms, "cache_ms" to LiveConstants.CONTEXTS.getValue(name).second,
                "advance_samples" to LiveDecide.advance(name), "shadow_chunks" to LiveDecide.shadowChunks(name),
                "swap_cap_chunks" to LiveDecide.swapCapChunks(name), "stall_wait_chunks" to LiveDecide.stallWaitChunks(name))
            assertEquals("contexts.$name", row, num(table))
        }
    }

    /** 30.2 */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun start() {
        var n = 0
        for (case in cases("start", 21)) {
            val m = case["conditions"] as Map<String, Any?>
            val s = LiveStartCheck(
                flag = m["flag"],
                appCpu = m["app_cpu"] == true,
                onCpu = m["on_cpu"] != false,
                attempted = m["attempted"] == true,
                failedOver = m["failed_over"] == true,
                conditions = LiveConditions().with(m),
                stall = m["stall"] == true,
                takeSeconds = (m["take_seconds"] as Number?)?.toDouble() ?: 0.0,
            )
            val why = LiveDecide.start(s)
            assertEquals("start ${Json.write(m)}", case["reason"], why)
            assertEquals("start ${Json.write(m)}", case["starts"], why == null)
            n++
        }
        assertEquals(21, n)
    }

    /** 30.3. The maker writes the plan over the case (`{'samples': n, **plan}`): `samples` is the replayed count, and
     *  the take's samples are `from_sample + samples`. */
    @Test
    fun replay() {
        var n = 0
        for (case in cases("replay", 8)) {
            val ctx = case["context"] as String
            val taken = (case["from_sample"] as Number).toLong() + (case["samples"] as Number).toLong()
            val p = LiveDecide.replayPlan(ctx, taken)
            assertEquals("replay $ctx $taken", listOf(case["from_sample"], case["samples"], case["first_chunk"], case["exact"]),
                num(listOf(p.fromSample, p.samples, p.firstChunk, p.exact)))
            n++
        }
        assertEquals(8, n)
    }

    /** 30.4: the first window. */
    @Test
    fun window() {
        var n = 0
        for (case in cases("window", 6)) {
            val ctx = case["context"] as String
            val p = LiveDecide.replayPlan(ctx, (case["samples"] as Number).toLong())
            val what = "window $ctx ${case["samples"]} ${case["newest_both"]}"
            assertEquals(what, case["first_chunk"], p.firstChunk.toDouble())
            assertEquals(what, case["exact"], p.exact)
            assertEquals(what, case["comparable_from"], LiveDecide.comparableFrom(p).toDouble())
            val w = LiveDecide.firstWindow(ctx, p, (case["newest_both"] as Number).toInt())
            assertEquals(what, case["window"], num(listOf(w.first, w.last)))
            n++
        }
        assertEquals(6, n)
    }

    /** 30.4: the commit rule. The windows are `true` (within), `false` (outside) or `"failed"`. */
    @Test
    fun shadow() {
        var n = 0
        for (case in cases("shadow", 9)) {
            val windows = (case["windows"] as List<*>).map {
                when (it) {
                    true -> LiveVerdict.WITHIN
                    "failed" -> LiveVerdict.FAILED
                    else -> LiveVerdict.OUTSIDE
                }
            }
            val (outcome, by) = LiveDecide.shadowOutcome(case["exact"] as Boolean, windows)
            val what = "shadow ${case["exact"]} ${Json.write(case["windows"])}"
            assertEquals(what, case["outcome"], outcome)
            assertEquals(what, case["decided_by_window"], by.toDouble())
            n++
        }
        assertEquals(9, n)
    }

    /** 30.5: one step each. */
    @Test
    fun swap() {
        var n = 0
        for (case in cases("swap", 14)) {
            val got = LiveDecide.swapStep(case["context"] as String, (case["commit_chunk"] as Number).toInt(),
                (case["chunk"] as Number).toInt(), ints(case["tail"]), case["stalled"] as Boolean, (case["word_bar"] as Number).toInt())
            assertEquals("swap ${Json.write(case)}", case["step"], got)
            n++
        }
        assertEquals(14, n)
    }

    /** 30.6 */
    @Test
    fun record() {
        var n = 0
        for (case in cases("record", 6)) {
            assertEquals("record ${case["outcome"]}", case["record"], LiveDecide.recordUpdate(case["outcome"] as String))
            n++
        }
        assertEquals(6, n)
        assertEquals((doc["record"] as List<*>).map { (it as Map<*, *>)["outcome"] }, LiveConstants.OUTCOMES)
    }

    /** 30.8 */
    @Test
    fun config() {
        var n = 0
        for (case in cases("config", 5)) {
            assertEquals("config ${Json.write(case["value"])}", case["on"], LiveDecide.configValue(case["value"]))
            n++
        }
        assertEquals(5, n)
    }

    /** 30.9: what the server refuses. */
    @Test
    fun telemetry() {
        var n = 0
        for (case in cases("telemetry", 17)) {
            assertEquals("live ${Json.write(case["live"])}", case["refused"], LiveDecide.liveProblem(case["live"]))
            n++
        }
        assertEquals(17, n)
    }

    /** 30.9: `round(x, 1)` and the tenths, where a mistake would show (a tie on the exact binary value, a sum). */
    @Test
    fun theRoundingIsPythons() {
        assertEquals(1.2, LiveDecide.round1(1.25), 0.0)
        assertEquals(0.3, LiveDecide.round1(0.1 + 0.2), 0.0)
        assertEquals(2.7, LiveDecide.round1(2.675), 0.0)
        assertEquals(4.4, LiveDecide.tenths(71_680), 0.0)
        assertEquals(0.0, LiveDecide.tenths(1_599), 0.0)
        assertEquals(0.1, LiveDecide.tenths(1_600), 0.0)
        assertNull(LiveDecide.liveProblem(mapOf("attempts" to 1L, "swapped" to 1L, "latency_ms" to mapOf("le_500" to 1L), "seconds_after_swap" to 0.3)))
    }

    /** 30.11: whole takes through one [LiveTake]; then each chunk handed out once, in order, the CPU's before
     *  `fromChunk` and the accelerator's from it; then the day of the takes. */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun everyTakeReplaysToItsActions() {
        val takes = cases("takes", 29)
        val day = LinkedHashMap<String, Any?>()
        var replayed = 0
        for (case in takes) {
            val name = case["name"] as String
            val init = case["init"] as Map<String, Any?>
            val take = LiveTake(
                context = init["context"] as String,
                wordBar = (init["word_bar"] as Number).toInt(),
                source = init["source"] as String? ?: "microphone",
                flag = init["flag"],
                appCpu = init["app_cpu"] == true,
                chunksSoFar = (init["chunks_so_far"] as Number?)?.toInt() ?: 0,
                samplesSoFar = (init["samples_so_far"] as Number?)?.toLong() ?: 0L,
                conditions = LiveConditions().with(init["conditions"] as Map<String, Any?>? ?: emptyMap()),
            )
            val events = case["events"] as List<List<Any?>>
            val want = (case["actions"] as List<List<Any?>>).associate { (it[0] as Double).toInt() to it[1] }
            assertTrue("$name: an action entry past the last event", want.keys.all { it in events.indices })
            val all = ArrayList<LiveAction>()
            for ((i, ev) in events.withIndex()) {
                val got = take.feed(ev)
                all += got
                assertEquals("$name: the actions after event $i ${Json.write(ev)}", want[i] ?: emptyList<Any?>(), got.map { num(it.json()) })
            }

            // the reference's invariants
            val emits = all.filterIsInstance<LiveAction.Emit>()
            val ks = emits.map { it.chunk }
            assertEquals("$name: a chunk handed out twice or out of order", ks.toSortedSet().toList(), ks)
            if (ks.isNotEmpty()) {
                assertEquals("$name: the first chunk handed out", (init["chunks_so_far"] as Number).toInt(), ks[0])
                assertEquals("$name: a chunk skipped", (ks[0]..ks.last()).toList(), ks)
            }
            val from = all.filterIsInstance<LiveAction.Changed>().singleOrNull()?.fromChunk
            for (e in emits) assertEquals("$name: chunk ${e.chunk}", if (from != null && e.chunk >= from) "acc" else "cpu", e.engine)
            val outcome = all.filterIsInstance<LiveAction.Outcome>().lastOrNull()?.outcome
            assertEquals("$name: a change of backend without a swap, or the reverse", from != null, outcome == "swapped")
            assertEquals("$name: the outcome", (case["expect"] as Map<String, Any?>)["outcome"], outcome)

            val tally = all.last() as LiveAction.Tally
            assertEquals("$name: the tally", (case["expect"] as Map<String, Any?>)["tally"], num(tally.tally))
            LiveDecide.addTally(day, tally.tally)
            replayed++
        }
        assertEquals(takes.size, replayed)
        assertEquals("the day of the takes", doc["day_of_the_takes"], num(day))
        assertNull(LiveDecide.liveProblem(day))
    }
}
