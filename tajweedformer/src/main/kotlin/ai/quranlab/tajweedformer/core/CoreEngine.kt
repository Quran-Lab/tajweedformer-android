package ai.quranlab.tajweedformer.core

import ai.quranlab.tajweedformer.Backend
import ai.quranlab.tajweedformer.CoreTopology
import ai.quranlab.tajweedformer.HeadId
import ai.quranlab.tajweedformer.HeadValues
import ai.quranlab.tajweedformer.ModelManifest
import ai.quranlab.tajweedformer.ModelProfile
import ai.quranlab.tajweedformer.Recognizer
import ai.quranlab.tajweedformer.RecognizerException
import ai.quranlab.tajweedformer.StageClock
import ai.quranlab.tajweedformer.TajweedEngine
import ai.quranlab.tajweedformer.TajweedEngineStream
import ai.quranlab.tajweedformer.TopK
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One encrypted model build on this device: its signed manifest, its folders, and the lease that
 * opens it. The build's folder holds the plain files (the manifest, `calibration.json`, the sample clips), `cdn/` (the
 * downloaded CDN forms, deleted once installed) and `device/` (the device forms the Core wrote at install). No
 * plaintext of a model file is ever on disk: the Core reads the device forms and decrypts them into its own memory.
 */
internal class ProtectedBuild(
    val dir: File,
    val manifest: ModelManifest,
    val manifestBytes: ByteArray,
    val leases: LeaseClient,
    /** The recited count's feed after each engine call of a take (the Core's journal); null with analytics off. */
    @Volatile var recited: RecitedFeed? = null,
) {
    val cdnDir = File(dir, "cdn")
    val deviceDir = File(dir, "device")

    /** The lease target of this build, its manifest known; [onBase] gets each lease answer's folder. */
    fun target(onBase: (String?) -> Unit = {}): LeaseTarget = LeaseTarget(manifest.modelId, manifest.version ?: "", manifest.build,
        manifest.encryption?.keyId ?: throw RecognizerException.ModelIncompatible("${manifest.modelId} ${manifest.build} is not an encrypted build (SDK 4.0 runs encrypted builds only)"),
    ) { base -> onBase(base); manifestBytes }

    val target: LeaseTarget get() = target()

    fun roots(c: Core) = roots(dir)(c)

    companion object {
        /** The Core's storage roots for the build kept in [dir], before its manifest is on the device. */
        fun roots(dir: File): (Core) -> Unit = { c -> c.roots(dir, File(dir, "cdn"), File(dir, "device")) }

        /**
         * SDK 4.1.0 (iOS and Android): [open] (an open or an install), and when the Core refuses it
         * because the lease it holds is another build's ([Core.D_LEASE_OTHER_BUILD]: its key id, its model or version,
         * or its build; another build's lease took the place of this one's), [renew] (this build's own lease asked
         * again; false: it cannot be used here, or it was asked once already) and [open] once more. Any other refusal,
         * and a second one, is the call's failure as before.
         */
        fun <T> withOwnLease(open: () -> T, renew: () -> Boolean): T = try {
            open()
        } catch (x: CoreException) {
            if (x.status != Core.E_LEASE || x.detail !in Core.D_LEASE_OTHER_BUILD || !renew()) throw x
            open()
        }
    }

    /** The Core with a valid lease of this build (asked for when there is none). Throws the app's error. */
    fun core(): Core = try {
        leases.ensure(target, ::roots)
    } catch (f: LeaseFailure) {
        throw f.error
    }

    /** Whether [e]'s device form is in place (the Core wrote and committed it). */
    fun installed(e: ModelManifest.FileEntry): Boolean = e.encoding != ModelManifest.Encoding.QLE1 || File(deviceDir, e.localPath).isFile

    /**
     * The device forms of [entries] whose CDN form is on the device: each installed by the Core (its plaintext
     * SHA-256 checked once, the install's mark written) and its CDN form deleted. The Core installs nothing while a
     * model is open, so the caller closes it first.
     */
    fun install(entries: List<ModelManifest.FileEntry>, cdnInPlace: (ModelManifest.FileEntry) -> Boolean, cdnFile: (ModelManifest.FileEntry) -> File) {
        val todo = entries.filter { it.encoding == ModelManifest.Encoding.QLE1 && !installed(it) && cdnInPlace(it) }
        if (todo.isEmpty()) return
        val c = core()
        roots(c)
        // SDK 4.1.0: an install the Core refuses for another build's lease asks this build's own
        // lease again and installs once more, once in the call ([withOwnLease]), as the open does
        var renewed = false
        val renew = { if (renewed) false else { renewed = true; renewOn(c) } }
        try {
            for (e in todo) {
                try {
                    withOwnLease({ c.install(manifestBytes, e.localPath) }, renew)
                } catch (x: CoreException) {
                    // SDK 4.1.0: a model open in the Core (QLC_E_BUSY): not now, never a failure of the build or of its
                    // download (4.0.5 gave the app engine_failed); the caller installs once no model is open
                    if (x.status == Core.E_BUSY) throw InstallNotNow(x)
                    // a container the Core refused is not kept: the next call downloads it again
                    if (x.status == Core.E_FILE) cdnFile(e).delete()
                    throw x.toError()
                }
                cdnFile(e).delete()
            }
        } finally {
            // beside an open model of another build (Core d128af8): that model's later reads stay on its own folder
            leases.restoreOpenRoots(c)
        }
    }

    /** Opens the model of [context] in the Core (the device forms decrypted into its memory). A status the Core fails the
     *  open with names itself in the error report. */
    fun open(context: String, threads: Int, sampleRate: Int, noPin: Int): CoreModel {
        val c = core()
        roots(c)
        // SDK 4.0.3: the Core is held from here until the model is really closed (or the open failed): a Client closed
        // meanwhile lets go of its Core, and the Core is never destroyed under an open or an open model
        if (!leases.modelBegins(c)) throw CoreException(Core.E_CLOSED, 0, "qlc_model_open").toOpenError()
        var m: CoreModel? = null
        // SDK 4.1.0: an open the Core refuses for another build's lease (QLC_D_LEASE_BUILD, KEY_ID, MODEL) asks this
        // build's own lease again and opens once more ([withOwnLease]), once in the open (also across its busy retry);
        // 4.0.5 failed it, and every later open of the build failed the same way
        var renewed = false
        val renew = { if (renewed) false else { renewed = true; renewOn(c) } }
        val own = { withOwnLease({ c.modelOpen(manifestBytes, context, threads, sampleRate, noPin) { leases.modelEnded(c) } }, renew) }
        try {
            m = try {
                own()
            } catch (x: CoreException) {
                // the Core's one open model is another Client's: one closed while its model opened, which closes that
                // model as soon as its open returns. Waited for at most OpenWait.MS, then one more open ([OpenWait]):
                // a suspend API's wait is its own (with delay, no thread blocked); a sync call off the main looper
                // waits here; on the main looper the call is session_open at once, and so is a wait that runs out. A
                // model of this Client's own fails at once, as before (engine_failed, busy)
                if (x.status != Core.E_BUSY || leases.ownModelOpen(c)) throw x
                val p = OpenWait.pending()
                when {
                    p != null -> {
                        p.busy = c to leases
                        throw x
                    }
                    OpenWait.isUiThread() -> if (leases.otherModelsOpen(c)) throw OpenWait.sessionOpen()
                    !leases.awaitOtherModels(c, OpenWait.boundMs) -> throw OpenWait.sessionOpen()
                }
                roots(c)
                own()
            }
        } catch (x: CoreException) {
            throw x.toOpenError()
        } finally {
            if (m == null) leases.modelEnded(c)
        }
        leases.modelOpened(::roots)
        return m!!
    }

    /** This build's own lease back into [c]: its kept lease with no request, else asked again
     *  ([LeaseClient.renew]) at most once per build per 30 minutes across opens; false when the lease went into another Core (a new install key) or the bound holds,
     *  where this call cannot go on (the Core's refusal stands). The app's error when no lease can be had. */
    private fun renewOn(c: Core): Boolean {
        // an update's window that lost its lease in the Core (a take or an open ended it) puts nothing back
        if (UpdateWindows.current(leases.dir)?.build == manifest.build) throw SideStopped()
        // the lease's bytes only, lease.json kept as it is (an update's trial leaves it the build
        // in use's until the switch)
        val back = if (leases.isLocalOnly(manifest.build)) leases.acceptKept(manifest.build, manifestBytes) else leases.putBack(manifest.build, manifestBytes)
        if (back) {
            roots(c)
            return leases.core() === c
        }
        if (!leases.reLeaseAllowed(manifest.build)) return false
        // on the open's path, at most the open's bound (18.4.7.1, 10 s)
        val n = try { leases.renewWithin(target, ::roots) } catch (f: LeaseFailure) { throw f.error }
        roots(c)
        return n === c
    }

    fun closed(m: CoreModel) {
        m.close()
        leases.modelClosed()
    }

    /** The engine's files of [context] in their device form (the CPU set less the plain files). */
    fun contextInstalled(context: String): Boolean =
        ModelProfile.cpu(manifest, context).all { installed(it) }
}

/**
 * SDK 4.1.0: an install the Core refused because a model is open in it (QLC_E_BUSY: it installs nothing then). Not an
 * error of the app's: the files stay on the device in their CDN form, and the caller installs them once no model is open
 * (the take's end, [LeaseClient.awaitNoModels]) or at the next open. Never counted as a failed download.
 */
internal class InstallNotNow(cause: Throwable?) : RuntimeException("the Core installs nothing while a model is open", cause)

/**
 * SDK 4.0.3: how an open that meets another Client's model in the Core (a Client closed while its model opened closes
 * that model as soon as its open returns) waits for it: at most [MS], one bound for every caller. A suspend API waits
 * with delay and never blocks a thread ([retrying] around the call, [marked] around its blocking part); a sync call off
 * the main looper blocks for at most [MS]; a call on the main looper (Android's ANR limit is 5 s) never waits and is
 * `session_open` at once. A wait that runs out is `session_open` too, as on the other SDKs ([sessionOpen]).
 */
internal object OpenWait {
    /** The one bound of the wait (ms). */
    const val MS = 3_000L

    /** The bound in force: [MS]; a test of what the wait does (not of its length) makes it a hang guard. */
    @Volatile var boundMs: Long = MS

    private const val POLL_MS = 20L

    /** Whether the calling thread is the app's main looper's: Android sets it (AndroidPlatform); tests replace it. */
    @Volatile var isUiThread: () -> Boolean = { false }

    /** A suspend API's blocking part: the Core and lease client of an open that met another Client's model there. */
    class Pending {
        @Volatile var busy: Pair<Core, LeaseClient>? = null
    }

    private val current = ThreadLocal<Pending?>()

    /** The suspend API this thread's blocking part runs for, or null (a sync call). */
    fun pending(): Pending? = current.get()

    /** [block] on this thread (the IO dispatcher's) for a suspend API: an open in it that meets another Client's model
     *  fails at once, noted in [p], so that the call waits with delay ([retrying]). */
    fun <T> marked(p: Pending, block: () -> T): T {
        val before = current.get()
        current.set(p)
        try {
            return block()
        } finally {
            current.set(before)
        }
    }

    /** [run]; when an open in its [marked] part met another Client's model: a wait with delay (at most [MS]) for that
     *  model to close, then [run] once more. The wait running out is `session_open` ([sessionOpen]). */
    suspend fun <T> retrying(run: suspend (Pending) -> T): T {
        val p = Pending()
        try {
            return run(p)
        } catch (e: Throwable) {
            val (c, l) = p.busy ?: throw e
            p.busy = null
            if (e is CancellationException) throw e
            val gone = withTimeoutOrNull(boundMs) {
                while (l.otherModelsOpen(c)) delay(POLL_MS)
                true
            } ?: false
            if (!gone) throw sessionOpen()
        }
        return run(p)
    }

    /** The answer when another Client's model still holds the Core's one open model and the call does not wait for it
     *  (the main looper) or waited [MS] in vain: `session_open` (a code of the app's own: no `errorCause`). */
    fun sessionOpen(): RecognizerException = RecognizerException.SessionActive()
}

/** The recited count's hook into a take's engine calls (on the engine's thread, between pushes). */
internal interface RecitedFeed {
    /** The take the journal is fed for now (its id), or null: a stream opened in a take names it ([fed], [appended]). */
    fun take(): Long? = null

    /** The take's units are [stream]'s greedy transcript so far (qlc_recited_feed_stream); [take]: only while that take
     *  is the one fed (a late feed of an attempt that ended, or of the take before, is none). */
    fun fed(core: Core, stream: Long, take: Long? = null)

    /** [units] appended to the take's (qlc_recited_feed), with [fed]'s [take] rule. */
    fun appended(core: Core, units: IntArray, take: Long? = null) {}
}

/**
 * The Core's engine for one context (the exact V4 engine inside the Core): [TajweedEngine] over qlc_model and
 * qlc_stream. The Core allows one live CPU stream per process; the stream of a take is kept and reset for the next take
 * on the same thread (a new stream starts and pins a thread pool, about 100 ms a take on the Alcatel 1).
 *
 * The accelerator (R2): once [prepareAccelerator] made the program ready in the Core and its golden test passed
 * ([promote]), a take asked for on it runs on `qlc_stream_create_on(m, QLC_BACKEND_ACCEL)`, fed from the recognizer's
 * engine thread (LiteRT runs inside push: never the real-time audio callback). A take whose accelerator stream fails
 * goes on on the CPU (the 2.0.2 failover): a CPU stream from `qlc_stream_create_on(m, QLC_BACKEND_CPU)` gets the take's
 * audio again from its start, its chunks replace the delivered ones ([TajweedEngineStream.takeRedo]), and the engine
 * runs later takes on the CPU. Every stream is destroyed before the model is closed, and the model is never closed
 * while a prepare runs.
 *
 * SDK 4.0.5, live promotion: a take that starts on the CPU engine while a build is being loaded is a
 * [LiveRunner]; once the build is ready it rebuilds an accelerator stream from the take's audio on a thread of its own,
 * beside the take's CPU stream (the Core allows an accelerator stream and a CPU stream live together; the one-stream
 * guard stays the take's), checks it against the CPU's chunks, and moves the take to it at a pause.
 */
internal class CoreTajweedEngine(
    private val build: ProtectedBuild,
    context: String,
    threads: Int = 0,
    sampleRate: Int = 16_000,
    noPin: Boolean? = null,
) : TajweedEngine, AcceleratorHost {
    constructor(build: ProtectedBuild, context: String, options: Recognizer.Options) :
        this(build, context, options.threads, options.sampleRate, options.noPin)

    @Volatile private var model: CoreModel? = build.open(context, CoreTopology.resolve(threads), sampleRate, when (noPin) { null -> -1; true -> 1; false -> 0 })

    /** The rate the model was opened for (its resampler's input). */
    val sampleRate: Int = sampleRate

    override val chunkMs: Int = model!!.chunkMs

    private fun m(): CoreModel = model ?: throw IllegalStateException("the engine is closed")

    /** The open model (the reference data and the vocabulary are read from it); null once closed. */
    internal val coreModel: CoreModel? get() = model

    // ---------------------------------------------------------------- the accelerator (R2)

    /** Held for a whole prepare: [close] waits for it (the Core's model is never closed under a prepare). */
    private val prepareLock = Any()
    @Volatile private var prepared: String? = null
    @Volatile private var promoted = false
    /** Told when a take falls back to the CPU (telemetry's failovers). */
    @Volatile override var onFailover: (String) -> Unit = {}

    /** The backend new takes asked for on the accelerator run on: the NPU once promoted, else the CPU. */
    override val backend: Backend get() = if (promoted) Backend.NPU else Backend.CPU

    /** The backend's name of the prepared program (`npu:<soc>`), or null. */
    val accelerator: String? get() = prepared

    /**
     * `qlc_accel_prepare` of [kind] on this model, on the calling thread (a background one: it takes seconds, the
     * decryption then the runtime's compile, while CPU takes go on). The backend's name; a [CoreException] (its
     * `QLC_D_ACCEL_*` or `QLC_D_LEASE_NO_ACCEL` detail) when the device runs the CPU engine instead.
     */
    override fun prepareAccelerator(kind: String, dispatchDir: String?): String = synchronized(prepareLock) {
        val mm = model ?: throw IllegalStateException("the engine is closed")
        val c = build.leases.core() ?: throw CoreException(Core.E_NEEDS_CONNECTION, 0, "qlc_accel_prepare")
        build.roots(c)
        c.accelPrepare(mm, kind, dispatchDir).also { prepared = it }
    }

    /** Takes asked for on the accelerator run on the prepared program from now on (its golden test passed). */
    override fun promote() {
        if (prepared != null) promoted = true
    }

    /** The program released (a failed golden test): later takes run on the CPU. On the engine thread. A live attempt
     *  that runs ends first (aborted), its accelerator stream destroyed: the Core releases no program under a stream. */
    override fun releaseAccelerator() {
        promoted = false
        currentLive?.acceleratorGone()
        prepared = null
        model?.let { CoreNative.accelRelease(it.handle) }
    }

    // ---------------------------------------------------------------- live promotion (SDK 4.0.5, contract 30.13)

    @Volatile override var live: LiveHooks? = null
    @Volatile override var liveLoading: Boolean = false

    /** The take on the CPU engine that may move to the accelerator (engine thread). */
    private var currentLive: LiveRunner? = null

    /** The engine as [LiveRunner] sees it: the program's readiness, its streams, the failover after a swap. */
    private val liveEngine = object : LiveEngine {
        override val ready: Boolean get() = promoted && prepared != null
        override val loading: Boolean get() = liveLoading

        // the accelerator's stream feeds the recited journal from a live swap on (LiveRunner calls its fed() only then)
        override fun openAccelerator(heads: Int): RawStream = rawOn(Core.BACKEND_ACCEL, heads, recited = true, take = build.recited?.take())

        override fun openCpu(heads: Int): RawStream = rawOn(Core.BACKEND_CPU, heads, recited = true, take = build.recited?.take())

        override fun failedOver(why: String) {
            promoted = false
            try { onFailover(why) } catch (_: Exception) {}
        }
    }

    private fun rawOn(backend: Int, heads: Int, recited: Boolean, take: Long?): RawStream {
        val out = IntArray(2)
        val s = CoreNative.streamCreateOn(m().handle, backend, out)
        if (s == 0L) throw CoreException(out[0], 0, "qlc_stream_create_on")
        return CoreRaw(s, heads, recited, take)
    }

    /**
     * A take that may be promoted live: the take asked for the accelerator, none is promoted yet, the
     * recognizer gave live hooks, and a build is being loaded or is prepared (so it may become ready during the take).
     * The one-stream guard is the take's, for the whole take: the attempt's accelerator stream runs beside its CPU
     * stream (the Core allows an accelerator stream and a CPU stream live together), and no golden run comes between.
     */
    override fun createStream(heads: Set<HeadId>, accelerator: Boolean, input: LiveInput): TajweedEngineStream {
        val hooks = live
        if (!accelerator || promoted || hooks == null || !(liveLoading || prepared != null)) return createStream(heads, accelerator)
        if (!liveStream.compareAndSet(false, true)) throw RecognizerException.SessionActive()
        try {
            val mh = m().handle
            val me = Thread.currentThread()
            val k = synchronized(idleLock) { idle.also { idle = null } }
            val kept = if (k != null && k.model == mh && k.thread === me) k.stream else {
                k?.let { CoreNative.streamDestroy(it.stream) }
                0L
            }
            val s = if (kept != 0L) {
                CoreNative.streamReset(kept)
                kept
            } else {
                StageClock.streamCreates.incrementAndGet()
                val out = IntArray(2)
                CoreNative.streamCreate(mh, out).takeIf { it != 0L } ?: throw RecognizerException.EngineFailed("qlc_stream_create: ${Core.statusName(out[0])}")
            }
            val mask = mask(heads + HeadId.BASE_HEADS)
            val raw = try { CoreRaw(s, mask, recited = true) } catch (e: Throwable) {
                CoreNative.streamDestroy(s)
                throw e
            }
            val r = LiveRunner(raw, sampleRate, chunkMs, mask, hooks, input, liveEngine) { left ->
                currentLive = null
                // a take that ends on the CPU engine keeps its stream for the next take, as any CPU take
                val h = (left as? CoreRaw)?.detach() ?: 0L
                if (h != 0L) {
                    val keptNow = model?.handle == mh && synchronized(idleLock) {
                        if (idle == null) {
                            idle = Idle(mh, h, Thread.currentThread())
                            true
                        } else false
                    }
                    if (!keptNow) CoreNative.streamDestroy(h)
                } else {
                    left?.close()
                }
                liveStream.set(false)
            }
            currentLive = r
            return r
        } catch (e: Throwable) {
            liveStream.set(false)
            throw e
        }
    }

    /** A Core stream as [LiveRunner] drives it; [recited]: the take's recited journal is fed from it (CPU streams). */
    private inner class CoreRaw(private var s: Long, private val heads: Int, private val recited: Boolean, private val take: Long? = null) : RawStream {
        private var seen = 0

        init {
            if (CoreNative.streamSetHeads(s, heads) < 0) throw RecognizerException.EngineFailed("qlc_stream_set_heads refused")
        }

        private fun take(): List<HeadValues> {
            val n = CoreNative.streamFrames(s)
            if (n < 0) throw RecognizerException.EngineFailed("qlc_stream_heads failed")
            if (n <= seen) return emptyList()
            val out = chunks(s, seen, n)
            seen = n
            return out
        }

        override fun push(x: FloatArray, off: Int, n: Int): List<HeadValues> {
            val r = CoreNative.streamPush(s, x, off, n)
            if (r < 0) throw CoreException(r, 0, "qlc_stream_push")
            return take()
        }

        override fun finish(): List<HeadValues> {
            val r = CoreNative.streamFinish(s)
            if (r < 0) throw CoreException(r, 0, "qlc_stream_finish")
            return take()
        }

        override fun fed() {
            if (recited && s != 0L) feed(s, take)
        }

        override fun feedUnits(units: IntArray) {
            if (recited && units.isNotEmpty()) append(units, take)
        }

        /** The stream's handle, given up (kept for the next take); 0 once closed. */
        fun detach(): Long {
            val h = s
            s = 0
            return h
        }

        override fun close() {
            if (s != 0L) {
                CoreNative.streamDestroy(s)
                s = 0
            }
        }
    }

    /**
     * The golden clips through a stream on the prepared program and one on the CPU engine, in turn (engine thread):
     * per clip the accelerator's heads and the CPU's, every head of the take, and the compute time of each warm chunk
     * of both (the measure stage: the audio pushed a chunk at a time, as a live take, the first chunk of each take left
     * out). Null when a take is open (try later). The clips are at 16 kHz; the model resamples from the rate it was
     * opened for, so they are brought to it.
     */
    override fun goldenRuns(clips: List<Pair<String, FloatArray>>): GoldenRuns? {
        if (!liveStream.compareAndSet(false, true)) return null
        try {
            synchronized(idleLock) { idle?.also { idle = null } }?.let { CoreNative.streamDestroy(it.stream) }
            val mh = m().handle
            val acc = ArrayList<Double>()
            val cpu = ArrayList<Double>()
            val runs = clips.map { (id, pcm16) ->
                val pcm = Golden.resample(pcm16, 16_000, sampleRate)
                Triple(id, listOf(collect(mh, Core.BACKEND_ACCEL, pcm, acc)), listOf(collect(mh, Core.BACKEND_CPU, pcm, cpu)))
            }
            return GoldenRuns(runs, acc, cpu)
        } finally {
            liveStream.set(false)
        }
    }

    /** One whole take on a stream of [backend]: every head, as one value set; each warm chunk's compute ms into [times]. */
    private fun collect(mh: Long, backend: Int, pcm: FloatArray, times: MutableList<Double>): HeadValues {
        val out = IntArray(2)
        val s = CoreNative.streamCreateOn(mh, backend, out)
        if (s == 0L) throw CoreException(out[0], 0, "qlc_stream_create_on")
        try {
            if (CoreNative.streamSetHeads(s, mask(HeadId.entries.toSet())) < 0) throw CoreException(Core.E_ARG, 0, "qlc_stream_set_heads")
            // a chunk's audio a push, as a live take feeds it: the time of the pushes up to a chunk is that chunk's
            val piece = maxOf(1, chunkMs * sampleRate / 1000)
            val step = maxOf(1, chunkMs / 40)
            var at = 0
            var chunks = 0
            var pending = 0L
            while (at < pcm.size) {
                val k = minOf(piece, pcm.size - at)
                val t0 = System.nanoTime()
                val r = CoreNative.streamPush(s, pcm, at, k)
                pending += System.nanoTime() - t0
                if (r < 0) throw CoreException(r, 0, "qlc_stream_push")
                at += k
                val made = maxOf(0, CoreNative.streamFrames(s)) / step - chunks
                if (made > 0) {
                    val each = pending / 1e6 / made
                    // the first chunk of a take is not warm (lazy initialisation, the first invocation)
                    repeat(made) { i -> if (chunks + i > 0) times.add(each) }
                    chunks += made
                    pending = 0L
                }
            }
            val r = CoreNative.streamFinish(s)
            if (r < 0) throw CoreException(r, 0, "qlc_stream_finish")
            val n = CoreNative.streamFrames(s)
            val arrays = if (n > 0) CoreNative.streamHeads(s, 0, n) else null
            val m = HashMap<HeadId, FloatArray>()
            if (arrays != null) for ((i, h) in HeadId.entries.withIndex()) arrays[i]?.let { m[h] = it }
            return HeadValues(maxOf(n, 0), m)
        } finally {
            CoreNative.streamDestroy(s)
        }
    }

    // ---------------------------------------------------------------- streams

    override fun createStream(): TajweedEngineStream = open(HeadId.BASE_HEADS, keep = false)

    override fun createStream(heads: Set<HeadId>): TajweedEngineStream = open(heads + HeadId.BASE_HEADS, keep = true)

    override fun createStream(heads: Set<HeadId>, accelerator: Boolean): TajweedEngineStream {
        if (!accelerator || !promoted) return createStream(heads)
        if (!liveStream.compareAndSet(false, true)) throw RecognizerException.SessionActive()
        val out = IntArray(2)
        val s = try { CoreNative.streamCreateOn(m().handle, Core.BACKEND_ACCEL, out) } catch (e: Throwable) {
            liveStream.set(false)
            throw e
        }
        if (s == 0L) {
            // the program would not take a stream: this take and the later ones run on the CPU
            liveStream.set(false)
            promoted = false
            try { onFailover("stream_create ${Core.statusName(out[0])}") } catch (_: Exception) {}
            return createStream(heads)
        }
        return try {
            Accel(s, mask(heads + HeadId.BASE_HEADS))
        } catch (e: Throwable) {
            CoreNative.streamDestroy(s)
            liveStream.set(false)
            throw e
        }
    }

    private fun open(heads: Set<HeadId>, keep: Boolean): TajweedEngineStream {
        if (!liveStream.compareAndSet(false, true)) throw RecognizerException.SessionActive()
        return try {
            val mh = m().handle
            val me = Thread.currentThread()
            val k = synchronized(idleLock) { idle.also { idle = null } }
            val kept = if (k != null && keep && k.model == mh && k.thread === me) k.stream else {
                k?.let { CoreNative.streamDestroy(it.stream) }
                0L
            }
            val s = if (kept != 0L) {
                CoreNative.streamReset(kept)
                kept
            } else {
                StageClock.streamCreates.incrementAndGet()
                val out = IntArray(2)
                CoreNative.streamCreate(mh, out).takeIf { it != 0L } ?: throw RecognizerException.EngineFailed("qlc_stream_create: ${Core.statusName(out[0])}")
            }
            Stream(s, mask(heads), keep)
        } catch (e: Throwable) {
            liveStream.set(false)
            throw e
        }
    }

    /** The chunks of frames [from, to) of stream [s]: every head it computes, split at the context's chunk size. */
    private fun chunks(s: Long, from: Int, to: Int): List<HeadValues> {
        if (to <= from) return emptyList()
        val arrays = CoreNative.streamHeads(s, from, to) ?: throw RecognizerException.EngineFailed("qlc_stream_heads failed")
        val lp = arrays[HeadId.LOG_PROBS.ordinal] ?: throw RecognizerException.EngineFailed("the stream has no log_probs")
        val n = to - from
        val top2 = TopK.top2(lp, n, HeadId.LOG_PROBS.width)
        val step = if (chunkMs > 0) chunkMs / 40 else n
        val out = ArrayList<HeadValues>()
        var at = 0
        while (at < n) {
            val k = minOf(step, n - at)
            val m = HashMap<HeadId, FloatArray>()
            for ((i, head) in HeadId.entries.withIndex()) {
                val a = arrays[i] ?: continue
                val per = (if (head.frameMs == 40) 1 else 2) * head.width
                m[head] = a.copyOfRange(at * per, (at + k) * per)
            }
            out.add(HeadValues(k, m, top2.copyOfRange(at * 5, (at + k) * 5)))
            at += k
        }
        return out
    }

    private fun feed(s: Long, take: Long? = null) {
        val r = build.recited ?: return
        try {
            val c = build.leases.core() ?: return
            r.fed(c, s, take)
        } catch (_: Exception) {
            // the count never disturbs recognition
        }
    }

    private fun append(units: IntArray, take: Long?) {
        val r = build.recited ?: return
        try {
            val c = build.leases.core() ?: return
            r.appended(c, units, take)
        } catch (_: Exception) {
        }
    }

    private inner class Stream(private var s: Long, private val heads: Int, private val keep: Boolean) : TajweedEngineStream {
        private var seen = 0

        init {
            if (CoreNative.streamSetHeads(s, heads) < 0) throw RecognizerException.EngineFailed("qlc_stream_set_heads refused")
        }

        private fun take(): List<HeadValues> {
            val n = CoreNative.streamFrames(s)
            if (n < 0) throw RecognizerException.EngineFailed("qlc_stream_heads failed")
            if (n <= seen) return emptyList()
            val out = chunks(s, seen, n)
            seen = n
            return out
        }

        override fun pushAudio(samples: FloatArray, offset: Int, length: Int): List<HeadValues> {
            val t0 = if (StageClock.on) System.nanoTime() else 0L
            if (CoreNative.streamPush(s, samples, offset, length) < 0) throw RecognizerException.EngineFailed("qlc_stream_push failed")
            val t1 = if (StageClock.on) StageClock.lap(StageClock.FORWARD, t0) else 0L
            val out = take()
            if (out.isNotEmpty()) feed(s)
            if (StageClock.on) StageClock.lap(StageClock.COPY_OUT, t1)
            return out
        }

        override fun finish(): List<HeadValues> {
            if (CoreNative.streamFinish(s) < 0) throw RecognizerException.EngineFailed("qlc_stream_finish failed")
            val out = take()
            feed(s)
            return out
        }

        override fun reset() {
            CoreNative.streamReset(s)
            CoreNative.streamSetHeads(s, heads)
            seen = 0
        }

        override fun close() {
            if (s != 0L) {
                val mh = model?.handle ?: 0L
                val kept = keep && mh != 0L && synchronized(idleLock) {
                    if (idle == null) {
                        idle = Idle(mh, s, Thread.currentThread())
                        true
                    } else false
                }
                if (!kept) CoreNative.streamDestroy(s)
                s = 0
                liveStream.set(false)
            }
        }
    }

    /**
     * A take on the accelerator program, with the 2.0.2 failover: the take's audio is kept; when a push or the finish
     * fails, a CPU stream gets all of it again and the take goes on there, its chunks replacing the delivered ones from
     * the first ([takeRedo] 0 once), and the engine runs later takes on the CPU.
     */
    private inner class Accel(private var s: Long, private val heads: Int) : TajweedEngineStream {
        private var seen = 0
        private var onCpu = false
        private var redo = -1
        /** The take's audio for the failover, in blocks outside the Java heap where the platform has such memory (SDK
         *  4.0.5: one array of a 20-minute take at 48 kHz was 230 MB on the app's heap, more than it may hold). */
        private val audio = TakeAudio()
        /** The take's audio could not be kept (no block from the platform or the heap): no failover for this take. */
        private var audioLost = false
        private var heapSaid = false

        init {
            if (CoreNative.streamSetHeads(s, heads) < 0) throw RecognizerException.EngineFailed("qlc_stream_set_heads refused")
        }

        override val backend: Backend get() = if (onCpu) Backend.CPU else Backend.NPU

        private fun keepAudio(x: FloatArray, off: Int, n: Int) {
            if (onCpu || n <= 0 || audioLost) return
            val ok = audio.append(x, off, n)
            if (audio.heapBlocks > 0 && !heapSaid) {
                heapSaid = true
                LiveDiagnosis.audioOnHeap()
            }
            if (!ok) {
                // the take goes on on the accelerator; a failure of it later can no longer move it to the CPU engine
                audioLost = true
                LiveDiagnosis.audioDropped(audio.failure ?: "unknown")
            }
        }

        private fun take(): List<HeadValues> {
            val n = CoreNative.streamFrames(s)
            if (n < 0) throw RecognizerException.EngineFailed("qlc_stream_heads failed")
            if (n <= seen) return emptyList()
            val out = chunks(s, seen, n)
            seen = n
            return out
        }

        /** The take moves to a CPU stream: its audio so far pushed again there; every chunk so far, to replace. */
        private fun failover(why: String): List<HeadValues> {
            if (audioLost) throw RecognizerException.EngineFailed("the accelerator failed ($why) and the take's audio could not be kept for the CPU engine")
            CoreNative.streamDestroy(s)
            s = 0
            promoted = false
            onCpu = true
            try { onFailover(why) } catch (_: Exception) {}
            val out = IntArray(2)
            val cpu = CoreNative.streamCreateOn(m().handle, Core.BACKEND_CPU, out)
            if (cpu == 0L) throw RecognizerException.EngineFailed("the accelerator failed ($why) and no CPU stream could take the take: ${Core.statusName(out[0])}")
            s = cpu
            if (CoreNative.streamSetHeads(s, heads) < 0) throw RecognizerException.EngineFailed("qlc_stream_set_heads refused")
            // the whole take again, a second at a time (its chunks are the same whatever the pieces)
            audio.forEachPiece(maxOf(1, sampleRate)) { x, k ->
                if (CoreNative.streamPush(s, x, 0, k) < 0) throw RecognizerException.EngineFailed("qlc_stream_push failed on the CPU")
            }
            audio.clear()
            seen = 0
            redo = 0
            return take()
        }

        override fun pushAudio(samples: FloatArray, offset: Int, length: Int): List<HeadValues> {
            keepAudio(samples, offset, length)
            val r = CoreNative.streamPush(s, samples, offset, length)
            if (r < 0) {
                if (onCpu) throw RecognizerException.EngineFailed("qlc_stream_push failed")
                return failover("push ${Core.statusName(r)}").also { if (it.isNotEmpty()) feed(s) }
            }
            val out = take()
            if (out.isNotEmpty()) feed(s)
            return out
        }

        override fun finish(): List<HeadValues> {
            val r = CoreNative.streamFinish(s)
            if (r < 0) {
                if (onCpu) throw RecognizerException.EngineFailed("qlc_stream_finish failed")
                val again = failover("finish ${Core.statusName(r)}")
                if (CoreNative.streamFinish(s) < 0) throw RecognizerException.EngineFailed("qlc_stream_finish failed on the CPU")
                val out = again + take()
                feed(s)
                return out
            }
            val out = take()
            feed(s)
            return out
        }

        override fun takeRedo(): Int = redo.also { redo = -1 }

        override fun reset() {
            CoreNative.streamReset(s)
            CoreNative.streamSetHeads(s, heads)
            seen = 0
            audio.clear()
        }

        override fun close() {
            audio.clear()
            if (s != 0L) {
                CoreNative.streamDestroy(s)
                s = 0
                liveStream.set(false)
            }
        }
    }

    override fun close() {
        // a prepare in progress ends first: the Core's model is never closed under it
        synchronized(prepareLock) {
            val mm = model ?: return
            // a live attempt's accelerator thread that did not come back in time: a stream on a program
            // never outlives its model
            LiveThreads.await(LiveRunner.RELEASE_WAIT_MS)
            model = null
            promoted = false
            prepared = null
            val kept = synchronized(idleLock) { idle?.takeIf { it.model == mm.handle }?.also { idle = null } }
            kept?.let { CoreNative.streamDestroy(it.stream) }
            build.closed(mm)
        }
    }

    /** An engine stream between takes: its model, its handle, the thread that ran it (its pool's pin). */
    private class Idle(val model: Long, val stream: Long, val thread: Thread)

    companion object {
        private val liveStream = AtomicBoolean(false)
        private val idleLock = Any()
        private var idle: Idle? = null

        /** Whether the process's one engine stream is taken now. */
        internal val streamLive: Boolean get() = liveStream.get()

        /** The Core's QLC_HEADS bits of [heads] (HeadId order is the bit order). */
        fun mask(heads: Set<HeadId>): Int = heads.fold(0) { m, h -> m or (1 shl h.ordinal) }
    }
}
