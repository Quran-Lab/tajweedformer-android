package ai.quranlab.tajweedformer.cloud

import java.io.File

/**
 * Play Integrity for the attested token (PLATFORM_CLIENT.md section 2): given the request hash
 * (base64url SHA-256 of the server's challenge, 43 characters), a STANDARD integrity token request
 * with Quran Lab's Cloud project number, which the signed config gives (`flags.play_integrity_project_number`,
 * SPEC 15.4). Blocking; throws when Play cannot answer. The Android implementation is `PlayIntegrity` (the AAR
 * depends on `com.google.android.play:integrity` since 3.1.0); tests pass their own.
 */
internal fun interface IntegrityProvider {
    fun token(requestHash: String, cloudProjectNumber: Long): String
}

/**
 * SDK 4.0.5: Play Integrity could not answer. [code] is Play's error by its name in
 * `StandardIntegrityErrorCode` (`NETWORK_ERROR`, `API_NOT_AVAILABLE`, ...), null when Play gave none; [timedOut]: Play gave
 * no answer within its wait. The attestation's class comes from it ([ai.quranlab.tajweedformer.core.Attest40.classify]).
 */
internal class IntegrityFailure(val code: String?, val timedOut: Boolean = false, cause: Throwable? = null) :
    Exception("Play Integrity: ${code ?: if (timedOut) "no answer in time" else "failed"}", cause)

/**
 * The app token: cached on disk (SDK 4.1.2, contract 50.2 item 1: its key's, `<storage>/cloud/keys/<key id>/token.json`;
 * a stored token that names another key is never sent), renewed when under an hour is left or on 401 `invalid_token`.
 * An attested token (Play Integrity, `via: pi`) is asked for only when [token] is called with `attested = true`
 * (recitation sharing, model requests) and the signed config gives the Cloud project number ([projectNumber]); without
 * the number Play is never asked. A refusal pauses attestation for this launch and the SDK continues unattested.
 */
internal class TokenProvider(
    private val api: QuranLabApi,
    val key: QuranLabKey,
    private val app: AppIdentity,
    dir: File,
    private val integrity: IntegrityProvider?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Quran Lab's Cloud project number for Play Integrity, from the signed config in force; null: none. */
    private val projectNumber: () -> Long? = { null },
    /** The server issued a token: it accepted the key. */
    private val issued: () -> Unit = {},
) {
    private val file = File(dir, "token.json")
    private var cached: AppToken? = null
    @Volatile var attestationPaused = false
        private set

    /** Why attestation is paused (`attestation_failed`, `integrity_unavailable`, `no_provider`), or null. */
    @Volatile var attestationProblem: String? = null
        private set

    init {
        cached = try {
            val t = file.readText().trim()
            // 50.2 item 1: one that names another key is not this key's (one that names no key is kept, as before)
            if (t.isNotEmpty() && ai.quranlab.tajweedformer.KeyBuilds.tokenUse(key.keyId, t)) AppToken.parse(t) else null
        } catch (_: Exception) {
            null
        }
    }

    /** True when an attested token can be had this launch (or is cached). */
    fun canAttest(): Boolean = cached?.let { it.attested && it.fresh(clock() / 1000) } == true ||
        (integrity != null && projectNumber() != null && !attestationPaused)

    /** The cached token while it is fresh, without asking the server; null otherwise. */
    @Synchronized
    fun cachedFresh(): AppToken? = cached?.takeIf { it.fresh(clock() / 1000) }

    /** A fresh token; attested when asked (throws `attestation_required` when none can be had). */
    @Synchronized
    fun token(attested: Boolean = false): AppToken {
        val now = clock() / 1000
        cached?.let { if (it.fresh(now) && (!attested || it.attested)) return it }
        val t = if (attested) attestedToken() else api.attest(key, app)
        save(t)
        try { issued() } catch (_: Exception) {}
        return t
    }

    private fun attestedToken(): AppToken {
        val provider = integrity
        if (provider == null) {
            attestationProblem = "no_provider"
            throw CloudException(ApiError(403, "attestation_required"), "no Play Integrity provider in this app")
        }
        val project = projectNumber() ?: run {
            attestationProblem = "no_project"
            throw CloudException(ApiError(403, "attestation_required"), "the signed config gives no Play Integrity project number")
        }
        if (attestationPaused) throw CloudException(ApiError(403, "attestation_required"), "attestation paused this launch: $attestationProblem")
        var tries = 0
        while (true) {
            tries++
            val challenge = api.challenge(key)
            val hash = b64url(sha256(challenge.toByteArray(Charsets.UTF_8)))
            val integrityToken = try {
                provider.token(hash, project)
            } catch (e: Exception) {
                pause("integrity_unavailable")
                throw CloudException(ApiError(403, "attestation_required"), "Play Integrity: ${e.message}")
            }
            try {
                return api.attestPlayIntegrity(key, app, challenge, integrityToken)
            } catch (e: CloudException) {
                val a = e.api
                when {
                    a?.code == "challenge_invalid" && tries < 2 -> continue
                    a?.action == ErrorAction.CONTINUE_UNATTESTED || a?.status == 503 || a?.code == "challenge_invalid" -> {
                        pause(a?.code ?: "attestation_failed")
                        throw CloudException(ApiError(403, "attestation_required"), "attestation refused: ${a?.code}")
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun pause(why: String) {
        attestationPaused = true
        attestationProblem = why
    }

    /** A token the SDK 4.0 attest answered with (the install keys' attest, contract 18.4.3): kept as the cached one. */
    @Synchronized
    fun adopt(t: AppToken) {
        save(t)
        try { issued() } catch (_: Exception) {}
    }

    /** After a 401 `invalid_token`: the next [token] call fetches a new one. */
    @Synchronized
    fun invalidate() {
        cached = null
        file.delete()
    }

    private fun save(t: AppToken) {
        cached = t
        try {
            file.parentFile?.mkdirs()
            file.writeText(t.token)
        } catch (_: Exception) {
        }
    }
}
