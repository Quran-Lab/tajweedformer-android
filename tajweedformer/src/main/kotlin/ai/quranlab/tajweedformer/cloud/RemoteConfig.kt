package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Ed25519
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.ManifestVerifier
import java.io.File

/**
 * Quran Lab's signed config (docs/platform-client.md section 3), parsed after its signature checked out.
 * Unknown fields and flags are ignored. SDK 3.0 reads `inference.context` (the portal's Response time) and never the
 * `tajweed` block, which the server keeps sending for 2.x SDKs.
 */
internal class RemoteConfig internal constructor(val raw: Map<String, Any?>, val body: ByteArray) {
    val app: String? get() = raw["app"] as? String
    val channel: String? get() = raw["channel"] as? String
    val issuedAt: Long get() = (raw["issued_at"] as? Double)?.toLong() ?: 0
    val expiresAt: Long get() = (raw["expires_at"] as? Double)?.toLong() ?: 0
    val flags: Flags = Flags.parse(raw["flags"])

    /** The model to load: `{model, model_id, folder, revision, version, source}` and, for SDK 4.0, `key_id`; or null. */
    @Suppress("UNCHECKED_CAST")
    val recommended: Map<String, Any?>? get() = raw["recommended"] as? Map<String, Any?>

    /** The build to download (the config's `revision`: 40 hex, the start of the SHA-256 of the build's signed manifest). */
    val recommendedRevision: String? get() = recommended?.get("revision") as? String

    /** The model version the build is of (`x.y.z`), or null when the config does not name a valid one. */
    val recommendedVersion: String? get() = (recommended?.get("version") as? String)?.takeIf { ai.quranlab.tajweedformer.ModelManifest.isVersion(it) }

    /**
     * `inference.context`: the context the portal chose for this app (its Response time setting), or null. The app's
     * own choice wins over it, and a context the model build does not ship is ignored
     * ([ai.quranlab.tajweedformer.Recognizer.resolveContext]).
     */
    val inferenceContext: String? get() = ((raw["inference"] as? Map<*, *>)?.get("context") as? String)?.takeIf { it.isNotEmpty() }

    /**
     * `share_ask` (SHARE_ASK_40 20.3): at the top level of a 4.0 config, never in `flags`; as it came (null when
     * absent), read field by field by [ai.quranlab.tajweedformer.sharing.ShareAsk.resolveConfig].
     */
    val shareAsk: Any? get() = raw["share_ask"]

    /**
     * SDK 4.0.5: `attest: "required"` at the top level, where the lease
     * route refuses an unattested certificate of this SDK: the install attests before it leases. Any other value, or none,
     * is none (never a config failure): the lease is asked at once and the attestation follows in the background.
     */
    val attestRequired: Boolean get() = raw["attest"] == "required"

    /** `flags.min_sdk`: the oldest SDK version the server serves this app's platform, when it sets one. */
    val minSdk: String? get() = ((raw["flags"] as? Map<*, *>)?.get("min_sdk") as? String)?.takeIf { ai.quranlab.tajweedformer.ModelManifest.isVersion(it) }

    /** The version of a pin the server could not serve (`pin: {version, status: "unavailable"}`), else null. */
    val pinUnavailable: String?
        get() {
            val p = raw["pin"] as? Map<*, *> ?: return null
            return if (p["status"] == "unavailable") p["version"] as? String else null
        }

    /**
     * The key id of the recommended build, or null. The 4.0 config names no folder for models (no `base`): the lease answer does.
     */
    val recommendedKeyId: String? get() = (recommended?.get("key_id") as? String)?.takeIf { KEY_ID.matches(it) }

    @Suppress("UNCHECKED_CAST")
    val denylist: List<Map<String, Any?>> get() = (raw["denylist"] as? List<Any?>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()

    /** The deny-list row matching this install, whose `backend_forced` the SDK must use. */
    fun denyRule(platform: String, osVersion: String, deviceClass: String, sdkVersion: String, modelRevision: String?): Map<String, Any?>? =
        denylist.firstOrNull { r ->
            match(r["platform"], platform) && match(r["os_version"], osVersion) && match(r["device_class"], deviceClass) &&
                match(r["sdk_version"], sdkVersion) && match(r["model_revision"], modelRevision ?: "")
        }

    private fun match(pattern: Any?, value: String): Boolean {
        val p = pattern as? String ?: return true
        return when {
            p == "*" -> true
            p.endsWith("*") -> value.startsWith(p.dropLast(1))
            else -> p == value
        }
    }

    fun expired(nowSec: Long): Boolean = expiresAt <= nowSec

    /**
     * The first `accel_deny` rule that keeps [v]'s accelerator off, or null. Every match field is a pattern (`*`,
     * `prefix*` or exact) against the values the SDK puts in its incident reports; `os_build`, `device_model`, `chip`
     * and `delegate` may be absent (any); `accelerator` is the kind (`ane`, `gpu`, `npu` or `*`); a rule whose `until`
     * (unix seconds) has passed is ignored; a malformed rule (a missing required field, a field that is not a string,
     * a non-numeric `until`) is skipped on its own.
     */
    fun accelDenyRule(v: AccelValues, nowSec: Long): Map<String, Any?>? {
        @Suppress("UNCHECKED_CAST")
        val rules = (raw["accel_deny"] as? List<Any?>)?.mapNotNull { it as? Map<String, Any?> } ?: return null
        val kind = v.accelerator.substringBefore(':')
        for (r in rules) {
            val required = listOf("platform" to v.platform, "os_version" to v.osVersion, "device_class" to v.deviceClass,
                "accelerator" to kind, "model_revision" to v.modelRevision, "sdk_version" to v.sdkVersion)
            val optional = listOf("os_build" to v.osBuild, "device_model" to v.deviceModel, "chip" to v.chip, "delegate" to v.delegate)
            if (required.any { (k, _) -> r[k] !is String } || optional.any { (k, _) -> r.containsKey(k) && r[k] !is String }) continue
            val until = r["until"]
            if (until != null && until !is Double) continue
            if (until is Double && until <= nowSec) continue
            if (required.all { (k, x) -> match(r[k], x) } && optional.all { (k, x) -> !r.containsKey(k) || match(r[k], x ?: "") }) return r
        }
        return null
    }

    /** What an `accel_deny` rule is matched against (the incident reports' values). */
    data class AccelValues(
        val platform: String, val osVersion: String, val deviceClass: String, val sdkVersion: String, val modelRevision: String,
        /** `ane`, `gpu` or `npu:<soc>` (matched by its kind). */
        val accelerator: String,
        val osBuild: String? = null, val deviceModel: String? = null, val chip: String? = null,
        /** `<name>/<version>`. */
        val delegate: String? = null,
    )

    /** `sdk_latest`: the newest SDK Quran Lab publishes, or null when absent or malformed (ignored without an error). */
    val sdkLatest: SdkLatest? get() = SdkLatest.parse(raw["sdk_latest"])

    /** `sdk_latest` of the signed config: `{"version", "severity", "url"}`. */
    data class SdkLatest(val version: String, val severity: String, val url: String) {
        /** Whether [version] is newer than [running] (dotted numbers; anything else is never newer). */
        fun newerThan(running: String): Boolean = newer(version, running)

        companion object {
            private val DOTTED = Regex("^\\d{1,9}(\\.\\d{1,9})*$")

            @JvmStatic
            fun parse(v: Any?): SdkLatest? {
                val m = v as? Map<*, *> ?: return null
                val version = (m["version"] as? String)?.takeIf { DOTTED.matches(it) } ?: return null
                val severity = (m["severity"] as? String)?.takeIf { Regex("^[A-Za-z_-]{1,32}$").matches(it) } ?: return null
                val url = (m["url"] as? String)?.takeIf { it.length <= 512 && Regex("^https://\\S+$").matches(it) } ?: return null
                return SdkLatest(version, severity, url)
            }

            /** [a] newer than [b], both dotted numbers (missing parts are 0); false when either is not one. */
            @JvmStatic
            fun newer(a: String, b: String): Boolean {
                if (!DOTTED.matches(a) || !DOTTED.matches(b)) return false
                val x = a.split('.').map { it.toLong() }
                val y = b.split('.').map { it.toLong() }
                for (i in 0 until maxOf(x.size, y.size)) {
                    val p = x.getOrElse(i) { 0 }
                    val q = y.getOrElse(i) { 0 }
                    if (p != q) return p > q
                }
                return false
            }
        }
    }

    /** `flags`: booleans default to true when absent, `upload_trust` per platform. */
    class Flags(
        val analytics: Boolean = true,
        val issues: Boolean = true,
        /** Absent: the server's default (production: false, nobody uploads). */
        val contributions: Boolean? = null,
        val uploadTrust: Map<String, String> = emptyMap(),
        val cappedLimits: Map<String, Any?> = emptyMap(),
        /**
         * `share_join_ms` (SDK 2.0.3): how long a shared recording stays open for the next take, in ms. A whole number
         * 0 to 60000 (SDK 4.0, section 23; 3.x: 0 to 10000); absent or anything else 3000; 0 never joins takes.
         */
        val shareJoinMs: Int = ai.quranlab.tajweedformer.sharing.TakeJoin.DEFAULT_WINDOW_MS,
        /**
         * `play_integrity_project_number` (SDK 3.1.0, SPEC 15.4): Quran Lab's Google Cloud project number for Play
         * Integrity, a string of decimal digits. Absent or anything else: null, and the SDK asks Play for no integrity
         * token at all.
         */
        val playIntegrityProjectNumber: Long? = null,
        /** SDK 4.0 (17.1): `recited` (absent or true: the SDK counts the recited ayahs itself; false: only the app's
         *  reports count) and `recited_twins` (absent or true: the context rule's copy exception in another surah). */
        val recited: Boolean = true,
        val recitedTwins: Boolean = true,
        /** SDK 4.0 (17.8, 17.9): `metrics`, group to boolean, absent = on: juz, hours, lengths, learner, repeats, health, judged. */
        val metrics: Map<String, Boolean> = emptyMap(),
        /** SDK 4.0 (SHARING_40 19.3): `share_flac`, true only: a recording captured at a rate other than 48000 is
         *  shared lossless (Ogg FLAC at its capture rate); absent or anything else: Opus as before. */
        val shareFlac: Boolean = false,
        /** SDK 4.0: `accel_min_speedup`, the speedup (CPU median chunk ms / accelerator median) a build needs to be
         *  promoted after its golden test, as a JSON number; [ai.quranlab.tajweedformer.core.AcceleratorSpeed.minSpeedup]
         *  makes missing, below 1.0 or not finite 1.0. */
        val accelMinSpeedup: Double? = null,
        /** SDK 4.0.5: `download_split`, the switch of two hosts for one model file; absent or malformed:
         *  share 0 (counted only). */
        val downloadSplit: ai.quranlab.tajweedformer.DownloadSplit = ai.quranlab.tajweedformer.DownloadSplit.OFF,
        /** SDK 4.0.5: `live_promotion` as sent, null when absent. Only `false` turns live promotion off
         *  ([ai.quranlab.tajweedformer.core.LiveDecide.configValue]); the server sends nothing else. */
        val livePromotion: Any? = null,
    ) {
        /** Whether a group of 17.8 or 17.9 is on. */
        fun metric(group: String): Boolean = metrics[group] != false

        /** The tier for a platform: the flag, else the documented default (`attested` for android). */
        fun trust(platform: String): String = uploadTrust[platform] ?: when (platform) {
            "web" -> "off"
            else -> "attested"
        }

        companion object {
            /** A project number: decimal digits (Google's are 12; a Long holds 18). */
            private val DIGITS = Regex("^[0-9]{1,18}$")

            @Suppress("UNCHECKED_CAST")
            fun parse(v: Any?): Flags {
                val m = v as? Map<String, Any?> ?: return Flags()
                val trust = (m["upload_trust"] as? Map<String, Any?>)?.mapNotNull { (k, x) ->
                    (x as? String)?.takeIf { it in setOf("off", "capped", "attested") }?.let { k to it }
                }?.toMap() ?: emptyMap()
                return Flags(
                    analytics = m["analytics"] as? Boolean ?: true,
                    issues = m["issues"] as? Boolean ?: true,
                    contributions = m["contributions"] as? Boolean,
                    uploadTrust = trust,
                    cappedLimits = m["capped_limits"] as? Map<String, Any?> ?: emptyMap(),
                    shareJoinMs = ai.quranlab.tajweedformer.sharing.TakeJoin.window(m["share_join_ms"]),
                    playIntegrityProjectNumber = (m[ModelGate.PLAY_INTEGRITY_FLAG] as? String)?.takeIf { DIGITS.matches(it) }?.toLongOrNull(),
                    recited = m["recited"] as? Boolean ?: true,
                    recitedTwins = m["recited_twins"] as? Boolean ?: true,
                    metrics = (m["metrics"] as? Map<String, Any?>)?.mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }?.toMap() ?: emptyMap(),
                    shareFlac = m["share_flac"] == true,
                    accelMinSpeedup = (m["accel_min_speedup"] as? Number)?.toDouble(),
                    downloadSplit = ai.quranlab.tajweedformer.DownloadSplit.parse(m["download_split"]),
                    livePromotion = m["live_promotion"],
                )
            }
        }
    }

    companion object {
        /** The key id of a raw 32-byte Ed25519 public key: the first 8 bytes of its SHA-256, hex. */
        @JvmStatic
        /** A build's key id as the config and the manifest name it: 32 lower-case hex. */
        private val KEY_ID = Regex("^[0-9a-f]{32}$")

        fun keyId(publicKey: ByteArray): String = sha256(publicKey).copyOf(8).hex()

        /**
         * Verifies a config answer in the spec's order: the key id is pinned, the Ed25519 signature
         * covers the exact body bytes, `v` is 1 and `expires_at` is in the future. Throws
         * [ConfigRejected] naming the first failure.
         */
        @JvmStatic
        fun verify(body: ByteArray, signatureHeader: String?, keyIdHeader: String?, trustedKeys: List<ByteArray>, nowSec: Long): RemoteConfig {
            val key = trustedKeys.firstOrNull { keyId(it) == keyIdHeader } ?: throw ConfigRejected("unknown key id $keyIdHeader")
            val sig = signatureHeader?.removePrefix("ed25519=")?.takeIf { signatureHeader.startsWith("ed25519=") }
                ?: throw ConfigRejected("no ed25519 signature")
            val raw = try { b64urlDecode(sig) } catch (_: IllegalArgumentException) { throw ConfigRejected("signature is not base64url") }
            if (raw.size != 64 || !Ed25519.verify(key, body, raw)) throw ConfigRejected("signature does not verify")
            @Suppress("UNCHECKED_CAST")
            val o = try { Json.parse(String(body, Charsets.UTF_8)) as? Map<String, Any?> } catch (_: Exception) { null }
                ?: throw ConfigRejected("body is not a JSON object")
            if (o["v"] != 1.0) throw ConfigRejected("v is not 1")
            val c = RemoteConfig(o, body)
            if (c.expired(nowSec)) throw ConfigRejected("expired")
            return c
        }
    }
}

internal class ConfigRejected(message: String) : Exception(message) {
    /** The error report's reason: `expired`, `parse` (not a JSON object, not `v` 1), else `signature`. */
    val reason: String get() = when {
        message == "expired" -> "expired"
        message == "body is not a JSON object" || message == "v is not 1" -> "parse"
        else -> "signature"
    }
}

/**
 * The last good signed config on disk (SDK 4.1.2, contract 50.2 item 2: the key's it was asked under,
 * `<storage>/cloud/keys/<key id>/config.*`, used by that key's Client only): the exact body, its signature,
 * key id and ETag, re-verified at every read. Refresh per section 3: conditional with the stored
 * ETag (304 = still current); without it when the stored body is within an hour of expiry.
 */
internal class ConfigStore(
    private val dir: File,
    val trustedKeys: List<ByteArray> = listOf(ManifestVerifier.QURAN_LAB_PUBLIC_KEY),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val bodyFile = File(dir, "config.body")
    private val metaFile = File(dir, "config.meta.json")
    @Volatile private var cached: RemoteConfig? = null

    /** The verified, unexpired config, or null (then calibration defaults and the bundled model apply). */
    val current: RemoteConfig?
        get() {
            val now = clock() / 1000
            cached?.let { if (!it.expired(now)) return it }
            val c = load(now)
            cached = c
            return c
        }

    /** Whether a config is stored at all (verified or not, expired or not). */
    val hasStored: Boolean get() = bodyFile.isFile && metaFile.isFile

    private fun meta(): Map<String, Any?>? = try {
        @Suppress("UNCHECKED_CAST")
        Json.parse(metaFile.readText()) as? Map<String, Any?>
    } catch (_: Exception) {
        null
    }

    private fun load(now: Long): RemoteConfig? {
        val m = meta() ?: return null
        val body = try { bodyFile.readBytes() } catch (_: Exception) { return null }
        return try {
            RemoteConfig.verify(body, m["signature"] as? String, m["kid"] as? String, trustedKeys, now)
        } catch (_: ConfigRejected) {
            null
        }
    }

    /** The ETag to send, or null when the stored body must be replaced by a freshly signed one. */
    fun etagToSend(): String? {
        val c = current ?: return null
        if (c.expiresAt - clock() / 1000 < 3600) return null
        return meta()?.get("etag") as? String
    }

    /**
     * Applies a `/v1/config` answer. 304 keeps the stored body; 200 is verified and stored. Returns
     * the config now current; throws [ConfigRejected] when a 200 body fails verification (the last
     * good one stays).
     */
    fun apply(r: HttpResponse): RemoteConfig? {
        if (r.status == 304) return current
        val now = clock() / 1000
        val c = RemoteConfig.verify(r.body, r.header("x-qlab-signature"), r.header("x-qlab-key-id"), trustedKeys, now)
        dir.mkdirs()
        val tmp = File(dir, "config.body.tmp")
        tmp.writeBytes(r.body)
        val meta = linkedMapOf<String, Any?>("signature" to r.header("x-qlab-signature"), "kid" to r.header("x-qlab-key-id"),
            "etag" to r.header("etag"))
        if (!tmp.renameTo(bodyFile)) { bodyFile.delete(); tmp.renameTo(bodyFile) }
        val mt = File(dir, "config.meta.json.tmp")
        mt.writeText(Json.write(meta))
        if (!mt.renameTo(metaFile)) { metaFile.delete(); mt.renameTo(metaFile) }
        cached = c
        return c
    }
}
