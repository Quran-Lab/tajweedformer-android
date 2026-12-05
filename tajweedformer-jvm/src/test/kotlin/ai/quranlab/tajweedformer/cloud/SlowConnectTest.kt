package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.ProtectedKit
import ai.quranlab.tajweedformer.sharing.FileContributorKeyStore
import ai.quranlab.tajweedformer.sharing.PlainSecretBox
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Contract 28.12 (`ENDPOINTS_40.md`, SDK 4.0.5, 2026-11-28): the hedged connect.
 *
 * - `hedges` of `endpoints_40.json` (kind `connect`), replayed on [HedgePlan] with each host's connect, failure and answer
 *   on a fake clock: the starts, where the request's bytes went, how it ended and when, `fallback`, the failover report
 *   and `P` after it.
 * - The SDK's real HTTP code (`HttpURLConnection`) against stand-in hosts behind TLS fronts (each time window's lower
 *   bound is the stand-in's own delay; its upper bound leaves a loaded CI runner room, below the time that would mean
 *   another rule) whose handshake is held for
 *   6 to 12 s, the case a learner on a slow mobile network meets: a request and a first launch's calls succeed where
 *   4.0.5's 5 s bound (one host at a time, [UrlConnectionTransport.CONNECT_TIMEOUT_MS]) failed every host; a fast second
 *   host carries at about 5 s while the slow first host never receives a byte of the request; offline still fails at
 *   once; and a host no connect reaches in the budget is `connect_timeout`, not `network`.
 */
@Suppress("UNCHECKED_CAST")
class SlowConnectTest : ai.quranlab.tajweedformer.OpenChecked() {
    // ------------------------------------------------------------------ the vectors

    private val v: Map<String, Any?> by lazy { ProtectedKit.vector("endpoints_40.json") }

    private fun ms(x: Any?): Long? = (x as? Number)?.let { Math.round(it.toDouble() * 1000) }

    @Test
    fun theLimits() {
        val l = v["limits"] as Map<String, Any?>
        assertEquals(ms(l["hedge_connect_s"]), 5_000L)
        assertEquals(ms(l["budget_s"]), SlowConnect.budgetMs)
        assertEquals(ms(l["hedge_connect_s"]), SlowConnect.hedgeMs)
        assertEquals(ms(l["address_s"]), SlowConnect.ADDRESS_MS.toLong())
    }

    /** One case of `hedges` replayed on [HedgePlan]: a discrete-event run, the order of events the reference keeps (a
     *  carrier's status, then connects and failures, then the budget, then a start). */
    private fun replay(c: Map<String, Any?>): Map<String, Any?> {
        val hosts = (c["hosts"] as Map<String, Map<String, Any?>>)
        val role = HostRole(c["role"] as String, if (c["role"] == "api") HostNames.API else HostNames.MODELS)
        val pBefore = c["p_before"] as String
        if (pBefore != role.hosts[0]) role.prefer(pBefore, 0)
        val t = ms(c["t"]) ?: 0L
        val (order, probe) = role.order(t)
        val route = c["route"] as String
        val plan = HedgePlan(order, 5_000, 30_000)
        val starts = ArrayList<Map<String, Any?>>()
        val sent = ArrayList<Map<String, Any?>>()
        val startAt = HashMap<String, Long>()
        val sendAt = HashMap<String, Long>()
        fun apply(acts: List<HedgePlan.Act>, now: Long) {
            for (a in acts) when (a) {
                is HedgePlan.Act.Start -> { startAt[a.host] = now; starts += mapOf("host" to a.host, "at_s" to now / 1000.0) }
                is HedgePlan.Act.Send -> { sendAt[a.host] = now; sent += mapOf("host" to a.host, "at_s" to now / 1000.0) }
                else -> {}
            }
        }
        apply(plan.begin(0), 0)
        var end: Triple<Long, String, String?>? = null
        while (end == null) {
            // (time, priority, what, host)
            val ev = ArrayList<Pair<Pair<Long, Int>, Pair<String, String?>>>()
            for ((h, a) in plan.attempts) {
                val spec = hosts[h] ?: emptyMap()
                val st = startAt[h]!!
                val conn = ms(spec["connect_s"])?.let { st + it }
                val fail = ms(spec["fail_s"])?.let { st + it }
                when (a.state) {
                    HedgePlan.State.CONNECTING -> when {
                        fail != null && (conn == null || fail <= conn) -> ev += (fail to 1) to ("fail" to h)
                        conn != null -> ev += (conn to 1) to ("connect" to h)
                    }
                    HedgePlan.State.CARRYING -> ev += ((sendAt[h]!! + (ms(spec["answer_s"]) ?: 200)) to 0) to ("status" to h)
                    else -> {}
                }
            }
            plan.nextDue()?.let { d -> ev += (d to (if (plan.deadline() == d) 2 else 3)) to ("due" to null) }
            if (ev.isEmpty()) { end = Triple(0L, "unreachable", null); break }
            val (key, what) = ev.minWith(compareBy({ it.first.first }, { it.first.second }))
            val now = key.first
            val h = what.second
            when (what.first) {
                "due" -> {
                    val acts = plan.due(now)
                    apply(acts, now)
                    if (acts.any { it is HedgePlan.Act.End }) end = Triple(now, "unreachable", null)
                }
                "fail" -> {
                    val acts = plan.failed(h!!, now, "network")
                    apply(acts, now)
                    if (acts.any { it is HedgePlan.Act.End }) end = Triple(now, "unreachable", null)
                }
                "connect" -> apply(plan.connected(h!!, now), now)
                "status" -> {
                    val cls = classOf((hosts[h] ?: emptyMap())["answer"] as Map<String, Any?>?, route, c["role"] as String)
                    if (cls != "unreachable") {
                        plan.finish()
                        end = Triple(now, cls, h)
                    } else {
                        val acts = plan.unreachable(h!!, now, "http")
                        apply(acts, now)
                        if (acts.any { it is HedgePlan.Act.End }) end = Triple(now, "unreachable", null)
                    }
                }
            }
        }
        val (at, cls, by) = end!!
        val first = order[0]
        val fa = plan.attempts[first]!!
        val firstReason = fa.reason ?: "connect_timeout"
        if (by != null) role.settle(by, t, probe)
        return mapOf("starts" to starts, "sent" to sent, "class" to cls, "by" to by, "at_s" to at / 1000.0,
            "fallback" to (plan.attempts.size > 1),
            "failover" to if (by != null && by != first) mapOf("from" to first, "to" to by, "reason" to firstReason) else null,
            "first_reason" to if (by == first) null else firstReason, "p_after" to role.preferred().first)
    }

    /** 28.3 item 3's reading of a carrier's answer (absent: the route's taken answer). */
    private fun classOf(a: Map<String, Any?>?, route: String, role: String): String {
        if (a == null) return "taken"
        val st = (a["status"] as Number).toInt()
        return when {
            st == 429 -> "slow_down"
            st in 200..299 -> if (route == "model-key" && a["core"] != "accepted") "unreachable" else if (a["body"] in setOf("json", "bytes")) "taken" else "unreachable"
            st in 300..399 || st >= 500 -> "unreachable"
            a["body"] == "json" && a["error"] is String -> "refused"
            else -> "unreachable"
        }.also { if (role == "models" && it == "refused" && a["error"] !is String) error("a models refusal without error") }
    }

    @Test
    fun everyHedgeCaseOfThePlatformThatSeesTheConnect() {
        val cases = (v["hedges"] as List<Map<String, Any?>>).filter { it["kind"] == "connect" }
        assertEquals(14, cases.size)
        for (c in cases) {
            val got = replay(c)
            val name = "${c["name"]}"
            assertEquals(name, (c["starts"] as List<Map<String, Any?>>).map { listOf(it["host"], (it["at_s"] as Number).toDouble()) },
                (got["starts"] as List<Map<String, Any?>>).map { listOf(it["host"], it["at_s"]) })
            assertEquals(name, (c["sent"] as List<Map<String, Any?>>).map { listOf(it["host"], (it["at_s"] as Number).toDouble()) },
                (got["sent"] as List<Map<String, Any?>>).map { listOf(it["host"], it["at_s"]) })
            assertEquals(name, c["class"], got["class"])
            assertEquals(name, c["by"], got["by"])
            assertEquals(name, (c["at_s"] as Number).toDouble(), got["at_s"])
            assertEquals(name, c["fallback"], got["fallback"])
            assertEquals(name, c["failover"], got["failover"])
            assertEquals(name, c["first_reason"], got["first_reason"])
            assertEquals(name, c["p_after"], got["p_after"])
        }
    }

    // ------------------------------------------------------------------ the real HTTP code, against slow TLS fronts

    private val stubs = ArrayList<StubQlab>()
    private val fronts = ArrayList<SlowFront>()
    private val dirs = ArrayList<File>()
    private var factoryBefore: SSLSocketFactory? = null

    @Before
    fun trustTheFronts() {
        factoryBefore = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(SlowTls.client.socketFactory)
    }

    @After
    fun down() {
        factoryBefore?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
        fronts.forEach { it.close() }
        stubs.forEach { it.close() }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun temp(): File = Files.createTempDirectory("tj-slow-").toFile().also { dirs += it }
    private fun stub() = StubQlab().also { stubs += it }
    private fun front(to: StubQlab, delayMs: Long) = SlowFront(to.base.substringAfterLast(':').toInt(), delayMs).also { fronts += it }
    private val apiHosts = listOf(HostNames.API[0], HostNames.API[1])

    /** A cloud whose two `api` hosts are [a] and [b]; [legacy]: 4.0.5's 5 s bound, one host at a time. */
    private fun cloud(key: StubQlab, a: SlowFront, b: SlowFront, legacy: Boolean = false): QuranLabCloud {
        val e = Endpoints.mapped(apiHosts, HostNames.MODELS, mapOf(apiHosts[0] to a.origin, apiHosts[1] to b.origin))
        val http: HttpTransport = if (legacy) UrlConnectionTransport(UrlConnectionTransport.CONNECT_TIMEOUT_MS, 60_000, hedged = false) else UrlConnectionTransport()
        val dir = temp()
        File(dir, "cloud/started").let { it.parentFile.mkdirs(); it.writeText("") }
        val env = CloudEnvironment(dir, AppIdentity(key.appId, "3.1", "Recite"),
            DeviceProfile("Pixel8", "tensor_g3", 15, "15", "8_16"), FileContributorKeyStore(File(dir, "keys")), PlainSecretBox,
            IntegrityProvider { h, n -> key.play(h, n) }, CloudScheduler.Manual, http, key.clock)
        return QuranLabCloud(CloudOptions(key.key, apiUrl = key.base, trustedKeys = stubs.map { it.publicKey }, endpoints = e), env)
    }

    private inline fun <T> timed(f: () -> T): Pair<T, Long> {
        val t = System.nanoTime()
        val r = f()
        return r to (System.nanoTime() - t) / 1_000_000
    }

    @Test
    fun aFirstHostThatConnectsIn7sIsWaitedForWhere405FailedEveryHost() {
        val one = stub()
        val two = stub()
        val slow = front(one, 7_000)
        val silent = front(two, -1)
        // 4.0.5: 5 s on the first host, 5 s on the second, then every host unreachable
        val (old, oldMs) = timed { cloud(one, slow, silent, legacy = true).refreshConfig() }
        assertNull("4.0.5's bound: no config", old)
        assertTrue("4.0.5 gave up after both bounds: $oldMs ms", oldMs in 9_500..25_000)
        val c = cloud(one, front(one, 7_000), front(two, -1))
        val (cfg, ms) = timed { c.refreshConfig() }
        assertNotNull("28.12: the first host's answer", cfg)
        assertTrue("taken at about 7 s: $ms ms", ms in 6_800..19_000)
        println("slow first host (7 s): 4.0.5 failed after $oldMs ms, 28.12 answered in $ms ms")
        // ended on the order's first host: no failover, P unchanged; fallback, since the second host was started
        assertNull(c.endpoints.lastFailover)
        assertEquals(apiHosts[0], c.endpoints.api.preferred().first)
        assertTrue(c.errors.queued().none { it.reason == "failover" })
    }

    @Test
    fun aFastSecondHostCarriesAtAbout5sAndTheSlowFirstHostGetsNoByte() {
        val one = stub()
        val two = stub()
        val slow = front(one, 12_000)
        val fast = front(two, 0)
        val c = cloud(one, slow, fast)
        val (cfg, ms) = timed { c.refreshConfig() }
        assertNotNull(cfg)
        assertTrue("the second host started at 5 s and answered: $ms ms", ms in 4_900..11_500)
        println("slow first host (12 s), fast second: answered in $ms ms")
        assertEquals(apiHosts[1], c.endpoints.api.preferred().first)
        val f = c.endpoints.lastFailover!!
        assertEquals(listOf(apiHosts[0], apiHosts[1], "connect_timeout", null), listOf(f.from, f.to, f.reason, f.status))
        val q = c.errors.queued().filter { it.reason == "failover" }
        assertTrue(q.isNotEmpty())
        assertEquals("connect_timeout", q[0].detail["error_code"])
        assertEquals(true, q[0].detail["fallback"])
        // the slow host's handshake never ended before the request was over: not one byte of it reached that host
        Thread.sleep(500)
        assertEquals("no request reached the slow host", 0, one.seen.size)
        assertEquals(0L, slow.forwarded.get())
    }

    @Test
    fun offlineStillFailsAtOnce() {
        val one = stub()
        val refused = SlowFront.refused()
        val c = cloud(one, refused, SlowFront.refused())
        val (cfg, ms) = timed { c.refreshConfig() }
        assertNull(cfg)
        assertTrue("a refused connection on every host ends at once: $ms ms", ms < 8_000)
        assertEquals("network", c.endpoints.lastFailover!!.reason)
    }

    @Test
    fun noHostConnectsInTheBudgetAndItIsConnectTimeout() {
        val before = SlowConnect.budgetMs to SlowConnect.hedgeMs
        SlowConnect.budgetMs = 4_000
        SlowConnect.hedgeMs = 1_000
        try {
            val one = stub()
            val c = cloud(one, front(one, -1), front(stub(), -1))
            val (cfg, ms) = timed { c.refreshConfig() }
            assertNull(cfg)
            assertTrue("the budget: $ms ms", ms in 3_900..10_000)
            assertEquals("connect_timeout", c.endpoints.lastFailover!!.reason)
            // the config's cause (24.3; a silent plain no-answer failure is not reported, 24.1): connect_timeout, not network
            assertEquals("connect_timeout", c.lastConfigCause?.reason)
        } finally {
            SlowConnect.budgetMs = before.first
            SlowConnect.hedgeMs = before.second
        }
    }

    /** A first launch's calls (the config, the token with its challenge and attest, the registration) over two hosts whose
     *  every new connection takes 6 s: each succeeds where 4.0.5 failed at the first; the connection, once made, is kept
     *  (A2) so later calls do not wait again. */
    @Test
    fun aFirstLaunchOverHostsWhoseConnectTakes6s() {
        val one = stub()
        val two = stub()
        val oldCloud = cloud(one, front(one, 6_000), front(two, 6_000), legacy = true)
        assertNull("4.0.5: the launch's config failed", oldCloud.refreshConfig())
        assertFalse("4.0.5: and its registration", oldCloud.register())
        val c = cloud(one, front(one, 6_000), front(two, 6_000))
        val (cfg, cfgMs) = timed { c.refreshConfig() }
        assertNotNull(cfg)
        assertTrue("$cfgMs ms", cfgMs in 5_800..20_000)
        println("first launch, 6 s connects: config in $cfgMs ms")
        val (reg, regMs) = timed { c.register() }
        assertTrue("registered", reg)
        assertTrue("the token and the registration on the kept connection: $regMs ms", regMs < 20_000)
        println("first launch, 6 s connects: token and register in $regMs ms")
        val (tok, _) = timed { c.modelToken() }
        assertTrue(tok.isNotEmpty())
        assertTrue("the config, the challenge, attest and register reached the first host: ${one.seen.map { it.path }}",
            one.seen.map { it.path }.containsAll(listOf("/v1/config", "/v1/register")))
    }

    /** 28.12 item 4: a host that connects while another carries the request is held, and closed unused when the
     *  request ends: not one byte of the request reaches it. */
    @Test
    fun aHostThatConnectsWhileAnotherCarriesIsClosedWithoutAByte() {
        val one = stub()
        val two = stub()
        // the first host connects at 6 s; the second starts at 5 s, connects at once and answers 3 s later
        val late = front(one, 6_000)
        val c = cloud(one, late, SlowFront(two.base.substringAfterLast(':').toInt(), 0, answerDelayMs = 3_000).also { fronts += it })
        val (cfg, ms) = timed { c.refreshConfig() }
        assertNotNull(cfg)
        assertTrue("the second host's answer at about 8 s: $ms ms", ms in 7_500..16_000)
        Thread.sleep(500)
        assertEquals("the first host connected (its handshake went through)", 1, late.connections.get())
        assertEquals("and got not one byte of the request", 0L, late.forwarded.get())
        assertEquals(0, one.seen.size)
        assertEquals(apiHosts[1], c.endpoints.api.preferred().first)
        assertEquals("connect_timeout", c.endpoints.lastFailover!!.reason)
    }

    /** A request the app's thread ends ([HttpAbort], SPEC 11.7) while its hosts are connecting fails as ended, at once,
     *  and is no host's failure (no failover noted, nothing reported). */
    @Test
    fun aRequestEndedWhileItsHostsConnectFailsAsEnded() {
        val one = stub()
        val ep = Endpoints.mapped(apiHosts, HostNames.MODELS, mapOf(apiHosts[0] to front(one, -1).origin, apiHosts[1] to front(stub(), -1).origin))
        val api = QuranLabApi(one.base, UrlConnectionTransport(), ep)
        val abort = HttpAbort()
        var failure: Throwable? = null
        val t = Thread {
            HttpAbort.bind(abort)
            try { api.challenge(QuranLabKey.parse(one.key)!!) } catch (e: Throwable) { failure = e }
        }
        val t0 = System.nanoTime()
        t.start()
        Thread.sleep(1_000)
        abort.abort()
        t.join(10_000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertFalse(t.isAlive)
        assertTrue("ended at once: $ms ms", ms < 6_000)
        assertTrue("$failure", failure is CloudException && (failure as CloudException).offline)
        assertNull("no host failed", ep.lastFailover)
    }

    /** 28.12 item 6 on a model file: every `models` host takes the connection and never answers its handshake. Each
     *  request connects within what is left of the request's budget, so the request ends at the budget, not a budget
     *  after its last start (here a budget of 12 s and HEDGE_S of 3 s: starts at 0, 1.5, 4.5 and 7.5 s, the end at 12 s). */
    @Test
    fun aModelFileWhoseEveryHostIsSilentEndsAtTheBudget() {
        val before = SlowConnect.budgetMs to SlowConnect.hedgeMs
        SlowConnect.budgetMs = 12_000
        SlowConnect.hedgeMs = 3_000
        val b = ServedModel.of()
        try {
            val m = ai.quranlab.tajweedformer.ModelManifest.parse(File(b.root, ai.quranlab.tajweedformer.ModelManifest.FILE_NAME).readBytes())
            val e = m.files.first { it.localPath == "frontend.zfw" }
            val hosts = HostNames.MODELS
            val ep = Endpoints.mapped(HostNames.API, hosts, hosts.associateWith { SlowFront(0, -1).also { f -> fronts += f }.origin })
            val base = "https://${hosts[0]}/${ServedModel.REPO}/${b.build}/${ServedModel.FOLDER}/"
            val d = ai.quranlab.tajweedformer.ModelDownloader(temp(), base, ai.quranlab.tajweedformer.UrlConnectionTransport(), null,
                ai.quranlab.tajweedformer.RangePlan.DEFAULT, ai.quranlab.tajweedformer.RetryPlan.NONE, ai.quranlab.tajweedformer.ModelHosts.of(base, ep))
            val t = System.nanoTime()
            val ok = try { d.fetch(e).ok } catch (_: Exception) { false }
            val ms = (System.nanoTime() - t) / 1_000_000
            println("a model file whose every host is silent: ended in $ms ms (budget 12 s)")
            assertFalse(ok)
            assertTrue("ended at the budget: $ms ms", ms in 11_500..20_000)
            assertEquals("every host was started", 4, fronts.count { it.connections.get() > 0 })
        } finally {
            b.close()
            SlowConnect.budgetMs = before.first
            SlowConnect.hedgeMs = before.second
        }
    }

    /** 34.4 and 28.12 on a model file: two silent `models` hosts ahead of a good one. The second request goes at 1.5 s,
     *  the third host is asked 5 s after it, and the file comes from it; no request is cut for its connect. */
    @Test
    fun aModelFileWithTwoSilentHostsAheadOfAGoodOne() {
        val b = ai.quranlab.tajweedformer.cloud.ServedModel.of()
        try {
            val m = ai.quranlab.tajweedformer.ModelManifest.parse(File(b.root, ai.quranlab.tajweedformer.ModelManifest.FILE_NAME).readBytes())
            val e = m.files.first { it.localPath == "frontend.zfw" }
            val hosts = listOf(HostNames.MODELS[0], HostNames.MODELS[1], HostNames.MODELS[2])
            val ep = Endpoints.mapped(HostNames.API, hosts, mapOf(hosts[0] to SlowFront(0, -1).also { fronts += it }.origin,
                hosts[1] to SlowFront(0, -1).also { fronts += it }.origin, hosts[2] to b.url))
            val base = "https://${hosts[0]}/${ServedModel.REPO}/${b.build}/${ServedModel.FOLDER}/"
            val d = ai.quranlab.tajweedformer.ModelDownloader(temp(), base, ai.quranlab.tajweedformer.UrlConnectionTransport(), null,
                ai.quranlab.tajweedformer.RangePlan.DEFAULT, ai.quranlab.tajweedformer.RetryPlan(longArrayOf(10, 10, 10, 10, 10)),
                ai.quranlab.tajweedformer.ModelHosts.of(base, ep))
            val (ok, ms) = timed { d.fetch(e).ok }
            assertTrue(ok)
            println("a model file with two silent hosts ahead of a good one: $ms ms")
            assertTrue("the third host asked at 6.5 s gave the file: $ms ms", ms in 6_300..11_400)
            assertEquals(hosts[2], ep.models.preferred().first)
        } finally {
            b.close()
        }
    }

    /**
     * SDK 4.1.0 (a developer's crash report on 4.0.5): the first host's connect thread starts in [HedgedConnects]'s
     * constructor, and a connect that ends before the constructor has run on (a fast network, a slow phone) took the
     * attempts' lock before the field was set: a NullPointerException on a daemon thread, which ends an Android app.
     * Here the constructor waits for that thread ([HedgedConnects.startedForTests]), the worst order every time: the
     * connect ends in the constructor, nothing is thrown on any thread, and the request is carried on that host.
     */
    @Test
    fun aConnectThatEndsDuringTheConstructionThrowsNothing() {
        val thrown = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> if (t.name == "tajweedformer-connect-race") thrown += e else before?.uncaughtException(t, e) }
        HedgedConnects.startedForTests = { t -> t.join(5_000) }
        try {
            val host = HostNames.API[0]
            val connected = AtomicInteger()
            // a connection that is made at once: connect() returns, nothing reaches the network
            val conn = object : java.net.HttpURLConnection(java.net.URI("https://$host/v1/config").toURL()) {
                override fun connect() { connected.incrementAndGet() }
                override fun disconnect() {}
                override fun usingProxy() = false
            }
            val plan = HedgePlan(listOf(host), SlowConnect.hedgeMs, SlowConnect.budgetMs)
            HedgedConnects(plan, { _ -> Preconnected.of("https://$host/v1/config", "GET", emptyMap(), conn) }, abort = null).use { race ->
                assertEquals("the connect ran in the constructor", 1, connected.get())
                assertTrue("nothing thrown on a connect thread: $thrown", thrown.isEmpty())
                val step = race.next()
                assertTrue("the request is carried on the host: $step", step is HedgedConnects.Step.Carry)
                assertEquals(host, (step as HedgedConnects.Step.Carry).host)
            }
            assertTrue("nothing thrown on a connect thread: $thrown", thrown.isEmpty())
        } finally {
            HedgedConnects.startedForTests = null
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}

// ------------------------------------------------------------------ stand-ins (SlowConnectTest, SlowConnectCoreTest)

/** A self-signed certificate for 127.0.0.1, made once with the JDK's keytool. */
internal object SlowTls {
    private const val PW = "slowconnect"
    private val keyStore: KeyStore by lazy {
        val dir = Files.createTempDirectory("tj-slow-tls-").toFile()
        val ks = File(dir, "ks.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
        val p = ProcessBuilder(keytool.path, "-genkeypair", "-alias", "front", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-keystore", ks.path, "-storetype", "PKCS12",
            "-storepass", PW, "-keypass", PW).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        check(p.waitFor() == 0) { "keytool: $out" }
        KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, PW.toCharArray()) } }.also { dir.deleteRecursively() }
    }
    val server: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, PW.toCharArray()) }.keyManagers, null, null)
        }
    }
    val client: SSLContext by lazy {
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("front", keyStore.getCertificate("front"))
        }
        SSLContext.getInstance("TLS").apply {
            init(null, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }.trustManagers, null)
        }
    }
}

/**
 * An https host in front of a stand-in's http port: TCP is taken at once, the TLS handshake is held [delayMs] (never
 * answered when it is negative), then the bytes go both ways. [forwarded] counts what reached the stand-in.
 */
internal class SlowFront(private val backendPort: Int, private val delayMs: Long, private val listen: Boolean = true,
                /** The answer's bytes are held this long after the request's first byte arrived (a slow server). */
                private val answerDelayMs: Long = 0) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val origin: String = "https://127.0.0.1:${server.localPort}"
    val forwarded = AtomicLong(0)
    val connections = AtomicInteger(0)
    private val open = java.util.Collections.synchronizedList(ArrayList<Socket>())
    @Volatile private var closed = false

    init {
        if (!listen) server.close() else Thread({
            while (!closed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                connections.incrementAndGet()
                open += s
                Thread({ serve(s) }, "slow-front").apply { isDaemon = true }.start()
            }
        }, "slow-front-accept").apply { isDaemon = true }.start()
    }

    private fun serve(s: Socket) {
        try {
            if (delayMs < 0) {
                // the handshake is never answered: read and drop until the client goes
                s.getInputStream().let { i -> while (i.read() >= 0) { } }
                return
            }
            Thread.sleep(delayMs)
            val tls = (SlowTls.server.socketFactory.createSocket(s, null, s.port, true) as SSLSocket).apply {
                useClientMode = false
                startHandshake()
            }
            val back = Socket("127.0.0.1", backendPort)
            open += back
            pipe(tls.inputStream, back.getOutputStream(), count = true)
            pipe(back.getInputStream(), tls.outputStream, count = false, holdMs = answerDelayMs)
        } catch (_: Exception) {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun pipe(i: InputStream, o: OutputStream, count: Boolean, holdMs: Long = 0) {
        Thread({
            try {
                val b = ByteArray(16 * 1024)
                var first = true
                while (true) {
                    val n = i.read(b)
                    if (n < 0) break
                    if (first && holdMs > 0) Thread.sleep(holdMs)
                    first = false
                    if (count) forwarded.addAndGet(n.toLong())
                    o.write(b, 0, n)
                    o.flush()
                }
            } catch (_: Exception) {
            } finally {
                try { o.close() } catch (_: Exception) {}
            }
        }, "slow-front-pipe").apply { isDaemon = true }.start()
    }

    override fun close() {
        closed = true
        try { server.close() } catch (_: Exception) {}
        synchronized(open) { open.forEach { try { it.close() } catch (_: Exception) {} } }
    }

    companion object {
        /** An address where nothing listens: a connection to it is refused at once. */
        fun refused(): SlowFront = SlowFront(0, 0, listen = false)
    }
}
