package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.Endpoints
import ai.quranlab.tajweedformer.cloud.ErrorCause
import ai.quranlab.tajweedformer.cloud.Failover
import ai.quranlab.tajweedformer.cloud.HostNames
import java.io.File
import java.io.IOException

/**
 * Where the model requests of a build's folder go: the folder is
 * the path of the lease answer's `base`, and every request for it (the manifest, each file, each range) goes to the
 * `models` hosts in their failover order, the base's own host first when it is not one of them. A folder that is not
 * on a host of Quran Lab's allow-list (a test's stand-in, the device speed check's own folder) is one fixed URL, asked
 * there only, as before 4.0.1.
 */
internal class ModelHosts private constructor(
    private val endpoints: Endpoints?,
    /** The base's host (ASCII lowercase); for a fixed folder, the folder URL itself. */
    val baseHost: String,
    /** The folder's path, starting and ending with `/`; empty for a fixed folder. */
    val path: String,
) {
    val fixed: Boolean get() = endpoints == null

    /** The hosts of one file's attempts, from `P` now (28.4: the next file of the build starts at the host that answered
     *  last), or the fixed folder. */
    fun plan(): FilePlan {
        val e = endpoints ?: return FilePlan(listOf(baseHost), listOf(baseHost), baseHost, false, null)
        e.refresh()
        val (order0, probe) = e.models.order(e.now())
        val order1 = if (baseHost !in e.models.hosts) listOf(baseHost) + order0 else order0
        // 35.7 item 3 (SDK 4.0.5): a host that served bad bytes in this process is left out while another remains
        val bad = synchronized(SplitPlan.MEMORY.lock) { SplitPlan.MEMORY.bad.toSet() }
        val order = order1.filter { it !in bad }.ifEmpty { order1 }
        return FilePlan(order, order.map { e.originOf(it) + path }, baseHost, probe, e, path)
    }

    companion object {
        /** The hosts of the folder [base] (a URL ending in `/`). */
        fun of(base: String, endpoints: Endpoints?): ModelHosts {
            val parts = endpoints?.let { HostNames.base(base) } ?: return ModelHosts(null, base, "")
            return ModelHosts(endpoints, parts.first, parts.second)
        }
    }
}

/**
 * One file's attempts across the model hosts (28.4): the attempt that 16.2's retry rule makes after its `g`-th failure
 * goes to host `g` of the order, cycling, so each resume after an unreachable failure asks the next host; 16.2's five
 * resumes and pauses are unchanged. [folders] are the folder URLs of [hosts], in the same order.
 */
internal class FilePlan(val hosts: List<String>, private val folders: List<String>, private val baseHost: String, private val probe: Boolean,
                        private val endpoints: Endpoints?, private val folderPath: String = "") {
    /** More than one host: a failure that is not the model host's own answer goes to the next one (28.3). */
    val many: Boolean get() = hosts.size > 1

    /**
     * 34.4 (SDK 4.0.5): hosts the file's requests moved past without a generation of 16.2's: a second request that
     * decided (the rest of the file is its host's), or two that were both unreachable (the order goes on after both).
     */
    @Volatile private var shift = 0

    private fun at(g: Int): Int = (g + shift) % hosts.size

    fun host(g: Int): String = hosts[at(g)]

    fun url(g: Int, path: String): String = folders[at(g)] + path

    /** The host at [i] of the order, and its URL for [path] (35.6: a range goes to the host the decide names). */
    fun hostAt(i: Int): String = hosts[i]

    fun urlAt(i: Int, path: String): String = folders[i] + path

    fun indexOf(host: String): Int = hosts.indexOf(host)

    /** 34.4: the request of generation [g] moved on by one host. */
    fun moveOn() {
        shift++
    }

    /** 34.9.1: the class of the last request of the file that failed (the why of the move that follows it). */
    @Volatile var lastClass: String? = null

    /** 34.9.7: the file left a host at least once (a move; never section 35's B beside it). */
    @Volatile var movedOnce = false
        private set

    /** 34.9.7 item 1: the order left [from] for [to] for one request of this file, for [why]. */
    fun moved(from: String, to: String, why: String) {
        if (from == to) return
        movedOnce = true
        try { endpoints?.meter?.move(from, to, why) } catch (_: Exception) {}
    }

    /** 34.9.7 item 2: the file's outcome on [host]. */
    fun outcome(host: String, key: String, cls: String? = null) {
        try { endpoints?.meter?.outcome(host, key, cls) } catch (_: Exception) {}
    }

    /** The host the last byte of the file came from (34.6), or null. */
    val lastBytes: String? get() = lastBytesFrom

    /** 34.9.1 `offline`: whether the device has no network now. */
    fun offline(): Boolean = try { endpoints?.offline?.invoke() == true } catch (_: Exception) { false }

    /**
     * 34.4 (SDK 4.0.5): where the request of generation [g] for [file] goes after 1.5 s without a status: the next host
     * of the order, or null with one host only (or a fixed folder).
     */
    fun hedge(g: Int, file: String, bothFailed: () -> Unit = {}): HedgeTo? = hedgeAt(g, 1, file, bothFailed)

    /** 34.4 and 28.12: the request of generation [g] sent to the host [k] places after its own (null past the last
     *  host). Won: that host's answer decided, and the file's host moves on to it; every request failed: the order goes
     *  on after it. */
    private fun hedgeAt(g: Int, k: Int, file: String, bothFailed: () -> Unit): HedgeTo? {
        if (!many || endpoints == null || k >= hosts.size) return null
        val at = g + k
        return HedgeTo(url(at, file), tap(at, file), won = {
            // 34.9.7: another request decided: a move of `hedge`
            val from = host(g)
            repeat(k) { moveOn() }
            moved(from, host(g), "hedge")
        }, bothFailed = { repeat(k) { moveOn() }; bothFailed() }, next = { hedgeAt(g, k + 1, file, bothFailed) })
    }

    @Volatile private var firstReason: String? = null
    @Volatile private var firstStatus: Int? = null

    /** 28.7: the first host's attempt was a request. A path held there (28.11 item 2) is not asked, and its move to the
     *  next host sends no `failover` report; diagnose's `lastFailover` still notes it. */
    @Volatile private var firstAsked = false

    /** 34.6: the host the last byte of the file came from (the answer that brought bytes last). */
    @Volatile private var lastBytesFrom: String? = null

    /** 28.7 `fallback`: the hosts a request of this file went to (a path held on a host, 28.11 item 2, is not asked). */
    private val requested: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The request of the attempt of generation [g] for [file] (its path in the folder): measured (34.6) and held per path
     *  and host (28.11 item 2), or null (a fixed folder, or nothing measures or holds it: then it goes out). */
    fun tap(g: Int, file: String? = null): ai.quranlab.tajweedformer.cloud.HostTap? = tapOf(host(g), file)

    /** A tap of [host] for a count of its own (34.9.1 `bad_body` at a file's end), or null. */
    fun tapOfHost(host: String): ai.quranlab.tajweedformer.cloud.HostTap? = endpoints?.tap(host, null, {}, {}, { c -> lastClass = c })

    /** The request to the host at [i] of the order (a range of section 35). */
    fun tapAt(i: Int, file: String? = null): ai.quranlab.tajweedformer.cloud.HostTap? = tapOf(hostAt(i), file)

    private fun tapOf(h: String, file: String?): ai.quranlab.tajweedformer.cloud.HostTap? {
        val t = endpoints?.tap(h, file?.let { folderPath + it }, { b -> lastBytesFrom = b }, { requested += h }, { c -> lastClass = c })
        if (t == null && file != null) requested += h
        return t
    }

    /**
     * 34.6: the attempt of generation [g] ended with [x]; when that is unreachable (28.3 item 3: no answer, a stall or a
     * cut, a 5xx, a redirect, a page that is not the host's own, a 2xx that is not the file), its host counts it. A
     * refusal, a slow down, a cancel or a write on the device is not.
     */
    fun unreachable(g: Int, x: Throwable) {
        // a path held on the host was not asked there: no request of its
        if (endpoints == null || !RetryPlan.resumable(x, true) || x.cause is HeldOnHost) return
        tap(g)?.unreachable()
    }

    /** 34.6: the file is in place: one of `files` for the host its last byte came from. */
    fun fileDone() {
        val h = lastBytesFrom ?: return
        try { endpoints?.meter?.file(h) } catch (_: Exception) {}
    }

    /** The attempt of generation [g] failed with [x]: the first host's failure is what a failover report names. */
    fun failed(g: Int, x: Throwable) {
        unreachable(g, x)
        if (g != 0 || firstReason != null) return
        val c = try { ErrorCause.of(x) } catch (_: Exception) { null }
        firstAsked = x.cause !is HeldOnHost
        firstReason = c?.reason?.takeIf { it in FIRST_REASONS } ?: if (x.cause is IOException) "network" else "http"
        firstStatus = c?.httpStatus
    }

    /** 28.7 `fallback`: a request of the file went to more than one host (a host skipped for a hold is not asked). */
    fun fallback(): Boolean = many && requested.size > 1

    /** The attempt of generation [g] ended the file (taken, refused or a slow down): its host becomes `P`, and when the
     *  first host had been unreachable, the silent `failover` report of [stage]: only when both were asked (28.7: the first
     *  host was not held, and the host it ended on answered, not a held 429 given without a request). */
    fun ended(g: Int, stage: String, settle: Boolean = true) {
        val e = endpoints ?: return
        val h = host(g)
        // 35.8: a file whose split set P (`p`) leaves P to it
        if (settle) e.settled(e.models, h, probe)
        if (g > 0 && many && h != hosts[0]) firstReason?.let {
            e.failedOver(Failover("models", hosts[0], h, it, firstStatus, e.now() / 1000, stage), report = firstAsked && h in requested)
        }
    }

    /** Every attempt failed without an answer of a host: the last failover names no host that answered. */
    fun unanswered(stage: String) {
        val e = endpoints ?: return
        firstReason?.let { e.failedOver(Failover("models", hosts[0], null, it, firstStatus, e.now() / 1000, stage)) }
    }

    /**
     * The validator of a part (`<path>.part.v`): its strong ETag and the host that gave it. 28.4: it is sent as If-Range
     * only to that host; on another host the Range goes alone, and the size and SHA-256 decide. A part of SDK 4.0.0 (the
     * ETag alone) came from the folder's own host. On a fixed folder the ETag alone is written, as before.
     */
    fun readValidator(f: File): Pair<String, String>? = try {
        f.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }?.lines()?.let { l ->
            l[0].trim() to (l.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: baseHost)
        }
    } catch (_: IOException) {
        null
    }

    fun writeValidator(f: File, etag: String, g: Int) = f.writeText(if (endpoints == null) etag else "$etag\n${host(g)}")

    private companion object {
        /** 28.7: the reasons of a first host's failure a failover names. */
        val FIRST_REASONS = setOf("network", "connect_timeout", "timeout", "http", "redirect", "invalid_answer")
    }
}
