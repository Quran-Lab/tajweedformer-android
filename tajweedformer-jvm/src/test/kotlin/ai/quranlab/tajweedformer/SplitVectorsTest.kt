package ai.quranlab.tajweedformer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contract 35.10 (SDK 4.0.5): `split_40.json` replayed through
 * [SplitDecide]: each case's decide built from its `init`, its `events` fed in order, and the actions after each event
 * compared with the case's `actions`, then the process's memory with `memory_after`. Fails when it reads fewer cases
 * than the file holds.
 */
class SplitVectorsTest : OpenChecked() {
    private val bytes: ByteArray by lazy { javaClass.getResourceAsStream("/steering/split_40.json")!!.use { it.readBytes() } }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any?> by lazy { Json.parse(String(bytes, Charsets.UTF_8)) as Map<String, Any?> }

    /** Every number as a Long (the vectors' integers), lists and maps alike. */
    private fun norm(v: Any?): Any? = when (v) {
        is Double -> v.toLong()
        is Number -> v.toLong()
        is List<*> -> v.map { norm(it) }
        is Map<*, *> -> v.entries.associate { it.key to norm(it.value) }
        else -> v
    }

    @Test
    fun theContractsCopyIsByteForByte() {
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "split_40.json").takeIf { it.isFile } ?: return
        assertArrayEquals(theirs.readBytes(), bytes)
    }

    @Test
    fun theConstantsAreTheContracts() {
        val k = norm(doc["constants"]) as Map<*, *>
        val c = SplitConstants.RELEASED
        val mine = mapOf("TICK_MS" to c.tickMs, "WARMUP_MS" to c.warmupMs, "WINDOW_MS" to c.windowMs, "ETA_MIN_MS" to c.etaMinMs,
            "LEFT_MIN" to c.leftMin, "STALL_MS" to c.stallMs, "FLOOR_BPS" to c.floorBps, "GAIN_MIN_X100" to c.gainMinX100,
            "STEAL_MIN" to c.stealMin, "STEAL_ETA_MIN_MS" to c.stealEtaMinMs, "MAX_STEALS" to c.maxSteals.toLong(),
            "MAX_HOSTS" to c.maxHosts.toLong(), "MAX_HOST_CHANGES" to c.maxHostChanges.toLong(), "ALIGN" to c.align,
            "PHONE_BOUND_MS" to c.phoneBoundMs)
        assertEquals(k, mine)
        assertEquals(norm(doc["gain_buckets_x100"]), SplitConstants.GAIN_BUCKETS_X100.toList())
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun everyCaseReplaysToItsActionsAndMemory() {
        val cases = doc["cases"] as List<Map<String, Any?>>
        assertEquals("split_40.json holds 25 cases", 25, cases.size)
        var replayed = 0
        for (case in cases) {
            val name = case["name"] as String
            val init = case["init"] as Map<String, Any?>
            val memory = SplitMemory.of(init["memory"] as? Map<*, *>)
            val d = SplitDecide(
                size = (init["size"] as Number).toLong(),
                order = (init["order"] as List<*>).map { it as String },
                noHelper = (init["no_helper"] as List<*>).map { it as String },
                shareOn = init["share_on"] as Boolean,
                memory = memory,
                conn = init["conn"] as String,
            )
            val want = (norm(case["actions"]) as List<List<Any?>>).associate { (it[0] as Long).toInt() to it[1] }
            val events = case["events"] as List<List<Any?>>
            for ((i, ev) in events.withIndex()) {
                val got = d.event(ev).map { a -> norm(a.json()) }
                val expected = want[i] ?: emptyList<Any?>()
                assertEquals("$name: the actions after event $i ${Json.write(ev)}", expected, got)
            }
            assertEquals("$name: the memory after", norm(case["memory_after"]), norm(memory.json()))
            replayed++
        }
        assertEquals(cases.size, replayed)
        assertTrue(replayed >= 25)
    }

    @Test
    fun theGainBuckets() {
        assertEquals(0, SplitConstants.gainBucket(109))
        assertEquals(1, SplitConstants.gainBucket(110))
        assertEquals(2, SplitConstants.gainBucket(130))
        assertEquals(4, SplitConstants.gainBucket(399))
        assertEquals(5, SplitConstants.gainBucket(400))
        assertEquals(5, SplitConstants.gainBucket(9999))
    }
}
