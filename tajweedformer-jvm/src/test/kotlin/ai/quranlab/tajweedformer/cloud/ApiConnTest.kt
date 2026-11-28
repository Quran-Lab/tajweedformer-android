package ai.quranlab.tajweedformer.cloud

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plan A2 and contract 37.3 (SDK 4.0.5) on the real API transport ([UrlConnectionTransport], `HttpURLConnection`)
 * against keep-alive stand-ins on loopback that count the connections they accept: four calls open one connection
 * (4.0.4's disconnect opened four), a pooled connection the host closed is no failover, a refused connection is
 * `connect` and a move, a 429 is `http_429` and no move, a body cut short is `cut` with no time.
 *
 * Over plain HTTP on loopback a new TCP connection can take under 2 ms, so 37.3's Android reading of `connect()` (under
 * 2 ms is reused) is checked here only where it cannot be wrong: what was reused reads reused. The connect() times this
 * test measures are printed for the contract's row.
 */
class ApiConnTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val hosts = ArrayList<KeepAliveHost>()

    @After
    fun cleanUp() = hosts.forEach { it.close() }

    /** The counts each request made, as the telemetry would get them. */
    private class Rec : ApiMeter {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        val requests: MutableList<ApiRequest> = Collections.synchronizedList(ArrayList())
        override fun api(host: String, route: String, r: ApiRequest) {
            requests += r
            calls += "$host $route ${r.cls}"
        }
        override fun apiMove(from: String, route: String, to: String, why: String) { calls += "move $from $route $to $why" }
        override fun ready(first: Boolean, seconds: Double?) {}
    }

    private val names = listOf(HostNames.API[0], HostNames.API[1])

    private fun api(a: String, b: String? = null, pool: Boolean = true): Pair<QuranLabApi, Rec> {
        val origins = if (b == null) mapOf(names[0] to a) else mapOf(names[0] to a, names[1] to b)
        val ep = Endpoints.mapped(if (b == null) listOf(names[0]) else names, HostNames.MODELS, origins)
        val api = QuranLabApi(a, UrlConnectionTransport(pool = pool), ep)
        val rec = Rec()
        api.meter = rec
        return api to rec
    }

    private fun host(): KeepAliveHost = KeepAliveHost().also { hosts += it }

    @Test
    fun fourCallsOpenOneConnectionAndFourOpenedFourBefore() {
        val h = host()
        val (api, rec) = api(h.url)
        repeat(4) { assertEquals(202, api.events("t", "{}".toByteArray()).status) }
        assertEquals("one connection for four calls (A2)", 1, h.accepts.get())
        assertEquals(4, rec.requests.size)
        assertTrue(rec.requests.all { it.cls == null && it.totalMs != null && it.proto == "h1" })
        // the three calls on the open connection read reused (connect() returned at once); the first's time is printed
        assertTrue(rec.requests.drop(1).all { it.reused == true })
        System.err.println("A2: connect() of the first call: ${rec.requests[0].connectMs ?: "under ${ApiCounts.REUSED_UNDER_MS} ms (read reused)"} ms; totals ${rec.requests.map { it.totalMs }}")

        // 4.0.4's way (disconnect() after each call): measured, not asserted. On the desktop JVM the body read whole
        // has already given the socket back to the keep-alive cache, so disconnect() closes nothing; Android's
        // HttpURLConnection is another implementation (its own pool), measured on a phone
        val h2 = host()
        val (old, _) = api(h2.url, pool = false)
        repeat(4) { assertEquals(202, old.events("t", "{}".toByteArray()).status) }
        System.err.println("A2: 4.0.4's disconnect() on the desktop JVM: ${h2.accepts.get()} connection(s) for 4 calls; 4.0.5: ${h.accepts.get()}")
        assertTrue(h2.accepts.get() in 1..4)
    }

    @Test
    fun aPooledConnectionTheHostClosedIsNoFailover() {
        val h = host().also { it.idleCloseMs = 150 }
        val (api, rec) = api(h.url, host().url)
        assertEquals(202, api.events("t", "{}".toByteArray()).status)
        Thread.sleep(500)
        assertEquals(202, api.events("t", "{}".toByteArray()).status)
        assertNull("no failover", api.endpoints.lastFailover)
        assertEquals("both on the first host", listOf("${names[0]} events null", "${names[0]} events null"), rec.calls.toList())
        assertEquals(2, h.accepts.get())
    }

    @Test
    fun aRefusedConnectionIsConnectAndAMove() {
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).let { s -> val p = s.localPort; s.close(); "http://127.0.0.1:$p" }
        val b = host()
        val (api, rec) = api(closed, b.url)
        assertEquals(202, api.events("t", "{}".toByteArray()).status)
        assertEquals(listOf("${names[0]} events connect", "move ${names[0]} events ${names[1]} connect", "${names[1]} events null"), rec.calls.toList())
        assertNull("no time without a status", rec.requests[0].totalMs)
    }

    @Test
    fun a429IsHttp429AndNoMove() {
        val a = host().also { it.status = 429; it.body = """{"error":"rate_limited"}""" }
        val b = host()
        val (api, rec) = api(a.url, b.url)
        assertEquals(429, api.events("t", "{}".toByteArray()).status)
        assertEquals(listOf("${names[0]} events http_429"), rec.calls.toList())
        assertEquals(0, b.accepts.get())
        assertTrue(rec.requests[0].totalMs != null)
    }

    @Test
    fun aBodyCutShortIsCutWithNoTime() {
        val a = host().also { it.cutBody = true }
        val b = host()
        val (api, rec) = api(a.url, b.url)
        assertEquals(202, api.events("t", "{}".toByteArray()).status)
        assertEquals("${names[0]} events cut", rec.calls[0])
        assertNull(rec.requests[0].totalMs)
        assertEquals("move ${names[0]} events ${names[1]} cut", rec.calls[1])
    }
}

/**
 * An API host on loopback that keeps its connections open (HTTP/1.1 keep-alive) and counts the ones it accepts. Every
 * request gets [status] with [body]; [idleCloseMs] above 0 closes a connection that waits that long for its next
 * request; [cutBody] promises more bytes than it sends and closes.
 */
internal class KeepAliveHost : AutoCloseable {
    val accepts = AtomicInteger()
    @Volatile var status = 202
    @Volatile var body = "{}"
    @Volatile var idleCloseMs = 0L
    @Volatile var cutBody = false
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())
    val url: String get() = "http://127.0.0.1:${socket.localPort}"

    init {
        Thread({
            while (true) {
                val s = try { socket.accept() } catch (_: IOException) { break }
                accepts.incrementAndGet()
                sockets += s
                Thread({ try { serve(s) } catch (_: Exception) {} finally { try { s.close() } catch (_: IOException) {} } }, "keepalive-conn").apply { isDaemon = true }.start()
            }
        }, "keepalive-host").apply { isDaemon = true }.start()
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

    private fun serve(sock: Socket) {
        val input = BufferedInputStream(sock.getInputStream())
        val out = sock.getOutputStream()
        while (true) {
            if (idleCloseMs > 0) sock.soTimeout = idleCloseMs.toInt()
            val first = try { line(input) } catch (_: java.net.SocketTimeoutException) { return } ?: return
            if (first.isEmpty()) continue
            var length = 0
            while (true) {
                val l = line(input) ?: return
                if (l.isEmpty()) break
                if (l.lowercase().startsWith("content-length:")) length = l.substringAfter(':').trim().toInt()
            }
            var left = length
            while (left > 0) { if (input.read() < 0) return; left-- }
            val b = body.toByteArray()
            if (cutBody) {
                out.write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${b.size + 100}\r\n\r\n".toByteArray())
                out.write(b)
                out.flush()
                return
            }
            // the head and the body in one write: two small writes meet Nagle and the client's delayed ACK (40 ms) on a
            // connection that is not new, which would be the stand-in's time, not the SDK's
            out.write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: keep-alive\r\n\r\n".toByteArray() + b)
            out.flush()
        }
    }
}
