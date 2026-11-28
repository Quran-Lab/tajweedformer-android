package ai.quranlab.tajweedformer

import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the SDK does, for code inside the SDK that watches it: the client's cloud side (anonymous telemetry,
 * opt-in recording sharing). Every method has an empty default, so an observer overrides only what it needs.
 *
 * Register with `SdkInfo.events.add(observer)`. Calls come on the SDK's own threads (the
 * recognizer's engine thread for audio and chunks, a download thread for downloads), in order per
 * source, and must return quickly: copy what you need and hand heavy work (encoding, uploading) to
 * your own thread. An observer that throws is ignored for that call; the SDK never fails because of
 * an observer.
 *
 * Nothing here carries recognised text or identifiers of the user or the device beyond the SoC id;
 * [onAudio] carries the audio itself and is meant only for recording sharing behind the user's
 * consent.
 */
internal interface SdkObserver {
    /** A take started on a recognizer. */
    fun onSessionStart(session: SessionInfo) {}

    /** A take ended (finished, cancelled or failed), with its timing. */
    fun onSessionEnd(session: SessionInfo, stats: SessionStats) {}

    /** One engine chunk of a take: its compute and audio time, and its decoded layer (for token
     *  margins and confidences). [decoded] is computed only while an observer is registered. */
    fun onChunk(session: SessionInfo, chunk: ChunkStats, decoded: Decoded) {}


    /** A recognizer opened its engines (the CPU engine, and the NPU when chosen). */
    fun onModelLoad(load: ModelLoadInfo) {}





    /**
     * The audio of a take exactly as the app pushed it, before any resampling: mono float in -1..1 at
     * [sampleRate] (16000 when the app pushes 16 kHz, as recommended; 8000 to 48000 otherwise). The
     * array is the SDK's own copy for this call: the observer may keep it.
     */
    fun onAudio(session: SessionInfo, samples: FloatArray, sampleRate: Int) {}

    /** The backend a recognizer runs, and why (see [BackendChoice.reason]). Called when a recognizer
     *  is made and again whenever it falls back to the CPU during its life. */
    fun onBackendSelected(choice: BackendChoice) {}

    /** Bytes of a model file arrived. Called at most every 256 KB per file and at the end. */
    fun onDownloadProgress(progress: DownloadProgress) {}

    /** A model file finished downloading: verified and in place, or failed (and deleted). */
    fun onDownloadFinished(result: DownloadResult) {}

    /** SDK 4.0.5: a download (one call's files) ended, ready or not, after its files' [onDownloadFinished]. */
    fun onDownloadEnded(end: DownloadEnd) {}

    /** A backend's self-test ran (the CPU engine's first, then the NPU's against it). */
    fun onSelfTest(result: SelfTestResult) {}

    /** An error the SDK handled itself (a fallback, a failed optional download). */
    fun onError(where: String, error: Throwable) {}
}

/** Identifies one take for observers: a process-unique number, the model build and context, the backend. */
internal data class SessionInfo(
    val id: Long,
    val modelId: String,
    val context: String,
    val backend: Backend,
    /** The rate the app pushes audio at. */
    val sampleRate: Int,
    /** Wall-clock start, ms since the epoch. */
    val startedAtMs: Long,
    /** The model build (the manifest's build id; [ModelIds] gives its version). */
    val revision: String = "",
    /** The device's SoC id, when known. */
    val soc: String? = null,
    /** SHA-256 of the decoded int8 weight file (layers.zfw). */
    val weightsSha256: String? = null,
)

/** One engine chunk's timing. */
internal data class ChunkStats(val index: Int, val computeMs: Double, val audioMs: Double, val backend: Backend)

/** A recognizer's engines opened in [ms]; [cold] for the first open in this process. */
internal data class ModelLoadInfo(val revision: String, val context: String, val backend: Backend, val ms: Double, val cold: Boolean, val soc: String? = null)

/** A take's timing. RTF = compute time / audio time (below 1 is faster than real time). */
internal data class SessionStats(
    val audioSeconds: Double,
    val computeSeconds: Double,
    val chunks: Int,
    /** finished, cancelled or failed */
    val outcome: String,
    /** The backend that produced the last chunk (an NPU take can end on the CPU after a fallback). */
    val backend: Backend,
    /** The take's 40 ms frames that are speech and silence ([SpeechFrames]), from the model's own output. */
    val speechFrames: Int = 0,
    val silenceFrames: Int = 0,
    /** Greedy tokens emitted per selected CTC head (head name to count). */
    val tokens: Map<String, Int> = emptyMap(),
    /** floor(1000 * input samples / input rate). */
    val audioMs: Long = 0,
    /** The compute time of the take's chunks, each in whole microseconds, summed. */
    val computeUs: Long = 0,
    /** The `Ended` reason of a take that ended by itself (`SILENCE`, `BACKGROUND`, ...), null after the app's finish. */
    val endedBy: String? = null,
) {
    val rtf: Double get() = if (audioSeconds > 0) computeSeconds / audioSeconds else 0.0
    val meanChunkMs: Double get() = if (chunks > 0) 1000.0 * computeSeconds / chunks else 0.0
}

/** The compute backends of the Android SDK. */
internal enum class Backend(val key: String) {
    /** The exact C engine on the CPU: bit-exact on every device, always available, the fallback. */
    CPU("cpu"),
    /** The SoC's NPU through LiteRT with the vendor dispatch (int16 I/O), checked against the CPU. */
    NPU("npu"),
}

/**
 * A recognizer's backend and the reason for it. [reason] is a stable short code for telemetry:
 * `npu` (the NPU was promoted), `cpu_requested` (the app asked for the CPU), `no_npu_build` (no NPU file for
 * this SoC and context), `soc_unknown`, `runtime_missing` (no LiteRT or vendor dispatch library in the app),
 * `preparing` (the promotion pipeline has not finished), a pipeline failure reason (`compile_error`,
 * `golden_mismatch`, ...), `failover` (the key was demoted by a failover), `failover_<cause>` (this session
 * switched to the CPU: `exception`, `non_finite`, `out_of_range`, `blank`, `deadline`), `thermal`, `memory`,
 * `denylist`, `forced_cpu`; [detail] is free text for logs.
 */
internal data class BackendChoice(
    val backend: Backend,
    val reason: String,
    val detail: String = "",
    /** The device's SoC id (`tensor_g4`, `exynos2600`), or null when unknown. */
    val soc: String? = null,
    val context: String? = null,
    /** The model build. */
    val revision: String? = null,
) {
    /** A move away from a backend that was there (not a plain CPU choice): the NPU failed to load,
     *  its self-test failed, its runtime is missing, or it failed mid-take. */
    val isFallback: Boolean get() = backend == Backend.CPU && (reason in FALLBACK_REASONS || reason.startsWith("failover_"))

    companion object {
        @JvmField val FALLBACK_REASONS = setOf("compile_error", "compile_timeout", "load_error", "crash", "hang", "non_finite",
            "golden_mismatch", "cpu_mismatch", "failover", "runtime_missing", "thermal", "memory", "denylist")
    }
}

internal data class DownloadProgress(
    /** The manifest path (stored bytes, `.gz` for compressed files). */
    val path: String,
    val role: String,
    /** Stored bytes on disk so far, including a resumed part. */
    val bytes: Long,
    val total: Long,
)

internal data class DownloadResult(
    val path: String,
    val role: String,
    /** Bytes moved over the network by this download (0 when the file was already in place). */
    val networkBytes: Long,
    /** The stored size. */
    val totalBytes: Long,
    /** Bytes that were already in `<path>.part` from an earlier, cut download. */
    val resumedFrom: Long,
    val ok: Boolean,
    val error: String? = null,
    val millis: Long = 0,
    /** The manifest revision the file belongs to. */
    val revision: String = "",
    /** Fetched in ranges (SDK 3.1.3), not in one request. */
    val ranged: Boolean = false,
    /** Body bytes per protocol the answers came over (`http/1.1`, `h2`, `h3`), with every protocol an answer came over. */
    val protocols: Map<String, Long> = emptyMap(),
    /** A failed download's telemetry reason: `network`, `http`, `hash_mismatch`, `signature`, `storage`, `other`. */
    val failureReason: String? = null,
    /** Bytes of the file its SHA-256 held when the last byte was in (4.0.1: hashed while written; the rest was read
     *  after); -1 when it was in place already or failed. */
    val hashedInFlight: Long = -1,
) {
    /** The protocol that carried most of the bytes (also when none came), or null when no answer came. */
    val protocol: String? get() = protocols.entries.maxByOrNull { it.value }?.key
}

/**
 * SDK 4.0.5: one download as its continuity counts see it. A download is one call's files ([ModelStore]'s
 * `fetchAll`: the CPU set of a context, the sample clips, the reference data, the accelerator's program).
 */
internal data class DownloadEnd(
    /** The manifest revision (build id) the files belong to. */
    val revision: String,
    /** The role of its largest file (`npu-...`: the accelerator's profile). */
    val role: String,
    /** Bytes its files had on the device from an earlier call or process and used (dropped ones not: 38.6). */
    val keptBytes: Long,
    /** Who carried it when it went on after a break ([DownloadCarrier.went]): `system`, `start` or `call`; else null. */
    val continued: String?,
    /** Carried by the platform's work while the app was away (38.4). */
    val handed: Boolean,
    /** The start's resume: ms from the Client's creation to the download's first byte, once per process; else null. */
    val resumeMs: Long?,
    /** The files that started over (38.6), by [Restart] reason. */
    val restarted: Map<String, Int>,
)

/** Contract 38.6: why a file started over (its kept bytes dropped, the file fetched from byte 0), 38.8's `restarted` keys. */
internal object Restart {
    /** A 200 answered a request with If-Range: the file changed on that host. */
    const val VALIDATOR = "validator"
    /** A single partial file longer than the manifest's size, or a 416 to its resume. */
    const val TOO_LONG = "too_long"
    /** The whole file's SHA-256 is not the manifest's. */
    const val HASH = "hash"
    /** Stored ranges that cannot be continued from their map. */
    const val MAP = "map"
    /** A 200 to a Range sent alone (another host, or a host that ignored the Range). */
    const val OTHER = "other"

    /** In the server's order. */
    val WHY = listOf(VALIDATOR, TOO_LONG, HASH, MAP, OTHER)
}

/**
 * SDK 4.0.5: who carries a download, and what it went on from. [by] is [SYSTEM] (the platform's work:
 * Android's WorkManager run), [START] (the Client's start resume, 38.5) or [CALL] (an app's call: `model()`,
 * `prefetch()`, a session on another context, and what an open fetches beside it).
 */
internal data class DownloadCarrier(
    val by: String = CALL,
    /** An owed record was on the device when the download began (38.3): it goes on after a break even with no kept byte. */
    val owed: Boolean = false,
    /** The platform's work carries it while the app is not in the foreground (38.8 `handed`). */
    val handed: Boolean = false,
    /** The start's resume: the Client's creation ([System.nanoTime]), for `resume_ms`; null for any other. */
    val since: Long? = null,
) {
    /**
     * Whether a download went on after a break: it used [keptBytes] from an earlier call or process, or an owed record was
     * there and a byte of it arrived ([arrived]; an owed download that brought nothing has not gone on yet).
     */
    fun went(keptBytes: Long, arrived: Boolean): Boolean = keptBytes > 0 || (owed && arrived)

    companion object {
        const val SYSTEM = "system"
        const val START = "start"
        const val CALL = "call"

        /** 38.8 `continued`'s keys in the server's order. */
        val KEYS = listOf(START, CALL, SYSTEM)

        @JvmField val APP_CALL = DownloadCarrier()
    }
}

internal data class SelfTestResult(
    val backend: Backend,
    val passed: Boolean,
    /** What was compared and how it came out, for logs. */
    val detail: String,
    val millis: Long,
    val soc: String? = null,
    val context: String? = null,
    val revision: String? = null,
)

/** The registry behind [SdkInfo.events]. */
internal object SdkEvents {
    private val observers = CopyOnWriteArrayList<SdkObserver>()

    @JvmStatic fun add(observer: SdkObserver) {
        observers.addIfAbsent(observer)
    }

    @JvmStatic fun remove(observer: SdkObserver) {
        observers.remove(observer)
    }

    @JvmStatic fun clear() = observers.clear()

    internal val active: Boolean get() = observers.isNotEmpty()

    internal fun emit(call: (SdkObserver) -> Unit) {
        for (o in observers) {
            try {
                call(o)
            } catch (_: Throwable) {
                // an observer never breaks the SDK
            }
        }
    }
}
