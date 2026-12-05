package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.connectWithin
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * The system does not let this app use the network (Android: the INTERNET permission, which the SDK's manifest
 * declares, was taken out of the app's manifest). An IOException, so everything that waits for a connection treats it
 * as having none; the calls that need the network name it (`network_not_permitted`).
 */
internal class NetworkNotPermitted(cause: SecurityException) :
    IOException("the system does not let this app use the network: ${cause.message}", cause)

/** [request], where a request to a server is made: the system's refusal of the network leaves as [NetworkNotPermitted]. */
internal fun <T> permitted(request: () -> T): T = try {
    request()
} catch (e: SecurityException) {
    throw NetworkNotPermitted(e)
}

/**
 * The HTTP the model downloader uses: one GET with headers. The default is [UrlConnectionTransport]
 * (`HttpURLConnection`, no dependency). Internal: no app can pass a transport (SPEC 15.1).
 */
internal fun interface HttpTransport {
    /** A GET of [url] with [headers]. Throws IOException for a network failure. */
    @Throws(IOException::class)
    fun get(url: String, headers: Map<String, String>): HttpResponse

    /**
     * A GET that [cancel] can end while it waits for the answer (the Client was closed, or a download in ranges was
     * ended): the request then fails with an IOException at once. A transport that cannot end a waiting request makes
     * the plain request; the answer's own [HttpResponse.abort] ends it once it has come.
     */
    @Throws(IOException::class)
    fun get(url: String, headers: Map<String, String>, cancel: Cancellation?): HttpResponse = get(url, headers)

    /**
     * Whether requests made at the same time each have a connection of their own (`HttpURLConnection` over HTTP/1.1:
     * yes). Only then are several ranges of a file asked for at once: ranges over ONE multiplexed HTTP/2 or HTTP/3
     * connection share its congestion window and are not faster, so such a transport fetches them one after another.
     */
    val separateConnections: Boolean get() = true
}

/** An HTTP answer: status, headers (names lower case), the body. Close it when done. */
internal class HttpResponse(
    val code: Int,
    /** Header names in lower case. */
    val headers: Map<String, String>,
    val body: InputStream,
    /** The protocol the answer came over, as negotiated: `http/1.1`, `h2`, `h3`, or `unknown`. */
    val protocol: String = UNKNOWN_PROTOCOL,
    /** Ends the request from another thread: a read that waits for bytes fails at once. Null: [onClose]. */
    private val onAbort: (() -> Unit)? = null,
    /** Last, so that a caller's trailing lambda is this one. */
    private val onClose: () -> Unit = {},
) : Closeable {
    fun header(name: String): String? = headers[name.lowercase()]
    override fun close() {
        try { body.close() } catch (_: IOException) {}
        onClose()
    }

    /** Ends the request from any thread, at any time (the thread that reads gets an IOException); never throws. */
    fun abort() {
        try { (onAbort ?: onClose)() } catch (_: Exception) {}
    }

    companion object {
        const val UNKNOWN_PROTOCOL = "unknown"

        /**
         * The protocol of an answer from what `HttpURLConnection` gives: Android's (its OkHttp) names the one ALPN chose
         * in `X-Android-Selected-Protocol`; otherwise the status line says it (`HTTP/1.1 206 Partial Content`).
         */
        fun protocolOf(selected: String?, statusLine: String?): String {
            val s = selected?.trim()?.lowercase()
            if (!s.isNullOrEmpty()) return when (s) {
                "h2", "http/2", "http/2.0" -> "h2"
                "h3", "http/3" -> "h3"
                else -> s
            }
            val v = statusLine?.trim()?.substringBefore(' ')?.uppercase() ?: return UNKNOWN_PROTOCOL
            return when {
                v == "HTTP/1.1" -> "http/1.1"
                v == "HTTP/1.0" -> "http/1.0"
                v.startsWith("HTTP/2") -> "h2"
                v.startsWith("HTTP/3") -> "h3"
                else -> UNKNOWN_PROTOCOL
            }
        }
    }
}

/**
 * Headers added to every model request. The Client's is [ModelAuth] (the key and the install's token, SPEC 15.4); null
 * means none (the device speed check app, which serves a folder of its own).
 */
internal fun interface HeaderProvider {
    fun headers(url: String): Map<String, String>
}

/**
 * The Client's side of a model request (SPEC 15.3, 15.4), made in one place
 * ([ai.quranlab.tajweedformer.cloud.ModelRequestHeaders]): the headers, the token's renewal, and what an answer that is
 * not the file means.
 */
internal interface ModelAuth : HeaderProvider {
    /** Whether the answer asks for a new token (401 `invalid_token` without a stop reason): renewed once, repeated once. */
    fun renewal(status: Int, body: ByteArray): Boolean

    /** The next [headers] carries a new token. */
    fun renew()

    /**
     * The error a request fails with for this answer, or null: a plain HTTP failure. It only reads the answer:
     * nothing is remembered and nothing is removed by it.
     */
    fun refused(status: Int, body: ByteArray): TajweedError?

    /**
     * What the answer does on the device when [refused] gave an error for it: a stop is remembered and the model's
     * files are removed. Called once, after [refused] and before the request fails with that error, on the thread of
     * the request: when it returns, the work is done.
     */
    fun refuse(status: Int, body: ByteArray)

    /** The CDN served a model request. */
    fun served()
}

/** The most of an error answer's body that is read. */
private const val MAX_ERROR_BODY = 64 * 1024

private fun readSome(input: InputStream, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < max) {
        val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/**
 * One request for a model's file ([path] inside the build's folder, at [url]): the provider's headers and [extra]. An
 * answer whose status is in [ok] is returned (the caller closes it). Otherwise, with a [ModelAuth]: a 401
 * `invalid_token` renews the token once and repeats the request once; a refusal is the provider's error; anything else
 * is `download_failed` with the status. No connection is `download_failed` with the IOException as its cause; a
 * server failure (5xx) that carries no stop reason is `download_failed` with [ServerFailed] as its cause; a 2xx that
 * is not in [ok] is `download_failed` with [WrongAnswer] as its cause. Those three are what a download asks for again
 * ([RetryPlan]); no other answer ever is.
 */
internal fun modelRequest(transport: HttpTransport, url: String, path: String, extra: Map<String, String>, headers: HeaderProvider?, ok: Set<Int>,
                          cancel: Cancellation? = null, tap: ai.quranlab.tajweedformer.cloud.HostTap? = null, hedge: HedgeTo? = null): HttpResponse {
    val auth = headers as? ModelAuth
    var renewed = false
    var curUrl = url
    var curTap = tap
    var hedgeTo = hedge
    while (true) {
        val h = HashMap<String, String>()
        headers?.headers(curUrl)?.let { h.putAll(it) }
        h.putAll(extra)
        // 28.11 item 2: a path this host holds (a 429, or a 503 with Retry-After, not ended yet) is not asked there: a
        // 503 is unreachable at once (the next host), a 429 is that answer again, without a request
        val held = curTap?.held()
        if (held != null && held.status != 429) {
            throw RecognizerException.DownloadFailed(path, "HTTP ${held.status} (held by its Retry-After)", HeldOnHost(held.status))
                .at(fileStage(path), "http", held.status)
        }
        // 34.6: each request sent is one of its host's, timed from sent to status (a request asked again with a new token is one more)
        var sentAt = System.nanoTime()
        val r = if (held != null) curTap!!.heldAnswer(held) else try {
            val to = hedgeTo
            // 34.4 (SDK 4.0.5): no status within HEDGE_S, and the same request goes to the next host too
            if (to == null) permitted { transport.get(curUrl, h, cancel) } else Hedge.get(transport, curUrl, h, cancel, curTap, to, ok).let { (resp, by, at) ->
                if (by != null) {
                    // another host's answer decided: the rest of this request is that host's
                    curUrl = by.url
                    curTap = by.tap
                    sentAt = at
                    by.won()
                }
                hedgeTo = null
                resp
            }
        } catch (x: IOException) {
            // 34.9.1: a request without a status, by its class; one the call ended is in none
            if (x !is NetworkNotPermitted) curTap?.noAnswer(x, cancelled = cancel?.isCancelled == true)
            throw RecognizerException.DownloadFailed(path, "network: ${x.message}", x)
                .at(fileStage(path), ai.quranlab.tajweedformer.cloud.ErrorRules.noAnswerReason(x))
        }
        val statusAt = System.nanoTime()
        if (held == null) curTap?.answered(statusAt - sentAt, r.protocol)
        if (r.code in ok) {
            auth?.served()
            // 34.6: the body's bytes and rate, counted for the host when the answer is closed
            return curTap?.metered(r, statusAt) ?: r
        }
        val body = try { readSome(r.body, MAX_ERROR_BODY) } catch (_: IOException) { ByteArray(0) } finally { r.close() }
        // 34.9.1: the request ended with this status (a held path sent nothing, so it counts nothing)
        if (held == null) curTap?.fail(ai.quranlab.tajweedformer.cloud.FailClass.ofStatus(r.code) ?: "bad_body")
        // 28.11 items 2 and 3: a 429, or a 503 with Retry-After, holds this path on this host until it ends, kept across
        // restarts
        if (held == null) curTap?.hold(r.code, r.headers, body)
        // a success that is not the answer asked for (a 204, say): a failed attempt ([AnswerRule])
        if (r.code in 200..299) throw AnswerRule.failed(path, "HTTP ${r.code}", r.code)
        // a redirect is never followed, and it is a failed request whatever its body says (SPEC 15.4): no renewal and
        // no refusal is read from it, so nothing is remembered and nothing is removed; asked once of this host (28.3:
        // unreachable, another model host may be asked)
        if (r.code in 300..399) throw RecognizerException.DownloadFailed(path, "HTTP ${r.code}", NotTheHost(r.code)).at(fileStage(path), "redirect", r.code)
        // 28.3: a 4xx that is not the server's own (no JSON `error` string: a proxy, a firewall, a captive portal) is no
        // answer of the model host, whatever its status; never a refusal and never a renewal. Not a 429: a slow down
        val o = try { Json.parse(String(body, Charsets.UTF_8)) as? Map<*, *> } catch (_: Exception) { null }
        val error = o?.get("error") as? String
        if (r.code in 400..499 && r.code != 429 && error == null) {
            throw RecognizerException.DownloadFailed(path, "HTTP ${r.code}", NotTheHost(r.code)).at(fileStage(path), "http", r.code)
        }
        if (auth != null && !renewed && auth.renewal(r.code, body)) {
            auth.renew()
            renewed = true
            continue
        }
        // a server failure is asked for again by the retry rule, whatever its body says (a stop is read only from a 401
        // or a 403, SPEC 15.3), unless it says that the network the request came from is not served (503
        // `network_blocked`: asked once, SPEC 16.2)
        if (r.code >= 500 && !networkBlocked(r.code, body)) {
            throw RecognizerException.DownloadFailed(path, "HTTP ${r.code}", ServerFailed(r.code)).at(fileStage(path), "http", r.code)
        }
        // contract 24.3: the answer's error (and reason) name it in an error report
        val reason = o?.get("reason") as? String
        val why = ai.quranlab.tajweedformer.cloud.ErrorRules.reasonOf(r.code, error, reason)
        // a refusal: read first (a download in ranges records it as the call's error at once), then its work on the device
        auth?.refused(r.code, body)?.let { refusal ->
            auth?.refuse(r.code, body)
            throw refusal.at(fileStage(path), if (r.code == 401 || r.code == 403) "refused" else why, r.code, reason ?: error)
        }
        // 503 network_blocked: this host does not serve the network the request came from (asked once of it, SPEC 16.2);
        // another model host may (28.3: any 5xx is unreachable)
        val cause = if (r.code >= 500) NotTheHost(r.code) else null
        throw RecognizerException.DownloadFailed(path, "HTTP ${r.code}", cause).at(fileStage(path), why, r.code, error)
    }
}

/**
 * Contract 34.4 (SDK 4.0.5): where a model request's second request goes, the next host of the order: its URL, its
 * counts, and what the request's owner does when that host's answer decided ([won]: the rest of the file is that
 * host's) or when every request was unreachable ([bothFailed]: the order goes on after the last host asked). [next]:
 * the host after it, for 28.12's further starts (null: none).
 */
internal class HedgeTo(val url: String, val tap: ai.quranlab.tajweedformer.cloud.HostTap?, val won: () -> Unit = {}, val bothFailed: () -> Unit = {},
                       val next: () -> HedgeTo? = { null }) {
    /** The same chain, with [also] run when any of its hosts decided. */
    fun alsoOnWon(also: () -> Unit): HedgeTo = HedgeTo(url, tap, { also(); won() }, bothFailed, { next()?.alsoOnWon(also) })
}

/**
 * Contract 34.4 (SDK 4.0.5): a model request (the manifest, a file, a 16.2 resume; never a range of section 35, never
 * the `api` role) that has had no status [ms] after it was sent is also sent, unchanged but without `If-Range` (28.4),
 * to the next host of the order, while the first goes on. Contract 28.12 (SDK 4.0.5): after it, while no request has a
 * status, the next host of the order is sent the request too each [ai.quranlab.tajweedformer.cloud.SlowConnect.hedgeMs]
 * since the last start, and at once when a request ends unreachable (at most one per host, none after the budget); no
 * request is cut for a slow connect before the budget. The first status that arrives decides, read by 28.3 item 3:
 * taken, a refusal or a slow down end the request (the others are cancelled at once, and what they brought is
 * discarded); unreachable ends that request only, and the others decide in turn. Every request counts as one of its
 * host's (34.6), the first's as `hedged`.
 */
internal object Hedge {
    /** `HEDGE_S`: 1.5 s. A test build may set it; a released build may not. */
    @Volatile @JvmField var ms: Long = 1_500

    private class Leg(val url: String, val headers: Map<String, String>, parent: Cancellation?, val to: HedgeTo?) {
        val cancel = Cancellation()
        val link: AutoCloseable? = parent?.whenCancelled { cancel.cancel() }
        @Volatile var response: HttpResponse? = null
        @Volatile var error: IOException? = null
        @Volatile var statusAt = 0L
        val sentAt = System.nanoTime()
        @Volatile var ends = false
        @Volatile var counted = false
        @Volatile var over = false
    }

    /**
     * The request to [url] (the first host) with [h], after [ms] without a status the same to [to], and then to the hosts
     * after it as 28.12 says. Returns the answer that decided (its body buffered when it is not in [ok]), the host that
     * gave it when it is not the first ([HedgeTo], whose [HedgeTo.won] the caller runs), and when that request was sent;
     * throws the first request's failure when every request was unreachable without a status.
     */
    fun get(transport: HttpTransport, url: String, h: Map<String, String>, cancel: Cancellation?, tap: ai.quranlab.tajweedformer.cloud.HostTap?,
            to: HedgeTo, ok: Set<Int>): Triple<HttpResponse, HedgeTo?, Long> {
        val done = java.util.concurrent.LinkedBlockingQueue<Leg>()
        val t0 = System.nanoTime()
        // the request's own budget: 28.12's, or less where its caller holds a shorter one (item 13's no-progress budget)
        val total = minOf(ai.quranlab.tajweedformer.cloud.SlowConnect.budgetMs,
            ai.quranlab.tajweedformer.cloud.ConnectBound.current()?.toLong() ?: Long.MAX_VALUE)
        fun launch(leg: Leg) {
            // 28.12 item 6: every request of the file connects within what is left of the request's budget (never less
            // than HEDGE_S after its own start), not a whole budget of its own
            val left = maxOf(total - (System.nanoTime() - t0) / 1_000_000,
                ai.quranlab.tajweedformer.cloud.SlowConnect.hedgeMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            Thread({
                try {
                    val r = ai.quranlab.tajweedformer.cloud.ConnectBound.with(left) { permitted { transport.get(leg.url, leg.headers, leg.cancel) } }
                    leg.statusAt = System.nanoTime()
                    leg.response = buffered(r, ok)
                    leg.ends = ends(leg.response!!, ok)
                } catch (x: IOException) {
                    leg.error = x
                } catch (x: RuntimeException) {
                    leg.error = IOException(x.message, x)
                } finally {
                    try { leg.link?.close() } catch (_: Exception) {}
                    done.put(leg)
                }
            }, "tajweedformer-hedge").apply { isDaemon = true }.start()
        }
        val first = Leg(url, h, cancel, null)
        launch(first)
        val early = done.poll(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
        // no second request: the first answered in time, the call was cancelled, or the next host holds the path
        if (early != null || cancel?.isCancelled == true || to.tap?.held() != null) {
            val leg = early ?: done.take()
            leg.error?.let { throw it }
            return Triple(leg.response!!, null, leg.sentAt)
        }
        quiet { tap?.hedged() }
        val noIfRange = h.filterKeys { !it.equals("If-Range", ignoreCase = true) }
        val legs = arrayListOf(first)
        var lastStart = System.nanoTime()
        var nextTo: HedgeTo? = to
        fun start() {
            val t = nextTo ?: return
            // the host after it, past any that holds this path (28.11 item 2: not asked there)
            var n = t.next()
            while (n != null && n.tap?.held() != null) n = n.next()
            nextTo = n
            val leg = Leg(t.url, noIfRange, cancel, t)
            legs += leg
            lastStart = System.nanoTime()
            launch(leg)
        }
        // 28.12 item 6: every host of the order is started (one past the budget has HEDGE_S of its own, [launch])
        start()
        while (true) {
            val pending = legs.count { !it.over }
            val canStart = nextTo != null && cancel?.isCancelled != true
            val waitMs = if (canStart) ai.quranlab.tajweedformer.cloud.SlowConnect.hedgeMs - (System.nanoTime() - lastStart) / 1_000_000 else null
            val leg = when {
                pending == 0 -> null
                waitMs == null -> done.take()
                waitMs <= 0 -> done.poll()
                else -> done.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            if (leg == null) {
                if (pending == 0 && !canStart) break
                // 28.12: no status yet (or nothing left in flight), and the next host is asked too
                start()
                continue
            }
            leg.over = true
            if (leg.ends) {
                // this status decides: the others are cancelled, and anything they brought is discarded
                for (o in legs) if (o !== leg && !o.over) {
                    o.cancel.cancel()
                    quiet { (if (o === first) tap else o.to?.tap)?.noAnswer() }
                }
                discardLater(legs.count { !it.over && it !== leg }, done)
                // the requests that ended unreachable before it are their hosts' (the first's is its caller's)
                for (o in legs) if (o !== first && o !== leg && o.over) noteUnreachable(o, o.to?.tap)
                if (leg !== first && first.over) noteUnreachable(first, tap)
                return Triple(leg.response!!, leg.to, leg.sentAt)
            }
            // that request is over (unreachable): the others decide in turn, and the next host is asked at once
            if (leg !== first) noteUnreachable(leg, leg.to?.tap)
            if (nextTo != null && cancel?.isCancelled != true) start()
        }
        // every request unreachable: the first's answer is the request's, and the order goes on after the last host asked
        quiet { legs.last().to?.bothFailed?.invoke() }
        first.error?.let { throw it }
        return Triple(first.response!!, null, first.sentAt)
    }

    /** A request after the first ended unreachable: one request of its host, with its status when it had one, unreachable. */
    private fun noteUnreachable(leg: Leg, tap: ai.quranlab.tajweedformer.cloud.HostTap?) {
        if (leg.counted || tap == null) return
        leg.counted = true
        val r = leg.response
        if (r == null) quiet { tap.noAnswer(leg.error, cancelled = false) } else {
            quiet { tap.answered(leg.statusAt - leg.sentAt, r.protocol) }
            quiet { tap.fail(ai.quranlab.tajweedformer.cloud.FailClass.ofStatus(r.code) ?: "bad_body") }
            try { r.close() } catch (_: Exception) {}
        }
        quiet { tap.unreachable() }
    }

    /** The losers: when each ends, its answer is closed unread. */
    private fun discardLater(n: Int, done: java.util.concurrent.LinkedBlockingQueue<Leg>) {
        if (n <= 0) return
        Thread({
            try {
                repeat(n) {
                    val l = done.take()
                    try { l.response?.close() } catch (_: Exception) {}
                }
            } catch (_: InterruptedException) {
            }
        }, "tajweedformer-hedge-end").apply { isDaemon = true }.start()
    }

    /** Whether an answer ends the request (28.3 item 3): taken (a status in [ok]), a slow down (429), or a refusal (a
     *  4xx with the host's JSON `error`). Anything else is unreachable. */
    private fun ends(r: HttpResponse, ok: Set<Int>): Boolean = when {
        r.code in ok || r.code == 429 -> true
        r.code in 400..499 -> {
            val body = (r.body as? java.io.ByteArrayInputStream)?.let { b -> b.mark(0); val x = b.readBytes(); b.reset(); x } ?: ByteArray(0)
            val o = try { Json.parse(String(body, Charsets.UTF_8)) as? Map<*, *> } catch (_: Exception) { null }
            o?.get("error") is String
        }
        else -> false
    }

    /** An answer not in [ok] is read whole (it is small: an error), so it can be judged and read again. */
    private fun buffered(r: HttpResponse, ok: Set<Int>): HttpResponse {
        if (r.code in ok) return r
        val body = try { readSome(r.body, MAX_ERROR_BODY) } catch (_: IOException) { ByteArray(0) } finally { r.close() }
        return HttpResponse(r.code, r.headers, java.io.ByteArrayInputStream(body), r.protocol)
    }

    private inline fun quiet(f: () -> Unit) = try { f() } catch (_: Exception) {}
}

/**
 * The cause of a download's failure as an error report names it: a write that failed for space
 * (`quota`) or on the store (`storage`), the request ended by the call (`aborted`), a wait that ran out (`timeout`), or
 * the network. Read and write share their failures' type (an IOException); the system's error tells them apart.
 */
internal fun RecognizerException.DownloadFailed.tagged(path: String, why: String, cause: Throwable?): RecognizerException.DownloadFailed {
    val rules = ai.quranlab.tajweedformer.cloud.ErrorRules
    return when {
        why == "cancelled" -> at(fileStage(path), "aborted")
        cause != null && rules.noSpace(cause) -> at(fileStage(path), "quota", errorCode = rules.errnoCode(cause))
        cause is StoreWriteFailed || why.startsWith("cannot write") || why.startsWith("cannot keep") ->
            at(fileStage(path), "storage", errorCode = cause?.let { rules.errnoCode(it) })
        cause is IOException -> at(fileStage(path), rules.noAnswerReason(cause))
        else -> this
    }
}

/** A write of a downloaded file on the device that failed (an IOException as the network's are, told apart by its type). */
internal class StoreWriteFailed(cause: IOException) : IOException(cause.message, cause)

/** The stage of a model request in an error report: the manifest's, or a file's download. */
internal fun fileStage(path: String): String =
    if (path == ModelManifest.FILE_NAME || path.endsWith("/" + ModelManifest.FILE_NAME)) "manifest" else "download"

/**
 * Which answer to a model request is the file (SDK 3.1.3, the same in every Quran Lab SDK). A 2xx is accepted only as
 *
 * - a 200 with the manifest's length: a Content-Length, when the answer has one, equals the file's size (a body that
 *   runs past that size is cut off by the reader, and the attempt failed), or
 * - a 206 whose Content-Range starts at the byte asked for, ends at the last byte asked for, and names the manifest's
 *   size as the total (never `*`); its Content-Length, when it has one, is the range's length.
 *
 * Anything else (a 204, another 2xx, a 200 of another length or with an error body, an empty 206, a 206 of another
 * start, end or total) is a FAILED ATTEMPT: it counts against the file's five resumes like a connection that ended
 * ([RetryPlan]: the pauses apply, and an attempt that brings no byte counts as any other, so nothing loops), and it
 * never shrinks what the device holds: the part, the complete ranges, their map and the validator are as they were
 * before the attempt. Each check returns what is wrong with the answer, or null when it is the file.
 */
internal object AnswerRule {
    /** The failure of an attempt whose answer was not the file: `download_failed`, with [WrongAnswer] as its cause. */
    fun failed(path: String, what: String, status: Int? = null): RecognizerException.DownloadFailed =
        RecognizerException.DownloadFailed(path, "the server's answer is not the file ($what); nothing on the device was changed", WrongAnswer(what))
            .at(fileStage(path), "invalid_answer", status)

    private val CONTENT_RANGE = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+)$")

    private fun length(r: HttpResponse): Pair<Boolean, Long?> {
        val h = r.header("content-length")?.trim() ?: return false to null
        return true to h.toLongOrNull()
    }

    /** A 200 for a file of [size] bytes. */
    fun whole(r: HttpResponse, size: Long): String? {
        val (given, n) = length(r)
        return if (given && n != size) "a 200 with Content-Length ${r.header("content-length")} for a file of $size bytes" else null
    }

    /** A 206 for the bytes [from] to [to] of a file of [size] bytes. */
    fun range(r: HttpResponse, from: Long, to: Long, size: Long): String? {
        val cr = r.header("content-range")?.trim()
        val m = cr?.let { CONTENT_RANGE.find(it) } ?: return "a 206 with Content-Range $cr for bytes $from-$to of $size"
        val a = m.groupValues[1].toLongOrNull()
        val b = m.groupValues[2].toLongOrNull()
        val total = m.groupValues[3].toLongOrNull()
        if (a != from || b != to || total != size) return "a 206 with Content-Range $cr for bytes $from-$to of $size"
        val (given, n) = length(r)
        if (given && n != to - from + 1) return "a 206 with Content-Length ${r.header("content-length")} for the ${to - from + 1} bytes $from-$to"
        return null
    }

    /** The answer's validator for If-Range: its strong ETag, or null (a weak ETag cannot be one, RFC 9110 13.1.5). */
    fun validator(r: HttpResponse): String? = r.header("etag")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
}

/** Whether an answer is the CDN's 503 `network_blocked` (SPEC 15.3): try later, never again in the call. */
private fun networkBlocked(status: Int, body: ByteArray): Boolean {
    if (status != 503) return false
    val o = try { Json.parse(String(body, Charsets.UTF_8)) as? Map<*, *> } catch (_: Exception) { null }
    return o?.get("error") == "network_blocked"
}

/** The cause of a `download_failed` whose answer said success and was not the file ([AnswerRule]): a failed attempt,
 *  asked for again by the retry rule while the file has resumes left. */
internal class WrongAnswer(what: String) : RuntimeException(what) {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The cause of a `download_failed` whose answer was not the model host's own: a redirect, a
 * 4xx without a JSON `error` string, a 503 `network_blocked`. That host was unreachable: asked once of it (SPEC 16.2), and
 * a resume goes to another model host when the build has one ([RetryPlan.resumable]).
 */
internal open class NotTheHost(val status: Int) : RuntimeException("HTTP $status") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Contract 28.11 item 2 (SDK 4.0.2): the path is held on this host by a `503` with `Retry-After` it answered (in this
 * process or an earlier one), so it was not asked there: unreachable at once (the next host is asked, 28.3), no
 * request of the host's (34.6 counts nothing for it), and no `failover` report (28.7: only a host that was asked).
 */
internal class HeldOnHost(status: Int) : NotTheHost(status)

/** The cause of a `download_failed` whose answer was a server failure (5xx) without a stop reason: asked for again by the
 *  retry rule, and not a missing connection. */
internal class ServerFailed(val status: Int) : RuntimeException("HTTP $status") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The retry rule of a model download (SDK 3.1.3, the same in every Quran Lab SDK).
 *
 * - **A stall ends a request.** No byte for [STALL_MS] (30 s) and the request is ended: the transport's read timeout,
 *   which is a limit on the wait for the next byte and not on the whole request, so a slow link that keeps delivering is
 *   never cut.
 * - **The download resumes inside the call**, at most [pausesMs]`.size` (five) times per file, after pauses of 1, 2, 4,
 *   8 and 16 s that end at once when the call is cancelled. It goes on from the bytes the device holds, with the
 *   validator (If-Range with Range). What is asked for again: a request that got no answer, a connection that ended, a
 *   stall, a server failure (5xx), and an answer that says success and is not the file ([AnswerRule]). The count is
 *   the file's in this call and bytes that arrive in between do not reset it: a link that fails six times within one
 *   file ends the call, with the part kept for the next. An attempt that brings no byte counts like any other.
 * - **Asked once and never again in the call:** a refusal with a stop reason (SPEC 15.3), any 401, 403 or 429 beyond
 *   the one renewal of the token on 401 `invalid_token` (SPEC 15.4), a 503 `network_blocked`, a redirect, and any
 *   other status. The manifest is asked once: the rule is for the files it lists.
 *
 * The rule is SPEC section 16. What Android does in its own way: the limit on connecting is 5 s
 *, resolving a name has no limit of the SDK's own, and every request has a connection of its
 * own over HTTP/1.1 ([UrlConnectionTransport]).
 */
internal class RetryPlan(val pausesMs: LongArray) {
    companion object {
        /** No byte for this long ends a model request. */
        const val STALL_MS = 30_000

        /** Five resumes per file and call, after 1, 2, 4, 8 and 16 s. */
        @JvmField val DEFAULT = RetryPlan(longArrayOf(1_000, 2_000, 4_000, 8_000, 16_000))

        /** No resume inside the call (3.1.2 and earlier: the next call resumes). */
        @JvmField val NONE = RetryPlan(LongArray(0))

        /** Whether a failed model request is one the rule asks for again: no answer, a connection that ended, a stall
         *  (all three an IOException of the transport), a server failure, or a success that was not the file
         *  ([AnswerRule]). Not the system's refusal of the network. */
        fun resumable(x: Throwable, otherHosts: Boolean = false): Boolean = x is RecognizerException.DownloadFailed && x.cause40?.reason !in STORE &&
            ((x.cause is IOException && x.cause !is NetworkNotPermitted) || x.cause is ServerFailed || x.cause is WrongAnswer ||
                // 28.3: an answer that is not the model host's own, asked again only of another host
                (otherHosts && x.cause is NotTheHost))

        /** The reasons of a write that failed on the device: never asked for again. */
        private val STORE = setOf("storage", "quota")
    }
}

/**
 * The resumes of one file in one call ([RetryPlan]). A file in ranges has several requests at once, and one failure of
 * the link ends all of them together: every request notes the [generation] it started in, and the first of them to
 * fail starts the next resume (one of the five, with its pause); the others of the same generation join that resume
 * without counting again.
 */
internal class Resumes(private val plan: RetryPlan,
                       /** The clock (ns) and the wait of a pause; a test's fake one replays `endpoints_40.json` `no_progress`. */
                       private val clock: () -> Long = System::nanoTime,
                       private val sleep: (Long) -> Unit = { Thread.sleep(it) }) {
    private var count = 0
    private var until = 0L

    /** The resumes so far; a request notes it when it starts. */
    val generation: Int get() = synchronized(this) { count }

    /** Contract 28.12 item 13 (SDK 4.0.5): the file's no-progress clock, from the call's first request of the file,
     *  started again at every byte of the file written ([progressed]). */
    @Volatile private var lastProgress = clock()

    /** A byte of the file was written (any request of it). */
    fun progressed() {
        lastProgress = clock()
    }

    private fun sinceProgressMs(): Long = (clock() - lastProgress) / 1_000_000

    /** 28.12 item 13: what a request's connect may take at most now, what is left of the no-progress budget (at least
     *  1 ms; 28.12's own budget bounds it too). */
    fun connectLeftMs(): Long = maxOf(1, ai.quranlab.tajweedformer.cloud.SlowConnect.noProgressMs - sinceProgressMs())

    /**
     * A request that started in generation [g] failed in a way the rule asks again. Returns false when the file's
     * resumes are used up (the failure is the call's); else waits out the pause and returns true. [check] is called
     * during the pause (every 50 ms at most) and throws when the call was cancelled or the download ended elsewhere.
     */
    fun again(g: Int, check: () -> Unit): Boolean {
        val wait: Long
        synchronized(this) {
            if (count == g) {
                if (count >= plan.pausesMs.size) return false
                // 28.12 item 13: a resume whose pause would end at or past the no-progress budget is not made
                if (sinceProgressMs() + plan.pausesMs[count] >= ai.quranlab.tajweedformer.cloud.SlowConnect.noProgressMs) return false
                until = clock() + plan.pausesMs[count] * 1_000_000
                count++
            }
            wait = until
        }
        while (true) {
            check()
            val left = (wait - clock()) / 1_000_000
            if (left <= 0) return true
            sleep(minOf(50, left))
        }
    }
}

/**
 * The network as the platform reports it, for `diagnose()` only. Android: [ai.quranlab.tajweedformer.android.AndroidNetwork].
 *
 * SDK 4.0.2 (section 33): nothing waits for Wi-Fi. No request and no background job is held for the kind of network
 * (metered or not) or for the system's data saver; every download and upload goes on whatever network the device has.
 * The one thing read before a request is whether there is a network at all (`none`): an optional fetch the SDK makes
 * on its own (the reference data, the recited index, an accelerator program) is then left for the next open, as a
 * background job waits for a connection; a call that needs a request still makes it and fails as 24.4 says.
 */
internal fun interface NetworkPolicy {
    /**
     * The connection as `diagnose()` reports it: `unmetered` (Wi-Fi, Ethernet), `metered` (cellular, or marked
     * metered or data saver by the system), `none` (no network), or `unknown` where the platform cannot tell. It
     * gates nothing but `none` (above).
     */
    fun connection(): String

    /**
     * SDK 4.0.5: the connection's type, `wifi`, `cellular`, `wired` or `other` (no network name):
     * what the split's memory and P are kept per. `other` where the platform cannot tell.
     */
    fun type(): String = "other"

    /**
     * SDK 4.0.5: calls [onUsable] each time the platform's network turns usable after
     * it was not (any network that reaches the internet: section 33, nothing waits for Wi-Fi). Returns what stops it.
     * A platform that cannot tell calls nothing.
     */
    fun watch(onUsable: () -> Unit): () -> Unit = {}

    companion object {
        /** A platform that cannot tell what its network is (the desktop JVM). */
        @JvmField val UNKNOWN: NetworkPolicy = NetworkPolicy { "unknown" }
    }
}

/** `HttpURLConnection`, never following a redirect (a model request never leaves the host it was made to, SPEC 15.4),
 *  never through a response cache an app may have installed (`HttpResponseCache`: no byte of a model may be kept in a
 *  second place, SPEC 15). A connection that is not made within the budget of contract 28.12, TCP and TLS, fails
 *  ([ai.quranlab.tajweedformer.cloud.connectWithin]; to 4.0.4, 5 s); a manifest races its hosts' connects
 *  ([attempt]), and a file has 34.4's second request beside it; [readTimeoutMs] is the stall limit of the
 *  retry rule ([RetryPlan.STALL_MS]): the socket's wait for the next bytes, of the answer's head and of its body, so
 *  no byte for 30 s ends the request (`SocketTimeoutException`) and a slow link that keeps delivering is never cut.
 *  Each request at a time has its own connection. */
internal class UrlConnectionTransport @JvmOverloads constructor(
    /** The whole connect's bound of a request that is not raced. */
    private val connectTimeoutMs: Int = ai.quranlab.tajweedformer.cloud.SlowConnect.budgetMs.toInt(),
    private val readTimeoutMs: Int = RetryPlan.STALL_MS,
    /** 28.12: whether a request's connects may be raced across the `models` hosts ([attempt]); false: one at a time. */
    val hedged: Boolean = true,
) : HttpTransport {
    override fun get(url: String, headers: Map<String, String>): HttpResponse = get(url, headers, null)

    /** The whole connect's bound of this thread's request: its caller's own (section 35's ranges), else the budget. */
    private fun bound(): Int = minOf(ai.quranlab.tajweedformer.cloud.ConnectBound.current() ?: Int.MAX_VALUE, connectTimeoutMs)

    /** 28.12: the connection of a GET of [url] with [headers], opened and not connected, to be raced across the hosts
     *  ([ai.quranlab.tajweedformer.cloud.Endpoints.request]); null when this transport is not raced. */
    fun attempt(url: String, headers: Map<String, String>): ai.quranlab.tajweedformer.cloud.Preconnected? =
        if (!hedged) null else ai.quranlab.tajweedformer.cloud.Preconnected.of(url, "GET", headers, open(url, headers))

    private fun open(url: String, headers: Map<String, String>): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        // 28.12 item 7: the platform's bound per address; the whole connect has the budget
        c.connectTimeout = minOf(ai.quranlab.tajweedformer.cloud.SlowConnect.ADDRESS_MS, bound())
        c.readTimeout = readTimeoutMs
        c.instanceFollowRedirects = false
        c.useCaches = false
        for ((k, v) in headers) c.setRequestProperty(k, v)
        return c
    }

    override fun get(url: String, headers: Map<String, String>, cancel: Cancellation?): HttpResponse {
        // 28.12: the connection a race made for this request, or the race's failure for its host
        val pre = ai.quranlab.tajweedformer.cloud.ConnectHandoff.take(url, "GET", headers)
        pre?.failure?.let { throw it }
        val c = pre?.conn ?: open(url, headers)
        // while the answer's head is waited for, a cancel closes the connection: the wait ends at once
        val h = HashMap<String, String>()
        try {
            val code = (cancel?.whenCancelled { try { c.disconnect() } catch (_: Exception) {} }).let { waiting ->
                try {
                    if (cancel?.isCancelled == true) throw IOException("the request was ended")
                    // 28.12: TCP and TLS within the budget (or already, by a race), then the answer's head within the
                    // read timeout
                    if (pre == null) c.connectWithin(bound())
                    c.responseCode
                } finally {
                    waiting?.close()
                }
            }
            for ((k, v) in c.headerFields) if (k != null && v != null && v.isNotEmpty()) h[k.lowercase()] = v.last()
            val body = if (code >= 400) (c.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0))) else c.inputStream
            val protocol = HttpResponse.protocolOf(h["x-android-selected-protocol"], c.getHeaderField(0))
            // disconnect() from another thread closes the socket, so a read that waits on it ends at once
            return HttpResponse(code, h, EndableBody(body), protocol, onAbort = { c.disconnect() }) { c.disconnect() }
        } catch (x: SecurityException) {
            // the system refuses the network: the caller's to name
            throw x
        } catch (x: RuntimeException) {
            throw ended(x)
        }
    }

    /**
     * The body of an answer whose connection may be ended from another thread (a cancel, the end of a download in
     * ranges): a read then fails with an IOException, also where the platform's stream fails with something else.
     */
    private class EndableBody(private val inner: InputStream) : InputStream() {
        override fun read(): Int = io { inner.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = io { inner.read(b, off, len) }
        override fun available(): Int = io { inner.available() }
        override fun close() = io { inner.close() }
        private inline fun <T> io(f: () -> T): T = try {
            f()
        } catch (x: RuntimeException) {
            throw ended(x)
        }
    }

    private companion object {
        /** An `HttpURLConnection` that is disconnected while another thread uses it can fail with an exception that is
         *  no IOException: to the SDK it is a connection that ended. */
        fun ended(x: RuntimeException): IOException = IOException("the connection was ended (${x.javaClass.simpleName})", x)
    }
}

/**
 * The SHA-256 of a file's part, made while its bytes are written (4.0.1), so that the check after the last byte reads
 * nothing again but what was not hashed yet (perf plan, row 5: on the Android emulator 2.1 s passed between the last
 * byte of the 53.65 MB weights and the file's acceptance, most of it this hash).
 *
 * The digest always covers the part's first [covered] bytes as they are on the device:
 * - one stream: each buffer is added as it is written ([add]); a resume first adds what the part already holds
 *   ([upTo]: the bytes an earlier call left are read once, then the stream goes on); a whole answer written into a new
 *   part starts over ([reset]); one written beside the part has its own digest, which takes over with the file
 *   ([adopt]);
 * - ranges: they arrive out of order, so the digest follows the complete ranges from the file's first byte ([follow]),
 *   reading them back from the part (forced to the storage, and still in the page cache) on one stream's thread at a
 *   time while the other streams go on.
 * Anything that removes or replaces the part calls [reset]. The size and SHA-256 compared with the manifest are those
 * of the part on the device ([finish]: what is not covered yet is read then), and the comparison decides as before.
 */
internal class PartHash(private val part: File) {
    private val lock = Any()
    private var md: MessageDigest = MessageDigest.getInstance("SHA-256")
    private var covered = 0L
    private val target = java.util.concurrent.atomic.AtomicLong(0)
    private val busy = AtomicBoolean(false)

    /** Bytes of the part, from its first, that the digest holds. */
    val bytes: Long get() = synchronized(lock) { covered }

    /** The part was removed or is replaced: nothing of it is in the digest. */
    fun reset() = synchronized(lock) {
        md.reset()
        covered = 0
        target.set(0)
    }

    /** Before bytes are appended at [n]: the digest holds exactly the part's first [n] bytes (what it lacks is read). */
    fun upTo(n: Long) = synchronized(lock) {
        if (covered > n) {
            md.reset()
            covered = 0
        }
        if (covered < n) read(covered, n)
    }

    /** [n] bytes of [buf] written at the end of what the digest holds. */
    fun add(buf: ByteArray, n: Int) = synchronized(lock) {
        md.update(buf, 0, n)
        covered += n
    }

    /** The part's bytes up to here are on the device, the ones the digest lacks for [readBehind] to read. */
    private var written = 0L
    @Volatile private var reader: Thread? = null
    @Volatile private var stopReader = false

    /**
     * SDK 4.0.5: a resume from byte [start]. The part's first [start] bytes (an earlier call's) are
     * read into the digest on a thread of their own while the body arrives, never before it: the copy hands each buffer it
     * wrote to [addAt], which takes it into the digest at once when the digest holds the part exactly up to it, and
     * otherwise leaves it on the device for the reader, which reads on from where the digest stands. Until 4.0.4 the kept
     * bytes were read whole after the answer's status and before its first body byte. [endBeside] ends the reader.
     */
    fun beside(start: Long) {
        synchronized(lock) {
            if (covered > start) {
                md.reset()
                covered = 0
            }
            written = start
            if (covered >= start) return
        }
        stopReader = false
        reader = Thread({ readBehind() }, "tajweedformer-hash").apply { isDaemon = true; start() }
    }

    /** The reader of [beside]: a piece at a time, the lock held only to take each piece into the digest. */
    private fun readBehind() {
        try {
            readerHold?.await(30, java.util.concurrent.TimeUnit.SECONDS)
            val buf = ByteArray(READ_PIECE)
            FileChannel.open(part.toPath(), StandardOpenOption.READ).use { ch ->
                while (!stopReader) {
                    val (from, to) = synchronized(lock) { covered to written }
                    if (from >= to) return
                    val k = ch.read(ByteBuffer.wrap(buf, 0, minOf(buf.size.toLong(), to - from).toInt()), from)
                    if (k <= 0) return
                    synchronized(lock) {
                        if (covered == from && !stopReader) {
                            md.update(buf, 0, k)
                            covered += k
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // not read now: [finish] reads what the digest lacks
        }
    }

    /** [n] bytes of [buf] from [off], written at byte [at] of the part by a resume's copy ([beside]). */
    fun addAt(at: Long, buf: ByteArray, off: Int, n: Int) = synchronized(lock) {
        if (covered == at) {
            md.update(buf, off, n)
            covered += n
        }
        if (at + n > written) written = at + n
    }

    /**
     * The copy of a [beside] resume ended: with [stop] (a cut, a cancel, a failure) the reader stops at its next piece,
     * else it reads what it has left of the kept bytes; either way it is gone when this returns, and [finish] reads
     * anything the digest still lacks.
     */
    fun endBeside(stop: Boolean) {
        val t = reader ?: return
        if (stop) stopReader = true
        try {
            t.join()
        } catch (_: InterruptedException) {
            stopReader = true
            Thread.currentThread().interrupt()
        }
        reader = null
    }

    internal companion object {
        /** The reader of [beside] takes pieces of this size. */
        const val READ_PIECE = 1 shl 20

        /** Tests: the reader of [beside] waits for this before its first piece. */
        @Volatile @JvmField var readerHold: java.util.concurrent.CountDownLatch? = null
    }

    /** A whole file written beside the part took its place: its digest ([other]) is the part's now. */
    fun adopt(other: PartHash) {
        val (d, n) = synchronized(other.lock) { (other.md.clone() as MessageDigest) to other.covered }
        synchronized(lock) {
            md = d
            covered = n
            target.set(n)
        }
    }

    /**
     * Ranges: the part's first [to] bytes are complete. One caller at a time reads them into the digest; a caller that
     * finds another one at it leaves the new end to it and returns at once.
     */
    fun follow(to: Long) {
        target.accumulateAndGet(to) { a, b -> maxOf(a, b) }
        while (busy.compareAndSet(false, true)) {
            try {
                synchronized(lock) {
                    val t = target.get()
                    if (covered < t) read(covered, t)
                }
            } catch (_: IOException) {
                // not read now: [finish] reads what the digest lacks, and its failure is the download's
                return
            } finally {
                busy.set(false)
            }
            if (synchronized(lock) { covered } >= target.get()) return
        }
    }

    /** The part's size and SHA-256 (lower case hex) as it is on the device: what was hashed, and the rest read now. */
    fun finish(): Pair<Long, String> = synchronized(lock) {
        val n = part.length()
        if (covered > n) {
            md.reset()
            covered = 0
        }
        if (covered < n) read(covered, n)
        val sha = ModelManifest.hex(md.digest())
        covered = 0
        target.set(0)
        n to sha
    }

    /** Bytes [from] to [to] of the part into the digest (the caller holds the lock). */
    private fun read(from: Long, to: Long) {
        FileChannel.open(part.toPath(), StandardOpenOption.READ).use { ch ->
            val buf = ByteBuffer.allocate(1 shl 16)
            var at = from
            while (at < to) {
                buf.clear()
                buf.limit(minOf(buf.capacity().toLong(), to - at).toInt())
                val k = ch.read(buf, at)
                if (k < 0) throw IOException("the part ended at byte $at, before byte $to")
                md.update(buf.array(), 0, k)
                at += k
                // the digest and the count move together: a read that fails leaves them agreeing
                covered = at
            }
        }
    }
}

/** Stops a download from another thread. */
internal class Cancellation {
    private val flag = AtomicBoolean(false)
    private val actions = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    val isCancelled: Boolean get() = flag.get()

    /**
     * Set before [cancel] when the call ended this file's download because another file of the same call failed
     * ([ModelStore]'s files at once, 4.0.1): that file did not fail on its own, so its end is not reported as a download
     * of its own ([SdkObserver.onDownloadFinished]); the call fails with the other file's error.
     */
    @Volatile var bySibling: Boolean = false

    fun cancel() {
        flag.set(true)
        for (a in actions) try { a() } catch (_: Exception) {}
    }

    /**
     * [action] runs when this is cancelled, on the cancelling thread (at once when it is cancelled already), until the
     * handle returned is closed: what ends a request that is waiting or reading right now.
     */
    fun whenCancelled(action: () -> Unit): AutoCloseable {
        actions.add(action)
        if (flag.get()) try { action() } catch (_: Exception) {}
        return AutoCloseable { actions.remove(action) }
    }
}

/**
 * How the stored bytes of a large file are fetched (SDK 3.1.3): a file of more than [threshold] bytes in ranges of
 * [rangeSize] bytes, with a map beside its part ([RangedFetch]) so that a cut connection or a restart continues from the
 * ranges that are complete. Up to [parallel] ranges at once where each request has a connection of its own
 * ([HttpTransport.separateConnections]), else one after another. A range whose connection dropped is asked for again
 * from where it stopped, by the retry rule of the file ([RetryPlan]).
 */
internal class RangePlan(val threshold: Long, val rangeSize: Long, val parallel: Int) {
    init {
        require(rangeSize > 0 && parallel >= 1)
    }

    companion object {
        /**
         * SDK 3.1.3 to 4.0.1: 8 MiB ranges, four at a time (a CPU install of the V4 model, about 55 MB, has one such
         * file, the 53.6 MB weights, in seven ranges). Not used for a new download since 4.0.2 (SPEC 16.7: one request
         * per file); the tests of the ranged path use it.
         */
        @JvmField val RANGED_401 = RangePlan(threshold = 8L shl 20, rangeSize = 8L shl 20, parallel = 4)

        /** Every file in one request (SDK 4.0.2, SPEC 16.7; 3.1.2 fetched them so too): the default. */
        @JvmField val SINGLE = RangePlan(threshold = Long.MAX_VALUE, rangeSize = 8L shl 20, parallel = 1)

        /** SDK 4.0.2 (SPEC 16.7): what a model file is fetched with: one GET for the whole file, a Range only to resume. */
        @JvmField val DEFAULT = SINGLE

        /**
         * SPEC 16.7 item 3: a part 4.0.1 (or 3.1.3 on) left in 8 MiB ranges, with its map, is completed in its own
         * ranges, one after another (only the ranges that are not complete are asked for, each with If-Range), never
         * thrown away. Nothing else is fetched in ranges.
         */
        @JvmField val COMPLETE_STORED = RangePlan(threshold = 0, rangeSize = 8L shl 20, parallel = 1)
    }
}

/** What a download of one file did on the network: bytes, the protocol of each answer, whether it went by ranges. */
internal class FetchStats(
    /** SDK 4.0.5: the download this file is one of; null: a file fetched alone. */
    private val tally: DownloadTally? = null,
) {
    /** Body bytes received in this call (also of answers that were not used). */
    val network = java.util.concurrent.atomic.AtomicLong()
    /** Bytes of the stored file that were on the device from an earlier call (0 once they were dropped: [restart]). */
    @Volatile var resumedFrom = 0L
    @Volatile var ranged = false
    /** The resumes the call made of the file beyond the first request. */
    @Volatile var retries = 0
    /** SDK 4.0.5: each time the file started over in this call, why ([Restart]). */
    val restarted = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Body bytes per protocol (`http/1.1`, `h2`, `h3`), with every protocol an answer came over. */
    private val byProtocol = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    fun answer(r: HttpResponse) {
        byProtocol.computeIfAbsent(r.protocol) { java.util.concurrent.atomic.AtomicLong() }
    }

    fun bytes(r: HttpResponse, n: Int) {
        network.addAndGet(n.toLong())
        byProtocol.computeIfAbsent(r.protocol) { java.util.concurrent.atomic.AtomicLong() }.addAndGet(n.toLong())
        if (n > 0) tally?.firstByte()
    }

    /** The kept bytes of the file were dropped and it starts from byte 0 ([why]: a [Restart] reason): they were not used. */
    fun restart(why: String) {
        restarted.add(why)
        resumedFrom = 0
    }

    fun protocols(): Map<String, Long> = byProtocol.entries.associate { it.key to it.value.get() }.toSortedMap()
}

/**
 * SDK 4.0.5: one download (one call's files, [FilesAtOnce]) as the continuity counts see it: the kept
 * bytes its files used ([FetchStats.resumedFrom], summed when each file's fetch ends, failed or not), the files that
 * started over and why, and for the start's resume the time to its first byte.
 */
internal class DownloadTally(private val carrier: DownloadCarrier) {
    private val kept = java.util.concurrent.atomic.AtomicLong()
    private val restarted = LinkedHashMap<String, Int>()
    private val firstByteAt = java.util.concurrent.atomic.AtomicLong(-1)

    /** A body byte of the download arrived (the time of the first one is kept). */
    fun firstByte() {
        if (firstByteAt.get() < 0) firstByteAt.compareAndSet(-1, System.nanoTime())
    }

    /** Files that started over before the download's requests (38.6: bytes a lease answer dropped), [n] of [why]. */
    fun restarted(why: String, n: Int) {
        if (n > 0) synchronized(restarted) { restarted[why] = (restarted[why] ?: 0) + n }
    }

    /** One file's fetch ended (done, failed, cancelled or ended by another file of the call). */
    fun file(s: FetchStats) {
        kept.addAndGet(maxOf(0L, s.resumedFrom))
        synchronized(restarted) { for (w in s.restarted) restarted[w] = (restarted[w] ?: 0) + 1 }
    }

    /** The download ended: what it counts, the files' roles from the largest ([role]). */
    fun end(revision: String, role: String): DownloadEnd {
        val k = kept.get()
        val at = firstByteAt.get()
        val went = carrier.went(k, at >= 0)
        val continued = if (went) carrier.by else null
        // 38.8: once per process, the start's resume only, and only when its `continued.start` is counted with it
        val since = carrier.since
        val ms = if (continued == DownloadCarrier.START && since != null && at >= 0 && RESUME_TIMED.compareAndSet(false, true)) {
            maxOf(0L, (at - since) / 1_000_000)
        } else null
        return DownloadEnd(revision, role, k, continued, went && carrier.handed, ms, synchronized(restarted) { LinkedHashMap(restarted) })
    }

    companion object {
        /** `resume_ms` was counted in this process (38.8: once per process that resumed at its start). */
        @JvmField val RESUME_TIMED = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}

/**
 * The progress of one file's stored bytes, reported in steps of [ModelDownloader.PROGRESS_STEP] and never lower than a
 * report before it: ranges arrive from several threads and out of order, and a download that starts over is reported
 * again only once it passes what was reported. Reports never overlap (one at a time).
 */
internal class FileProgress(private val e: ModelManifest.FileEntry, private val onProgress: ((DownloadProgress) -> Unit)?) {
    private val have = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var mark = -1L
    private var reported = -1L

    /** The bytes on the device when a download (or its new start) begins. */
    fun start(bytes: Long) {
        have.set(bytes)
        synchronized(this) { if (mark < 0) mark = bytes }
    }

    /** Contract 28.12 item 13: told of every byte written (the file's no-progress clock). */
    @Volatile var onBytes: (() -> Unit)? = null

    fun add(n: Long) {
        if (n > 0) onBytes?.invoke()
        val now = have.addAndGet(n)
        if (now - mark >= ModelDownloader.PROGRESS_STEP) report(now, false)
    }

    /** The last report of the file: its bytes on the device now. */
    fun end(bytes: Long) = report(bytes, true)

    @Synchronized
    private fun report(bytes: Long, last: Boolean) {
        if (!last && bytes - mark < ModelDownloader.PROGRESS_STEP) return
        if (bytes < reported || (bytes == reported && !last)) return
        reported = bytes
        mark = bytes
        val p = DownloadProgress(e.path, e.role, bytes, e.size)
        try { onProgress?.invoke(p) } catch (_: Exception) {}
        SdkEvents.emit { it.onDownloadProgress(p) }
    }
}

/**
 * Downloads manifest entries into a folder, resumably and verified (LAYOUT.md "Rules for every SDK"):
 *
 * 1. If the decoded (kept) file is already in place with its size and SHA-256, nothing is fetched.
 * 2. The stored bytes go to `<path>.part`. A file larger than the plan's threshold ([RangePlan]) is fetched in ranges
 *    ([RangedFetch], SDK 3.1.3), with `<path>.part.ranges` saying which are complete; a smaller one in one request, with
 *    HTTP Range from what is already there. The server's validator (its strong ETag) is kept in
 *    `<path>.part.v` and sent as If-Range, so a part of another version of the file is never continued or mixed (the
 *    server then answers 200 and the file starts over: the answer replaces the part, it is never appended to it).
 *    Which answer is the file ([AnswerRule]): a 200 with the manifest's length, or a 206 whose Content-Range is the
 *    range asked for, of a file of the manifest's size. Any other 2xx is a failed attempt, and a failed attempt never
 *    shrinks what the device holds: a 200 that replaces a part is written beside it (`<path>.part.new`) and takes its
 *    place only when it is whole.
 *    A request that the network cut (no answer, a connection that ended, no byte for 30 s) or that the server failed
 *    (5xx) is made again inside the call from what the device holds, at most five times per file ([RetryPlan]).
 * 3. The part's size and SHA-256 are checked against the entry (the SHA-256 made while the bytes were written, 4.0.1:
 *    [PartHash]; only what it does not hold yet is read after the last byte); a gzip entry is inflated
 *    (java.util.zip) to `<decoded>.tmp` and its size and SHA-256 checked against `decoded`; then the
 *    file is moved into place atomically and the part deleted. Any mismatch deletes the part, the
 *    validator, the map and the inflated file, and fails with [RecognizerException.DownloadFailed].
 *
 * One download per file at a time in the process (other callers for the same file wait and then find it in place);
 * different files can download in parallel. Requests ask for `Accept-Encoding: identity` so the transport never
 * re-encodes the bytes whose hash is checked.
 */
internal class ModelDownloader @JvmOverloads constructor(
    val root: File,
    /** The folder URL the manifest's paths are relative to, ending in `/`. */
    val baseUrl: String,
    private val transport: HttpTransport = UrlConnectionTransport(),
    /** Headers added to every request (the Client's: the key, the token, the refusal rules). */
    val headers: HeaderProvider? = null,
    /** How a large file is fetched. */
    val ranges: RangePlan = RangePlan.DEFAULT,
    /** How a download that the network cut goes on inside the call. */
    private val retry: RetryPlan = RetryPlan.DEFAULT,
    /** SDK 4.0.1: the model hosts [baseUrl]'s path is asked of; null: [baseUrl] only. */
    hosts: ModelHosts? = null,
) {
    private val stamps = VerifiedStamps(File(root, VerifiedStamps.FILE_NAME))
    private val hosts: ModelHosts = hosts ?: ModelHosts.of(baseUrl, null)

    init {
        require(baseUrl.endsWith("/")) { "baseUrl must end in /" }
    }

    /** The file the SDK keeps for [e]: a qle1 container (SDK 4.0) is kept as its CDN form under `cdn/` by its decoded
     *  path, where the Core reads it at install; every other file by its local path. */
    fun local(e: ModelManifest.FileEntry): File = File(root, prefix(e) + e.localPath)

    private fun prefix(e: ModelManifest.FileEntry): String = if (e.encoding == ModelManifest.Encoding.QLE1) CDN_DIR else ""

    /** Whether a download of [e] has begun and stopped: a part of it is kept (24.4's `partial`). */
    fun begun(e: ModelManifest.FileEntry): Boolean = File(root, prefix(e) + e.path + ".part").let { it.isFile && it.length() > 0 }

    /** Whether [e]'s kept file is in place with its size and SHA-256 (see [VerifiedStamps]). */
    fun isInPlace(e: ModelManifest.FileEntry): Boolean = stamps.verified(local(e), e.localSize, e.localSha256)

    /**
     * SDK 4.0.5: [e]'s kept bytes dropped, bytes a lease answer did not confirm: its part with all that is
     * kept beside it (validator, map, a whole file beside, a split's side files) and its kept file in place (the caller
     * names files the Core has not installed). The file is fetched from byte 0. Whether anything of it was kept.
     */
    fun drop(e: ModelManifest.FileEntry): Boolean {
        val part = File(root, prefix(e) + e.path + ".part")
        val kept = local(e)
        val had = (part.isFile && part.length() > 0) || kept.isFile
        RangedFetch.wipe(part, File(part.path + ".v"), File(root, prefix(e) + e.path + RangedFetch.MAP_SUFFIX))
        kept.delete()
        return had
    }

    /** A file the SDK made itself and checked (a program rebuilt from a delta): its size and SHA-256 are kept next to it
     *  (`<file>.target`), so it is known to be in place like a downloaded file. */
    fun recordBuilt(f: File, size: Long, sha256: String) {
        File(f.path + ".target").writeText("$size ${sha256.lowercase()}\n")
        stamps.record(f, size, sha256)
    }

    /** Whether a file [recordBuilt] recorded is still in place with those bytes. */
    fun isBuiltInPlace(f: File): Boolean {
        val t = File(f.path + ".target").takeIf { it.isFile }?.readText()?.trim()?.split(' ') ?: return false
        val size = t.getOrNull(0)?.toLongOrNull() ?: return false
        val sha = t.getOrNull(1) ?: return false
        return stamps.verified(f, size, sha)
    }

    /**
     * Makes sure [e] is in place, downloading what is missing. [onProgress] gets stored bytes so far.
     * Returns the result (also sent to [SdkObserver.onDownloadFinished]). Throws
     * [RecognizerException.DownloadFailed] (also when cancelled) after deleting anything unverified.
     */
    @JvmOverloads
    fun fetch(
        e: ModelManifest.FileEntry,
        cancel: Cancellation? = null,
        onProgress: ((DownloadProgress) -> Unit)? = null,
        revision: String = "",
        /** The headers and refusal rules of this file's requests: the downloader's own, or one file's of several at once
         *  ([ModelStore]). */
        auth: HeaderProvider? = headers,
        /** SDK 4.0.5: this is the download's split file, and what its decide is told; null: not split. */
        split: SplitPlan? = null,
        /** SDK 4.0.5 (35.3 item 5): where this file's bytes are reported as a lane of the download's split file. */
        lane: ((String, Int) -> Unit)? = null,
        /** SDK 4.0.5: the download this file is one of, told what the file kept and started over. */
        tally: DownloadTally? = null,
    ): DownloadResult {
        if (!ManifestVerifier.safePath(e.path) || !ManifestVerifier.safePath(e.localPath)) {
            throw RecognizerException.ManifestInvalid("bad path ${e.path}")
        }
        // one download per file in the process: two stores of one folder (a Client's, a worker's) never write one part
        val lock = LOCKS.computeIfAbsent(local(e).absolutePath) { Any() }
        synchronized(lock) {
            val t0 = System.nanoTime()
            if (isInPlace(e)) return DownloadResult(e.path, e.role, 0, e.size, 0, true, revision = revision)
            val stats = FetchStats(tally)
            // 28.4: the file's hosts, from the host that answered last
            val plan = hosts.plan()
            var settled = false
            // bytes an earlier call kept of the file
            val kept = File(root, prefix(e) + e.path + ".part").let { it.isFile && it.length() > 0 }
            val result = try {
                try {
                    try {
                        download(e, cancel, onProgress, t0, stats, plan, auth, split, lane) { settled = true }
                    } catch (x: RecognizerException.ChecksumMismatch) {
                        // SDK 4.0.5 (38.6 `hash`, vector relaunch `full_bad_hash`): the whole file was not the manifest's
                        // with bytes an earlier call kept in it; they were dropped (`restarted.hash`), and the file is
                        // fetched again from byte 0 at once, once. A file this call fetched whole and wrong fails.
                        if (!kept || cancel?.isCancelled == true) throw x
                        download(e, cancel, onProgress, t0, stats, plan, auth, split, lane) { settled = true }
                    }.copy(revision = revision).also {
                        plan.ended(stats.retries, "download", settle = !settled)
                        plan.fileDone()
                        // 34.9.7 item 2: a file that moved at least once, on the host of its last byte
                        if (plan.movedOnce) plan.lastBytes?.let { h -> plan.outcome(h, "moved") }
                        lastHost = plan.lastBytes ?: lastHost
                    }
                } catch (x: TajweedError) {
                    // ended because another file of the same call failed: that file's error is the call's, and this one is
                    // not a download that failed on its own
                    if (cancel?.bySibling == true && cancel.isCancelled) throw x
                    // 34.9.7 item 2: cancelled by the app, paused for want of a network, or failed by its last request's class
                    val inFlight = plan.host(stats.retries)
                    lastHost = inFlight
                    when {
                        cancel?.isCancelled == true -> plan.outcome(inFlight, "cancelled")
                        plan.offline() -> plan.outcome(inFlight, "paused")
                        else -> plan.outcome(inFlight, "failed", plan.lastClass ?: "no_answer")
                    }
                    val why = (x as? RecognizerException.DownloadFailed)?.reason ?: x.code
                    // contract 24.2: the resumes made inside the call; 24.8: the failure's telemetry name; 28.7: the role, and
                    // whether more than one host was asked
                    x.cause40?.let { c -> if (c.retries == null && stats.retries > 0) x.cause40 = c.copy(retries = stats.retries) }
                    x.cause40?.let { c -> if (c.hostRole == null && ai.quranlab.tajweedformer.cloud.ErrorRules.roleOfStage(c.stage, c.reason) == "models") x.cause40 = c.copy(hostRole = "models", fallback = plan.fallback()) }
                    // 28.3: a refusal or a slow down ended the file on its host; a failure of the network on every attempt did not
                    when {
                        RetryPlan.resumable(x, plan.many) -> plan.unanswered("download")
                        x.cause40?.reason in ENDED_BY_HOST -> plan.ended(stats.retries, "download")
                    }
                    val cause = ai.quranlab.tajweedformer.cloud.ErrorCause.of(x)
                    val r = DownloadResult(e.path, e.role, stats.network.get(), e.size, stats.resumedFrom, false, why,
                        (System.nanoTime() - t0) / 1_000_000, revision, stats.ranged, stats.protocols(),
                        ai.quranlab.tajweedformer.cloud.ErrorRules.telemetryReason(cause.reason))
                    SdkEvents.emit { it.onDownloadFinished(r) }
                    throw x
                }
            } finally {
                // 38.8: what the file kept and started over counts for its download, however the file ended
                tally?.file(stats)
            }
            SdkEvents.emit { it.onDownloadFinished(result) }
            return result
        }
    }

    /** 34.9.7 item 3: the host of the last request of the last file this downloader fetched (a download's ready or
     *  not_ready is counted on it). */
    @Volatile var lastHost: String? = null

    private fun fail(e: ModelManifest.FileEntry, why: String, cause: Throwable? = null): Nothing =
        throw RecognizerException.DownloadFailed(e.path, why, cause).tagged(e.path, why, cause)

    private fun download(e: ModelManifest.FileEntry, cancel: Cancellation?, onProgress: ((DownloadProgress) -> Unit)?, t0: Long,
                         stats: FetchStats, plan: FilePlan, auth: HeaderProvider?, split: SplitPlan? = null,
                         lane: ((String, Int) -> Unit)? = null, settledP: () -> Unit = {}): DownloadResult {
        val part = File(root, prefix(e) + e.path + ".part")
        val validator = File(root, prefix(e) + e.path + ".part.v")
        val map = File(root, prefix(e) + e.path + RangedFetch.MAP_SUFFIX)
        part.parentFile?.mkdirs()
        val progress = FileProgress(e, onProgress)
        // the file's resumes in this call ([RetryPlan]): the ranges and the one request count on the same five
        val resumes = Resumes(retry)
        // 28.12 item 13: every byte written starts the file's no-progress clock again
        progress.onBytes = resumes::progressed
        // the part's SHA-256, made as its bytes are written (4.0.1)
        val hash = PartHash(part)
        // 35: the split file of a download with more than one models host, large enough to be judged (35.5 item 2)
        val session = split?.takeIf { plan.many && e.size >= it.constants.leftMin }?.let { SplitSession(it, e, part, plan, transport, auth, cancel, stats) }
        val io = Io(e, part, validator, cancel, progress, stats, resumes, hash, auth, plan, session, lane)
        session?.begin()
        try {
        // SPEC 16.7 item 3: ranges an earlier SDK stored (their map) are completed in their own ranges, not thrown away
        val stored = e.size <= ranges.threshold && map.exists() && RangedFetch.mapRangeSize(map) == RangePlan.COMPLETE_STORED.rangeSize
        if (e.size > ranges.threshold || stored) {
            val rp = if (stored) RangePlan.COMPLETE_STORED else ranges
            val parallel = if (transport.separateConnections) rp.parallel else 1
            RangedFetch(e, part, validator, map, transport, auth, plan, rp, parallel, cancel, progress, stats, resumes, hash) { given, whole, why ->
                // one stream instead of ranges. [whole]: the whole file, and what the device holds stays until it is
                // there ([why]: the 38.6 reason if it then takes their place); else the device holds one stream's prefix
                // without a validator, and the stream goes on from it
                io.wholeWhy = why
                single(io, given, whole = whole)
            }.run()
        } else {
            // a part written in ranges (another plan, another SDK) is not continued as one stream
            if (map.exists()) {
                val kept = if (part.isFile) part.length() else 0L
                RangedFetch.wipe(part, validator, map)
                hash.reset()
                // 38.6 `map`: stored ranges this plan cannot continue from their map
                if (kept > 0) stats.restart(Restart.MAP)
            }
            single(io, null, whole = false)
        }
        } catch (x: Throwable) {
            session?.close()
            throw x
        } finally {
            stats.retries = resumes.generation
        }
        progress.end(part.length())
        if (part.length() < e.size) {
            session?.close()
            fail(e, "the connection ended at ${part.length()} of ${e.size} bytes (the part is kept for a resume)")
        }
        // the size and SHA-256 of the part on the device: hashed while it was written, the rest (if any) read now
        val inFlight = hash.bytes
        try {
            var (size, sha) = hash.finish()
            var ok = size == e.size && sha == e.sha256.lowercase()
            // 35.7 item 3: a file from two hosts that does not match is asked again, range by range, of the host that
            // brought the most bytes; a second mismatch starts the file again without the host found bad
            val decided = session != null && session.active
            if (session != null && session.active) {
                while (session.hash(ok)) {
                    session.awaitIdle()
                    if (cancel?.isCancelled == true) fail(e, "cancelled")
                    hash.reset()
                    val again = hash.finish()
                    size = again.first; sha = again.second
                    ok = size == e.size && sha == e.sha256.lowercase()
                }
                session.refusal?.let { throw it }
                if (session.settledP) settledP()
            }
            if (!ok) {
                // 34.9.1: a file whose SHA-256 is wrong at its end is bad_body once, on the host of its last byte (35.7
                // decides it for a file its decide followed)
                if (!decided) plan.lastBytes?.let { h -> plan.tapOfHost(h)?.fail("bad_body") }
                RangedFetch.wipe(part, validator, map)
                // 38.6 `hash`: the file starts over at the next call
                stats.restart(Restart.HASH)
                throw RecognizerException.ChecksumMismatch(e.path).at("download", "hash")
            }
        } finally {
            session?.close()
        }
        val dst = local(e)
        dst.parentFile?.mkdirs()
        val d = e.decoded
        if (d == null || e.encoding != ModelManifest.Encoding.GZIP) {
            // identity files and qle1 containers are kept as they came (a container is decrypted only by the Core)
            move(part, dst)
        } else {
            val tmp = File(dst.path + ".tmp")
            val md = MessageDigest.getInstance("SHA-256")
            var n = 0L
            try {
                GZIPInputStream(part.inputStream().buffered(1 shl 16), 1 shl 16).use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val k = input.read(buf)
                            if (k < 0) break
                            n += k
                            if (n > d.size) break
                            md.update(buf, 0, k)
                            out.write(buf, 0, k)
                        }
                    }
                }
            } catch (x: IOException) {
                tmp.delete(); RangedFetch.wipe(part, validator, map)
                // 38.6 `hash`: the bytes do not decode into the manifest's file
                stats.restart(Restart.HASH)
                fail(e, "gzip: ${x.message}", x)
            }
            val dsha = ModelManifest.hex(md.digest())
            if (n != d.size || dsha != d.sha256.lowercase()) {
                tmp.delete(); RangedFetch.wipe(part, validator, map)
                stats.restart(Restart.HASH)
                fail(e, "the decoded file does not match the manifest (size $n, sha256 $dsha)")
            }
            move(tmp, dst)
            part.delete()
        }
        validator.delete()
        map.delete()
        stamps.record(dst, e.localSize, e.localSha256)
        return DownloadResult(e.path, e.role, stats.network.get(), e.size, stats.resumedFrom, true, null,
            (System.nanoTime() - t0) / 1_000_000, ranged = stats.ranged, protocols = stats.protocols(), hashedInFlight = inFlight)
    }

    /**
     * The stored bytes in one stream (3.1.2's way, and a server that does not answer ranges), by the retry rule
     * ([RetryPlan]): when the request gets no answer, its connection ends or stalls, or the server fails, the next
     * request goes on from what the part holds then, after the rule's pause, while the file has resumes left; then the
     * failure is the call's and the part stays for the next call. An answer that is not the file ([AnswerRule]) is
     * such a failed attempt too, and leaves the part as it was.
     *
     * [whole]: the file is asked for whole, without a Range, whatever the device holds of it (the server gave no
     * validator, or the file there is another one now); [given]: the answer of a range request that the server
     * answered with the whole file (200), used instead of asking again.
     */
    private fun single(io: Io, given: HttpResponse?, whole: Boolean) {
        val e = io.e
        val part = io.part
        val cancel = io.cancel
        val resumes = io.resumes
        val plan = io.plan
        var answer = given
        var first = true
        var anew = whole
        while (true) {
            // 35.8 (SDK 4.0.5): ranges a split left beside the part are joined once the part reaches them; without a
            // part they belong to nothing
            if (!part.exists()) SplitFiles.wipe(part) else if (io.split?.busy != true) joined(io)
            // 28.4: each resume asks the next model host (the g-th failure, the g-th host after the first, cycling)
            val g = resumes.generation
            // a whole answer with nothing on the device goes into the part itself: what it leaves is continued by Range
            val fresh = !part.exists()
            val failure = try {
                io.stop = e.size
                // 28.12 item 13: the request's connect has at most what is left of the file's no-progress budget
                val npLeft = resumes.connectLeftMs().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                ai.quranlab.tajweedformer.cloud.ConnectBound.with(npLeft) { once(io, answer, first, anew, g) }
                // the head ended at its stop (a cut of section 35, or the next range kept on the device): what the ranges
                // bring is joined, and the file goes on from there without a resume (35.6: a cut is no failure)
                val cut = io.head?.cutReached == true || (io.stop < e.size && part.isFile && part.length() >= io.stop)
                io.head?.let { io.split?.ended(it, "done") }
                io.head = null
                val headEnd = if (part.isFile) part.length() else 0L
                if (io.split != null) settleSplit(io) else if (part.isFile) joined(io)
                if (part.isFile && part.length() == e.size) return
                if (cut || part.length() > headEnd) {
                    answer?.close()
                    answer = null
                    first = false
                    anew = false
                    continue
                }
                // the answer ended before the file did, without an error of the transport (34.9.1: cut)
                plan.tap(g, e.path)?.fail("cut")
                RecognizerException.DownloadFailed(e.path, "network: the connection ended at ${part.length()} of ${e.size} bytes (the part is kept for a resume)",
                    IOException("the answer ended at byte ${part.length()}"))
            } catch (x: RecognizerException.DownloadFailed) {
                io.head?.let { io.split?.ended(it, if (cancel?.isCancelled == true) "cancelled" else "broken") }
                io.head = null
                // a request that the cancel ended failed like a connection that dropped: it is the cancel, not the network
                if (cancel?.isCancelled == true) fail(e, "cancelled")
                // 35.5 item 9: while ranges of the split run, the head's remainder is theirs
                if (io.split?.busy == true) {
                    settleSplit(io)
                    if (part.isFile && part.length() == e.size) return
                }
                if (!RetryPlan.resumable(x, plan.many)) {
                    // 34.6: a redirect or a page that is not the host's own, with no other host to ask, is unreachable too
                    plan.unreachable(g, x)
                    throw x
                }
                x
            } finally {
                answer?.close()
            }
            plan.failed(g, failure)
            answer = null
            first = false
            // what a whole answer left (into a new part, or beside the kept bytes and in their place, 38.6) goes on by Range
            if (fresh || io.tookBeside) anew = false
            val more = try {
                resumes.again(g) { if (cancel?.isCancelled == true || Thread.currentThread().isInterrupted) fail(e, "cancelled") }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                fail(e, "cancelled")
            }
            if (!more) throw failure
            // 34.9.7 item 1: the order left the host of the request that ended unreachable for the next one
            plan.moved(plan.host(g), plan.host(resumes.generation), plan.lastClass ?: "no_answer")
        }
    }

    /** The split file's ranges are waited for and joined; a refusal one of them read is the call's (35.3 item 3). */
    private fun settleSplit(io: Io) {
        val s = io.split ?: return
        s.awaitIdle()
        if (io.cancel?.isCancelled == true) fail(io.e, "cancelled")
        s.refusal?.let { throw it }
        joined(io)
    }

    /** Joins the side files that start where the part ends (35.8). */
    private fun joined(io: Io) {
        try {
            SplitFiles.join(io.part, io.hash)
        } catch (x: IOException) {
            fail(io.e, "cannot write ${io.e.path}: ${x.message}", x)
        }
    }

    /**
     * One request for the stored bytes. Without [whole]: Range from what the part holds, with If-Range when the answer
     * that started the part gave a strong ETag (without one, the Range alone; a part longer than the file cannot be a
     * prefix of it and goes before the request). The answer is the file only by [AnswerRule]:
     *
     * - 206: the range asked for, of a file of the manifest's size and of the validator the part came with: appended,
     *   and never more bytes than the range has.
     * - 200 with the manifest's length: the whole file. With nothing on the device it is written into the part. With a
     *   part on the device (the server does not answer ranges, or the file is another one now) it is written beside it
     *   (`<path>.part.new`) and takes the part's place when every byte of it is there; an answer that ends early, or
     *   runs past the file's size, leaves the part and its validator exactly as they were.
     * - 416: the stored bytes run past the server's file. The part and its validator are removed and the call ends.
     * - anything else is a failed attempt: it changes nothing on the device and counts against the file's resumes.
     *
     * [first]: the call's first request for the file (what the part holds then is what an earlier call left).
     *
     * SDK 4.0.5: a range of section 35 kept beside the part (its side file) bounds the request: it asks
     * `bytes=start-(next-1)` and stops there. Without one (a file that was never split) the request is as before. The
     * request is hedged (34.4) to the next host after 1.5 s without a status.
     */
    private fun once(io: Io, given: HttpResponse?, first: Boolean, whole: Boolean, g: Int) {
        val e = io.e
        val part = io.part
        val validator = io.validator
        val cancel = io.cancel
        val stats = io.stats
        val plan = io.plan
        val anew = whole || given != null
        var start = 0L
        if (!anew) {
            start = if (part.isFile) part.length() else 0L
            if (start > e.size) {
                // more bytes than the file has: it cannot be a prefix of the file (SPEC 16.1), and goes before the request
                part.delete()
                validator.delete()
                SplitFiles.wipe(part)
                io.hash.reset()
                stats.restart(Restart.TOO_LONG)
                start = 0
            }
            if (start == 0L) validator.delete()
            // 38.8: what an earlier call left, the part and the ranges a split kept beside it (35.8) not joined yet
            if (first) stats.resumedFrom = start + SplitFiles.sides(part).entries.filter { it.key > start }.sumOf { it.value.length() }
            io.progress.start(start)
            if (start >= e.size) return
        }
        // 35.8: the next range a split left beside the part, where this request stops
        val stop = if (start > 0) SplitFiles.nextSide(part, start) ?: e.size else e.size
        io.stop = stop
        // the strong ETag of the answer that started the part, sent only to the host that gave it (28.4); a part without
        // one, or on another host, is resumed with the Range alone, and the size and SHA-256 decide
        var stored = if (start > 0) plan.readValidator(validator)?.takeIf { it.second == plan.host(g) }?.first else null
        var second = false
        val r = given ?: run {
            val h = HashMap<String, String>()
            h["Accept-Encoding"] = "identity"
            if (start > 0) {
                h["Range"] = if (stop < e.size) "bytes=$start-${stop - 1}" else "bytes=$start-"
                stored?.let { h["If-Range"] = it }
            }
            val hedge = plan.hedge(g, e.path)?.alsoOnWon { second = true }
            modelRequest(transport, plan.url(g, e.path), e.path, h, io.auth, if (start > 0) setOf(200, 206, 416) else setOf(200), cancel, plan.tap(g, e.path), hedge)
        }
        // 34.4: the second host's answer is the file's from here (the plan moved on); a validator is one host's (28.4)
        if (second) stored = null
        io.host = plan.host(g)
        lastHost = io.host
        stats.answer(r)
        // while the body is read, a cancel ends the answer: the read fails at once
        val reading = cancel?.whenCancelled { r.abort() }
        // 38.6: why the kept bytes go if a whole file takes their place: the ranges' reason for a whole fetch they asked for
        // ([Io.wholeWhy]), else a 200 to this request's If-Range (`validator`) or to its Range alone (`other`)
        val why = if (anew) io.wholeWhy ?: Restart.OTHER else if (stored != null) Restart.VALIDATOR else Restart.OTHER
        try {
            answered(io, r, start, stop, stored, g, why)
        } finally {
            reading?.close()
        }
    }

    /** What [once] does with the answer [r] to its request (a resume from [start] to [stop] under the validator [stored]);
     *  [why]: the 38.6 reason counted when a whole answer takes the place of kept bytes. */
    private fun answered(io: Io, r: HttpResponse, start: Long, stop: Long, stored: String?, g: Int, why: String = Restart.OTHER) {
        val e = io.e
        val part = io.part
        val validator = io.validator
        val plan = io.plan
        // 34.9.1: a body that ended before its length is `cut`; a 2xx that is not the file is `bad_body` (a write on the
        // device, a cancel and a cut of section 35 are in no class)
        fun classed(cls: String) {
            if (io.cancel?.isCancelled != true && io.head?.cutReached != true) plan.tap(g, e.path)?.fail(cls)
        }
        r.use { resp ->
            fun wrong(what: String): Nothing {
                classed("bad_body")
                throw AnswerRule.failed(e.path, what)
            }
            val v = AnswerRule.validator(resp)
            when (resp.code) {
                416 -> {
                    // the stored bytes run past the server's file: of what removes a one-stream part (SPEC 16.1), this is
                    // the one that an answer gives. The call ends; the next one starts the file again (34.9.1: http_4xx)
                    classed("http_4xx")
                    part.delete()
                    validator.delete()
                    SplitFiles.wipe(part)
                    io.hash.reset()
                    io.stats.restart(Restart.TOO_LONG)
                    fail(e, "HTTP 416 for a resume at byte $start of ${e.size}: the partial file was removed")
                }
                206 -> {
                    AnswerRule.range(resp, start, stop - 1, e.size)?.let { wrong(it) }
                    if (v != null && stored != null && v != stored) wrong("a range of another version of the file")
                    // 35.6: the head of the split file, followed by its decide from its status on
                    io.head = io.split?.head(io.host, start, stop, resp)
                    var copied = false
                    try {
                        // SDK 4.0.5 (38.5 item 2): the bytes an earlier call kept are read into the digest beside the
                        // body, never before it; each buffer goes in as it is written once the digest is up to it
                        io.hash.beside(start)
                        storeOut(part, true).use { out -> copy(io, resp, out, stop - start, io.hash, from = start) }
                        copied = true
                    } catch (x: IOException) {
                        if (x !is StoreWriteFailed) classed("cut")
                        // what arrived is the file's: the part stays for a resume
                        fail(e, "network: ${x.message}", x)
                    } finally {
                        io.hash.endBeside(stop = !copied)
                    }
                }
                200 -> {
                    AnswerRule.whole(resp, e.size)?.let { wrong(it) }
                    // beside the part when there is one: it is replaced only by a whole file
                    val beside = part.exists()
                    // 38.6: the kept bytes a whole file beside them replaces (none: no file starts over)
                    val kept = if (beside) part.length() else 0L
                    val target = if (beside) File(part.path + NEW_SUFFIX) else part
                    if (!beside) {
                        if (v != null) plan.writeValidator(validator, v, g) else validator.delete()
                        // a whole answer into a new part is the split file's head too
                        io.head = io.split?.head(io.host, 0, e.size, resp)
                    }
                    io.progress.start(0)
                    // a new part starts its digest over; a file beside the part has its own until it takes the place
                    val sink = if (beside) PartHash(target) else io.hash.also { it.reset() }
                    var more = false
                    // SDK 4.0.5: a whole file written beside the part that is cut or ended
                    // keeps what arrived, under its own validator, and takes the part's place: the old bytes go
                    fun keepBeside() {
                        if (!beside) return
                        if (!target.isFile || target.length() <= 0) { target.delete(); return }
                        move(target, part)
                        io.hash.adopt(sink)
                        if (v != null) plan.writeValidator(validator, v, g) else validator.delete()
                        File(part.path + ".ranges").delete()
                        SplitFiles.wipe(part)
                        if (kept > 0) io.stats.restart(why) else io.stats.resumedFrom = 0
                        io.tookBeside = true
                    }
                    val got = try {
                        storeOut(target, false).use { out ->
                            val n = copy(io, resp, out, e.size, sink)
                            // a body that runs past the file's size is cut off, and the attempt failed
                            if (n == e.size) more = try { resp.body.read() >= 0 } catch (_: IOException) { false }
                            n
                        }
                    } catch (x: IOException) {
                        if (x is StoreWriteFailed) { if (beside) target.delete() } else keepBeside()
                        if (x !is StoreWriteFailed) classed("cut")
                        fail(e, "network: ${x.message}", x)
                    } catch (x: TajweedError) {
                        keepBeside()
                        throw x
                    }
                    if (more) {
                        target.delete()
                        if (!beside) validator.delete()
                        wrong("a 200 with more than the file's ${e.size} bytes")
                    }
                    if (beside) {
                        if (got < e.size) {
                            keepBeside()
                            classed("cut")
                            fail(e, "network: the connection ended at $got of ${e.size} bytes", IOException("the answer ended at byte $got"))
                        }
                        // whole: it takes the part's place, then its validator; the old part's map (ranges) goes last
                        move(target, part)
                        io.hash.adopt(sink)
                        if (v != null) plan.writeValidator(validator, v, g) else validator.delete()
                        File(part.path + ".ranges").delete()
                        SplitFiles.wipe(part)
                        if (kept > 0) io.stats.restart(why) else io.stats.resumedFrom = 0
                    }
                }
                else -> wrong("HTTP ${resp.code}")
            }
            Unit
        }
    }

    /**
     * Copies at most [most] bytes of the answer's body to [out], counting them; returns how many came. Throws
     * IOException when the transport fails, `download_failed` "cancelled" when the call was cancelled. The split file's
     * head writes through its decide ([SplitSession.write]): never at or past its stop, and a read that its cut ended is
     * the end of the copy, not a failure.
     */
    private fun copy(io: Io, resp: HttpResponse, out: FileOutputStream, most: Long, sink: PartHash, from: Long = -1): Long {
        val buf = ByteArray(BUFFER)
        var have = 0L
        // [from]: a resume whose kept bytes are hashed beside the body ([PartHash.beside]): where the next byte goes
        var at = from
        fun digest(b: ByteArray, off: Int, n: Int) {
            if (at < 0) sink.add(if (off == 0) b else b.copyOfRange(off, off + n), n) else {
                sink.addAt(at, b, off, n)
                at += n
            }
        }
        val w = io.head
        val s = io.split
        while (have < most) {
            if (io.cancel?.isCancelled == true || Thread.currentThread().isInterrupted) fail(io.e, "cancelled")
            val n = try {
                resp.body.read(buf, 0, minOf(buf.size.toLong(), most - have).toInt())
            } catch (x: IOException) {
                if (w?.cutReached == true) break
                throw x
            }
            if (n < 0) break
            io.stats.bytes(resp, n)
            val k = if (w != null && s != null) {
                // a write that fails is the device's store, not the network
                s.write(w, buf, n) { b, off, len ->
                    try { out.write(b, off, len) } catch (x: IOException) { throw StoreWriteFailed(x) }
                    digest(b, off, len)
                }
            } else {
                try { out.write(buf, 0, n) } catch (x: IOException) { throw StoreWriteFailed(x) }
                // the bytes just written, into the file's digest (4.0.1: no second read after the last byte)
                digest(buf, 0, n)
                // 35.3 item 5: another file's bytes count in their host's rate for the split file
                io.lane?.let { l -> try { l(io.host, n) } catch (_: Exception) {} }
                n
            }
            have += k
            io.progress.add(k.toLong())
            if (w?.cutReached == true) break
        }
        return have
    }

    /** One file's download in this call: where it goes, its counts and resumes, its digest, its request headers. */
    private class Io(
        val e: ModelManifest.FileEntry,
        val part: File,
        val validator: File,
        val cancel: Cancellation?,
        val progress: FileProgress,
        val stats: FetchStats,
        val resumes: Resumes,
        val hash: PartHash,
        val auth: HeaderProvider?,
        /** SDK 4.0.1: the file's model hosts; the g-th resume asks the g-th. */
        val plan: FilePlan,
        /** SDK 4.0.5: the file's decide, when it is the download's split file. */
        val split: SplitSession? = null,
        /** SDK 4.0.5 (35.3 item 5): this file's bytes as a lane of the split file. */
        val lane: ((String, Int) -> Unit)? = null,
    ) {
        /** The host of the request reading now. */
        @Volatile var host: String = ""
        /** The head's write state while the split file's decide follows it. */
        @Volatile var head: SplitSession.Writer? = null
        /** Where the head's request stops: the file's size, or the next range kept beside the part (35.8). */
        @Volatile var stop: Long = 0
        /** 38.6: why the ranges asked for the whole file in one stream, counted if it takes the kept bytes' place. */
        @Volatile var wholeWhy: String? = null
        /** A cut whole file took the kept bytes' place (38.6): the file goes on from it by Range, not whole again. */
        @Volatile var tookBeside = false
    }

    /** A file of the store opened for writing; a failure to open it is the store's ([StoreWriteFailed]). */
    private fun storeOut(f: File, append: Boolean): FileOutputStream = try {
        FileOutputStream(f, append)
    } catch (x: IOException) {
        throw StoreWriteFailed(x)
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val PROGRESS_STEP = 256L shl 10

        /** The buffer a download reads into: one per stream, the most of a file any stream holds in memory. */
        const val BUFFER = 64 shl 10

        /** A whole answer that replaces a part is written beside it under this suffix, and renamed when it is whole. */
        const val NEW_SUFFIX = ".new"

        /** One lock per kept file in the process. */
        private val LOCKS = ConcurrentHashMap<String, Any>()

        /** Where the CDN forms of qle1 files wait for the Core's install (SDK 4.0). */
        const val CDN_DIR = "cdn/"

        /** The reasons of a failure a model host gave as its answer (a refusal, a slow down), not its absence. */
        private val ENDED_BY_HOST = setOf("refused", "rate_limited")
    }
}

/**
 * Remembers files whose SHA-256 was checked (path, size, modification time, hash) in one small file,
 * so opening a model does not hash 74 MB again on every start: a file is re-hashed when its size or
 * modification time changed or it has no record. Writes are atomic (temporary file, then rename).
 */
internal class VerifiedStamps(private val file: File) {
    /** SDK 4.1.0: one lock per stamps file in the process. Every store (and every ModelFolder) makes its own instance for
     *  the same file: 4.0.5's lock was the instance's, so two downloads of one build (the app's call and the platform's
     *  work) wrote the same temporary file at once (a sharing violation on Windows, a torn or lost record elsewhere). */
    private val lock: Any = AtomicFiles.lockFor(file)

    fun verified(f: File, size: Long, sha256: String): Boolean {
        if (!f.isFile || f.length() != size) return false
        synchronized(lock) {
            val rec = load()[key(f)]
            if (rec != null && rec.size == size && rec.mtime == f.lastModified() && rec.sha == sha256.lowercase()) return true
        }
        val (s, h) = ModelManifest.digest(f)
        if (s != size || h != sha256.lowercase()) return false
        record(f, size, h)
        return true
    }

    fun record(f: File, size: Long, sha256: String) = synchronized(lock) {
        val all = HashMap(load())
        all[key(f)] = Rec(size, f.lastModified(), sha256.lowercase())
        val tmp = File(file.path + ".tmp")
        file.parentFile?.mkdirs()
        tmp.writeText(Json.write(all.mapValues { (_, r) -> mapOf("size" to r.size, "mtime" to r.mtime, "sha256" to r.sha) }.toSortedMap()))
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun forget() = synchronized(lock) { file.delete() }

    private data class Rec(val size: Long, val mtime: Long, val sha: String)

    private fun key(f: File) = f.absoluteFile.invariantSeparatorsPath

    private fun load(): Map<String, Rec> {
        if (!file.isFile) return emptyMap()
        return try {
            @Suppress("UNCHECKED_CAST")
            val m = Json.parse(file.readText()) as Map<String, Any?>
            m.mapValues { (_, v) ->
                val o = v as Map<String, Any?>
                Rec((o["size"] as Double).toLong(), (o["mtime"] as Double).toLong(), o["sha256"] as String)
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    companion object {
        const val FILE_NAME = ".verified.json"
    }
}
