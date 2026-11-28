package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.HttpResponse
import ai.quranlab.tajweedformer.SplitConstants
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Contract 34.6 (SDK 4.0.2): what this install's model requests measured, per `models` host and UTC day, for Quran
 * Lab's choice of host order. Counts only: the host (a name of the allow-list, 28.1), the files whose last byte came
 * from it (the build's manifest is one), the bytes, the requests (resumes included), those of them that ended
 * unreachable (28.3 item 3), the time from sent to status in [TTFB_MS] buckets, and the rate of each transfer of at
 * least [MIN_TRANSFER] bytes in [KBPS] buckets. No identifier, no address, no path, no time finer than the day.
 * Kept with the telemetry day ([Telemetry]) from the first start, the background job's downloads included, and sent as
 * the daily telemetry's `hosts` while [send] is on.
 */
internal object PerHostCounts {
    /** The one switch of the sending: on since the server takes `hosts` (34.6). Off: counted and kept, never sent. */
    @Volatile @JvmField var send: Boolean = true

    /**
     * SDK 4.0.5: 35.9's five fields (`probes`, `would_probe`, `gain`, `wasted`, `arms`) in each entry. The body is a closed
     * object, so they are held (counted and kept, never sent) until qlab-api's deploy that takes them is confirmed.
     */
    @Volatile @JvmField var sendSplit: Boolean = false

    /**
     * Contract 34.9.1 (SDK 4.0.4's fields, in Android from 4.0.5): `fail`, `proto` and `day_first` in each entry. On: the
     * server has taken them since 2026-11-23 (qlab-api `steering.js`).
     */
    @Volatile @JvmField var sendFailProto: Boolean = true

    /**
     * Contract 34.9.7 (SDK 4.0.4's fields, in Android from 4.0.5): `moves` and `outcome` in each entry. On: qlab-api
     * takes them since its 4757fd5 (dl-moves-404 merged; live 2026-11-23). Off: counted and kept, never sent.
     */
    @Volatile @JvmField var sendMoves: Boolean = true

    /** 34.9.7 item 4: at most this many distinct (from, to, why) a UTC day, and in a body. */
    const val MAX_MOVES = 32

    /** 34.9.3 item 5: at most this many sends after a download a UTC day (`DL_SENDS`). A test build may set it. */
    @Volatile @JvmField var dlSends: Int = 4

    /** At most this many hosts a day; a further host's counts are not kept. */
    const val MAX_HOSTS = 8

    /** `ttfb_ms`: under each edge, and the last bucket for the rest (9 buckets). */
    val TTFB_MS = longArrayOf(100, 250, 500, 1000, 1500, 3000, 6000, 10000)

    /** `kbps`, in kB/s of 1000 bytes: under each edge, and the last bucket for the rest (10 buckets). */
    val KBPS = longArrayOf(32, 64, 128, 256, 512, 1024, 2048, 4096, 8192)

    /** A transfer smaller than this (bytes) has no rate counted. */
    const val MIN_TRANSFER = 256L * 1024

    /** The bucket of [v] among [edges]: the first edge it is under, else the last bucket. */
    fun bucket(v: Double, edges: LongArray): Int {
        for (i in edges.indices) if (v < edges[i]) return i
        return edges.size
    }

    /** The `kbps` bucket of [bytes] read in [nanos] (kB/s of 1000 bytes is bytes per ms). */
    fun rateBucket(bytes: Long, nanos: Long): Int = bucket(bytes * 1_000_000.0 / maxOf(nanos, 1L), KBPS)
}

/** Where the model requests' counts go (34.6): the Client's [Telemetry]. Every call is for a `models` host. */
internal interface ModelHostMeter {
    /** One request sent to [host]; [ttfbMs] from sent to its status, null when it got none. */
    fun request(host: String, ttfbMs: Long?)

    /** One request to [host] ended unreachable (28.3 item 3). */
    fun unreachable(host: String)

    /** One answer's body from [host]: [bytes] read in [nanos] from the status to the last byte. */
    fun transfer(host: String, bytes: Long, nanos: Long)

    /** A file of the build whose last byte came from [host] is in place. */
    fun file(host: String)

    /** 34.4 (SDK 4.0.5): a request to [host] still without a status at 1.5 s, so a second request started. */
    fun hedged(host: String) {}

    /** 35.9 (SDK 4.0.5): a count of the decide on [host]: `probes`, `would_probe`, `slow_switches`, `bad_body`, or
     *  `gain` with [n] its bucket. */
    fun split(host: String, field: String, n: Long) {}

    /** 35.9: [bytes] discarded after a cut, on the host that sent them. */
    fun wasted(host: String, bytes: Long) {}

    /** 35.9 `arms`: a download ended on [host] as P, [acted] inside the switch's share, [failed] or not. */
    fun arm(host: String, acted: Boolean, failed: Boolean) {}

    /** 34.9.1: a request to [host] ended in the class [cls] ([FailClass.KEYS]). */
    fun fail(host: String, cls: String) {}

    /** 34.9.1 item 4: a request to [host] got a status over [version] (`h1`, `h2`, `h3`). */
    fun proto(host: String, version: String) {}

    /** 34.9.7 item 1: a model request left [from] for [to], for [why] (a class, `slow` or `hedge`). */
    fun move(from: String, to: String, why: String) {}

    /** 34.9.7 items 2 and 3: an outcome on [host]: `moved`, `failed` (with its class [cls]), `cancelled`, `paused`,
     *  `ready`, `not_ready`. */
    fun outcome(host: String, key: String, cls: String? = null) {}
}

/**
 * One model request to [host] (an allow-list name): measured for [meter] (34.6), and held by [holds] under [key] (28.11
 * item 2: per file path and host, `models <host><path>`). [lastByte] learns the host of an answer that brought bytes;
 * [sent] learns that the request went out to the host (an answer or none), which a held path's never does (28.7).
 */
internal class HostTap(private val meter: ModelHostMeter?, val host: String, private val lastByte: (String) -> Unit = {},
                       private val holds: RouteHolds? = null, private val key: String? = null, private val sent: () -> Unit = {},
                       /** 34.9.1 `offline`: the device has no network now. */
                       private val offline: () -> Boolean = { false },
                       /** 34.9.7: the class of a request that failed, for the move that follows it. */
                       private val onFail: (String) -> Unit = {}) {
    /** The request got no status (no connection, a timeout before the answer, the call's end): 34.9.1's class of [x],
     *  unless the SDK or the app ended it ([cancelled]: in no class). */
    fun noAnswer(x: Throwable? = null, cancelled: Boolean = true) {
        quiet { sent() }
        quiet { meter?.request(host, null) }
        if (!cancelled) fail(FailClass.noStatus(x, try { offline() } catch (_: Exception) { false }))
    }

    /** The request got its status [nanos] after it was sent, over [protocol] (34.9.1 item 4). */
    fun answered(nanos: Long, protocol: String? = null) {
        quiet { sent() }
        quiet { meter?.request(host, nanos / 1_000_000) }
        FailClass.proto(protocol)?.let { v -> quiet { meter?.proto(host, v) } }
    }

    /** 34.9.1: the request ended in [cls]. */
    fun fail(cls: String) {
        quiet { meter?.fail(host, cls) }
        quiet { onFail(cls) }
    }

    /** 34.9.1 `offline`: whether the device has no network now. */
    fun isOffline(): Boolean = try { offline() } catch (_: Exception) { false }

    /** 34.9.7: a request left this host for [to], for [why]. */
    fun moved(to: String, why: String) = quiet { if (to != host) meter?.move(host, to, why) }

    fun unreachable() = quiet { meter?.unreachable(host) }

    /** 34.4: still without a status at 1.5 s; a second request started on the next host. */
    fun hedged() = quiet { meter?.hedged(host) }

    /** The answer this path is held with on this host now, or null when it may be asked. */
    fun held(): RouteHolds.Hold? = key?.let { k -> try { holds?.held(k) } catch (_: Exception) { null } }

    /** [h] again, as the host's answer, without a request: its body, its type and the `Retry-After` left. */
    fun heldAnswer(h: RouteHolds.Hold): HttpResponse {
        val leftS = maxOf(1L, (h.untilMs - (holds?.now() ?: 0L) + 999) / 1000)
        val headers = h.headers.mapKeys { it.key.lowercase() } + ("retry-after" to leftS.toString())
        return HttpResponse(h.status, headers, java.io.ByteArrayInputStream(h.body))
    }

    /** The host's answer [status] (a 429, or a 503 with `Retry-After`: held until it ends). */
    fun hold(status: Int, headers: Map<String, String>, body: ByteArray) {
        val k = key ?: return
        quiet { holds?.hold(k, status, headers["retry-after"], headers.filterKeys { it.equals("content-type", true) }, body) }
    }

    /** [r], whose bytes are counted as they are read; the transfer is counted once, when the answer is closed. */
    fun metered(r: HttpResponse, statusAt: Long): HttpResponse {
        val body = Counted(r.body, statusAt)
        return HttpResponse(r.code, r.headers, body, r.protocol, onAbort = { r.abort() }) {
            try { r.close() } finally { body.report() }
        }
    }

    private inner class Counted(private val inner: InputStream, private val statusAt: Long) : InputStream() {
        @Volatile private var bytes = 0L
        @Volatile private var lastAt = statusAt
        private val reported = AtomicBoolean()

        override fun read(): Int = inner.read().also { if (it >= 0) got(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) got(it) }
        override fun available(): Int = inner.available()

        /** The answer closes the stream ([metered]). */
        override fun close() {}

        private fun got(n: Int) {
            bytes += n
            lastAt = System.nanoTime()
        }

        fun report() {
            if (!reported.compareAndSet(false, true) || bytes <= 0) return
            quiet { meter?.transfer(host, bytes, lastAt - statusAt) }
            quiet { lastByte(host) }
        }
    }

    private inline fun quiet(f: () -> Unit) = try { f() } catch (_: Exception) {}
}

/** One host's counts of a day (34.6). */
internal class HostCounts {
    var files = 0
    var bytes = 0L
    var requests = 0
    var unreachable = 0
    val ttfb = IntArray(PerHostCounts.TTFB_MS.size + 1)
    val kbps = IntArray(PerHostCounts.KBPS.size + 1)
    /** 34.4 (SDK 4.0.5): requests still without a status at 1.5 s. */
    var hedged = 0
    /** 34.6 `slow_switches` (SDK 4.0.5): cuts for slowness on this host (35.5 items 3, 6 and 7). */
    var slowSwitches = 0
    /** 35.9 (SDK 4.0.5): ranges served as B, split files that met 35.5 item 2 or 3, the verdicts as A by ratio, the
     *  bytes discarded after a cut, the downloads that ended here as P (outside and inside the share). */
    var probes = 0
    var wouldProbe = 0
    val gain = IntArray(SplitConstants.GAIN_BUCKETS_X100.size + 1)
    var wastedBytes = 0L
    val armsCount = IntArray(2)
    val armsActed = IntArray(2)
    /** 34.9.1 `bad_body` of a split file (35.7 item 3), kept for `fail`. */
    var badBody = 0
    /** 34.9.1: the requests that failed, by class ([FailClass.KEYS]), and those with a status by version. */
    val fail = LinkedHashMap<String, Int>()
    val proto = IntArray(FailClass.PROTO_KEYS.size)
    /** 34.9.7: the moves away from this host, by (to, why), in the order they came. */
    val moves = LinkedHashMap<Pair<String, String>, Int>()
    /** 34.9.7: the outcomes on this host: `moved`, `cancelled`, `paused`, `ready`, `not_ready`, and `failed` by class. */
    val outcome = LinkedHashMap<String, Int>()
    val outcomeFailed = LinkedHashMap<String, Int>()

    /** Whether nothing was counted since the entry began (34.9.2 item 4: nothing to seal). */
    val isBlank: Boolean get() = files == 0 && bytes == 0L && requests == 0 && unreachable == 0 && hedged == 0 && slowSwitches == 0 &&
        !hasSplit && badBody == 0 && fail.isEmpty() && proto.all { it == 0 } && moves.isEmpty() && outcome.isEmpty() && outcomeFailed.isEmpty()

    /** Whether 35.9 has anything for this entry. */
    val hasSplit: Boolean get() = probes > 0 || wouldProbe > 0 || gain.any { it > 0 } || wastedBytes > 0 || armsCount.any { it > 0 } || armsActed.any { it > 0 }

    /** The body's entry: exactly the fields the server takes (35.9's five while [PerHostCounts.sendSplit] is on). */
    fun json(host: String): Map<String, Any?> = linkedMapOf<String, Any?>(
        "role" to "models", "host" to host, "files" to cap(files), "bytes" to bytes.coerceIn(0, 1_000_000_000_000),
        "requests" to cap(requests), "unreachable" to cap(minOf(unreachable, requests)), "hedged" to cap(hedged),
        "slow_switches" to cap(slowSwitches),
        "ttfb_ms" to ttfb.map { cap(it) }, "kbps" to kbps.map { cap(it) }).also { m ->
        if (PerHostCounts.sendFailProto) {
            m["fail"] = FailClass.KEYS.mapNotNull { k -> fail[k]?.takeIf { it > 0 }?.let { k to cap10m(it) } }.toMap(LinkedHashMap())
            m["proto"] = FailClass.PROTO_KEYS.withIndex().filter { proto[it.index] > 0 }.associate { it.value to cap10m(proto[it.index]) }
            // `day_first` is the sealer's (34.9.4): set when the entry is sealed
        }
        if (PerHostCounts.sendMoves) {
            // each left out while it holds nothing (an entry without them is read as 34.9.1's)
            if (moves.isNotEmpty()) m["moves"] = moves.entries.map { (k, n) -> linkedMapOf("to" to k.first, "why" to k.second, "n" to cap10m(n)) }
            val o = LinkedHashMap<String, Any?>()
            for (k in listOf("moved", "cancelled", "paused", "ready", "not_ready")) outcome[k]?.takeIf { it > 0 }?.let { o[k] = cap10m(it) }
            val f = FailClass.KEYS.mapNotNull { k -> outcomeFailed[k]?.takeIf { it > 0 }?.let { k to cap10m(it) } }.toMap(LinkedHashMap())
            if (f.isNotEmpty()) o["failed"] = f
            if (o.isNotEmpty()) m["outcome"] = o
        }
        if (PerHostCounts.sendSplit) {
            m["probes"] = cap(probes)
            m["would_probe"] = cap(wouldProbe)
            m["gain"] = gain.map { cap(it) }
            m["wasted"] = cap(((wastedBytes + 999) / 1000).coerceAtMost(1_000_000).toInt())
            m["arms"] = linkedMapOf("count" to armsCount.map { cap(it) }, "acted" to armsActed.map { cap(it) })
        }
    }

    fun toStore(host: String): Map<String, Any?> = linkedMapOf("host" to host, "files" to files, "bytes" to bytes, "requests" to requests,
        "unreachable" to unreachable, "ttfb_ms" to ttfb.toList(), "kbps" to kbps.toList(), "hedged" to hedged, "slow_switches" to slowSwitches,
        "probes" to probes, "would_probe" to wouldProbe, "gain" to gain.toList(), "wasted_bytes" to wastedBytes,
        "arms_count" to armsCount.toList(), "arms_acted" to armsActed.toList(), "bad_body" to badBody,
        "fail" to LinkedHashMap(fail), "proto" to proto.toList(),
        "moves" to moves.entries.map { (k, n) -> listOf(k.first, k.second, n) }, "outcome" to LinkedHashMap(outcome), "outcome_failed" to LinkedHashMap(outcomeFailed))

    companion object {
        private fun cap(n: Int) = n.coerceIn(0, 1_000_000)
        private fun cap10m(n: Int) = n.coerceIn(0, 10_000_000)

        /** A stored entry, or null when it does not read. */
        fun fromStore(o: Map<*, *>): Pair<String, HostCounts>? {
            val host = o["host"] as? String ?: return null
            val c = HostCounts()
            fun n(k: String) = (o[k] as? Number)?.toLong() ?: 0L
            c.files = n("files").toInt(); c.bytes = n("bytes"); c.requests = n("requests").toInt(); c.unreachable = n("unreachable").toInt()
            (o["ttfb_ms"] as? List<*>)?.forEachIndexed { i, v -> if (i < c.ttfb.size) c.ttfb[i] = (v as? Number)?.toInt() ?: 0 }
            (o["kbps"] as? List<*>)?.forEachIndexed { i, v -> if (i < c.kbps.size) c.kbps[i] = (v as? Number)?.toInt() ?: 0 }
            // SDK 4.0.5; a day stored before reads them as 0
            c.hedged = n("hedged").toInt(); c.slowSwitches = n("slow_switches").toInt(); c.probes = n("probes").toInt()
            c.wouldProbe = n("would_probe").toInt(); c.wastedBytes = n("wasted_bytes"); c.badBody = n("bad_body").toInt()
            fun ints(k: String, dst: IntArray) = (o[k] as? List<*>)?.forEachIndexed { i, v -> if (i < dst.size) dst[i] = (v as? Number)?.toInt() ?: 0 }
            ints("gain", c.gain); ints("arms_count", c.armsCount); ints("arms_acted", c.armsActed)
            fun counts(k: String, dst: MutableMap<String, Int>) = (o[k] as? Map<*, *>)?.forEach { (a, v) -> if (a is String && v is Number) dst[a] = v.toInt() }
            counts("fail", c.fail); counts("outcome", c.outcome); counts("outcome_failed", c.outcomeFailed)
            ints("proto", c.proto)
            (o["moves"] as? List<*>)?.forEach { x ->
                (x as? List<*>)?.let { l ->
                    val to = l.getOrNull(0) as? String
                    val why = l.getOrNull(1) as? String
                    val n = (l.getOrNull(2) as? Number)?.toInt()
                    if (to != null && why != null && n != null) c.moves[to to why] = n
                }
            }
            return host to c
        }
    }
}
