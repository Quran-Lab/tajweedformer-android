package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.HostNames
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Contract 35.2 (SDK 4.0.5): the signed config's `flags.download_split`, `{"share": 0..100, "no_helper": [hosts]}`.
 * Absent or malformed: share 0 (every download is counted only). A `no_helper` entry off the allow-list (28.1) is
 * dropped; the rest are lowercased, repeats dropped.
 */
internal class DownloadSplit(val share: Int = 0, val noHelper: List<String> = emptyList()) {
    /**
     * Whether a download on [day] (UTC `YYYY-MM-DD`) is in the share: the first byte of SHA-256 of the device's random
     * value ([SplitSeed], 16 bytes, never sent) and the day, under `share * 256 / 100`.
     */
    fun inShare(seed: ByteArray, day: String): Boolean {
        if (share <= 0) return false
        val d = MessageDigest.getInstance("SHA-256").digest(seed + day.toByteArray(Charsets.UTF_8))
        return (d[0].toInt() and 0xff) < share * 256 / 100
    }

    companion object {
        @JvmField val OFF = DownloadSplit()

        fun parse(v: Any?): DownloadSplit {
            val o = v as? Map<*, *> ?: return OFF
            val n = o["share"] as? Number ?: return OFF
            val d = n.toDouble()
            if (d.isNaN() || d != Math.rint(d) || d < 0 || d > 100) return OFF
            val hosts = LinkedHashSet<String>()
            (o["no_helper"] as? List<*>)?.forEach { h -> if (h is String && HostNames.allowed(h)) hosts += HostNames.lower(h) }
            return DownloadSplit(d.toInt(), hosts.toList())
        }
    }
}

/** 35.2: the device's random value of the share's daily draw, kept in the Client's storage, never sent. */
internal object SplitSeed {
    fun file(storage: File): File = File(storage, "cloud/split-seed")

    /** The device's value, made the first time. */
    fun read(storage: File): ByteArray {
        val f = file(storage)
        try { f.takeIf { it.isFile }?.readBytes()?.takeIf { it.size == 16 }?.let { return it } } catch (_: IOException) {}
        val b = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeBytes(b)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: IOException) {
        }
        return b
    }

    /** `YYYY-MM-DD` of [ms] in UTC. */
    fun day(ms: Long): String = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString()
}

/**
 * What one CPU-set download is told at its start (35.2, 35.6): whether it is in the switch's share, the switch's
 * `no_helper`, the connection type, the process's memory, and where the decide's counts (35.9: nothing with telemetry
 * off, the switch still acts), the bytes a cut discarded, and P (28.3 item 5) go. [clock] is the process's monotonic
 * clock in ms.
 */
internal class SplitPlan(
    val shareOn: Boolean,
    val noHelper: Collection<String> = emptyList(),
    val conn: String = "other",
    val memory: SplitMemory = MEMORY,
    val count: (field: String, host: String, n: Long) -> Unit = { _, _, _ -> },
    val wasted: (host: String, bytes: Long) -> Unit = { _, _ -> },
    val settle: (host: String) -> Unit = {},
    /** 35.9 `arms`: the download ended (failed or not) with P on a host; the caller reads P. */
    val arm: (acted: Boolean, failed: Boolean) -> Unit = { _, _ -> },
    val constants: SplitConstants = SplitConstants.RELEASED,
    val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** The split file's session while it downloads: the other files' bytes are its lanes (35.3 item 5). */
    @Volatile var session: SplitSession? = null

    /** [n] bytes of another file of the download from [host]. */
    fun lane(host: String, n: Int) {
        session?.lane(host, n)
    }

    companion object {
        /** 35.6: the memory lives in the process. */
        @JvmField val MEMORY = SplitMemory()
    }
}

/**
 * The files a split file's ranges write beside its part (35.8: they survive a restart): a range from byte `lo` goes to
 * `<part>.r<lo>`, from its first byte on, and is joined to the part when the part reaches `lo`, so the part stays the
 * file's prefix and its SHA-256 is still made in order.
 */
internal object SplitFiles {
    private val NAME = Regex("^(.+)\\.r(\\d+)$")

    fun side(part: File, lo: Long): File = File(part.path + ".r" + lo)

    /** The side files of [part], by their first byte. */
    fun sides(part: File): Map<Long, File> {
        val out = java.util.TreeMap<Long, File>()
        val prefix = part.name
        for (f in part.parentFile?.listFiles() ?: emptyArray()) {
            val m = NAME.matchEntire(f.name) ?: continue
            if (m.groupValues[1] != prefix) continue
            m.groupValues[2].toLongOrNull()?.let { out[it] = f }
        }
        return out
    }

    /** The first byte of the next side file after [from] (exclusive), or null. */
    fun nextSide(part: File, from: Long): Long? = sides(part).keys.firstOrNull { it > from }

    fun wipe(part: File) {
        for (f in sides(part).values) f.delete()
    }

    /**
     * Appends to [part] every side file that starts where it ends, in order, each buffer into [hash] (the part's
     * digest, which holds its prefix); a side file joined is deleted. Returns the part's length after.
     */
    fun join(part: File, hash: PartHash?): Long {
        var end = if (part.isFile) part.length() else 0L
        while (true) {
            val f = side(part, end)
            if (!f.isFile) return end
            val n = f.length()
            if (n <= 0) { f.delete(); return end }
            hash?.upTo(end)
            java.io.FileOutputStream(part, true).use { out ->
                f.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val k = input.read(buf)
                        if (k < 0) break
                        try { out.write(buf, 0, k) } catch (x: IOException) { throw StoreWriteFailed(x) }
                        hash?.add(buf, k)
                    }
                }
            }
            f.delete()
            end += n
        }
    }
}

/**
 * Contract 35 (SDK 4.0.5): one split file of one download, the decide ([SplitDecide]) driven by the real requests.
 *
 * - **The file's request** (and each 16.2 resume) is the head: it writes the part, and is the decide's `main` (then
 *   `req`). Every write of the head and of the decide's ranges goes through [write] under [lock]: the bytes are clamped
 *   to the request's stop, written, then reported, so a cut never lands below what is on the device and nothing is
 *   written at or past a stop. What arrives past a stop is discarded and counted (`wasted`).
 * - **A range of the decide** (`start`) runs on a thread of its own: `GET` with `Range: bytes=lo-(end-1)`, never
 *   `If-Range`, to its host; its 206 must name exactly its start, end and the file's size (16.1), else it is `ignored`
 *   and cancelled at once. It writes to its side file ([SplitFiles]); they are joined to the part in order.
 * - **A cut** that finds a request at or past its byte ends it at once: no failure, no failover, no pause (35.6).
 * - **A tick** every [SplitConstants.tickMs] while the file downloads, stopped in a `finally` ([close]).
 * - `resume` is left to the head's 16.2 loop (its pause, the next host); `p`, `count`, `refused` and `restart` as
 *   35.6 says.
 */
internal class SplitSession(
    private val plan: SplitPlan,
    private val e: ModelManifest.FileEntry,
    private val part: File,
    private val files: FilePlan,
    private val transport: HttpTransport,
    private val auth: HeaderProvider?,
    private val cancel: Cancellation?,
    private val stats: FetchStats,
) : AutoCloseable {
    val lock = Object()
    private val c = plan.constants
    private val decide = SplitDecide(e.size, files.hosts, plan.noHelper, plan.shareOn, plan.memory, plan.conn, c)
    private var heads = 0
    private var ticker: ScheduledFuture<*>? = null
    private val writers = LinkedHashMap<String, Writer>()
    private var running = 0

    /** A refusal a range read: the call's answer (35.3 item 3). */
    @Volatile var refusal: Throwable? = null
        private set

    /** The decide set P (`p`): the file's end does not settle P again on its head's host (35.8). */
    @Volatile var settledP = false
        private set

    /** The decide asked for 16.2's resume of a remainder. */
    @Volatile var resumeAsked = false

    /** One request's write state. [file] null: the head, which writes the part through its own stream. */
    inner class Writer(val id: String, val host: String, val lo: Long, @Volatile var stop: Long, val file: File?, val positional: Boolean) {
        @Volatile var pos = lo
        /** The request reached its stop (or was cut at or below where it is): its end is the cut's, not a failure. */
        @Volatile var cutReached = false
        @Volatile var response: HttpResponse? = null
        @Volatile var ended = false
        var channel: RandomAccessFile? = null

        fun abort() {
            try { response?.abort() } catch (_: Exception) {}
        }
    }

    private fun now(): Long = plan.clock()

    /** The decide is active: it has not finished (a hash taken, a refusal, a cancel, a restart). */
    val active: Boolean get() = synchronized(lock) { !decide.finished }

    /** Whether a range of the decide is running now. */
    val busy: Boolean get() = synchronized(lock) { running > 0 }

    /** Starts the tick. */
    fun begin() {
        plan.session = this
        ticker = TICKS.scheduleAtFixedRate({
            try {
                synchronized(lock) { act(decide.tick(now())) }
            } catch (_: Exception) {
            }
        }, c.tickMs, c.tickMs, TimeUnit.MILLISECONDS)
    }

    /**
     * The head's request was taken on [host] (its status), writing the part from [lo] to [end] (the file's size, or
     * the next side file's first byte): the decide's `main` the first time, `req` after.
     */
    fun head(host: String, lo: Long, end: Long, response: HttpResponse): Writer = synchronized(lock) {
        heads++
        val id = "r$heads"
        val w = Writer(id, host, lo, end, null, false)
        w.response = response
        writers[id] = w
        val t = now()
        act(if (heads == 1 && end == e.size) decide.main(t, id, host, lo) else decide.req(t, id, host, lo, end))
        w
    }

    /** [n] bytes of the download's other files arrived from [host] (35.3 item 5). */
    fun lane(host: String, n: Int) = synchronized(lock) { act(decide.lane(now(), host, n.toLong())) }

    /**
     * [n] bytes of [buf] that [w] read: written up to its stop by [out] (the part's stream for the head), then reported.
     * Returns the bytes written; what was past the stop is discarded and counted. A request at its stop is cut.
     */
    fun write(w: Writer, buf: ByteArray, n: Int, out: (ByteArray, Int, Int) -> Unit): Int = synchronized(lock) {
        val allowed = maxOf(0L, minOf(n.toLong(), w.stop - w.pos)).toInt()
        if (allowed > 0) {
            out(buf, 0, allowed)
            w.pos += allowed
            act(decide.bytes(now(), w.id, allowed.toLong()))
        }
        if (n > allowed) try { plan.wasted(w.host, (n - allowed).toLong()) } catch (_: Exception) {}
        if (w.pos >= w.stop) {
            w.cutReached = true
            w.abort()
        }
        allowed
    }

    /** [w] ended: `done` at its stop or its cut, `broken` (unreachable after its status), `cancelled`. */
    fun ended(w: Writer, how: String) = synchronized(lock) {
        if (w.ended) return@synchronized
        w.ended = true
        act(decide.end(now(), w.id, if (w.cutReached) "done" else how))
        lock.notifyAll()
    }

    /** [host] was unreachable in this download, or held for this path (`unreachable`, `held`). */
    fun hostOut(host: String, why: String) = synchronized(lock) { act(decide.hostOut(now(), host, why)) }

    /** Waits until no range of the decide runs (the call's cancel ends them). */
    fun awaitIdle() {
        synchronized(lock) {
            while (running > 0) {
                if (cancel?.isCancelled == true) stopAll()
                lock.wait(50)
            }
        }
    }

    /** The file is complete and its SHA-256 was checked ([ok]): the decide's verdict on the hosts (35.7). Returns
     *  whether a refetch from the host with the most bytes was started (then [awaitIdle] and check again). */
    fun hash(ok: Boolean): Boolean = synchronized(lock) {
        val acts = decide.hash(now(), ok)
        val refetch = acts.any { it is SplitAction.Start }
        act(acts)
        refetch
    }

    /** The decide asked for the file to start again from byte 0 (35.7 item 3). */
    @Volatile var restartAsked = false
        private set

    private fun stopAll() {
        for (w in writers.values) if (!w.ended) w.abort()
    }

    /** Ends what runs and stops the tick (in the download's `finally`). */
    override fun close() {
        if (plan.session === this) plan.session = null
        ticker?.cancel(false)
        synchronized(lock) { stopAll() }
    }

    // ---------- the actions ----------

    private fun act(acts: List<SplitAction>) {
        // 34.9.7 item 1: a cut for slowness, then the remainder on another host, is a move of `slow`
        var slowFrom: String? = null
        for (a in acts) when (a) {
            is SplitAction.Start -> {
                slowFrom?.let { from -> if (decide.phase != "verify") files.moved(from, a.host, "slow") }
                slowFrom = null
                start(a)
            }
            is SplitAction.Cut -> writers[a.id]?.let { w ->
                w.stop = a.at
                if (w.pos >= w.stop) {
                    w.cutReached = true
                    w.abort()
                }
            }
            is SplitAction.Resume -> resumeAsked = true
            is SplitAction.Verdict -> {}
            is SplitAction.P -> {
                settledP = true
                try { plan.settle(a.host) } catch (_: Exception) {}
            }
            is SplitAction.Count -> {
                if (a.field == "slow_switches") slowFrom = a.host
                try { plan.count(a.field, a.host, a.n) } catch (_: Exception) {}
            }
            SplitAction.Refused -> stopAll()
            SplitAction.Restart -> restartAsked = true
        }
    }

    /** A range of the decide: its own thread, its side file (or the part itself, written in place, for a refetch). */
    private fun start(a: SplitAction.Start) {
        val refetch = decide.phase == "verify"
        val w = Writer(a.id, a.host, a.lo, a.end, if (refetch) part else SplitFiles.side(part, a.lo), refetch)
        writers[a.id] = w
        running++
        Thread({
            try {
                range(w)
            } finally {
                synchronized(lock) {
                    running--
                    lock.notifyAll()
                }
            }
        }, "tajweedformer-range-${a.id}").apply { isDaemon = true }.start()
    }

    /** One range of the decide, from its request to its end. */
    private fun range(w: Writer) {
        val i = files.indexOf(w.host)
        if (i < 0 || cancel?.isCancelled == true) {
            synchronized(lock) { act(decide.status(now(), w.id, "unreachable")) }
            w.ended = true
            return
        }
        val h = HashMap<String, String>()
        h["Accept-Encoding"] = "identity"
        h["Range"] = "bytes=${w.lo}-${w.stop - 1}"
        val tap = files.tapAt(i, e.path)
        val r = try {
            // 28.12 item 1: a range of section 35 keeps its own rules, 4.0.5's 5 s to connect among them
            ai.quranlab.tajweedformer.cloud.ConnectBound.with(ai.quranlab.tajweedformer.cloud.UrlConnectionTransport.CONNECT_TIMEOUT_MS) {
                modelRequest(transport, files.urlAt(i, e.path), e.path, h, auth, setOf(200, 206), cancel, tap)
            }
        } catch (x: TajweedError) {
            val kind = when {
                x is RecognizerException.DownloadFailed && (RetryPlan.resumable(x, true) || x.cause is NotTheHost) ->
                    if (x.cause is HeldOnHost || tap?.held() != null) "slow_down" else "unreachable"
                x is RecognizerException.ModelLimit || x.cause40?.reason == "rate_limited" -> "slow_down"
                else -> {
                    refusal = x
                    "refusal"
                }
            }
            synchronized(lock) {
                w.ended = true
                act(decide.status(now(), w.id, kind))
                lock.notifyAll()
            }
            return
        }
        stats.answer(r)
        w.response = r
        val bad = if (r.code != 206) "HTTP ${r.code}" else AnswerRule.range(r, w.lo, w.stop - 1, e.size)
        if (bad != null) {
            // a 2xx that is not its range: ignored, and cancelled at once (34.9.1: bad_body)
            tap?.fail("bad_body")
            r.abort()
            r.close()
            synchronized(lock) {
                w.ended = true
                act(decide.status(now(), w.id, "ignored"))
                lock.notifyAll()
            }
            return
        }
        synchronized(lock) { act(decide.status(now(), w.id, "taken")) }
        val reading = cancel?.whenCancelled { r.abort() }
        var how = "done"
        try {
            val buf = ByteArray(ModelDownloader.BUFFER)
            if (w.positional) {
                w.channel = RandomAccessFile(part, "rw")
            }
            val out: java.io.OutputStream? = if (w.positional) null else java.io.FileOutputStream(w.file!!, false)
            try {
                while (w.pos < w.stop) {
                    if (cancel?.isCancelled == true) { how = "cancelled"; break }
                    val n = try { r.body.read(buf) } catch (x: IOException) {
                        if (!w.cutReached) how = if (cancel?.isCancelled == true) "cancelled" else "broken"
                        // 34.9.1: a body cut after its status (not a cut of the decide, not a cancel)
                        if (how == "broken") tap?.fail("cut")
                        break
                    }
                    if (n < 0) {
                        if (w.pos < w.stop && !w.cutReached) tap?.fail("cut")
                        break
                    }
                    stats.bytes(r, n)
                    write(w, buf, n) { b, off, len ->
                        try {
                            if (out != null) out.write(b, off, len) else w.channel!!.let { ch -> ch.seek(w.pos); ch.write(b, off, len) }
                        } catch (x: IOException) {
                            throw StoreWriteFailed(x)
                        }
                    }
                }
            } finally {
                try { out?.close() } catch (_: IOException) {}
                try { w.channel?.close() } catch (_: IOException) {}
            }
        } catch (_: IOException) {
            // a write on the device failed: the range ends; its remainder goes back
            how = "broken"
        } finally {
            reading?.close()
            try { r.close() } catch (_: Exception) {}
        }
        ended(w, how)
    }

    companion object {
        /** The ticks of every split file of the process: one daemon thread. */
        private val TICKS = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tajweedformer-split-tick").apply { isDaemon = true } }
    }
}
