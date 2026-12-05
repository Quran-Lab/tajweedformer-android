package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.TajweedErrorCause
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Contract section 40 (SDK 4.0.5) through the public Client with the REAL Core and the two-context test build
 * (TwoContextKit), counting what the stand-in server received: an attestation lost to a network moment makes no
 * certificate and is made when the network comes back, then the lease; a lease the Core refuses on every host is
 * reported with its check and its chain; a `403 lease_attestation_required` attests and asks again at once; a restart
 * in the middle of an attestation owed reads it back; a held lease keeps opening the model while an attestation retries.
 * The desktop's install keys have no hardware chain, so the stand-in's Play Integrity is the attestation, as on an
 * Android phone without a usable chain.
 */
class AttestReliableTest : ai.quranlab.tajweedformer.OpenChecked() {
    private lateinit var kit: TwoContextKit
    private val clients = ArrayList<TajweedClient>()

    @Before
    fun up() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        kit = TwoContextKit()
        // 40.2 item 1: the signed config says the lease refuses an unattested certificate (a strict app), so the install
        // attests before it leases; the tests of the other order clear it
        kit.stub.extra = mapOf("attest" to "required")
    }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        if (::kit.isInitialized) kit.close()
    }

    /** A new process of the install (the one before it closed). */
    private fun client(apiHosts: List<String>? = null): TajweedClient {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        return (if (apiHosts != null) kit.client(apiHosts = apiHosts) else kit.client()).also { clients += it }
    }

    private fun asked() = kit.stub.seen("/v1/model-key").size
    private fun certFile() = File(kit.storage, "core/install_cert.txt")
    // a read that meets the SDK's atomic replace of the file on Windows (a sharing violation for that moment) reads nothing
    private fun att(): String? = ai.quranlab.tajweedformer.core.InstallCert.parse(
        try { certFile().takeIf { it.isFile }?.readText() } catch (_: java.io.IOException) { null })?.att

    private suspend fun refusal(call: suspend () -> Unit): TajweedError {
        try {
            call()
        } catch (e: TajweedError) {
            return e
        }
        fail("no error")
        throw AssertionError()
    }

    @Suppress("UNCHECKED_CAST")
    private fun attestation(c: TajweedClient): Map<String, Any?> =
        (runBlocking { c.diagnose() }.toMap()["protected"] as Map<String, Any?>)["attestation"] as Map<String, Any?>

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(50)
    }

    /**
     * 40.2 items 1 to 4: the install's attest gets no answer (a network moment after the challenge): the call's three
     * tries with one key fail as `needs_connection`, no certificate is made and no lease is asked for. When the network
     * comes back (the platform's callback) the attestation is made in the background, with the same key, and the lease
     * after it; the next model() opens with that lease and attests nothing more.
     */
    @Test
    fun anAttestationOfflineIsMadeWhenTheNetworkComesBack() = runBlocking {
        withTimeout(240_000) {
            kit.attestAtt = "play"
            kit.attestOffline = true
            val c = client()
            val e = refusal { c.model() }
            assertEquals("needs_connection", e.code)
            assertEquals(TajweedErrorCause("attest", "network", null, e.errorCause?.errorName, null, "model"), e.errorCause)
            assertEquals("three tries, one key", 3, kit.attestKeys().size)
            assertEquals(1, kit.attestKeys().toSet().size)
            assertFalse("no certificate without attestation", certFile().exists())
            assertEquals("no lease asked without attestation", 0, asked())
            assertEquals("pending", attestation(c)["state"])
            assertEquals(3, attestation(c)["failures"])
            // the network is back: the background attests at once (within its 0 to 3 s draw), whatever the row's wait
            kit.attestOffline = false
            kit.networkBack()
            until { att() == "play" }
            assertEquals("play", att())
            assertEquals("the same key", 1, kit.attestKeys().toSet().size)
            assertEquals("attested", attestation(c)["state"])
            // a first install's build is known only once it is on the device: the lease is the next call's, asked once
            assertEquals(0, asked())
            c.model().close()
            assertEquals(1, asked())
            assertEquals("nothing attested again", 4, kit.attestKeys().size)
        }
    }

    /**
     * 40.5, 40.6 (40.1 item 2's renewal): every `api` host answers the renewal with a lease that was past its `exp` on the
     * Core's clock when it arrived: the Core refuses it on each, so each host is unreachable (28.3), and the renewal ends
     * with an answer, never `expired` or `needs_connection`: `lease`, `invalid_answer`, 200, `expired_on_arrival`. The
     * report says so with `host_role` api, `fallback` true and the chain of the four hosts (`first`, then `standby`, never
     * a name); diagnose() says it as `lastFailure`, and `endpoints.lastFailover.check`. The held lease still opens.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun aLeaseTheCoreRefusesOnEveryHostNamesItsCheckAndItsChain() = runBlocking {
        withTimeout(240_000) {
            // each lease due for its renewal at once: the minute tick renews in the background
            kit.refreshAfterS = 0
            val c = client(apiHosts = HostNames.API)
            c.model().close()
            // SDK 4.1.0: a lease due at once is held to its schedule (the floor at least): the SDK's clock moves past it
            kit.stub.skewMs += ai.quranlab.tajweedformer.core.LeaseClient.FLOOR_MS + 1_000
            val held = (Json.parse(File(kit.storage, "core/lease.json").readText()) as Map<String, Any?>)["iat"] as Double
            // the Core's clock, anchored at the held lease's iat, moves on; the renewal's lease is newer than the held one
            // and ended a second after it was issued, before it arrived
            Thread.sleep(3_000)
            kit.leaseTimes = { held.toLong() + 1 to held.toLong() + 2 }
            val asks = asked()
            c.tick()
            until { asked() >= asks + 4 }
            Thread.sleep(1_000)
            assertEquals("each host asked once", asks + 4, asked())
            c.model().close()
            assertEquals("the held lease opens the model", asks + 4, asked())
            c.cloud.deliver()
            val report = kit.stub.errorReports().last { (it["error"] as Map<*, *>)["reason"] == "invalid_answer" }
            assertEquals("the renewal is silent: the held lease goes on", "none", report["code"])
            val err = report["error"] as Map<String, Any?>
            assertEquals(listOf("lease", "invalid_answer", 200.0, "expired_on_arrival", "api", true),
                listOf(err["stage"], err["reason"], err["http_status"], err["error_code"], err["host_role"], err["fallback"]))
            val hop = mapOf("stage" to "lease", "host_role" to "api", "http_status" to 200.0, "reason" to "invalid_answer", "error_code" to "expired_on_arrival")
            val chain = (err["chain"] as List<Map<String, Any?>>).takeLast(4)
            assertEquals(listOf(hop + ("host" to "first"), hop + ("host" to "standby"), hop + ("host" to "standby"), hop + ("host" to "standby")), chain)
            val p = runBlocking { c.diagnose() }.toMap()
            val last = (p["protected"] as Map<String, Any?>)["lastFailure"] as Map<String, Any?>
            assertEquals(listOf("lease", "invalid_answer", 200, "expired_on_arrival", "api", true),
                listOf(last["stage"], last["reason"], last["httpStatus"], last["errorCode"], last["hostRole"], last["fallback"]))
            assertEquals("first", (last["chain"] as List<Map<String, Any?>>).takeLast(4)[0]["host"])
            assertEquals("expired_on_arrival", ((p["endpoints"] as Map<String, Any?>)["lastFailover"] as Map<String, Any?>)["check"])
        }
    }

    /**
     * 40.2 item 8: an install whose certificate says `att none` (an SDK before 4.0.5 made it; nothing of 40.2 is on the
     * device) and whose app now refuses unattested leases: the `403 lease_attestation_required` attests (Play answers
     * now) and the lease is asked again at once, in the same call, which opens the model.
     */
    @Test
    fun aRefusalForAttestationAttestsAndAsksAgainAtOnce() = runBlocking {
        withTimeout(240_000) {
            kit.leaseReply = { _ -> StubQlab.Reply.error(403, "lease_attestation_required") }
            val e = refusal { client().model() }
            assertEquals("lease_attestation_required", e.errorCause?.errorCode)
            assertEquals("none", att())
            // as an install of SDK 4.0.2 holds it: its certificate, no attest.json; past 24.14 item 4's 10 minutes
            File(kit.storage, "core/attest.json").delete()
            kit.stub.skewMs += 11 * 60_000L
            kit.attestAtt = "play"
            val before = kit.attestKeys().size
            val asks = asked()
            kit.leaseReply = { n -> if (n == asks + 1) StubQlab.Reply.error(403, "lease_attestation_required") else null }
            val c = client()
            c.model().close()
            assertEquals("refused, then asked again at once", asks + 2, asked())
            assertEquals("one attest between", before + 1, kit.attestKeys().size)
            assertEquals("play", att())
            assertEquals("attested", attestation(c)["state"])
        }
    }

    /**
     * 40.2 item 5: a restart in the middle of an attestation owed: the next process reads it back (owed, its row, its key
     * and challenge) and, at its model(), sends the same key with the same challenge (still fresh), then leases.
     */
    @Test
    fun aRestartInTheMiddleOfAnAttestationReadsItBack() = runBlocking {
        withTimeout(240_000) {
            kit.attestAtt = "play"
            kit.attestOffline = true
            refusal { client().model() }
            val sent = kit.attestBodies().first()
            val challenges = kit.stub.seen("/v1/attest/challenge").count { it.headers.containsKey("x-qlab-key") }
            kit.attestOffline = false
            val c = client()
            val a = attestation(c)
            assertEquals("pending", a["state"])
            assertEquals(3, a["failures"])
            assertNotNull(a["nextTry"])
            c.model().close()
            val again = kit.attestBodies().last()
            assertEquals("three tries, then the one that was answered", 4, kit.attestBodies().size)
            assertEquals(sent["install_key"], again["install_key"])
            assertEquals(sent["challenge"], again["challenge"])
            assertEquals("no new challenge for the attest", challenges, kit.stub.seen("/v1/attest/challenge").count { it.headers.containsKey("x-qlab-key") })
            assertEquals(1, asked())
            assertEquals("attested", attestation(c)["state"])
        }
    }

    /**
     * 40.2 item 8: a held lease that is valid keeps opening the model while an attestation retries. The renewal meets
     * `401 install_cert_invalid` (the one attestation that does not wait for the held lease) and the attest gets no answer:
     * the model still opens, with no lease asked for, nothing is removed, and the attestation stays owed.
     */
    @Test
    fun aHeldLeaseKeepsOpeningWhileAnAttestationRetries() = runBlocking {
        withTimeout(240_000) {
            kit.attestAtt = "play"
            kit.refreshAfterS = 0
            val c = client()
            c.model().close()
            // SDK 4.1.0: a lease due at once is held to its schedule (the floor at least): the SDK's clock moves past it
            kit.stub.skewMs += ai.quranlab.tajweedformer.core.LeaseClient.FLOOR_MS + 1_000
            val asks = asked()
            kit.leaseReply = { _ -> StubQlab.Reply.error(401, "install_cert_invalid") }
            kit.attestOffline = true
            val keys = kit.attestKeys().size
            c.tick()
            until { kit.attestKeys().size >= keys + 3 }
            Thread.sleep(500)
            assertEquals(asks + 1, asked())
            c.model().close()
            assertEquals("the held lease opens the model with no request", asks + 1, asked())
            assertEquals("pending", attestation(c)["state"])
            assertEquals("valid", (runBlocking { c.diagnose() }.toMap()["protected"] as Map<*, *>)["lease"])
            @Suppress("UNCHECKED_CAST")
            val st = Json.parse(File(kit.storage, "core/attest.json").readText()) as Map<String, Any?>
            assertEquals("cert_invalid", st["for"])
            assertTrue(File(kit.storage, "models").walkTopDown().any { it.isFile })
        }
    }

    /**
     * 40.2 item 1, a config with no `attest` (nothing waits): Play fails for the moment at the first model(), so the one
     * try in the call ends with a certificate without attestation standing in, the lease is asked at once (with the SDK's
     * version in its query) and the model opens on the capped lease. When the network comes back and Play answers, the
     * background attests (a new install key) and asks the full lease at once, though the capped lease could still open.
     */
    @Test
    fun withoutRequiredTheLeaseIsAskedAtOnceAndTheAttestationFollows() = runBlocking {
        withTimeout(240_000) {
            kit.stub.extra = emptyMap()
            kit.attestAtt = "play"
            kit.playFails = "NETWORK_ERROR"
            val c = client()
            c.model().close()
            assertEquals("a certificate without attestation stands in", "none", att())
            assertEquals(1, asked())
            assertEquals(ai.quranlab.tajweedformer.SdkInfo.VERSION, kit.stub.seen("/v1/model-key").single().q("sdk"))
            assertEquals("one try, without Play's token", listOf(false), kit.attestBodies().map { it.containsKey("integrity_token") })
            assertEquals("pending", attestation(c)["state"])
            val standIn = certFile().readText()
            kit.playFails = null
            kit.networkBack()
            // the request reaches the stand-in before its answer is in the Core: wait for the lease in force
            until { att() == "play" && asked() >= 2 && (runBlocking { c.diagnose() }.toMap()["protected"] as Map<*, *>)["lease"] == "valid" }
            assertEquals("play", att())
            assertEquals("the full lease, asked at once", 2, asked())
            assertEquals("a new install key", 2, kit.attestKeys().toSet().size)
            assertTrue(standIn != certFile().readText())
            assertEquals("attested", attestation(c)["state"])
            Thread.sleep(500)
            val p = runBlocking { c.diagnose() }.toMap()["protected"] as Map<*, *>
            assertEquals("the full lease in the Core: $p", "valid", p["lease"])
            assertEquals("no lease attempt failed: $p", null, p["lastFailure"])
            c.model().close()
            assertEquals("the full lease opens the model: ${kit.stub.seen("/v1/model-key").map { it.query }}", 2, asked())
        }
    }

    /**
     * 40.2 item 10: the upgrade is attested, and the full lease it asks for fails (a 503 on every host): the install stays
     * capped, the model still opens, the install key and certificate are not switched, and the upgrade stays owed with its
     * next key and certificate. The next try (the network back a minute later) asks with them, with no attestation again,
     * and only once the Core has accepted the full lease does the install switch.
     */
    @Test
    fun anUpgradeWhoseFullLeaseFailsKeepsTheCappedLease() = runBlocking {
        withTimeout(240_000) {
            kit.stub.extra = emptyMap()
            kit.attestAtt = "play"
            kit.playFails = "NETWORK_ERROR"
            val hosts = listOf(HostNames.API[0], HostNames.API[1])
            val c = client(apiHosts = hosts)
            c.model().close()
            val standIn = certFile().readText()
            val keys = File(kit.storage, "core/keys/install-keys.json").readText().let { (Json.parse(it) as Map<*, *>)["agree"] }
            val lease = File(kit.storage, "core/lease.json").readText()
            val asks = asked()
            // Play answers now; every host answers the full lease with a 503
            kit.playFails = null
            kit.leaseReply = { _ -> StubQlab.Reply.error(503, "service_unavailable") }
            kit.networkBack()
            until { asked() >= asks + 2 }
            Thread.sleep(1_000)
            assertEquals("the full lease asked of both hosts", asks + 2, asked())
            assertEquals("attested once, with the next key", 2, kit.attestKeys().size)
            assertEquals("the certificate in force is the capped one", standIn, certFile().readText())
            assertEquals("the install key in force is the capped one", keys,
                (Json.parse(File(kit.storage, "core/keys/install-keys.json").readText()) as Map<*, *>)["agree"])
            assertEquals("the capped lease is kept", lease, File(kit.storage, "core/lease.json").readText())
            assertEquals("pending", attestation(c)["state"])
            assertEquals("valid", (runBlocking { c.diagnose() }.toMap()["protected"] as Map<*, *>)["lease"])
            c.model().close()
            assertEquals("the capped lease opens the model with no request", asks + 2, asked())
            // a minute on, the network back again: the kept next key and certificate, no attestation again; accepted: switched
            kit.leaseReply = null
            kit.stub.skewMs += 61_000L
            kit.networkBack()
            until { att() == "play" && (runBlocking { c.diagnose() }.toMap()["protected"] as Map<*, *>)["lease"] == "valid" }
            assertEquals("play", att())
            assertEquals("no attestation again", 2, kit.attestKeys().size)
            assertEquals(asks + 3, asked())
            assertTrue(keys != (Json.parse(File(kit.storage, "core/keys/install-keys.json").readText()) as Map<*, *>)["agree"])
            assertEquals("attested", attestation(c)["state"])
            c.model().close()
            assertEquals(asks + 3, asked())
        }
    }

    /** The capped install of the no-`attest` order (a stand-in certificate, the model opened), its upgrade's attestation
     *  answering from now on; the lease requests so far. */
    private suspend fun cappedInstall(): TajweedClient {
        kit.stub.extra = emptyMap()
        kit.attestAtt = "play"
        kit.playFails = "NETWORK_ERROR"
        val c = client()
        c.model().close()
        assertEquals("none", att())
        kit.playFails = null
        return c
    }

    private fun counter(): Long = File(kit.storage, "core/vault/state.counter").readText().trim().toLong()
    /** The record's iat; null while the file is being replaced (a reader on Windows can meet the replace). */
    private fun leaseIat(): Any? = try { (Json.parse(File(kit.storage, "core/lease.json").readText()) as Map<*, *>)["iat"] } catch (_: java.io.IOException) { null }

    /**
     * 40.2 item 10 and the Core's saved state: the Core in force keeps ticking (each tick a save that raises the counter)
     * while the upgrade's full lease request is in flight. After the switch, the state the next process reads is the new
     * Core's and not older than the counter: it opens the model with the full lease, with no request.
     */
    @Test
    fun anUpgradeWhileTheCoreInForceTicksLeavesAStateThatLoads() = runBlocking {
        withTimeout(240_000) {
            val c = cappedInstall()
            val asks = asked()
            val capped = leaseIat()
            // the stand-in answers the full lease 4 s late; the Core in force is ticked twice meanwhile (diagnose ticks it)
            kit.leaseReply = { _ -> Thread.sleep(4_000); null }
            kit.networkBack()
            until { asked() > asks }
            repeat(3) { runBlocking { c.diagnose() }; Thread.sleep(300) }
            // the switch: the certificate in force is the attested one and the record is the full lease's (read from the
            // files: no tick of the new Core before the next process)
            until { att() == "play" && leaseIat() != capped }
            assertEquals(asks + 1, asked())
            kit.leaseReply = null
            val next = client()
            next.model().close()
            assertEquals("the next process opens with the full lease, no request", asks + 1, asked())
            assertEquals("valid", (runBlocking { next.diagnose() }.toMap()["protected"] as Map<*, *>)["lease"])
        }
    }

    /** 40.2 item 10: the upgrade's full lease fails while the Core in force ticks: what it held back during the try is
     *  written (the counter rose), and the next process opens with the capped lease. */
    @Test
    fun anUpgradeThatFailsWritesWhatTheCoreInForceHeldBack() = runBlocking {
        withTimeout(240_000) {
            val c = cappedInstall()
            val asks = asked()
            kit.leaseReply = { _ -> Thread.sleep(4_000); StubQlab.Reply.error(503, "service_unavailable") }
            kit.networkBack()
            until { asked() > asks }
            val before = counter()
            repeat(3) { runBlocking { c.diagnose() }; Thread.sleep(300) }
            assertEquals("held back during the try", before, counter())
            until { (Json.parse(File(kit.storage, "core/attest.json").readText()) as Map<*, *>)["n"] == 2.0 }
            Thread.sleep(500)
            assertTrue("written when the try ended: ${counter()} after $before", counter() > before)
            assertEquals("none", att())
            kit.leaseReply = null
            val next = client()
            next.model().close()
            assertEquals("the next process opens with the capped lease, no request", asks + 1, asked())
        }
    }

    /** 40.2 item 1, no `attest`: a background try that does not end attested (Play still failing) replaces neither the key
     *  nor the certificate, and the capped lease goes on opening the model. */
    @Test
    fun withoutRequiredATryThatFailsChangesNothing() = runBlocking {
        withTimeout(240_000) {
            kit.stub.extra = emptyMap()
            kit.attestAtt = "play"
            kit.playFails = "NETWORK_ERROR"
            val c = client()
            c.model().close()
            val standIn = certFile().readText()
            val lease = File(kit.storage, "core/lease.json").readText()
            val tries = kit.attestKeys().size
            kit.networkBack()
            until { attestation(c)["failures"] == 2 }
            Thread.sleep(500)
            assertEquals("no attest went out without Play's token", tries, kit.attestKeys().size)
            assertEquals(standIn, certFile().readText())
            assertEquals(lease, File(kit.storage, "core/lease.json").readText())
            c.model().close()
            assertEquals("the capped lease opens the model", 1, asked())
            assertEquals("pending", attestation(c)["state"])
        }
    }

    /** 40.3 item 2, 40.7: `unattested` goes with an `att none` certificate of a platform that cannot attest (no Play here:
     *  `unsupported`); a server without the field (`400 invalid_body`) is asked once more without it. */
    @Test
    fun theUnattestedFieldAndAServerWithoutIt() = runBlocking {
        withTimeout(240_000) {
            kit.stub.flags = kit.stub.flags - "play_integrity_project_number"
            client().model().close()
            assertEquals("unsupported", kit.stub.seen("/v1/model-key").single().json!!["unattested"])
            // another install on a server that does not take it
            kit.unattestedRefused = true
            File(kit.storage, "core").deleteRecursively()
            client().model().close()
            val last = kit.stub.seen("/v1/model-key").takeLast(2)
            assertEquals(listOf("unsupported", null), last.map { it.json!!["unattested"] })
        }
    }
}
