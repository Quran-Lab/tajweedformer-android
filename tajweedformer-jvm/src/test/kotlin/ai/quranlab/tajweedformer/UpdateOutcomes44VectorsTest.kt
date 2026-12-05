package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.ApiError
import ai.quranlab.tajweedformer.cloud.CloudException
import ai.quranlab.tajweedformer.core.Core
import ai.quranlab.tajweedformer.core.CoreException
import ai.quranlab.tajweedformer.core.InstallNotNow
import ai.quranlab.tajweedformer.core.LeaseFailure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Contract 44.10 (`vectors/update_outcomes_44.json`, quranlab-contract 62111d4): every case's trial, as Android meets
 * it, through the classifier the update's code uses ([UpdateOutcomes.of]). Each case's `stage` and `error` become the
 * failure Android's code has at that stage: a Core status as the SDK error it becomes there (the install's
 * [CoreException.toError], the open's [CoreException.toOpenError], [InstallNotNow] for a busy install), a lease route's
 * answer as the [LeaseFailure] the lease client throws, a fetch's as the download's error with its 24.3 cause, a
 * platform failure as the JVM's (an [OutOfMemoryError], a cancellation) or the SDK's storage error, a process death as
 * [UpdateOutcomes.Died], a condition the SDK found as [UpdateOutcomes.NotNow]. `fresh_install`, `after_lease` and
 * `crashes_with_sentinel` go in as they are (`re_leased`: the open's one re-lease is made inside the open, before its
 * failure reaches the classifier). `expected`, `hold_s`, `report`, `report_code` and `signal` must match, for all 71.
 */
@Suppress("UNCHECKED_CAST")
class UpdateOutcomes44VectorsTest : OpenChecked() {
    private fun copy(): ByteArray = javaClass.getResourceAsStream("/vectors40/update_outcomes_44.json")!!.use { it.readBytes() }

    private val v: Map<String, Any?> by lazy { Json.parse(String(copy(), Charsets.UTF_8)) as Map<String, Any?> }

    @Test
    fun theCopyIsTheContractsByteForByte() {
        val sha = MessageDigest.getInstance("SHA-256").digest(copy()).joinToString("") { "%02x".format(it) }
        assertEquals("the contract's update_outcomes_44.json at bee56c8", "5e081242fe014ee92c2ed6d557d14e700e80c78a239c7ebae1787e4d371cc093", sha)
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "update_outcomes_44.json").takeIf { it.isFile } ?: return
        assertArrayEquals(theirs.readBytes(), copy())
    }

    /** The Core's numbers the vectors were made with are the SDK's (qlcore.h, release-4.1.0). */
    @Test
    fun theCoresNumbersAreTheSdks() {
        val s = (v["core"] as Map<String, Any?>)["statuses"] as Map<String, Double>
        val ours = mapOf("QLC_OK" to Core.OK, "QLC_E_ARG" to Core.E_ARG, "QLC_E_NOMEM" to Core.E_NOMEM, "QLC_E_STORAGE" to Core.E_STORAGE,
            "QLC_E_MANIFEST" to Core.E_MANIFEST, "QLC_E_NEEDS_CONNECTION" to Core.E_NEEDS_CONNECTION, "QLC_E_LEASE" to Core.E_LEASE,
            "QLC_E_FILE" to Core.E_FILE, "QLC_E_ENGINE" to Core.E_ENGINE, "QLC_E_STOPPED" to Core.E_STOPPED, "QLC_E_KEYSTORE" to Core.E_KEYSTORE,
            "QLC_E_BUSY" to Core.E_BUSY)
        assertEquals(s.mapValues { it.value.toInt() }, ours)
        val c = v["constants"] as Map<String, Any?>
        assertEquals((c["hold_s"] as Double).toLong(), UpdateOutcomes.HOLD_S)
        assertEquals((c["deaths_to_fail"] as Double).toInt(), UpdateOutcomes.DEATHS_TO_FAIL)
        assertEquals((c["lease_floor_s"] as Double).toLong() * 1000, ai.quranlab.tajweedformer.core.LeaseClient.FLOOR_MS)
        assertEquals("update_failed", c["report_kind"])
    }

    @Test
    fun everyCaseIsClassifiedAsTheContractSays() {
        val cases = v["cases"] as List<Map<String, Any?>>
        val counts = v["counts"] as Map<String, Double>
        assertEquals("the file's own count", counts.getValue("cases").toInt(), cases.size)
        assertEquals(71, cases.size)
        val wrong = ArrayList<String>()
        var read = 0
        for (c in cases) {
            val stage = c["stage"] as String
            val o = UpdateOutcomes.of(stage, androidError(stage, c["error"] as Map<String, Any?>), c["fresh_install"] == true, c["after_lease"] == true,
                (c["crashes_with_sentinel"] as Double).toInt())
            read++
            val want = "${c["expected"]} hold ${(c["hold_s"] as Double).toLong()} report ${c["report"]} ${c["report_code"]} signal ${c["signal"]}"
            val got = "${o.expected} hold ${o.holdS} report ${o.reportCode != null} ${o.reportCode} signal ${o.signal}"
            if (want != got) wrong += "${c["name"]}: want $want, got $got"
        }
        println("update_outcomes_44.json: ${read - wrong.size} of ${cases.size} as the contract says")
        assertEquals("read every case", cases.size, read)
        assertEquals(emptyList<String>(), wrong)
        // the totals by outcome, as the file counts them
        for (k in listOf("passed", "failed", "not_now")) assertEquals(k, counts.getValue(k).toInt(), cases.count { it["expected"] == k })
    }

    /** A device form refused when it was not fresh is removed, so the next trial installs fresh ones (44.4's table). */
    @Test
    fun formsRefusedWhenNotFreshAreRemoved() {
        for (s in listOf(UpdateOutcomes.OPEN, UpdateOutcomes.WARM)) {
            val o = UpdateOutcomes.of(s, core(s, Core.E_FILE, 14), fresh = false, afterLease = true)
            assertEquals(UpdateOutcomes.NOT_NOW, o.expected)
            assertEquals(true, o.dropDeviceForms)
            assertEquals(false, UpdateOutcomes.of(s, core(s, Core.E_NOMEM, 0), fresh = false, afterLease = true).dropDeviceForms)
        }
    }

    // ------------------------------------------------------------------ a case's error as Android meets it

    private fun androidError(stage: String, e: Map<String, Any?>): Throwable? {
        val status = (e["core_status"] as Double?)?.toInt()
        val detail = (e["core_detail"] as Double?)?.toInt() ?: 0
        val http = (e["http_status"] as Double?)?.toInt()
        val code = e["error_code"] as String?
        return when (e["kind"]) {
            "none" -> code?.let { UpdateOutcomes.NotNow(it) }
            "core" -> if (stage == UpdateOutcomes.LEASE) lease(status!!, detail, http, code) else core(stage, status!!, detail)
            "http" -> if (stage == UpdateOutcomes.LEASE) leaseAnswer(http, code) else fetch(http, code)
            "platform" -> platform(e["platform"] as String)
            else -> throw AssertionError("kind ${e["kind"]}")
        }
    }

    /** A Core status at the install (ProtectedBuild.install), the open (CoreEngine.open) or the warm chunk (the stream). */
    private fun core(stage: String, status: Int, detail: Int): Throwable = when (stage) {
        UpdateOutcomes.INSTALL -> CoreException(status, detail, "qlc_install").let { if (status == Core.E_BUSY) InstallNotNow(it) else it.toError() }
        UpdateOutcomes.OPEN -> CoreException(status, detail, "qlc_model_open").toOpenError().at("model_open", "engine")
        else -> CoreException(status, detail, "qlc_stream_push").toError()
    }

    /** A Core status in the lease attempt: a verified stop, the accept refusing the answer's lease, the key store. */
    private fun lease(status: Int, detail: Int, http: Int?, code: String?): Throwable = when (status) {
        Core.E_STOPPED -> LeaseFailure("refused", RecognizerException.NeedsConnection(CoreException(status, detail, "qlc_refusal_accept"))
            .at("lease", "stopped", http, code), stopped = true)
        else -> LeaseFailure("other", CoreException(status, detail, "qlc_lease_accept").toError().at("lease", "invalid_answer", http ?: 200))
    }

    /** The lease route's answer (or none) as the lease client throws it. */
    private fun leaseAnswer(http: Int?, code: String?): Throwable {
        if (http == null) {
            val x = CloudException(null, code ?: "no answer", java.io.IOException(code), "/v1/model-key")
            return LeaseFailure("offline", RecognizerException.NeedsConnection(x).at("lease", code ?: "network"))
        }
        val x = CloudException(ApiError(http, code ?: "http"), "HTTP $http", null, "/v1/model-key")
        return LeaseFailure(if (http in 400..499 && http != 429) "refused" else "other", TajweedError.ofCloud(x).at("lease", code ?: "http", http))
            .also { it.refused = http in 400..499 && http != 429 }
    }

    /** The update's fetch: the manifest's signature, a file's hash, a redirect (refused, or one a system transfer
     *  followed: Apple's, never Android's), a 5xx, no answer. */
    private fun fetch(http: Int?, code: String?): Throwable = when (code) {
        "signature" -> RecognizerException.SignatureInvalid("the manifest's signature").at("manifest", "signature")
        "hash" -> RecognizerException.ChecksumMismatch("c16_l64/layers.zfw").at("download", "hash")
        "redirect", "redirect_followed" -> RecognizerException.DownloadFailed("c16_l64/layers.zfw", "HTTP $http").at("download", code, http)
        else -> if (http == null) RecognizerException.NeedsConnection(java.io.IOException("no answer")).at("download", code ?: "network")
            else RecognizerException.DownloadFailed("c16_l64/layers.zfw", "HTTP $http").at("download", code ?: "http", http)
    }

    private fun platform(p: String): Throwable = when (p) {
        "nomem" -> OutOfMemoryError("no room for the new build")
        "crash", "oom_kill" -> UpdateOutcomes.Died(p)
        "io" -> RecognizerException.StorageFailed("a write failed", java.io.IOException("EIO"))
        "quota" -> RecognizerException.StorageFull(100_000_000, 1_000)
        "keystore" -> RecognizerException.StorageFailed("the install key store", java.security.KeyStoreException("keystore"))
        "locked_storage" -> RecognizerException.StorageFailed("the app's storage before the first unlock", java.io.IOException("locked"))
        "cancelled" -> kotlinx.coroutines.CancellationException("cancelled")
        "closed_under_trial" -> RecognizerException.SessionClosed()
        else -> throw AssertionError("platform $p")
    }
}
