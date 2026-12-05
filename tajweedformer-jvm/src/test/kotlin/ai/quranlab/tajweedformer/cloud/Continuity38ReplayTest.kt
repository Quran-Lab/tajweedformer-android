package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.Continued
import ai.quranlab.tajweedformer.DownloadTally
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.OwedDownload
import ai.quranlab.tajweedformer.OwedRecord
import ai.quranlab.tajweedformer.RangedFetch
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.Dispatchers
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

/**
 * Contract 38.10 (SDK 4.0.5), `continuity_40.json` replayed through the public Client with the REAL Core and the
 * two-context test build: `relaunch` (the state an earlier process left and what the next start does) and `record`
 * (what keeps or removes the owed record). The vectors' file is the build's weights scaled to them (54,765,312 bytes to
 * the test build's 4,063: every byte position by the same ratio), `io.json.qle` its tokens file, and the host the one
 * model host of the stand-in. Android's cases only: the Apple cases (7: iOS's background tasks, section 35's ranges in
 * an Apple part, the order of three downloads of which one is an update of the SDK's own) are its SDK's;
 * `part_other_host` needs a second model host and P moved to it, which the stand-in kit does not serve; `ranges_401`
 * needs 4.0.1's 8 MiB ranges, larger than the test build's weights, and is replayed at its own size by
 * ContinuityAnswers38Test. Fails when a case of the file is neither replayed nor named here.
 */
class Continuity38ReplayTest : ai.quranlab.tajweedformer.OpenChecked() {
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
        DownloadTally.RESUME_TIMED.set(false)
        TelemetryPayload.sdkVersion = "4.0.5"
    }

    /** The kit of the case running, closed with it. */
    private var kitOpen = false

    @After
    fun down() {
        closeAll()
        if (kitOpen) kit.close()
        DownloadTally.RESUME_TIMED.set(false)
        TelemetryPayload.sdkVersion = ai.quranlab.tajweedformer.SdkInfo.VERSION
    }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any?> by lazy {
        Json.parse(String(javaClass.getResourceAsStream("/steering/continuity_40.json")!!.readBytes(), Charsets.UTF_8)) as Map<String, Any?>
    }

    private fun closeAll() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
    }

    private fun client(autoLaunch: Boolean = false): TajweedClient {
        closeAll()
        return kit.client(downloads = Job(), autoLaunch = autoLaunch).also { clients += it }
    }

    private val owedFile: File get() = File(File(kit.storage, "models"), "download.json")
    private val weights: String get() = kit.manifest.files.single { it.role == "weights" }.path
    private val tokens: String get() = kit.manifest.files.single { it.role == "tokens" }.path
    private val size: Long get() = kit.manifest.files.single { it.role == "weights" }.size
    private val served: File get() = File(kit.served.root, weights)

    /** A byte position of the vectors' 54,765,312-byte file, on the test build's weights. */
    private fun scaled(v: Long): Long = v * size / 54_765_312L

    private fun cdn(path: String): File? = File(kit.storage, "models").walkTopDown().firstOrNull { it.isFile && it.path.replace('\\', '/').endsWith("/cdn/$path") }
    private fun part(): File = cdn("$weights.part")!!

    private fun asked(p: String) = synchronized(kit.served.requests) { kit.served.requests.filter { it.path == p } }

    private fun waitFor(ms: Long, ok: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!ok() && System.currentTimeMillis() < until) Thread.sleep(25)
        return ok()
    }

    private fun waitOwedGone() = assertTrue("the start's resume ended the download", waitFor(120_000) { !owedFile.isFile })

    /**
     * The earlier process: a prefetch() cut in the weights at [cut]; with [tokensToo] nothing of the tokens file kept
     * (removed after the cut: a cut of its own could end the call before the weights' bytes came).
     */
    private fun cutFirst(cut: Long, tokensToo: Boolean = false) = runBlocking {
        kit.served.cut = { p -> if (p == weights) cut else null }
        try { client().prefetch() } catch (_: TajweedError) {}
        closeAll()
        kit.served.cut = null
        assertTrue("owed", owedFile.isFile)
        assertEquals("the weights cut where asked", cut, part().length())
        if (tokensToo) File(kit.storage, "models").walkTopDown().filter { it.isFile && it.name.startsWith(File(tokens).name.removeSuffix(".qle")) }
            .forEach { assertTrue(it.delete()) }
        // the cut answer is recorded when its exchange ends
        assertTrue(waitFor(120_000) { asked(weights).isNotEmpty() })
        Thread.sleep(200)
        kit.served.requests.clear()
    }

    /** Every `downloads` entry of the day: sent, sealed and waiting, and today's. */
    @Suppress("UNCHECKED_CAST")
    private fun entries(c: TajweedClient): List<Map<String, Any?>> {
        val bodies = LinkedHashMap<String, Map<String, Any?>>()
        for (s in kit.stub.seen("/v1/events")) s.json?.let { b -> bodies[b["report_id"] as String] = b }
        for (f in c.cloud.telemetry.pendingReports()) (Json.parse(f.readText()) as Map<String, Any?>).let { b -> bodies[b["report_id"] as String] = b }
        c.cloud.telemetry.peek(ctx)?.let { bodies["today"] = it }
        return bodies.values.flatMap { (it["downloads"] as? List<Map<String, Any?>>) ?: emptyList() }
    }

    private fun count(es: List<Map<String, Any?>>, key: String, sub: String): Long =
        es.sumOf { e -> ((e[key] as? Map<*, *>)?.get(sub) as? Number)?.toLong() ?: 0L }

    // ------------------------------------------------------------------------------------------------ relaunch

    private fun resumedFrom(cut: Long, ifRange: Boolean = true) {
        val w = asked(weights)
        assertEquals("one request for the weights: $w", 1, w.size)
        assertEquals("bytes=$cut-", w[0].range)
        assertEquals("If-Range: $w", ifRange, w[0].ifRange != null)
        assertEquals("no byte twice", size - cut, w[0].sent)
    }

    private fun relaunch(name: String, c0: Map<String, Any?>) {
        val k20 = scaled(20_000_000)
        when (name) {
            "part_same_host" -> {
                cutFirst(k20, tokensToo = true)
                val c = client(autoLaunch = true)
                waitOwedGone()
                resumedFrom(k20)
                assertEquals("the tokens file whole", listOf<String?>(null), asked(tokens).map { it.range })
                assertEquals(1L, count(entries(c), "continued", "start"))
            }
            "token_stale" -> {
                cutFirst(k20)
                val stored = File(kit.storage, "cloud").walkTopDown().filter { it.name == "token.json" }.toList()
                assertTrue("a stored token", stored.isNotEmpty())
                stored.forEach { assertTrue(it.delete()) }
                val attests = kit.stub.seen("/v1/attest").size
                client(autoLaunch = true)
                waitOwedGone()
                assertTrue("the attest first", kit.stub.seen("/v1/attest").size > attests)
                resumedFrom(k20)
            }
            "no_network" -> {
                cutFirst(k20)
                kit.connection = "none"
                kit.served.down = true
                kit.stub.down = true
                val c = client(autoLaunch = true)
                Thread.sleep(1_500)
                assertTrue("nothing asked with no network", kit.served.requests.isEmpty())
                assertTrue("still owed", owedFile.isFile)
                // the system reports a network: Android's work runs (CONNECTED), from the kept bytes
                kit.connection = "unmetered"
                kit.served.down = false
                kit.stub.down = false
                assertEquals(Continued.DONE, c.continueDownload())
                resumedFrom(k20)
            }
            "stop_held" -> {
                cutFirst(k20)
                File(File(kit.storage, "cloud"), "models-removal-owed").writeText("owed\n")
                client(autoLaunch = true)
                Thread.sleep(1_000)
                assertTrue("the owed record gone", !owedFile.isFile)
                assertTrue("no model file left", File(kit.storage, "models").walkTopDown().none { it.isFile })
                assertTrue("nothing asked", kit.served.requests.isEmpty())
            }
            "nothing_owed" -> {
                cutFirst(k20)
                assertTrue(owedFile.delete())
                client(autoLaunch = true)
                Thread.sleep(1_500)
                assertTrue("nothing asked at the start (13.4): ${kit.paths()}", kit.served.requests.isEmpty())
            }
            "left_by_404" -> {
                val k = scaled(33_554_432)
                cutFirst(k)
                owedFile.writeText(Json.write(linkedMapOf("version" to null)))
                client(autoLaunch = true)
                waitOwedGone()
                resumedFrom(k)
            }
            "full_unchecked" -> {
                cutFirst(k20, tokensToo = true)
                java.io.FileOutputStream(part(), true).use { it.write(served.readBytes(), k20.toInt(), (size - k20).toInt()) }
                val c = client(autoLaunch = true)
                waitOwedGone()
                assertTrue("the whole part hashed, nothing asked for it: ${asked(weights)}", asked(weights).isEmpty())
                assertEquals(listOf<String?>(null), asked(tokens).map { it.range })
                assertTrue(entries(c).sumOf { (it["resumed_kb"] as? Number)?.toLong() ?: 0L } >= size / 1000)
            }
            "full_bad_hash", "part_too_long", "map_unreadable" -> {
                cutFirst(k20)
                val why = (c0["actions"] as List<*>).map { it as List<*> }.single { it[0] == "restart" }[2] as String
                when (why) {
                    "hash" -> part().writeBytes(ByteArray(size.toInt()) { 7 })
                    "too_long" -> part().writeBytes(ByteArray(size.toInt() + 10) { 7 })
                    "map" -> File(part().parentFile, File(weights).name + RangedFetch.MAP_SUFFIX).writeText("not a map")
                }
                val c = client(autoLaunch = true)
                waitOwedGone()
                assertEquals("$why: the weights from byte 0: ${asked(weights)}", null, asked(weights).last().range)
                assertEquals(1L, count(entries(c), "restarted", why))
            }
            "beside_after_validator_change" -> {
                // the earlier process: bytes of a version the host no longer has (another validator); its resume got the
                // whole new file beside them and was cut there: Android takes what arrived in their place at the cut
                val k30 = scaled(30_000_000)
                val k10 = scaled(10_000_000)
                cutFirst(k30)
                part().writeBytes(ByteArray(k30.toInt()) { 7 })
                // the validator as the SDK wrote it (the ETag and its host), the ETag of the version gone
                val v = File(part().path + ".v")
                val lines = v.readText().trim().lines()
                v.writeText((listOf("\"old\"") + lines.drop(1)).joinToString("\n"))
                kit.served.cut = { p -> if (p == weights) k10 else null }
                val a = client()
                assertEquals(Continued.RETRY, a.continueDownload())
                assertEquals("one request: the whole new file beside, cut: ${asked(weights)}", listOf(200), asked(weights).map { it.status })
                val validator = File(part().path + ".v").readText().trim()
                assertEquals(k10, part().length())
                kit.served.cut = null
                kit.served.requests.clear()
                val c = client(autoLaunch = true)
                waitOwedGone()
                resumedFrom(k10)
                assertEquals(validator.lines().first(), asked(weights).single().ifRange)
                assertEquals(1L, count(entries(c), "restarted", "validator"))
            }
            "superseded_by_app" -> {
                cutFirst(k20)
                val nb = kit.newerBuild()
                kit.offer(nb)
                client().cloud.refreshConfig(silentReport = true)
                closeAll()
                kit.served.requests.clear()
                client(autoLaunch = true)
                waitOwedGone()
                assertTrue("the new build's manifest: ${kit.paths()}", kit.paths().contains("$nb/manifest.json"))
                assertTrue("nothing of the old build", asked(weights).isEmpty())
            }
            "lease_asked_beside" -> {
                cutFirst(k20)
                assertTrue(File(File(kit.storage, "core"), "lease.json").delete())
                // SDK 4.1.0: the kept leases too, else the build's kept lease opens it with no request
                File(File(kit.storage, "core"), "kept").deleteRecursively()
                // and what this process kept of them in memory (the relaunch is a new process)
                ai.quranlab.tajweedformer.core.UpdateWindows.newProcessForTests()
                val asks = kit.stub.seen("/v1/model-key").size
                client(autoLaunch = true)
                waitOwedGone()
                assertTrue("the lease asked", kit.stub.seen("/v1/model-key").size > asks)
                resumedFrom(k20)
            }
            "superseded_update" -> {
                cutFirst(k20)
                val r = OwedRecord.read(owedFile)!!
                val d = r.cpu()!!
                OwedRecord.write(owedFile, OwedRecord(r.version, listOf(d.copy(kind = OwedDownload.UPDATE, by = OwedDownload.SDK))))
                val nb = kit.newerBuild()
                kit.offer(nb)
                client().cloud.refreshConfig(silentReport = true)
                closeAll()
                kit.served.requests.clear()
                client(autoLaunch = true)
                waitOwedGone()
                assertTrue("nothing asked: ${kit.paths()}", kit.served.requests.none { it.path != "manifest.json" && !it.path.endsWith("/manifest.json") })
            }
            else -> throw AssertionError("$name: not replayed")
        }
    }

    @Test
    fun theRelaunchVectors() {
        @Suppress("UNCHECKED_CAST")
        val cases = doc["relaunch"] as List<Map<String, Any?>>
        val notHere = setOf("part_other_host", "ranges_401")
        var replayed = 0
        var apple = 0
        var skipped = 0
        for (c in cases) {
            val name = c["name"] as String
            if ((c["state"] as Map<*, *>)["platform"] != "android") {
                apple++
                continue
            }
            if (name in notHere) {
                skipped++
                continue
            }
            kit = TwoContextKit()
            kitOpen = true
            try {
                println("38.10 relaunch: $name")
                relaunch(name, c)
                replayed++
            } finally {
                closeAll()
                kit.close()
                kitOpen = false
                DownloadTally.RESUME_TIMED.set(false)
            }
        }
        println("38.10 relaunch: $replayed replayed, $apple Apple's, $skipped not in the stand-in ($notHere)")
        assertEquals("every case read", cases.size, replayed + apple + skipped)
        assertEquals(23, cases.size)
        assertEquals(7, apple)
        assertEquals(14, replayed)
    }

    // ------------------------------------------------------------------------------------------------ record

    private fun record(stoppedBy: String): Boolean = runBlocking {
        withTimeout(300_000) {
            when (stoppedBy) {
                "ready" -> client().prefetch()
                "remove_models" -> {
                    cutFirst(1_000)
                    client().removeModels()
                }
                "stop" -> {
                    cutFirst(1_000)
                    client().removeModelsForStop()
                }
                "cancelled", "close", "left" -> {
                    cutFirst(1_000)
                    kit.served.bytesPerSecond = { p -> if (p == weights) 400L else null }
                    val c = client()
                    val call = async(Dispatchers.IO) { try { c.prefetch() } catch (_: Exception) {} }
                    assertTrue(waitFor(120_000) { part().length() > 1_100 })
                    when (stoppedBy) {
                        "cancelled" -> call.cancel()
                        "close" -> c.close()
                        "left" -> c.background()
                    }
                    if (stoppedBy == "left") assertTrue("owed while the app is away", owedFile.isFile)
                    else call.join()
                    kit.served.bytesPerSecond = null
                    if (stoppedBy == "left") return@withTimeout owedFile.isFile.also { call.join() }
                }
                "failed" -> {
                    cutFirst(1_000)
                    kit.served.answer = { p, _ -> if (p == weights) ServedModel.Answer(503) else null }
                    try { client().prefetch() } catch (_: TajweedError) {}
                    kit.served.answer = null
                }
                "killed" -> {
                    // nothing runs at a kill: the record is there from before the first request of a file
                    var at: Boolean? = null
                    kit.served.onRequest = { p -> if (p == weights && at == null) at = owedFile.isFile }
                    kit.served.cut = { p -> if (p == weights) 1_000L else null }
                    try { client().prefetch() } catch (_: TajweedError) {}
                    kit.served.cut = null
                    assertEquals("written before the first request", true, at)
                }
                "no_network" -> {
                    cutFirst(1_000)
                    kit.connection = "none"
                    kit.served.down = true
                    try { client().prefetch() } catch (_: TajweedError) {}
                    kit.served.down = false
                    kit.connection = "unmetered"
                }
                else -> throw AssertionError("$stoppedBy: not replayed")
            }
            owedFile.isFile
        }
    }

    @Test
    fun theRecordVectors() {
        @Suppress("UNCHECKED_CAST")
        val cases = doc["record"] as List<Map<String, Any?>>
        var read = 0
        for (c in cases) {
            val by = c["stopped_by"] as String
            kit = TwoContextKit()
            kitOpen = true
            try {
                val kept = record(by)
                assertEquals("$by: the owed record", c["owed_record"], if (kept) "keep" else "remove")
                read++
            } finally {
                closeAll()
                kit.close()
                kitOpen = false
            }
        }
        assertEquals("every case read", cases.size, read)
        assertEquals(9, read)
    }
}
