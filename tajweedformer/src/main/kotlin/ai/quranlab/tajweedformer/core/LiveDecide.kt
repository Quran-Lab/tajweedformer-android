package ai.quranlab.tajweedformer.core

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Contract 30 (`sdk_4.0.0/LIVE_PROMOTION_41.md`, SDK 4.0.5, contract 9fa3085): the constants of live promotion, named
 * as the vectors' `constants` name them. A test build may set each; a released build uses [RELEASED].
 */
internal data class LiveConstants(
    /** 30.3: the take's audio ring (the failover's), s. */
    val ringSeconds: Int = 30,
    /** 30.2 item 10: no attempt after this much of the take's audio (60 s before the 20-minute limit), s. */
    val latestStartSeconds: Int = 1140,
    /** 30.2 item 11: a take from samples or a file needs this much of its source left, s. */
    val sourceLeftMinSeconds: Int = 10,
    /** 30.4: the audio of one window, ms. */
    val shadowMs: Int = 2000,
    /** 30.4: the chunks of one window at least. */
    val shadowMinChunks: Int = 4,
    /** 30.4: the windows a replay that is not exact gets. */
    val inexactWindows: Int = 3,
    /** 30.4: the chunks after its first that an accelerator stream of a replay that is not exact is compared from. */
    val steadyChunks: Int = 33,
    /** 30.5: the frames of 40 ms at a chunk's end that make a pause. */
    val pauseFrames: Int = 2,
    /** 30.5: no pause within this much audio from the commit's chunk: the swap is made anyway, ms. */
    val swapCapMs: Int = 8_000,
    /** 30.5: a stall that keeps the swap off this long ends the attempt (`stalled`), ms. */
    val stallWaitMs: Int = 20_000,
    /** 30.1: the blank's id. */
    val blank: Int = 0,
) {
    companion object {
        @JvmField val RELEASED = LiveConstants()

        /** Samples a second. */
        const val RATE = 16_000

        /** 30.1: context to (chunk ms, cache span ms): `c<chunk frames>_l<left-context frames>`, frames of 20 ms. */
        @JvmField val CONTEXTS: Map<String, Pair<Int, Int>> = linkedMapOf(
            "c8_l64" to (160 to 1280),
            "c16_l64" to (320 to 1280),
            "c24_l72" to (480 to 1440),
            "c24_l256" to (480 to 5120),
        )

        /** 30.2: why an attempt does not start, in the section's order. */
        @JvmField val REASONS = listOf("config_off", "app_cpu", "not_on_cpu", "attempted", "failed_over", "low_power",
            "battery", "thermal", "stall", "near_limit", "near_source_end", "finishing")

        /** 30.9: the reasons a take is held under (`held`), in the order of `p8`. */
        @JvmField val HELD = listOf("config_off", "failed_over", "low_power", "battery", "thermal", "stall", "near_limit",
            "near_source_end", "finishing")

        /** 30.6: the outcomes of an attempt, in the order of `p7`. */
        @JvmField val OUTCOMES = listOf("swapped", "mismatch", "mismatch_inexact", "accel_failed", "stalled", "aborted")

        /** 30.9: `latency_ms`, the upper bound of each bucket but the last, ms. */
        @JvmField val LATENCY_BOUNDS = longArrayOf(500, 1000, 2000, 5000, 10000, 20000)
        @JvmField val LATENCY_KEYS = listOf("le_500", "le_1000", "le_2000", "le_5000", "le_10000", "le_20000", "gt_20000")

        /** 30.9: the largest count and the largest `seconds_after_swap` the server takes. */
        const val COUNT_MAX = 10_000_000L
        const val SECONDS_MAX = 10_000_000.0
    }
}

/**
 * 30.2 items 6 to 8 and 11, 12: the conditions an SDK reports (the keys of a take vector's `init.conditions` and of its
 * `cond` event). [battery]: 0 to 1, null when unknown; [thermal]: `nominal`, `fair` (Android: `THERMAL_STATUS_NONE`,
 * `THERMAL_STATUS_LIGHT`) or worse; [sourceLeftSeconds]: null for the microphone.
 */
internal data class LiveConditions(
    val lowPower: Boolean = false,
    val battery: Double? = null,
    val charging: Boolean = false,
    val thermal: String? = "nominal",
    val finishing: Boolean = false,
    val sourceLeftSeconds: Double? = null,
) {
    /** These conditions with the keys [m] has (the vectors' form: `low_power`, `battery`, ...), as the reference's
     *  `dict.update`: a key [m] leaves out keeps its value. */
    fun with(m: Map<String, Any?>): LiveConditions = LiveConditions(
        lowPower = if (m.containsKey("low_power")) m["low_power"] == true else lowPower,
        battery = if (m.containsKey("battery")) (m["battery"] as? Number)?.toDouble() else battery,
        charging = if (m.containsKey("charging")) m["charging"] == true else charging,
        thermal = if (m.containsKey("thermal")) m["thermal"] as? String else thermal,
        finishing = if (m.containsKey("finishing")) m["finishing"] == true else finishing,
        sourceLeftSeconds = if (m.containsKey("source_left_seconds")) (m["source_left_seconds"] as? Number)?.toDouble() else sourceLeftSeconds,
    )
}

/**
 * 30.2: what [LiveDecide.start] checks. [flag]: `flags.live_promotion` as sent (null when absent; only `false` is off,
 * 30.8); [appCpu]: the app asked for the CPU engine (`BackendPreference.CPU`, or a session opened CPU only); [stall]:
 * the take is in a stall (30.1); [takeSeconds]: the take's audio so far.
 */
internal data class LiveStartCheck(
    val flag: Any? = null,
    val appCpu: Boolean = false,
    val onCpu: Boolean = true,
    val attempted: Boolean = false,
    val failedOver: Boolean = false,
    val conditions: LiveConditions = LiveConditions(),
    val stall: Boolean = false,
    val takeSeconds: Double = 0.0,
)

/** 30.3: the rebuild. [fromSample]: the first sample replayed; [samples]: how many; [firstChunk]: the take chunk the
 *  accelerator's first chunk is; [exact]: the replay is the whole take. */
internal data class LivePlan(val fromSample: Long, val samples: Long, val firstChunk: Int, val exact: Boolean)

/** 30.4: the verdict of one window: within the build's golden tolerance, outside it, or an accelerator failure in it. */
internal enum class LiveVerdict { WITHIN, OUTSIDE, FAILED }

/**
 * Contract 30 (SDK 4.0.5): the pure rules of live promotion, line for line the reference's functions
 * (`tools/live41.py`, contract 9fa3085); where the prose and the reference differ, the reference and its vectors
 * (`live_41.json`) decide. Integer arithmetic stays integer, Python's `//` is [Math.floorDiv], and Python's
 * `round(x, 1)` is [round1].
 */
internal object LiveDecide {
    private const val RATE = LiveConstants.RATE

    fun chunkMs(context: String): Int = LiveConstants.CONTEXTS.getValue(context).first

    /** 30.1: the samples between two chunks' starts. */
    fun advance(context: String): Long = Math.floorDiv(chunkMs(context).toLong() * RATE, 1000L)

    fun ceilDiv(a: Long, b: Long): Long = -Math.floorDiv(-a, b)

    fun ceilDiv(a: Int, b: Int): Int = -Math.floorDiv(-a, b)

    /** 30.5: the cap, in chunks (8 s of audio at release). */
    fun swapCapChunks(context: String, c: LiveConstants = LiveConstants.RELEASED): Int = ceilDiv(c.swapCapMs, chunkMs(context))

    /** 30.5: the stall bound, in chunks (20 s of audio at release). */
    fun stallWaitChunks(context: String, c: LiveConstants = LiveConstants.RELEASED): Int = ceilDiv(c.stallWaitMs, chunkMs(context))

    // ---------- 30.2 ----------

    /** 30.2 items 6 to 8, the promotion pipeline's own conditions (also while an attempt runs): the first that fails,
     *  or null. */
    fun pipelineBlocker(cond: LiveConditions): String? {
        if (cond.lowPower) return "low_power"
        val b = cond.battery
        if (b != null && b < 0.2 && !cond.charging) return "battery"
        if (cond.thermal != "nominal" && cond.thermal != "fair") return "thermal"
        return null
    }

    /** 30.2: null when a live promotion starts now, else the first reason in the section's order. */
    fun start(s: LiveStartCheck, c: LiveConstants = LiveConstants.RELEASED): String? {
        if (!configValue(s.flag)) return "config_off"
        if (s.appCpu) return "app_cpu"
        if (!s.onCpu) return "not_on_cpu"
        if (s.attempted) return "attempted"
        if (s.failedOver) return "failed_over"
        pipelineBlocker(s.conditions)?.let { return it }
        if (s.stall) return "stall"
        if (s.takeSeconds > c.latestStartSeconds) return "near_limit"
        val left = s.conditions.sourceLeftSeconds
        if (left != null && left < c.sourceLeftMinSeconds) return "near_source_end"
        if (s.conditions.finishing) return "finishing"
        return null
    }

    // ---------- 30.3 ----------

    /** 30.3: for a take of [n] samples so far, where the rebuild starts (chunk aligned, still in the ring), how much it
     *  replays, the take chunk the accelerator's first chunk is, and whether the replay is the whole take. */
    fun replayPlan(context: String, n: Long, c: LiveConstants = LiveConstants.RELEASED): LivePlan {
        val a = advance(context)
        val ring = c.ringSeconds.toLong() * RATE
        val s0 = ceilDiv(maxOf(0L, n - ring), a) * a
        return LivePlan(fromSample = s0, samples = n - s0, firstChunk = Math.floorDiv(s0, a).toInt(), exact = s0 == 0L)
    }

    // ---------- 30.4 ----------

    /** 30.4: the chunks of one window (W: 7 at c16, 5 at c24). */
    fun shadowChunks(context: String, c: LiveConstants = LiveConstants.RELEASED): Int =
        maxOf(c.shadowMinChunks, ceilDiv(c.shadowMs, chunkMs(context)))

    /** 30.4: the first take chunk both engines' outputs may be compared at: the replay's first for an exact replay,
     *  else [LiveConstants.steadyChunks] later. */
    fun comparableFrom(plan: LivePlan, c: LiveConstants = LiveConstants.RELEASED): Int =
        plan.firstChunk + (if (plan.exact) 0 else c.steadyChunks)

    /** 30.4: the first window, from the newest take chunk both engines had computed when the accelerator caught up
     *  ([newest]): the newest W comparable chunks, or the first W comparable ones when fewer exist yet (filled as they
     *  come). */
    fun firstWindow(context: String, plan: LivePlan, newest: Int, c: LiveConstants = LiveConstants.RELEASED): IntRange {
        val w = shadowChunks(context, c)
        val last = maxOf(newest, comparableFrom(plan, c) + w - 1)
        return (last - w + 1)..last
    }

    /** 30.4, the commit rule: [windows] is the verdict of each window in order. Returns (`commit`, `pending`,
     *  `mismatch`, `mismatch_inexact` or `accel_failed`; the window that decided, 0-based; for `pending`, the windows
     *  judged). */
    fun shadowOutcome(exact: Boolean, windows: List<LiveVerdict>, c: LiveConstants = LiveConstants.RELEASED): Pair<String, Int> {
        val limit = if (exact) 1 else c.inexactWindows
        for ((i, w) in windows.take(limit).withIndex()) {
            if (w == LiveVerdict.FAILED) return "accel_failed" to i
            if (w == LiveVerdict.WITHIN) return "commit" to i
        }
        if (windows.size < limit) return "pending" to windows.size
        return (if (exact) "mismatch" else "mismatch_inexact") to (limit - 1)
    }

    // ---------- 30.5 ----------

    /** 30.5: a chunk whose last [LiveConstants.pauseFrames] frames' greedy ids ([tail]: `log_probs` argmax, the lowest
     *  id on ties) are each the blank or the word bar ([bar]): no letter is open at its end. */
    fun isPause(tail: IntArray, bar: Int, c: LiveConstants = LiveConstants.RELEASED): Boolean {
        val t = tail.takeLast(c.pauseFrames)
        return t.size == c.pauseFrames && t.all { it == c.blank || it == bar }
    }

    /** 30.5 for CPU chunk [k] (at or after [commitChunk], the newest chunk handed out; [stalled]: the take is in a
     *  stall): `swap` (the accelerator serves from k + 1), `wait` (the next CPU chunk decides) or `stalled` (the
     *  attempt ends). */
    fun swapStep(context: String, commitChunk: Int, k: Int, tail: IntArray, stalled: Boolean, bar: Int,
                 c: LiveConstants = LiveConstants.RELEASED): String {
        val i = k - commitChunk + 1
        if (!stalled && (isPause(tail, bar, c) || i >= swapCapChunks(context, c))) return "swap"
        if (i >= stallWaitChunks(context, c)) return "stalled"
        return "wait"
    }

    // ---------- 30.6, 30.8, 30.9 ----------

    /** 30.6: what the outcome writes into the promotion record (the failover's rules, section 6 and SDK 2.0.2):
     *  `disagreement` (a confirmed blank disagreement: a transient demotion), `deadline_miss` (demoted after misses in
     *  3 sessions in 24 h), `by_cause` (a failover of that cause), or null (nothing). */
    fun recordUpdate(outcome: String): String? = when (outcome) {
        "swapped" -> null
        "mismatch" -> "disagreement"
        "mismatch_inexact" -> "deadline_miss"
        "accel_failed" -> "by_cause"
        "stalled" -> null
        "aborted" -> null
        else -> throw IllegalArgumentException("no outcome $outcome")
    }

    /** 30.8: `flags.live_promotion` as sent ([v]; null when absent): only `false` turns it off. */
    fun configValue(v: Any?): Boolean = v != false

    /** 30.9: the `latency_ms` bucket of a swap [ms] after its attempt started. */
    fun latencyKey(ms: Long): String {
        for (i in LiveConstants.LATENCY_BOUNDS.indices) if (ms <= LiveConstants.LATENCY_BOUNDS[i]) return LiveConstants.LATENCY_KEYS[i]
        return LiveConstants.LATENCY_KEYS.last()
    }

    /** 30.9: seconds of audio to 0.1, rounded down. */
    fun tenths(samples: Long): Double = Math.floorDiv(samples * 10, RATE.toLong()).toDouble() / 10.0

    /** Python's `round(x, 1)` for a finite [x]: the decimal of one digit nearest to x's exact value, ties to even. */
    fun round1(x: Double): Double = BigDecimal(x).setScale(1, RoundingMode.HALF_EVEN).toDouble()

    /** A count of 30.9 (an integer from 0 to [LiveConstants.COUNT_MAX], not a boolean), or null. The SDK's Json reads
     *  every number as a Double, so a number with no fraction counts as an integer (the reference, reading Python's
     *  json, also refuses `1.0`). */
    private fun count(v: Any?): Long? = when (v) {
        is Boolean -> null
        is Int, is Long, is Short, is Byte -> (v as Number).toLong().takeIf { it in 0..LiveConstants.COUNT_MAX }
        is Double, is Float -> {
            val d = (v as Number).toDouble()
            if (d.isFinite() && d == Math.rint(d) && d >= 0 && d <= LiveConstants.COUNT_MAX) d.toLong() else null
        }
        else -> null
    }

    /** 30.9: the first field of a promotions entry's `live` object [e] that the server refuses, or null. */
    fun liveProblem(e: Any?): String? {
        if (e !is Map<*, *>) return "live"
        val allowed = listOf("attempts") + LiveConstants.OUTCOMES + listOf("held", "latency_ms", "seconds_after_swap")
        for (k in e.keys) if (k !in allowed) return "live.$k"
        if (!e.containsKey("attempts")) return "live.attempts"
        for (k in listOf("attempts") + LiveConstants.OUTCOMES) if (e.containsKey(k) && count(e[k]) == null) return "live.$k"
        for ((field, keys) in listOf("held" to LiveConstants.HELD, "latency_ms" to LiveConstants.LATENCY_KEYS)) {
            if (e.containsKey(field)) {
                val o = e[field] as? Map<*, *> ?: return "live.$field"
                for ((k, v) in o) {
                    if (k !in keys) return "live.$field.$k"
                    if (count(v) == null) return "live.$field.$k"
                }
            }
        }
        val s = if (e.containsKey("seconds_after_swap")) e["seconds_after_swap"] else 0L
        if (s is Boolean || s !is Number) return "live.seconds_after_swap"
        val sd = s.toDouble()
        if (!sd.isFinite() || sd < 0 || sd > LiveConstants.SECONDS_MAX) return "live.seconds_after_swap"
        if (round1(sd) != sd) return "live.seconds_after_swap"
        if (LiveConstants.OUTCOMES.sumOf { count(e[it]) ?: 0L } > count(e["attempts"])!!) return "live.attempts"
        val lat = (e["latency_ms"] as? Map<*, *>)?.values?.sumOf { count(it)!! } ?: 0L
        if (lat > (count(e["swapped"]) ?: 0L)) return "live.latency_ms"
        return null
    }

    /** 30.9: a take's tally ([LiveAction.Tally], the last action of each take) added to the day's `live` object [live]
     *  of its promotions entry; returns [live]. */
    fun addTally(live: MutableMap<String, Any?>, tally: Map<String, Any?>): MutableMap<String, Any?> {
        for (k in listOf("attempts") + LiveConstants.OUTCOMES) {
            if (tally.containsKey(k)) live[k] = ((live[k] as Number?)?.toLong() ?: 0L) + (tally[k] as Number).toLong()
        }
        for (field in listOf("held", "latency_ms")) {
            if (tally.containsKey(field)) {
                @Suppress("UNCHECKED_CAST")
                val o = live.getOrPut(field) { LinkedHashMap<String, Any?>() } as MutableMap<String, Any?>
                val key = tally[field] as String
                o[key] = ((o[key] as Number?)?.toLong() ?: 0L) + 1L
            }
        }
        if (tally.containsKey("seconds_after_swap")) {
            live["seconds_after_swap"] = round1(((live["seconds_after_swap"] as Number?)?.toDouble() ?: 0.0) +
                (tally["seconds_after_swap"] as Number).toDouble())
        }
        if (live.isNotEmpty() && !live.containsKey("attempts")) live["attempts"] = 0L
        return live
    }
}

/** 30.11: what [LiveTake] asks the SDK to do, in order. */
internal sealed class LiveAction {
    /** Hand out take chunk [chunk] as [engine] (`cpu` or `acc`) computed it. */
    data class Emit(val chunk: Int, val engine: String) : LiveAction()
    /** 30.3: reset the accelerator and replay [plan] through it from the ring, then feed it what the CPU engine gets. */
    data class Replay(val plan: LivePlan) : LiveAction()
    /** 30.4: judge the window of take chunks [first] to [last]; answered by [LiveTake.verdict]. */
    data class Judge(val first: Int, val last: Int) : LiveAction()
    /** 30.6: the attempt ended with [outcome]; [record] is what it writes into the promotion record, or null. */
    data class Outcome(val outcome: String, val record: String?) : LiveAction()
    /** 30.5: close the CPU engine; a CPU chunk computed after this is dropped. */
    object CloseCpu : LiveAction()
    /** 30.5: the app's `TajweedEvent.BackendChanged` to the accelerator, with [fromChunk]. */
    data class Changed(val fromChunk: Int) : LiveAction()
    /** 30.6: reset the accelerator's stream for the next take (released when the record now says so). */
    object ReleaseAcc : LiveAction()
    /** 30.9: the take's part of the day's `live` object, at the end ([LiveDecide.addTally]). */
    data class Tally(val tally: Map<String, Any?>) : LiveAction()

    /** As the vectors write it. */
    fun json(): List<Any?> = when (this) {
        is Emit -> listOf("emit", chunk, engine)
        is Replay -> listOf("replay", plan.fromSample, plan.samples, plan.firstChunk, plan.exact)
        is Judge -> listOf("judge", first, last)
        is Outcome -> listOf("outcome", outcome, record)
        CloseCpu -> listOf("close_cpu")
        is Changed -> listOf("changed", "acc", fromChunk)
        ReleaseAcc -> listOf("release_acc")
        is Tally -> listOf("tally", tally)
    }
}

/**
 * Contract 30.11 (SDK 4.0.5): one take that started on the CPU engine, as a decide: the SDK's events in, the actions it
 * takes out. Pure: no clock, no engine, no I/O of its own; the SDK feeds the events in the order they happened (times
 * [t] in ms of a monotonic clock) and does what each returned action says, in order. Line for line the reference's
 * `LiveTake` (`tools/live41.py`, contract 9fa3085); where the prose and the reference differ, the reference and its
 * vectors (`live_41.json`) decide.
 *
 * [context]: the take's (30.1); [wordBar]: the vocabulary's `|`; [source]: `microphone`, `realtime` (a clip or samples
 * at real-time pace) or `fast` (read as fast as possible: no late chunk, no stall); [flag]: `flags.live_promotion` as
 * sent, read for the take (null when absent, 30.8); [appCpu]: the app asked for the CPU engine; [chunksSoFar],
 * [samplesSoFar]: what the take had handed out and taken before the first event; [conditions]: 30.2's.
 *
 * One difference from the reference, where it has no behaviour: the reference keeps the tail of every CPU chunk and
 * reads the newest one's at the commit; this keeps only the newest. A commit before any CPU chunk was fed (a take made
 * with [chunksSoFar] above 0, judged before its next chunk) has no tail there (the reference raises): the chunk is not
 * a pause, so the next CPU chunk or the cap decides.
 *
 * Not thread safe: one caller at a time (the recognizer's engine thread).
 */
internal class LiveTake(
    val context: String,
    private val wordBar: Int,
    source: String = "microphone",
    private val flag: Any? = null,
    private val appCpu: Boolean = false,
    chunksSoFar: Int = 0,
    samplesSoFar: Long = 0,
    conditions: LiveConditions = LiveConditions(),
    private val c: LiveConstants = LiveConstants.RELEASED,
) {
    private val adv = LiveDecide.advance(context)
    private val w = LiveDecide.shadowChunks(context, c)
    private val fast = source == "fast"

    /** 30.2's conditions as last reported. */
    var conditions: LiveConditions = conditions
        private set

    /** cpu, rebuild, committed, accel, failed_over, done, ended */
    var state = "cpu"
        private set
    private var cpuHave = chunksSoFar - 1
    private var accHave = -1
    private var n = samplesSoFar
    private var buildReady = false
    private var seenReady = false

    /** An attempt was started in this take (30.2 item 4). */
    var attempted = false
        private set
    private var held: String? = null
    private var stalled = false
    private var interruptedNow = false
    /** The tail of the newest CPU chunk fed, and its chunk. */
    private var tail: IntArray? = null
    private var tailChunk = -1

    /** The attempt's outcome (30.6), null before it ends. */
    var outcome: String? = null
        private set

    // the attempt's
    private var startT = 0L
    private var plan = LivePlan(0, 0, 0, true)
    private var next: IntRange? = null
    private var window: IntRange? = null
    private var judging = false
    private val verdicts = ArrayList<LiveVerdict>()
    private var commitChunk = 0

    /** 30.5: the first chunk the accelerator served after the swap, null before one. */
    var fromChunk: Int? = null
        private set
    private var latency = 0L
    private var failoverChunk = 0

    private fun startCheck(): LiveStartCheck = LiveStartCheck(flag = flag, appCpu = appCpu, onCpu = true,
        attempted = attempted, failedOver = false, conditions = conditions, stall = stalled,
        takeSeconds = n.toDouble() / LiveConstants.RATE)

    private fun isLive(): Boolean = state == "rebuild" || state == "committed"

    private inline fun step(f: (MutableList<LiveAction>) -> Unit): List<LiveAction> {
        val out = ArrayList<LiveAction>()
        if (state == "ended") return out
        f(out)
        return out
    }

    /** One event as the vectors write it (`["cpu", t, k, n, tail, late]`, ...): the actions it returns, in order. An
     *  event of another kind does nothing, as in the reference. */
    @Suppress("UNCHECKED_CAST")
    fun feed(ev: List<Any?>): List<LiveAction> {
        fun long(j: Int): Long = (ev[j] as Number).toLong()
        fun int(j: Int): Int = (ev[j] as Number).toInt()
        val t = long(1)
        return when (ev[0] as String) {
            "ready" -> ready(t, long(2))
            "unready" -> unready(t)
            "cond" -> cond(t, conditions.with(ev[2] as Map<String, Any?>))
            "cpu" -> cpu(t, int(2), long(3), (ev[4] as List<*>).map { (it as Number).toInt() }.toIntArray(), ev[5] as Boolean)
            "acc" -> acc(t, int(2))
            "verdict" -> verdict(t, ev[2] as String)
            "fail" -> fail(t, ev[2] as String)
            "interrupted" -> interrupted(t)
            "resumed" -> resumed(t)
            "failover" -> failover(t, int(2))
            "end" -> end(t, long(2), ev[3] as String)
            else -> emptyList()
        }
    }

    /** The accelerator's build of the take's key is promoted, loaded and warm (30.1); [n] samples taken. */
    fun ready(t: Long, n: Long): List<LiveAction> = step { out ->
        this.n = maxOf(this.n, n)
        buildReady = true
        if (state == "cpu") {
            seenReady = true
            tryStart(t, out)
        }
    }

    /** It stopped being ready (released, demoted, the lease). */
    fun unready(t: Long): List<LiveAction> = step { out ->
        val live = isLive()
        buildReady = false
        if (live) endAttempt("aborted", out)
    }

    /** 30.2's conditions changed: [now] is all of them as they are now. */
    fun cond(t: Long, now: LiveConditions): List<LiveAction> = step { out ->
        val live = isLive()
        conditions = now
        if (live && (LiveDecide.pipelineBlocker(conditions) != null || conditions.finishing)) {
            endAttempt("aborted", out)
        } else if (state == "cpu" && buildReady) {
            tryStart(t, out)
        }
    }

    /** The CPU engine computed take chunk [k]; [n] samples taken; [tail] the greedy ids of its last frames (at least
     *  [LiveConstants.pauseFrames]); [late]: handed out more than one chunk's duration after its audio (30.1). */
    fun cpu(t: Long, k: Int, n: Long, tail: IntArray, late: Boolean): List<LiveAction> = step { out ->
        // the CPU engine was closed at the swap: a chunk in flight is dropped
        if (state == "accel" || state == "failed_over") return@step
        cpuHave = k
        this.n = maxOf(this.n, n)
        this.tail = tail
        tailChunk = k
        if (!fast) {
            if (late) stalled = true else if (!interruptedNow) stalled = false
        }
        out += LiveAction.Emit(k, "cpu")
        if (state == "cpu" && buildReady) {
            tryStart(t, out)
        } else if (state == "rebuild") {
            progress(out)
        } else if (state == "committed") {
            trySwap(t, k, out)
        }
    }

    /** The accelerator computed take chunk [k] (replay, catch-up, or after the swap). */
    fun acc(t: Long, k: Int): List<LiveAction> = step { out ->
        if (isLive()) {
            accHave = k
            if (state == "rebuild") progress(out)
        } else if (state == "accel" && k >= fromChunk!!) {
            accHave = k
            out += LiveAction.Emit(k, "acc")
        }
    }

    /** The verdict of the window last asked for ([LiveAction.Judge]): `within`, `outside` or `failed` (30.4). */
    fun verdict(t: Long, v: String): List<LiveAction> = step { out ->
        if (state == "rebuild" && judging) {
            judging = false
            verdicts += when (v) {
                "within" -> LiveVerdict.WITHIN
                "failed" -> LiveVerdict.FAILED
                else -> LiveVerdict.OUTSIDE
            }
            val (res, _) = LiveDecide.shadowOutcome(plan.exact, verdicts, c)
            val win = window!!
            if (res == "commit") {
                state = "committed"
                commitChunk = win.last
                trySwap(t, cpuHave, out)
            } else if (res == "pending") {
                next = (win.last + 1)..(win.last + w)
                progress(out)
            } else {
                endAttempt(res, out)
            }
        }
    }

    /** The accelerator failed before the swap ([cause]: exception, non_finite, out_of_range, deadline). */
    fun fail(t: Long, cause: String): List<LiveAction> = step { out ->
        if (isLive()) endAttempt("accel_failed", out)
    }

    /** The take was interrupted (the `interrupted` event): a stall from here (30.1). */
    fun interrupted(t: Long): List<LiveAction> = step {
        interruptedNow = true
        if (!fast) stalled = true
    }

    /** The interruption ended; the stall lasts to the next chunk handed out on time. */
    fun resumed(t: Long): List<LiveAction> = step {
        interruptedNow = false
    }

    /** After a swap: the 2.0.2 failover took the take back to the CPU engine at chunk [k]. */
    fun failover(t: Long, k: Int): List<LiveAction> = step {
        if (state == "accel") {
            state = "failed_over"
            failoverChunk = k
        }
    }

    /** The take ended with [n] samples taken ([why]: finish, silence, limit, source end, background). */
    fun end(t: Long, n: Long, why: String): List<LiveAction> = step { out ->
        val live = isLive()
        this.n = maxOf(this.n, n)
        if (live) endAttempt("aborted", out)
        out += LiveAction.Tally(tally())
        state = "ended"
    }

    private fun tryStart(t: Long, out: MutableList<LiveAction>) {
        if (attempted) return
        val why = LiveDecide.start(startCheck(), c)
        if (why != null) {
            held = why
            return
        }
        attempted = true
        held = null
        startT = t
        plan = LiveDecide.replayPlan(context, n, c)
        accHave = plan.firstChunk - 1
        next = null
        window = null
        judging = false
        verdicts.clear()
        state = "rebuild"
        out += LiveAction.Replay(plan)
        progress(out)
    }

    /** 30.4: ask for the next window once both engines have computed its last chunk. */
    private fun progress(out: MutableList<LiveAction>) {
        if (judging) return
        if (next == null) {
            if (accHave < cpuHave) return     // still replaying or catching up
            next = LiveDecide.firstWindow(context, plan, cpuHave, c)
        }
        val nx = next!!
        if (accHave >= nx.last && cpuHave >= nx.last) {
            window = nx
            judging = true
            out += LiveAction.Judge(nx.first, nx.last)
        }
    }

    private fun trySwap(t: Long, k: Int, out: MutableList<LiveAction>) {
        val tl = if (k == tailChunk) tail ?: IntArray(0) else IntArray(0)
        when (LiveDecide.swapStep(context, commitChunk, k, tl, stalled, wordBar, c)) {
            "swap" -> {
                state = "accel"
                outcome = "swapped"
                fromChunk = k + 1
                latency = t - startT
                out += LiveAction.Outcome("swapped", null)
                out += LiveAction.CloseCpu
                out += LiveAction.Changed(k + 1)
                for (j in (k + 1)..accHave) out += LiveAction.Emit(j, "acc")
            }
            "stalled" -> endAttempt("stalled", out)
        }
    }

    private fun endAttempt(outcome: String, out: MutableList<LiveAction>) {
        state = "done"
        this.outcome = outcome
        out += LiveAction.Outcome(outcome, LiveDecide.recordUpdate(outcome))
        out += LiveAction.ReleaseAcc
    }

    /** 30.9: the take's part of the day's `live` object. */
    private fun tally(): Map<String, Any?> {
        val d = LinkedHashMap<String, Any?>()
        if (attempted) {
            d["attempts"] = 1L
            d[outcome!!] = 1L
            if (outcome == "swapped") {
                d["latency_ms"] = LiveDecide.latencyKey(latency)
                val end = if (state == "failed_over") failoverChunk.toLong() * adv else n
                d["seconds_after_swap"] = LiveDecide.tenths(maxOf(0L, end - fromChunk!!.toLong() * adv))
            }
        } else {
            val h = held
            if (seenReady && h != null && h in LiveConstants.HELD) d["held"] = h
        }
        return d
    }
}
