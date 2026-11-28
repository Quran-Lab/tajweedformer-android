package ai.quranlab.tajweedformer.cloud

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Contract 34.9.1 (`STEERING_40.md`, SDK 4.0.4, shipped by Android in 4.0.5) and 37.3 item 2 (`API_40.md`): why a
 * request failed, one class, the first row of the table that fits. The one mapper of the SDK, for the `hosts` of model
 * downloads and the `api` of API calls alike (37.8 item 1).
 */
internal object FailClass {
    /** The server's order: a class is only ever added at the end. */
    val KEYS = listOf("offline", "dns", "connect", "tls", "timeout", "no_answer", "http_3xx", "http_403", "http_404", "http_429",
        "http_4xx", "http_503", "http_5xx", "cut", "bad_body")

    /** `proto`'s versions. */
    val PROTO_KEYS = listOf("h1", "h2", "h3")

    /**
     * A request that ended with no status, by the platform's failure [x]: `offline` when the device had no network
     * then ([offline]: Android's `ConnectivityManager.activeNetwork` is null), `dns` (`UnknownHostException`), `tls`
     * (`SSLException`), `timeout` (`SocketTimeoutException`, or 28.3 item 6's 5 s bound on TCP and TLS), `connect`
     * (`ConnectException`, `NoRouteToHostException`, another `SocketException` before the status), else `no_answer`.
     */
    fun noStatus(x: Throwable?, offline: Boolean): String {
        if (offline) return "offline"
        var c: Throwable? = x
        var depth = 0
        while (c != null && depth < 8) {
            when (c) {
                // 28.12: a connect that had not finished at its bound (another host carried the request, or the budget)
                is ConnectTimeout -> return "timeout"
                is UnknownHostException -> return "dns"
                is SSLException -> return "tls"
                is SocketTimeoutException -> return "timeout"
                is ConnectException, is NoRouteToHostException -> return "connect"
                is SocketException -> return "connect"
            }
            if (c is IOException && c.message?.startsWith("no connection within") == true) return "timeout"
            c = c.cause
            depth++
        }
        return "no_answer"
    }

    /** A request that got [status] and was not taken: its `http_` class, or null for a 2xx (taken, or `bad_body`/`cut`). */
    fun ofStatus(status: Int): String? = when (status) {
        in 200..299 -> null
        403 -> "http_403"
        404 -> "http_404"
        429 -> "http_429"
        503 -> "http_503"
        in 400..499 -> "http_4xx"
        in 500..599 -> "http_5xx"
        else -> "http_3xx"
    }

    /** `proto`'s version of a protocol as [ai.quranlab.tajweedformer.HttpResponse.protocolOf] names it, or null. */
    fun proto(protocol: String?): String? = when (protocol?.lowercase()) {
        "http/1.1", "http/1.0", "http_1_1", "http_1_0" -> "h1"
        "h2", "http_2", "h2_prior_knowledge" -> "h2"
        "h3", "http_3", "quic" -> "h3"
        else -> null
    }
}
