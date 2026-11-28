package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.Cancellation
import ai.quranlab.tajweedformer.Continued
import ai.quranlab.tajweedformer.DownloadTally
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Contract 38.4 (SDK 4.0.5), Android's work: a run the system stops (its 10 minutes, its quotas) keeps its bytes and the
 * work is retried; it never gives up while the owed record exists. WorkManager does not interrupt a Worker's thread, so
 * the worker's `onStopped` cancels the run's own [Cancellation] ([TajweedClient.continueDownload]'s `stop`). Through
 * the public Client with the REAL Core and the two-context test build: every byte that reached the device before the
 * stop is kept and the next run asks from the last of them; a stop while the run waits for the app's download ends the
 * wait and leaves the app's download alone.
 */
class StoppedWork38Test : ai.quranlab.tajweedformer.OpenChecked() {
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

    private fun client(): TajweedClient {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        return kit.client(downloads = Job()).also { clients += it }
    }

    private val owedFile: File get() = File(File(kit.storage, "models"), "download.json")
    private val weights: String get() = kit.manifest.files.single { it.role == "weights" }.path
    private val size: Long get() = kit.manifest.files.single { it.role == "weights" }.size

    /** The weights' kept bytes (the CDN form's part). */
    private fun part(): File? = File(kit.storage, "models").walkTopDown().firstOrNull { it.isFile && it.name == "$weights.part" }

    private fun asked(p: String) = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == p } }

    private fun installed(): Boolean = File(kit.storage, "models").walkTopDown().any { it.isFile && it.parentFile.name == "device" }

    private fun waitFor(ms: Long, ok: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!ok() && System.currentTimeMillis() < until) Thread.sleep(10)
        return ok()
    }

    @Test
    fun aRunTheSystemStopsKeepsEveryByteAndTheNextRunAsksFromTheLast() = runBlocking {
        withTimeout(120_000) {
            // a first process cut in the weights: 3,000 bytes kept, the download owed
            kit.served.cut = { p -> if (p == weights) 3_000L else null }
            val first = client()
            try { first.prefetch() } catch (_: TajweedError) {}
            kit.served.cut = null
            assertTrue(owedFile.isFile)
            assertEquals(3_000L, part()?.length())
            // the work's run: the rest of the weights comes slowly, and the system stops the run once some of it is here
            kit.served.bytesPerSecond = { p -> if (p == weights) 400L else null }
            val c = client()
            val stop = Cancellation()
            val result = AtomicReference<Continued?>()
            val run = Thread { result.set(c.continueDownload(stop = stop)) }.apply { isDaemon = true; start() }
            assertTrue("some of the body arrived", waitFor(120_000) { (part()?.length() ?: 0) >= 3_200 })
            stop.cancel()
            run.join(120_000)
            assertTrue("the run ended at the stop", !run.isAlive)
            assertEquals(Continued.RETRY, result.get())
            assertTrue("the owed record stays", owedFile.isFile)
            val kept = part()!!.length()
            assertTrue("every byte that arrived is kept: $kept", kept in 3_200 until size)
            assertTrue("nothing installed", !installed())
            // the next run, at full speed: from the last kept byte (the stopped answer is recorded when its exchange ends)
            kit.served.bytesPerSecond = null
            assertTrue(waitFor(120_000) { asked(weights).any { it.range == "bytes=3000-" } })
            kit.served.requests.clear()
            assertEquals(Continued.DONE, client().continueDownload())
            val w = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == weights } }
            assertEquals("one request, from the last kept byte: $w", listOf("bytes=$kept-"), w.map { it.range })
            assertEquals(size - kept, w.single().sent)
            assertTrue("the download ended ready", !owedFile.isFile)
            assertTrue(installed())
        }
    }

    @Test
    fun aStopWhileTheRunWaitsForTheAppsDownloadEndsTheWaitOnly() = runBlocking {
        withTimeout(120_000) {
            kit.served.cut = { p -> if (p == weights) 3_000L else null }
            try { client().prefetch() } catch (_: TajweedError) {}
            kit.served.cut = null
            kit.served.bytesPerSecond = { p -> if (p == weights) 400L else null }
            val c = client()
            // the app's own download of the rest, slow
            val app = async(kotlinx.coroutines.Dispatchers.IO) { c.prefetch() }
            assertTrue("the app's download is under way", waitFor(120_000) { (part()?.length() ?: 0) > 3_000 })
            val stop = Cancellation()
            val result = AtomicReference<Continued?>()
            val run = Thread { result.set(c.continueDownload(stop = stop)) }.apply { isDaemon = true; start() }
            Thread.sleep(300)
            assertTrue("the run waits for the app's download", run.isAlive)
            stop.cancel()
            run.join(120_000)
            assertTrue("the stop ended the wait", !run.isAlive)
            assertEquals(Continued.RETRY, result.get())
            // the app's download went on by itself
            app.await()
            assertTrue("the app's download ended ready", !owedFile.isFile)
            val w = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == weights && it.range != null } }
            assertEquals("no byte of the weights asked twice: $w", 1, w.size)
        }
    }
}
