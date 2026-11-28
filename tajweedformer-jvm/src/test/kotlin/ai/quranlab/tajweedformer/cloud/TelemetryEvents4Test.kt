package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.RecitedOutcome
import ai.quranlab.tajweedformer.RecitedReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The SDK's 4.0 telemetry bodies against qlab-api's OWN validator (branch sdk4-server, `src/events2.js`): the closed
 * schema the server picks for the body's sdk_version (EVENTS4), then ruleProblem, reportedProblem and sdk4Problem
 * (17.8 and 17.9's bounds), run by node from the API's folder, read-only (`scripts/check_events4.mjs`). Set
 * QLAB_API_DIR to that worktree; skipped without it or without node. A body broken on purpose must fail, so a
 * validator that passes everything cannot pass this test.
 */
class TelemetryEvents4Test : ai.quranlab.tajweedformer.OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-e4-").toFile().also { dirs += it }

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel8", "tensor_g3", 14, "14"))
    private val day0 = 20_000L
    private var now = day0 * 86_400_000L + 10 * 3_600_000L

    private val api: File? = (System.getProperty("QLAB_API_DIR") ?: System.getenv("QLAB_API_DIR"))?.let(::File)?.takeIf { File(it, "src/events2.js").isFile }

    private fun node(): Boolean = try {
        ProcessBuilder("node", "--version").redirectErrorStream(true).start().let { it.waitFor(30, TimeUnit.SECONDS) && it.exitValue() == 0 }
    } catch (_: Exception) {
        false
    }

    /** The server's verdict on each body: null when it takes it, else its error text. */
    @Suppress("UNCHECKED_CAST")
    private fun check(bodies: List<Map<String, Any?>>): List<Pair<String, String?>> {
        val dir = temp()
        val files = bodies.mapIndexed { i, b -> File(dir, "body$i.json").also { it.writeText(Json.write(b)) } }
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "scripts/check_events4.mjs") }.first { it.isFile }
        val p = ProcessBuilder(listOf("node", script.path, api!!.path) + files.map { it.path }).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue("node ended", p.waitFor(120, TimeUnit.SECONDS))
        assertEquals(out, 0, p.exitValue())
        return out.lines().filter { it.startsWith("{") }.map { l ->
            val o = Json.parse(l) as Map<String, Any?>
            (o["schema"] as String) to (o["error"] as? String)
        }
    }

    /** A day with every 4.0 field: the measured and the app's counts, 17.8's and the app's judgement (17.9). */
    private fun fullDay(): Map<String, Any?> {
        val root = temp()
        val t = Telemetry(File(root, "telemetry")) { now }
        // three weeks earlier: the install's first active day, and judged takes, so a trend is due today
        now -= 21 * 86_400_000L
        t.sessionStart(TajweedObserver.SessionStart("4.0.0", "c16_l64", "cpu"))
        t.sessionEnd(TajweedObserver.SessionEnd(30.0, completed = true, audioMs = 30_000, speechFrames = 400))
        now += 21 * 86_400_000L
        // today: two sessions (one cancelled with audio), measured and reported takes, judgements, the lease, checks
        t.sessionStart(TajweedObserver.SessionStart("4.0.0", "c16_l64", "cpu"))
        t.sessionEnd(TajweedObserver.SessionEnd(42.0, completed = true, audioMs = 42_000, speechFrames = 600))
        t.sessionStart(TajweedObserver.SessionStart("4.0.0", "c16_l64", "cpu"))
        t.sessionEnd(TajweedObserver.SessionEnd(8.0, completed = false, audioMs = 0))
        assertTrue(t.recordTake(TakeRecord(1, day0, RecitedReport(2, 255, 257, RecitedOutcome.correct(),
            mapOf(256 to RecitedOutcome.incorrect(2, listOf("madd")))), found = true, surah = 2, first = 255, last = 257)))
        assertTrue(t.recordTake(TakeRecord(2, day0, RecitedReport(112, 1, 4, RecitedOutcome.incorrect(1)), found = false)))
        assertTrue(t.recordTake(TakeRecord(3, day0, null, found = false, recovered = true)))
        assertTrue(t.recordTake(TakeRecord(4, day0, RecitedReport(2, 255, 255, RecitedOutcome.correct()), found = true, surah = 2, first = 255, last = 255)))
        t.recitedDropped(1)
        t.lease(null)
        t.lease("offline")
        assertTrue(t.checks("madd", 4, 2))
        assertTrue(t.checks("word", 6, 1))
        return t.peek(ctx)!!
    }

    @Test
    fun theServersOwnValidatorTakesTheSdksBodies() {
        assumeTrue("QLAB_API_DIR (a qlab-api worktree on sdk4-server) is not set", api != null)
        assumeTrue("node is not on PATH", node())
        val full = fullDay()
        for (k in listOf("ayahs", "surah_ayahs", "app_ayahs", "app_surah_ayahs", "juz_ayahs", "hour_speech_s", "take_s", "session_s", "learner",
            "learner_gap", "streak", "repeat_ayahs", "recited_takes", "lease", "judged", "judged_surah_ayahs", "correct_surah_ayahs",
            "judged_tenure", "trend", "words", "rule_checks", "rule_flags")) assertNotNull("the full day has $k", full[k])
        // only the app's report; and a day with every switch off but the app's counts
        val appOnly = Telemetry(File(temp(), "telemetry")) { now }.let { t ->
            t.recited(1, 1, 7)
            t.peek(ctx)!!
        }
        val off = Telemetry(File(temp(), "telemetry")) { now }.let { t ->
            t.metric = { false }
            t.sessionStart(TajweedObserver.SessionStart("4.0.0", "c16_l64", "cpu"))
            t.sessionEnd(TajweedObserver.SessionEnd(12.0, completed = true, audioMs = 12_000, speechFrames = 100))
            t.recordTake(TakeRecord(9, day0, RecitedReport(36, 1, 12, RecitedOutcome.correct()), found = false))
            t.peek(ctx)!!
        }
        // a body broken on purpose (17.9: correct + incorrect must equal ayahs): the server refuses it
        @Suppress("UNCHECKED_CAST")
        val broken = full.toMutableMap().also { b -> b["judged"] = (b["judged"] as Map<String, Any?>) + ("correct" to 999.0) }
        val r = check(listOf(full, appOnly, off, broken))
        assertEquals(4, r.size)
        for ((i, x) in r.take(3).withIndex()) {
            assertEquals("body $i is a 4.0 body", "EVENTS4", x.first)
            assertEquals("body $i: ${Json.write(listOf(full, appOnly, off)[i])}", null, x.second)
        }
        assertTrue("the broken body is refused: ${r[3].second}", r[3].second?.contains("judged") == true)
    }

    /**
     * SDK 4.0.5: a day with every field a 4.0.5 body may carry (34.9's fail, proto and day_first, 34.9.7's moves and
     * outcome, 37's api and ready) and the send after a download are taken; so are 35.9's split fields (qlab-api 4b53c59,
     * 2026-11-23), which 4.0.5 still holds by their switch ([PerHostCounts.sendSplit] off, as Apple 4.0.5).
     */
    @Test
    fun theServersOwnValidatorTakesThe405Fields() {
        assumeTrue("QLAB_API_DIR (a qlab-api worktree) is not set", api != null)
        assumeTrue("node is not on PATH", node())
        val dir = File(temp(), "telemetry")
        val t = Telemetry(dir) { now }
        t.launch()
        val h = HostNames.MODELS[0]
        val h2 = HostNames.MODELS[1]
        t.request(h, null)
        t.fail(h, "dns")
        t.unreachable(h)
        t.move(h, h2, "dns")
        t.request(h2, 120)
        t.proto(h2, "h1")
        t.transfer(h2, 1_000_000, 1_000_000_000)
        t.file(h2)
        t.outcome(h2, "moved")
        t.outcome(h2, "ready")
        t.api(HostNames.API[0], "config", ApiRequest(null, 180.0, false, 120.0, "h1"))
        t.api(HostNames.API[0], "lease", ApiRequest("timeout", null, null, null, null))
        t.apiMove(HostNames.API[0], "lease", HostNames.API[1], "timeout")
        t.api(HostNames.API[1], "lease", ApiRequest(null, 210.0, true, null, "h1"))
        t.ready(first = true, seconds = 41.5)
        val day = t.peek(ctx)!!
        for (k in listOf("hosts", "api", "ready")) assertNotNull("the day has $k", day[k])
        assertTrue(t.sealHosts(ctx))
        val dl = File(dir, "sealed").listFiles()!!.single().readText().let { Json.parse(it) as Map<String, Any?> }
        val split = day.toMutableMap().also { b ->
            @Suppress("UNCHECKED_CAST")
            b["hosts"] = (b["hosts"] as List<Map<String, Any?>>).map { it + ("probes" to 1.0) }
        }
        val r = check(listOf(day, dl, split))
        assertEquals("the 4.0.5 day: ${Json.write(day)}", null, r[0].second)
        assertEquals("the send after a download: ${Json.write(dl)}", null, r[1].second)
        assertEquals("35.9's fields are taken by the server: ${Json.write(split)}", null, r[2].second)
        assertFalse("4.0.5 holds 35.9's fields", PerHostCounts.sendSplit)
    }

    /**
     * SDK 4.0.5: a promotions entry's `live` object as the SDK sends it (a swap with its latency and
     * seconds, a take held only, a demotion beside them) is taken from a 4.0.5 body, refused from a 4.0.4 one, and a
     * latency count above `swapped` is refused (30.9's bounds, liveProblem).
     */
    @Test
    @Suppress("UNCHECKED_CAST")
    fun theServersOwnValidatorTakesLive() {
        assumeTrue("QLAB_API_DIR (a qlab-api worktree) is not set", api != null)
        assumeTrue("node is not on PATH", node())
        // builds as the server names them: 40 hex digits
        val B1 = "33638dc8".padEnd(40, '0')
        val B2 = "33638dc8".padEnd(40, '1')
        val before = Promo.sendLive
        Promo.sendLive = true
        try {
            val t = Telemetry(File(temp(), "telemetry")) { now }
            t.liveTally("4.0.0", "c16_l64", B1, mapOf("attempts" to 1L, "swapped" to 1L, "latency_ms" to "le_2000", "seconds_after_swap" to 41.2))
            t.liveTally("4.0.0", "c16_l64", B1, mapOf("attempts" to 1L, "aborted" to 1L))
            t.liveTally("4.0.0", "c16_l64", B2, mapOf("held" to "thermal"))
            t.promotion(ai.quranlab.tajweedformer.core.PromotionInfo("exynos2600", B1, "c16_l64", promoted = false, reason = "failover",
                version = "4.0.0", demoted = true))
            val day = t.peek(ctx)!! + ("sdk_version" to "4.0.5")
            val old = day + ("sdk_version" to "4.0.4")
            val broken = day + ("promotions" to (day["promotions"] as List<Map<String, Any?>>).map { p ->
                val l = p["live"] as Map<String, Any?>
                if (p["build"] == B1) p + ("live" to (l + ("latency_ms" to mapOf("le_2000" to 1L, "le_500" to 1L)))) else p
            })
            val r = check(listOf(day, old, broken))
            assertEquals("the 4.0.5 day: ${Json.write(day)}", null, r[0].second)
            assertTrue("live from 4.0.4: ${r[1].second}", r[1].second?.contains("live") == true)
            assertTrue("the buckets above swapped: ${r[2].second}", r[2].second?.contains("latency") == true)
        } finally {
            Promo.sendLive = before
        }
    }

    /**
     * SDK 4.0.5: a promotions entry's `not_now` as the SDK sends it, beside an
     * attempt that promoted and in an entry of its own (a promoted key's load the app's leaving cut: no funnel count at
     * all), is taken from a 4.0.5 body; the same day in a 4.0.4 body is refused (400 `not_now: from SDK 4.0.5`), and so
     * is a key outside the two. The SDK's own 4.0.4 body leaves `not_now` out, and the entry that had only it, and is taken.
     */
    @Test
    @Suppress("UNCHECKED_CAST")
    fun theServersOwnValidatorTakesNotNow() {
        assumeTrue("QLAB_API_DIR (a qlab-api worktree) is not set", api != null)
        assumeTrue("node is not on PATH", node())
        val B1 = "33638dc8".padEnd(40, '0')
        val B2 = "33638dc8".padEnd(40, '1')
        fun info(build: String, promoted: Boolean = false, notNow: String? = null) = ai.quranlab.tajweedformer.core.PromotionInfo(
            "tensor_g4", build, "c16_l64", promoted = promoted, compileMs = if (promoted) 1_800.0 else null, version = "4.0.0", notNow = notNow)
        val t = Telemetry(File(temp(), "telemetry")) { now }
        t.promotion(info(B1, notNow = "locked"))
        t.promotion(info(B1, notNow = "locked"))
        t.promotion(info(B1, notNow = "background"))
        t.promotion(info(B1, promoted = true))
        t.promotion(info(B2, notNow = "background"))
        val day: Map<String, Any?>
        val own404: Map<String, Any?>
        val before = Promo.sendNotNow
        try {
            Promo.sendNotNow = true
            TelemetryPayload.sdkVersion = "4.0.5"
            day = t.peek(ctx)!!
            TelemetryPayload.sdkVersion = "4.0.4"
            own404 = t.peek(ctx)!!
        } finally {
            Promo.sendNotNow = before
            TelemetryPayload.sdkVersion = ai.quranlab.tajweedformer.SdkInfo.VERSION
        }
        val p = (day["promotions"] as List<Map<String, Any?>>).associateBy { it["build"] }
        assertEquals(mapOf("locked" to 2.0, "background" to 1.0), p[B1]!!["not_now"])
        assertEquals(listOf("locked", "background"), (p[B1]!!["not_now"] as Map<String, Any?>).keys.toList())
        assertEquals(1.0, p[B1]!!["attempts"])
        assertEquals(setOf("backend", "revision", "build", "context", "not_now"), p[B2]!!.keys)
        val held = own404["promotions"] as List<Map<String, Any?>>
        assertTrue("4.0.4: no not_now: $held", held.none { it.containsKey("not_now") })
        assertEquals("4.0.4: the entry of not_now alone is not sent", listOf(B1), held.map { it["build"] })
        val old = day + ("sdk_version" to "4.0.4")
        val broken = day + ("promotions" to (day["promotions"] as List<Map<String, Any?>>).map { e ->
            if (e["build"] == B2) e + ("not_now" to mapOf("background" to 1L, "thermal" to 1L)) else e
        })
        val r = check(listOf(day, old, broken, own404))
        assertEquals("the 4.0.5 day: ${Json.write(day)}", null, r[0].second)
        assertTrue("not_now from 4.0.4: ${r[1].second}", r[1].second?.contains("not_now") == true)
        assertTrue("a key outside the two: ${r[2].second}", r[2].second?.contains("not_now") == true)
        assertEquals("the SDK's own 4.0.4 day: ${Json.write(own404)}", null, r[3].second)
    }

    /**
     * SDK 4.0.5: a 4.0.5 day whose `downloads` entries carry every continuity field
     * (resumed_kb, resume_ms, continued under each carrier, handed, restarted under each reason) is taken; the same day
     * with a `resume_ms` above its `continued.start` is refused. The same counts in a 4.0.4 body: the SDK leaves the fields
     * out (the server refuses them before 4.0.5), and the body is taken.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun theServersOwnValidatorTakesTheContinuityFields() {
        assumeTrue("QLAB_API_DIR (a qlab-api worktree) is not set", api != null)
        assumeTrue("node is not on PATH", node())
        val t = Telemetry(File(temp(), "telemetry")) { now }
        t.download(TajweedObserver.Download("4.0.0", "android-cpu", 34_800_000, true, false))
        t.downloadEnded(TajweedObserver.DownloadEnded("4.0.0", "android-cpu", resumed = true, resumedKb = 20_000, continued = "start",
            resumeMs = 300, restarted = mapOf("validator" to 1)))
        t.downloadEnded(TajweedObserver.DownloadEnded("4.0.0", "android-cpu", resumed = true, resumedKb = 54_765, continued = "system", handed = true))
        t.download(TajweedObserver.Download("4.0.0", "android-npu", 1_000, false, false, failureReason = "network"))
        t.downloadEnded(TajweedObserver.DownloadEnded("4.0.0", "android-npu", continued = "call",
            restarted = mapOf("too_long" to 1, "hash" to 1, "map" to 1, "other" to 1)))
        val day: Map<String, Any?>
        val before: Map<String, Any?>
        try {
            TelemetryPayload.sdkVersion = "4.0.5"
            day = t.peek(ctx)!!
            TelemetryPayload.sdkVersion = "4.0.4"
            before = t.peek(ctx)!!
        } finally {
            TelemetryPayload.sdkVersion = ai.quranlab.tajweedformer.SdkInfo.VERSION
        }
        val dl = day["downloads"] as List<Map<String, Any?>>
        for (k in listOf("resumed_kb", "resume_ms", "continued", "handed", "restarted")) assertNotNull("the day has $k", dl[0][k])
        val held = before["downloads"] as List<Map<String, Any?>>
        for (k in listOf("resumed_kb", "resume_ms", "continued", "handed", "restarted")) assertTrue("4.0.4: no $k", held.none { it.containsKey(k) })
        assertEquals(setOf("call"), (dl[1]["continued"] as Map<String, Any?>).keys)
        val broken = day.toMutableMap().also { b ->
            b["downloads"] = listOf(dl[0] + ("resume_ms" to listOf(0.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)), dl[1])
        }
        val r = check(listOf(day, broken, before))
        assertEquals("the 38.8 day: ${Json.write(day)}", null, r[0].second)
        assertTrue("resume_ms above continued.start is refused: ${r[1].second}", r[1].second?.contains("resume_ms") == true)
        assertEquals("the 4.0.4 day: ${Json.write(before)}", null, r[2].second)
    }
}
