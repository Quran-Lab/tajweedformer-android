package ai.quranlab.tajweedformer.core

import ai.quranlab.tajweedformer.Ed25519
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.cloud.HostNames
import ai.quranlab.tajweedformer.cloud.OpChain
import ai.quranlab.tajweedformer.cloud.b64urlDecode
import java.io.File

/**
 * Contract section 40 (`sdk_4.0.0/ATTEST_40.md`, SDK 4.0.5) as `tools/attest40.py` writes it: the closed set of checks
 * a rejected answer names (40.5), the attestation's retry policy (40.2: [classify], [background], [InCall], [named]),
 * the time a lease is renewed from (40.4, [renewDue]). The cause chain (40.6) is [OpChain]'s. The production code calls
 * these functions, and the tests replay `vectors40/attest_40.json` on the same ones.
 */
internal object Attest40 {
    // ------------------------------------------------------------------ 40.5 the checks

    /** Every check, by route, in the order the SDK applies them (`checks` of the vectors). */
    val CHECKS: List<String> = listOf(
        "not_json",
        "schema:v", "schema:lease", "schema:iat", "schema:exp", "schema:refresh_after", "schema:base", "base_host",
        "format_version", "signature", "install_mismatch", "release_mismatch", "build_mismatch", "key_id", "model_mismatch",
        "expired_on_arrival", "outer_tag", "inner_tag", "site_mismatch", "node_cert_format", "node_cert_signature", "node_cert_kid",
        "node_cert_tier", "node_cert_window", "node_life", "unwrap", "lease_detail", "manifest", "core",
        "schema:challenge",
        "schema:token", "schema:install_cert", "cert_format", "cert_signature", "cert_install",
        "size", "range_mismatch", "content_range", "short_range", "no_bytes", "status",
    )

    /** The checks that take `:<n>` or `:<status name>`. */
    val PREFIXED: Set<String> = setOf("lease_detail", "core")

    /** qlcore.h's QLC_D_LEASE_* to its check (the Core's `qlc_lease_accept`, 40.5). */
    val LEASE_DETAILS: Map<Int, String> = mapOf(1 to "format_version", 2 to "signature", 3 to "install_mismatch", 4 to "release_mismatch",
        5 to "build_mismatch", 6 to "key_id", 7 to "model_mismatch", 8 to "expired_on_arrival", 10 to "outer_tag", 11 to "inner_tag",
        12 to "site_mismatch", 13 to "node_cert_format", 14 to "node_cert_signature", 15 to "node_cert_kid", 16 to "node_cert_tier",
        17 to "node_cert_window", 18 to "node_life", 32 to "unwrap")

    private val STATUS_NAMES = mapOf(-1 to "arg", -2 to "nomem", -3 to "storage", -10 to "keystore", -11 to "busy", -7 to "file", -8 to "engine")

    /**
     * The check a failed `qlc_lease_accept` names, from its status and `qlc_detail`. The Core answers a lease whose
     * anchor is at or past its `exp` QLC_E_NEEDS_CONNECTION with QLC_D_LEASE_EXPIRED, a lease the key store cannot
     * unwrap QLC_E_KEYSTORE with QLC_D_LEASE_UNWRAP, and every other refusal of the lease QLC_E_LEASE with its detail.
     */
    fun coreAccept(status: Int, detail: Int): String {
        if ((status == Core.E_LEASE || status == Core.E_NEEDS_CONNECTION || status == Core.E_KEYSTORE) && detail in LEASE_DETAILS) return LEASE_DETAILS.getValue(detail)
        if (status == Core.E_LEASE || status == Core.E_NEEDS_CONNECTION) return "lease_detail:$detail"
        if (status == Core.E_MANIFEST) return "manifest"
        return STATUS_NAMES[status]?.let { "core:$it" } ?: "core:${Math.abs(status)}"
    }

    private val B64URL = Regex("^[A-Za-z0-9_-]*$")
    private val CHALLENGE = Regex("^c1\\.[0-9]{10}\\.[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{22}$")

    /** The body as JSON (any JSON value), or [NOT_JSON]: a captive portal's or an edge's page. */
    private val NOT_JSON = Any()

    private fun json(body: ByteArray): Any? = try { Json.parse(String(body, Charsets.UTF_8)) } catch (_: Exception) { NOT_JSON }

    /** A JSON integer (JSON has one number type: one written with no fraction). */
    private fun isInt(v: Any?): Boolean = v is Double && !v.isNaN() && !v.isInfinite() && v == Math.floor(v)

    private fun b64urlLen(s: Any?): Int? {
        if (s !is String || !B64URL.matches(s) || s.length % 4 == 1) return null
        return s.length * 3 / 4
    }

    /** The first check a 200 of POST /v1/model-key fails before the Core sees its lease (18.4.5, 28.4), or null. */
    fun leaseAnswer(body: ByteArray): String? {
        val o = json(body)
        if (o === NOT_JSON) return "not_json"
        if (o !is Map<*, *> || o["v"] != 1.0) return "schema:v"
        val n = b64urlLen(o["lease"])
        if (n == null || n == 0 || n > 4096) return "schema:lease"
        for (k in listOf("iat", "exp", "refresh_after")) if (!isInt(o[k])) return "schema:$k"
        val b = o["base"] as? String
        if (b == null || b.isEmpty() || b.any { it.code !in 0x21..0x7e } || '\\' in b || !b.startsWith("https://") || !b.endsWith("/") ||
            '/' !in b.substring(8) || b.substring(8).indexOf('/') == 0) return "schema:base"
        val host = b.substring(8, b.indexOf('/', 8))
        // 28.4's rule for a base: its length, no `..`, no query, fragment or user, no port, a host of the allow-list
        if (b.toByteArray(Charsets.UTF_8).size !in 9..511 || ".." in b || b.any { it in "?#@" } || ':' in host ||
            !HostNames.allowed(host.lowercase())) return "base_host"
        return null
    }

    /** GET /v1/attest/challenge: the challenge in the strict form `c1.<10 digits>.<22>.<22>`. */
    fun challenge(body: ByteArray): String? {
        val o = json(body)
        if (o === NOT_JSON) return "not_json"
        if (o !is Map<*, *> || (o["challenge"] as? String)?.let { CHALLENGE.matches(it) } != true) return "schema:challenge"
        return null
    }

    /** A 200 of POST /v1/attest ([installKeys]: sent with install keys, the certificate is needed too) or of /v1/attest/assert. */
    fun token(body: ByteArray, installKeys: Boolean): String? {
        val o = json(body)
        if (o === NOT_JSON) return "not_json"
        if (o !is Map<*, *> || (o["token"] as? String)?.startsWith("qlt_") != true) return "schema:token"
        if (installKeys && o["install_cert"] !is String) return "schema:install_cert"
        return null
    }

    /** The certificate's checks in the SDK's order (18.4.3): its form, its signature, its install hash. */
    fun cert(formOk: Boolean, signatureOk: Boolean, installOk: Boolean): String? = when {
        !formOk -> "cert_format"
        !signatureOk -> "cert_signature"
        !installOk -> "cert_install"
        else -> null
    }

    /** The 13 lines of 18.4.3, in their order, after the first. */
    private val CERT_FIELDS = listOf("app", "platform", "key", "install", "sign", "att", "hw", "iat", "exp", "recheck", "batch", "digest")

    /**
     * An install certificate the attest answered (18.4.3): two base64url parts whose text is the 13 lines of 18.4.3, signed
     * by one of [keys] (the Ed25519 keys the SDK pins; null: not checked here), for the install hash [installHex]. The
     * check it fails, or null.
     */
    fun certCheck(encoded: String?, keys: List<ByteArray>?, installHex: String): String? {
        val parts = encoded?.trim()?.split('.') ?: return "cert_format"
        val text = if (parts.size == 2 && parts.all { it.isNotEmpty() && B64URL.matches(it) }) {
            try { b64urlDecode(parts[0]) } catch (_: Exception) { null }
        } else null
        val lines = text?.let { String(it, Charsets.UTF_8).split('\n') }
        val formOk = lines != null && lines.size == 14 && lines[13].isEmpty() && lines[0] == InstallCert.FIRST_LINE &&
            CERT_FIELDS.withIndex().all { (i, f) -> lines[i + 1].startsWith("$f ") }
        if (!formOk) return cert(false, false, false)
        val sig = try { b64urlDecode(parts[1]) } catch (_: Exception) { ByteArray(0) }
        val sigOk = keys == null || keys.any { k -> try { Ed25519.verify(k, text!!, sig) } catch (_: Exception) { false } }
        val installOk = lines!![4] == "install $installHex"
        return cert(true, sigOk, installOk)
    }

    // ------------------------------------------------------------------ 40.2 the retry policy

    const val IN_CALL_TRIES = 3
    val IN_CALL_WAITS = doubleArrayOf(1.0, 3.0)
    const val IN_CALL_WALL = 20.0
    const val DRAW_MIN = 0.5
    const val DRAW_MAX = 1.5
    const val BG_BASE = 30L
    const val BG_CAP = 3600L
    const val APPLE_FLOOR = 60L
    const val PATH_DELAY_MAX_S = 3.0
    const val PATH_MIN_GAP_S = 60L
    const val HOLD_BASE = 3600L
    const val HOLD_CAP = 86_400L
    const val NAMED_AFTER = 86_400L
    const val NAMED_MIN_TRIES = 6

    private val APPLE_TRANSIENT = setOf("serverUnavailable")
    private val APPLE_NEW_KEY = setOf("invalidKey", "invalidInput")
    private val APPLE_UNSUPPORTED = setOf("featureUnsupported")
    val PLAY_TRANSIENT = setOf("NETWORK_ERROR", "GOOGLE_SERVER_UNAVAILABLE", "CLIENT_TRANSIENT_ERROR", "INTERNAL_ERROR", "CANNOT_BIND_TO_SERVICE")

    /** Play's quota (shared by every app through Quran Lab's Cloud project; 18.4.8: a quota never decides a lease): a slow
     *  down, never asked again inside the call, and the named path `play_unavailable` at once ([named]). */
    val PLAY_QUOTA = setOf("TOO_MANY_REQUESTS")
    val PLAY_UNSUPPORTED = setOf("API_NOT_AVAILABLE", "PLAY_STORE_NOT_FOUND", "PLAY_SERVICES_NOT_FOUND", "PLAY_STORE_ACCOUNT_NOT_FOUND",
        "PLAY_STORE_VERSION_OUTDATED", "PLAY_SERVICES_VERSION_OUTDATED", "APP_NOT_INSTALLED")
    private val JUDGED_ERRORS = setOf("attestation_failed", "team_mismatch", "attest_key_revoked", "lease_integrity_failed")
    private val NEW_KEY_ERRORS = setOf("attest_key_unknown", "assertion_failed")

    /** The classes that are retried by the background (40.2 item 4) and count in its row. */
    val TRANSIENT = setOf("transient", "transient_apple", "slow_down")

    /**
     * One failure of the attestation (a request, App Attest, Key Attestation, Play Integrity): [kind] `no_answer`,
     * `timeout`, `http`, `invalid_answer`, `apple`, `play` or `keystore`; [status] and [error] of an HTTP answer; [code] of
     * a platform's failure.
     */
    data class Failure(val kind: String, val status: Int? = null, val error: String? = null, val code: String? = null)

    /** The class of one failure of the attestation (40.2 item 2). */
    fun classify(@Suppress("UNUSED_PARAMETER") platform: String, f: Failure): String {
        when (f.kind) {
            "no_answer", "timeout", "invalid_answer" -> return "transient"
            "apple" -> return when (f.code) {
                in APPLE_TRANSIENT -> "transient_apple"
                in APPLE_NEW_KEY -> "new_key"
                in APPLE_UNSUPPORTED -> "unsupported"
                else -> "judged"
            }
            "play" -> return when (f.code) {
                in PLAY_TRANSIENT -> "transient"
                in PLAY_QUOTA -> "slow_down"
                in PLAY_UNSUPPORTED -> "unsupported"
                else -> "judged"
            }
            // Key Attestation on the device: StrongBox unavailable takes the TEE (a new key), a provider failure is the
            // device's moment, no attestation support at all is the unsupported path
            "keystore" -> return when (f.code) {
                "strongbox_unavailable" -> "new_key"
                "no_attestation" -> "unsupported"
                else -> "transient"
            }
        }
        val s = f.status
        val e = f.error
        return when {
            s == 429 -> "slow_down"
            s == null || s >= 500 || s in 200..299 -> "transient"
            e == "challenge_invalid" -> "transient"
            e in NEW_KEY_ERRORS -> "new_key"
            e in JUDGED_ERRORS -> "judged"
            else -> "refusal"
        }
    }

    /**
     * Seconds from a failure of class [cls] to the next background try (40.2 item 4). [failures]: the transient ones in
     * a row, this one included; [judged]: the judged ones in a row (SDK 4.0.2's hold); [draw] in [DRAW_MIN, DRAW_MAX];
     * [retryAfter]: a 429's or a 503's Retry-After, 1 to 21600 s, else 0. Null: no background try.
     */
    fun background(cls: String, failures: Int, draw: Double, retryAfter: Int = 0, judged: Int = 0): Long? {
        if (cls == "new_key") return 0
        if (cls == "unsupported" || cls == "refusal") return null
        if (cls == "judged") return minOf(HOLD_CAP, HOLD_BASE shl minOf(20, maxOf(0, judged - 1)))
        val base = minOf(BG_BASE shl minOf(20, maxOf(0, failures - 1)), BG_CAP)
        // Python's round(): half to even
        var w = Math.rint(base * draw).toLong()
        if (cls == "transient_apple") w = maxOf(w, APPLE_FLOOR)
        if (retryAfter in 1..21_600) w = maxOf(w, retryAfter.toLong())
        return w
    }

    /**
     * The tries inside one call of the app or one lease attempt (40.2 item 3), as a plan the caller steps through:
     * [started] at each try's start, then [after] with the class the try ended with (null: attested) and the seconds
     * since the first try's start. The step says to try again after a wait (0: at once, a new key), to wait for the
     * network (the platform says it is down) at most that long, or that the call ends with its outcome: `attested`,
     * `pending` (the background takes over), or the class that ended it (`judged`, `unsupported`, `refusal`).
     */
    class InCall(private val maxTries: Int = IN_CALL_TRIES) {
        val starts = ArrayList<Double>()
        private var newKeys = 0

        sealed class Step {
            data class Done(val outcome: String) : Step()
            data class Wait(val seconds: Double) : Step()
            data class UntilNetwork(val atMostSeconds: Double) : Step()
        }

        fun started(t: Double) {
            starts += Math.round(t * 1000) / 1000.0
        }

        /** [backAt]: when the network is known to come back (the vectors); [offline]: the platform says it is down now. */
        fun after(cls: String?, t: Double, draw: () -> Double, offline: Boolean = false, backAt: Double? = null): Step {
            if (cls == null) return Step.Done("attested")
            if (cls == "new_key") {
                newKeys++
                // a new key at once, once per attempt; it counts as a try
                return if (newKeys > 1) Step.Done("judged") else if (starts.size >= maxTries) Step.Done("pending") else Step.Wait(0.0)
            }
            if (cls == "judged" || cls == "unsupported" || cls == "refusal") return Step.Done(cls)
            if (cls == "slow_down" || starts.size >= maxTries) return Step.Done("pending")
            var wait = IN_CALL_WAITS[minOf(starts.size, IN_CALL_WAITS.size) - 1] * draw()
            if (backAt != null && backAt > t) wait = backAt - t
            else if (backAt == null && offline) return if (t >= IN_CALL_WALL) Step.Done("pending") else Step.UntilNetwork(IN_CALL_WALL - t)
            if (t + wait > IN_CALL_WALL) return Step.Done("pending")
            return Step.Wait(wait)
        }
    }

    /** The vectors' `in_call`: [failures] the class each try ended with, [draws] one per wait, [pathBackAt], [elapsed]. */
    fun inCall(failures: List<String?>, draws: List<Double>, pathBackAt: Double?, elapsed: List<Double>?): Pair<List<Double>, String> {
        val plan = InCall()
        val d = draws.iterator()
        var t = 0.0
        for ((i, cls) in failures.withIndex()) {
            plan.started(t)
            t += elapsed?.get(i) ?: 0.0
            when (val s = plan.after(cls, t, { d.next() }, backAt = pathBackAt)) {
                is InCall.Step.Done -> return plan.starts to s.outcome
                is InCall.Step.Wait -> t += s.seconds
                is InCall.Step.UntilNetwork -> return plan.starts to "pending"
            }
        }
        return plan.starts to "pending"
    }

    /** One failure of the attestation since the last success: when, its class, whether Quran Lab answered, the
     *  platform's own service that failed (`apple`, `play`) or null. */
    data class Past(val atS: Long, val cls: String, val answered: Boolean, val service: String?)

    /** 40.3: the unattested path a platform service that keeps failing gives, or null. */
    fun named(platform: String, history: List<Past>): String? {
        val want = if (platform == "ios" || platform == "macos") "apple" else "play"
        // Play over its quota: at once (18.4.8, a quota never decides a lease)
        if (want == "play" && history.any { it.service == "play" && it.cls == "slow_down" }) return "play_unavailable"
        val svc = history.filter { it.service == want && (it.cls == "transient" || it.cls == "transient_apple") }
        if (svc.size < NAMED_MIN_TRIES || svc.last().atS - svc.first().atS < NAMED_AFTER) return null
        // nothing answered at all: the device is offline, not the service down
        if (history.none { it.answered }) return null
        return if (want == "apple") "apple_unavailable" else "play_unavailable"
    }

    /** The named unattested paths (40.3), the closed set; Android names `unsupported` and `play_unavailable`. */
    val UNATTESTED = listOf("unsupported", "extension", "no_team", "apple_unavailable", "play_unavailable")

    /** The 40.3 names a lease request carries as `unattested` (with an `att none` certificate only). */
    val SENT_UNATTESTED = setOf("unsupported", "play_unavailable")

    // ------------------------------------------------------------------ 40.2 item 1: the order, by what the lease needs

    /**
     * What one lease attempt does (`plans` in the vectors): [required] the config's `attest: "required"`; [inCall] how the
     * certificate's attestation ended inside the call (`attested`, `pending`: the background takes over, `judged`,
     * `unsupported`). The certificate the lease is asked with (`attested`, `none`, or null: no lease asked), and whether
     * the attestation stays owed.
     */
    fun plan(required: Boolean, inCall: String): Pair<String?, Boolean> = when (inCall) {
        "attested" -> "attested" to false
        "pending" -> (if (required) null else "none") to true
        // judged (4.0.2's hold) or unsupported (40.3): unattested for good, as before
        else -> "none" to false
    }

    /** The tries inside the call (40.2 items 1 and 3): item 3's patient ones where the config requires the attestation,
     *  else one, with no wait. */
    fun inCallTries(required: Boolean): Int = if (required) IN_CALL_TRIES else 1

    // ------------------------------------------------------------------ 40.2 item 10: the upgrade never loses the lease

    /** What one upgrade try of a capped install leaves (`upgrades` in the vectors). */
    data class Upgrade(val inForce: String, val key: String, val owed: Boolean, val nextKept: Boolean)

    /**
     * [modelOpen] a take in progress; [attestation] `attested` or another class (40.2 item 2); [lease] how the full lease
     * request with the attested certificate ended: `accepted` (the Core took it), `unreachable`, `refused` (the API's own
     * refusal), `core_refused` (a 2xx whose lease the Core does not accept). The lease in force (`capped`, `full`), the
     * install key in force (`old`, `new`), whether the upgrade stays owed, whether the next key and its certificate are
     * kept for the next try.
     */
    fun upgrade(modelOpen: Boolean, attestation: String, lease: String?): Upgrade = when {
        modelOpen -> Upgrade("capped", "old", true, false)
        attestation != "attested" -> Upgrade("capped", "old", true, false)
        lease == "accepted" -> Upgrade("full", "new", false, false)
        else -> Upgrade("capped", "old", true, true)
    }

    // ------------------------------------------------------------------ 40.4 renewing early

    /** The time (the Core's clock, unix seconds) from which a new lease is asked for by itself: the server's
     *  refresh_after, or the lease's half-life when that comes first; [iat] null: refresh_after alone. */
    fun renewDue(iat: Long?, exp: Long, refreshAfter: Long): Long {
        if (iat == null || exp <= iat) return refreshAfter
        return minOf(refreshAfter, iat + (exp - iat) / 2)
    }

    // ------------------------------------------------------------------ the challenge

    /** A challenge's own end, `c1.<exp>`, in unix seconds, or null when it is not in the strict form. */
    fun challengeExp(c: String?): Long? = c?.takeIf { CHALLENGE.matches(it) }?.substring(3, 13)?.toLongOrNull()

    /** 40.2 item 5: a kept attestation is sent again while its challenge is fresh, its end at least 30 s ahead. */
    fun fresh(c: String?, nowS: Long): Boolean = challengeExp(c)?.let { it - nowS >= 30 } == true
}

/**
 * What an install keeps of its attestation across launches (40.2 item 5), in `<storage>/core/attest.json`: the
 * attestation owed and why (`cert`: none in force or ended; `cert_invalid`: `401 install_cert_invalid`; `release`:
 * 24.14 item 5; `required`: `403 lease_attestation_required`), the transient failures in a row and the next background
 * try (wall clock; read back as 18.4.7.3's row, more than 6 hours ahead is now), the judged hold, the 40.3 name or
 * `judged` of an install that went on unattested, the key made for the attestation and not yet judged (its alias in the
 * key store), its challenge, its install hash and the Play token made for them, and the failures since the last success
 * (for [Attest40.named]). Read once, written whole after every change.
 */
internal class AttestState(private val file: File, private val clock: () -> Long) {
    var pending = false
    var owedFor: String? = null
    var n = 0
    var nextTryMs = 0L
    var judged = 0
    var holdUntilMs = 0L
    var why: String? = null
    var keyAlias: String? = null
    var challenge: String? = null
    var install: String? = null
    var play: String? = null
    val history = ArrayList<Attest40.Past>()

    init {
        load()
    }

    private fun load() {
        val o = try { Json.parse(file.readText()) as? Map<*, *> } catch (_: Exception) { null } ?: return
        fun l(k: String) = (o[k] as? Double)?.toLong() ?: 0L
        pending = o["pending"] == true
        owedFor = o["for"] as? String
        n = l("n").toInt().coerceIn(0, 10_000)
        val now = clock()
        // 18.4.7.3's row: a time more than 6 hours ahead (the clock was moved) is now
        nextTryMs = l("next_try_ms").let { if (it - now > 6 * 3_600_000L) now else it }
        judged = l("judged").toInt().coerceIn(0, 100)
        holdUntilMs = l("hold_until_ms").let { if (it - now > Attest40.HOLD_CAP * 1000) now else it }
        why = o["why"] as? String
        keyAlias = o["key"] as? String
        challenge = o["challenge"] as? String
        install = o["install"] as? String
        play = o["play"] as? String
        (o["history"] as? List<*>)?.forEach { x ->
            val h = x as? List<*> ?: return@forEach
            val at = (h.getOrNull(0) as? Double)?.toLong() ?: return@forEach
            history += Attest40.Past(at, h.getOrNull(1) as? String ?: return@forEach, h.getOrNull(2) == true, h.getOrNull(3) as? String)
        }
    }

    fun save() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(Json.write(linkedMapOf("v" to 1, "pending" to pending, "for" to owedFor, "n" to n, "next_try_ms" to nextTryMs,
                "judged" to judged, "hold_until_ms" to holdUntilMs, "why" to why, "key" to keyAlias, "challenge" to challenge,
                "install" to install, "play" to play,
                "history" to history.map { listOf(it.atS, it.cls, it.answered, it.service) })))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        } catch (_: Exception) {
        }
    }

    /** One failure more since the last success (at most [HISTORY] kept, the first service failure among them). */
    fun failed(p: Attest40.Past) {
        history += p
        while (history.size > HISTORY) history.removeAt(1)
    }

    fun forgetKey() {
        keyAlias = null
        challenge = null
        install = null
        play = null
    }

    companion object {
        const val HISTORY = 128
    }
}
