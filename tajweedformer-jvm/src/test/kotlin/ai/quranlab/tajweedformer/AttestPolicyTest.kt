package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.ProtectedKit.hex
import ai.quranlab.tajweedformer.ProtectedKit.sha256
import ai.quranlab.tajweedformer.ProtectedKit.unb64u
import ai.quranlab.tajweedformer.cloud.AppIdentity
import ai.quranlab.tajweedformer.cloud.Endpoints
import ai.quranlab.tajweedformer.cloud.HttpRequest
import ai.quranlab.tajweedformer.cloud.HttpResponse
import ai.quranlab.tajweedformer.cloud.IntegrityFailure
import ai.quranlab.tajweedformer.cloud.IntegrityProvider
import ai.quranlab.tajweedformer.cloud.QuranLabApi
import ai.quranlab.tajweedformer.cloud.QuranLabKey
import ai.quranlab.tajweedformer.core.Attest40
import ai.quranlab.tajweedformer.core.FileStateVault
import ai.quranlab.tajweedformer.core.LeaseClient
import ai.quranlab.tajweedformer.core.LeaseFailure
import ai.quranlab.tajweedformer.core.SoftwareIdentity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Contract 40.2 to 40.5 (SDK 4.0.5) on the lease client's attestation, with no Core: the tries inside a call, the key
 * and challenge kept and sent again (also by the next process), no certificate without attestation on a transient
 * failure, Play's failures by their class, the named paths, the judged hold, a slow down, and the token's routes failing
 * over on a 2xx that fails its check. The install keys are the desktop's (no hardware chain), so Play Integrity is the
 * attestation where the app has it, as on an Android phone without a usable chain. The waits inside a call are not
 * slept ([LeaseClient]'s sleep), and the draws are fixed at the middle (1.0).
 */
class AttestPolicyTest : OpenChecked() {
    private val dirs = ArrayList<File>()
    private val clients = ArrayList<LeaseClient>()
    private fun temp(): File = Files.createTempDirectory("tj-att40-").toFile().also { dirs += it }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        dirs.forEach { it.deleteRecursively() }
    }

    private val keyId = "apps-one"
    private val key = QuranLabKey.parse("qlk_v1_${keyId}_" + "a".repeat(22))!!
    private val app = AppIdentity("org.example.recite", "1.0")

    private fun reply(status: Int, o: Any?, headers: Map<String, String> = emptyMap()) =
        HttpResponse(status, mapOf("content-type" to "application/json") + headers, Json.write(o).toByteArray())

    /** The stand-in's API, on every host named in [hosts]: what each route answers, what it saw. */
    private inner class Api(var now: () -> Long = { System.currentTimeMillis() / 1000 }) {
        val seen = ArrayList<Triple<String, String, Map<String, Any?>?>>()
        @Volatile var offline = false
        @Volatile var att = "play"
        /** How long the install's attest takes to be answered (ms). */
        @Volatile var attestDelayMs = 0L
        /** host and n-th request of the route to an answer in place of the route's own (null: its own) */
        var override: ((host: String, path: String, Map<String, Any?>?, Int) -> HttpResponse?)? = null
        var challenges = 0

        fun attests() = seen.filter { it.second == "/v1/attest" && it.third?.containsKey("install_key") == true }.map { it.third!! }

        @Suppress("UNCHECKED_CAST")
        val transport = { r: HttpRequest ->
            val host = r.url.substringAfter("https://").substringBefore('/')
            val path = r.url.substringAfter(host).substringBefore('?')
            val body = r.body?.let { Json.parse(String(it)) as Map<String, Any?> }
            seen += Triple(host, path, body)
            val n = seen.count { it.second == path }
            if (offline && path == "/v1/attest") throw IOException("offline")
            if (path == "/v1/attest" && body?.containsKey("install_key") == true && attestDelayMs > 0) Thread.sleep(attestDelayMs)
            override?.invoke(host, path, body, n) ?: when (path) {
                "/v1/attest/challenge" -> {
                    challenges++
                    reply(200, mapOf("challenge" to "c1.${now() + 300}.${"A".repeat(21)}${'A' + (challenges % 26)}.${"B".repeat(22)}", "expires_in" to 300))
                }
                "/v1/attest" -> {
                    val ik = unb64u(body!!["install_key"] as String)
                    val sk = unb64u(body["install_sign_key"] as String)
                    // the stand-in judges the evidence: a Play token makes `att` as the test says, none makes `att none`
                    val a = if (body.containsKey("integrity_token")) att else "none"
                    reply(200, mapOf("token" to "qlt_v1.e30.s", "expires_in" to 86_400, "attested" to (a != "none"),
                        "install_cert" to ProtectedKit.cert("android:${app.bundleId}", "android", keyId, hex(sha256(ik)), hex(sha256(sk)), att = a, hw = 0,
                            iat = now(), exp = now() + 30L * 86_400, recheck = 0)))
                }
                else -> reply(404, mapOf("error" to "not_found"))
            }
        }
    }

    /** Play as the test says: a token, or a failure with Play's code. */
    private class Play {
        @Volatile var fail: IntegrityFailure? = null
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val provider = IntegrityProvider { hash, _ ->
            asked.incrementAndGet()
            fail?.let { throw it }
            "pi.$hash"
        }
    }

    private val hosts = listOf("api.quranlab.ai", "api-b.tajweedformer.com")

    private fun client(dir: File, api: Api, play: Play? = Play(), clock: () -> Long = System::currentTimeMillis, offline: () -> Boolean = { false },
                       required: Boolean = true): LeaseClient {
        val ep = Endpoints.mapped(hosts, listOf("cdn.quranlab.ai"), emptyMap())
        return LeaseClient(dir, SoftwareIdentity(File(dir, "keys")), FileStateVault(File(dir, "vault")), QuranLabApi(QuranLabApi.DEFAULT_API, api.transport, ep),
            key, app, token = { "qlt_v1.e30.s" }, invalidateToken = {}, adoptToken = {}, integrity = play?.provider, projectNumber = { if (play != null) 123L else null },
            removeModels = { true }, clock = clock, certKeys = listOf(ProtectedKit.signerPublic), attestRandom = { 0.5 }, sleep = {}, offline = offline,
            attestRequired = { required })
            .also { clients += it }
    }

    private fun failure(f: () -> Unit): LeaseFailure {
        try {
            f()
        } catch (x: LeaseFailure) {
            return x
        }
        fail("no failure")
        throw AssertionError()
    }

    private fun state(dir: File): Map<*, *> = Json.parse(File(dir, "attest.json").readText()) as Map<*, *>

    /**
     * 40.2 items 1 to 3 and 7: a network moment after the challenge: three tries in the call with the SAME key, its chain
     * and challenge and the one Play token, then the call fails as no answer (`needs_connection`) and the attestation is
     * owed with its row (120 s at the middle draw after 3 failures); no certificate is made. The network back: the same
     * key again, attested.
     */
    @Test
    fun aNetworkMomentNeverMakesAnUnattestedCertificate() {
        val dir = temp()
        val api = Api().also { it.offline = true }
        val play = Play()
        val l = client(dir, api, play)
        val f = failure { l.attest() }
        assertEquals("pending", f.attestClass)
        assertEquals("needs_connection", f.error.code)
        val c = f.error.cause40!!
        assertEquals(listOf("attest", "network"), listOf(c.stage, c.reason))
        assertEquals("api", c.hostRole)
        assertEquals("both hosts asked", true, c.fallback)
        val tries = api.seen.filter { it.second == "/v1/attest" }
        assertEquals("3 tries on 2 hosts", 6, tries.size)
        assertEquals("one key", 1, tries.map { it.third!!["install_key"] }.toSet().size)
        assertEquals("one challenge", 1, api.challenges)
        assertEquals("Play asked once: its token is sent again", 1, play.asked.get())
        assertFalse("no certificate", File(dir, "install_cert.txt").exists())
        val a = l.attestation()
        assertEquals("pending", a["state"])
        assertEquals(3, a["failures"])
        val next = a["nextTry"] as Long
        assertTrue("$next", next - System.currentTimeMillis() / 1000 in 118..121)
        // the network is back: the same key, attested
        api.offline = false
        val cert = l.attest()
        assertEquals("play", cert.att)
        assertEquals(tries[0].third!!["install_key"], api.attests().last()["install_key"])
        assertEquals(1, api.challenges)
        assertEquals(mapOf("state" to "attested", "why" to null, "failures" to 0, "nextTry" to null), l.attestation())
        assertEquals(false, state(dir)["pending"])
    }

    /**
     * 40.2 item 5: a restart in the middle of an attestation owed: the next process reads it back (owed, its row, its
     * key and challenge) and sends the same key while the challenge is fresh; past its challenge's end, a new challenge
     * and a new key.
     */
    @Test
    fun aRestartReadsTheAttestationBack() {
        val dir = temp()
        val api = Api().also { it.offline = true }
        val play = Play()
        val first = client(dir, api, play)
        failure { first.attest() }
        val sent = api.attests().first()
        first.close()
        val second = client(dir, api, play)
        assertEquals("pending", second.attestation()["state"])
        assertEquals(3, second.attestation()["failures"])
        api.offline = false
        assertEquals("play", second.attest().att)
        val again = api.attests().last()
        assertEquals("the same key", sent["install_key"], again["install_key"])
        assertEquals("the same challenge", sent["challenge"], again["challenge"])
        assertEquals("the same Play token", sent["integrity_token"], again["integrity_token"])
        assertEquals(1, api.challenges)

        // a challenge that ended: a new challenge, and with it a new key
        val dir2 = temp()
        var skew = 0L
        val api2 = Api().also { it.offline = true }
        val third = client(dir2, api2, Play(), clock = { System.currentTimeMillis() + skew })
        failure { third.attest() }
        val before = api2.attests().first()
        third.close()
        skew = 280_000L
        api2.offline = false
        val fourth = client(dir2, api2, Play(), clock = { System.currentTimeMillis() + skew })
        fourth.attest()
        assertEquals(2, api2.challenges)
        assertNotEquals(before["install_key"], api2.attests().last()["install_key"])
    }

    /** 40.4 item 3, 40.5: a 2xx of the attest that is not the attest's is that host unreachable, and the next host is
     *  asked; when every host's is, the call fails with the first host's check, `invalid_answer`, an answer
     *  (`download_failed`, never `needs_connection`). The strict challenge the same way. */
    @Test
    fun aWrongAnswerOfTheTokenRoutesFailsOverAndNamesItsCheck() {
        val dir = temp()
        val api = Api()
        // the first host answers the attest without a certificate (the protected model off there), the second as it should
        api.override = { host, path, _, _ ->
            if (host == hosts[0] && path == "/v1/attest") reply(200, mapOf("token" to "qlt_v1.e30.s", "attested" to true)) else null
        }
        val l = client(dir, api)
        assertEquals("play", l.attest().att)
        // a page with a 200 on every host
        val dir2 = temp()
        val api2 = Api()
        api2.override = { _, path, _, _ -> if (path == "/v1/attest") HttpResponse(200, emptyMap(), "<html>Login</html>".toByteArray()) else null }
        val f = failure { client(dir2, api2).attest() }
        assertEquals("download_failed", f.error.code)
        val c = f.error.cause40!!
        assertEquals(listOf("attest", "invalid_answer", 200, "not_json", "api", true), listOf(c.stage, c.reason, c.httpStatus, c.errorCode, c.hostRole, c.fallback))
        assertEquals("pending", f.attestClass)
        assertFalse(File(dir2, "install_cert.txt").exists())
        // a challenge that is not in the strict form on the first host: the second host's is taken
        val dir3 = temp()
        val api3 = Api()
        api3.override = { host, path, _, _ -> if (host == hosts[0] && path == "/v1/attest/challenge") reply(200, mapOf("challenge" to "ch-1")) else null }
        assertEquals("play", client(dir3, api3).attest().att)
        assertEquals(listOf(hosts[0], hosts[1]), api3.seen.filter { it.second == "/v1/attest/challenge" }.map { it.first })
        // a certificate signed by a key the SDK does not pin, on every host
        val dir4 = temp()
        val api4 = Api()
        api4.override = { _, path, body, _ ->
            if (path != "/v1/attest" || body?.containsKey("install_key") != true) null else {
                val ih = hex(sha256(unb64u(body["install_key"] as String)))
                reply(200, mapOf("token" to "qlt_v1.e30.s", "install_cert" to ProtectedKit.cert("android:x", "android", keyId, ih, "b".repeat(64), iat = 1, exp = 2,
                    seed = ByteArray(32) { 9 })))
            }
        }
        assertEquals("cert_signature", failure { client(dir4, api4).attest() }.error.cause40!!.errorCode)
    }

    /** 40.2 item 7: Play failing for the moment is no attestation: nothing is sent without its token, and the next try asks
     *  Play again (only after such a failure). */
    @Test
    fun playFailingForTheMomentSendsNothingWithoutIt() {
        val dir = temp()
        val api = Api()
        val play = Play().also { it.fail = IntegrityFailure("NETWORK_ERROR") }
        val l = client(dir, api, play)
        val f = failure { l.attest() }
        assertEquals("pending", f.attestClass)
        assertEquals("needs_connection", f.error.code)
        assertEquals(listOf("attest", "attestation_failed", "NETWORK_ERROR"), f.error.cause40!!.let { listOf(it.stage, it.reason, it.errorCode) })
        assertTrue("no attest went out", api.attests().isEmpty())
        assertEquals(3, play.asked.get())
        play.fail = null
        assertEquals("play", l.attest().att)
        assertEquals(1, api.attests().size)
    }

    /** 40.3: Play not on the device is the named path `play_unavailable` (an `att none` certificate, the attestation still
     *  owed for the background); no Play Integrity in the app at all is `unsupported` (owed no more); Play's refusal is
     *  judged: unattested now, and 4.0.2's hold of an hour before the next attestation; Play over its quota is the named
     *  path at once. */
    @Test
    fun theNamedPathsAndTheJudgedHold() {
        val d1 = temp()
        val c1 = client(d1, Api(), Play().also { it.fail = IntegrityFailure("API_NOT_AVAILABLE") })
        assertEquals("none", c1.attest().att)
        assertEquals(mapOf("state" to "unattested", "why" to "play_unavailable"), c1.attestation().filterKeys { it in setOf("state", "why") })
        assertEquals(true, state(d1)["pending"])
        val d2 = temp()
        val c2 = client(d2, Api(), play = null)
        assertEquals("none", c2.attest().att)
        assertEquals(mapOf("state" to "unattested", "why" to "unsupported", "failures" to 0, "nextTry" to null), c2.attestation())
        assertEquals(false, state(d2)["pending"])
        val d3 = temp()
        val c3 = client(d3, Api(), Play().also { it.fail = IntegrityFailure("APP_UID_MISMATCH") })
        assertEquals("none", c3.attest().att)
        val a = c3.attestation()
        assertEquals("judged", a["why"])
        assertTrue("$a", (a["nextTry"] as Long) - System.currentTimeMillis() / 1000 in 3590..3601)
        assertFalse("inside the hold no background try", c3.attestDue(network = true))
        // Play over its quota (shared through Quran Lab's Cloud project): never asked again inside the call, and the named
        // path at once, since a quota never decides a lease
        val d4 = temp()
        val api4 = Api()
        val play4 = Play().also { it.fail = IntegrityFailure("TOO_MANY_REQUESTS") }
        val c4 = client(d4, api4, play4)
        assertEquals("none", c4.attest().att)
        assertEquals(1, play4.asked.get())
        assertEquals("sent without a token", false, api4.attests().single().containsKey("integrity_token"))
        assertEquals("play_unavailable", c4.attestation()["why"])
    }

    /** 40.2 item 2: a refusal of the attestation is judged (the key goes, the hold of an hour); a 429 ends the call's tries
     *  at once and its Retry-After is the floor of the next try. */
    @Test
    fun aRefusalIsJudgedAndASlowDownEndsTheTries() {
        val d1 = temp()
        val api = Api()
        api.override = { _, path, body, _ -> if (path == "/v1/attest" && body?.containsKey("install_key") == true) reply(401, mapOf("error" to "attestation_failed")) else null }
        val l = client(d1, api)
        val f = failure { l.attest() }
        assertEquals("judged", f.attestClass)
        assertEquals("one try", 1, api.attests().size)
        assertNull("the key goes", state(d1)["key"])
        assertEquals(1.0, state(d1)["judged"])
        val d2 = temp()
        val api2 = Api()
        api2.override = { _, path, body, _ ->
            if (path == "/v1/attest" && body?.containsKey("install_key") == true) reply(429, mapOf("error" to "rate_limited"), mapOf("retry-after" to "900")) else null
        }
        val l2 = client(d2, api2)
        assertEquals("pending", failure { l2.attest() }.attestClass)
        assertEquals("a 429 is never taken to another host, and no second try", 1, api2.attests().size)
        assertTrue((l2.attestation()["nextTry"] as Long) - System.currentTimeMillis() / 1000 in 899..901)
        assertEquals("the key is kept for the next try", true, state(d2)["key"] != null)
    }

    /**
     * 40.2 item 3: a call that waits for the network (the platform says there is none) tries again as soon as it is back;
     * the network-back try of the background, which comes while that try is still in flight, waits for it and takes its
     * certificate: one key, one certificate.
     */
    @Test
    fun aCallWaitingForTheNetworkAndTheNetworkBackTryMakeOneKey() {
        val dir = temp()
        val api = Api().also { it.offline = true }
        val down = java.util.concurrent.atomic.AtomicBoolean(true)
        val l = client(dir, api, offline = { down.get() })
        val background = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        l.onDue = { network -> background += Thread { l.backgroundTry(null, null, network) }.also { it.start() } }
        val got = java.util.concurrent.atomic.AtomicReference<Any?>()
        val call = Thread { got.set(try { l.attest() } catch (f: LeaseFailure) { f }) }
        call.start()
        val end = System.currentTimeMillis() + 10_000
        while (api.attests().isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(200)
        assertEquals("one try, then a wait for the network", 1, api.seen.count { it.second == "/v1/attest" && it.third?.containsKey("install_key") == true } / 2)
        // the network is back; the call's next try takes 3 s to be answered, and the network-back try comes 1.5 s in
        api.attestDelayMs = 3_000
        api.offline = false
        down.set(false)
        l.networkBack()
        call.join(30_000)
        background.forEach { it.join(30_000) }
        assertEquals("play", (got.get() as ai.quranlab.tajweedformer.core.InstallCert).att)
        val keys = api.attests().map { it["install_key"] }
        assertEquals("one key: $keys", 1, keys.toSet().size)
        assertEquals("one attest answered after the network came back", 1, api.seen.count { it.second == "/v1/attest" && it.third?.containsKey("install_key") == true } -
            2 /* the first try, on both hosts */)
        assertEquals(1, api.challenges)
    }

    /**
     * 40.2 item 1, no `attest: "required"`: one try in the call; Play failing for the moment, a certificate without
     * attestation stands in (the lease is asked at once with it) and the attestation stays owed. A background try that does
     * not end attested replaces nothing; one that does takes the attested certificate with a new key.
     */
    @Test
    fun withoutRequiredOneTryAndACertificateStandsIn() {
        val dir = temp()
        val api = Api()
        val play = Play().also { it.fail = IntegrityFailure("NETWORK_ERROR") }
        val l = client(dir, api, play, required = false)
        assertEquals("none", l.ensureCert().att)
        assertEquals("one try", 1, play.asked.get())
        assertFalse(api.attests().single().containsKey("integrity_token"))
        assertEquals("standin", state(dir)["for"])
        assertEquals("pending", l.attestation()["state"])
        val standIn = File(dir, "install_cert.txt").readText()
        // the background, Play still failing: nothing replaced
        l.backgroundTry(null, null, network = true)
        assertEquals(standIn, File(dir, "install_cert.txt").readText())
        assertEquals(1, api.attests().size)
        // the background, Play answering: attested with the next key, its certificate kept apart (40.2 item 10); with no
        // build to ask the full lease for, nothing switches: the certificate and key in force stay, the upgrade owed
        play.fail = null
        l.backgroundTry(null, null, network = true)
        assertEquals(2, api.attests().map { it["install_key"] }.toSet().size)
        assertEquals(standIn, File(dir, "install_cert.txt").readText())
        assertEquals("pending", l.attestation()["state"])
        // the next try keeps the next key and its certificate: no attestation again
        l.backgroundTry(null, null, network = true)
        assertEquals(2, api.attests().size)
        // a network moment of the attest itself: no certificate can stand in, the call fails as no answer
        val d2 = temp()
        val api2 = Api().also { it.offline = true }
        val f = failure { client(d2, api2, Play(), required = false).ensureCert() }
        assertEquals("needs_connection", f.error.code)
        assertEquals("one try on each host", 2, api2.attests().size)
    }

    /** 40.2 item 4: the network coming back tries whatever the row's wait, at most once a minute ([LeaseClient.networkBack]),
     *  never inside the judged hold. */
    @Test
    fun theNetworkBackTriesWhateverTheRow() {
        val dir = temp()
        val api = Api().also { it.offline = true }
        val l = client(dir, api)
        failure { l.attest() }
        assertFalse("the row's 120 s", l.attestDue())
        assertTrue("the network back", l.attestDue(network = true))
        val tries = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        l.onDue = { network -> tries += network }
        l.networkBack()
        l.networkBack()
        val end = System.currentTimeMillis() + 10_000
        while (tries.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(300)
        assertEquals("once, as the network's try", listOf(true), tries.toList())
        assertEquals(Attest40.PATH_MIN_GAP_S, 60L)
    }
}
