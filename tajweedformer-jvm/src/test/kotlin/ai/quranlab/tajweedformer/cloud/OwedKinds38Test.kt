package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.DownloadTally
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.OwedDownload
import ai.quranlab.tajweedformer.OwedRecord
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.TajweedSessionOptions
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Contract 38.3 and 38.5 (SDK 4.0.5): every kind of download is owed, not the CPU set alone. Another context's files
 * (a session on it), the reference data (with the model's open) and the accelerator's program (fetched by the SDK after
 * the open) each get their entry in the owed record before their first request, keep it when they are cut, and lose it
 * when they are ready; the Client's next start resumes them from their kept bytes, the app's before the SDK's. Through
 * the public Client with the REAL Core and the two-context test build. Android has no download of an update of its own
 * (a newer build is the app's next first install): the kind `update` is never written here.
 */
class OwedKinds38Test : ai.quranlab.tajweedformer.OpenChecked() {
    private lateinit var kit: TwoContextKit
    private val clients = ArrayList<TajweedClient>()

    private class Job : BackgroundDownloads {
        override fun owe() {}
        override fun settled() {}
    }

    @Before
    fun up() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        kit = TwoContextKit()
        DownloadTally.RESUME_TIMED.set(false)
    }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        if (::kit.isInitialized) kit.close()
        DownloadTally.RESUME_TIMED.set(false)
    }

    private fun client(soc: String? = null, autoLaunch: Boolean = false): TajweedClient {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        return kit.client(soc = soc, downloads = Job(), autoLaunch = autoLaunch).also { clients += it }
    }

    private val owedFile: File get() = File(File(kit.storage, "models"), "download.json")
    private fun owed(): List<OwedDownload> = OwedRecord.read(owedFile)?.downloads ?: emptyList()
    private fun kinds(): List<String> = owed().map { it.kind }

    private fun asked(p: String) = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == p } }

    /** A device form the Core installed, by its decoded path. */
    private fun installed(decoded: String): Boolean =
        File(kit.storage, "models").walkTopDown().any { it.isFile && it.path.replace('\\', '/').endsWith("/device/$decoded") }

    private fun waitFor(ms: Long, ok: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!ok() && System.currentTimeMillis() < until) Thread.sleep(25)
        return ok()
    }

    private fun entry(path: String) = kit.manifest.files.single { it.path == path }

    @Test
    fun anotherContextIsOwedAndTheNextStartResumesIt() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            val c = client()
            c.prefetch()
            assertTrue("the CPU set ready: nothing owed", !owedFile.isFile)
            val m = c.model()
            val big = kit.contextFiles("c24_l256").maxBy { entry(it).size }
            kit.served.cut = { p -> if (p == big) 100L else null }
            try { m.session(TajweedSessionOptions(context = "c24_l256")).cancel() } catch (_: TajweedError) {}
            m.close()
            kit.served.cut = null
            val d = owed().single()
            assertEquals(OwedDownload.CONTEXT, d.kind)
            assertEquals("c24_l256", d.context)
            assertEquals(OwedDownload.APP, d.by)
            kit.served.requests.clear()
            // the next process: no call of the app
            client(autoLaunch = true)
            assertTrue("the start resumed the context: ${Json.write(owed().map { it.json() })}", waitFor(GUARD_S * 1_000) { !owedFile.isFile })
            assertEquals("from the kept bytes: ${asked(big)}", listOf("bytes=100-"), asked(big).map { it.range })
            assertEquals(entry(big).size - 100, asked(big).single().sent)
            assertTrue("installed", installed(entry(big).localPath))
        }
    }

    @Test
    fun theReferenceDataIsOwedUntilItIsInstalled() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            kit.served.cut = { p -> if (p == kit.reference) 100L else null }
            val c = client()
            // the model opens without it (it is fetched with the open, and its failure is not the app's)
            c.model().close()
            kit.served.cut = null
            assertEquals("the reference owed, the CPU set ready", listOf(OwedDownload.REFERENCE), kinds())
            kit.served.requests.clear()
            client(autoLaunch = true)
            assertTrue("the start resumed the reference data", waitFor(GUARD_S * 1_000) { !owedFile.isFile })
            assertEquals(listOf("bytes=100-"), asked(kit.reference).map { it.range })
            assertTrue("installed", installed(entry(kit.reference).localPath))
        }
    }

    @Test
    fun theAcceleratorsProgramIsOwedAndResumedAfterTheAppsDownloads() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            kit.leaseFlags = 8
            val c = client(soc = "tensor_g4")
            c.prefetch()
            // the program cut once it is asked for (the SDK fetches it after the open)
            kit.served.cut = { p -> if (p == kit.program) 100L else null }
            val m = c.model()
            assertTrue("the program asked", waitFor(GUARD_S * 1_000) { asked(kit.program).isNotEmpty() })
            assertTrue("the program owed: ${kinds()}", waitFor(GUARD_S * 1_000) { OwedDownload.ACCELERATOR in kinds() })
            // and a session's context cut too: two downloads owed, the app's and the SDK's
            val big = kit.contextFiles("c24_l256").maxBy { entry(it).size }
            // (the program, if asked again meanwhile, gets nothing more: its kept 100 bytes stay as they are)
            kit.served.cut = { p -> when (p) { big -> 100L; kit.program -> 0L; else -> null } }
            try { m.session(TajweedSessionOptions(context = "c24_l256")).cancel() } catch (_: TajweedError) {}
            m.close()
            kit.served.cut = null
            assertEquals(setOf(OwedDownload.ACCELERATOR, OwedDownload.CONTEXT), kinds().toSet())
            assertEquals(OwedDownload.SDK, owed().single { it.kind == OwedDownload.ACCELERATOR }.by)
            kit.served.requests.clear()
            client(soc = "tensor_g4", autoLaunch = true)
            assertTrue("the start resumed both: ${kinds()}", waitFor(GUARD_S * 1_000) { !owedFile.isFile })
            val order = kit.paths()
            assertTrue("the app's download first: $order", order.indexOf(big) in 0 until order.indexOf(kit.program))
            assertEquals(listOf("bytes=100-"), asked(kit.program).map { it.range })
            assertEquals(entry(kit.program).size - 100, asked(kit.program).single().sent)
        }
    }

    /** The platform's work as Android runs it in the app's process: [owe] starts a run at once, on a thread of its own. */
    private inner class RunningJob : BackgroundDownloads {
        @Volatile var client: TajweedClient? = null
        val runs = java.util.concurrent.atomic.AtomicInteger()
        override fun owe() {
            val c = client ?: return
            runs.incrementAndGet()
            Thread { try { c.continueDownload() } catch (_: Exception) {} }.apply { isDaemon = true }.start()
        }
        override fun settled() {}
    }

    /** The program's answer held by the stand-in until [release]: [asked] when its request came. */
    private inner class HeldProgram {
        val asked = java.util.concurrent.CountDownLatch(1)
        private val go = java.util.concurrent.CountDownLatch(1)
        fun install() {
            kit.served.onRequest = { p ->
                if (p == kit.program) {
                    asked.countDown()
                    go.await(GUARD_S, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        val held: Boolean get() = go.count > 0
        fun release() = go.countDown()
    }

    @Test
    fun theAppsCallsNeverWaitForAProgramTheStartResumes() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            // 38.5 item 3: the SDK's download goes on after the app's, and outside the model lock. The program's answer is
            // held by the stand-in while the app calls model(): the call returns while it is held (were it waiting for the
            // program, it would wait for the release, which comes only after it returned)
            kit.leaseFlags = 8
            val c = client(soc = "tensor_g4")
            c.prefetch()
            kit.served.cut = { p -> if (p == kit.program) 100L else null }
            c.model().close()
            assertTrue("the program owed", waitFor(GUARD_S * 1_000) { OwedDownload.ACCELERATOR in kinds() })
            kit.served.cut = null
            val program = HeldProgram().also { it.install() }
            try {
                kit.served.requests.clear()
                val next = client(soc = "tensor_g4", autoLaunch = true)
                assertTrue("the start's resume asked for the program", program.asked.await(GUARD_S, java.util.concurrent.TimeUnit.SECONDS))
                val m = next.model()
                assertTrue("model() returned while the program's answer was held", program.held)
                assertTrue("the program still owed: ${kinds()}", OwedDownload.ACCELERATOR in kinds())
                m.close()
            } finally {
                program.release()
                kit.served.onRequest = null
            }
        }
    }

    @Test
    fun theWorkOfTheAppsProcessHoldsNoCallOfTheApp() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            // Android: owe() runs the work at once in the app's process; the program it carries never holds the app's
            // calls. The program's answer is held while prefetch() and model() are called: both return while it is held
            kit.leaseFlags = 8
            val job = RunningJob()
            val c = kit.client(soc = "tensor_g4", downloads = job).also { clients += it }
            job.client = c
            c.prefetch()
            val program = HeldProgram().also { it.install() }
            try {
                val before = job.runs.get()
                val m = c.model()
                assertTrue("the program asked", program.asked.await(GUARD_S, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue("the program owed", waitFor(GUARD_S * 1_000) { OwedDownload.ACCELERATOR in kinds() })
                assertTrue("the work ran for it", waitFor(GUARD_S * 1_000) { job.runs.get() > before })
                c.prefetch()
                assertTrue("prefetch() returned while the program's answer was held", program.held)
                assertSame(m, c.model())
                assertTrue("model() returned while the program's answer was held", program.held)
                assertTrue("the program still owed", OwedDownload.ACCELERATOR in kinds())
                m.close()
            } finally {
                program.release()
                kit.served.onRequest = null
            }
        }
    }

    @Test
    fun anEntryLeftWithoutAFailureIsTriedAgainNotDone() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            // 38.4: the work never ends while something is owed: the program owed, no network for it at the run
            kit.leaseFlags = 8
            val c = client(soc = "tensor_g4")
            c.prefetch()
            kit.served.cut = { p -> if (p == kit.program) 100L else null }
            c.model().close()
            assertTrue("the program owed", waitFor(GUARD_S * 1_000) { OwedDownload.ACCELERATOR in kinds() })
            kit.served.cut = null
            kit.connection = "none"
            assertEquals(ai.quranlab.tajweedformer.Continued.RETRY, client(soc = "tensor_g4").continueDownload())
            assertEquals(listOf(OwedDownload.ACCELERATOR), kinds())
            kit.connection = "unmetered"
            assertEquals(ai.quranlab.tajweedformer.Continued.DONE, client(soc = "tensor_g4").continueDownload())
            assertTrue(!owedFile.isFile)
        }
    }

    @Test
    fun anOwedEntryOfABuildTheConfigNoLongerNamesEnds() = runBlocking {
        withTimeout(GUARD_S * 2_000) {
            kit.leaseFlags = 8
            val c = client(soc = "tensor_g4")
            c.prefetch()
            kit.served.cut = { p -> if (p == kit.program) 100L else null }
            c.model().close()
            assertTrue("the program owed", waitFor(GUARD_S * 1_000) { OwedDownload.ACCELERATOR in kinds() })
            kit.served.cut = null
            // a newer build in force on the device (its config asked by a process since): the SDK's download of the old
            // build is dropped (38.5 item 6)
            kit.offer(kit.newerBuild())
            client().cloud.refreshConfig(silentReport = true)
            kit.served.requests.clear()
            client(soc = "tensor_g4", autoLaunch = true)
            assertTrue("dropped", waitFor(GUARD_S * 1_000) { !owedFile.isFile })
            assertTrue("nothing of the old program asked: ${kit.paths()}", asked(kit.program).isEmpty())
        }
    }

    private companion object {
        /** The hang guard of every wait (s): nothing here is held to how fast it is, only to what happens in what order. */
        const val GUARD_S = 120L
    }
}
