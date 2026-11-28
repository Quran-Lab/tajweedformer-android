package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.AppIdentity
import ai.quranlab.tajweedformer.cloud.DeviceProfile
import ai.quranlab.tajweedformer.cloud.Promo
import ai.quranlab.tajweedformer.cloud.PromoCounts
import ai.quranlab.tajweedformer.cloud.PromoKey
import ai.quranlab.tajweedformer.cloud.TajweedObserver
import ai.quranlab.tajweedformer.cloud.Telemetry
import ai.quranlab.tajweedformer.cloud.TelemetryContext
import ai.quranlab.tajweedformer.cloud.TelemetryPayload
import ai.quranlab.tajweedformer.core.AcceleratorHost
import ai.quranlab.tajweedformer.core.AcceleratorPlan
import ai.quranlab.tajweedformer.core.AcceleratorRecords
import ai.quranlab.tajweedformer.core.Core
import ai.quranlab.tajweedformer.core.CoreException
import ai.quranlab.tajweedformer.core.GoldenRuns
import ai.quranlab.tajweedformer.core.NotNowWatch
import ai.quranlab.tajweedformer.core.PromotionInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Contract 21.7 (SDK 4.0.5): a prepare of the NPU program (the Core's `qlc_accel_prepare`: the compile, and for a promoted
 * key its load at a start) that the device's lock or the app's leaving cut is "not now". Nothing is counted against the
 * build (no attempt ends, no failure, no hold, no issue report); the run waits for an unlocked device and the foreground
 * and prepares again, at most 3 times a run; the cuts count in the promotions entry's `not_now`. Through [Recognizer] on
 * a fake engine that is an [AcceleratorHost] (as LeaseNoAccelTest), with the plan's lock and foreground signals in the
 * test's hands, as Apple 5a8203d's PromotionTests drive its conditions and its wait.
 */
class NotNowTest : OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-notnow-").toFile().also { dirs += it }

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    private class Host(val prepare: (Int) -> String = { "npu:tensor_g4" }) : TajweedEngine, AcceleratorHost {
        val prepares = AtomicInteger()
        val goldens = AtomicInteger()
        val releases = AtomicInteger()
        /** What happened, in order (the prepares' ends and the releases). */
        val log = ConcurrentLinkedQueue<String>()
        @Volatile var promoted = false
        override val chunkMs: Int get() = 320
        override val backend: Backend get() = if (promoted) Backend.NPU else Backend.CPU

        override fun createStream(): TajweedEngineStream = object : TajweedEngineStream {
            override fun pushAudio(samples: FloatArray, offset: Int, length: Int): List<HeadValues> = emptyList()
            override fun finish(): List<HeadValues> = listOf(heads())
            override fun reset() {}
            override fun close() {}
        }

        override fun prepareAccelerator(kind: String, dispatchDir: String?): String {
            val n = prepares.incrementAndGet()
            log.add("prepare $n")
            try {
                return prepare(n).also { log.add("prepared $n") }
            } catch (x: Exception) {
                log.add("failed $n")
                throw x
            }
        }

        override fun goldenRuns(clips: List<Pair<String, FloatArray>>): GoldenRuns {
            goldens.incrementAndGet()
            return GoldenRuns(clips.map { (id, _) -> Triple(id, listOf(heads()), listOf(heads())) }, List(20) { 5.0 }, List(20) { 6.0 })
        }

        override fun promote() {
            log.add("promote")
            promoted = true
        }

        override fun releaseAccelerator() {
            releases.incrementAndGet()
            log.add("release")
            promoted = false
        }

        @Volatile override var onFailover: (String) -> Unit = {}
        override fun close() {}

        private fun heads(): HeadValues {
            val lp = FloatArray(6 * HeadId.LOG_PROBS.width) { -10f }
            for (f in 0 until 6) lp[f * HeadId.LOG_PROBS.width + if (f % 2 == 0) 5 else 0] = -0.1f
            return HeadValues(6, mapOf(HeadId.LOG_PROBS to lp))
        }
    }

    /** What reaches the cloud side through the SDK's own bridge (CloudBridge): issue reports, failed self-tests and
     *  fallbacks. A cut must say none of them. */
    private class Said : TajweedObserver {
        val said = ConcurrentLinkedQueue<String>()
        override fun onIssue(kind: String, code: String, error: Throwable?) { said.add("issue $kind $code") }
        override fun onSelfTest(revision: String, context: String, backend: String, passed: Boolean, build: String) {
            if (!passed) said.add("self_test $backend")
        }
        override fun onFallback(revision: String, context: String, from: String, reason: TajweedObserver.FallbackReason, build: String) {
            said.add("fallback $from $reason")
        }
    }

    private val folder: ModelFolder by lazy {
        val dir = temp()
        val files = TestKit.v4Files()
        TestKit.writeDecoded(dir, files, TestKit.sign(TestKit.manifest(files)))
        ModelFolder.open(dir, TestKit.verifier)
    }

    private val now = 1_800_000_000_000L
    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel9", "tensor_g4", 16, "16"))
    private var records = AcceleratorRecords(File(temp(), "accel.json"))
    private var telemetry = Telemetry(File(temp(), "telemetry")) { now }
    private val reports = LinkedBlockingQueue<PromotionInfo>()

    // the plan's signals (21.7): the locks and the app's leaving so far, why it cannot prepare now, and the wait
    private val counts = AtomicReference(NotNowWatch.Count())
    @Volatile private var away: String? = null
    private val waits = AtomicInteger()
    @Volatile private var onWait: () -> Unit = { away = null }
    @Volatile private var onReport: (PromotionInfo) -> Unit = {}

    private fun fresh() {
        records = AcceleratorRecords(File(temp(), "accel.json"))
        telemetry = Telemetry(File(temp(), "telemetry")) { now }
        reports.clear()
        counts.set(NotNowWatch.Count())
        away = null
        waits.set(0)
        onWait = { away = null }
        onReport = {}
    }

    private fun locks() { counts.updateAndGet { it.copy(locked = it.locked + 1) } }
    private fun leaves() { counts.updateAndGet { it.copy(background = it.background + 1) } }

    private fun plan(deadlineMs: Long = 20_000L) = AcceleratorPlan("tensor_g4", null, null,
        clips = { listOf("Husary_001001" to FloatArray(16_000)) }, records = records,
        report = { p -> reports.add(p); telemetry.promotion(p); onReport(p) }, sdk = "4.0.5", os = "frankel:16/BD1A.250702.001",
        clock = { now }, prepareDeadlineMs = deadlineMs,
        interruptions = { counts.get() }, away = { away }, awaitBack = { _ -> waits.incrementAndGet(); onWait() })

    private fun open(host: Host, deadlineMs: Long = 20_000L) =
        Recognizer.open(folder, Recognizer.Options(accelerator = plan(deadlineMs), soc = "tensor_g4", engine = { _, _, _ -> host }))

    private fun key(rec: Recognizer) = "${folder.manifest.build}:npu:tensor_g4:${rec.context}"

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    /** The next report that is not a cut, with the cuts before it. */
    private fun nextAttempt(): Pair<PromotionInfo?, List<String>> {
        val cuts = ArrayList<String>()
        while (true) {
            val p = reports.poll(10, TimeUnit.SECONDS) ?: return null to cuts
            if (p.notNow != null) cuts += p.notNow!! else return p to cuts
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun entry(): Map<String, Any?> = (telemetry.peek(ctx)!!["promotions"] as List<Map<String, Any?>>).single()

    private fun program(detail: Int, what: String) = CoreException(Core.E_ENGINE, detail, "qlc_accel_prepare: $what")

    /**
     * Apple's testACompileTheLockOrTheAppsLeavingCutRunsAgainAndCountsNothing: the compile fails because the device
     * locks (then, the app leaves) while it runs; nothing is counted against the build, the run waits for an unlocked
     * device and the foreground once and prepares again in the same attempt, which promotes. `not_now` says the cut.
     * The same error with no lock and no leaving counts as before.
     */
    @Test
    fun aCompileTheLockOrTheAppsLeavingCutRunsAgainAndCountsNothing() {
        val said = Said()
        val bridge = CloudBridge(said)
        SdkEvents.add(bridge)
        try {
            for (why in listOf("locked", "background")) {
                fresh()
                val failing = AtomicBoolean(true)
                // the fake compile: the device locks (or the app leaves) while it runs, and the compile fails for it
                val host = Host { _ ->
                    if (failing.get()) {
                        if (why == "locked") locks() else leaves()
                        away = why
                        throw program(Core.D_ACCEL_PROGRAM, "the program could not be read")
                    }
                    "npu:tensor_g4"
                }
                // the wait: the learner unlocks (or comes back), and the next compile goes through
                onWait = { away = null; failing.set(false) }
                val rec = open(host)
                try {
                    val (p, cuts) = nextAttempt()
                    assertTrue("$why: the same attempt prepares again and promotes: $p", p!!.promoted)
                    assertEquals(why, listOf(why), cuts)
                    assertEquals(why, 2, host.prepares.get())
                    assertEquals("$why: it waited for the device and the foreground once", 1, waits.get())
                    until { rec.backend == Backend.NPU }
                    assertEquals(why, Backend.NPU, rec.backend)
                    assertEquals(why, AcceleratorRecords.PASSED, records.entry(key(rec))!!["state"])
                    assertFalse("$why: no hold", plan().held(key(rec)))
                    assertNull("$why: nothing more", reports.poll(200, TimeUnit.MILLISECONDS))
                    val e = entry()
                    assertEquals(why, 1.0, e["attempts"])
                    assertEquals(why, 1.0, e["promoted"])
                    assertNull("$why: no failed stage", e["failed_at"])
                    assertNull("$why: no reason", e["reasons"])
                    assertEquals(why, mapOf(why to 1.0), e["not_now"])
                } finally {
                    rec.close()
                }
            }
            assertTrue("no issue report, no failed self-test, no fallback: ${said.said}", said.said.isEmpty())
        } finally {
            SdkEvents.remove(bridge)
        }
        // the same error with no lock and no leaving: a failure of the build, as before (held as unsupported)
        fresh()
        val host = Host { throw program(Core.D_ACCEL_PROGRAM, "the program could not be read") }
        val rec = open(host)
        try {
            val (p, cuts) = nextAttempt()
            assertEquals(emptyList<String>(), cuts)
            assertEquals("compile", p!!.failedAt)
            assertEquals("compile_error", p.reason)
            assertEquals(0, waits.get())
            assertEquals(1, host.prepares.get())
            assertTrue(plan().held(key(rec)))
            val e = entry()
            assertEquals(mapOf("compile_error" to 1.0), e["reasons"])
            assertNull(e["not_now"])
        } finally {
            rec.close()
        }
    }

    /**
     * Apple's testACompileCutAgainAndAgainGoesOnAtTheNextRun: a run whose compile the lock keeps cutting prepares 4 times
     * (the 3 runs again of 21.7 item 3, and the cut that ends the run), then ends on the CPU engine with the attempt as it
     * stood: nothing counted, no hold. The next run goes on and promotes. `not_now` counts all 4.
     */
    @Test
    fun aCompileCutAgainAndAgainGoesOnAtTheNextRun() {
        val failing = AtomicBoolean(true)
        val host = Host { _ ->
            if (failing.get()) {
                locks()
                away = "locked"
                throw program(Core.D_ACCEL_PROGRAM, "the program could not be read")
            }
            "npu:tensor_g4"
        }
        val rec = open(host)
        try {
            val cuts = ArrayList<String>()
            while (cuts.size < NotNowWatch.RUNS_MAX + 1) cuts += reports.poll(10, TimeUnit.SECONDS)!!.notNow!!
            assertEquals(List(4) { "locked" }, cuts)
            assertNull("the run ended: no attempt, nothing more", reports.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(NotNowWatch.RUNS_MAX + 1, host.prepares.get())
            assertEquals("a wait before each run again", NotNowWatch.RUNS_MAX, waits.get())
            assertEquals(Backend.CPU, rec.backend)
            assertNull("the key as it stood: never tried", records.entry(key(rec)))
            assertFalse(records.blocked(key(rec)))
            assertFalse(plan().held(key(rec)))
            // the next run goes on with the same attempt
            away = null
            failing.set(false)
            until { rec.promoteAgain(); host.prepares.get() > NotNowWatch.RUNS_MAX + 1 }
            val (p, more) = nextAttempt()
            assertTrue("$p", p!!.promoted)
            assertEquals(emptyList<String>(), more)
            until { rec.backend == Backend.NPU }
            assertEquals(Backend.NPU, rec.backend)
            val e = entry()
            assertEquals(1.0, e["attempts"])
            assertEquals(1.0, e["promoted"])
            assertNull(e["reasons"])
            assertEquals(mapOf("locked" to 4.0), e["not_now"])
        } finally {
            rec.close()
        }
    }

    /**
     * 21.7 item 3: the load of a promoted key at a start that the app's leaving cuts ends its run at once (no wait, no
     * second prepare): the key stays promoted and the next run loads it, with no golden test.
     */
    @Test
    fun aPromotedKeysLoadCutEndsItsRunAtOnce() {
        open(Host()).let { rec ->
            try {
                assertTrue(nextAttempt().first!!.promoted)
            } finally {
                rec.close()
            }
        }
        val cut = Host { _ ->
            leaves()
            away = "background"
            throw program(Core.D_ACCEL_RUNTIME, "the runtime could not load the program")
        }
        open(cut).let { rec ->
            try {
                assertEquals("background", reports.poll(10, TimeUnit.SECONDS)!!.notNow)
                assertNull("nothing more", reports.poll(300, TimeUnit.MILLISECONDS))
                assertEquals(1, cut.prepares.get())
                assertEquals("no wait: the run ends at once", 0, waits.get())
                assertEquals(Backend.CPU, rec.backend)
                assertEquals("still promoted", AcceleratorRecords.PASSED, records.entry(key(rec))!!["state"])
                assertFalse(plan().held(key(rec)))
            } finally {
                rec.close()
            }
        }
        away = null
        val again = Host()
        open(again).let { rec ->
            try {
                assertTrue(nextAttempt().first!!.promoted)
                assertEquals("no golden test for a promoted key", 0, again.goldens.get())
            } finally {
                rec.close()
            }
        }
        val e = entry()
        assertEquals(mapOf("background" to 1.0), e["not_now"])
        assertNull(e["reasons"])
        assertNull(e["failed_at"])
    }

    /**
     * The freezer's case on Android: the app leaves while the prepare runs, the cached-apps freezer stops the process,
     * and the prepare's deadline fires when the process thaws (the app back in front). Not `compile_timeout` and no hold:
     * the run prepares again once the late prepare has answered and its program was released, so that release never
     * takes the new program. The build is promoted and stays so.
     */
    @Test
    fun aPrepareTheFreezerStoppedIsNotATimeout() {
        val thaw = CountDownLatch(1)
        val host = Host { n ->
            if (n == 1) {
                leaves()
                // frozen until the deadline has fired; the app is back in front when it answers
                thaw.await(10, TimeUnit.SECONDS)
            }
            "npu:tensor_g4"
        }
        onReport = { p -> if (p.notNow != null) thaw.countDown() }
        val rec = open(host, deadlineMs = 3_000)
        try {
            val (p, cuts) = nextAttempt()
            assertTrue("$p", p!!.promoted)
            assertEquals(listOf("background"), cuts)
            assertEquals(2, host.prepares.get())
            assertEquals("back in front: no wait", 0, waits.get())
            until { rec.backend == Backend.NPU }
            assertEquals(Backend.NPU, rec.backend)
            assertTrue(host.promoted)
            assertEquals("the late program released once", 1, host.releases.get())
            val log = host.log.toList()
            assertTrue("the late answer released before the next prepare: $log",
                log.indexOf("release") in (log.indexOf("prepared 1") + 1) until log.indexOf("prepare 2"))
            assertFalse(plan().held(key(rec)))
            val e = entry()
            assertNull(e["reasons"])
            assertEquals(mapOf("background" to 1.0), e["not_now"])
        } finally {
            thaw.countDown()
            rec.close()
        }
    }

    /**
     * A load error that turns the build off for good (QLC_D_ACCEL_CONTRACT: a program that breaks the host contract)
     * ending with the app in the background is not the build's: the run prepares again once in front and promotes.
     * The same error in front still turns the build off.
     */
    @Test
    fun aContractErrorInTheBackgroundIsNotOffForGood() {
        val failing = AtomicBoolean(true)
        val host = Host { _ ->
            if (failing.get()) {
                // the app was in the background when it started and still is (no leaving during it)
                away = "background"
                throw program(Core.D_ACCEL_CONTRACT, "the program's outputs do not match")
            }
            "npu:tensor_g4"
        }
        onWait = { away = null; failing.set(false) }
        open(host).let { rec ->
            try {
                val (p, cuts) = nextAttempt()
                assertTrue("$p", p!!.promoted)
                assertEquals(listOf("background"), cuts)
                assertFalse(records.blocked(key(rec)))
            } finally {
                rec.close()
            }
        }
        fresh()
        val front = Host { throw program(Core.D_ACCEL_CONTRACT, "the program's outputs do not match") }
        open(front).let { rec ->
            try {
                val (p, cuts) = nextAttempt()
                assertEquals(emptyList<String>(), cuts)
                assertEquals("load_error", p!!.reason)
                assertTrue("off for good, as before", records.blocked(key(rec)))
            } finally {
                rec.close()
            }
        }
    }

    /** [NotNowWatch.why]: only the four failures of a prepare; a lock wins over a leaving; a count that moved or the
     *  state now. */
    @Test
    fun theWhyOfACut() {
        val w = NotNowWatch
        val c0 = NotNowWatch.Count()
        assertEquals(listOf("locked", "background"), w.WHY)
        for (r in listOf("compile_error", "compile_timeout", "load_error", "hang")) assertEquals(r, "locked", w.why(r, c0, c0, "locked"))
        for (r in listOf("firmware", "dispatch", "other", "crash", null)) assertNull("$r", w.why(r, c0, c0.copy(locked = 1, background = 1), "locked"))
        assertEquals("locked", w.why("compile_error", c0, c0.copy(locked = 1, background = 1), null))
        assertEquals("locked", w.why("compile_error", c0, c0.copy(background = 1), "locked"))
        assertEquals("background", w.why("compile_error", c0, c0.copy(background = 1), null))
        assertEquals("background", w.why("load_error", c0, c0, "background"))
        assertNull(w.why("compile_timeout", c0, c0, null))
        // the desktop JVM: never locked, never away, nothing counted
        assertNull(w.away())
    }

    /**
     * 21.7 item 7, as 38.8's continuity: with the switch off (or in a body of an SDK before 4.0.5) the cuts are counted
     * and kept with the day, and left out of the body; an entry with nothing else is not one of the body's. Once the
     * switch is on they go out in the next body.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun theCutsWaitWithTheDayWhileTheyAreNotSent() {
        val was = Promo.sendNotNow
        try {
            Promo.sendNotNow = false
            val b = "b".repeat(40)
            repeat(2) { telemetry.promotion(PromotionInfo("tensor_g4", b, "c16_l64", promoted = false, version = "4.0.0", notNow = "locked")) }
            // a cut with a why no SDK sends is not counted
            telemetry.promotion(PromotionInfo("tensor_g4", b, "c16_l64", promoted = false, version = "4.0.0", notNow = "thermal"))
            assertNull("nothing to send", telemetry.peek(ctx))
            telemetry.launch()
            val off = telemetry.peek(ctx)!!
            assertNull("no promotions entry of not_now alone: $off", off["promotions"])
            assertEquals(1, telemetry.seal(ctx))
            Promo.sendNotNow = true
            TelemetryPayload.sdkVersion = "4.0.4"
            assertNull("a 4.0.4 body has none", telemetry.peek(ctx))
            TelemetryPayload.sdkVersion = SdkInfo.VERSION
            val on = (telemetry.peek(ctx)!!["promotions"] as List<Map<String, Any?>>).single()
            assertEquals(mapOf("locked" to 2.0), on["not_now"])
            assertEquals(setOf("backend", "revision", "build", "context", "not_now"), on.keys)
        } finally {
            Promo.sendNotNow = was
            TelemetryPayload.sdkVersion = SdkInfo.VERSION
        }
    }

    /**
     * The contract's `not_now` block (`vectors40/accel_40.json`, ACCEL_40 21.5 and 21.7), what of it an SDK makes: the
     * keys in the server's order, the version it is sent from, the 3 runs again. Each case: from a day with those counts
     * the SDK sends the case's object in a body of the case's version when the server takes it (the empty object it
     * leaves out), and never what the server refuses: nothing in a body before 4.0.5, never a key outside the two, a
     * count at most 10,000,000.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun theNotNowVectorsAreWhatTheSdkSends() {
        val v = ai.quranlab.tajweedformer.ProtectedKit.vector("accel_40.json")["not_now"] as Map<String, Any?>
        assertEquals(Promo.NOT_NOW, v["keys"])
        assertEquals(Promo.NOT_NOW_FROM, v["from"])
        assertEquals(NotNowWatch.RUNS_MAX.toDouble(), v["again_max"])
        assertEquals(listOf(15.0, 16.0), v["p2_doubles"])
        val cases = v["cases"] as List<Map<String, Any?>>
        assertEquals(15, cases.size)
        try {
            for (c in cases) {
                val name = c["name"] as String
                val sdk = c["sdk"] as String
                val e = c["entry"] as Map<String, Any?>
                val n = e["not_now"]
                // the day's counts as the SDK could have them: its two keys only, whole counts
                val counts = PromoCounts()
                (n as? Map<String, Any?>)?.forEach { (k, x) ->
                    if (k in Promo.NOT_NOW && x is Number) counts.notNow[k] = minOf(x.toLong(), Int.MAX_VALUE.toLong()).toInt()
                }
                TelemetryPayload.sdkVersion = sdk
                val sent = Promo.json(PromoKey("npu", "4.0.0", "c16_l64", "4b".repeat(20)), counts)["not_now"] as Map<String, Any?>?
                val taken = c["field"] == null
                if (sent != null) {
                    assertTrue("$name: only from 4.0.5", ModelManifest.versionAtLeast(sdk, "4.0.5"))
                    assertEquals("$name: the keys in order", Promo.NOT_NOW.filter { it in sent.keys }, sent.keys.toList())
                    assertTrue("$name: $sent", sent.values.all { it is Int && it in 1..10_000_000 })
                }
                if (taken) {
                    val p2 = (c["p2"] as List<Double>).map { it.toInt() }
                    assertEquals("$name: the p2 doubles", p2, Promo.NOT_NOW.map { (sent?.get(it) as Int?) ?: 0 })
                    if ((n as Map<*, *>).isNotEmpty()) assertEquals(name, n.mapValues { (it.value as Double).toInt() }, sent)
                } else if (!ModelManifest.versionAtLeast(sdk, "4.0.5")) {
                    assertNull("$name: not in a $sdk body", sent)
                }
            }
        } finally {
            TelemetryPayload.sdkVersion = SdkInfo.VERSION
        }
    }
}
