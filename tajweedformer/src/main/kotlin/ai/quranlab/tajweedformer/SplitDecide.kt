package ai.quranlab.tajweedformer

/**
 * Contract 35 (`sdk_4.0.0/SPLIT_40.md`, SDK 4.0.5): the constants of 35.4. A test build may set each; a released build
 * uses [RELEASED].
 */
internal data class SplitConstants(
    val tickMs: Long = 500,
    val warmupMs: Long = 2000,
    val windowMs: Long = 3000,
    val etaMinMs: Long = 12000,
    val leftMin: Long = 4L shl 20,
    val stallMs: Long = 2000,
    val floorBps: Long = 64000,
    val gainMinX100: Long = 130,
    val stealMin: Long = 2L shl 20,
    val stealEtaMinMs: Long = 4000,
    val maxSteals: Int = 2,
    val maxHosts: Int = 2,
    val maxHostChanges: Int = 3,
    val align: Long = 65536,
    val phoneBoundMs: Long = 1_800_000,
) {
    companion object {
        @JvmField val RELEASED = SplitConstants()

        /** 35.9 `gain`: 6 counts, under each bound (ratio times 100), and the last for the rest. */
        @JvmField val GAIN_BUCKETS_X100 = longArrayOf(110, 130, 150, 200, 400)

        fun gainBucket(ratioX100: Long): Int {
            for (i in GAIN_BUCKETS_X100.indices) if (ratioX100 < GAIN_BUCKETS_X100[i]) return i
            return GAIN_BUCKETS_X100.size
        }
    }
}

/**
 * 35.6: the process's memory of the decide, kept for the process and changed by each decide: the winner per connection
 * type, the phone-bound hold per connection type (its end on the shared monotonic clock), and the hosts that served bad
 * bytes. A decide reads and changes it under the caller's lock ([SplitMemory.lock]).
 */
internal class SplitMemory {
    val winner: MutableMap<String, String> = LinkedHashMap()
    val phoneBoundUntil: MutableMap<String, Long> = LinkedHashMap()
    val bad: MutableList<String> = ArrayList()
    val lock = Any()

    fun json(): Map<String, Any?> = linkedMapOf("winner" to LinkedHashMap(winner), "phone_bound_until" to LinkedHashMap(phoneBoundUntil), "bad" to ArrayList(bad))

    companion object {
        /** The memory a vector's `init` gives (`{"winner": {...}, "phone_bound_until": {...}, "bad": [...]}`). */
        fun of(o: Map<*, *>?): SplitMemory {
            val m = SplitMemory()
            (o?.get("winner") as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is String) m.winner[k] = v }
            (o?.get("phone_bound_until") as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is Number) m.phoneBoundUntil[k] = v.toLong() }
            (o?.get("bad") as? List<*>)?.forEach { if (it is String) m.bad += it }
            return m
        }
    }
}

/** 35.6: what the decide asks the SDK to do, in order. */
internal sealed class SplitAction {
    /** `GET` with `Range: bytes=lo-(end-1)` to [host], no `If-Range`; its bytes go to the file at [lo]. */
    data class Start(val id: String, val host: String, val lo: Long, val end: Long) : SplitAction()
    /** Request [id] writes nothing at or past [at]; when its write position reaches it (or has), it is cancelled. */
    data class Cut(val id: String, val at: Long) : SplitAction()
    /** 16.2's resume of that remainder (its pause, the next host of the order); reported back as `req`. */
    data class Resume(val lo: Long, val end: Long) : SplitAction()
    /** Counted already; for diagnosis. */
    data class Verdict(val kind: String, val ratioX100: Long) : SplitAction()
    /** P becomes [host] (28.3 item 5) for the connection type. */
    data class P(val host: String) : SplitAction()
    /** Adds [n] to the day's `hosts` entry of [host] (35.9); for `gain`, [n] is the bucket. */
    data class Count(val field: String, val host: String, val n: Long) : SplitAction()
    /** The call ends with the refusal it got. */
    object Refused : SplitAction()
    /** The file starts again from byte 0, without the hosts marked bad (16.1). */
    object Restart : SplitAction()

    /** As the vectors write it. */
    fun json(): List<Any?> = when (this) {
        is Start -> listOf("start", id, host, lo, end)
        is Cut -> listOf("cut", id, at)
        is Resume -> listOf("resume", lo, end)
        is Verdict -> listOf("verdict", kind, ratioX100)
        is P -> listOf("p", host)
        is Count -> listOf("count", field, host, n)
        Refused -> listOf("refused")
        Restart -> listOf("restart")
    }
}

/**
 * Contract 35.6 (SDK 4.0.5): the decide, the pure function of section 35 for one split file of [size] bytes. No I/O and
 * no clock of its own: the SDK feeds the events in the order they happened (times on the process's monotonic clock, in
 * ms) and does what each returned action says, in order. Line for line the reference's `Split` (`tools/split40.py`,
 * contract 0db5587); where the prose and the reference differ, the reference and its vectors (`split_40.json`) decide.
 *
 * [order]: the models order in force for the file (28.3: P first, then the list); [noHelper]: 35.2's hosts never used
 * as B; [shareOn]: this download is in the switch's share (otherwise everything is counted and nothing is sent);
 * [memory]: the process's ([SplitMemory]); [conn]: the connection type (`wifi`, `cellular`, `wired`, `other`).
 *
 * Not thread safe: one caller at a time, under [SplitMemory.lock] when the memory is shared.
 */
internal class SplitDecide(
    val size: Long,
    order: List<String>,
    noHelper: Collection<String> = emptyList(),
    private val shareOn: Boolean = true,
    val memory: SplitMemory = SplitMemory(),
    private val conn: String = "cellular",
    private val c: SplitConstants = SplitConstants.RELEASED,
) {
    private val order = order.toList()
    private val noHelper = noHelper.toSet()

    private class Req(val id: String, val host: String, val lo: Long, var stop: Long, var kind: String, t: Long, var statusT: Long?) {
        var pos = lo
        var lastT = statusT ?: t
        var state = "running"
        val samples = ArrayList<LongArray>()
        var endT: Long? = null
    }

    private val reqs = LinkedHashMap<String, Req>()
    private var main: String? = null
    private var probe: String? = null

    /** single, split, verify, done, over */
    var phase = "single"
        private set
    private val hostCum = LinkedHashMap<String, Long>()
    private val hostSamples = HashMap<String, ArrayList<LongArray>>()
    /** host -> why it may not help this file (unreachable, held, slow, ignored, bad) */
    private val out = LinkedHashMap<String, String>()
    private var changes = 0
    private var steals = 0
    /** null, server_bound, phone_bound */
    var verdict: String? = null
        private set
    private var aBefore = 0L
    private var would = false
    private val pending = ArrayList<LongArray>()
    private val pieces = ArrayList<Triple<Long, Long, String>>()
    private val verifyQ = ArrayList<LongArray>()
    private var verifyHost: String? = null
    private var verifyBad: Set<String> = emptySet()
    private var waiting: String? = null
    private var n = 0

    /** Whether the file's ranges are over: done (its hash taken) or over (a refusal, a cancel, a restart). */
    val finished: Boolean get() = phase == "done" || phase == "over"

    /** The host a range of the decide ([id]) is on, or null. */
    fun hostOf(id: String): String? = reqs[id]?.host

    // ---------- helpers ----------
    private fun nextId(): String {
        n += 1
        return "s$n"
    }

    private fun running(): List<Req> = reqs.values.filter { it.state == "running" }

    private fun alignDown(x: Long): Long = x - (x % c.align)

    private fun alignUp(x: Long): Long {
        val r = x % c.align
        return if (r == 0L) x else x + c.align - r
    }

    /** bytes a second on [host] over the last window, from the newest sample at or before t - window that is not older
     *  than [since]; null without one */
    private fun rateHost(host: String, t: Long, since: Long): Long? {
        var best: LongArray? = null
        for (s in hostSamples[host] ?: emptyList<LongArray>()) if (s[0] in since..(t - c.windowMs)) best = s
        val b = best ?: return null
        return ((hostCum[host] ?: 0L) - b[1]) * 1000 / maxOf(1L, t - b[0])
    }

    /** the same for one request; without a window yet, its average since its status */
    private fun rateReq(r: Req, t: Long): Long {
        val st = r.statusT!!
        var best: LongArray? = null
        for (s in r.samples) if (st + c.warmupMs <= s[0] && s[0] <= t - c.windowMs) best = s
        best?.let { return (r.pos - it[1]) * 1000 / maxOf(1L, t - it[0]) }
        return (r.pos - r.lo) * 1000 / maxOf(1L, t - st)
    }

    private fun pick(avoid: Set<String>): String? {
        val cands = ArrayList<String>()
        val w = memory.winner[conn]
        if (w != null && w in order) cands += w
        for (h in order) if (h !in cands) cands += h
        val busy = running().map { it.host }.toSet()
        for (h in cands) {
            if (h in avoid || h in busy || h in noHelper || h in out || h in memory.bad) continue
            return h
        }
        return null
    }

    private fun start(acts: MutableList<SplitAction>, t: Long, host: String, lo: Long, end: Long, kind: String): String {
        val id = nextId()
        reqs[id] = Req(id, host, lo, end, kind, t, null)
        acts += SplitAction.Start(id, host, lo, end)
        return id
    }

    private fun cut(acts: MutableList<SplitAction>, r: Req, at: Long) {
        r.stop = at
        acts += SplitAction.Cut(r.id, at)
    }

    private fun count(acts: MutableList<SplitAction>, field: String, host: String, n: Long = 1) {
        acts += SplitAction.Count(field, host, n)
    }

    // ---------- the events ----------

    /** One event as the vectors write it (`["main", t, id, host, lo]`, ...): the actions it returns, in order. */
    fun event(ev: List<Any?>): List<SplitAction> {
        fun l(i: Int): Long = (ev[i] as Number).toLong()
        fun s(i: Int): String = ev[i] as String
        return when (val kind = ev[0] as String) {
            "main" -> main(l(1), s(2), s(3), l(4))
            "req" -> req(l(1), s(2), s(3), l(4), l(5))
            "host_out" -> hostOut(l(1), s(2), s(3))
            "status" -> status(l(1), s(2), s(3))
            "bytes" -> bytes(l(1), s(2), l(3))
            "lane" -> lane(l(1), s(2), l(3))
            "end" -> end(l(1), s(2), s(3))
            "tick" -> tick(l(1))
            "hash" -> hash(l(1), ev[2] as Boolean)
            else -> throw IllegalArgumentException("no event $kind")
        }
    }

    private inline fun run(kind: String, f: (MutableList<SplitAction>) -> Unit): List<SplitAction> {
        val acts = ArrayList<SplitAction>()
        if (finished && kind != "hash") return acts
        f(acts)
        return acts
    }

    /** The file's own request (no Range, or 16.2's `bytes=lo-`) was taken on [host] at [t], writing from [lo]. */
    fun main(t: Long, id: String, host: String, lo: Long): List<SplitAction> = run("main") {
        reqs[id] = Req(id, host, lo, size, "main", t, t)
        main = id
        phase = "single"
    }

    /** A range the SDK sent for a `resume` action (16.2's pause and host) was taken at [t]. */
    fun req(t: Long, id: String, host: String, lo: Long, end: Long): List<SplitAction> = run("req") {
        reqs[id] = Req(id, host, lo, end, "resume", t, t)
        if (running().none { it.id != id }) {
            main = id
            phase = "single"
        }
    }

    /** [host] was unreachable in this download, or is held by 28.11 for this path (`unreachable`, `held`). */
    fun hostOut(t: Long, host: String, why: String): List<SplitAction> = run("host_out") {
        out.putIfAbsent(host, why)
    }

    /** [n] bytes of the download's other files arrived from [host]. */
    fun lane(t: Long, host: String, n: Long): List<SplitAction> = run("lane") {
        hostCum[host] = (hostCum[host] ?: 0L) + n
    }

    /** [n] more bytes of request [id] were written (at most up to its cut). */
    fun bytes(t: Long, id: String, n: Long): List<SplitAction> = run("bytes") {
        val r = reqs[id] ?: return@run
        r.pos += n
        r.lastT = t
        hostCum[r.host] = (hostCum[r.host] ?: 0L) + n
    }

    /** A range of the decide got its status: `taken`, `ignored`, `slow_down`, `refusal`, `unreachable`. */
    fun status(t: Long, id: String, kind: String): List<SplitAction> = run("status") { acts ->
        val r = reqs[id] ?: return@run
        if (kind == "taken") {
            r.statusT = t
            r.lastT = t
            return@run
        }
        r.state = "failed"
        if (kind == "refusal") {
            acts += SplitAction.Refused
            phase = "over"
            return@run
        }
        out.putIfAbsent(r.host, when (kind) { "ignored" -> "ignored"; "slow_down" -> "held"; else -> "unreachable" })
        lost(acts, t, r, r.lo)
    }

    /** 35.5 item 7: a range cut at its byte for slowness (a stall); what is left goes back. */
    private fun drop(acts: MutableList<SplitAction>, t: Long, r: Req) {
        out.putIfAbsent(r.host, "slow")
        count(acts, "slow_switches", r.host)
        r.state = "dropped"
        val end = r.stop
        cut(acts, r, r.pos)
        lost(acts, t, r, r.pos, end)
    }

    /** A range of ours ended before its stop: what is left, from [from] to [end0] (its stop), goes back. */
    private fun lost(acts: MutableList<SplitAction>, t: Long, r: Req, from: Long, end0: Long? = null) {
        if (r.pos > r.lo) pieces += Triple(r.lo, r.pos, r.host)
        val lo = maxOf(from, r.pos)
        val end = end0 ?: r.stop
        if (lo >= end) return
        if (phase == "split" && r.id == probe) {
            val m = main?.let { reqs[it] }
            if (m != null && m.state == "running" && lo == m.stop) {
                // nothing of the tail was written by the second host: the first goes on to its end
                cut(acts, m, end)
                phase = "single"
                probe = null
                verdict = null
                return
            }
            if (m != null && m.state == "running" && changes < c.maxHostChanges) {
                val h = pick(setOf(r.host))
                if (h != null) {
                    changes += 1
                    probe = start(acts, t, h, lo, end, "probe")
                    count(acts, "probes", h)
                    return
                }
            }
        }
        pending += longArrayOf(lo, end)
        reassign(acts, t)
    }

    private fun reassign(acts: MutableList<SplitAction>, t: Long) {
        if (pending.isEmpty()) return
        val w = waiting?.let { reqs[it] }
        if (w != null && running().none { it.host == w.host }) {
            // a host that finished its range and waits to steal takes what went back
            waiting = null
            val p = pending.removeAt(0)
            start(acts, t, w.host, p[0], p[1], "move")
            return
        }
        if (running().isNotEmpty()) return   // the host that finishes next takes it
        val p = pending.removeAt(0)
        acts += SplitAction.Resume(p[0], p[1])
    }

    /** Request [id] ended: `done` (its end or its cut), `broken` (unreachable after its status), `cancelled`. */
    fun end(t: Long, id: String, how: String): List<SplitAction> = run("end") { acts ->
        val r = reqs[id] ?: return@run
        if (r.state != "running") return@run
        if (how == "cancelled") {
            r.state = "cancelled"
            phase = "over"
            return@run
        }
        if (how == "broken") {
            r.state = "failed"
            out.putIfAbsent(r.host, "unreachable")
            lost(acts, t, r, r.pos)
            return@run
        }
        if (r.pos < r.stop && phase != "verify") {   // ended short without saying broken: it is broken
            r.state = "failed"
            out.putIfAbsent(r.host, "unreachable")
            lost(acts, t, r, r.pos)
            return@run
        }
        r.state = "done"
        r.endT = t
        if (r.pos > r.lo) pieces += Triple(r.lo, r.pos, r.host)
        if (phase == "verify") {
            verifyNext(acts, t)
            return@run
        }
        if (phase == "split" && id == probe && verdict == null) verdictOf(acts, t, endOfProbe = true)
        if (r.kind == "move" && running().isEmpty() && pending.isEmpty()) acts += SplitAction.P(r.host)
        if (pending.isNotEmpty()) {
            val p = pending.removeAt(0)
            start(acts, t, r.host, p[0], p[1], "move")
            return@run
        }
        steal(acts, t, r)
    }

    private fun steal(acts: MutableList<SplitAction>, t: Long, fin: Req) {
        waiting = null
        val others = running().filter { it.host != fin.host }
        if (others.isEmpty() || verdict == "phone_bound" || steals >= c.maxSteals) return
        val o = others[0]
        val left = o.stop - o.pos
        if (left < c.stealMin) return
        val ost = o.statusT
        if (ost == null || t < ost + c.warmupMs) {
            // 35.5 item 6: a range without its status, or still in its warm-up, has no rate that says anything; the
            // finished host waits, and the steal is decided at the first tick after the warm-up
            waiting = fin.id
            return
        }
        val rs = rateReq(o, t)
        if (rs > 0 && left * 1000 < c.stealEtaMinMs * rs) return
        val rf = rateReq(fin, fin.endT ?: t)
        var y: Long
        if (rs < c.floorBps) {
            y = o.pos
        } else {
            val x = left * rf / (rf + rs)
            y = alignUp(o.stop - x)
            if (y <= o.pos) y = o.pos
            if (o.stop - y < c.align) return
        }
        val end = o.stop
        cut(acts, o, y)
        if (y == o.pos) count(acts, "slow_switches", o.host)
        steals += 1
        start(acts, t, fin.host, y, end, "steal")
    }

    private fun verdictOf(acts: MutableList<SplitAction>, t: Long, endOfProbe: Boolean = false) {
        val p = reqs[probe!!]!!
        val a = reqs[main!!]!!
        val ra: Long
        val rb: Long
        if (endOfProbe) {
            rb = (p.pos - p.lo) * 1000 / maxOf(1L, t - p.statusT!!)
            ra = rateHost(a.host, t, a.statusT!! + c.warmupMs) ?: ((a.pos - a.lo) * 1000 / maxOf(1L, t - a.statusT!!))
        } else {
            val since = p.statusT!! + c.warmupMs
            ra = rateHost(a.host, t, since) ?: 0
            rb = rateHost(p.host, t, since) ?: 0
        }
        val ratio = minOf(9999L, (ra + rb) * 100 / maxOf(1L, aBefore))
        count(acts, "gain", a.host, SplitConstants.gainBucket(ratio).toLong())
        if (ratio >= c.gainMinX100) {
            verdict = "server_bound"
            val faster = if (rb > ra) p.host else a.host
            memory.winner[conn] = faster
            acts += SplitAction.Verdict("server_bound", ratio)
            acts += SplitAction.P(faster)
        } else {
            verdict = "phone_bound"
            memory.phoneBoundUntil[conn] = t + c.phoneBoundMs
            acts += SplitAction.Verdict("phone_bound", ratio)
        }
    }

    /** At least every [SplitConstants.tickMs] while the split file downloads. */
    fun tick(t: Long): List<SplitAction> = run("tick") { acts ->
        for ((h, cum) in hostCum) {
            val s = hostSamples.getOrPut(h) { ArrayList() }
            s += longArrayOf(t, cum)
            // keep what a window can still need
            while (s.size > 2 && s[1][0] <= t - c.windowMs - c.tickMs) s.removeAt(0)
        }
        for (r in running()) {
            if (r.statusT != null) {
                r.samples += longArrayOf(t, r.pos)
                while (r.samples.size > 2 && r.samples[1][0] <= t - c.windowMs - c.tickMs) r.samples.removeAt(0)
            }
        }
        if (phase == "single") {
            trigger(acts, t)
        } else if (phase == "split") {
            for (r in running().sortedBy { it.id }) {
                val st = r.statusT
                if (st != null && t >= st + c.warmupMs && t - r.lastT >= c.stallMs && r.pos < r.stop && running().any { it.id != r.id }) {
                    drop(acts, t, r)
                }
            }
            val p = probe?.let { reqs[it] }
            if (phase == "split" && p != null && p.state == "running" && p.statusT != null && verdict == null &&
                t >= p.statusT!! + c.warmupMs + c.windowMs) {
                verdictOf(acts, t)
            }
            reassign(acts, t)
            val w = waiting?.let { reqs[it] }
            if (phase == "split" && w != null && running().none { it.host == w.host }) steal(acts, t, w)
        }
    }

    private fun trigger(acts: MutableList<SplitAction>, t: Long) {
        val m = main?.let { reqs[it] } ?: return
        val st = m.statusT
        if (m.state != "running" || st == null) return
        val left = size - m.pos
        if (left < c.leftMin || t < st + c.warmupMs) return
        var why: String? = null
        var r: Long? = null
        if (t - m.lastT >= c.stallMs) {
            why = "stall"
        } else if (t >= st + c.warmupMs + c.windowMs) {
            r = rateHost(m.host, t, st + c.warmupMs) ?: return
            if (r < c.floorBps) why = "floor" else if (left * 1000 >= c.etaMinMs * r) why = "eta"
        }
        if (why == null) return
        if (!would) {
            would = true
            count(acts, "would_probe", m.host)
        }
        if (!shareOn) return
        if ((memory.phoneBoundUntil[conn] ?: 0L) > t) return
        if (changes >= c.maxHostChanges) return
        val b = pick(setOf(m.host)) ?: return
        changes += 1
        if (why == "eta") {
            val mid = alignDown(m.pos + left / 2)
            aBefore = r!!
            cut(acts, m, mid)
            probe = start(acts, t, b, mid, size, "probe")
            count(acts, "probes", b)
            phase = "split"
        } else {
            // 34.5's cut: this host is left for slowness, the file goes on from its byte on the next
            out.putIfAbsent(m.host, "slow")
            count(acts, "slow_switches", m.host)
            val at = m.pos
            cut(acts, m, at)
            val id = start(acts, t, b, at, size, "move")
            main = id
            reqs[id]!!.kind = "move"
        }
    }

    /** The file is complete (no request of the decide running) and its SHA-256 was checked: [ok]. */
    fun hash(t: Long, ok: Boolean): List<SplitAction> = run("hash") { acts ->
        if (ok) {
            if (phase == "verify") {
                for (h in verifyBad.sorted()) {
                    count(acts, "bad_body", h)
                    if (h !in memory.bad) memory.bad += h
                }
            }
            phase = "done"
            return@run
        }
        val hosts = LinkedHashMap<String, Long>()
        for ((lo, end, h) in pieces) hosts[h] = (hosts[h] ?: 0L) + (end - lo)
        if (phase == "verify" || hosts.size < 2) {
            val bad = if (phase == "verify") verifyHost else hosts.keys.firstOrNull()
            if (bad != null) {
                count(acts, "bad_body", bad)
                if (bad !in memory.bad) memory.bad += bad
            }
            acts += SplitAction.Restart
            phase = "over"
            return@run
        }
        // 35.7 item 3: ask the host that brought the most bytes for the others' ranges (a tie: the first host's, then
        // the first seen)
        val first = pieces[0].third
        var maj: String? = null
        for ((h, b) in hosts) {
            val cur = maj
            if (cur == null) { maj = h; continue }
            val bc = hosts[cur]!!
            if (b > bc || (b == bc && h == first && cur != first)) maj = h
        }
        verifyHost = maj
        verifyBad = hosts.keys - maj!!
        verifyQ.clear()
        pieces.filter { it.third != maj }.map { longArrayOf(it.first, it.second) }
            .sortedWith(compareBy<LongArray>({ it[0] }, { it[1] })).forEach { verifyQ += it }
        phase = "verify"
        verifyNext(acts, t)
    }

    private fun verifyNext(acts: MutableList<SplitAction>, t: Long) {
        if (verifyQ.isNotEmpty()) {
            val q = verifyQ.removeAt(0)
            start(acts, t, verifyHost!!, q[0], q[1], "refetch")
        }
    }
}
