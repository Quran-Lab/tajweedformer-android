package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.Continued
import ai.quranlab.tajweedformer.DownloadTally
import ai.quranlab.tajweedformer.OwedRecord
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Contract 38.5 item 2 and 38.6 (SDK 4.0.5) through the public Client with the REAL Core and the two-context test build:
 * a first process's `prefetch()` is cut in the weights (3,000 of 4,063 bytes kept, the download owed); the next process
 * resumes it. When no lease in force names the build's folder, the lease is asked beside the resume: the first request
 * goes out before the lease's answer, nothing is installed before it, and the answer decides the kept bytes as the
 * vectors' `lease` cases say ([KeptBytes]). The owed record keeps the folder and whether an answer named it.
 */
class LeaseBeside38Test : ai.quranlab.tajweedformer.OpenChecked() {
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
        TelemetryPayload.sdkVersion = "4.0.5"
    }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        if (::kit.isInitialized) kit.close()
        DownloadTally.RESUME_TIMED.set(false)
        TelemetryPayload.sdkVersion = ai.quranlab.tajweedformer.SdkInfo.VERSION
    }

    private fun client(autoLaunch: Boolean = false): TajweedClient {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        return kit.client(downloads = Job(), autoLaunch = autoLaunch).also { clients += it }
    }

    private val owedFile: File get() = File(File(kit.storage, "models"), "download.json")
    private val leaseFile: File get() = File(File(kit.storage, "core"), "lease.json")
    private val buildDir: File get() = File(File(File(kit.storage, "models"), "v4.0"), kit.served.build)
    private val weights: String get() = kit.manifest.files.single { it.role == "weights" }.path

    /** The weights' kept bytes: their part, or their CDN form in place (kept by its decoded path). */
    private fun weightsKept(files: List<File>): Boolean {
        val e = kit.manifest.files.single { it.role == "weights" }
        return files.any { it.name == File(e.localPath).name || it.name == File(e.path).name + ".part" }
    }

    /** The files the Core installed (their device forms). */
    private fun installed(): List<String> = File(buildDir, "device").walkTopDown().filter { it.isFile }.map { it.name }.toList()

    /** Kept bytes of the build that are not installed: parts and CDN forms. */
    private fun kept(): List<File> = File(buildDir, "cdn").walkTopDown().filter { it.isFile && it.length() > 0 && !it.name.endsWith(".v") }.toList()

    private fun leaseAsks(): Int = kit.stub.seen("/v1/model-key").size

    /** The first process: prefetch() cut in the weights, the download owed (its record names the lease's folder). */
    private suspend fun cutFirst() {
        kit.served.cut = { p -> if (p == weights) 3_000L else null }
        val first = client()
        try { first.prefetch() } catch (_: TajweedError) {}
        first.close()
        kit.served.cut = null
        assertTrue("owed after the cut", owedFile.isFile)
        val d = OwedRecord.read(owedFile)!!.cpu()!!
        assertEquals(kit.served.build, d.build)
        assertTrue("the record names the lease's folder: ${d.folder}", d.folder?.contains("/${kit.served.build}/") == true)
        assertTrue(d.confirmed)
        kit.served.requests.clear()
    }

    /** The lease record goes (as for a lease of another build): no lease in force names the build's folder. */
    private fun noLeaseInForce() {
        assertTrue(leaseFile.delete())
        // SDK 4.1.0: the kept leases too, else the build's kept lease is in force again with no request
        File(leaseFile.parentFile, "kept").deleteRecursively()
        // and what this process kept of them in memory (the next process knows none of them)
        ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
    }

    private fun waitOwedGone(ms: Long = 120_000) {
        val until = System.currentTimeMillis() + ms
        while (owedFile.isFile && System.currentTimeMillis() < until) Thread.sleep(50)
    }

    @Test
    fun aLapsedLeaseIsAskedBesideTheResumeNeverBeforeItsFirstRequest() = runBlocking {
        withTimeout(150_000) {
            // the first lease lapses eight seconds after the Core took it (the Core judges it from its iat, 18.4.7)
            kit.leaseIatAgoS = 0
            kit.leaseLifeS = 8
            kit.refreshAfterS = 4
            cutFirst()
            Thread.sleep(9_000)
            kit.leaseIatAgoS = 60
            kit.leaseLifeS = 86_400
            kit.refreshAfterS = 43_200
            val asksBefore = leaseAsks()
            val weightsAsked = CountDownLatch(1)
            val weightsAt = AtomicLong(0)
            val answeredAt = AtomicLong(0)
            kit.served.onRequest = { p -> if (p == weights && weightsAt.compareAndSet(0, System.nanoTime())) weightsAsked.countDown() }
            // the lease's answer is held until the weights were asked (at most 10 s)
            kit.leaseReply = { _ ->
                weightsAsked.await(120, TimeUnit.SECONDS)
                answeredAt.compareAndSet(0, System.nanoTime())
                null
            }
            // the next process: a Client that starts by itself, and no call of the app
            client(autoLaunch = true)
            waitOwedGone()
            assertTrue("the start's resume finished the download", !owedFile.isFile)
            assertTrue("a lease was asked: ${leaseAsks() - asksBefore}", leaseAsks() > asksBefore)
            assertTrue("the weights were asked before the lease's answer", weightsAt.get() in 1 until answeredAt.get())
            val w = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == weights } }
            assertEquals("one request for the weights: $w", 1, w.size)
            assertEquals("from the kept byte, with If-Range", "bytes=3000-", w[0].range)
            assertNotNull(w[0].ifRange)
            assertEquals("no byte of the weights sent twice", kit.manifest.files.single { it.path == weights }.size - 3_000, w[0].sent)
            assertTrue("installed once the answer named the folder: ${installed()}", installed().isNotEmpty())
        }
    }

    @Test
    fun aLeaseInForceIsNotAskedAgain() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            val asksBefore = leaseAsks()
            client(autoLaunch = true)
            waitOwedGone()
            assertTrue("the start's resume finished the download", !owedFile.isFile)
            assertEquals("no lease asked: the one in force names the folder", asksBefore, leaseAsks())
        }
    }

    @Test
    fun aRefusalBesideKeepsBytesWhoseFolderAnAnswerNamed() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            noLeaseInForce()
            kit.leaseReply = { _ -> StubQlab.Reply.json(400, mapOf("error" to "invalid_body")) }
            val c = client()
            val r = c.continueDownload()
            assertTrue("not done: $r", r != Continued.DONE)
            // 38.6: confirmed bytes are dropped by no answer but a stop; nothing installed without a lease
            assertTrue("the owed record stays", owedFile.isFile)
            assertTrue("nothing installed: ${installed()}", installed().isEmpty())
            val keptAfter = kept()
            assertTrue("the weights kept: $keptAfter", weightsKept(keptAfter))
            // the next resume with a lease: nothing of the weights fetched again
            kit.leaseReply = null
            kit.served.requests.clear()
            assertEquals(Continued.DONE, client().continueDownload())
            assertTrue("installed: ${installed()}", installed().isNotEmpty())
            assertEquals("the weights not asked again: ${kit.paths()}", 0, kit.paths().count { it == weights })
        }
    }

    /** The owed record's CPU entry written by hand, as an SDK that fetched before an answer named the folder would. */
    private fun unconfirmed(folder: String? = null) {
        val r = OwedRecord.read(owedFile)!!
        val d = r.cpu()!!
        OwedRecord.write(owedFile, r.with(d.copy(folder = folder ?: d.folder, confirmed = false)))
    }

    @Test
    fun aRefusalDropsBytesNoAnswerConfirmed() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            noLeaseInForce()
            unconfirmed()
            kit.leaseReply = { _ -> StubQlab.Reply.json(400, mapOf("error" to "invalid_body")) }
            val r = client().continueDownload()
            assertTrue("not done: $r", r != Continued.DONE)
            assertTrue("the owed record stays", owedFile.isFile)
            assertEquals("every unconfirmed byte dropped", emptyList<File>(), kept())
            assertTrue(installed().isEmpty())
            assertNull("no folder named: the next resume asks the lease first", OwedRecord.read(owedFile)!!.cpu()!!.folder)
        }
    }

    @Test
    fun anAnswerThatNeverCameKeepsUnconfirmedBytes() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            noLeaseInForce()
            unconfirmed()
            kit.leaseReply = { _ -> StubQlab.Reply.json(503, mapOf("error" to "lease_unavailable")) }
            val r = client().continueDownload()
            assertTrue("not done: $r", r != Continued.DONE)
            assertTrue("the owed record stays", owedFile.isFile)
            assertTrue("the bytes stay: ${kept()}", weightsKept(kept()))
            assertTrue("nothing installed", installed().isEmpty())
            val d = OwedRecord.read(owedFile)!!.cpu()!!
            assertTrue("still unconfirmed", !d.confirmed && d.folder != null)
        }
    }

    @Test
    fun anAnswerOfAnotherFolderDropsUnconfirmedBytesAndTheFilesComeFromIt() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            noLeaseInForce()
            // the bytes' folder, as no answer named it: the build no longer there (the stand-in answers 404)
            val d0 = OwedRecord.read(owedFile)!!.cpu()!!
            val old = d0.folder!!.trimEnd('/').substringBeforeLast('/') + "/moved/"
            unconfirmed(old)
            val c = client()
            assertEquals(Continued.DONE, c.continueDownload())
            assertTrue("installed from the answer's folder: ${installed()}", installed().isNotEmpty())
            assertTrue(!owedFile.isFile)
            // every CPU file whose bytes were dropped came again whole from the answer's folder
            val w = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == weights && it.status in 200..299 } }
            assertEquals("the weights whole again: $w", kit.manifest.files.single { it.path == weights }.size, w.sumOf { it.sent })
            assertTrue("from byte 0: $w", w.all { it.range == null || it.range.startsWith("bytes=0-") })
        }
    }
}
