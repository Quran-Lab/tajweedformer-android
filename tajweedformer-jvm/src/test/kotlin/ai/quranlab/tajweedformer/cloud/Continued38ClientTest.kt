package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.Continued
import ai.quranlab.tajweedformer.DownloadTally
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Contract 38.8 (SDK 4.0.5) through the public Client with the REAL Core and the two-context test build: a first
 * process's `prefetch()` is cut in the weights (3,000 of 4,063 bytes kept, the download owed), then a new process of the
 * install goes on with it, carried by the app's call, the platform's work or the Client's start. The day's `downloads`
 * entries (what was sealed, sent and is still counted) say who carried it: `continued` once under that carrier,
 * `resumed` once (not per file), the kept kB, `handed` for the work while the app is away, and `resume_ms` for the
 * start's resume only. Each body is one the server takes ([ContinuityRules]).
 */
class Continued38ClientTest : ai.quranlab.tajweedformer.OpenChecked() {
    private lateinit var kit: TwoContextKit
    private val clients = ArrayList<TajweedClient>()
    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel8", "tensor_g3", 14, "14"))

    private class Job : BackgroundDownloads {
        override fun owe() {}
        override fun settled() {}
    }

    @Before
    fun up() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        kit = TwoContextKit()
        DownloadTally.RESUME_TIMED.set(false)
        // the bodies of a 4.0.5 SDK (the server takes the fields from 4.0.5 on)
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

    /** The first process: prefetch() cut in the weights, the download owed; its Client closed. */
    private suspend fun cutFirst() {
        val weights = kit.manifest.files.single { it.role == "weights" }.path
        kit.served.cut = { p -> if (p == weights) 3_000L else null }
        val first = client()
        try { first.prefetch() } catch (_: TajweedError) {}
        first.close()
        kit.served.cut = null
        assertTrue("owed after the cut", owedFile.isFile)
    }

    /** Every `downloads` entry of the day: in the bodies the stand-in received, those sealed and waiting, and today's. */
    @Suppress("UNCHECKED_CAST")
    private fun entries(c: TajweedClient): List<Map<String, Any?>> {
        val bodies = LinkedHashMap<String, Map<String, Any?>>()
        for (s in kit.stub.seen("/v1/events")) s.json?.let { b -> bodies[b["report_id"] as String] = b }
        for (f in c.cloud.telemetry.pendingReports()) (Json.parse(f.readText()) as Map<String, Any?>).let { b -> bodies[b["report_id"] as String] = b }
        c.cloud.telemetry.peek(ctx)?.let { bodies["today"] = it }
        val all = bodies.values.flatMap { (it["downloads"] as? List<Map<String, Any?>>) ?: emptyList() }
        for (e in all) assertEquals("the server takes ${Json.write(e)}", null, ContinuityRules.problem(e))
        return all
    }

    private fun n(v: Any?): Long = (v as? Number)?.toLong() ?: 0L

    private fun sum(es: List<Map<String, Any?>>, key: String, sub: String? = null): Long =
        es.sumOf { e -> n(if (sub == null) e[key] else (e[key] as? Map<*, *>)?.get(sub)) }

    private fun resumeMs(es: List<Map<String, Any?>>): Long = es.sumOf { e -> (e["resume_ms"] as? List<*>)?.sumOf { n(it) } ?: 0L }

    private fun describe(es: List<Map<String, Any?>>) = es.joinToString("; ") { Json.write(it) }

    @Test
    fun theAppsCallGoesOnAndIsCall() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            val c = client()
            c.prefetch()
            val es = entries(c)
            println("38.8, the app's call: ${describe(es)}")
            assertEquals(describe(es), 1L, sum(es, "continued", "call"))
            assertEquals(describe(es), 0L, sum(es, "continued", "start") + sum(es, "continued", "system"))
            assertEquals("once per download: ${describe(es)}", 1L, sum(es, "resumed"))
            assertTrue("the kept kB: ${describe(es)}", sum(es, "resumed_kb") >= 3)
            assertEquals(0L, sum(es, "handed"))
            assertEquals(0L, resumeMs(es))
        }
    }

    @Test
    fun theWorkGoesOnWhileTheAppIsAwayAndIsSystemAndHanded() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            val c = client()
            // no launch in the foreground: the app is away
            assertTrue(!c.cloud.inForeground)
            assertEquals(Continued.DONE, c.continueDownload())
            val es = entries(c)
            println("38.8, the work, the app away: ${describe(es)}")
            assertEquals(describe(es), 1L, sum(es, "continued", "system"))
            assertEquals(describe(es), 1L, sum(es, "handed"))
            assertEquals(describe(es), 1L, sum(es, "resumed"))
            assertTrue(sum(es, "resumed_kb") >= 3)
            assertEquals(0L, sum(es, "continued", "call") + sum(es, "continued", "start"))
            assertEquals(0L, resumeMs(es))
        }
    }

    @Test
    fun theWorkWhileTheAppIsInFrontIsSystemNotHanded() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            val c = client()
            c.cloud.inForeground = true
            assertEquals(Continued.DONE, c.continueDownload())
            val es = entries(c)
            assertEquals(describe(es), 1L, sum(es, "continued", "system"))
            assertEquals(describe(es), 0L, sum(es, "handed"))
        }
    }

    @Test
    fun theStartsResumeIsStartAndTimed() = runBlocking {
        withTimeout(120_000) {
            cutFirst()
            // the next process: a Client that starts by itself, and no call of the app
            val c = client(autoLaunch = true)
            val until = System.currentTimeMillis() + 60_000
            while (owedFile.isFile && System.currentTimeMillis() < until) Thread.sleep(50)
            assertTrue("the start's resume finished the download", !owedFile.isFile)
            val es = entries(c)
            println("38.8, the start's resume: ${describe(es)}")
            assertEquals(describe(es), 1L, sum(es, "continued", "start"))
            assertEquals(describe(es), 1L, resumeMs(es))
            assertEquals(describe(es), 1L, sum(es, "resumed"))
            assertTrue(sum(es, "resumed_kb") >= 3)
            assertEquals(0L, sum(es, "continued", "call") + sum(es, "continued", "system") + sum(es, "handed"))
        }
    }
}
