package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.ConnectBound
import ai.quranlab.tajweedformer.cloud.ConnectTimeout
import ai.quranlab.tajweedformer.cloud.Endpoints
import ai.quranlab.tajweedformer.cloud.HostNames
import ai.quranlab.tajweedformer.cloud.ServedModel
import ai.quranlab.tajweedformer.cloud.SlowConnect
import ai.quranlab.tajweedformer.cloud.SlowFront
import ai.quranlab.tajweedformer.cloud.SlowTls
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Contract 28.12 on a model file (`ENDPOINTS_40.md`, SDK 4.0.5, 2026-11-28):
 *
 * - `model_stagger` of `endpoints_40.json` (kind `connect`): 34.4's second request at 1.5 s, the next host each HEDGE_S
 *   while no request decided and at once after an unreachable end, one per host, all sharing the budget; replayed on
 *   [Hedge.get] with a stand-in transport on a clock scaled 1:5 (each request honours the connect bound it is given).
 * - `no_progress` (item 13, SPEC 16.2): the file's no-progress clock across its requests; replayed on [Resumes] with a
 *   fake clock.
 * - On the real `HttpURLConnection`: a dead network that takes the connection ends the file in the no-progress budget
 *   (scaled: budget 12 s, HEDGE_S 3 s, no progress 24 s); a slow transfer cut twice goes on to the file.
 */
@Suppress("UNCHECKED_CAST")
class SlowConnectFileTest : OpenChecked() {
    private val v: Map<String, Any?> by lazy { ProtectedKit.vector("endpoints_40.json") }
    private fun ms(x: Any?): Long? = (x as? Number)?.let { Math.round(it.toDouble() * 1000) }

    private val saved = listOf(SlowConnect.budgetMs, SlowConnect.hedgeMs, SlowConnect.noProgressMs, Hedge.ms)
    private val fronts = ArrayList<SlowFront>()
    private val served = ArrayList<ServedModel>()
    private val dirs = ArrayList<File>()
    private var factoryBefore: SSLSocketFactory? = null

    @Before
    fun up() {
        factoryBefore = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(SlowTls.client.socketFactory)
    }

    @After
    fun down() {
        SlowConnect.budgetMs = saved[0]
        SlowConnect.hedgeMs = saved[1]
        SlowConnect.noProgressMs = saved[2]
        Hedge.ms = saved[3]
        factoryBefore?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
        fronts.forEach { it.close() }
        served.forEach { it.close() }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun temp(): File = Files.createTempDirectory("tj-slowfile-").toFile().also { dirs += it }

    @Test
    fun theLimits() {
        val l = v["limits"] as Map<String, Any?>
        assertEquals(ms(l["no_progress_s"]), SlowConnect.noProgressMs)
        assertEquals(ms(l["models_hedge_s"]), 1_500L)
        assertEquals(1_500L, Hedge.ms)
    }

    /** Every `no_progress` case on [Resumes], the clock a fake one that the pauses and the requests move. */
    @Test
    fun everyNoProgressCase() {
        val cases = v["no_progress"] as List<Map<String, Any?>>
        assertEquals(5, cases.size)
        for (c in cases) {
            var now = 0L // ns
            val r = Resumes(RetryPlan.DEFAULT, { now }, { ms -> now += ms * 1_000_000 })
            val attempts = c["attempts_are"] as List<Map<String, Any?>>
            val got = ArrayList<List<Long>>()
            var end: Pair<String, Long>? = null
            for ((i, a) in attempts.withIndex()) {
                val start = now / 1_000_000
                val bound = minOf(30_000L, r.connectLeftMs())
                val stop = when {
                    a.containsKey("dead") -> start + bound
                    a.containsKey("offline") -> start + 50
                    a.containsKey("bytes") -> {
                        now = (start + 500 + ms(a["bytes"])!!) * 1_000_000
                        r.progressed()
                        now / 1_000_000 + 30_000
                    }
                    else -> start + 500 + ms(a["complete"])!!
                }
                got += listOf(start, bound, stop)
                now = stop * 1_000_000
                if (a.containsKey("complete")) {
                    end = "installed" to stop
                    break
                }
                if (!r.again(i) {}) {
                    end = "download_failed" to stop
                    break
                }
            }
            val name = "${c["name"]}"
            val want = (c["attempts"] as List<Map<String, Any?>>).map { listOf(ms(it["start_s"]), ms(it["bound_s"]), ms(it["end_s"])) }
            assertEquals(name, want, got)
            assertEquals(name, c["end"] to ms(c["at_s"]), end!!.first to end.second)
        }
    }

    /** Every `model_stagger` case of kind `connect` on [Hedge.get], time scaled 1:5. */
    @Test
    fun everyModelStaggerCase() {
        // 1:5: a gap of half a second in a case is 100 ms here, above the platform timer's granularity (about 16 ms on
        // Windows) and a loaded runner's scheduling
        val scale = 5L
        Hedge.ms = 1_500 / scale
        SlowConnect.hedgeMs = 5_000 / scale
        SlowConnect.budgetMs = 30_000 / scale
        val cases = (v["model_stagger"] as List<Map<String, Any?>>).filter { it["kind"] == "connect" }
        assertEquals(7, cases.size)
        for (c in cases) {
            val hosts = c["hosts"] as List<Map<String, Any?>>
            val t0 = System.nanoTime()
            val started = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Long>>())
            val transport = object : HttpTransport {
                override fun get(url: String, headers: Map<String, String>): HttpResponse = get(url, headers, null)
                override fun get(url: String, headers: Map<String, String>, cancel: Cancellation?): HttpResponse {
                    val i = url.removePrefix("https://h").substringBefore('/').toInt()
                    val at = System.nanoTime()
                    started += i to (at - t0) / 1_000_000
                    val h = hosts[i]
                    // the connect bound this request was given (28.12 items 4 and 6)
                    val bound = ConnectBound.current()?.toLong() ?: SlowConnect.budgetMs
                    val endAfter = ms(h["fail_s"]) ?: ms(h["status_s"])
                    val waitMs = minOf(endAfter?.let { it / scale } ?: Long.MAX_VALUE, bound)
                    val until = at + waitMs * 1_000_000
                    while (System.nanoTime() < until) {
                        if (cancel?.isCancelled == true) throw IOException("the request was ended")
                        Thread.sleep(2)
                    }
                    if (endAfter == null || endAfter / scale > bound) throw ConnectTimeout(bound)
                    if (h.containsKey("fail_s")) throw IOException("reset")
                    return when (h["answer"] ?: "taken") {
                        "taken" -> HttpResponse(200, mapOf("content-length" to "0"), java.io.ByteArrayInputStream(ByteArray(0)))
                        "refused" -> HttpResponse(403, emptyMap(), java.io.ByteArrayInputStream("""{"error":"invalid_token"}""".toByteArray()))
                        "slow_down" -> HttpResponse(429, emptyMap(), java.io.ByteArrayInputStream("""{"error":"rate_limited"}""".toByteArray()))
                        else -> HttpResponse(503, emptyMap(), java.io.ByteArrayInputStream("""{"error":"service_unavailable"}""".toByteArray()))
                    }
                }
            }
            fun chain(k: Int): HedgeTo? = if (k >= hosts.size) null else HedgeTo("https://h$k/f", null, next = { chain(k + 1) })
            val (cls, by) = try {
                val first = chain(1)
                val (resp, winner, _) = if (first == null) {
                    ConnectBound.with(SlowConnect.budgetMs.toInt()) { Triple(transport.get("https://h0/f", emptyMap(), null), null, 0L) }
                } else Hedge.get(transport, "https://h0/f", emptyMap(), null, null, first, setOf(200))
                val o = when (resp.code) { 200 -> "taken"; 403 -> "refused"; 429 -> "slow_down"; else -> "unreachable" }
                resp.close()
                o to (if (winner == null) 0 else winner.url.removePrefix("https://h").substringBefore('/').toInt())
            } catch (_: IOException) {
                "unreachable" to null
            }
            val at = (System.nanoTime() - t0) / 1e6 * scale / 1000.0
            val name = "${c["name"]}"
            assertEquals(name, c["class"], cls)
            if (cls != "unreachable") assertEquals(name, (c["by"] as Number).toInt(), by)
            assertTrue("$name: ended at $at s, the case says ${c["at_s"]}", Math.abs(at - (c["at_s"] as Number).toDouble()) < 1.2)
            val want = (c["starts"] as List<Map<String, Any?>>).map { (it["host"] as Number).toInt() to (it["at_s"] as Number).toDouble() }
            val gotStarts = synchronized(started) { started.toList() }.sortedBy { it.second }
            assertEquals(name, want.map { it.first }, gotStarts.map { it.first })
            for ((w, g) in want.zip(gotStarts)) assertTrue("$name: host ${w.first} started at ${g.second * scale / 1000.0} s, the case says ${w.second}",
                Math.abs(g.second * scale / 1000.0 - w.second) < 1.2)
        }
    }

    // ------------------------------------------------------------------ on the real HttpURLConnection

    private fun downloader(base: String, ep: Endpoints, retry: RetryPlan) =
        ModelDownloader(temp(), base, UrlConnectionTransport(), null, RangePlan.DEFAULT, retry, ModelHosts.of(base, ep))

    /** A dead network that takes the connection (every `models` host accepts TCP and never answers its handshake): the
     *  file ends `download_failed` within the no-progress budget, not after six whole budgets and the pauses. */
    @Test
    fun aDeadNetworkThatTakesTheConnectionEndsInTheNoProgressBudget() {
        SlowConnect.budgetMs = 12_000
        SlowConnect.hedgeMs = 3_000
        SlowConnect.noProgressMs = 24_000
        val b = ServedModel.of().also { served += it }
        val m = ModelManifest.parse(File(b.root, ModelManifest.FILE_NAME).readBytes())
        val e = m.files.first { it.localPath == "frontend.zfw" }
        val hosts = HostNames.MODELS.take(2)
        val ep = Endpoints.mapped(HostNames.API, hosts, hosts.associateWith { SlowFront(0, -1).also { f -> fronts += f }.origin })
        val base = "https://${hosts[0]}/${ServedModel.REPO}/${b.build}/${ServedModel.FOLDER}/"
        val t = System.nanoTime()
        val ok = try { downloader(base, ep, RetryPlan.DEFAULT).fetch(e).ok } catch (_: Exception) { false }
        val s = (System.nanoTime() - t) / 1e9
        println("a dead network that takes the connection: download_failed after ${"%.1f".format(s)} s (no-progress budget 24 s; " +
            "with a whole budget per request and the five resumes it would be about 103 s)")
        assertFalse(ok)
        // two requests (0 to 12 s, 13 to 24 s), then the next pause would end past the budget
        assertTrue("ended in the no-progress budget: $s s", s in 23.0..34.0)
    }

    /** A slow transfer cut twice: each request brings bytes, so the no-progress clock starts again and the file
     *  is installed, though the whole takes far longer than the no-progress budget. */
    @Test
    fun aSlowTransferCutTwiceGoesOnToTheFile() {
        SlowConnect.noProgressMs = 3_000
        val b = ServedModel.of().also { served += it }
        val m = ModelManifest.parse(File(b.root, ModelManifest.FILE_NAME).readBytes())
        val e = m.files.first { it.localPath == "frontend.zfw" }
        // the file in about 10 s, each answer cut after a third of it (about 3.3 s of bytes, past the 3 s budget)
        b.bytesPerSecond = { p -> if (p.endsWith(e.path)) maxOf(1L, e.size / 10) else null }
        b.cut = { p -> if (p.endsWith(e.path)) maxOf(1L, (e.size + 2) / 3) else null }
        val hosts = HostNames.MODELS.take(1)
        val ep = Endpoints.mapped(HostNames.API, hosts, mapOf(hosts[0] to b.url))
        val base = "https://${hosts[0]}/${ServedModel.REPO}/${b.build}/${ServedModel.FOLDER}/"
        val t = System.nanoTime()
        val r = downloader(base, ep, RetryPlan(longArrayOf(10, 10, 10, 10, 10))).fetch(e)
        val s = (System.nanoTime() - t) / 1e9
        println("a slow transfer cut twice: installed after ${"%.1f".format(s)} s (no-progress budget 3 s)")
        assertTrue(r.ok)
        assertTrue("longer than the no-progress budget: $s s", s > 3.0)
        assertTrue("it was resumed: ${b.requests}", b.requests.count { it.path.endsWith(e.path) } >= 2)
    }
}
