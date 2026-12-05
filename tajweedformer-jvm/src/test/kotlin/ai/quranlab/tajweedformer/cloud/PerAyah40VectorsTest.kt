package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.ProtectedKit
import ai.quranlab.tajweedformer.Quran
import ai.quranlab.tajweedformer.RecitedReport
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * ANALYTICS_40 22.7: how often each ayah
 * was recited. `vectors40/per_ayah_40.json` is the contract's `vectors/per_ayah_40.json` byte for byte (its SHA-256
 * pinned here, and compared with the contract's file when TJ_VECTORS40_DIR names it). Each case is replayed through
 * [Telemetry.recordTake] as the count step receives its takes, a `seal` is a send point ([Telemetry.seal]), and each
 * delta's recited fields (`ayahs`, `surah_ayahs`, `app_ayahs`, `app_surah_ayahs`, `ayah_counts`,
 * `ayah_counts_dropped`) must be the case's `expect`, as maps. Every body the SDK made passes the server's checks of
 * 22.7.4 and the sums of 22.7.2 item 7; the server's own `accepted` and `refused` bodies get the stand-in's answer
 * ([StubQlab.ayahCountsProblem]) that the server gives.
 */
@Suppress("UNCHECKED_CAST")
class PerAyah40VectorsTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-perayah-").toFile().also { dirs += it }

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    private val v: Map<String, Any?> by lazy { ProtectedKit.vector("per_ayah_40.json") }
    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel8", "tensor_g3", 14, "14"))
    private val fields: List<String> by lazy { (v["recited_fields"] as List<String>) }

    private fun copy(): ByteArray = javaClass.getResourceAsStream("/vectors40/per_ayah_40.json")!!.use { it.readBytes() }

    @Test
    fun theCopyIsTheContractsByteForByte() {
        val sha = MessageDigest.getInstance("SHA-256").digest(copy()).joinToString("") { "%02x".format(it) }
        assertEquals("the contract's per_ayah_40.json at bee56c8", "c615d8de28c503e555b0ccde8cc129f941a1954461f561e6cda236e782918b22", sha)
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "per_ayah_40.json").takeIf { it.isFile } ?: return
        assertArrayEquals(theirs.readBytes(), copy())
    }

    @Test
    fun theLimitsAreTheSdks() {
        val l = v["limits"] as Map<String, Any?>
        assertEquals((l["max_keys"] as Double).toInt(), TelemetryPayload.AYAH_KEYS_MAX)
        assertEquals((l["body_max_bytes"] as Double).toInt(), TelemetryPayload.MAX_BYTES)
        assertEquals(listOf("ayahs", "surah_ayahs", "app_ayahs", "app_surah_ayahs", "ayah_counts", "ayah_counts_dropped"), fields)
        // the table the keys are checked against is reportRecited's: 114 surahs, 6,236 ayahs
        assertEquals(6236, Quran.AYAHS.sum())
    }

    @Test
    fun everyCaseOfTheVectors() {
        val cases = v["cases"] as List<Map<String, Any?>>
        assertEquals(18, cases.size)
        for (c in cases) {
            val got = replay(c)
            val want = (c["expect"] as List<Any?>).map { it as Map<String, Any?>? }
            assertEquals("${c["name"]}: the deltas", want.size, got.size)
            for ((i, w) in want.withIndex()) assertEquals("${c["name"]}: delta $i", w, got[i])
        }
    }

    @Test
    fun theServersAnswers() {
        val s = v["server"] as Map<String, Any?>
        for (b in s["accepted"] as List<Map<String, Any?>>) assertNull("${b["name"]}", StubQlab.ayahCountsProblem(b))
        for (b in s["refused"] as List<Map<String, Any?>>) assertEquals("${b["name"]}", b["error"], StubQlab.ayahCountsProblem(b))
    }

    /** Replays [c]: each delta's recited fields, in the order the case's seals make them (null: nothing to send). */
    private fun replay(c: Map<String, Any?>): List<Map<String, Any?>?> {
        val flags = c["flags"] as Map<String, Any?>
        val events = c["events"] as List<Map<String, Any?>>
        // the clock on the last day the case names, at noon: every take's day is today or yesterday (17.6)
        val last = events.map { it["day"] as String }.maxOrNull()!!
        val now = java.time.LocalDate.parse(last).toEpochDay() * 86_400_000L + 12 * 3_600_000L
        val t = Telemetry(File(temp(), "telemetry")) { now }
        t.enabled = flags["analytics"] != false
        val metrics = flags["metrics"] as? Map<String, Any?>
        t.metric = { k -> metrics?.get(k) != false }
        val sealed = HashMap<String, ArrayDeque<Map<String, Any?>>>()
        val seen = HashSet<String>()
        val out = ArrayList<Map<String, Any?>?>()
        for (e in events) {
            val day = e["day"] as String
            when (e["event"]) {
                "take" -> {
                    val r = (e["report"] as? Map<String, Any?>)?.let { RecitedReport(n(it["surah"]), n(it["from"]), n(it["to"])) }
                    t.recordTake(TakeRecord((e["id"] as Double).toLong(), java.time.LocalDate.parse(day).toEpochDay(), r, found = e["found"] == true,
                        surah = n(e["surah"]), first = n(e["first"]), last = n(e["last"]), context = e["context"] == true, ties = n(e["ties"])))
                }
                "seal" -> {
                    // a send point seals every open day: each day's bodies wait for that day's seal events, in order
                    t.seal(ctx)
                    for (f in t.pendingReports()) if (seen.add(f.name)) {
                        sealed.getOrPut(f.name.substringBefore('.')) { ArrayDeque() }.addLast(Json.parse(f.readText()) as Map<String, Any?>)
                    }
                    out += sealed[day]?.removeFirstOrNull()?.let { recited(it) }
                }
            }
        }
        assertTrue("${c["name"]}: a body no seal of its day asked for: $sealed", sealed.values.all { it.isEmpty() })
        return out
    }

    private fun n(x: Any?): Int = (x as Number).toInt()

    /** The body's recited fields (null: none), after the checks every body of the SDK passes. */
    private fun recited(b: Map<String, Any?>): Map<String, Any?>? {
        assertNull("the server's checks of 22.7.4", StubQlab.ayahCountsProblem(b))
        val reported = (b["reported"] as? List<*>) ?: emptyList<Any?>()
        assertTrue("ayah_counts is never listed in `reported`", "ayah_counts" !in reported && "ayah_counts_dropped" !in reported)
        val counts = b["ayah_counts"] as? Map<String, Double>
        if (counts != null) {
            // 22.7.2 item 7: the counts add up to `ayahs` (less what was dropped), each surah's to at most its surah_ayahs
            val ayahs = (b["ayahs"] as Double).toLong()
            val sum = counts.values.sumOf { it.toLong() }
            val dropped = (b["ayah_counts_dropped"] as? Double)?.toLong()
            if (dropped == null) assertEquals(ayahs, sum) else assertTrue(sum + dropped <= ayahs)
            val perSurah = counts.entries.groupBy { it.key.substringBefore(':') }.mapValues { (_, l) -> l.sumOf { it.value.toLong() } }
            val surah = b["surah_ayahs"] as Map<String, Double>
            for ((s, k) in perSurah) assertTrue("surah $s: $k > ${surah[s]}", k <= (surah[s] ?: 0.0).toLong())
            // in mushaf order, as the body carries them
            val keys = counts.keys.map { it.substringBefore(':').toInt() * 1000 + it.substringAfter(':').toInt() }
            assertEquals(keys.sorted(), keys)
        }
        val m = LinkedHashMap<String, Any?>()
        for (f in fields) b[f]?.let { m[f] = it }
        return m.takeIf { it.isNotEmpty() }
    }
}
