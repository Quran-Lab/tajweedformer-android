package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.Endpoints
import ai.quranlab.tajweedformer.cloud.HostNames
import ai.quranlab.tajweedformer.cloud.ModelHostMeter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections

/**
 * Contract 35 and 34.4 (SDK 4.0.5) on the real download code ([ModelDownloader], [SplitSession], [Hedge]) against
 * paced loopback hosts: two `models` hosts of one endpoint set, the second a stand-in for the next host of the order.
 * The decide's constants are a test build's (35.4: a test build may set each), scaled so a case takes seconds.
 */
class SplitHookTest : OpenChecked() {
    private val dirs = ArrayList<File>()
    private val hosts = ArrayList<PacedHost>()
    private val names = listOf(HostNames.MODELS[0], HostNames.MODELS[1])

    @After
    fun cleanUp() {
        hosts.forEach { it.close() }
        dirs.forEach { it.deleteRecursively() }
        Hedge.ms = 1_500
    }

    private fun temp(): File = Files.createTempDirectory("tj-split-").toFile().also { dirs += it }

    /** The test build's constants: a 4 MiB file is judged after 1 s, and slow when it needs 2 s more. */
    private val fast = SplitConstants(tickMs = 100, warmupMs = 400, windowMs = 600, etaMinMs = 2_000, leftMin = 1L shl 20, stallMs = 400,
        floorBps = 64_000, stealMin = 256L shl 10, stealEtaMinMs = 500, phoneBoundMs = 60_000)

    private val bytes = ByteArray(4 shl 20).also { java.util.Random(7).nextBytes(it) }
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val entry = ModelManifest.FileEntry("weights.bin", bytes.size.toLong(), sha, listOf("*"), "*", "*", "weights",
        ModelManifest.Need.REQUIRED, ModelManifest.Encoding.IDENTITY)

    /** The counts the decide and the requests made, per host. */
    private class Meter : ModelHostMeter {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun request(host: String, ttfbMs: Long?) { calls += "request $host ${ttfbMs != null}" }
        override fun unreachable(host: String) { calls += "unreachable $host" }
        override fun transfer(host: String, bytes: Long, nanos: Long) {}
        override fun file(host: String) { calls += "file $host" }
        override fun hedged(host: String) { calls += "hedged $host" }
        override fun split(host: String, field: String, n: Long) { calls += "$field $host" + if (field == "gain") " $n" else "" }
        override fun wasted(host: String, bytes: Long) { calls += "wasted $host" }
        fun count(s: String) = synchronized(calls) { calls.count { it == s } }
        fun any(prefix: String) = synchronized(calls) { calls.any { it.startsWith(prefix) } }
    }

    private class Rig(val ep: Endpoints, val d: ModelDownloader, val meter: Meter, val root: File)

    private fun rig(a: PacedHost, b: PacedHost): Rig {
        val ep = Endpoints.mapped(HostNames.API, names, mapOf(names[0] to a.url, names[1] to b.url))
        val meter = Meter()
        ep.meter = meter
        val base = "https://${names[0]}/m/"
        val root = temp()
        val d = ModelDownloader(root, base, UrlConnectionTransport(), null, RangePlan.DEFAULT, RetryPlan(longArrayOf(50, 50, 50, 50, 50)), ModelHosts.of(base, ep))
        return Rig(ep, d, meter, root)
    }

    private fun plan(r: Rig, shareOn: Boolean = true, memory: SplitMemory = SplitMemory()) = SplitPlan(shareOn, emptyList(), "wifi", memory,
        count = { f, h, n -> r.meter.split(h, f, n) }, wasted = { h, b -> r.meter.wasted(h, b) },
        settle = { h -> r.ep.settled(r.ep.models, h, false) }, constants = fast)

    private fun host(rate: Int = 0): PacedHost = PacedHost(bytes, rate).also { hosts += it }

    private fun fileOf(r: Rig): ByteArray = File(r.root, entry.path).readBytes()

    @Test
    fun aThrottledFirstHostTakesTheSecondForItsTailAndPBecomesIt() {
        val a = host(rate = 300_000)
        val b = host()
        val r = rig(a, b)
        val t0 = System.nanoTime()
        val res = r.d.fetch(entry, split = plan(r))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(res.ok)
        assertArrayEquals("the file's bytes, from two hosts", bytes, fileOf(r))
        // B's range: its own Range to the file's last byte, never If-Range
        val ranges = b.requests.filter { it.range != null }
        assertTrue("B served a range: ${b.requests}", ranges.isNotEmpty())
        assertTrue(ranges.all { it.ifRange == null })
        assertTrue(ranges.any { it.range!!.endsWith("-${bytes.size - 1}") })
        // the decide's counts: would_probe and the verdict on A, probes on B; a server-bound verdict (P is B)
        assertEquals(1, r.meter.count("would_probe ${names[0]}"))
        assertEquals(1, r.meter.count("probes ${names[1]}"))
        assertTrue(r.meter.calls.toString(), r.meter.any("gain ${names[0]}"))
        assertEquals("P is the second host after a server-bound verdict", names[1], r.ep.models.order(r.ep.now()).first[0])
        // one host alone takes 14 s at 300 kB/s
        assertTrue("finished in $ms ms", ms < 9_000)
        assertFalse("no side file is left", SplitFiles.sides(File(r.root, entry.path + ".part")).isNotEmpty())
    }

    @Test
    fun outsideTheShareTheSameRequestsAsOneHostAndTheProbeIsCounted() {
        val a = host(rate = 1_000_000)
        val b = host()
        val r = rig(a, b)
        val res = r.d.fetch(entry, split = plan(r, shareOn = false))
        assertTrue(res.ok)
        assertArrayEquals(bytes, fileOf(r))
        assertEquals("one GET of the whole file, no Range: ${a.requests}", listOf<String?>(null), a.requests.map { it.range })
        assertEquals("the second host is never asked", 0, b.requests.size)
        assertEquals(1, r.meter.count("would_probe ${names[0]}"))
        assertEquals(0, r.meter.count("probes ${names[1]}"))
        assertEquals(names[0], r.ep.models.order(r.ep.now()).first[0])
    }

    @Test
    fun aFastHostIsOneRequest() {
        val a = host()
        val b = host()
        val r = rig(a, b)
        assertTrue(r.d.fetch(entry, split = plan(r)).ok)
        assertArrayEquals(bytes, fileOf(r))
        assertEquals(listOf<String?>(null), a.requests.map { it.range })
        assertEquals(0, b.requests.size)
        assertFalse(r.meter.any("would_probe"))
    }

    @Test
    fun aSecondHostThatAnswersARangeWithTheWholeFileIsIgnoredAndTheFirstGoesOn() {
        val a = host(rate = 1_000_000)
        val b = host().also { it.ignoreRange = true }
        val r = rig(a, b)
        assertTrue(r.d.fetch(entry, split = plan(r)).ok)
        assertArrayEquals(bytes, fileOf(r))
        assertTrue(b.requests.isNotEmpty())
        assertEquals("P stays on the first host", names[0], r.ep.models.order(r.ep.now()).first[0])
    }

    @Test
    fun aStalledFirstHostIsCutAtItsByteAndTheFileGoesOnTheSecond() {
        val a = host().also { it.stallAfter = 1_500_000 }
        val b = host()
        val r = rig(a, b)
        assertTrue(r.d.fetch(entry, split = plan(r)).ok)
        assertArrayEquals(bytes, fileOf(r))
        // 34.5's cut, at A's byte: one range on B from there to the end
        assertEquals(1, r.meter.count("slow_switches ${names[0]}"))
        val ranges = b.requests.mapNotNull { it.range }
        assertTrue(ranges.toString(), ranges.any { it.startsWith("bytes=") && it.endsWith("-${bytes.size - 1}") })
        assertNull("a cut is not unreachable", r.meter.calls.firstOrNull { it == "unreachable ${names[0]}" })
    }

    @Test
    fun theHedgeAskesTheNextHostWhenTheFirstIsSilentAndCancelsTheFirst() {
        Hedge.ms = 300
        val a = host().also { it.statusDelayMs = 3_000 }
        val b = host()
        val r = rig(a, b)
        val t0 = System.nanoTime()
        assertTrue(r.d.fetch(entry).ok)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertArrayEquals(bytes, fileOf(r))
        assertEquals(1, b.requests.size)
        assertNull("the second request never carries If-Range", b.requests[0].ifRange)
        assertEquals(1, r.meter.count("hedged ${names[0]}"))
        assertTrue("the file did not wait for the silent host ($ms ms)", ms < 2_500)
        assertEquals("the host whose answer was taken is P", names[1], r.ep.models.order(r.ep.now()).first[0])
        assertEquals("a hedged-away host is no failover", null, r.ep.lastFailover)
    }

    /**
     * Contract 34.4, `steering_40.json` `hedge` (7 cases), through [Hedge.get] with a transport whose answers come at the
     * case's times, scaled by half (`hedge_s` 1.5 s is 0.75 s here): who decides and how it ends.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun theHedgeVectors() {
        val doc = Json.parse(javaClass.getResourceAsStream("/steering/steering_40.json")!!.use { it.readBytes().toString(Charsets.UTF_8) }) as Map<String, Any?>
        val hedge = doc["hedge"] as Map<String, Any?>
        val scale = 500.0
        Hedge.ms = ((hedge["hedge_s"] as Double) * scale).toLong()
        val cases = hedge["cases"] as List<Map<String, Any?>>
        assertEquals(7, cases.size)
        for (c in cases) {
            val name = c["name"] as String
            val first = c["first"] as List<Any?>
            val second = c["second"] as List<Any?>?
            val sentAt = Collections.synchronizedList(ArrayList<String>())
            val t0 = System.nanoTime()
            val transport = object : HttpTransport {
                override fun get(url: String, headers: Map<String, String>): HttpResponse = get(url, headers, null)
                override fun get(url: String, headers: Map<String, String>, cancel: Cancellation?): HttpResponse {
                    val which = if (url.contains("first")) first else second!!
                    sentAt += url
                    val until = System.nanoTime() + ((which[0] as Double) * scale * 1_000_000).toLong()
                    while (System.nanoTime() < until) {
                        if (cancel?.isCancelled == true) throw IOException("the request was ended")
                        Thread.sleep(5)
                    }
                    return when (which[1]) {
                        "taken" -> HttpResponse(200, mapOf("content-length" to "0"), java.io.ByteArrayInputStream(ByteArray(0)))
                        "refused" -> HttpResponse(403, emptyMap(), java.io.ByteArrayInputStream("""{"error":"invalid_token"}""".toByteArray()))
                        "slow_down" -> HttpResponse(429, emptyMap(), java.io.ByteArrayInputStream("""{"error":"rate_limited"}""".toByteArray()))
                        else -> throw IOException("unreachable")
                    }
                }
            }
            var bothFailed = false
            val to = HedgeTo("https://second/", null, bothFailed = { bothFailed = true })
            val (outcome, by) = try {
                val (resp, by, _) = Hedge.get(transport, "https://first/", emptyMap(), null, null, to, setOf(200))
                val isSecond = by != null
                val o = when (resp.code) { 200 -> "taken"; 403 -> "refused"; 429 -> "slow_down"; else -> "unreachable" }
                resp.close()
                o to (if (isSecond) "second" else "first")
            } catch (_: IOException) {
                "unreachable" to null
            }
            val at = (System.nanoTime() - t0) / 1e9 / scale * 1000.0
            assertEquals(name, c["outcome"], outcome)
            assertEquals(name, c["decided_by"], by)
            assertEquals(name, c["second_sent_at"] != null, sentAt.any { it.contains("second") })
            assertEquals(name, c["decided_by"] == null, bothFailed)
            // when it ended, within a fifth of a second of the case's time (scaled back)
            assertTrue("$name: ended at $at s, the case says ${c["at"]}", Math.abs(at - (c["at"] as Double)) < 0.4)
        }
    }
}

/**
 * One `models` host on loopback: serves [file] at any path with Range, at [rate] bytes a second (0: as fast as it
 * goes), with its status after [statusDelayMs], a stall after [stallAfter] bytes of an answer, or a Range answered
 * with the whole file ([ignoreRange]). Every request is recorded.
 */
internal class PacedHost(private val file: ByteArray, @Volatile var rate: Int = 0) : AutoCloseable {
    class Req(val range: String?, val ifRange: String?) {
        override fun toString() = "[$range if-range=$ifRange]"
    }

    @Volatile var statusDelayMs = 0L
    @Volatile var stallAfter = -1L
    @Volatile var ignoreRange = false
    val requests: MutableList<Req> = Collections.synchronizedList(ArrayList())
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())
    val url: String get() = "http://127.0.0.1:${socket.localPort}"

    init {
        Thread({
            while (true) {
                val s = try { socket.accept() } catch (_: IOException) { break }
                sockets += s
                Thread({ try { handle(s) } catch (_: Exception) {} finally { try { s.close() } catch (_: IOException) {} } }, "paced-conn").apply { isDaemon = true }.start()
            }
        }, "paced-host").apply { isDaemon = true }.start()
    }

    override fun close() {
        socket.close()
        synchronized(sockets) { sockets.forEach { try { it.close() } catch (_: IOException) {} } }
    }

    private fun line(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun handle(sock: Socket) {
        val input = BufferedInputStream(sock.getInputStream())
        line(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val l = line(input) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val range = headers["range"]
        requests += Req(range, headers["if-range"])
        if (statusDelayMs > 0) Thread.sleep(statusDelayMs)
        val m = range?.let { Regex("^bytes=(\\d+)-(\\d*)$").find(it) }
        var from = 0L
        var to = file.size - 1L
        val partial = m != null && !ignoreRange
        if (partial) {
            from = m!!.groupValues[1].toLong()
            m.groupValues[2].takeIf { it.isNotEmpty() }?.let { to = minOf(it.toLong(), file.size - 1L) }
        }
        val out = sock.getOutputStream()
        val head = if (partial) "HTTP/1.1 206 Partial\r\nContent-Range: bytes $from-$to/${file.size}\r\n" else "HTTP/1.1 200 OK\r\n"
        out.write((head + "Content-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
        var at = from
        val t0 = System.nanoTime()
        var sent = 0L
        while (at <= to) {
            if (stallAfter in 0..sent) {
                Thread.sleep(60_000)
                return
            }
            val n = minOf(16_384L, to - at + 1, if (stallAfter >= 0) maxOf(1L, stallAfter - sent) else Long.MAX_VALUE).toInt()
            out.write(file, at.toInt(), n)
            at += n
            sent += n
            if (rate > 0) {
                val due = t0 + sent * 1_000_000_000L / rate
                val wait = (due - System.nanoTime()) / 1_000_000
                if (wait > 0) Thread.sleep(wait)
            }
        }
        out.flush()
    }
}
