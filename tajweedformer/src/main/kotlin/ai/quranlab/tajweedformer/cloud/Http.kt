package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Ends the requests of one thread's work from another thread (SPEC 11.7: sharing turned off during an upload).
 * The sharing outbox binds one to the thread of an upload pass ([bind]); every [HttpRequest] made on that thread
 * while it is bound carries it, the token's requests too. [abort] ends the request that is in flight: the transport
 * stops reading a body file at once and closes the connection, so a write, or a wait for the answer, on the other
 * thread fails with an IOException, like a connection that dropped. Once aborted it stays so: a later request that
 * carries it fails before anything is sent, and an answer that still came is not given out.
 */
internal class HttpAbort {
    @Volatile var aborted = false
        private set
    private var how: (() -> Unit)? = null

    /** The transport: how the request it has in flight is ended (null: none is). Called at once when [abort] came first. */
    fun inFlight(how: (() -> Unit)?) {
        val now = synchronized(this) {
            this.how = how
            aborted
        }
        if (now && how != null) try { how() } catch (_: Exception) {}
    }

    fun abort() {
        val h = synchronized(this) {
            aborted = true
            how
        }
        try { h?.invoke() } catch (_: Exception) {}
    }

    companion object {
        private val bound = ThreadLocal<HttpAbort?>()

        /** The one bound to this thread, or null. */
        fun current(): HttpAbort? = bound.get()

        /** Binds [abort] to this thread (null: none). Returns the one that was bound before, to put back. */
        fun bind(abort: HttpAbort?): HttpAbort? {
            val before = bound.get()
            if (abort == null) bound.remove() else bound.set(abort)
            return before
        }
    }
}

/**
 * One HTTP request. A body is bytes or a file (PUTs of segments stream from disk). [abort]: the handle bound to the
 * thread that makes the request, if any ([HttpAbort]).
 */
internal class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val bodyFile: File? = null,
    val abort: HttpAbort? = HttpAbort.current(),
)

/** One HTTP response; header names lower case. */
internal class HttpResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    val ok: Boolean get() = status in 200..299

    /** SDK 4.0.1: the role of the host that gave it (`api`), and whether the request asked more than one
     *  host; set by the request across the hosts ([Endpoints.request]). */
    @Volatile var hostRole: String? = null
    @Volatile var fallback: Boolean = false

    /** 28.5: the largest Retry-After of the hosts, when every host was unreachable and this is the first host's answer. */
    @Volatile var retryAfterMax: Int? = null

    /** SDK 4.0.5: what the transport measured of this answer, or null (a transport that cannot tell). */
    @Volatile var timing: ConnTiming? = null

    /** 28.11 item 2: a route's held answer, given again without a request (40.2: it ends a call's tries as a slow down). */
    @Volatile var held: Boolean = false

    fun header(name: String): String? = headers[name.lowercase()]

    /** The body as a JSON object, or null. */
    fun json(): Map<String, Any?>? = try {
        @Suppress("UNCHECKED_CAST")
        Json.parse(String(body, Charsets.UTF_8)) as? Map<String, Any?>
    } catch (_: Exception) {
        null
    }

    /** qlab-api's `{"error","message"}`, or `http_<status>`. A redirect (3xx) is `http_<status>` whatever its body
     *  says: it is a failed request, never a refusal and never a stop of a model (SPEC 15.4). */
    val error: ApiError get() {
        val o = if (status in 300..399) null else json()
        // a redirect (3xx) is `http_<status>` whatever its body says
        return ApiError(status, o?.get("error") as? String ?: "http_$status", o?.get("min_sdk") as? String, o?.get("reason") as? String, retryAfter)
            .also { it.hostRole = hostRole; it.fallback = fallback }
    }

    /** The answer's Retry-After in seconds (its delay form, read as 1 to 21600, 18.4.7), or null; when every host was
     *  unreachable, the largest any host gave (28.5). */
    val retryAfter: Int? get() = retryAfterMax ?: header("retry-after")?.trim()?.toLongOrNull()?.coerceIn(1, 21_600)?.toInt()
}

/**
 * Contract 37.3 (SDK 4.0.5): one answer as the transport measured it: from before `connect()` to the body's last byte
 * ([totalMs]); whether its connection was [reused] (null: cannot tell), and a new connection's [connectMs]; its HTTP
 * version ([protocol], `http/1.1`, `h2`, `h3`, as [ai.quranlab.tajweedformer.HttpResponse.protocolOf] names it).
 */
internal class ConnTiming(val totalMs: Double, val reused: Boolean?, val connectMs: Double?, val protocol: String?)

/** A body that ended before its length or stalled after the answer's status (37.3 item 2: `cut`): no status for the
 *  route, but its class is not a missing connection. */
internal class BodyCut(val status: Int, cause: IOException) : IOException("the answer's body ended early: ${cause.message}", cause)

/**
 * Contract 28.12 (SDK 4.0.5, 2026-11-28): the hedged connect. To 4.0.4 a host had 5 s to connect (28.3 item 6) and was
 * cut then; on networks where a connect takes 5 to 30 s every host was cut in turn and the request failed while the
 * network worked. Now a slow host is never cut: [hedgeMs] after the last start with nothing connected, the next host
 * starts beside it ([HedgePlan]), the request goes out on the first connection only, and the request has [budgetMs].
 */
internal object SlowConnect {
    /** `HEDGE_S`: the next host starts this long after the last start while no attempt carries the request. A test build
     *  may set it; a released build may not. */
    @Volatile @JvmField var hedgeMs: Long = 5_000

    /** `BUDGET_S`: no start and no connect after this from the request's start (or [hedgeMs] after the last host's
     *  start, when later). Also the whole connect's bound of a request that is not raced. A test build may set it. */
    @Volatile @JvmField var budgetMs: Long = 30_000

    /** `NO_PROGRESS_S` (28.12 item 13, SPEC 16.2): a model file's time without a new byte, across its requests, before
     *  the call ends `download_failed`. A test build may set it. */
    @Volatile @JvmField var noProgressMs: Long = 60_000

    /** `ADDRESS_S`: `HttpURLConnection.connectTimeout`, the platform's bound per address of a host (it tries a host's
     *  addresses one after another): a dead address does not hold the host for the whole budget, and a lossy
     *  handshake still gets its fourth SYN, at 7 s. */
    const val ADDRESS_MS = 10_000
}

/** A connect (the name, TCP and TLS) that had not finished at its bound: 24.3's reason `connect_timeout`, 34.9.1's class
 *  `timeout`. */
internal class ConnectTimeout(ms: Long, cause: Throwable? = null) : IOException("no connection within $ms ms (TCP and TLS)", cause)

/**
 * The whole connect of a request that is not raced (a body file, a stand-in transport, the launch's warm-up) within
 * [ms], TCP and TLS together: `HttpURLConnection`'s `connectTimeout` bounds one address's TCP connect alone, so a host
 * that takes the connection and then stalls the TLS handshake would hold the request until the read timeout. So
 * `connect()` (TCP, then TLS on https) is ended at [ms] by closing the connection from a watch thread, and the request
 * fails with [ConnectTimeout]. From 28.12 [ms] is the budget, not 28.3 item 6's 5 s.
 */
internal fun HttpURLConnection.connectWithin(ms: Int) {
    val done = java.util.concurrent.atomic.AtomicBoolean(false)
    val late = java.util.concurrent.atomic.AtomicBoolean(false)
    val watch = ConnectWatch.at(ms.toLong()) {
        if (!done.get()) {
            late.set(true)
            try { disconnect() } catch (_: Exception) {}
        }
    }
    val tooLate = { why: Throwable? -> ConnectTimeout(ms.toLong(), why) }
    try {
        connect()
    } catch (e: java.net.SocketTimeoutException) {
        // the platform's bound per address ended the connect (28.12 item 7)
        throw ConnectTimeout(ms.toLong(), e)
    } catch (e: IOException) {
        throw if (late.get()) tooLate(e) else e
    } catch (e: RuntimeException) {
        // a connection closed from another thread can fail with an exception that is no IOException
        throw if (late.get()) tooLate(e) else e
    } finally {
        done.set(true)
        watch.cancel(false)
    }
    if (late.get()) throw tooLate(null)
}

/** The one thread that ends a connect past its time ([connectWithin]). */
internal object ConnectWatch {
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tajweedformer-connect").apply { isDaemon = true }
    }

    fun at(ms: Long, f: () -> Unit): java.util.concurrent.ScheduledFuture<*> =
        timer.schedule(f, ms, java.util.concurrent.TimeUnit.MILLISECONDS)
}

/**
 * Contract 28.12: one host's attempt of a request. Its connection is opened and configured for the request (the same
 * method and headers on every host), connected apart from it ([connect]: the name, TCP and TLS; nothing of the request is
 * sent, since a buffered body and its headers go out only when the transport writes them), then handed to the transport
 * that sends the request on it ([ConnectHandoff]). An attempt that is not used is [close]d without a byte of the
 * request. [failure]: the attempt failed; the transport throws it for that host, so the request's own code reads it.
 */
internal class Preconnected private constructor(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    internal val conn: java.net.HttpURLConnection?,
    val failure: IOException?,
) {
    /** connect()'s own time, ms; -1 before it connected. */
    @Volatile var connectMs: Double = -1.0
        private set

    /** Blocking: the name, TCP and TLS. Throws when it cannot connect, or when [close] ended it. */
    fun connect() {
        val t = System.nanoTime()
        try {
            conn!!.connect()
        } catch (e: RuntimeException) {
            // a connection closed from another thread can fail with an exception that is no IOException
            throw IOException("the connection was ended (${e.javaClass.simpleName})", e)
        }
        connectMs = (System.nanoTime() - t) / 1e6
    }

    fun close() {
        try { conn?.disconnect() } catch (_: Exception) {}
    }

    fun matches(url: String, method: String, headers: Map<String, String>): Boolean =
        this.url == url && this.method == method && this.headers == headers

    companion object {
        fun of(url: String, method: String, headers: Map<String, String>, conn: java.net.HttpURLConnection) =
            Preconnected(url, method, headers, conn, null)

        /** An attempt that failed: the transport throws [e] for its host. */
        fun failed(e: IOException) = Preconnected("", "", emptyMap(), null, e)
    }
}

/**
 * Contract 28.12: how a request across the hosts ([Endpoints.request]) hands a host's attempt to the transport that sends
 * the request on it, on the thread that sends it (the request's own code, its counts and its thread's abort, run there
 * as before). A transport takes the attempt made for exactly its request ([take]); one made for another is closed.
 */
internal object ConnectHandoff {
    private val current = ThreadLocal<Preconnected?>()

    fun <T> with(p: Preconnected, f: () -> T): T {
        val before = current.get()
        current.set(p)
        try {
            return f()
        } finally {
            current.get()?.takeIf { it !== before && it.failure == null }?.close()
            if (before == null) current.remove() else current.set(before)
        }
    }

    /** The attempt handed for the request to [url] with [method] and [headers], once; a failed one whatever the request. */
    fun take(url: String, method: String, headers: Map<String, String>): Preconnected? {
        val p = current.get() ?: return null
        current.set(null)
        if (p.failure != null || p.matches(url, method, headers)) return p
        p.close()
        return null
    }
}

/**
 * A request's whole-connect bound where its caller keeps a shorter one: section 35's ranges keep 4.0.5's 5 s (contract
 * 28.12 item 1: ranges keep their own rules), and each request of a model file has what is left of the request's
 * budget (28.12 item 6). Read by the model transport on the thread that makes the request, as an upper bound.
 */
internal object ConnectBound {
    private val current = ThreadLocal<Int?>()

    fun <T> with(ms: Int, f: () -> T): T {
        val before = current.get()
        current.set(ms)
        try {
            return f()
        } finally {
            if (before == null) current.remove() else current.set(before)
        }
    }

    fun current(): Int? = current.get()
}

/** The network, replaceable in tests. Throws [IOException] when no response came. */
internal fun interface HttpTransport {
    @Throws(IOException::class)
    fun send(request: HttpRequest): HttpResponse
}

/**
 * [HttpURLConnection], available on Android and the JVM without a dependency. Never sends an
 * `Origin` header (an `apps` key with one is refused), never follows redirects, never caches.
 *
 * SDK 4.0.5 (plan A2): an answer's body is read whole and its stream closed, and the connection is left to the
 * platform's keep-alive pool (`disconnect()` only for a request that failed or was ended): the next request to the host
 * goes on the same connection, without a new DNS, TCP and TLS. To 4.0.4 every API call disconnected, which can close the
 * socket. [pool] false is 4.0.4's way (tests measure the two).
 *
 * Contract 28.12 (SDK 4.0.5): a request across the hosts races its hosts' connects ([attempt], [Endpoints.request]) and
 * sends on the first that connects; this transport then takes that connection ([ConnectHandoff]) instead of making one.
 */
internal class UrlConnectionTransport(
    /** The whole connect's bound of a request that is not raced (28.12: the budget). 4.0.4's bound of 28.3 item 6 was
     *  [CONNECT_TIMEOUT_MS], one host at a time (tests reproduce it with [hedged] false). */
    private val connectTimeoutMs: Int = SlowConnect.budgetMs.toInt(),
    private val readTimeoutMs: Int = 60_000,
    private val pool: Boolean = true,
    /** 28.12: whether a request's connects may be raced across its hosts ([attempt]); false: one host at a time. */
    val hedged: Boolean = true,
) : HttpTransport {
    /**
     * 28.12: [request]'s connection, opened and configured, to be connected apart ([Preconnected.connect]) and raced;
     * null where it cannot be: a body file goes out in fixed-length streaming mode, whose headers leave with the connect.
     */
    fun attempt(request: HttpRequest): Preconnected? {
        if (!hedged || request.bodyFile != null) return null
        return Preconnected.of(request.url, request.method, request.headers, open(request))
    }

    /** [request]'s connection, configured and not connected. */
    private fun open(request: HttpRequest): HttpURLConnection {
        val c = URL(request.url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.useCaches = false
        // 28.12 item 7: the platform's bound per address of the host; the whole connect has the budget
        c.connectTimeout = minOf(SlowConnect.ADDRESS_MS, connectTimeoutMs)
        c.readTimeout = readTimeoutMs
        c.requestMethod = request.method
        for ((k, v) in request.headers) c.setRequestProperty(k, v)
        val file = request.bodyFile
        if (file != null) {
            // segments stream from disk with their length (never chunked: the storage refuses that)
            c.doOutput = true
            c.setFixedLengthStreamingMode(file.length())
        } else if (request.body != null) {
            // small JSON bodies are buffered: in streaming mode a 401's body (its error code) is lost. Buffered, nothing of
            // the request leaves with the connect (28.12 item 4)
            c.doOutput = true
        }
        return c
    }

    override fun send(request: HttpRequest): HttpResponse {
        // 28.12: the connection a race made for this request (its host connected first), or the race's failure for it
        val pre = ConnectHandoff.take(request.url, request.method, request.headers)
        pre?.failure?.let { throw it }
        val c = pre?.conn ?: open(request)
        val abort = request.abort
        // 37.3: from before connect() to the body's last byte, and connect()'s own time
        val t0 = System.nanoTime()
        val connect = LongArray(1)
        var ok = false
        try {
            if (abort != null) {
                if (abort.aborted) throw IOException(ENDED)
                // closing the connection ends a write, or a wait for the answer, on this thread
                abort.inFlight { c.disconnect() }
            }
            val file = request.bodyFile
            val bytes = request.body
            if (file != null) {
                connected(c, abort, connect, pre)
                c.outputStream.use { o ->
                    file.inputStream().use { input ->
                        // in small blocks: an ended request hands the system no more than the block it is in, and
                        // lets go of the file at once
                        val block = ByteArray(BLOCK)
                        while (true) {
                            if (abort?.aborted == true) throw IOException(ENDED)
                            val n = input.read(block)
                            if (n < 0) break
                            o.write(block, 0, n)
                        }
                    }
                }
            } else if (bytes != null) {
                connected(c, abort, connect, pre)
                c.outputStream.use { it.write(bytes) }
            } else {
                connected(c, abort, connect, pre)
            }
            if (abort?.aborted == true) throw IOException(ENDED)
            val status = c.responseCode
            val stream: InputStream? = if (status >= 400) c.errorStream else try { c.inputStream } catch (_: IOException) { c.errorStream }
            // read whole and closed: the connection goes back to the pool (A2); a body that ends early after the status is
            // a cut (37.3 item 2)
            val body = try { stream?.use { it.readBytes() } ?: ByteArray(0) } catch (x: IOException) { throw BodyCut(status, x) }
            val length = c.contentLengthLong
            if (length >= 0 && body.size < length && c.requestMethod != "HEAD" && status != 204 && status != 304) {
                throw BodyCut(status, IOException("the body ended at ${body.size} of $length bytes"))
            }
            val headers = HashMap<String, String>()
            for ((k, v) in c.headerFields) if (k != null && v != null && v.isNotEmpty()) headers[k.lowercase()] = v.last()
            // an answer that still came after the request was ended is not given out
            if (abort?.aborted == true) throw IOException(ENDED)
            val total = (System.nanoTime() - t0) / 1e6 + (pre?.connectMs?.coerceAtLeast(0.0) ?: 0.0)
            val cms = connect[0] / 1e6
            val reused = cms < ApiCounts.REUSED_UNDER_MS
            val protocol = ai.quranlab.tajweedformer.HttpResponse.protocolOf(headers["x-android-selected-protocol"], c.getHeaderField(0))
            ok = true
            return HttpResponse(status, headers, body).also {
                it.timing = ConnTiming(total, reused, if (reused) null else cms, protocol.takeIf { p -> p != ai.quranlab.tajweedformer.HttpResponse.UNKNOWN_PROTOCOL })
            }
        } finally {
            abort?.inFlight(null)
            // A2: a request that failed or was ended lets its connection go; one read whole leaves it to the pool
            if (!ok || !pool || abort?.aborted == true) c.disconnect()
        }
    }

    /**
     * A request that can be ended connects first: closing a connection that does not exist yet ends nothing, so an
     * end that came while it was connecting is seen here, before anything of the request is sent. Connected within the
     * budget, TCP and TLS ([connectWithin]), unless a race connected it already ([pre]: its connect's own time).
     */
    private fun connected(c: HttpURLConnection, abort: HttpAbort?, took: LongArray, pre: Preconnected?) {
        if (pre != null) {
            took[0] = (pre.connectMs.coerceAtLeast(0.0) * 1e6).toLong()
        } else {
            val t = System.nanoTime()
            c.connectWithin(connectTimeoutMs)
            took[0] = System.nanoTime() - t
        }
        if (abort?.aborted == true) throw IOException(ENDED)
    }

    companion object {
        /** Contract 28.3 item 6 (SDK 4.0.1 to 4.0.4): the time a host had to connect, TCP and TLS. Replaced by 28.12's
         *  hedged connect ([SlowConnect]); tests reproduce 4.0.4 with it. */
        const val CONNECT_TIMEOUT_MS = 5_000

        private const val ENDED = "the request was ended"

        /** A body file is sent in blocks of this size. */
        private const val BLOCK = 16 * 1024
    }
}

/** What the SDK does about an answer (PLATFORM_CLIENT.md section 8, the error table). */
internal enum class ErrorAction {
    /** A bug in the SDK: drop the request, report `other`/`bad_request:<route>` once a day. */
    DROP_AND_REPORT,
    /** Revoked key: no network calls until the next launch. */
    STOP_UNTIL_NEXT_LAUNCH,
    /** Renew the token once and retry once. */
    RENEW_TOKEN,
    /** SDK bug, missing credential: stop. */
    STOP,
    /** Fetch a new challenge, retry once. */
    NEW_CHALLENGE,
    /** Continue with an unattested token; sharing paused this launch. */
    CONTINUE_UNATTESTED,
    /** Stop network calls this launch; recognition keeps working offline. */
    STOP_THIS_LAUNCH,
    /** Token for another app: get a new one. */
    NEW_TOKEN,
    /** Sharing needs an attested token here. */
    NEED_ATTESTATION,
    /** Sharing switched off: pause, keep the local queue 7 days. */
    PAUSE_SHARING,
    /** Capped tier: stop this session's upload after the last allowed segment. */
    SEGMENT_CAP,
    /** The session is unknown or gone on the server: drop it locally. */
    DROP_LOCAL,
    /** Stop that call (new session id for id_conflict). */
    CONFLICT,
    /** Drop that payload. */
    DROP,
    /** Back off (1 min, 10 min, next launch). */
    BACKOFF,
    /** Keep it, retry at the next launch. */
    RETRY_NEXT_LAUNCH,
}

/** An error answer: HTTP status and qlab-api's code. */
internal data class ApiError(
    val status: Int,
    val code: String,
    /** With 403 `sdk_too_old`: the SDK version the server asks for (`min_sdk`), when the answer names it. */
    val minSdk: String? = null,
    /** The body's `reason`: why the server gave this answer, when it says. A key that belongs to another app, a
     *  key of the wrong type and an origin that is not on the key are answered as a bad key (401 `invalid_key`)
     *  with the reason `app_not_allowed`, `key_type_mismatch` or `origin_not_allowed`; a made-up or revoked key
     *  has none. */
    val reason: String? = null,
    /** The answer's Retry-After in seconds (503 lease_unavailable: 30), when it gave one. */
    val retryAfter: Int? = null,
) {
    /** 28.7: the role of the host that answered (`api`), and whether the request asked more than one host. */
    @Volatile var hostRole: String? = null
    @Volatile var fallback: Boolean? = null

    /** The API's own refusal (18.4.7.1): a 4xx other than 429 whose body is JSON with an `error` string (a page that is
     *  not the API's has the code `http_<status>`). */
    val apiRefusal: Boolean get() = status in 400..499 && status != 429 && !code.startsWith("http_")

    /**
     * What the app was refused for: the body's [reason] when the error catalogue has words for it (the `reasons` of
     * `server_rejected`), else the error [code]. The reason is read first; what the SDK does to its network calls
     * ([action]) follows the code as before.
     */
    val refusal: String get() = reason?.takeIf {
        // a reason of the stop list is one only in a 401 or a 403 (SPEC 15.3); under another status the code stands
        it in ai.quranlab.tajweedformer.ErrorCatalogue.reasons("server_rejected") && (!ModelGate.stops(it) || ModelGate.stops(status, it))
    } ?: code

    /** The answer names a stop (its reason, or its code, is of the stop list) under a status that cannot carry one:
     *  for the app it is a request that failed, with the status's own error (SPEC 15.3). */
    val stopOutOfPlace: Boolean get() = status != 401 && status != 403 && (ModelGate.stops(reason) || ModelGate.stops(code))

    val action: ErrorAction get() = when {
        status == 400 -> ErrorAction.DROP_AND_REPORT
        status == 401 && code == "invalid_key" -> ErrorAction.STOP_UNTIL_NEXT_LAUNCH
        status == 401 && code == "invalid_token" -> ErrorAction.RENEW_TOKEN
        status == 401 && code == "challenge_invalid" -> ErrorAction.NEW_CHALLENGE
        status == 401 && (code == "attestation_failed" || code == "assertion_failed") -> ErrorAction.CONTINUE_UNATTESTED
        status == 401 -> ErrorAction.STOP
        status == 403 && code == "app_mismatch" -> ErrorAction.NEW_TOKEN
        status == 403 && code == "attestation_required" -> ErrorAction.NEED_ATTESTATION
        status == 403 && code == "contributions_disabled" -> ErrorAction.PAUSE_SHARING
        status == 403 && code == "segment_cap" -> ErrorAction.SEGMENT_CAP
        status == 403 && code == "contributor_revoked" -> ErrorAction.DROP_LOCAL
        status == 403 -> ErrorAction.STOP_THIS_LAUNCH
        status == 404 -> ErrorAction.DROP_LOCAL
        status == 409 -> ErrorAction.CONFLICT
        status == 410 -> ErrorAction.DROP_LOCAL
        status == 413 -> ErrorAction.DROP
        status == 429 -> ErrorAction.BACKOFF
        status == 503 -> ErrorAction.RETRY_NEXT_LAUNCH
        status >= 500 -> ErrorAction.BACKOFF
        else -> ErrorAction.DROP
    }

    override fun toString(): String = "HTTP $status $code"
}

/** A request that did not succeed: an error answer, or no answer ([api] null: offline). */
internal class CloudException(
    val api: ApiError?,
    message: String,
    cause: Throwable? = null,
    /** The API path of the request (`/v1/config`), when known: an error report's stage. */
    val path: String? = null,
) : Exception(message, cause) {
    val offline: Boolean get() = api == null

    /** 28.7: the role of the request's hosts (`api`) and whether more than one was asked; the answer's when it has one. */
    @Volatile var hostRole: String? = api?.hostRole
    @Volatile var fallback: Boolean? = api?.fallback

    /** 28.5: the largest Retry-After any host gave, when every host was unreachable. */
    @Volatile var retryAfterMax: Int? = null

    /** SDK 4.0.5: every host answered with a 2xx that failed this check (the first host's); [api] then
     *  carries its status and the check as its code. */
    @Volatile var check: String? = null

    /** No answer because the system does not let the app use the network (no INTERNET permission). */
    val notPermitted: Boolean get() = cause is ai.quranlab.tajweedformer.NetworkNotPermitted
    /** Worth retrying later. */
    val retryable: Boolean get() = api == null || api.action in setOf(ErrorAction.BACKOFF, ErrorAction.RETRY_NEXT_LAUNCH)
}
