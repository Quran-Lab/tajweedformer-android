package ai.quranlab.tajweedformer.cloud

/**
 * Contract section 37 (`sdk_4.0.0/API_40.md`, SDK 4.0.5): every API request an install makes, counted per host and
 * route (`api`), and the seconds from the app's first ask for a model to a model ready to take (`ready`). The reference
 * is `tools/api40.py`; `ApiVectorsTest` replays `vectors/api_40.json` through this file and the telemetry store.
 */
internal object ApiCounts {
    /**
     * The hold switch of 37.6 item 1: off, `api` and `ready` are counted and kept, never sent (the body is a closed
     * object: a field the server does not take refuses the whole delta). On: qlab-api takes both since 2026-11-23
     * 13:55Z (4757fd5, checked live).
     */
    @Volatile @JvmField var send: Boolean = true

    /** 37.4: at most 12 (host, route) pairs a UTC day, and 4 distinct (to, why) per entry. */
    const val MAX_PAIRS = 12
    const val MAX_MOVES = 4

    /** 37.3 item 3: `total_ms` and `connect_ms`, 9 buckets: under 50, each bound up to the next, 5000 or more. */
    val MS_BOUNDS = doubleArrayOf(50.0, 100.0, 200.0, 300.0, 500.0, 1000.0, 2000.0, 5000.0)

    /** 37.5 item 4: `ready`'s seconds, read as `total_ms` reads its bounds. */
    val S_BOUNDS = doubleArrayOf(1.0, 2.0, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0)

    /** The bucket of [v]: the first bound it is under, else the last; a time equal to a bound goes above it. */
    fun bucket(v: Double, bounds: DoubleArray): Int {
        for (i in bounds.indices) if (v < bounds[i]) return i
        return bounds.size
    }

    /**
     * 37.3 item 4, Android: `HttpURLConnection` says nothing of its connection, so its `connect()` is timed: on a pooled
     * connection it returns without a handshake. Under this many ms is `reused`, anything longer `new_conn` with that time
     * (DNS, TCP and TLS together).
     */
    const val REUSED_UNDER_MS = 2.0
}

/** 37.2: what an API request is for, or null for one not counted (`/v1/origin-check`, `/v1/sdk/latest`, any other). */
internal object ApiRoutes {
    val ALL = listOf("config", "challenge", "attest", "assert", "register", "lease", "events", "issues", "sharing")
    private val EXACT = mapOf(
        "GET /v1/config" to "config", "GET /v1/attest/challenge" to "challenge", "POST /v1/attest" to "attest",
        "POST /v1/attest/assert" to "assert", "POST /v1/register" to "register", "POST /v1/model-key" to "lease",
        "POST /v1/events" to "events", "POST /v1/issues" to "issues")
    private val SHARING = listOf("/v1/uploads", "/v1/contributions")

    fun of(method: String, path: String): String? {
        val p = path.substringBefore('?')
        EXACT["${method.uppercase()} $p"]?.let { return it }
        if (SHARING.any { p == it || p.startsWith("$it/") }) return "sharing"
        return null
    }
}

/**
 * 37.3 item 2: how an API answer is read (28.3 item 3) and classed, by 34.9.1's classes ([FailClass], the mapper of
 * `hosts` too). [status] null: no status came, and [noStatus] is its class (one of the first six).
 */
internal object ApiClass {
    enum class Reading { TAKEN, REFUSAL, SLOW_DOWN, UNREACHABLE }

    /** (how 28.3 reads it, its class or null when taken). */
    fun of(route: String, status: Int?, taken: Boolean = true, apiError: Boolean = false, conditional: Boolean = false, cut: Boolean = false,
           noStatus: String = "no_answer"): Pair<Reading, String?> {
        if (status == null) return Reading.UNREACHABLE to (noStatus.takeIf { it in FailClass.KEYS.take(6) } ?: "no_answer")
        if (status in 200..299) {
            if (cut) return Reading.UNREACHABLE to "cut"
            return if (taken) Reading.TAKEN to null else Reading.UNREACHABLE to "bad_body"
        }
        if (status == 304 && route == "config" && conditional && taken) return Reading.TAKEN to null
        val cls = FailClass.ofStatus(status) ?: "http_3xx"
        if (status == 429) return Reading.SLOW_DOWN to cls
        if (status in 400..499 && apiError) return Reading.REFUSAL to cls
        return Reading.UNREACHABLE to cls
    }
}

/**
 * One API request as it ended (37.3): its class ([cls], null when taken), its time from sent to the whole answer read
 * ([totalMs], null without one: no status, a cut body, a cancel), whether its connection was [reused] (null: the
 * platform cannot tell), a new connection's time ([connectMs]), and its HTTP version ([proto]: `h1`, `h2`, `h3` or null).
 */
internal class ApiRequest(val cls: String?, val totalMs: Double?, val reused: Boolean?, val connectMs: Double?, val proto: String?)

/** Where the API requests' counts go (37): the Client's [Telemetry]. */
internal interface ApiMeter {
    /** One request of [route] that ended on [host]. */
    fun api(host: String, route: String, r: ApiRequest)

    /** 37.3 item 6: a request of [route] left [from] for [to], for [why] (its class). */
    fun apiMove(from: String, route: String, to: String, why: String)

    /** 37.5: the process's first ask for a model ended: ready after [seconds] ([first]: the install's first launch), or
     *  not ready ([seconds] null: failed or cancelled). */
    fun ready(first: Boolean, seconds: Double?)
}

/** One (host, route) of a day (37.4). */
internal class ApiEntry {
    var requests = 0
    val fail = LinkedHashMap<String, Int>()
    val total = IntArray(ApiCounts.MS_BOUNDS.size + 1)
    var newConn = 0
    var reused = 0
    val connect = IntArray(ApiCounts.MS_BOUNDS.size + 1)
    val proto = IntArray(FailClass.PROTO_KEYS.size)
    val moves = LinkedHashMap<Pair<String, String>, Int>()

    fun add(r: ApiRequest) {
        requests++
        r.cls?.let { c -> if (c in FailClass.KEYS) fail[c] = (fail[c] ?: 0) + 1 }
        r.totalMs?.let { total[ApiCounts.bucket(maxOf(0.0, it), ApiCounts.MS_BOUNDS)]++ }
        when (r.reused) {
            true -> reused++
            false -> {
                newConn++
                r.connectMs?.let { connect[ApiCounts.bucket(maxOf(0.0, it), ApiCounts.MS_BOUNDS)]++ }
            }
            null -> {}
        }
        r.proto?.let { p -> FailClass.PROTO_KEYS.indexOf(p).takeIf { it >= 0 }?.let { proto[it]++ } }
    }

    fun json(host: String, route: String, dayFirst: Boolean): Map<String, Any?> {
        fun cap(n: Int) = n.coerceIn(0, 10_000_000)
        return linkedMapOf(
            "host" to host, "route" to route, "requests" to cap(requests),
            "fail" to FailClass.KEYS.mapNotNull { k -> fail[k]?.takeIf { it > 0 }?.let { k to cap(it) } }.toMap(LinkedHashMap()),
            "total_ms" to total.map { cap(it) }, "new_conn" to cap(newConn), "reused" to cap(reused), "connect_ms" to connect.map { cap(it) },
            "proto" to FailClass.PROTO_KEYS.withIndex().filter { proto[it.index] > 0 }.associate { it.value to cap(proto[it.index]) },
            "moves" to moves.entries.map { (k, n) -> linkedMapOf("to" to k.first, "why" to k.second, "n" to cap(n)) },
            "day_first" to if (dayFirst) 1 else 0)
    }

    fun toStore(key: String): Map<String, Any?> = linkedMapOf("key" to key, "requests" to requests, "fail" to LinkedHashMap(fail),
        "total" to total.toList(), "new_conn" to newConn, "reused" to reused, "connect" to connect.toList(), "proto" to proto.toList(),
        "moves" to moves.entries.map { (k, n) -> listOf(k.first, k.second, n) })

    companion object {
        fun fromStore(o: Map<*, *>): Pair<String, ApiEntry>? {
            val key = o["key"] as? String ?: return null
            val e = ApiEntry()
            fun n(k: String) = (o[k] as? Number)?.toInt() ?: 0
            fun ints(k: String, dst: IntArray) = (o[k] as? List<*>)?.forEachIndexed { i, v -> if (i < dst.size) dst[i] = (v as? Number)?.toInt() ?: 0 }
            e.requests = n("requests"); e.newConn = n("new_conn"); e.reused = n("reused")
            (o["fail"] as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is Number) e.fail[k] = v.toInt() }
            ints("total", e.total); ints("connect", e.connect); ints("proto", e.proto)
            (o["moves"] as? List<*>)?.forEach { x ->
                (x as? List<*>)?.let { l ->
                    val to = l.getOrNull(0) as? String
                    val why = l.getOrNull(1) as? String
                    val n = (l.getOrNull(2) as? Number)?.toInt()
                    if (to != null && why != null && n != null) e.moves[to to why] = n
                }
            }
            return key to e
        }

        /** The key a day keeps an entry under. */
        fun key(host: String, route: String) = "$host $route"
    }
}

/** 37.5: a day's `ready`. */
internal class ReadyCounts {
    val first = IntArray(ApiCounts.S_BOUNDS.size + 1)
    val later = IntArray(ApiCounts.S_BOUNDS.size + 1)
    var notReady = 0

    val isEmpty: Boolean get() = first.all { it == 0 } && later.all { it == 0 } && notReady == 0

    fun add(firstLaunch: Boolean, seconds: Double?) {
        if (seconds == null) notReady++ else (if (firstLaunch) first else later)[ApiCounts.bucket(maxOf(0.0, seconds), ApiCounts.S_BOUNDS)]++
    }

    fun json(dayFirst: Boolean): Map<String, Any?> {
        fun cap(n: Int) = n.coerceIn(0, 10_000_000)
        return linkedMapOf("first" to first.map { cap(it) }, "later" to later.map { cap(it) }, "not_ready" to cap(notReady), "day_first" to if (dayFirst) 1 else 0)
    }

    fun toStore(): Map<String, Any?> = linkedMapOf("first" to first.toList(), "later" to later.toList(), "not_ready" to notReady)

    companion object {
        fun fromStore(o: Map<*, *>): ReadyCounts {
            val r = ReadyCounts()
            (o["first"] as? List<*>)?.forEachIndexed { i, v -> if (i < r.first.size) r.first[i] = (v as? Number)?.toInt() ?: 0 }
            (o["later"] as? List<*>)?.forEachIndexed { i, v -> if (i < r.later.size) r.later[i] = (v as? Number)?.toInt() ?: 0 }
            r.notReady = (o["not_ready"] as? Number)?.toInt() ?: 0
            return r
        }
    }
}

/**
 * 37.5 item 1: the clock of the app's first ask for a model in this process (`client.model()`, `prefetch()`), from the
 * ask to a model ready to take, or to the ask's failure or cancel. One count per process.
 */
internal object ReadyClock {
    private val asked = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Monotonic seconds. Tests replace it. */
    @Volatile @JvmField var now: () -> Double = { System.nanoTime() / 1e9 }

    /** The first ask's start, when this is the process's first ask, else null. */
    fun begin(): Double? = if (asked.compareAndSet(false, true)) now() else null

    /** Tests: as if no ask was made in this process. */
    fun forgetForTests() = asked.set(false)
}
