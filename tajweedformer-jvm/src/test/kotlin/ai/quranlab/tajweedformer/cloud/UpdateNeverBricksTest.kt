package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.ModelFolder
import ai.quranlab.tajweedformer.Recognizer
import ai.quranlab.tajweedformer.RecognizerException
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedEngine
import ai.quranlab.tajweedformer.TajweedEngineFactory
import ai.quranlab.tajweedformer.UpdateRecord
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.launch
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * SDK 4.1.0: an update never bricks an install, and recitation goes on with the old build while a new
 * one downloads. Through the public Client with the REAL Core ([TwoContextKit]: its leases and its installs) and a
 * stand-in engine, the config naming a newer build ([TwoContextKit.newerBuild]) while the install's build is whole on
 * the device:
 *
 * - `model()` opens the build the install has at once; the newer one downloads in the background from the folder every
 *   lease answer names for it, with no lease asked for the download, then is prepared there: its lease taken as its own
 *   business and kept, its files installed, and the open build's kept lease put back: the Core keeps the open build's
 *   lease (4.0.5 leased the new build at once, and the open build's next open was then refused, QLC_E_LEASE
 *   `key_id`);
 * - the next open is its trial, with no request: its kept lease into the Core, its open, one warm chunk; only then
 *   current.json names it and the old build's folder goes;
 * - a build whose own files fail their integrity at the trial is not taken: the old build opens, current.json and its
 *   folder stay, one `update_failed` report, and that build is never tried again (no lease, no download) until the
 *   config names another; anything else (memory, a busy Core, a refused lease) is not now, held, never refused;
 * - a process that ends in a trial twice refuses the build, and the old build opens.
 */
class UpdateNeverBricksTest : ai.quranlab.tajweedformer.OpenChecked() {
    private lateinit var kit: TwoContextKit
    private val clients = ArrayList<TajweedClient>()

    @Before
    fun up() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        kit = TwoContextKit()
        kit.modelsPath = true
    }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        if (::kit.isInitialized) kit.close()
    }

    private fun client(engine: TajweedEngineFactory = CountingEngines()): TajweedClient = kit.client(engine).also { clients += it }

    private val models: File get() = File(kit.storage, "models")
    private fun current(): String? = try { (Json.parse(File(models, "current.testkey01.json").readText()) as Map<*, *>)["build"] as String } catch (_: Exception) { null }
    private fun update(): UpdateRecord? = UpdateRecord.read(File(models, "update.testkey01.json"))
    private fun leased(): String? = try { (Json.parse(File(kit.storage, "core/lease.json").readText()) as Map<*, *>)["build"] as String } catch (_: Exception) { null }
    private fun leasesOf(build: String): Int = kit.stub.seen("/v1/model-key").count { it.json?.get("build") == build }
    private fun folder(build: String): File = File(File(models, "v4.0"), build)

    /** Until the update's files are on the device (the background download), at most 60 s. */
    private fun awaitReady(build: String) {
        val end = System.currentTimeMillis() + 60_000
        while (update()?.let { it.build == build && it.ready } != true && System.currentTimeMillis() < end) Thread.sleep(50)
        assertTrue("the update downloaded: ${update()}", update()?.ready == true)
    }

    /** The install's first build, opened once and closed (a first install, as any app's). */
    private fun installed(): String = runBlocking {
        val c = client()
        val b = c.model().use { it.build }
        c.close()
        clients.remove(c)
        b
    }

    @Test
    fun anUpdateDownloadsBesideTheOpenBuildAndIsCurrentAfterItsTrial() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            // the build the install has opens at once; the newer one downloads beside it, with no lease
            val m1 = c.model()
            assertEquals(b1, m1.build)
            awaitPrepared(b2)
            assertEquals("the update's lease once, in the background", 1, leasesOf(b2))
            assertEquals("the open build's lease is back", b1, leased())
            assertEquals("the old build stays current", b1, current())
            assertTrue(folder(b1).isDirectory)
            assertTrue("its files came from the folder every lease answer names", kit.paths().any { it.startsWith("$b2/") })
            // the next open is the update's trial: its lease, its install, its open, one warm chunk; then it is current
            m1.close()
            val m2 = c.model()
            assertEquals(b2, m2.build)
            assertEquals("the trial asks nothing", 1, leasesOf(b2))
            assertEquals(b2, current())
            assertEquals(b2, leased())
            assertFalse("the old build's folder goes once the new one opened", folder(b1).exists())
            assertFalse("the update's record goes", File(models, "update.testkey01.json").exists())
            m2.close()
            // and it opens as the install's build from then on, with no new lease
            c.model().use { assertEquals(b2, it.build) }
            assertEquals(1, leasesOf(b2))
        }
    }

    @Test
    fun aBuildThatFailsItsTrialIsNotTakenAndNeverTriedAgain() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            // the Core refuses a device form of the newer build at its open (QLC_E_FILE, plain_sha256), forms this trial's
            // install made (the window installed them): contract 44.4, failed
            val counting = CountingEngines()
            val broken = TajweedEngineFactory { model: ModelFolder, ctx: String, o: Recognizer.Options ->
                if (model.manifest.build == b2) throw ai.quranlab.tajweedformer.core.CoreException(ai.quranlab.tajweedformer.core.Core.E_FILE, 15, "qlc_model_open").toOpenError()
                else counting.open(model, ctx, o)
            }
            val c = client(broken)
            c.model().close()
            awaitPrepared(b2)
            val m = c.model()
            assertEquals("the old build opens when the new one fails its trial", b1, m.build)
            assertEquals(b1, current())
            assertTrue(folder(b1).isDirectory)
            assertFalse("the refused build's files go", folder(b2).exists())
            val u = update()
            assertNotNull(u)
            assertTrue("refused: $u", u!!.refused && u.build == b2)
            val reports = c.cloud.issues.pending().filter { it["kind"] == "update_failed" }
            assertEquals("one report: $reports", 1, reports.size)
            assertEquals("44.4: trial:<stage>:<the Core's status>:<detail>", "trial:open:file:15", reports.single()["code"])
            assertEquals("the failed-build record: stage, code, day, when it was said", listOf("open", "trial:open:file:15", true, true),
                listOf(u.failedStage, u.failedCode, u.failedDay?.length == 10, u.reportedAtMs > 0))
            m.close()
            // never tried again while the config names that build: no lease, no download
            val leases = leasesOf(b2)
            val asked = kit.paths().count { it.startsWith("$b2/") }
            c.model().use { assertEquals(b1, it.build) }
            Thread.sleep(500)
            assertEquals(leases, leasesOf(b2))
            assertEquals(asked, kit.paths().count { it.startsWith("$b2/") })
            assertEquals(1, c.cloud.issues.pending().count { it["kind"] == "update_failed" })
        }
    }

    @Test
    fun aProcessThatEndsInItsTrialTwiceRefusesTheBuild() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            var c = client()
            c.model().close()
            awaitPrepared(b2)
            c.close()
            clients.remove(c)
            val leases = leasesOf(b2)
            // contract 44.4: one death counted already, and the process killed again in the trial's open (its sentinel set)
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(sentinel = "open", deaths = 1))
            c = client()
            c.model().use { assertEquals("a kill mid-update leaves the old build working", b1, it.build) }
            assertEquals(b1, current())
            val u = update()!!
            assertTrue("failed at the second death: $u", u.refused && u.deaths == 2 && u.sentinel == null)
            assertEquals(listOf("trial:open:crash"), c.cloud.issues.pending().filter { it["kind"] == "update_failed" }.map { it["code"] })
            assertEquals("no lease of a build its trial ended the process in", leases, leasesOf(b2))
        }
    }

    @Test
    fun aKillDuringTheUpdatesDownloadLeavesTheOldBuildWorking() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            // the update's files come slowly: the process ends while they download
            kit.served.headDelayMs = { r -> if (r.startsWith("$b2/") && !r.endsWith("manifest.json")) 2_000L else null }
            var c = client()
            c.model().close()
            val end = System.currentTimeMillis() + 30_000
            while (update() == null && System.currentTimeMillis() < end) Thread.sleep(20)
            c.close()
            clients.remove(c)
            assertFalse(update()?.ready == true)
            // the next process opens the old build at once, and the update goes on
            kit.served.headDelayMs = null
            c = client()
            c.model().use { m ->
                assertEquals(b1, m.build)
                assertEquals(b1, current())
                awaitPrepared(b2)
                assertEquals(b1, leased())
            }
            c.model().use { assertEquals(b2, it.build) }
        }
    }

    /** The background refresh renews the OPEN build's lease while the update waits for its trial, never the update's. */
    @Test
    fun theRefreshRenewsTheOpenBuildsLeaseNeverTheUpdates() = runBlocking {
        withTimeout(120_000) {
            // every lease is due at once: the floor holds it, then one renewal comes
            kit.refreshAfterS = 0
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            c.model().use { m ->
                assertEquals(b1, m.build)
                awaitPrepared(b2)
                val before = leasesOf(b1)
                val updates = leasesOf(b2)
                kit.stub.skewMs += ai.quranlab.tajweedformer.core.LeaseClient.FLOOR_MS + 60_000
                c.tick()
                val end = System.currentTimeMillis() + 30_000
                while (leasesOf(b1) == before && System.currentTimeMillis() < end) Thread.sleep(50)
                assertTrue("the open build's lease renewed", leasesOf(b1) > before)
                assertEquals(updates, leasesOf(b2))
                assertEquals(b1, leased())
            }
        }
    }

    // ------------------------------------------------------------------ the trial and the update's lease

    private fun record(): Map<*, *>? = try { Json.parse(File(models, "update.testkey01.json").readText()) as Map<*, *> } catch (_: Exception) { null }

    /** The update downloaded, then (SDK 4.1.0) its lease taken in the background, at most 20 s more. */
    private fun awaitPrepared(build: String) {
        awaitReady(build)
        val end = System.currentTimeMillis() + 20_000
        while (record()?.get("prepared") != true && System.currentTimeMillis() < end) Thread.sleep(50)
        assertTrue("the update prepared: ${record()}", record()?.get("prepared") == true)
    }

    private fun lease503() = StubQlab.Reply(503, """{"error":"lease_unavailable","message":"later"}""".toByteArray(), mapOf("content-type" to "application/json"))

    /** An engine that opens the install's builds, and fails [bad]'s open with [fail]; [opens] counts [bad]'s opens. */
    private class Failing(val bad: () -> String?, val fail: () -> Throwable) : TajweedEngineFactory {
        val counting = CountingEngines()
        val opens = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var atOpen: () -> Unit = {}
        override fun open(model: ModelFolder, context: String, options: Recognizer.Options): TajweedEngine {
            if (model.manifest.build == bad()) {
                opens.incrementAndGet()
                atOpen()
                throw fail()
            }
            return counting.open(model, context, options)
        }
    }

    /** The install's build, then a newer one offered and downloaded beside it by a Client with [engine]. */
    private fun offered(engine: TajweedEngineFactory = CountingEngines()): Triple<String, String, TajweedClient> = runBlocking {
        val b1 = installed()
        val b2 = kit.newerBuild()
        kit.offer(b2)
        val c = client(engine)
        c.model().use { assertEquals(b1, it.build) }
        awaitPrepared(b2)
        Triple(b1, b2, c)
    }

    /** Memory that runs out at the trial's open (OutOfMemoryError, or the Core's E_NOMEM) never refuses the
     *  build: the old build opens, the newer one's files stay, and it is not tried again before its hold. */
    @Test
    fun lowMemoryAtTheTrialNeverRefusesTheBuild() = runBlocking {
        withTimeout(120_000) {
            for (fail in listOf<() -> Throwable>({ OutOfMemoryError("no room for the newer build") },
                { ai.quranlab.tajweedformer.core.CoreException(ai.quranlab.tajweedformer.core.Core.E_NOMEM, 0, "qlc_model_open").toOpenError() })) {
                var bad: String? = null
                val engine = Failing({ bad }, fail)
                val (b1, b2, c) = offered(engine)
                bad = b2
                c.model().use { assertEquals("the old build opens", b1, it.build) }
                assertEquals(1, engine.opens.get())
                assertTrue("not refused: ${record()}", record()?.get("refused") != true)
                assertTrue("its files stay", folder(b2).isDirectory)
                c.model().use { assertEquals(b1, it.build) }
                assertEquals("not tried again before its hold", 1, engine.opens.get())
                c.close(); clients.remove(c)
                kit.close(); kit = TwoContextKit(); kit.modelsPath = true
            }
        }
    }

    /** A trial that put the newer build's lease into the Core and then failed leaves the old build opening with
     *  NO lease request: its kept lease goes back into the Core (the server refuses every lease of it here). */
    @Test
    fun aFailedTrialPutsTheOldBuildsLeaseBackWithNoRequest() = runBlocking {
        withTimeout(120_000) {
            var bad: String? = null
            val engine = Failing({ bad }) { OutOfMemoryError("no room") }
            val (b1, b2, c) = offered(engine)
            bad = b2
            kit.leaseFor = { b -> if (b == b1) lease503() else null }
            val asked = leasesOf(b1)
            c.model().use { assertEquals(b1, it.build) }
            assertEquals("no lease of the old build asked", asked, leasesOf(b1))
            assertEquals(b1, leased())
        }
    }

    /** Contract 44.4 "Failed" item 1: the sentinel (stage `open`) is on disk at the native open; a trial that ended
     *  without the process ending clears it and counts no death. */
    @Test
    fun theSentinelIsWrittenJustBeforeItsOpen() = runBlocking {
        withTimeout(120_000) {
            var bad: String? = null
            var seen: Any? = "none"
            val engine = Failing({ bad }) { OutOfMemoryError("no room") }
            engine.atOpen = { seen = record()?.get("sentinel") }
            val (_, b2, c) = offered(engine)
            bad = b2
            c.model().close()
            assertEquals("the sentinel on disk at its open", "open", seen)
            assertEquals("cleared once the trial ended", null, record()?.get("sentinel"))
            assertEquals("no death", 0.0, record()?.get("deaths"))
        }
    }

    /** A trial whose sentinel cannot be written (the storage full) is not tried: the old build opens. */
    @Test
    fun aTrialThatCannotBeCountedIsNotTried() = runBlocking {
        withTimeout(120_000) {
            var bad: String? = null
            val engine = Failing({ bad }) { IllegalStateException("not opened") }
            val (b1, b2, c) = offered(engine)
            bad = b2
            assertTrue(File(models, "update.testkey01.json.tmp").mkdirs())
            c.model().use { assertEquals(b1, it.build) }
            assertEquals("not tried", 0, engine.opens.get())
            assertTrue(record()?.get("refused") != true)
        }
    }

    /** A refusal of the newer build's lease is its own business: the old build's row and Core are untouched,
     *  and the newer build's lease is not asked again at every open (its hold). */
    @Test
    fun aRefusedLeaseOfTheUpdateIsItsOwnBusiness() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b2) StubQlab.Reply.error(404, "build_unknown") else null }
            val c = client()
            repeat(3) {
                c.model().use { assertEquals(b1, it.build) }
                awaitReady(b2)
                Thread.sleep(1_000)
            }
            assertTrue("asked once at most: ${leasesOf(b2)}", leasesOf(b2) <= 1)
            assertEquals("the old build's row", 0.0, (Json.parse(File(kit.storage, "core/lease.json").readText()) as Map<*, *>)["failures"])
            assertTrue(record()?.get("refused") != true)
        }
    }

    /** A current build that opens (here in its own context, while the config now names another one it does
     *  not have) makes the newer build an update: no lease of it on the learner's path, and the old build stays. */
    @Test
    fun aCurrentBuildThatOpensInAnotherContextStillMakesAnUpdate() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.stub.inference = mapOf("context" to "c24_l256")
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            assertEquals(b1, current())
            assertTrue(folder(b1).isDirectory)
        }
    }

    /** A manifest of the newer build that a check refuses (here the config names another version than its
     *  manifest says: ManifestInvalid) is not the build's fault: not refused, and the update goes on once the config and
     *  the manifest agree. */
    @Test
    fun aManifestThatFailsItsCheckIsNotTheBuildsFault() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            val version = kit.stub.recommended!!["version"]
            kit.offer(b2)
            kit.stub.recommended = kit.stub.recommended!! + mapOf("version" to "4.9.9")
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            val end = System.currentTimeMillis() + 20_000
            while (record() == null && System.currentTimeMillis() < end) Thread.sleep(50)
            Thread.sleep(3_000)
            assertTrue("not refused: ${record()}", record()?.get("refused") != true)
            // the config and the manifest agree again (a later config): the update goes on
            kit.stub.recommended = kit.stub.recommended!! + mapOf("version" to version)
            kit.stub.skewMs += 2 * 3_600_000L
            c.cloud.refreshConfig()
            c.model().use { assertEquals(b1, it.build) }
            awaitReady(b2)
        }
    }

    /** The old build opens without waiting for the newer build's lease (a slow answer, 10 s). */
    @Test
    fun theOldBuildOpensWithoutWaitingForTheUpdatesLease() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitReady(b2)
            kit.leaseFor = { b -> if (b == b2) { Thread.sleep(10_000); null } else null }
            val t0 = System.nanoTime()
            c.model().use { assertEquals(b1, it.build) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("model() took $ms ms", ms < 4_000)
        }
    }

    /** An update's prefetch() never holds model(): the app's model() returns the open-able old build while the
     *  update downloads (slowly here). */
    @Test
    fun prefetchOfAnUpdateNeverHoldsModel() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.served.headDelayMs = { r -> if (r.startsWith("$b2/") && !r.endsWith("manifest.json")) 1_500L else null }
            val c = client()
            val pre = launch(kotlinx.coroutines.Dispatchers.IO) { c.prefetch() }
            val end = System.currentTimeMillis() + 20_000
            while (record() == null && System.currentTimeMillis() < end) Thread.sleep(20)
            val t0 = System.nanoTime()
            kotlinx.coroutines.withTimeout(4_000) { c.model() }.use { assertEquals(b1, it.build) }
            println("model() beside prefetch(): ${(System.nanoTime() - t0) / 1_000_000} ms")
            kit.served.headDelayMs = null
            pre.join()
        }
    }

    /** An install that meets a model still closing in the Core waits seconds, never a take's 20 minutes. */
    @Test
    fun anInstallWaitsSecondsForAModelThatIsClosing() {
        assertTrue("${TajweedClient.INSTALL_WAIT_MS} ms", TajweedClient.INSTALL_WAIT_MS <= 5_000)
    }
    // ------------------------------------------------------------------ contract section 44 (62111d4)

    private fun hold(): Long = ((record()?.get("hold_until_ms") as? Double) ?: 0.0).toLong()

    /** The build whose kept lease the Core holds now (its exp is that lease's), or null. */
    private fun coreHolds(c: TajweedClient): String? {
        val l = c.leases!!
        val exp = l.core()?.tick()?.exp ?: return null
        val kept = File(kit.storage, "core/kept").listFiles()?.map { it.nameWithoutExtension } ?: return null
        return kept.firstOrNull { b -> l.kept(b)?.record?.exp == exp }
    }

    private fun updateIssues(c: TajweedClient) = c.cloud.issues.pending().filter { it["kind"] == "update_failed" }

    /** 44.4: the Core refusing device forms this trial did not make (an earlier trial's, an earlier process's) is not now:
     *  no report, not refused, held 6 h, and those forms removed so the next trial installs fresh ones. */
    @Test
    fun aDeviceFormRefusedThatThisTrialDidNotMakeIsNotNow() = runBlocking {
        withTimeout(120_000) {
            var bad: String? = null
            val engine = Failing({ bad }) { ai.quranlab.tajweedformer.core.CoreException(ai.quranlab.tajweedformer.core.Core.E_FILE, 14, "qlc_model_open").toOpenError() }
            val (b1, b2, c) = offered(engine)
            // the forms on the device were made by an earlier process (freshness is this process's)
            ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
            bad = b2
            val t0 = System.currentTimeMillis()
            c.model().use { assertEquals("the old build opens", b1, it.build) }
            assertEquals(1, engine.opens.get())
            val u = update()!!
            assertFalse("not refused: $u", u.refused)
            assertEquals("no report", 0, updateIssues(c).size)
            assertTrue("held 6 h: ${hold() - t0}", hold() - t0 >= 21_600_000L - 60_000L)
            assertFalse("its device forms removed", File(folder(b2), "device").exists())
            assertFalse("downloaded again before the next trial", u.ready || u.prepared)
        }
    }

    /**
     * Contract 44.1: freshness is per file and per process. A window installs two forms and a take ends it; a later
     * window installs the rest; after a restart the Core refuses a form at the trial's open (QLC_E_FILE, tag): not now,
     * never failed, since forms an earlier process made are not fresh (an earlier version kept one flag on disk, set by
     * the second window, and refused the build).
     */
    @Test
    fun formsAnEarlierProcessInstalledAreNotFreshAtTheTrial() = runBlocking {
        withTimeout(120_000) {
            var bad: String? = null
            val engine = Failing({ bad }) { ai.quranlab.tajweedformer.core.CoreException(ai.quranlab.tajweedformer.core.Core.E_FILE, 14, "qlc_model_open").toOpenError() }
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client(engine)
            val paths = java.util.Collections.synchronizedList(ArrayList<String>())
            val held = java.util.concurrent.CountDownLatch(1)
            val go = java.util.concurrent.CountDownLatch(1)
            c.onWindowInstall = { p -> paths += p; if (paths.size == 2) { held.countDown(); go.await(30, java.util.concurrent.TimeUnit.SECONDS) } }
            val m = c.model()
            assertEquals(b1, m.build)
            assertTrue("the first window reached its second file", held.await(60, java.util.concurrent.TimeUnit.SECONDS))
            // a take ends it after that file
            val take = async(Dispatchers.IO) { m.session(ai.quranlab.tajweedformer.TajweedSessionOptions()) }
            delay(300)
            go.countDown()
            take.await().cancel()
            m.close()
            assertFalse("not prepared after the first window", update()!!.prepared)
            // a second window installs the rest
            c.onWindowInstall = { p -> paths += p }
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            assertTrue("the second window installed more forms: $paths", paths.size > 2)
            c.close(); clients.remove(c)
            // a new process; the Core refuses a form at the trial's open
            ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
            bad = b2
            val c2 = client(engine)
            c2.model().use { assertEquals("the build in use opens", b1, it.build) }
            assertEquals(1, engine.opens.get())
            val u = update()!!
            assertFalse("not refused: $u", u.refused)
            assertEquals("no report", 0, updateIssues(c2).size)
            assertFalse("its device forms removed, to be installed fresh", File(folder(b2), "device").exists())
        }
    }

    /** 44.4: the first death with the sentinel set is not now with the 6 h hold; the build's death count outlives a later
     *  not-now (here memory at the open); the second death fails it with `trial:<the sentinel's stage>:crash`. */
    @Test
    fun theFirstDeathHoldsTheBuildAndItsCountOutlivesANotNow() = runBlocking {
        withTimeout(120_000) {
            var bad: String? = null
            val engine = Failing({ bad }) { OutOfMemoryError("no room") }
            var (b1, b2, c) = offered(engine)
            c.close(); clients.remove(c)
            // killed in the warm chunk
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(sentinel = "warm"))
            val t0 = System.currentTimeMillis()
            c = client(engine)
            c.model().use { assertEquals(b1, it.build) }
            var u = update()!!
            assertTrue("one death, not refused: $u", u.deaths == 1 && !u.refused && u.sentinel == null)
            assertTrue("held 6 h", hold() - t0 >= 21_600_000L - 60_000L)
            assertEquals("not tried while held", 0, engine.opens.get())
            assertEquals(0, updateIssues(c).size)
            // the hold over: a trial that meets no memory is not now, and the count stays
            UpdateRecord.write(File(models, "update.testkey01.json"), u.copy(holdUntilMs = 0))
            bad = b2
            c.model().use { assertEquals(b1, it.build) }
            assertEquals(1, engine.opens.get())
            u = update()!!
            assertEquals("the count outlives a not-now: $u", 1, u.deaths)
            c.close(); clients.remove(c)
            // killed again, in the open this time
            UpdateRecord.write(File(models, "update.testkey01.json"), u.copy(sentinel = "open", holdUntilMs = 0))
            c = client(engine)
            c.model().use { assertEquals(b1, it.build) }
            assertTrue("failed at the second death: ${update()}", update()!!.refused)
            assertEquals(listOf("trial:open:crash"), updateIssues(c).map { it["code"] })
        }
    }

    /** 44.4 and 44.5 item 2: a process that ended in the window after the Core took the update's lease (no sentinel: an
     *  install) counts no death, is held, and the next start puts the build in use's lease back with no request. */
    @Test
    fun aWindowCutByTheProcessEndIsHeldAndCountsNoDeath() = runBlocking {
        withTimeout(120_000) {
            var (b1, _, c) = offered()
            c.close(); clients.remove(c)
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(window = true, prepared = false))
            val asked = leasesOf(b1)
            val t0 = System.currentTimeMillis()
            c = client()
            c.model().use { assertEquals(b1, it.build) }
            val u = update()!!
            assertTrue("no death, not refused, the window closed: $u", u.deaths == 0 && !u.refused && !u.window)
            assertTrue("held 6 h", hold() - t0 >= 21_600_000L - 60_000L)
            assertEquals("the build in use's lease back with no request", asked, leasesOf(b1))
            assertEquals(b1, leased())
        }
    }

    /**
     * 44.5 item 4 and 44.6 items 3 and 6: a refusal of the update's lease puts nothing back (the Core took no lease of it,
     * and a qlc_lease_accept is not neutral: it would end a reboot's refresh owed, as here), holds nothing, never touches
     * the build in use's row, and waits in a row of its own (600 to 1,800 s, kept on disk).
     */
    @Test
    fun aRefusedLeaseOfTheUpdatePutsNothingBackAndWaitsInItsOwnRow() = runBlocking {
        withTimeout(120_000) {
            val booted = System.currentTimeMillis()
            var rebootAt = 0L
            kit.bootMs = { if (rebootAt == 0L) 3_600_000L + System.currentTimeMillis() - booted else 5_000L + System.currentTimeMillis() - rebootAt }
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b2) StubQlab.Reply.error(403, "lease_integrity_failed") else null }
            // a reboot the next process's Core sees: a refresh owed (the floor holds the build in use's renewal 30 minutes)
            rebootAt = System.currentTimeMillis()
            val c = client()
            c.model().use { m ->
                assertEquals(b1, m.build)
                val core = c.leases!!.core()!!
                assertTrue("the Core owes a refresh after the reboot", core.tick().refreshDue)
                awaitReady(b2)
                val end = System.currentTimeMillis() + 20_000
                while (((record()?.get("lease_fails") as? Double) ?: 0.0) < 1.0 && System.currentTimeMillis() < end) Thread.sleep(50)
                val t = System.currentTimeMillis()
                val r = record()!!
                assertEquals("its own row: $r", 1.0, r["lease_fails"])
                val wait = ((r["lease_retry_at_ms"] as Double).toLong()) - t
                assertTrue("600 to 1,800 s: $wait", wait in 590_000L..1_800_000L)
                assertEquals("no hold (the Core took no lease of it)", 0L, hold())
                assertTrue("nothing put back: the reboot's refresh is still owed", core.tick().refreshDue)
                assertEquals("the build in use's row", 0.0, (Json.parse(File(kit.storage, "core/lease.json").readText()) as Map<*, *>)["failures"])
                assertEquals(b1, leased())
            }
        }
    }

    /** 44.4: a fetch whose file fails its SHA-256 is not now and never the build's fault: no hold, not refused, no
     *  `update_failed`, and the security signal (`checksum_mismatch`) goes out. */
    @Test
    fun aFetchThatFailsItsHashIsNotNowAndSendsTheSignal() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            // a file of the context the update fetches first, as the install's build asked it (its CDN form)
            val victim = kit.paths().first { it.endsWith(".qle") && it.startsWith(kit.manifest.contexts.first() + "/") }
            // its own length, one byte changed: the answer is the file's size, its SHA-256 is not the manifest's
            kit.served.replace = { r -> if (r == "$b2/$victim") File(kit.served.others.getValue(b2), victim).readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } else null }
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            val end = System.currentTimeMillis() + 20_000
            while (c.cloud.issues.pending().none { it["kind"] == "checksum_mismatch" } && System.currentTimeMillis() < end) Thread.sleep(50)
            assertEquals("${record()} ${kit.paths().filter { it.startsWith(b2) }}", listOf("update:fetch"), c.cloud.issues.pending().filter { it["kind"] == "checksum_mismatch" }.map { it["code"] })
            val r = record()!!
            assertTrue("not refused: $r", r["refused"] != true)
            assertEquals("no hold", 0L, hold())
            assertEquals(0, updateIssues(c).size)
        }
    }
    /**
     * Contract 44.7 item 2: a take that starts in the update's window, the Core holding the update's lease (its install
     * under way), ends the window between files: the take starts only once the build in use's lease is back in the Core,
     * the install stops after the file it was on, and the trial is not now with no hold.
     */
    @Test
    fun aTakeThatStartsInTheWindowEndsItBetweenFilesAfterTheLeaseIsBack() = runBlocking {
        withTimeout(120_000) {
            // the two builds' leases told apart by their exp: the build in use's 23 h, the update's 24 h
            kit.leaseLifeS = 82_800
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            val inWindow = java.util.concurrent.CountDownLatch(1)
            val go = java.util.concurrent.CountDownLatch(1)
            val ended = java.util.concurrent.CountDownLatch(1)
            val files = java.util.concurrent.atomic.AtomicInteger()
            c.onWindowInstall = { _ -> if (files.getAndIncrement() == 0) { inWindow.countDown(); go.await(30, java.util.concurrent.TimeUnit.SECONDS) } }
            c.onWindowEnd = { ended.countDown() }
            val m = c.model()
            assertEquals(b1, m.build)
            assertTrue("the window reached its install", inWindow.await(60, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the Core holds the update's lease in the window", coreHolds(c), b2)
            assertEquals("lease.json stays the build in use's", b1, leased())
            var leasedAtStart: String? = null
            val take = Thread {
                val s = runBlocking { m.session(ai.quranlab.tajweedformer.TajweedSessionOptions()) }
                leasedAtStart = coreHolds(c)
                s.cancel()
            }.apply { start() }
            take.join(500)
            assertTrue("the take waits for the build in use's lease", take.isAlive)
            go.countDown()
            take.join(15_000)
            assertFalse(take.isAlive)
            assertEquals("the build in use's lease was back before the take started", b1, leasedAtStart)
            assertTrue(ended.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the window ended between files: one installed", 1, files.get())
            val r = record()!!
            assertEquals("no hold: $r", 0L, hold())
            assertTrue("not prepared, not refused: $r", r["prepared"] != true && r["refused"] != true)
            m.close()
        }
    }

    /** Contract 44.7 item 2: a take that starts while the update's lease is asked keeps that lease out of the Core: the
     *  take starts at once, the answer is not accepted (nothing to put back), and nothing is held or counted. */
    @Test
    fun aTakeThatStartsBeforeTheUpdatesLeaseKeepsItOutOfTheCore() = runBlocking {
        withTimeout(120_000) {
            // the two builds' leases told apart by their exp: the build in use's 23 h, the update's 24 h
            kit.leaseLifeS = 82_800
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val arrived = java.util.concurrent.CountDownLatch(1)
            val answer = java.util.concurrent.CountDownLatch(1)
            val ended = java.util.concurrent.CountDownLatch(1)
            kit.leaseFor = { b -> if (b == b2) { arrived.countDown(); answer.await(30, java.util.concurrent.TimeUnit.SECONDS); null } else null }
            val c = client()
            c.onWindowEnd = { ended.countDown() }
            val m = c.model()
            assertTrue("the update's lease asked", arrived.await(60, java.util.concurrent.TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            val s = m.session(ai.quranlab.tajweedformer.TajweedSessionOptions())
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("the take starts at once: $ms ms", ms < 2_000)
            answer.countDown()
            assertTrue("the window ended", ended.await(30, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the build in use's lease stays", b1, leased())
            assertEquals("the update's lease never went into the Core", b1, coreHolds(c))
            assertTrue("its answer is kept for the next window", File(kit.storage, "core/kept/$b2.json").exists())
            val r = record()!!
            assertEquals("no hold: $r", 0L, hold())
            assertEquals("no failure in its row", 0.0, r["lease_fails"])
            assertTrue(r["prepared"] != true)
            s.cancel()
            m.close()
        }
    }
    /**
     * Contract 44.3 and 44.5 item 6 (amended 2026-12-05, 49a3afe): a prepared update whose kept lease has ended at the
     * Core's clock (an hour later on it, the update's lease 10 minutes long, the build in use's 24 hours) is not switched
     * to: the build in use opens at once, with no lease asked for the update at the open (its answer would take 5 s),
     * and the switch waits (the next window leases it).
     */
    @Test
    fun noUsableLeaseOfTheUpdateAtTheOpenMeansNoSwitchAndNoRequest() = runBlocking {
        withTimeout(120_000) {
            val t0 = System.currentTimeMillis()
            var ahead = 0L
            kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseLifeS = 600
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            kit.leaseLifeS = 86_400
            ahead = 3_600_000L
            kit.leaseFor = { b -> if (b == b2) { Thread.sleep(5_000); null } else null }
            val t = System.nanoTime()
            c.model().use { assertEquals("the build in use opens", b1, it.build) }
            val ms = (System.nanoTime() - t) / 1_000_000
            assertTrue("model() took $ms ms: no lease of the update was asked at the open", ms < 3_000)
            assertEquals("no switch", b1, current())
            assertTrue("the switch waits for a usable lease: ${record()}", record()?.get("prepared") != true && record()?.get("refused") != true)
        }
    }
    /** A hold written ten days ahead (a clock set back, a bad value) is not kept: it ends at once
     *  (44.6 item 2, 28.11 item 3), and the next open is the update's trial. */
    @Test
    fun aHoldTooFarAheadEndsAtOnce() = runBlocking {
        withTimeout(120_000) {
            val (_, b2, c) = offered()
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(holdUntilMs = System.currentTimeMillis() + 10L * 86_400_000))
            c.model().use { assertEquals("the trial ran: the hold ended", b2, it.build) }
        }
    }
    /** Contract 44.2 item 3: the switch writes current.json in one step and reads it back before anything of the
     *  build in use goes. current.json that cannot be replaced (read-only here): no switch, nothing pruned, the build in use
     *  opens. Whatever the platform does with the read-only file, the build current.json names is the one that opened
     *  and its folder is on the device. */
    @Test
    fun aSwitchThatCannotWriteItsRecordPrunesNothing() = runBlocking {
        withTimeout(120_000) {
            val (b1, _, c) = offered()
            val cur = File(models, "current.testkey01.json")
            assertTrue(cur.setReadOnly())
            try {
                val m = c.model()
                val named = current()
                assertEquals("the build current.json names is the one that opened", named, m.build)
                assertTrue("its folder is on the device", folder(named!!).isDirectory)
                if (named == b1) assertTrue("nothing of the build in use pruned", folder(b1).isDirectory)
                m.close()
            } finally {
                cur.setWritable(true)
            }
        }
    }
    // ------------------------------------------------------------------ the update's window

    /** A window held at its first file: the hook blocks there until [go]; [inWindow] when it got there; [ended] when the
     *  window ended; [files] how many files it reached. The two builds' leases told apart by their exp (23 h and 24 h). */
    private inner class HeldWindow {
        val inWindow = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val ended = java.util.concurrent.CountDownLatch(1)
        val files = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var endedAt = 0L
        lateinit var b1: String
        lateinit var b2: String
        lateinit var c: TajweedClient

        fun start(life1: Long = 82_800): HeldWindow {
            kit.leaseLifeS = life1
            b1 = installed()
            kit.leaseLifeS = 86_400
            b2 = kit.newerBuild()
            kit.offer(b2)
            c = this@UpdateNeverBricksTest.client()
            c.onWindowInstall = { _ -> if (files.getAndIncrement() == 0) { inWindow.countDown(); go.await(30, java.util.concurrent.TimeUnit.SECONDS) } }
            c.onWindowEnd = { endedAt = System.nanoTime(); ended.countDown() }
            return this
        }

        fun awaitIn() = assertTrue("the window reached its install", inWindow.await(60, java.util.concurrent.TimeUnit.SECONDS))
    }

    /** A take's start never blocks the caller's thread (here a one-thread "main" dispatcher, as an app's lifecycleScope):
     *  the session() call suspends while the window ends and puts the build in use's lease back, and that thread stays free. */
    @Test
    fun aTakeStartNeverBlocksTheCallersThread() = runBlocking {
        withTimeout(120_000) {
            val h = HeldWindow().start()
            val m = h.c.model()
            h.awaitIn()
            val main = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            try {
                val take = async(main) { m.session(ai.quranlab.tajweedformer.TajweedSessionOptions()) }
                delay(300)
                assertFalse("the take waits for the put-back", take.isCompleted)
                val probe = withTimeoutOrNull(1_000) { withContext(main) { "free" } }
                assertEquals("the caller's thread stays free while the take waits", "free", probe)
                h.go.countDown()
                val s = take.await()
                assertEquals("the window ended before the take's Core work", 0L, h.ended.count)
                assertEquals("the build in use's lease is in the Core", h.b1, coreHolds(h.c))
                s.cancel()
            } finally {
                h.go.countDown()
                main.close()
            }
            m.close()
        }
    }

    /** Contract 44.3: the app's open during a window ends it first: model() returns the build in use with its lease back, the
     *  window stopped between files and never puts the update's lease in again. */
    @Test
    fun anOpenDuringAWindowEndsItFirst() = runBlocking {
        withTimeout(120_000) {
            val h = HeldWindow().start()
            h.c.model().close()
            h.awaitIn()
            val open = async(Dispatchers.IO) { h.c.model() }
            delay(300)
            h.go.countDown()
            val m = open.await()
            assertEquals(h.b1, m.build)
            assertEquals("the window ended before the open", 0L, h.ended.count)
            assertEquals("one file installed, then it stopped", 1, h.files.get())
            assertEquals("the build in use's lease is in the Core", h.b1, coreHolds(h.c))
            // 44.7 item 0: a window the app's own call ended is not now with no hold and no backoff
            assertEquals("no hold, no backoff: ${record()}", listOf(0.0, 0.0, 0.0),
                listOf(hold().toDouble(), (record()?.get("lease_retry_at_ms") as? Double) ?: 0.0, (record()?.get("lease_fails") as? Double) ?: 0.0))
            m.close()
        }
    }

    /** close() during a window never waits for it: it returns at once, the window ends on its own thread with its
     *  put-back (the Client's lease client kept open until then), and the next Client's Core holds the build in use's
     *  lease. An earlier version waited up to 10 s for the put-back on the caller's thread. */
    @Test
    fun aCloseDuringAWindowNeverWaitsAndThePutBackStillHappens() = runBlocking {
        withTimeout(120_000) {
            val h = HeldWindow().start()
            h.c.model().close()
            h.awaitIn()
            val t = System.nanoTime()
            h.c.close()
            val ms = (System.nanoTime() - t) / 1_000_000
            clients.remove(h.c)
            assertTrue("close() returned at once: $ms ms", ms < 2_000)
            h.go.countDown()
            assertTrue("the window ended", h.ended.await(30, java.util.concurrent.TimeUnit.SECONDS))
            val next = client()
            next.model().use { assertEquals(h.b1, it.build) }
            assertEquals("the build in use's lease went back", h.b1, coreHolds(next))
        }
    }

    /** The app's constructor never waits for the platform work's Client it replaces, whose window then ends on its own
     *  with its put-back (an earlier version: up to 13 s in the constructor, an ANR in onCreate). */
    @Test
    fun theConstructorNeverWaitsForTheWorksClient() = runBlocking {
        withTimeout(120_000) {
            val h = HeldWindow().start()
            h.c.byWork = true
            h.c.model().close()
            h.awaitIn()
            val t = System.nanoTime()
            val app = client()
            val ms = (System.nanoTime() - t) / 1_000_000
            clients.remove(h.c)
            assertTrue("the constructor returned at once: $ms ms", ms < 2_000)
            h.go.countDown()
            assertTrue("the window ended", h.ended.await(30, java.util.concurrent.TimeUnit.SECONDS))
            app.model().use { assertEquals(h.b1, it.build) }
            assertEquals(h.b1, coreHolds(app))
        }
    }

    /** Contract 44.3 item 3: a later window reuses the update's kept lease while the Core takes it: no request. */
    @Test
    fun aValidKeptLeaseOfTheUpdateIsReusedWithNoRequest() = runBlocking {
        withTimeout(120_000) {
            val (_, b2, c) = offered()
            val asked = leasesOf(b2)
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(prepared = false))
            c.model().close()
            awaitPrepared(b2)
            assertEquals("no request: its kept lease went in", asked, leasesOf(b2))
        }
    }

    /** The put-back leaves lease.json the build in use's newest (a row change made meanwhile stays). */
    @Test
    fun thePutBackKeepsTheBuildInUsesNewestRecord() = runBlocking {
        withTimeout(120_000) {
            val h = HeldWindow().start()
            h.c.model().close()
            h.awaitIn()
            val f = File(kit.storage, "core/lease.json")
            @Suppress("UNCHECKED_CAST")
            val now = LinkedHashMap(Json.parse(f.readText()) as Map<String, Any?>)
            assertEquals("lease.json names the build in use in the window", h.b1, now["build"])
            now["failures"] = 3
            f.writeText(Json.write(now))
            h.go.countDown()
            assertTrue(h.ended.await(30, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("its row stays", 3.0, (Json.parse(f.readText()) as Map<*, *>)["failures"])
        }
    }

    /** A window takes the build in use's lease out of the Core only while it runs long enough at the Core's clock; a
     *  lease of 30 minutes (its renewal refused) starts none: no lease of the update is asked. */
    @Test
    fun aShortLeaseOfTheBuildInUseStartsNoWindow() = runBlocking {
        withTimeout(120_000) {
            kit.leaseLifeS = 1_800
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) lease503() else null }
            val why = java.util.concurrent.LinkedBlockingQueue<String>()
            val c = client()
            c.onPrepare = { why.add(it) }
            c.model().close()
            awaitReady(b2)
            assertEquals("held_lease", why.poll(30, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("no lease of the update", 0, leasesOf(b2))
        }
    }

    /** Contract 44.5 item 3: a put-back the Core refuses (the build in use's lease ended at its clock during the window)
     *  asks the build in use's lease again, but only once the window has ended, as a background attempt: a take or an
     *  open waiting for the window never waits on the network (an earlier version asked inside the window). */
    @Test
    fun aRefusedPutBackAsksTheBuildInUsesLeaseOnceTheWindowEnded() = runBlocking {
        withTimeout(120_000) {
            val t0 = System.currentTimeMillis()
            var ahead = 0L
            kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
            val h = HeldWindow().start(life1 = 7_200)
            h.c.model().close()
            h.awaitIn()
            val asked = leasesOf(h.b1)
            @Suppress("VARIABLE_WITH_REDUNDANT_INITIALIZER") var requestedAt = 0L
            kit.leaseFor = { b -> if (b == h.b1 && requestedAt == 0L) requestedAt = System.nanoTime(); null }
            ahead = 3L * 3_600_000
            h.go.countDown()
            assertTrue(h.ended.await(30, java.util.concurrent.TimeUnit.SECONDS))
            val until = System.currentTimeMillis() + 15_000
            while (leasesOf(h.b1) < asked + 1 && System.currentTimeMillis() < until) Thread.sleep(50)
            assertEquals("the build in use's lease asked again", asked + 1, leasesOf(h.b1))
            assertTrue("only once the window had ended", h.endedAt in 1 until requestedAt)
            val end = System.currentTimeMillis() + 5_000
            while (leased() != h.b1 && System.currentTimeMillis() < end) Thread.sleep(50)
            assertEquals(h.b1, leased())
            assertTrue("and it is in the Core, valid", h.c.leases!!.core()!!.tick().valid)
        }
    }

    // ------------------------------------------------------------------ the build in use's lease around the window

    /**
     * Contract 44.5 item 1 (1.23.3): a build in use that cannot be leased any more (its lease ended past any grace at
     * the Core's clock, its last attempt refused: 404 build_unknown) never strands a good update: the window runs with
     * nothing to keep or put back, the trial follows with no model open, and the new build is current, so the next open
     * works. An earlier version asked the build in use's lease once and gave up (held_lease), every open failing for good.
     */
    @Test
    fun aBuildInUseThatCannotBeLeasedStillGetsItsUpdate() = runBlocking {
        withTimeout(120_000) {
            val t0 = System.currentTimeMillis()
            var ahead = 0L
            kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
            kit.leaseLifeS = 7_200
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            ahead = 3L * 3_600_000
            val c = client()
            val e = try { c.model().close(); null } catch (x: ai.quranlab.tajweedformer.TajweedError) { x }
            assertNotNull("the build in use cannot be leased", e)
            c.prefetch()
            // prepared in the background (the failed open started it too); the next open takes it at the latest
            c.model().use { assertEquals(b2, it.build) }
            assertEquals("the update is current", b2, current())
        }
    }

    /** The lease of the build in use asked before a window (its lease valid but under the window's hour) is an ordinary
     *  background attempt: none within 30 minutes of its last good lease, none while its row waits (an earlier version
     *  asked at every preparation). */
    @Test
    fun aWindowsLeaseOfTheBuildInUseHonoursTheFloorAndTheRow() = runBlocking {
        withTimeout(120_000) {
            kit.leaseLifeS = 1_800
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            val why = java.util.Collections.synchronizedList(ArrayList<String>())
            c.onPrepare = { why += it }
            val asked = leasesOf(b1)
            c.prefetch()
            assertEquals("within its floor: no request", asked, leasesOf(b1))
            assertEquals(listOf("held_lease"), why)
            // past the floor, but its row waits
            val lf = File(kit.storage, "core/lease.json")
            @Suppress("UNCHECKED_CAST") val rec = Json.parse(lf.readText()) as Map<String, Any?>
            lf.writeText(Json.write(rec + mapOf("ok_at_ms" to 0.0, "failures" to 1.0, "next_try_ms" to (System.currentTimeMillis() + 3_600_000L).toDouble())))
            c.close(); clients.remove(c)
            val c2 = client()
            c2.onPrepare = { why += it }
            c2.prefetch()
            assertEquals("its row waits: no request", asked, leasesOf(b1))
            assertEquals(listOf("held_lease", "held_lease"), why)
        }
    }

    /** The Core holding the update's lease is no lease of the build in use, whatever lease.json names: no window may
     *  start on it, and the open's own lease step puts the build in use's lease back, here asking for it (its kept lease
     *  gone, the open's re-lease bound spent). An earlier version took the Core's lease as the build in use's. */
    @Test
    fun theUpdatesLeaseInTheCoreIsNoLeaseOfTheBuildInUse() = runBlocking {
        withTimeout(120_000) {
            kit.leaseLifeS = 82_800
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            c.model().close()
            awaitPrepared(b2)
            c.close(); clients.remove(c)
            // the update is not tried at the opens below (held an hour)
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(prepared = false, holdUntilMs = System.currentTimeMillis() + 3_600_000L))
            val c2 = client()
            val l = c2.leases!!
            assertTrue(l.acceptKept(b2, File(folder(b2), "manifest.json").readBytes()))
            assertEquals(b2, coreHolds(c2))
            assertEquals("lease.json names the build in use", b1, leased())
            assertFalse("no healthy lease of the build in use", l.healthy(b1, 0))
            File(kit.storage, "core/kept/$b1.json").delete()
            ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
            File(kit.storage, "core/relet.json").writeText(Json.write(mapOf(b1 to System.currentTimeMillis().toDouble())))
            // the lease asked now told apart from the update's by its exp
            kit.leaseLifeS = 80_000
            val asked = leasesOf(b1)
            c2.model().use { assertEquals(b1, it.build) }
            assertEquals("the open asked the build in use's lease", asked + 1, leasesOf(b1))
            assertEquals("the build in use's lease is the Core's", b1, coreHolds(c2))
        }
    }

    /** No window starts during the app's own open: the update's download ends while the open of the build in use runs,
     *  and the window that would start is not now (an earlier version started it and installed the update's files
     *  mid-open). */
    @Test
    fun noWindowStartsDuringTheAppsOpen() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val gate = java.util.concurrent.CountDownLatch(1)
            kit.served.answer = { p, _ -> if (p.startsWith("$b2/")) gate.await(60, java.util.concurrent.TimeUnit.SECONDS); null }
            val counting = CountingEngines()
            var holdOpen: java.util.concurrent.CountDownLatch? = null
            val inOpen = java.util.concurrent.CountDownLatch(1)
            val engine = TajweedEngineFactory { model: ModelFolder, ctx: String, o: Recognizer.Options ->
                if (model.manifest.build == b1) holdOpen?.let { inOpen.countDown(); it.await(60, java.util.concurrent.TimeUnit.SECONDS) }
                counting.open(model, ctx, o)
            }
            val c = client(engine)
            val installs = java.util.concurrent.atomic.AtomicInteger()
            val ended = java.util.concurrent.CountDownLatch(1)
            c.onWindowInstall = { installs.incrementAndGet() }
            c.onWindowEnd = { ended.countDown() }
            c.model().close()
            val hold = java.util.concurrent.CountDownLatch(1)
            holdOpen = hold
            val open = async(Dispatchers.IO) { c.model() }
            try {
                assertTrue("the app's open runs", inOpen.await(30, java.util.concurrent.TimeUnit.SECONDS))
                gate.countDown()
                assertTrue("a window was tried", ended.await(60, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("nothing installed during the open", 0, installs.get())
            } finally {
                gate.countDown()
                hold.countDown()
            }
            open.await().use { assertEquals(b1, it.build) }
        }
    }

    /** Contract 44.5 item 2: the put-back after a window a death cut puts the lease's bytes back only: lease.json keeps the
     *  build in use's newest record and row (an earlier version wrote the kept record over it, its failures and next try
     *  gone). */
    @Test
    fun aPutBackAfterADeathKeepsTheBuildInUsesRow() = runBlocking {
        withTimeout(120_000) {
            var (b1, _, c) = offered()
            c.close(); clients.remove(c)
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(window = true, prepared = false))
            val lf = File(kit.storage, "core/lease.json")
            @Suppress("UNCHECKED_CAST") val rec = Json.parse(lf.readText()) as Map<String, Any?>
            val next = System.currentTimeMillis() + 3_600_000L
            lf.writeText(Json.write(rec + mapOf("failures" to 2.0, "next_try_ms" to next.toDouble())))
            c = client()
            c.model().use { assertEquals(b1, it.build) }
            @Suppress("UNCHECKED_CAST") val after = Json.parse(lf.readText()) as Map<String, Any?>
            assertEquals("its failures in a row", 2, (after["failures"] as Double).toInt())
            assertEquals("its next try", next, (after["next_try_ms"] as Double).toLong())
        }
    }

    // ------------------------------------------------------------------ closing, replacing and the update's side lease

    /** Contract 44.6 item 5: an update whose folder is confirmed, whose kept lease is gone and cannot be written again
     *  (its place taken: a full disk): the window's side lease is a failure with its backoff, kept in memory, and the
     *  next preparations and opens ask nothing (an earlier version took it as kept, found nothing at the trial and asked
     *  again at every window). */
    @Test
    fun anUpdatesLeaseThatCannotBeKeptIsAFailureWithItsBackoff() = runBlocking {
        withTimeout(120_000) {
            val (b1, b2, c) = offered()
            c.close(); clients.remove(c)
            // a later process: what the last one kept in memory is gone with it
            ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
            val kept = File(kit.storage, "core/kept/$b2.json")
            kept.delete()
            kept.mkdirs()
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(prepared = false))
            val asked = leasesOf(b2)
            val c2 = client()
            for (i in 0 until 4) {
                c2.model().use { assertEquals(b1, it.build) }
                c2.prefetch()
                Thread.sleep(300)
            }
            Thread.sleep(1_000)
            assertEquals("the update's lease asked once, then it waits", asked + 1, leasesOf(b2))
            assertEquals(b1, current())
        }
    }

    /** The Client the constructor replaces unhooks from the process (here the platform's lifecycle) before the new
     *  Client hooks in, even while its lease attempt is in flight; an earlier version unhooked on the close thread after
     *  its lease client's close (up to 3 s), after the new Client had registered. */
    @Test
    fun theReplacedClientUnhooksBeforeTheNewClientHooksIn() = runBlocking {
        withTimeout(120_000) {
            val events = java.util.Collections.synchronizedList(ArrayList<String>())
            kit.lifecycle = { c -> val id = System.identityHashCode(c); events += "register $id"; { events += "unregister $id" } }
            val w = client()
            w.byWork = true
            val wid = System.identityHashCode(w)
            kit.leaseFor = { _ -> Thread.sleep(2_500); null }
            val open = async(Dispatchers.IO) { try { w.model().close() } catch (_: Exception) {} }
            delay(500)
            val a = client()
            clients.remove(w)
            val aid = System.identityHashCode(a)
            val order = events.toList()
            assertTrue("the old Client unhooked before the new one hooked in: $order",
                order.indexOf("unregister $wid") in 0 until order.indexOf("register $aid"))
            open.await()
        }
    }

    /** No window opens once close() began: the update's preparation is held after its first check while close() runs
     *  (its model's close held too, so the lease client is still open); then it finds the Client closing and opens none
     *  (an earlier version opened one and asked the update's lease from a closing Client). */
    @Test
    fun noWindowOpensOnceCloseBegan() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val counting = CountingEngines()
            val armed = java.util.concurrent.atomic.AtomicBoolean(false)
            val inClose = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val engine = TajweedEngineFactory { model: ModelFolder, ctx: String, o: Recognizer.Options ->
                val e = counting.open(model, ctx, o)
                object : TajweedEngine by e {
                    override fun close() {
                        if (armed.get()) { inClose.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
                        e.close()
                    }
                }
            }
            val held = java.util.concurrent.atomic.AtomicBoolean(false)
            val inCheck = java.util.concurrent.CountDownLatch(1)
            val go = java.util.concurrent.CountDownLatch(1)
            kit.atConnection = {
                if (Thread.currentThread().name == "tajweedformer-update" && update()?.ready == true && held.compareAndSet(false, true)) {
                    inCheck.countDown()
                    go.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            val c = client(engine)
            val m = c.model()
            assertEquals(b1, m.build)
            assertTrue("the preparation reached its check", inCheck.await(60, java.util.concurrent.TimeUnit.SECONDS))
            armed.set(true)
            val closer = Thread { c.close() }.apply { start() }
            try {
                assertTrue("close() began", inClose.await(30, java.util.concurrent.TimeUnit.SECONDS))
                go.countDown()
                Thread.sleep(3_000)
                assertEquals("no window: no lease of the update asked", 0, leasesOf(b2))
            } finally {
                go.countDown()
                release.countDown()
                closer.join(15_000)
                clients.remove(c)
            }
        }
    }

    /** The build in use's row with one failure (its last attempt failed), so the next preparation finds it cannot be
     *  leased once its lease has ended at the Core's clock. */
    private fun oneFailureInItsRow() {
        val lf = File(kit.storage, "core/lease.json")
        @Suppress("UNCHECKED_CAST") val rec = Json.parse(lf.readText()) as Map<String, Any?>
        lf.writeText(Json.write(rec + mapOf("failures" to 1.0, "next_try_ms" to 0.0)))
    }

    /**
     * Contract 44.5 item 1: model() alone rescues a build in use that cannot be leased any more. The update downloaded
     * while the build in use worked (its window waited: that build's lease under the window's hour, within its floor), and
     * its owed entry stays until it is current. Then the server stops leasing the build in use (404 build_unknown) and its
     * lease ends at the Core's clock: the next model() runs the window, the trial and the open of the new build. An earlier
     * version failed every model() (only prefetch() reached the rescue) and had dropped the owed entry at the download.
     */
    @Test
    fun aModelOpenRescuesABuildInUseThatCannotBeLeased() = runBlocking {
        withTimeout(120_000) {
            val t0 = System.currentTimeMillis()
            var ahead = 0L
            kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
            kit.leaseLifeS = 1_800
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            // the platform's background work, so downloads are owed (38.3)
            val c = kit.client(downloads = object : ai.quranlab.tajweedformer.BackgroundDownloads {
                override fun owe() {}
                override fun settled() {}
            }).also { clients += it }
            val why = java.util.concurrent.LinkedBlockingQueue<String>()
            c.onPrepare = { why += it }
            c.model().use { assertEquals(b1, it.build) }
            assertEquals("held_lease", why.poll(60, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("downloaded", update()!!.ready && !update()!!.prepared)
            assertTrue("the owed update entry stays: ${File(models, "download.json").takeIf { it.isFile }?.readText()}",
                File(models, "download.json").takeIf { it.isFile }?.readText()?.contains("\"update\"") == true)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            ahead = 3L * 3_600_000
            c.model().use { assertEquals("model() alone rescues the install", b2, it.build) }
            assertEquals(b2, current())
        }
    }

    /** One trial of a storage at a time in the process: the platform work's Client runs the trial (in its open, held
     *  there) when the app's Client takes its place; the app's open waits for that trial (44.3) and runs none of its own,
     *  then opens the build current.json names. An earlier version ran the app's trial beside it (two opens of the new
     *  build). */
    @Test
    fun aTrialRunsInOneClientAtATime() = runBlocking {
        withTimeout(120_000) {
            val t0 = System.currentTimeMillis()
            var ahead = 0L
            kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
            kit.leaseLifeS = 7_200
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val counting = CountingEngines()
            val opens = java.util.concurrent.atomic.AtomicInteger()
            val hold = java.util.concurrent.CountDownLatch(1)
            val engine = TajweedEngineFactory { model: ModelFolder, ctx: String, o: Recognizer.Options ->
                if (model.manifest.build == b2) { opens.incrementAndGet(); hold.await(30, java.util.concurrent.TimeUnit.SECONDS) }
                counting.open(model, ctx, o)
            }
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            ahead = 3L * 3_600_000
            oneFailureInItsRow()
            val w = client(engine)
            w.byWork = true
            val work = async(Dispatchers.IO) { try { w.prefetch() } catch (_: Exception) {} }
            try {
                val until = System.currentTimeMillis() + 60_000
                while (opens.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(20)
                assertEquals("the work's trial opens the new build", 1, opens.get())
                val app = client(engine)
                clients.remove(w)
                val open = async(Dispatchers.IO) { app.model() }
                delay(1_500)
                assertEquals("no second trial beside it", 1, opens.get())
                hold.countDown()
                open.await().use { assertEquals(b2, it.build) }
                assertEquals(b2, current())
            } finally {
                hold.countDown()
                work.await()
            }
        }
    }

    /** Contract 44.3: the app's open ends a trial still in its lease or install (here the background trial of a rescue,
     *  held fetching its sample clips) instead of waiting for all of it; an earlier version waited on the model lock for
     *  the whole trial. */
    @Test
    fun theAppsOpenEndsATrialStillInItsInstall() = runBlocking {
        withTimeout(120_000) {
            val t0 = System.currentTimeMillis()
            var ahead = 0L
            kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
            kit.leaseLifeS = 7_200
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            ahead = 3L * 3_600_000
            oneFailureInItsRow()
            val c = client()
            val dir = c.leases!!.dir
            // the background trial is held at its first install file until an open stops it (then it goes on)
            val held = java.util.concurrent.atomic.AtomicBoolean(false)
            val inInstall = java.util.concurrent.CountDownLatch(1)
            c.onTrialInstall = { _ ->
                if (held.compareAndSet(false, true)) {
                    inInstall.countDown()
                    val until = System.currentTimeMillis() + 30_000
                    while (ai.quranlab.tajweedformer.core.UpdateWindows.currentTrial(dir)?.isStopped != true && System.currentTimeMillis() < until) Thread.sleep(20)
                }
            }
            val work = async(Dispatchers.IO) { try { c.prefetch() } catch (_: Exception) {} }
            assertTrue("the trial installs", inInstall.await(60, java.util.concurrent.TimeUnit.SECONDS))
            val t1 = System.currentTimeMillis()
            val open = async(Dispatchers.IO) { try { c.model() } catch (e: Exception) { null } }
            // the app's open ended that trial in its install at once (it ran on to its own trial, which switches)
            val m = open.await()
            assertTrue("the open did not wait for the whole trial: ${System.currentTimeMillis() - t1} ms", System.currentTimeMillis() - t1 < 8_000)
            assertEquals(b2, m?.build)
            m?.close()
            work.await()
        }
    }

    // ------------------------------------------------------------------ trials, opens and closes

    private fun unleasableSetup(life1: Long = 7_200): Pair<String, () -> Unit> {
        val t0 = System.currentTimeMillis()
        var ahead = 0L
        kit.bootMs = { 3_600_000L + System.currentTimeMillis() - t0 + ahead }
        kit.leaseLifeS = life1
        val b1 = installed()
        kit.leaseLifeS = 86_400
        return b1 to { ahead = 3L * 3_600_000 }
    }

    /** A model() whose build in use cannot be leased starts the update's download when it is not on the device yet (only
     *  an open that succeeded started it before, so a device that was not used while the config moved never got it). */
    @Test
    fun aFailedOpenStartsTheUpdatesDownload() = runBlocking {
        withTimeout(120_000) {
            val (b1, end) = unleasableSetup()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            end()
            val c = client()
            assertNotNull(try { c.model().close(); null } catch (x: ai.quranlab.tajweedformer.TajweedError) { x })
            val until = System.currentTimeMillis() + 60_000
            while (update()?.let { it.build == b2 && it.ready } != true && current() != b2 && System.currentTimeMillis() < until) Thread.sleep(50)
            assertTrue("the update downloaded: ${update()}", update()?.let { it.build == b2 && it.ready } == true || current() == b2)
        }
    }

    /** The update's owed entry goes once it is prepared (its next step is the next open's trial), so the platform's work
     *  does not run again and again with nothing to do. */
    @Test
    fun aPreparedUpdateIsNoLongerOwed() = runBlocking {
        withTimeout(120_000) {
            installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = kit.client(downloads = object : ai.quranlab.tajweedformer.BackgroundDownloads {
                override fun owe() {}
                override fun settled() {}
            }).also { clients += it }
            c.model().close()
            awaitPrepared(b2)
            val owed = File(models, "download.json")
            val until = System.currentTimeMillis() + 10_000
            while (owed.isFile && owed.readText().contains("\"update\"") && System.currentTimeMillis() < until) Thread.sleep(50)
            assertFalse("no update owed: ${owed.takeIf { it.isFile }?.readText()}", owed.isFile && owed.readText().contains("\"update\""))
        }
    }

    /** 44.3: the trial makes no request. A build with a recited file brings it with its download; the trial neither fetches
     *  it nor loads its index (before, the trial fetched it when a take had run on the install). */
    @Test
    fun theTrialFetchesNothing() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val first = client()
            first.model().use { m -> m.session(ai.quranlab.tajweedformer.TajweedSessionOptions()).also { it.push(FloatArray(16_000)); it.finish() } }
            first.close(); clients.remove(first)
            val b2 = kit.newerBuild { m, dir ->
                @Suppress("UNCHECKED_CAST") val files = (m["files"] as List<Map<String, Any?>>).toMutableList()
                val ref = files.single { it["role"] == "reference" }
                File(dir, ref["path"] as String).copyTo(File(dir, "zz_recited.idx.qle"))
                @Suppress("UNCHECKED_CAST") val decoded = LinkedHashMap(ref["decoded"] as Map<String, Any?>).also { it["path"] = "zz_recited.idx" }
                files += LinkedHashMap(ref).also { it["path"] = "zz_recited.idx.qle"; it["role"] = "recited-index"; it["need"] = "optional"; it["decoded"] = decoded }
                m["files"] = files
            }
            kit.offer(b2)
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            val asked = kit.paths().count { it.startsWith("$b2/") }
            c.model().use { assertEquals(b2, it.build) }
            assertEquals("the trial asks the hosts nothing: ${kit.paths().filter { it.startsWith("$b2/") }.drop(asked)}", asked, kit.paths().count { it.startsWith("$b2/") })
        }
    }

    /** An engine that waits at the new build's open until [go], then fails it with [fail]. */
    private class HeldOpen(val b2: () -> String, val fail: () -> Throwable?) : TajweedEngineFactory {
        val counting = CountingEngines()
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val go = java.util.concurrent.CountDownLatch(1)
        override fun open(model: ModelFolder, context: String, options: Recognizer.Options): TajweedEngine {
            if (model.manifest.build == b2()) {
                opens.incrementAndGet()
                go.await(30, java.util.concurrent.TimeUnit.SECONDS)
                fail()?.let { throw it }
            }
            return counting.open(model, context, options)
        }
    }

    /** An open that stops a trial already in its open (another Client's here) waits for it and changes nothing of its
     *  outcome: a trial that then runs out of memory keeps its 6 h hold (only a trial ended in its lease or install is not
     *  now with no hold). */
    @Test
    fun aTrialStoppedInItsOpenKeepsItsHold() = runBlocking {
        withTimeout(120_000) {
            val (b1, end) = unleasableSetup()
            var b2 = ""
            val engine = HeldOpen({ b2 }) { OutOfMemoryError("no room for the new build") }
            b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            end()
            oneFailureInItsRow()
            val w = client(engine)
            w.byWork = true
            val work = async(Dispatchers.IO) { try { w.prefetch() } catch (_: Exception) {} }
            try {
                val until = System.currentTimeMillis() + 60_000
                while (engine.opens.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(20)
                assertEquals(1, engine.opens.get())
                val app = client(CountingEngines())
                clients.remove(w)
                val t0 = System.currentTimeMillis()
                val open = async(Dispatchers.IO) { try { app.model().close() } catch (_: Exception) {} }
                delay(500)
                engine.go.countDown()
                open.await()
                assertTrue("held 6 h: ${update()}", hold() - t0 >= 21_600_000L - 60_000L)
            } finally {
                engine.go.countDown()
                work.await()
            }
        }
    }

    /** A second model() of the same Client never stops the trial the first one runs at its open: that trial, out of memory
     *  in its open, keeps its 6 h hold. */
    @Test
    fun aSecondOpenNeverStopsTheFirstOpensTrial() = runBlocking {
        withTimeout(120_000) {
            var b2 = ""
            val engine = HeldOpen({ b2 }) { OutOfMemoryError("no room for the new build") }
            val b1 = installed()
            b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client(engine)
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            val t0 = System.currentTimeMillis()
            val first = async(Dispatchers.IO) { c.model() }
            val until = System.currentTimeMillis() + 60_000
            while (engine.opens.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(20)
            val second = async(Dispatchers.IO) { c.model() }
            delay(500)
            engine.go.countDown()
            first.await().use { assertEquals(b1, it.build) }
            second.await().close()
            assertTrue("held 6 h: ${update()}", hold() - t0 >= 21_600_000L - 60_000L)
        }
    }

    /** No trial begins once close() began: a model() waiting for its rescue's window while the Client closes runs no trial
     *  after (before, the closing Client's trial reset the prepared update). */
    @Test
    fun noTrialBeginsOnceCloseBegan() = runBlocking {
        withTimeout(120_000) {
            // the build in use's lease under the window's hour: the update downloads and waits for its window
            val (b1, end) = unleasableSetup(life1 = 1_800)
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            val c = client()
            c.prefetch()
            awaitReady(b2)
            end()
            oneFailureInItsRow()
            c.onWindowEnd = { c.close() }
            try { c.model().close() } catch (_: Exception) {}
            clients.remove(c)
            assertTrue("the update stays prepared: ${update()}", update()?.prepared == true)
        }
    }

    /** What the SDK keeps in memory (a kept lease, the update lease's wait) is the process's: the app's Client that takes
     *  the platform work's place asks nothing again. */
    @Test
    fun theUpdatesWaitOutlivesTheClientThatSetIt() = runBlocking {
        withTimeout(120_000) {
            val (b1, b2, c) = offered()
            c.close(); clients.remove(c)
            ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
            val kept = File(kit.storage, "core/kept/$b2.json")
            kept.delete()
            kept.mkdirs()
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(prepared = false))
            val asked = leasesOf(b2)
            val w = client()
            w.byWork = true
            w.model().use { assertEquals(b1, it.build) }
            val until = System.currentTimeMillis() + 30_000
            while (leasesOf(b2) < asked + 1 && System.currentTimeMillis() < until) Thread.sleep(50)
            Thread.sleep(500)
            // the wait reached only the process's memory (its record could not be written either)
            UpdateRecord.write(File(models, "update.testkey01.json"), update()!!.copy(leaseFails = 0, leaseRetryAtMs = 0, holdUntilMs = 0))
            val app = client()
            clients.remove(w)
            for (i in 0 until 3) {
                app.model().use { assertEquals(b1, it.build) }
                app.prefetch()
            }
            Thread.sleep(1_000)
            assertEquals("asked once in the process", asked + 1, leasesOf(b2))
        }
    }

    /** The app's own close() during a take: the take's end still reaches the day's counts (its Client unhooks after its
     *  Model closed). */
    @Test
    fun aTakeEndedByTheAppsCloseIsCounted() = runBlocking {
        withTimeout(120_000) {
            installed()
            val ctx = TelemetryContext(ai.quranlab.tajweedformer.cloud.AppIdentity("org.example.recite", "1.0"),
                ai.quranlab.tajweedformer.cloud.DeviceProfile("Pixel8", "tensor_g3", 14, "14"))
            fun sessions(c: TajweedClient): Int {
                @Suppress("UNCHECKED_CAST")
                val cohorts = c.cloud.telemetry.peek(ctx)?.get("cohorts") as? List<Map<String, Any?>> ?: return 0
                return cohorts.sumOf { ((it["sessions"] as? Double) ?: 0.0).toInt() }
            }
            val before = client()
            val n0 = sessions(before)
            before.close(); clients.remove(before)
            val c = client()
            val m = c.model()
            val s = m.session(ai.quranlab.tajweedformer.TajweedSessionOptions())
            s.push(FloatArray(16_000))
            c.close(); clients.remove(c)
            val after = client()
            assertEquals("the take ended by close() is counted", n0 + 1, sessions(after))
        }
    }

    // ------------------------------------------------------------------ a trial ended or run in the background

    /** A background trial an open stops at its first stage releases everything: its slot, the update lock and the Client's
     *  trial: later preparations and opens are not blocked. */
    @Test
    fun aTrialStoppedAtItsFirstStageReleasesEverything() = runBlocking {
        withTimeout(120_000) {
            val (b1, end) = unleasableSetup()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            end()
            oneFailureInItsRow()
            val c = client()
            val dir = c.leases!!.dir
            val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
            c.onTrialBegun = { if (stopped.compareAndSet(false, true)) ai.quranlab.tajweedformer.core.UpdateWindows.endTrial(dir, 0) }
            c.prefetch()
            assertTrue("the trial began and was stopped", stopped.get())
            assertFalse("its slot is free", ai.quranlab.tajweedformer.core.UpdateWindows.live(dir))
            // the update lock is free: the next preparation runs, and its trial switches
            c.onTrialBegun = null
            withTimeout(30_000) { c.prefetch() }
            c.model().use { assertEquals(b2, it.build) }
        }
    }

    /** A trial at the app's open whose Model becomes the app's prepares the count's index for the new build (here it has
     *  none: not ready), not the old build's flag. */
    @Test
    fun theSwitchAtAnOpenPreparesTheNewBuildsIndex() = runBlocking {
        withTimeout(120_000) {
            val (_, b2, c) = offered()
            c.recited.indexReady = true
            c.model().use { assertEquals(b2, it.build) }
            assertFalse("the old build's index is not taken as the new build's", c.recited.indexReady)
        }
    }

    /** A background trial closes its Model before it ends, so an open waiting for its end finds the Core free. */
    @Test
    fun aBackgroundTrialClosesItsModelBeforeItEnds() = runBlocking {
        withTimeout(120_000) {
            val (b1, end) = unleasableSetup()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            end()
            oneFailureInItsRow()
            val counting = CountingEngines()
            val liveAtClose = java.util.Collections.synchronizedList(ArrayList<Boolean>())
            lateinit var dir: File
            val engine = TajweedEngineFactory { model: ModelFolder, ctx: String, o: Recognizer.Options ->
                val e = counting.open(model, ctx, o)
                if (model.manifest.build != b2) e else object : TajweedEngine by e {
                    override fun close() {
                        liveAtClose += ai.quranlab.tajweedformer.core.UpdateWindows.live(dir)
                        e.close()
                    }
                }
            }
            val c = client(engine)
            dir = c.leases!!.dir
            c.prefetch()
            assertEquals(b2, current())
            assertEquals("closed while its trial still ran", listOf(true), liveAtClose.take(1))
        }
    }

    /** Another Client's trial at its own open is waited for by the app's open (44.3) like a background one. */
    @Test
    fun anotherClientsTrialAtItsOpenIsWaitedFor() = runBlocking {
        withTimeout(120_000) {
            var b2 = ""
            val engine = HeldOpen({ b2 }) { null }
            val b1 = installed()
            b2 = kit.newerBuild()
            kit.offer(b2)
            val w = client(engine)
            w.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            w.byWork = true
            val first = async(Dispatchers.IO) { try { w.model().close() } catch (_: Exception) {} }
            val until = System.currentTimeMillis() + 60_000
            while (engine.opens.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(20)
            val app = client(engine)
            clients.remove(w)
            val open = async(Dispatchers.IO) { app.model() }
            delay(1_000)
            engine.go.countDown()
            open.await().use { assertEquals("the app's open waited for that trial, then opened the new build", b2, it.build) }
            first.await()
        }
    }

    /** The platform's work runs the trial of a prepared update when the build in use cannot be leased (the trial did not
     *  run in the process that prepared it); it stays owed only for that. */
    @Test
    fun theWorkRunsTheTrialOfAPreparedRescue() = runBlocking {
        withTimeout(120_000) {
            val (b1, end) = unleasableSetup()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            kit.leaseFor = { b -> if (b == b1) StubQlab.Reply.error(404, "build_unknown") else null }
            end()
            oneFailureInItsRow()
            val jobs = object : ai.quranlab.tajweedformer.BackgroundDownloads {
                override fun owe() {}
                override fun settled() {}
            }
            val c = kit.client(downloads = jobs).also { clients += it }
            // the process ends right after the window: its trial never runs
            c.onWindowEnd = { c.close() }
            c.prefetch()
            clients.remove(c)
            assertTrue("prepared, not switched: ${update()}", update()?.prepared == true && current() == b1)
            val work = kit.client(downloads = jobs).also { clients += it }
            work.byWork = true
            work.continueDownload()
            assertEquals("the work ran its trial", b2, current())
        }
    }

    /** The recited file (for the count only) that cannot be had never fails the update's download. */
    @Test
    fun aRecitedFileThatCannotBeHadNeverFailsTheUpdate() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = kit.newerBuild { m, dir ->
                @Suppress("UNCHECKED_CAST") val files = (m["files"] as List<Map<String, Any?>>).toMutableList()
                val ref = files.single { it["role"] == "reference" }
                File(dir, ref["path"] as String).copyTo(File(dir, "zz_recited.idx.qle"))
                @Suppress("UNCHECKED_CAST") val decoded = LinkedHashMap(ref["decoded"] as Map<String, Any?>).also { it["path"] = "zz_recited.idx" }
                files += LinkedHashMap(ref).also { it["path"] = "zz_recited.idx.qle"; it["role"] = "recited-index"; it["need"] = "optional"; it["decoded"] = decoded }
                m["files"] = files
            }
            kit.offer(b2)
            kit.served.answer = { p, _ -> if (p.endsWith("zz_recited.idx.qle")) ServedModel.Answer(503) else null }
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            c.model().use { assertEquals(b2, it.build) }
        }
    }

    /** 44.3: a trial queues no accelerator download (the next open does), so it asks the hosts nothing. */
    @Test
    fun aTrialQueuesNoAcceleratorDownload() = runBlocking {
        withTimeout(120_000) {
            kit.leaseFlags = 8
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = kit.client(soc = "tensor_g4").also { clients += it }
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            val asked = kit.paths().count { it.startsWith("$b2/") }
            c.model().use { assertEquals(b2, it.build) }
            Thread.sleep(2_000)
            assertEquals("nothing asked at or after the trial: ${kit.paths().filter { it.startsWith("$b2/") }.drop(asked)}",
                asked, kit.paths().count { it.startsWith("$b2/") })
        }
    }

    /** A newer build with a recited file (for the count only, sorted after every other file). */
    private fun newerBuildWithRecited(): String = kit.newerBuild { m, dir ->
        @Suppress("UNCHECKED_CAST") val files = (m["files"] as List<Map<String, Any?>>).toMutableList()
        val ref = files.single { it["role"] == "reference" }
        File(dir, ref["path"] as String).copyTo(File(dir, "zz_recited.idx.qle"))
        @Suppress("UNCHECKED_CAST") val decoded = LinkedHashMap(ref["decoded"] as Map<String, Any?>).also { it["path"] = "zz_recited.idx" }
        files += LinkedHashMap(ref).also { it["path"] = "zz_recited.idx.qle"; it["role"] = "recited-index"; it["need"] = "optional"; it["decoded"] = decoded }
        m["files"] = files
    }

    /** After a switch at the app's open, that Model has its reference data: the file the update's download brought is
     *  installed with it (no request). */
    @Test
    fun theModelOfASwitchAtAnOpenHasItsReferenceData() = runBlocking {
        withTimeout(120_000) {
            val (_, b2, c) = offered()
            c.model().use { m ->
                assertEquals(b2, m.build)
                val r = m.reference!!
                assertTrue("on the device", r.isDownloaded)
                // (the kit's engine is a stand-in: units() reads through it; what matters is it is not reference_missing)
                val e = try { r.units(1, 1); null } catch (x: ai.quranlab.tajweedformer.TajweedError) { x }
                assertTrue("its units are on the device: $e", e?.code != "reference_missing")
            }
        }
    }

    /** A recited file that does not verify does not fail the update, and its signal still goes out (44.4). */
    @Test
    fun aRecitedFileThatDoesNotVerifyIsStillSignalled() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = newerBuildWithRecited()
            kit.offer(b2)
            kit.served.replace = { p -> if (p.endsWith("zz_recited.idx.qle")) ByteArray(1463) { 7 } else null }
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            assertTrue("checksum_mismatch reported: ${c.cloud.issues.pending().map { it["kind"] }}",
                c.cloud.issues.pending().any { it["kind"] == "checksum_mismatch" })
        }
    }

    /** The Client's close during the update's recited fetch ends the update's download: it is not marked downloaded. */
    @Test
    fun aCloseDuringTheRecitedFetchLeavesTheUpdateNotDownloaded() = runBlocking {
        withTimeout(120_000) {
            val b1 = installed()
            val b2 = newerBuildWithRecited()
            kit.offer(b2)
            val asked = java.util.concurrent.CountDownLatch(1)
            val gate = java.util.concurrent.CountDownLatch(1)
            kit.served.answer = { p, _ -> if (p.endsWith("zz_recited.idx.qle")) { asked.countDown(); gate.await(30, java.util.concurrent.TimeUnit.SECONDS) }; null }
            val c = client()
            try {
                c.model().use { assertEquals(b1, it.build) }
                assertTrue("the recited file asked", asked.await(60, java.util.concurrent.TimeUnit.SECONDS))
                c.close(); clients.remove(c)
                Thread.sleep(2_000)
                assertFalse("not downloaded: ${update()}", update()?.ready == true)
            } finally {
                gate.countDown()
            }
        }
    }

    /** Something that fails after the switch (here an Error just after it) never puts the old build back: the new build
     *  stays current with its lease in the Core, and the next open opens it. */
    @Test
    fun aFailureAfterTheSwitchKeepsTheNewBuild() = runBlocking {
        withTimeout(120_000) {
            kit.leaseLifeS = 82_800
            val b1 = installed()
            kit.leaseLifeS = 86_400
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            c.onSwitched = { throw OutOfMemoryError("after the switch") }
            try { c.model().close() } catch (_: Throwable) {}
            c.onSwitched = null
            assertEquals(b2, current())
            assertEquals("the new build's lease stays in the Core", b2, coreHolds(c))
            c.model().use { assertEquals(b2, it.build) }
        }
    }

    /** 44.3 with a signed config that names a context other than the build's default: the trial still fetches nothing
     *  (the update's download brought the sample clips of the context it opens; the default context's are not asked). */
    @Test
    fun theTrialFetchesNothingInANonDefaultContext() = runBlocking {
        withTimeout(120_000) {
            kit.stub.inference = mapOf("context" to "c24_l256")
            val b1 = installed()
            val b2 = kit.newerBuild()
            kit.offer(b2)
            val c = client()
            c.model().use { assertEquals(b1, it.build) }
            awaitPrepared(b2)
            val asked = kit.paths().count { it.startsWith("$b2/") }
            c.model().use { assertEquals(b2, it.build) }
            assertEquals("the trial asks the hosts nothing: ${kit.paths().filter { it.startsWith("$b2/") }.drop(asked)}",
                asked, kit.paths().count { it.startsWith("$b2/") })
        }
    }
}
