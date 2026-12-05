package ai.quranlab.tajweedformer.core

import ai.quranlab.tajweedformer.Backend
import ai.quranlab.tajweedformer.HeadId
import ai.quranlab.tajweedformer.HeadKind
import ai.quranlab.tajweedformer.HeadValues
import ai.quranlab.tajweedformer.ModelManifest
import ai.quranlab.tajweedformer.RecognizerException
import ai.quranlab.tajweedformer.TajweedEngineStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * One engine stream as [LiveRunner] drives it: the Core's stream on the CPU engine or on the accelerator's program
 * ([CoreTajweedEngine]), or a test's stand-in. A failure of the engine is thrown.
 */
internal interface RawStream {
    /** [n] samples of [x] from [off]: the chunks they complete. */
    fun push(x: FloatArray, off: Int, n: Int): List<HeadValues>

    /** The end of the take: the chunks the flush completes. */
    fun finish(): List<HeadValues>

    /** After a call that gave chunks: the take's recited journal fed from this stream (the take's greedy units so far,
     *  qlc_recited_feed_stream). The CPU stream up to a live swap; from the swap the accelerator's, on its own thread,
     *  when its replay was the whole take. */
    fun fed() {}

    /** [units] appended to the take's recited journal (qlc_recited_feed): after a swap whose replay was not the whole
     *  take, the accelerator's units of the chunks after the CPU stream's. */
    fun feedUnits(units: IntArray) {}

    fun close()
}

/** What [LiveRunner] needs of the engine it runs on. Every call on the recognizer's engine thread but [openAccelerator]
 *  (on the attempt's NPU thread). */
internal interface LiveEngine {
    /** 30.1, ready: the build of the take's key is promoted and its program loaded. */
    val ready: Boolean

    /** A build is being loaded for this engine (a promotion attempt runs): it may become ready during the take. */
    val loading: Boolean

    /** A stream on the prepared program (QLC_BACKEND_ACCEL) computing [heads] (the Core's mask); throws when none can be
     *  made. Called on the attempt's NPU thread, which makes every later call of the stream. */
    fun openAccelerator(heads: Int): RawStream

    /** A stream on the CPU engine for the 2.0.2 failover after a swap; throws when none can be made. */
    fun openCpu(heads: Int): RawStream

    /** The 2.0.2 failover took a take that had swapped back to the CPU engine: later takes run on the CPU. */
    fun failedOver(why: String)
}

/**
 * Per take, what the Session knows that live promotion needs (30.1, 30.2): written by the Session's threads, read by the
 * runner on the engine thread. Times are [now]'s (a monotonic clock in ms).
 */
internal class LiveInput {
    /** `microphone`, `realtime` (a clip or samples at real-time pace, or audio pushed at its pace) or `fast` (read as fast
     *  as possible: no chunk is late). Set before the take's first audio. */
    @Volatile var source: String = "realtime"

    /** When the newest piece of audio was taken from its source; -1: read as fast as possible (pushed ahead of real
     *  time). */
    @Volatile var takenAtMs: Long = -1

    /** The samples of a take from a clip or samples (`listen(from)`); -1: the microphone or pushed audio. */
    @Volatile var sourceSamples: Long = -1

    /** Interruptions begun and ended so far (30.1: a stall while one lasts). */
    val interruptions = AtomicInteger()
    val resumes = AtomicInteger()

    companion object {
        fun now(): Long = System.nanoTime() / 1_000_000
    }
}

/** How a live attempt ended (30.6), for the recognizer to write the record by. */
internal class LiveEnd(
    val outcome: String,
    /** [LiveDecide.recordUpdate]: `disagreement`, `deadline_miss`, `by_cause` or null. */
    val record: String?,
    /** `accel_failed`: `exception`, `non_finite`, `out_of_range` or `deadline`. */
    val cause: String?,
    val detail: String,
    val exact: Boolean,
    val fromChunk: Int?,
)

/**
 * What the recognizer gives a take that may be promoted live: the take's context and word bar, the build's signed
 * tolerance, the config's flag, the device's conditions, and where the outcome and the tally go. [constants] and
 * [clock] are the tests' (a released build: [LiveConstants.RELEASED] and [LiveInput.now]).
 */
internal class LiveHooks(
    val context: String,
    val wordBar: Int,
    val tolerance: ModelManifest.RawTolerance?,
    /** `flags.live_promotion` as the signed config in force sends it (null when absent; only false is off, 30.8). */
    val flag: () -> Any? = { null },
    /** 30.2 items 6 to 8: battery saver, battery, charging, thermal (read off the audio path, at most every
     *  [conditionsEveryMs]). */
    val conditions: () -> LiveConditions = { LiveConditions() },
    /** An attempt ended; called on the engine thread once the accelerator's stream is gone. */
    val ended: (LiveEnd) -> Unit = {},
    /** 30.9: the take's tally, at its end, when not empty. */
    val tally: (Map<String, Any?>) -> Unit = {},
    val constants: LiveConstants = LiveConstants.RELEASED,
    val clock: () -> Long = { LiveInput.now() },
    val conditionsEveryMs: Long = 5_000,
    /** What the runner did, for the device proof (null: nothing). */
    val log: ((String) -> Unit)? = null,
)

/** 30.10: diagnose().backend.live, for the process: attempts, swaps, the last outcome (or `running`), the last swap's
 *  fromChunk. */
internal object LiveDiagnosis {
    @Volatile var attempts = 0L
        private set
    @Volatile var swaps = 0L
        private set
    @Volatile var last: String? = null
        private set
    @Volatile var lastFromChunk: Int? = null
        private set

    @Synchronized fun started() {
        attempts++
        last = "running"
    }

    @Synchronized fun ended(outcome: String, fromChunk: Int?) {
        last = outcome
        if (outcome == "swapped") {
            swaps++
            lastFromChunk = fromChunk
        }
    }

    /** Takes whose kept audio ([TakeAudio]) needed the Java heap for a block, and takes that could not keep it. */
    @Volatile var heapTakes = 0L
        private set
    @Volatile var droppedTakes = 0L
        private set
    /** Why the last take that could not keep its audio could not (the errors' classes), or null. */
    @Volatile var lastDropped: String? = null
        private set

    @Synchronized fun audioOnHeap() {
        heapTakes++
    }

    @Synchronized fun audioDropped(why: String) {
        droppedTakes++
        lastDropped = why
    }

    /** The `live` object, or null before any attempt and any trouble with a take's audio in the process. After the
     *  contract's four fields, `audio` when a take's kept audio needed the heap or could not be kept: counts and the
     *  errors' classes only. */
    @Synchronized fun json(): Map<String, Any?>? {
        if (attempts == 0L && heapTakes == 0L && droppedTakes == 0L) return null
        val o = linkedMapOf<String, Any?>("attempts" to attempts, "swaps" to swaps, "last" to last)
        lastFromChunk?.let { o["lastFromChunk"] = it }
        if (heapTakes > 0 || droppedTakes > 0) {
            o["audio"] = linkedMapOf<String, Any?>("heapTakes" to heapTakes, "droppedTakes" to droppedTakes).apply {
                lastDropped?.let { put("lastDropped", it) }
            }
        }
        return o
    }

    @Synchronized internal fun resetForTests() {
        attempts = 0; swaps = 0; last = null; lastFromChunk = null
        heapTakes = 0; droppedTakes = 0; lastDropped = null
    }
}

/**
 * The checks of an accelerator chunk (2.0.2, as the Apple SDK makes them): NaN or infinite values, and values out of a
 * head's range (log-probabilities above 0.01 or below -10,000, probabilities outside -0.01 to 1.01, logits beyond
 * 10,000). The cause (`non_finite`, `out_of_range`) and which head, or null.
 */
internal object HeadsCheck {
    private const val LOG_CEIL = 0.01f
    private const val LOG_FLOOR = -10_000f
    private const val PROB_SLACK = 0.01f
    private const val LOGIT_LIMIT = 10_000f

    fun check(h: HeadValues): Pair<String, String>? {
        for (id in HeadId.entries) {
            val v = h[id] ?: continue
            for (x in v) {
                if (!x.isFinite()) return "non_finite" to "${id.key} is NaN or infinite"
                val bad = when (id.kind) {
                    HeadKind.LOG_PROBS -> x > LOG_CEIL || x < LOG_FLOOR
                    HeadKind.PROBS -> x < -PROB_SLACK || x > 1 + PROB_SLACK
                    HeadKind.LOGIT -> Math.abs(x) > LOGIT_LIMIT
                }
                if (bad) return "out_of_range" to "${id.key} has $x"
            }
        }
        return null
    }
}

/**
 * Contract 30 on Android (SDK 4.0.5, LIVE_PROMOTION_41.md 30.13): a take that starts on the CPU engine while a build of
 * its key is being loaded moves to the accelerator mid-take once the build is ready, at a chunk boundary with no letter
 * open. The decide is [LiveTake] (30.11), fed from the recognizer's engine thread; this runner carries out its actions.
 *
 * - **The audio** (30.13): the take's whole audio from its first sample, at the take's rate, while a build may become
 *   ready (and after a swap, for the 2.0.2 failover, which pushes all of it again on a CPU stream, every chunk from 0
 *   replaced). Dropped once the take can no longer be promoted (no build loading or ready, or an attempt ended without
 *   a swap). The replay uses its last 30 s (30.3): the decide's samples are 16 kHz ones, converted at the take's rate.
 * - **The accelerator** runs on a thread of its own (the attempt's NPU thread: every call of its stream is made there),
 *   never on the engine thread: the replay a chunk at a time, then each later piece of the take in the same pieces, in
 *   order. Its chunks reach the decide at the next CPU call, so the CPU engine keeps serving the take meanwhile. A
 *   chunk that throws, is NaN or infinite or out of range fails the attempt (`accel_failed`); one that has not caught
 *   up with the CPU engine within the stall bound (20 s of audio) ends it (`aborted`).
 * - **The swap** (30.5): the CPU stream is destroyed (its recited journal is closed with the chunks it saw), the
 *   accelerator's chunks from `fromChunk` are handed out, nothing is handed out again, and [takeLiveSwap] says
 *   `fromChunk` once. From there the take is an accelerator take: each call waits for the NPU thread (bounded), and
 *   any fault (an exception, NaN, a value out of range, no answer in time) takes it back to the CPU engine with the
 *   2.0.2 failover.
 *
 * Not thread safe: the engine thread only.
 */
internal class LiveRunner(
    cpu: RawStream,
    /** The take's input rate (the model's resampler takes it). */
    private val rate: Int,
    private val chunkMs: Int,
    /** The Core's head mask of the take (the CPU's and the accelerator's streams compute the same heads). */
    private val heads: Int,
    private val hooks: LiveHooks,
    private val input: LiveInput,
    private val engine: LiveEngine,
    /** Where the take's audio is kept, from its first sample (input rate), while it may be needed (tests give their own
     *  blocks). */
    private val audio: TakeAudio = TakeAudio(),
    /** The take ended: the CPU stream still open (null after a swap), for the engine to keep or destroy. */
    private val onClose: (RawStream?) -> Unit,
) : TajweedEngineStream {
    private var cpu: RawStream? = cpu
    private val c = hooks.constants
    private val take: LiveTake
    /** The take's audio could not be kept after its swap: a failover cannot give the CPU engine the whole take. */
    private var audioLost = false
    private var heapSaid = false
    private var keeping = true
    /** The audio went because no build was loading or ready: a build ready later is not this take's (none was kept). */
    private var invisible = false
    /** Input samples taken so far, and as 16 kHz samples (the decide's unit). */
    private var taken = 0L
    private val n16: Long get() = taken * LiveConstants.RATE / rate
    /** The next take chunk the CPU engine gives, and the next one handed out. */
    private var cpuNext = 0
    private var handed = 0
    private var fedReady = false
    private var seenInterruptions = 0
    private var seenResumes = 0
    private var deviceAt = Long.MIN_VALUE
    private var device = LiveConditions()
    private var fedConditions: LiveConditions
    private var ended = false
    private var closed = false

    /** The CPU chunks of the call in progress and those kept for windows, by take chunk. */
    private val cpuHeads = HashMap<Int, HeadValues>()
    private val accHeads = HashMap<Int, HeadValues>()
    /** Take chunks below this are never judged again. */
    private var keepFrom = 0
    private var out = ArrayList<HeadValues>()
    @Volatile private var npu: Npu? = null
    private var plan: LivePlan? = null
    private var attemptAt = 0L
    private var replayStart16 = 0L
    private var pendingEnd: LiveEnd? = null
    private var note: String? = null
    private var failure: Pair<String, String>? = null

    /** After a swap the accelerator serves; after a failover a CPU stream again. */
    private var swapped = false
    private var onCpuAgain = false
    private var redo = -1
    private var swapFrom = -1

    /** 30.8: the flag as read for the take. */
    private val flagOn: Boolean

    init {
        device = readDevice(hooks.clock())
        fedConditions = conditionsNow()
        val flag = try { hooks.flag() } catch (_: Exception) { null }
        flagOn = LiveDecide.configValue(flag)
        take = LiveTake(hooks.context, hooks.wordBar, source = input.source, flag = flag, appCpu = false,
            conditions = fedConditions, c = c)
    }

    override val backend: Backend get() = if (swapped && !onCpuAgain) Backend.NPU else Backend.CPU

    /** The decide's state (tests and the proof): cpu, rebuild, committed, accel, failed_over, done, ended. */
    val state: String get() = take.state

    private fun log(s: String) {
        val l = hooks.log ?: return
        try { l(s) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- the take's calls

    override fun pushAudio(samples: FloatArray, offset: Int, length: Int): List<HeadValues> {
        out = ArrayList()
        val now = hooks.clock()
        if (swapped) {
            keep(samples, offset, length)
            taken += length
            if (onCpuAgain) return cpuAgain(samples, offset, length)
            acceleratorStep(now) { n -> n.piece(samples.copyOfRange(offset, offset + length)) }
            return finishCall()
        }
        // before this piece: a replay that starts here holds the take's audio up to it, and the piece follows it
        observe(now)
        keep(samples, offset, length)
        taken += length
        val cs = cpu!!.push(samples, offset, length)
        if (cs.isNotEmpty()) cpuFed(cs)
        // the accelerator first (30.3, 30.4): this piece after the replay, and its chunks so far to the decide. A replay
        // that starts at one of this call's CPU chunks holds this piece already
        npu?.let { n ->
            if (live) n.piece(samples.copyOfRange(offset, offset + length))
            drainAccelerator(now)
        }
        cpuChunks(cs, now)
        return finishCall()
    }

    override fun finish(): List<HeadValues> {
        out = ArrayList()
        val now = hooks.clock()
        if (swapped && onCpuAgain) {
            val cs = cpu!!.finish()
            cpu!!.fed()
            out.addAll(cs)
            endTake(now)
            return finishCall()
        }
        if (!swapped) {
            observe(now)
            val cs = cpu!!.finish()
            cpuFed(cs)
            npu?.let { drainAccelerator(now) }
            cpuChunks(cs, now)
        }
        // a swap at one of the flush's chunks, or before: the accelerator's flush gives the rest
        if (swapped && !onCpuAgain) acceleratorStep(now) { n -> n.finish() }
        endTake(now)
        return finishCall()
    }

    override fun reset() {
        // a take is never reset in place (RecognizerSession makes a stream a take)
        throw UnsupportedOperationException("a live take is not reset")
    }

    override fun takeRedo(): Int = redo.also { redo = -1 }

    override fun takeLiveSwap(): Int = swapFrom.also { swapFrom = -1 }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (!ended) endTake(hooks.clock())
        } catch (_: Exception) {
        }
        npu?.release(wait = true)
        npu = null
        val left = cpu
        cpu = null
        audio.clear()
        onClose(left)
    }

    /** The program is about to be released (engine thread, between calls): an attempt that runs ends (`aborted`), its
     *  accelerator stream destroyed first. */
    fun acceleratorGone() {
        if (!live) return
        val now = hooks.clock()
        note = "the build stopped being ready"
        out = ArrayList()
        perform(take.unready(now), now)
        fedReady = false
        applyEnd()
    }

    /** Tests and the device proof: waits until the attempt's accelerator has run everything queued (at most [ms]);
     *  true when it has (or none runs). */
    internal fun awaitAccelerator(ms: Long): Boolean = npu?.await(ms) ?: true

    /** Tests: the samples of the take's audio kept now. */
    internal val keptSamples: Int get() = audio.size.toInt()

    private fun finishCall(): List<HeadValues> {
        applyEnd()
        prune()
        dropAudioWhenUnused()
        handed += out.size
        return out
    }

    // ---------------------------------------------------------------- the inputs of the decide

    private val live: Boolean get() = take.state == "rebuild" || take.state == "committed"

    /** What changed since the last call: interruptions, the device's conditions, the build's readiness, the stall bound
     *  of the accelerator's catch-up. */
    private fun observe(now: Long) {
        val i = input.interruptions.get()
        val r = input.resumes.get()
        while (seenInterruptions < i) {
            seenInterruptions++
            perform(take.interrupted(now), now)
            if (seenResumes < r) {
                seenResumes++
                perform(take.resumed(now), now)
            }
        }
        while (seenResumes < r) {
            seenResumes++
            perform(take.resumed(now), now)
        }
        if (now - deviceAt >= hooks.conditionsEveryMs) device = readDevice(now)
        val cond = conditionsNow()
        if (cond != fedConditions) {
            fedConditions = cond
            perform(take.cond(now, cond), now)
        }
        // a take whose audio went because no build could become ready is no live take; one whose audio went because the
        // decide holds it anyway (the flag, the bound) still says so (30.9 held)
        val ready = !invisible && engine.ready
        if (ready != fedReady) {
            fedReady = ready
            perform(if (ready) take.ready(now, n16) else take.unready(now), now)
        }
        // 30.3 and the stall bound: an accelerator that has not caught up with the CPU engine 20 s of audio after the
        // replay started ends the attempt (it would cost both engines for the rest of the take)
        val n = npu
        if (n != null && take.state == "rebuild" && !n.caughtUp && n16 - replayStart16 > c.stallWaitMs.toLong() * LiveConstants.RATE / 1000) {
            note = "the accelerator did not catch up with the take within ${c.stallWaitMs} ms of audio"
            perform(take.unready(now), now)
            fedReady = false
        }
    }

    private fun readDevice(now: Long): LiveConditions {
        deviceAt = now
        return try { hooks.conditions() } catch (_: Exception) { device }
    }

    /** 30.2's conditions now: the device's, and how much of a clip's source is left (whole seconds, rounded down). */
    private fun conditionsNow(): LiveConditions {
        val left = if (input.sourceSamples >= 0) Math.floorDiv(maxOf(0L, input.sourceSamples - taken), rate.toLong()).toDouble() else null
        return device.copy(sourceLeftSeconds = left, finishing = false)
    }

    /** The CPU engine's chunks of this call to the decide (30.1: late when handed out more than a chunk after its
     *  audio was taken from the source). */
    private fun cpuChunks(cs: List<HeadValues>, now: Long) {
        val at = input.takenAtMs
        val late = input.source != "fast" && at >= 0 && now - at > chunkMs
        for (h in cs) {
            val k = cpuNext++
            // after a swap in this call the CPU engine's later chunks are in flight: dropped (the decide drops them too)
            if (swapped) continue
            cpuHeads[k] = h
            perform(take.cpu(now, k, n16, tail(h), late), now)
        }
    }

    /** The take chunk of the CPU stream's last chunk the journal was fed with, and its last frame's greedy id. */
    private var cpuFedThrough = -1
    private var cpuFedLastId = -1

    /** Before the swap: the CPU stream feeds the journal after a call ([cs]: its chunks, which [cpuChunks] numbers next). */
    private fun cpuFed(cs: List<HeadValues>) {
        cpu!!.fed()
        if (cs.isEmpty()) return
        cpuFedThrough = cpuNext + cs.size - 1
        cpuFedLastId = greedyIds(cs.last()).lastOrNull() ?: cpuFedLastId
    }

    /** 30.5: the greedy ids of the chunk's last frames of `log_probs` (the lowest id on ties). */
    private fun tail(h: HeadValues): IntArray {
        val lp = h[HeadId.LOG_PROBS] ?: return IntArray(0)
        val w = HeadId.LOG_PROBS.width
        val n = h.n40
        val k = minOf(n, maxOf(2, c.pauseFrames))
        return IntArray(k) { j ->
            val f = n - k + j
            var best = 0
            for (x in 1 until w) if (lp[f * w + x] > lp[f * w + best]) best = x
            best
        }
    }

    // ---------------------------------------------------------------- the decide's actions

    private fun perform(actions: List<LiveAction>, now: Long) {
        for (a in actions) {
            when (a) {
                is LiveAction.Emit -> {
                    val h = (if (a.engine == "cpu") cpuHeads[a.chunk] else accHeads.remove(a.chunk))
                        ?: throw RecognizerException.EngineFailed("live promotion: chunk ${a.chunk} of the ${a.engine} engine was not kept")
                    out.add(h)
                }
                is LiveAction.Replay -> replay(a.plan, now)
                is LiveAction.Judge -> judge(a.first, a.last, now)
                is LiveAction.Outcome -> outcome(a.outcome, a.record)
                LiveAction.CloseCpu -> closeCpu()
                is LiveAction.Changed -> swapFrom = a.fromChunk
                LiveAction.ReleaseAcc -> {
                    npu?.release(wait = true)
                    npu = null
                }
                is LiveAction.Tally -> if (a.tally.isNotEmpty()) try { hooks.tally(a.tally) } catch (_: Exception) {}
            }
        }
    }

    /** 30.3: the accelerator, on its own thread, reset and fed the take from the plan's first sample (the ring's last
     *  30 s at most); every later piece follows in order. */
    private fun replay(p: LivePlan, now: Long) {
        LiveDiagnosis.started()
        plan = p
        attemptAt = now
        replayStart16 = n16
        keepFrom = LiveDecide.comparableFrom(p, c)
        note = null
        failure = null
        val from = p.fromSample * rate / LiveConstants.RATE
        if (!keeping || from < 0 || from > audio.size) {
            note = "the take's audio from sample ${p.fromSample} is not kept"
            perform(take.unready(now), now)
            fedReady = false
            return
        }
        val x = try {
            audio.copyRange(from, audio.size)
        } catch (e: OutOfMemoryError) {
            note = "no memory for the replay's ${audio.size - from} samples"
            perform(take.unready(now), now)
            fedReady = false
            return
        }
        val n = Npu(p.firstChunk, p.exact)
        npu = n
        log("live: replay from 16 kHz sample ${p.fromSample} (${p.samples} samples, take chunk ${p.firstChunk}, exact ${p.exact})")
        n.replay(x)
    }

    /** The accelerator's chunks computed since the last call to the decide, in order; a failure ends the attempt. */
    private fun drainAccelerator(now: Long) {
        val n = npu ?: return
        while (true) {
            val r = n.results.poll() ?: break
            when (r) {
                is AccChunk -> {
                    if (take.state == "rebuild" || take.state == "committed" || take.state == "accel") {
                        accHeads[r.chunk] = r.heads
                        perform(take.acc(now, r.chunk), now)
                    }
                }
                is AccFault -> {
                    failure = r.cause to r.detail
                    note = r.detail
                    if (live) perform(take.fail(now, r.cause), now)
                    return
                }
            }
            if (npu == null) return
        }
    }

    /** 30.4: the window's compared heads, both engines, with the golden test's rule on raw outputs and the build's
     *  tolerance; the verdict goes back to the decide. */
    private fun judge(first: Int, last: Int, now: Long) {
        val a = ArrayList<HeadValues>()
        val b = ArrayList<HeadValues>()
        for (k in first..last) {
            val x = cpuHeads[k]
            val y = accHeads[k]
            if (x == null || y == null) {
                note = "the window's chunk $k was not kept"
                perform(take.verdict(now, "failed"), now)
                return
            }
            b.add(x)
            a.add(y)
        }
        val v = LiveJudge.judge(a, b, hooks.tolerance)
        note = "window of chunks $first to $last: ${v.second}"
        log("live: $note")
        keepFrom = last + 1
        perform(take.verdict(now, if (v.first) "within" else "outside"), now)
    }

    private fun outcome(o: String, record: String?) {
        val p = plan
        val from = take.fromChunk
        val detail = when (o) {
            "swapped" -> "the accelerator serves from chunk $from"
            "stalled" -> "the take was late for ${c.stallWaitMs} ms of audio from the commit's chunk on"
            else -> note ?: o
        }
        LiveDiagnosis.ended(o, if (o == "swapped") from else null)
        log("live: outcome $o ($detail)")
        pendingEnd = LiveEnd(o, record, if (o == "accel_failed") (failure?.first ?: "exception") else null, detail, p?.exact ?: true,
            if (o == "swapped") from else null)
    }

    /** The recognizer writes the record once the accelerator's stream is gone (its program may be released then). */
    private fun applyEnd() {
        val e = pendingEnd ?: return
        pendingEnd = null
        try { hooks.ended(e) } catch (_: Exception) {}
    }

    /** 30.5, the swap: the CPU engine closed at once (a chunk it computes later is never handed out); its recited
     *  journal keeps the chunks it saw. */
    private fun closeCpu() {
        swapped = true
        // SDK 4.1.0: from the swap the accelerator's stream feeds the take's recited
        // journal, on the accelerator's thread. 4.0.5 fed the CPU stream only, and the take's units after a live swap never
        // reached the journal (no ayah search of them, no ayah_counts). The accelerator's stream
        // holds the whole take only after an exact replay; then its transcript replaces the journal's. After a replay of the
        // ring's last 30 s, its transcript would drop the take's start: the CPU stream's units stay, and the accelerator's
        // units of the chunks after the CPU's last fed one are appended
        val n = npu
        if (n != null) {
            if (plan?.exact == true) n.feedFromNow() else n.appendFrom(cpuFedThrough, cpuFedLastId)
        }
        cpu?.close()
        cpu = null
        cpuHeads.clear()
        log("live: swapped, the CPU stream closed")
    }

    // ---------------------------------------------------------------- after the swap

    /** The accelerator serves the take: [submit] its work for this call, wait for every queued piece (bounded), and hand
     *  out its chunks; a fault takes the take back to the CPU engine (2.0.2). */
    private fun acceleratorStep(now: Long, submit: (Npu) -> Future<*>) {
        val n = npu ?: return failover(now, "exception", "the accelerator's stream is gone")
        val f = submit(n)
        val pending = n.queued
        val limit = WAIT_MS + PER_CHUNK_MS * (1 + pending)
        try {
            f.get(limit, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return failover(now, "deadline", "no answer from the accelerator in $limit ms")
        } catch (e: Exception) {
            return failover(now, "exception", "${e.javaClass.simpleName}: ${e.message}")
        }
        while (true) {
            val r = n.results.poll() ?: break
            when (r) {
                is AccChunk -> {
                    accHeads[r.chunk] = r.heads
                    perform(take.acc(now, r.chunk), now)
                }
                is AccFault -> return failover(now, r.cause, r.detail)
            }
        }
    }

    /** 2.0.2 after a swap: the whole take again on a CPU stream, every chunk from 0 replaced (takeRedo 0). */
    private fun failover(now: Long, cause: String, why: String) {
        log("live: failover after the swap ($cause: $why)")
        if (audioLost) throw RecognizerException.EngineFailed("the accelerator failed ($cause: $why) and the take's audio could not be kept for the CPU engine")
        npu?.release(wait = false)
        npu = null
        accHeads.clear()
        onCpuAgain = true
        try { engine.failedOver("live: $cause: $why") } catch (_: Exception) {}
        val s = engine.openCpu(heads)
        cpu = s
        perform(take.failover(now, handed + out.size), now)
        out.clear()
        // the whole take again, a second at a time (its chunks are the same whatever the pieces)
        val cs = ArrayList<HeadValues>()
        audio.forEachPiece(maxOf(1, rate)) { x, k -> cs.addAll(s.push(x, 0, k)) }
        s.fed()
        audio.clear()
        keeping = false
        redo = 0
        out.addAll(cs)
        handed = 0
    }

    private fun cpuAgain(x: FloatArray, off: Int, n: Int): List<HeadValues> {
        val cs = cpu!!.push(x, off, n)
        if (cs.isNotEmpty()) cpu!!.fed()
        out.addAll(cs)
        return finishCall()
    }

    // ---------------------------------------------------------------- the end, the audio, what is kept

    private fun endTake(now: Long) {
        if (ended) return
        ended = true
        perform(take.end(now, n16, "end"), now)
        applyEnd()
    }

    /**
     * The piece kept with the take's audio. When it cannot be kept ([TakeAudio.append] false: no block from the platform
     * or the heap), the take goes on and keeps nothing more: before a swap no live promotion happens for it (an attempt
     * that runs ends, `aborted`); after one, a failover cannot give the CPU engine the whole take ([failover]).
     */
    private fun keep(x: FloatArray, off: Int, n: Int) {
        if (!keeping || n <= 0) return
        val ok = audio.append(x, off, n)
        if (audio.heapBlocks > 0 && !heapSaid) {
            heapSaid = true
            LiveDiagnosis.audioOnHeap()
        }
        if (ok) return
        keeping = false
        val why = audio.failure ?: "unknown"
        LiveDiagnosis.audioDropped(why)
        log("live: the take's audio could not be kept ($why)")
        if (swapped) {
            audioLost = true
            return
        }
        invisible = true
        if (live) {
            note = "the take's audio could not be kept ($why)"
            val now = hooks.clock()
            perform(take.unready(now), now)
        }
        fedReady = false
    }

    /** The take's audio is let go once it can no longer serve: no build loading or ready and no attempt, or an attempt
     *  that ended without a swap (one attempt a take). After a swap it stays for the failover. */
    private fun dropAudioWhenUnused() {
        if (!keeping || swapped) return
        val s = take.state
        // no attempt can start any more: no build loading or ready, the flag off, or past 30.2 item 10's bound
        val noBuild = !engine.loading && !engine.ready
        val held = !flagOn || n16 > c.latestStartSeconds.toLong() * LiveConstants.RATE
        val never = s == "done" || s == "ended" || (s == "cpu" && (take.attempted || held || noBuild))
        if (never) {
            if (s == "cpu" && noBuild && !held) invisible = true
            keeping = false
            audio.clear()
        }
    }

    /**
     * The heads kept (30.4): before an attempt, the CPU's last 2 W chunks (the first window is the newest W chunks when
     * the accelerator has caught up, mostly handed out before the attempt began); during one, none below the first chunk
     * still to be judged; after a swap, the accelerator's chunks not handed out yet.
     */
    private fun prune() {
        when {
            swapped -> {
                val f = take.fromChunk ?: 0
                accHeads.keys.removeIf { it < f }
            }
            live -> {
                cpuHeads.keys.removeIf { it < keepFrom }
                accHeads.keys.removeIf { it < keepFrom }
            }
            take.state == "cpu" -> {
                val w = LiveDecide.shadowChunks(hooks.context, c)
                cpuHeads.keys.removeIf { it < cpuNext - 2 * w }
            }
            else -> {
                cpuHeads.clear()
                accHeads.clear()
            }
        }
    }

    // ---------------------------------------------------------------- the attempt's accelerator, on its own thread

    private class AccChunk(val chunk: Int, val heads: HeadValues)
    private class AccFault(val cause: String, val detail: String)

    /**
     * The accelerator's stream of one attempt and the thread that makes every call of it. Work is queued in order (the
     * replay, then each piece of the take); its chunks and a failure go to [results], read on the engine thread.
     */
    private inner class Npu(first: Int, private val exact: Boolean) {
        private val exec: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "tajweedformer-npu").apply { isDaemon = true }
        }
        val results = ConcurrentLinkedQueue<Any>()
        @Volatile private var cancelled = false
        @Volatile private var failed = false
        private val inQueue = AtomicInteger()
        /** NPU thread only. */
        private var stream: RawStream? = null
        @Volatile private var next = first
        private val piece = maxOf(1, (chunkMs.toLong() * rate / 1000).toInt())

        /** The queued pieces not run yet. */
        val queued: Int get() = inQueue.get()

        fun await(ms: Long): Boolean {
            val until = System.nanoTime() + ms * 1_000_000
            while (inQueue.get() > 0) {
                if (System.nanoTime() > until) return false
                Thread.sleep(1)
            }
            return true
        }

        /** The accelerator has every take chunk the CPU engine has. */
        val caughtUp: Boolean get() = next >= cpuNext

        private fun submit(block: () -> Unit): Future<*> {
            inQueue.incrementAndGet()
            return try {
                exec.submit {
                    try {
                        if (!cancelled && !failed) block()
                    } catch (e: Throwable) {
                        fault("exception", "${e.javaClass.simpleName}: ${e.message}")
                    } finally {
                        inQueue.decrementAndGet()
                    }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                inQueue.decrementAndGet()
                java.util.concurrent.CompletableFuture.completedFuture(null)
            }
        }

        private fun fault(cause: String, detail: String) {
            if (failed) return
            failed = true
            results.add(AccFault(cause, detail))
        }

        private fun emit(cs: List<HeadValues>) {
            for (h in cs) {
                HeadsCheck.check(h)?.let { (cause, d) ->
                    fault(cause, "chunk $next: $d")
                    return
                }
                // a replay that is not the whole take: each chunk's greedy ids, for the journal's append after a swap
                if (!exact) frameIds[next] = greedyIds(h)
                results.add(AccChunk(next++, h))
            }
        }

        /** 30.3: a new stream on the program, then the replay a chunk's audio at a time (stoppable between chunks). */
        fun replay(x: FloatArray): Future<*> = submit {
            stream = engine.openAccelerator(heads)
            var at = 0
            while (at < x.size && !cancelled && !failed) {
                val k = minOf(piece, x.size - at)
                emit(stream!!.push(x, at, k))
                at += k
            }
        }

        /** The take's recited journal is fed from this stream from now on (the swap), on this stream's thread: its
         *  transcript after an exact replay ([FEED_STREAM]), else its units after the CPU's appended ([FEED_APPEND]). */
        @Volatile private var feeding = FEED_NONE

        /** NPU thread: the greedy ids of the chunks emitted and not appended yet (a replay that is not exact), the take
         *  chunk the journal has units of, and the greedy id its units end on (CTC repeats collapse across chunks). */
        private val frameIds = java.util.TreeMap<Int, IntArray>()
        private var appendedThrough = -1
        private var lastId = -1

        /** A feed and [release] exclude each other, so no feed of this stream lands after the
         *  attempt ended (a deadline's failover feeds the CPU stream next, a later take is another take). */
        private val feedLock = java.util.concurrent.locks.ReentrantLock()

        // an explicit lock, not a monitor: no inlined lambda runs under a monitor (Android's verifier rule on monitors)
        private fun feed(block: () -> Unit) {
            feedLock.lock()
            try {
                if (!cancelled) block()
            } finally {
                feedLock.unlock()
            }
        }

        fun feedFromNow(): Future<*> = submit {
            feeding = FEED_STREAM
            frameIds.clear()
            feed { stream?.fed() }
        }

        /** From the swap after a replay that is not exact: the units of the chunks after [after] (the CPU stream's last
         *  fed chunk, whose units end on greedy id [last]) appended, now and after each call. */
        fun appendFrom(after: Int, last: Int): Future<*> = submit {
            feeding = FEED_APPEND
            appendedThrough = after
            lastId = last
            appendNew()
        }

        private fun appendNew() {
            val units = ArrayList<Int>()
            for ((k, ids) in frameIds) {
                if (k <= appendedThrough) continue
                for (id in ids) {
                    if (id != lastId && id != ai.quranlab.tajweedformer.ModelFolder.BLANK) units.add(id)
                    lastId = id
                }
                appendedThrough = k
            }
            frameIds.clear()
            if (units.isNotEmpty()) feed { stream?.feedUnits(units.toIntArray()) }
        }

        private fun fedAfter(gave: Boolean, end: Boolean) {
            when (feeding) {
                FEED_STREAM -> if (gave || end) feed { stream?.fed() }
                FEED_APPEND -> appendNew()
            }
        }

        fun piece(x: FloatArray): Future<*> = submit {
            val cs = stream!!.push(x, 0, x.size)
            emit(cs)
            fedAfter(cs.isNotEmpty(), end = false)
        }

        fun finish(): Future<*> = submit {
            val cs = stream!!.finish()
            emit(cs)
            fedAfter(cs.isNotEmpty(), end = true)
        }

        /** The stream destroyed on its thread and the thread ended; with [wait], waited for (a call that does not come
         *  back is waited for at most [RELEASE_WAIT_MS]: the engine is not closed under it, see CoreTajweedEngine). */
        fun release(wait: Boolean) {
            feedLock.lock()
            try {
                cancelled = true
            } finally {
                feedLock.unlock()
            }
            try {
                exec.submit {
                    try { stream?.close() } catch (_: Throwable) {}
                    stream = null
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
            }
            exec.shutdown()
            if (wait) try { exec.awaitTermination(RELEASE_WAIT_MS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
            LiveThreads.track(exec)
        }
    }

    companion object {
        private const val FEED_NONE = 0
        private const val FEED_STREAM = 1
        private const val FEED_APPEND = 2

        /** Every frame's greedy id of `log_probs` (the lowest id on ties); empty when the chunk has no `log_probs`. */
        fun greedyIds(h: HeadValues): IntArray {
            val lp = h[HeadId.LOG_PROBS] ?: return IntArray(0)
            val w = HeadId.LOG_PROBS.width
            return IntArray(h.n40) { f ->
                var best = 0
                for (x in 1 until w) if (lp[f * w + x] > lp[f * w + best]) best = x
                best
            }
        }

        /** After a swap, how long a call waits for the accelerator: this, plus [PER_CHUNK_MS] per queued piece. */
        const val WAIT_MS = 2_000L
        const val PER_CHUNK_MS = 500L
        const val RELEASE_WAIT_MS = 10_000L
    }
}

/** The NPU threads of attempts that ended: the engine waits for them before it closes its model (a stream on a program
 *  never outlives its model). */
internal object LiveThreads {
    private val all = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<ExecutorService, Boolean>())

    fun track(e: ExecutorService) {
        if (!e.isTerminated) all.add(e)
    }

    /** Waits for every NPU thread to end, at most [ms]; true when none is left. */
    fun await(ms: Long): Boolean {
        val until = System.nanoTime() + ms * 1_000_000
        for (e in all.toList()) {
            val left = (until - System.nanoTime()) / 1_000_000
            try { if (left > 0) e.awaitTermination(left, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
            if (e.isTerminated) all.remove(e)
        }
        return all.isEmpty()
    }
}

/**
 * 30.4, the judgement of one window: the compared heads of its chunks joined frame after frame for each engine, judged
 * with the golden test's rule on raw outputs as one clean clip with no expected tokens, against the build's
 * `golden_raw_tolerance`: per CTC head within its entry, else no token edit on `log_probs`; the attribute heads' mean
 * probability distance within `attr`'s `p_mean` when the build has one; a shape that differs fails. (within, what was
 * measured).
 */
internal object LiveJudge {
    fun judge(acc: List<HeadValues>, cpu: List<HeadValues>, tolerance: ModelManifest.RawTolerance?): Pair<Boolean, String> {
        val v = Golden.judge(listOf(Triple("window", acc, cpu)), tolerance)
        if (!v.passed) return false to v.detail
        val pm = tolerance?.pMean ?: return true to v.detail
        val a = HeadValues.concat(acc)
        val c = HeadValues.concat(cpu)
        var sum = 0.0
        var n = 0
        for (h in HeadId.entries) {
            if (h.kind != HeadKind.PROBS) continue
            val x = a[h] ?: continue
            val y = c[h] ?: continue
            if (x.size != y.size) return false to "${h.key}: the shapes differ"
            for (i in x.indices) sum += Math.abs(x[i] - y[i]).toDouble()
            n += x.size
        }
        val mean = if (n == 0) 0.0 else sum / n
        val ok = mean <= pm
        return ok to "${v.detail}; attr p_mean ${"%.4f".format(java.util.Locale.ROOT, mean)}" + (if (ok) "" else " out of tolerance")
    }
}
