package ai.quranlab.tajweedformer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * What a [TajweedModel] gets from where it was made: a [TajweedClient] (which can download more of the build, has
 * the signed config and may have an accelerator), or in the tests a verified folder (which has none of that).
 */
internal class ModelHost(
    /** Fetches what is not in the folder yet (another context, the reference data, the sample clips); null: nothing can be fetched. */
    val store: ModelStore? = null,
    val verifier: ManifestVerifier = ManifestVerifier(),
    val engine: TajweedEngineFactory = TajweedEngineFactory.EXACT,
    val soc: String? = null,
    /** The rate the engine is opened for first (the microphone's, so the first `listen` take needs no reload). */
    val warmRate: Int = 16_000,
    val microphone: () -> AudioInput? = { null },
    /** The signed config's `inference.context`, read when a Session starts. */
    val configContext: () -> String? = { null },
    /** Brings another context of the build onto the device (downloaded, installed by the Core) while no model is open
     *  in the Core; null: nothing can be fetched. */
    val ensureContext: ((String) -> ModelFolder)? = null,
    /** A take started and ended (the recited count of the Core's journal, SPEC 17.1): the take's Session, and at its
     *  end whether it finished with its Heads. */
    val takeStarted: (TajweedSession) -> Unit = {},
    /** Contract 44.7 item 2: a take is starting (reserved, before any of its Core work): an update's
     *  window ends, and the take goes on once the build in use's lease is back. Suspends (never blocks the caller's
     *  thread) and is cancellable. */
    val takeStarting: suspend () -> Unit = {},
    val takeEnded: (TajweedSession, Boolean) -> Unit = { _, _ -> },
    /** The app reported where the learner recited in a take (SPEC 6.3, 17.9): held with the take until it is counted. */
    val recited: (TajweedSession, RecitedReport) -> Unit = { _, _ -> },
    /** A waiting chunk was dropped because the app did not collect `chunks` (counted for `diagnose()`). */
    val chunkDropped: () -> Unit = { },
    /** The audio a take may hold ([TakeLimits.MAX_TAKE_MS]; the tests of the limit set a shorter one). */
    val maxTakeMs: Long = TakeLimits.MAX_TAKE_MS,
    /** The accelerator of a context (R2: its program installed, the lease allows it), or null: the CPU only. */
    val accelerator: (String) -> ai.quranlab.tajweedformer.core.AcceleratorPlan? = { null },
    /** SDK 4.0.5: the lease in force allows no accelerator program where this device would run one (21.6); `backend`
     *  then says the reason `not_attested`. */
    val notAttested: () -> Boolean = { false },
    val onClose: (TajweedModel) -> Unit = {},
    /** SDK 4.1.0: the install's stored reference packs and their fetch; null: none (tests). */
    val packs: ReferencePacks? = null,
    /** The pack the signed config in force names (43.3), or null. */
    val referencePack: () -> ReferencePackSpec? = { null },
)

/**
 * One verified model build on this device: its version, contexts, tokens, calibration and reference data, sample
 * clips, and the engine that runs it (the CPU engine, and an accelerator once it passed its test). Made only by
 * `client.model()` (download, verify, open, warm): a model comes from Quran Lab's server, through the Client.
 *
 * ```
 * val model = client.model()
 * val session = model.listen()                     // the microphone
 * val session = model.session()                    // or: the app pushes audio
 * ```
 *
 * A Model has one open Session at a time (`session_open` otherwise). A new take is a new Session: the engine stays
 * loaded between takes.
 */
public class TajweedModel internal constructor(
    folder: ModelFolder,
    internal val host: ModelHost,
    first: Recognizer,
) : AutoCloseable {
    @Volatile internal var folder: ModelFolder = folder
        private set
    @Volatile private var recognizer: Recognizer? = first
    private val switching = Mutex()
    private val lock = Any()
    private var open: TajweedSession? = null
    private var starting = false
    @Volatile private var closed = false

    init {
        OpenObjects.opened(this, "Model ${folder.manifest.version ?: folder.manifest.build}")
    }

    /** The model's id, `v4.0`. */
    public val id: String get() = folder.modelId

    /** The model's version, `4.0.0`: the weights and what they recognise. */
    public val version: String get() = folder.manifest.version ?: ""

    /** The build id (a build is one uploaded folder of a version). For diagnostics only: never select by it. */
    public val build: String get() = folder.manifest.build

    /** The contexts the model ships: `c8_l64` (160 ms chunks), `c16_l64` (320 ms), `c24_l72` and `c24_l256` (480 ms). */
    public val contexts: List<String> get() = folder.contexts

    /** The context a Session gets when neither the app nor sdk.quranlab.ai chose one. */
    public val defaultContext: String get() = folder.defaultContext

    /** Audio per chunk of a context, in ms. A context the model does not list is `invalid_argument`. */
    @JvmOverloads
    public fun chunkMs(context: String = defaultContext): Int {
        if (context !in folder.contexts) throw RecognizerException.InvalidAppOption("context", "$context is not shipped (${folder.contexts})")
        return folder.chunkMs(context)
    }

    /** The vocabulary. */
    public val tokens: TajweedTokens = TajweedTokens(folder.vocabulary)

    /** `calibration.json` as shipped, read only and never applied by the SDK; null when the folder has none. */
    public val calibration: TajweedCalibration? get() = folder.calibration

    /**
     * The reference data of each ayah, read-only data; null when this build has none. SDK 4.0: an encrypted build's
     * reference table is read by the Quran Lab Core from its device form (R3), at the first lookup, under the lease.
     * SDK 4.1.0: also when the signed config names a public pack for the model's tokens, or a pack with
     * the model's tokens is stored on the device: then [TajweedReference.words], [TajweedReference.crossAyah] and
     * [TajweedReference.names] read it.
     */
    public val reference: TajweedReference? = ModelProfile.reference(folder.manifest).let { files ->
        val tokens = folder.manifest.tokensSha256
        val packs = host.packs
        val packed = packs != null && tokens.isNotEmpty() && (host.referencePack()?.tokensSha256 == tokens || packs.storedFor(tokens) != null)
        if (files.isEmpty() && !packed) return@let null
        val b = folder.protected
        TajweedReference(files, folder.dir, host.store, tokens,
            installed = b?.let { pb -> { files.all { pb.installed(it) } } },
            table = if (files.isEmpty()) null else b?.let { { coreReference() } },
            packs = packs, named = host.referencePack)
    }

    /** The reference data of the open model (the Core's), looked up on the engine's thread. */
    private fun coreReference(): ReferenceTable {
        val r = recognizer ?: throw RecognizerException.SessionClosed()
        return ReferenceTable { surah, ayah ->
            r.onEngineBlocking { e ->
                val m = (e as? ai.quranlab.tajweedformer.core.CoreTajweedEngine)?.coreModel ?: throw RecognizerException.SessionClosed()
                try {
                    val (units, starts) = m.referenceExpected(surah, ayah)
                    // per unit, its word: the last word whose first unit is at or before it
                    var w = 0
                    val words = IntArray(units.size) { i ->
                        while (w + 1 < starts.size && starts[w + 1] <= i) w++
                        w
                    }
                    units to words
                } catch (x: ai.quranlab.tajweedformer.core.CoreException) {
                    when (x.status) {
                        ai.quranlab.tajweedformer.core.Core.E_ARG -> null
                        ai.quranlab.tajweedformer.core.Core.E_FILE -> throw RecognizerException.ReferenceMissing(x)
                        else -> throw x.toError()
                    }
                }
            }
        }
    }

    /** The sample clips of the folder (its self-test clips); empty when they are not on this device. */
    public val sampleClips: List<TajweedClip>
        get() = try {
            val dir = File(folder.dir, SelfTestSet.DIR)
            SelfTestSet.read(dir).clips.mapNotNull { c ->
                val f = File(dir, c.file)
                if (f.isFile && c.sampleRate > 0) TajweedClip(c.id, c.kind, c.samples * 1000L / c.sampleRate, f, c.sampleRate) else null
            }
        } catch (_: Exception) {
            emptyList()
        }

    /** The Backend the next Session will use: the CPU engine of the Core, or the accelerator once it passed its test.
     *  SDK 4.0.5: on the CPU because the lease in force allows no accelerator program, its reason is `not_attested`. */
    public val backend: TajweedBackend get() = recognizer?.backendChoice?.let { backendOf(it) } ?: cpu()

    internal fun backendFor(b: Backend): TajweedBackend =
        if (b == Backend.NPU) TajweedBackend.ofChunk(b, host.soc) else recognizer?.backendChoice?.takeIf { it.reason == "failover" }?.let { backendOf(it) } ?: TajweedBackend.CPU

    private fun backendOf(c: BackendChoice): TajweedBackend = when {
        c.backend == Backend.NPU -> TajweedBackend.ofChunk(Backend.NPU, host.soc)
        c.reason == "failover" -> TajweedBackend.DEMOTED
        else -> cpu()
    }

    private fun cpu(): TajweedBackend =
        if (try { host.notAttested() } catch (_: Exception) { false }) TajweedBackend.NOT_ATTESTED else TajweedBackend.CPU

    /**
     * A Session fed by the SDK's microphone. Asks for the microphone permission when it has to (the error is
     * `microphone_denied` when it is refused), captures at the device's own rate and carries that rate to the
     * Session. A call or another app taking the audio pauses the take (`Interrupted`, then `Resumed`); headphones
     * going in or out are followed; the app leaving the foreground ends the take (`Ended(BACKGROUND)`). No audio is
     * captured before this call or after the take ends.
     */
    @JvmOverloads
    public suspend fun listen(options: TajweedSessionOptions = TajweedSessionOptions()): TajweedSession = guard {
        options.validate()
        val input = host.microphone() ?: throw RecognizerException.MicrophoneUnavailable("this platform has no microphone the SDK can open")
        reserve()
        var capture: AudioCapture? = null
        try {
            if (input.permission() != MicPermission.GRANTED && !input.requestPermission()) throw RecognizerException.MicrophoneDenied()
            val listener = TajweedSession.MicListener()
            capture = withContext(Dispatchers.IO) { input.open(listener) }
            val session = start(options, capture.sampleRate, listening = true)
            session.feedFrom(input, capture, listener)
            session
        } catch (e: Throwable) {
            try { capture?.close() } catch (_: Exception) {}
            release()
            throw e
        }
    }

    /**
     * The same path with no microphone: a Session fed by one of [sampleClips], at the speed it was recorded
     * (`pace = REAL_TIME`, the default) or as fast as the engine takes it (`pace = FAST`). The take ends when the
     * clip does (`Ended(SOURCE_END)`).
     */
    @JvmOverloads
    public suspend fun listen(from: TajweedClip, options: TajweedSessionOptions = TajweedSessionOptions()): TajweedSession = guard {
        val samples = withContext(Dispatchers.IO) { SelfTestSet.samples(from.file) }
        listen(samples, from.sampleRate, options)
    }

    /** The same with samples the app already has: mono float in -1..1 at [sampleRate] (8000 to 48000). */
    @JvmOverloads
    public suspend fun listen(from: FloatArray, sampleRate: Int, options: TajweedSessionOptions = TajweedSessionOptions()): TajweedSession = guard {
        options.validate()
        if (sampleRate !in 8_000..48_000) throw RecognizerException.UnsupportedAudioFormat("$sampleRate Hz (the SDK resamples 8000 to 48000)")
        reserve()
        try {
            val session = start(options, sampleRate, listening = true)
            session.feedFrom(from, sampleRate)
            session
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    /** A Session the app pushes audio into (`session.push(samples)` at `options.sampleRate`). */
    @JvmOverloads
    public suspend fun session(options: TajweedSessionOptions = TajweedSessionOptions()): TajweedSession = guard {
        options.validate()
        reserve()
        try {
            start(options, options.sampleRate, listening = false)
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    /** One open Session per Model: taken before anything else is done for a new take. */
    private fun reserve() = synchronized(lock) {
        if (closed) throw RecognizerException.SessionClosed()
        if (open != null || starting) throw RecognizerException.SessionActive()
        starting = true
    }

    private fun release() = synchronized(lock) { starting = false }

    private suspend fun start(options: TajweedSessionOptions, sampleRate: Int, listening: Boolean): TajweedSession {
        // an update's window ends and its put-back completes before the take's Core work (the engine's
        // reopen, the accelerator, the stream), without blocking the caller's thread
        host.takeStarting()
        val context = Recognizer.resolveContext(folder, options.context, host.configContext())
        // SDK 4.0.3: an open that meets another Client's model in the Core waits for it with delay, at most
        // OpenWait.MS ([ai.quranlab.tajweedformer.core.OpenWait])
        val rec = ai.quranlab.tajweedformer.core.OpenWait.retrying { p -> recognizerFor(context, p) }
        // a first take at another rate than the engine was warmed for reopens it: off the caller's thread
        val inner = ai.quranlab.tajweedformer.core.OpenWait.retrying { p ->
            withContext(Dispatchers.IO) {
                ai.quranlab.tajweedformer.core.OpenWait.marked(p) {
                    rec.startSession(sampleRate, options.headSet(), cpuOnly = options.backend == TajweedSessionOptions.Backend.CPU)
                }
            }
        }
        val session = TajweedSession(this, rec, inner, options, listening)
        synchronized(lock) {
            starting = false
            open = session
        }
        return session
    }

    /**
     * The engine of [context]: the one that is loaded, or (another context, or the signed config now forces the CPU
     * or no longer does) a new one in its place. Another context's files are downloaded first when they are not on
     * the device.
     */
    private suspend fun recognizerFor(context: String, p: ai.quranlab.tajweedformer.core.OpenWait.Pending): Recognizer = switching.withLock {
        val now = recognizer
        if (now != null && now.context == context) return now
        withContext(Dispatchers.IO) {
            // the Core opens one model at a time and installs nothing while one is open: the engine in use is closed
            // before another context is brought in and opened
            now?.close()
            recognizer = null
            if (context !in folder.availableContexts) {
                val ensure = host.ensureContext ?: throw RecognizerException.ModelMissing("context $context is not on this device")
                folder = runInterruptible { ensure(context) }
            }
            ai.quranlab.tajweedformer.core.OpenWait.marked(p) { openRecognizer(folder, host, context) }.also { recognizer = it }
        }
    }

    internal fun sessionEnded(s: TajweedSession) = synchronized(lock) { if (open === s) open = null }

    /** 21.6 item 2: a lease that allows accelerator programs now; the loaded engine's promotion goes on ([Recognizer.promoteAgain]). */
    internal fun promoteAgain() {
        try { recognizer?.promoteAgain() } catch (_: Exception) {}
    }

    /**
     * SDK 4.1.0: one chunk of silence through the engine that is loaded, the last step of an update's trial open
     * (TajweedClient): every value it gives is finite, else the build is not one to run takes on. On the engine's thread;
     * no take, nothing counted. Throws `engine_failed` otherwise.
     */
    internal fun warmChunk() {
        val r = recognizer ?: throw RecognizerException.SessionClosed()
        r.onEngineBlocking { e ->
            val n = maxOf(1, e.chunkMs * r.engineRate / 1000)
            e.createStream().use { s ->
                val out = s.pushAudio(FloatArray(n), 0, n) + s.finish()
                for (h in out) for (head in h.available) h[head]?.let { v ->
                    if (v.any { !it.isFinite() }) throw RecognizerException.EngineFailed("the warm chunk gave a value of ${head.key} that is not finite")
                }
            }
        }
    }

    /** The context of the engine that is loaded (the last Session's, or the one the Model was opened with). */
    internal fun contextInForce(): String? = recognizer?.context

    /** The open engine as an accelerator host (R2), or null (another engine, no recognizer, closed). */
    internal fun acceleratorHost(): ai.quranlab.tajweedformer.core.AcceleratorHost? =
        try { recognizer?.onEngineBlocking { e -> e as? ai.quranlab.tajweedformer.core.AcceleratorHost } } catch (_: Exception) { null }

    /** The app left the foreground: an open `listen` take ends. */
    internal fun background() {
        synchronized(lock) { open }?.background()
    }

    /** Whether a take is open or starting (reserved: an update's window never starts beside it). */
    internal val sessionOpen: Boolean get() = synchronized(lock) { open != null || starting }

    /** Ends the open Session (as `cancel()`), releases the engine and any accelerator. The files stay on disk. */
    override fun close() {
        val s = synchronized(lock) {
            if (closed) return
            closed = true
            open
        }
        s?.cancel()
        try { recognizer?.close() } catch (_: Exception) {}
        recognizer = null
        reference?.close()
        host.onClose(this)
        OpenObjects.closed(this)
    }

    internal companion object {
        /**
         * A verified model folder opened with no Client, for the tests and the local proof only (SPEC 15.1: no public
         * call hands the SDK a model; an app gets one from `client.model()`). Verified as a downloaded one is: the
         * manifest's signature with [ModelHost.verifier], then every file's size and SHA-256.
         */
        suspend fun openVerifiedFolder(dir: File, host: ModelHost, context: String? = null): TajweedModel = guard {
            withContext(Dispatchers.IO) {
                val folder = ModelFolder.open(dir, host.verifier)
                of(folder, host, context)
            }
        }

        /** The Model of a verified folder: the engine of [context] (null: the config's, else the default) opened and warmed. */
        internal fun of(folder: ModelFolder, host: ModelHost, context: String? = null): TajweedModel {
            val ctx = Recognizer.resolveContext(folder, context, host.configContext()).let { c ->
                // a context whose files are not here yet falls back to one that is (the Session fetches the other on use)
                if (c in folder.availableContexts) c else folder.availableContexts.first()
            }
            val rec = openRecognizer(folder, host, ctx)
            // SDK 4.0.1: the engine is open in the Core; it is the Model's, or it is closed, never dropped
            return try {
                TajweedModel(rec.model, host, rec)
            } catch (t: Throwable) {
                try { rec.close() } catch (_: Exception) {}
                throw t
            }
        }

        private fun openRecognizer(folder: ModelFolder, host: ModelHost, context: String): Recognizer =
            Recognizer.open(folder, Recognizer.Options(
                context = context, sampleRate = host.warmRate, backend = BackendPreference.AUTO, soc = host.soc, engine = host.engine,
                accelerator = try { host.accelerator(context) } catch (_: Exception) { null },
            )).also { it.maxTakeMs = host.maxTakeMs }
    }
}
