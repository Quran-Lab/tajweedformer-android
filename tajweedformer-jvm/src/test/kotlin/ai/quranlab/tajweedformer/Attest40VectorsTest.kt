package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.AppIdentity
import ai.quranlab.tajweedformer.cloud.DeviceProfile
import ai.quranlab.tajweedformer.cloud.ErrorReporter
import ai.quranlab.tajweedformer.cloud.OpChain
import ai.quranlab.tajweedformer.cloud.StubQlab
import ai.quranlab.tajweedformer.core.Attest40
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contract section 40 (`sdk_4.0.0/ATTEST_40.md`, SDK 4.0.5), the vectors `tools/attest40.py` makes
 * (`vectors40/attest_40.json`, the contract's file byte for byte; Protected40VectorsTest compares the copy when the
 * contract is on the machine), replayed on the SDK's own functions, the ones the lease client and the reports call:
 * `core_accept`, `lease_answers`, `challenges`, `tokens`, `certificates`, `classify`, `background`, `in_call`, `named`,
 * `renew` and `chains`; the closed set of checks; every `QLC_D_LEASE_*` of the pinned qlcore.h with its check; and the
 * `chain` bodies appended to `errors_40.json`.
 */
@Suppress("UNCHECKED_CAST")
class Attest40VectorsTest : OpenChecked() {
    private val v: Map<String, Any?> by lazy { ProtectedKit.vector("attest_40.json") }
    private fun list(k: String) = v[k] as List<Map<String, Any?>>
    private fun int(x: Any?): Int? = (x as? Number)?.toInt()
    private fun long(x: Any?): Long? = (x as? Number)?.toLong()

    @Test
    fun theChecksAreTheContracts() {
        assertEquals(list("checks").map { it["check"] }, Attest40.CHECKS)
        // the tokens no SDK applies are not in the set
        for (t in (v["not_checks"] as Map<String, Any?>).keys) assertTrue(t, t !in Attest40.CHECKS)
        val p = v["policy"] as Map<String, Any?>
        assertEquals(Attest40.IN_CALL_TRIES, int(p["in_call_tries"]))
        assertEquals(Attest40.IN_CALL_WAITS.toList(), (p["in_call_waits"] as List<Double>))
        assertEquals(Attest40.IN_CALL_WALL, p["in_call_wall"])
        assertEquals(listOf(Attest40.DRAW_MIN, Attest40.DRAW_MAX), p["draw"])
        assertEquals(listOf(Attest40.BG_BASE, Attest40.BG_CAP, Attest40.APPLE_FLOOR, Attest40.PATH_MIN_GAP_S, Attest40.HOLD_BASE, Attest40.HOLD_CAP,
            Attest40.NAMED_AFTER), listOf("background_base", "background_cap", "apple_floor", "path_min_gap", "hold_base", "hold_cap", "named_after").map { long(p[it]) })
        assertEquals(listOf(0.0, Attest40.PATH_DELAY_MAX_S), p["path_delay"])
        assertEquals(Attest40.NAMED_MIN_TRIES, int(p["named_min_tries"]))
        assertEquals((v["unattested"] as List<Map<String, Any?>>).map { it["unattested"] }, Attest40.UNATTESTED)
        assertEquals((v["classes"] as Map<String, Any?>).keys, setOf("transient", "transient_apple", "slow_down", "new_key", "judged", "unsupported", "refusal"))
    }

    /** Every failed `qlc_lease_accept` of the vectors (each status, each QLC_D_LEASE_* under the lease's statuses). */
    @Test
    fun everyCoreAccept() {
        val cases = list("core_accept")
        assertEquals(49, cases.size)
        for (c in cases) assertEquals("$c", c["check"], Attest40.coreAccept(int(c["status"])!!, int(c["detail"])!!))
    }

    /**
     * A test that fails when a `QLC_D_LEASE_*` of the pinned qlcore.h has no check of its own (40.9): each one the Core's
     * accept can answer names its check; `QLC_D_LEASE_NO_ACCEL` (33) is the Core's own detail of an accelerator program's
     * prepare, never of an accept, and stays `lease_detail:33` as the vectors say.
     */
    @Test
    fun everyLeaseDetailOfThePinnedCoreHasACheck() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "native/core/qlcore.h").isFile }
        val h = File(root, "native/core/qlcore.h").readText()
        val details = Regex("QLC_D_LEASE_([A-Z_]+)\\s*=\\s*(\\d+)").findAll(h).associate { it.groupValues[1] to it.groupValues[2].toInt() }
        assertTrue("qlcore.h names its lease details: $details", details.size >= 13)
        val notAtAccept = mapOf("NO_ACCEL" to 33)
        for ((name, n) in details) {
            if (notAtAccept[name] == n) {
                assertEquals("lease_detail:$n", Attest40.coreAccept(ai.quranlab.tajweedformer.core.Core.E_LEASE, n))
                continue
            }
            for (status in listOf(ai.quranlab.tajweedformer.core.Core.E_LEASE, ai.quranlab.tajweedformer.core.Core.E_NEEDS_CONNECTION)) {
                val check = Attest40.coreAccept(status, n)
                assertTrue("QLC_D_LEASE_$name ($n) has no check of its own: $check", !check.startsWith("lease_detail:") && check in Attest40.CHECKS)
            }
        }
    }

    @Test
    fun everyLeaseAnswer() {
        val cases = list("lease_answers")
        assertEquals(23, cases.size)
        for (c in cases) assertEquals("${c["name"]}", c["check"], Attest40.leaseAnswer((c["body"] as String).toByteArray()))
    }

    @Test
    fun everyChallengeAndToken() {
        for (c in list("challenges")) assertEquals("${c["name"]}", c["check"], Attest40.challenge((c["body"] as String).toByteArray()))
        val tokens = list("tokens")
        assertEquals(6, tokens.size)
        for (c in tokens) assertEquals("${c["name"]}", c["check"], Attest40.token((c["body"] as String).toByteArray(), c["install_keys"] == true))
    }

    /** The certificate's checks in their order, and the SDK's own reading of a certificate (form, signature, install). */
    @Test
    fun everyCertificateCheck() {
        for (c in list("certificates")) assertEquals("${c["name"]}", c["check"], Attest40.cert(c["form"] == true, c["signature"] == true, c["install"] == true))
        val ih = "a".repeat(64)
        val good = ProtectedKit.cert("android:x", "android", "k", ih, "b".repeat(64), iat = 1, exp = 2)
        assertNull(Attest40.certCheck(good, listOf(ProtectedKit.signerPublic), ih))
        assertEquals("cert_install", Attest40.certCheck(good, listOf(ProtectedKit.signerPublic), "c".repeat(64)))
        assertEquals("cert_signature", Attest40.certCheck(good, listOf(ByteArray(32) { 7 }), ih))
        assertEquals("cert_format", Attest40.certCheck("abc", null, ih))
        // twelve lines (no digest line) is not the form of 18.4.3
        val text = "quranlab-install-cert 1\napp a\nplatform android\nkey k\ninstall $ih\nsign s\natt none\nhw 0\niat 1\nexp 2\nrecheck 0\nbatch -\n"
        assertEquals("cert_format", Attest40.certCheck(ProtectedKit.b64u(text.toByteArray()) + "." + ProtectedKit.b64u(ProtectedKit.Ed.sign(ProtectedKit.signerSeed,
            text.toByteArray())), listOf(ProtectedKit.signerPublic), ih))
    }

    /**
     * The SDK's check of a certificate the attest answered, over every certificate of `install_cert.json` (the server's
     * own, signed by the contract's test signer): each is of the form of 18.4.3 and names its install; the one changed
     * under its original signature fails `cert_signature`, and the expired one is not refused here (the server decides).
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun theServersCertificatesPassTheSdksCheck() {
        val v = ProtectedKit.vector("install_cert.json")
        val signer = ProtectedKit.hex((v["signer"] as Map<String, Any?>)["public_hex"] as String)
        val cases = v["cases"] as List<Map<String, Any?>>
        assertEquals(6, cases.size)
        for (c in cases) {
            val install = Regex("\ninstall ([0-9a-f]{64})\n").find(c["text"] as String)!!.groupValues[1]
            val want = if (c["refuse"] == "signature") "cert_signature" else null
            assertEquals("${c["name"]}", want, Attest40.certCheck(c["cert"] as String, listOf(signer), install))
            assertEquals("${c["name"]}", "cert_install", Attest40.certCheck(c["cert"] as String, null, "0".repeat(64)))
        }
    }

    @Test
    fun everyClassification() {
        val cases = list("classify")
        assertEquals(32, cases.size)
        for (c in cases) {
            val f = c["failure"] as Map<String, Any?>
            val got = Attest40.classify(c["platform"] as String, Attest40.Failure(f["kind"] as String, int(f["status"]), f["error"] as String?, f["code"] as String?))
            assertEquals("$c", c["class"], got)
        }
    }

    @Test
    fun everyBackgroundWait() {
        val cases = list("background")
        assertEquals(19, cases.size)
        for (c in cases) {
            val got = Attest40.background(c["class"] as String, int(c["failures"])!!, c["draw"] as Double, int(c["retry_after"])!!, int(c["judged"])!!)
            assertEquals("$c", long(c["wait"]), got)
        }
    }

    /** The tries inside a call, through [Attest40.InCall], the plan the lease client's attest steps through. */
    @Test
    fun everyInCall() {
        val cases = list("in_call")
        assertEquals(13, cases.size)
        for (c in cases) {
            val (starts, outcome) = Attest40.inCall(c["failures"] as List<String?>, c["draws"] as List<Double>, c["path_back_at"] as Double?,
                (c["elapsed"] as List<Double>?))
            assertEquals("${c["name"]}", c["starts"], starts)
            assertEquals("${c["name"]}", c["outcome"], outcome)
        }
        // the platform's word that there is no network: the wait is for the network, within the 20 s
        val plan = Attest40.InCall()
        plan.started(0.0)
        assertEquals(Attest40.InCall.Step.UntilNetwork(19.0), plan.after("transient", 1.0, { 1.0 }, offline = true))
    }

    @Test
    fun everyNamedPath() {
        for (c in list("named")) {
            val h = (c["history"] as List<List<Any?>>).map { Attest40.Past(long(it[0])!!, it[1] as String, it[2] == true, it[3] as String?) }
            assertEquals("${c["name"]}", c["unattested"], Attest40.named(c["platform"] as String, h))
        }
    }

    /** 40.2 item 1: the config's `attest: "required"` and how the attestation ended in the call, to the certificate the
     *  lease is asked with, whether the attestation stays owed, and the tries in the call. */
    @Test
    fun everyPlan() {
        val cases = list("plans")
        assertEquals(8, cases.size)
        for (c in cases) {
            val required = c["attest_required"] == true
            assertEquals("$c", c["certificate"] to c["owed"], Attest40.plan(required, c["in_call"] as String))
            assertEquals("$c", if (c["in_call_tries"] == "patient") Attest40.IN_CALL_TRIES else 1, Attest40.inCallTries(required))
        }
    }

    /** 40.2 item 10: one upgrade try of a capped install, to the lease and the install key in force after it, whether the
     *  upgrade stays owed and whether the next key and its certificate are kept for the next try. */
    @Test
    fun everyUpgrade() {
        val cases = list("upgrades")
        assertEquals(6, cases.size)
        for (c in cases) {
            val u = Attest40.upgrade(c["model_open"] == true, c["attestation"] as String, c["lease"] as String?)
            assertEquals("${c["name"]}", listOf(c["in_force"], c["key"], c["owed"], c["next_kept"]), listOf(u.inForce, u.key, u.owed, u.nextKept))
        }
    }

    @Test
    fun everyRenewal() {
        for (c in list("renew")) assertEquals("${c["name"]}", long(c["due"]), Attest40.renewDue(long(c["iat"]), long(c["exp"])!!, long(c["refresh_after"])!!))
    }

    @Test
    fun everyChain() {
        val cases = list("chains")
        assertEquals(6, cases.size)
        for (c in cases) {
            val hops = c["hops"] as List<Map<String, Any?>>
            // as an operation records them, one at a time, and as a report reads them back
            val r = OpChain.Recorder()
            for (h in hops) r.add(OpChain.hopOf(h))
            assertEquals("${c["name"]}", c["chain"], json(r.chain()))
            assertEquals("${c["name"]}", c["chain"], json(OpChain.chain(hops)))
        }
    }

    /** The chain as JSON gives it back (numbers as Doubles), to compare with the vectors. */
    private fun json(x: Any?): Any? = Json.parse(Json.write(x))

    /**
     * The `chain` bodies appended to errors_40.json (40.6, 40.7): what the SDK makes of each one's chain (through its
     * hops' patterns, the last 8) is one the server accepts, and an accepted one is kept as it is; the stand-in's
     * check of `error.chain` (the server's) refuses the ones the vectors refuse.
     */
    @Test
    fun theChainBodiesOfTheErrorVectors() {
        val errors = ProtectedKit.vector("errors_40.json")
        val bodies = (errors["bodies"] as List<Map<String, Any?>>).filter { ((it["body"] as Map<String, Any?>)["error"] as? Map<String, Any?>)?.containsKey("chain") == true }
        assertEquals(10, bodies.size)
        val stub = StubQlab()
        try {
            for (b in bodies) {
                val chain = (((b["body"] as Map<String, Any?>)["error"] as Map<String, Any?>)["chain"])
                val problem = stub.chainProblem(chain, true)
                assertEquals("${b["name"]}", b["accepted"] == true, problem == null)
                if (b["accepted"] != true) assertEquals("${b["name"]}", b["field"], problem)
                val made = OpChain.chain((chain as List<*>).filterIsInstance<Map<*, *>>())
                if (made != null) assertNull("${b["name"]}: ${stub.chainProblem(json(made), true)}", stub.chainProblem(json(made), true))
                if (b["accepted"] == true) assertEquals("${b["name"]}", chain, json(made))
            }
        } finally {
            stub.close()
        }
    }

    /** The report's body carries the occurrence's chain (40.6), also read back from disk (numbers as JSON gives them). */
    @Test
    fun aReportCarriesItsChainAcrossARestart() {
        val dir = java.nio.file.Files.createTempDirectory("tj-chain-").toFile()
        try {
            val hops = list("chains").first()["chain"] as List<Map<String, Any?>>
            val r = ErrorReporter(dir)
            assertTrue(r.occur("2026-11-25", "lease", "invalid_answer", "download_failed", 200, false,
                mapOf("error_code" to "expired_on_arrival", "host_role" to "api", "fallback" to true, "chain" to OpChain.chain(hops))))
            val app = AppIdentity("org.example.recite", "1.0")
            val dev = DeviceProfile("Pixel8", "tensor_g3", 15, "15")
            for (reporter in listOf(r, ErrorReporter(dir))) {
                val body = reporter.body(reporter.queued().single(), app, dev, SdkInfo.VERSION)
                val e = body["error"] as Map<String, Any?>
                assertEquals(json(hops), json(e["chain"]))
                assertEquals(200, (e["chain"] as List<Map<String, Any?>>)[0]["http_status"])
                assertEquals("expired_on_arrival", e["error_code"])
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
