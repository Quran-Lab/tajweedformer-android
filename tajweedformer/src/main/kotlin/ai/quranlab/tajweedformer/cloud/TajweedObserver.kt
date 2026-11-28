package ai.quranlab.tajweedformer.cloud

/**
 * What the inference side tells the cloud side (telemetry, issues, recitation sharing). The core
 * (`ai.quranlab.tajweedformer`: downloader, backends, recognizer) calls these from its own threads;
 * every method is cheap (a lock and a few additions; audio is copied and encoded on the caller's
 * thread only while sharing is on) and never throws. Every method has a no-op default.
 *
 * Nothing passed here leaves the device except as the anonymous sums of the telemetry, and the
 * audio, only while the learner agreed to share.
 *
 * A model is named by its version (`revision`, as the 2.x wire calls the field) and its build id (`build`).
 */
internal interface TajweedObserver {
    /** A model was loaded (each load; [ModelLoad.cold] for the first of this process). */
    fun onModelLoad(e: ModelLoad) {}

    /** The CPU path's self-test after a load or an update. */
    fun onSelfTest(revision: String, context: String, backend: String, passed: Boolean, build: String = "") {}

    /** A backend gave way to another (the NPU to the CPU, say). */
    fun onFallback(revision: String, context: String, from: String, reason: FallbackReason, build: String = "") {}

    /** One model update attempt of a download profile, summed per day. */
    fun onDownload(e: Download) {}

    /** SDK 4.0.5: one download ended (one call's files, ready or not): its continuity counts. */
    fun onDownloadEnded(e: DownloadEnded) {}

    /** A recitation session (one take) started. */
    fun onSessionStart(e: SessionStart) {}

    /**
     * The audio the SDK received for the open session, mono float PCM at [sampleRate] as the app
     * gave it (before the engine's own resampling). Used only for sharing; the array is not kept.
     */
    fun onAudio(samples: FloatArray, offset: Int, length: Int, sampleRate: Int) {}

    /** One engine chunk: its compute time and the audio it covered. */
    fun onChunk(computeMs: Double, audioMs: Double) {}

    /** Emitted tokens: log-prob margin top-1 minus runner-up, and the confidence head (0..1). Either may be null. */
    fun onTokens(margins: FloatArray?, confidences: FloatArray?) {}

    /** A thermal state change; [throttled] when the device now throttles. */
    fun onThermal(throttled: Boolean) {}

    /** The session ended. */
    fun onSessionEnd(e: SessionEnd) {}

    /** An error worth an issue report (no free text: a kind, a code, SDK frames). */
    fun onIssue(kind: String, code: String, error: Throwable? = null) {}




    data class ModelLoad(val revision: String, val context: String, val backend: String, val ms: Double, val cold: Boolean, val build: String = "")

    data class Download(val revision: String, val profile: String, val bytes: Long, val success: Boolean, val resumed: Boolean, val build: String = "",
                        /** A failed one's telemetry reason: `network`, `http`, `hash_mismatch`, `signature`, `storage`, `other`. */
                        val failureReason: String? = null)

    /** SDK 4.0.5: what one download continued, kept and started over (its `downloads` entry's counts). */
    data class DownloadEnded(
        val revision: String,
        val profile: String,
        val build: String = "",
        /** It went on from kept bytes an earlier call or process left (`resumed`, once per download). */
        val resumed: Boolean = false,
        /** kB (1000 bytes) of those kept bytes (`resumed_kb`). */
        val resumedKb: Long = 0,
        /** Who carried it when it went on after a break: `start`, `call` or `system`; null: it did not. */
        val continued: String? = null,
        /** The platform's work carried it while the app was away (`handed`). */
        val handed: Boolean = false,
        /** The start's resume: ms from the Client's creation to its first byte (`resume_ms`, once per process). */
        val resumeMs: Long? = null,
        /** Files that started over, by reason (`restarted`). */
        val restarted: Map<String, Int> = emptyMap(),
    )

    data class SessionStart(
        /** The model's version. */
        val revision: String,
        val context: String,
        /** What runs: `cpu`, `gpu`, `npu:<soc>`. */
        val backend: String,
        /** The capture rate of [onAudio]. */
        val sampleRate: Int = 16_000,
        /** `built_in|wired|usb|bluetooth|car|other|unknown`. */
        val inputRoute: String = "unknown",
        /** The backend name the shared-session JSON uses: `exact` (CPU, NPU) or `mock` in tests. */
        val decodeBackend: String = "exact",
        /** SHA-256 of the int8 weight file, when known (shared-session JSON). */
        val weightsSha256: String? = null,
        /** The model's build id. */
        val build: String = "",
    )

    data class SessionEnd(
        /** Seconds of audio in the session. */
        val audioSeconds: Double,
        /** False when it failed or was cancelled. */
        val completed: Boolean,
        /** The take finished and its output was delivered to the app (the SDK may then ask to share). */
        val feedbackShown: Boolean = false,
        /** floor(1000 * input samples / input rate). */
        val audioMs: Long = 0,
        /** The compute time of the take's chunks, each in whole microseconds, summed. */
        val computeUs: Long = 0,
        /** The take's 40 ms frames of speech and of silence, from the model's own output (SPEC 6.2). */
        val speechFrames: Int = 0,
        val silenceFrames: Int = 0,
        /** Greedy tokens emitted per selected CTC head. */
        val tokens: Map<String, Int> = emptyMap(),
        /** The take ended, cancelled or finished, before one sample of audio was pushed or captured: it is not a
         *  session (SPEC 6.1, contract 1.13.0), counts nothing, and is not a finished session for the sharing ask. */
        val withoutAudio: Boolean = false,
        /** How the take ended (SHARE_ASK_40 20.2): `normal`, `interrupted`, `error` or `cancelled`. */
        val end: String = if (completed) "normal" else "cancelled",
    )

    /** The fallback reasons of telemetry v2. */
    enum class FallbackReason(val key: String) {
        NON_FINITE("non_finite"), DEADLINE("deadline"), ANE_UNAVAILABLE("ane_unavailable"), NPU_UNAVAILABLE("npu_unavailable"),
        MODEL_LOAD("model_load"), THERMAL("thermal"), MEMORY("memory"), OTHER("other"),
    }
}
