package ai.quranlab.tajweedformer.cloud

import java.io.IOException

/**
 * Quran Lab's hosts: the allow-list, a lease's `base`, and
 * a signed config's `endpoints`. Every host the SDK sends a key, a token or a lease request to passes [allowed].
 */
internal object HostNames {
    /** 28.1: Quran Lab's own domains. */
    val SUFFIXES = listOf("quranlab.ai", "tajweedformer.com", "quran-lab.com")

    /** 28.1, in this order, built into the SDK: the first hosts, then the standby hosts (28.9); the `-a` hosts were added
     *  last, so every earlier name keeps its place. (`web_frame` is the web SDK's role only.) */
    val API = listOf("api.quranlab.ai", "api-b.tajweedformer.com", "api-g.tajweedformer.com", "api-a.tajweedformer.com")
    val MODELS = listOf("cdn.quranlab.ai", "cdn-b.tajweedformer.com", "cdn-g.tajweedformer.com", "cdn-a.tajweedformer.com")

    /** 28.2: a config's list of more entries than this for a role is refused whole. */
    const val MAX_CONFIG_HOSTS = 8

    private val LABEL = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

    /** ASCII lowercase only (a host name is ASCII; anything else stays as it is and fails [allowed]). */
    fun lower(s: String): String = buildString(s.length) { for (c in s) append(if (c in 'A'..'Z') c + 32 else c) }

    /**
     * 28.1: labels of `a-z`, `0-9` and `-` (1 to 63 characters, not starting or ending with `-`), at most 253 characters,
     * and one of [SUFFIXES] or under one on a label boundary. Not an IP literal, a port, user information, a trailing
     * dot or non-ASCII.
     */
    fun allowed(host: String?): Boolean {
        if (host == null || host.length !in 1..253) return false
        val h = lower(host)
        if (!h.split('.').all { LABEL.matches(it) }) return false
        return SUFFIXES.any { h == it || h.endsWith(".$it") }
    }

    /**
     * 28.4: the host (ASCII lowercase) and the path of a lease answer's `base`, or null when it is not one: `https://`,
     * an allowed host, a path that starts and ends with `/`, printable ASCII, at most 511 characters, and no port, user
     * information, query, fragment, backslash, space or `..`.
     */
    fun base(b: String?): Pair<String, String>? {
        if (b == null || b.length !in 9..511 || !b.startsWith("https://") || !b.endsWith("/")) return null
        if (b.any { it.code !in 0x21..0x7e || it in "?#@\\" } || ".." in b) return null
        val rest = b.substring(8)
        val i = rest.indexOf('/')
        val host = rest.substring(0, i)
        if (':' in host || !allowed(host)) return null
        return lower(host) to rest.substring(i)
    }

    /**
     * 28.2: a role's hosts while a config is in force: its `endpoints` list for the role, each entry a host of the
     * allow-list (ASCII lowercase, repeats dropped), which may reorder, disable and add hosts; [builtIn] when the config
     * names none, gives no array, more than [MAX_CONFIG_HOSTS] entries, or nothing that is allowed. [endpoints] is null
     * when no config is in force.
     */
    fun listFor(role: String, builtIn: List<String>, endpoints: Any?): List<String> {
        val e = (endpoints as? Map<*, *>)?.get(role) as? List<*> ?: return builtIn
        if (e.size > MAX_CONFIG_HOSTS) return builtIn
        val out = LinkedHashSet<String>()
        for (h in e) if (h is String && allowed(h)) out.add(lower(h))
        return out.toList().ifEmpty { builtIn }
    }
}

/** 28.3: how one host's answer ends a request, or does not. */
internal enum class AnswerClass { TAKEN, REFUSED, SLOW_DOWN, UNREACHABLE }

/**
 * One role's hosts in force and its sticky host `P` (28.3), in memory for the process. [builtIn] is the SDK's list, or
 * a test build's replacement (a stand-in's `127.0.0.1:port`).
 */
internal class HostRole(val name: String, builtIn: List<String>) {
    val builtIn: List<String> = builtIn.toList()

    init {
        require(this.builtIn.isNotEmpty()) { "a role has at least one host" }
    }

    @Volatile var hosts: List<String> = this.builtIn
        private set
    private var p: String = this.builtIn[0]
    private var since: Long = 0

    /** 28.2, 28.3 item 5: a list that changes starts again at its first host. */
    @Synchronized fun setHosts(list: List<String>) {
        if (list.isEmpty() || list == hosts) return
        hosts = list.toList()
        p = hosts[0]
        since = 0
    }

    /** The hosts a request at [nowMs] asks, in order, and whether it is the probe back to the first host (28.3 item 1). */
    @Synchronized fun order(nowMs: Long): Pair<List<String>, Boolean> {
        if (p != hosts[0] && nowMs - since >= PROBE_MS) return hosts to true
        return (listOf(p) + hosts.filter { it != p }) to false
    }

    /** 28.3 item 5: the host whose answer ended a request becomes `P`; its time is now when it changed or on a probe. */
    @Synchronized fun settle(host: String, nowMs: Long, probe: Boolean) {
        if (host in hosts && (host != p || probe)) {
            p = host
            since = nowMs
        }
    }

    /** `P`, and the time it became preferred (tests). */
    @Synchronized fun preferred(): Pair<String, Long> = p to since

    /** Tests: `P` set as the vectors set it. */
    @Synchronized fun prefer(host: String, sinceMs: Long) {
        p = host
        since = sinceMs
    }

    companion object {
        /** 28.3 item 1: 30 minutes after `P` became preferred, the first host is asked first again. */
        const val PROBE_MS = 1_800_000L
    }
}

/**
 * Thrown by a route's check of a 2xx answer (or a 304) that is not the answer the route asks for (28.3: a config that
 * does not verify, a lease the Core refuses, a challenge without one): that host was unreachable. [failure] is what the
 * request fails with when every host was unreachable and this host was the first; null: the answer itself.
 */
internal class NotTaken(val failure: Throwable? = null,
                        /** SDK 4.0.5: the check the answer failed, a token of the closed set, when it names one. */
                        val check: String? = null) : Exception(failure?.message) {
    override fun fillInStackTrace(): Throwable = this
}

/** The last request of the process that found its first host unreachable (28.7 `lastFailover`). */
internal class Failover(val role: String, val from: String, val to: String?, val reason: String, val status: Int?, val atSec: Long,
                        /** The stage of the request (24.3), or null for one of no stage (an issue report). */
                        val stage: String?,
                        /** SDK 4.0.5: the first host's check when its reason is `invalid_answer`. */
                        val check: String? = null,
                        /** SDK 4.0.5: the operation's chain so far, for the `failover` report. */
                        val chain: List<Map<String, Any?>>? = null) {
    fun map(): Map<String, Any?> = linkedMapOf("role" to role, "from" to from, "to" to to, "reason" to reason, "status" to status, "at" to atSec,
        "check" to check?.takeIf { reason == "invalid_answer" })
}

/** SDK 4.0.5: how one host's answer that was not taken is told in the cause chain (its 24.3 reason, its
 *  status, the platform error's class and code, the check or the server's error). */
internal class Hop(val reason: String, val status: Int? = null, val errorName: String? = null, val errorCode: String? = null)

/** One host's answer to a request of [Endpoints.request]: it ends the request ([value], [cls]), or the host was unreachable. */
internal class HostAnswer<out T> private constructor(val cls: AnswerClass, val value: T?, val failure: Throwable?, val reason: String?,
                                                    val status: Int?, val retryAfter: Int?,
                                                    /** The host was asked (a request went out); false: a path held there (28.11 item 2). */
                                                    val asked: Boolean,
                                                    /** SDK 4.0.5 (40.5): the check a 2xx failed, when it names one. */
                                                    val check: String? = null,
                                                    /** SDK 4.0.5 (40.6): the hop of an answer that was not taken; null: none told. */
                                                    val hop: Hop? = null) {
    companion object {
        /** [asked] false: the answer is a held one (a held 429, 28.11 item 2), given without a request to the host. [hop]:
         *  a refusal or a slow down (40.6: an answer not taken). */
        fun <T> ends(cls: AnswerClass, value: T, asked: Boolean = true, hop: Hop? = null): HostAnswer<T> =
            HostAnswer(cls, value, null, null, null, null, asked, null, hop)

        /** Unreachable: the answer [value] or the error [failure] is the request's when this host was the first and every
         *  host was unreachable; [reason] its 24.3 reason (network, timeout, http, redirect, invalid_answer). [asked] false:
         *  the host was not asked (a path held there), and no `failover` report names it (28.7). */
        fun <T> unreachable(value: T?, failure: Throwable?, reason: String, status: Int?, retryAfter: Int? = null, asked: Boolean = true,
                            check: String? = null, hop: Hop? = null): HostAnswer<T> =
            HostAnswer(AnswerClass.UNREACHABLE, value, failure, reason, status, retryAfter, asked, check, hop)
    }
}

/** What a request across the hosts came to: the answer that ended it ([by] its host), or the first host's when every host
 *  was unreachable ([by] null), the hosts in the order they were taken, and then the largest Retry-After any host gave
 *  (28.5). [requested]: the hosts a request went to (a model file's path held on a host is not asked there, 28.11 item 2). */
internal class Asked<out T>(val answer: HostAnswer<T>, val asked: List<String>, val by: String?, val retryAfterMax: Int?,
                            val requested: List<String> = asked,
                            /** 28.12: the hosts whose attempt was still connecting when the request ended (closed then; 28.12
                             *  item 9 counts each as a request of class `timeout`). */
                            val slower: List<String> = emptyList()) {
    /** 28.7: more than one host was asked (a request went to each). */
    val fallback: Boolean get() = requested.size > 1
}

/**
 * The SDK's endpoint sets (section 28): the `api` and `models` roles, the sticky host of each, the hosts a signed config
 * names while it is in force ([configured]), and one request across a role's hosts ([request]). One per Client (the
 * process's). [origin] makes a host's origin: `https://<host>` (28.1); a test build maps hosts to its stand-ins.
 */
internal class Endpoints(
    val api: HostRole = HostRole("api", HostNames.API),
    val models: HostRole = HostRole("models", HostNames.MODELS),
    private val origin: (String) -> String = { "https://$it" },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The `endpoints` of the config in force, or null when none is in force (28.2). Read at every request's start. */
    @Volatile var configured: () -> Any? = { null }

    /** A request ended on another host after its first host was unreachable (28.7: the silent `<stage>`, `failover`). */
    @Volatile var onFailover: (Failover) -> Unit = {}

    /** 34.6: where the counts of each model request to a `models` host go (the Client's telemetry); null: nowhere. */
    @Volatile var meter: ModelHostMeter? = null

    /** 28.11 items 2 and 3: the holds of model files per path and host (the Client's, kept across restarts); null: none. */
    @Volatile var holds: RouteHolds? = null

    /** 34.9.1 `offline` (SDK 4.0.5): whether the device has no network now (Android: no active network). */
    @Volatile var offline: () -> Boolean = { false }

    /** One model request to [host] for [path] (the URL's path): measured (34.6) and held (28.11 item 2), or null (then
     *  nothing holds it, and the request goes out). [sent]: the request went out to the host. */
    fun tap(host: String, path: String?, lastByte: (String) -> Unit = {}, sent: () -> Unit = {}, onFail: (String) -> Unit = {}): HostTap? {
        val m = meter
        val h = holds
        if (m == null && (h == null || path == null)) return null
        return HostTap(m, host, lastByte, h, path?.let { RouteHolds.modelKey(host, it) }, sent, offline, onFail)
    }

    @Volatile var lastFailover: Failover? = null
        private set

    fun originOf(host: String): String = origin(host)

    fun now(): Long = clock()

    /** The lists in force now (28.2): the config's while it is in force, else the built-in ones. */
    fun refresh() {
        val ep = try { configured() } catch (_: Exception) { null }
        for (r in listOf(api, models)) r.setHosts(HostNames.listFor(r.name, r.builtIn, ep))
    }

    /** 28.7, 25.3: the host each role's next request goes to first, and the last failover. */
    fun diagnosis(): Map<String, Any?> {
        refresh()
        val now = clock()
        return linkedMapOf("api" to api.order(now).first[0], "models" to models.order(now).first[0], "lastFailover" to lastFailover?.map())
    }

    /**
     * One request of 28.3 on [role]: `P` first, then the others in list order (the first host first at the probe), with
     * [first] (a lease base's host that is not one of the role's, 28.4) before them all. Each host is given to [ask] at
     * once after the one before it was unreachable; the first answer that is taken, refused or a slow down ends the
     * request and its host becomes `P`. [stage] names the request in the `failover` report.
     *
     * Contract 28.12 (SDK 4.0.5): with [attempt] (a host's connection for this request, opened and not connected), the
     * hosts' connects are raced ([hedged]): a slow host is never cut, the next starts beside it after 5 s, and [ask] is
     * given the host that connected first, whose connection the transport takes ([ConnectHandoff]). [attempt] gives null
     * for a host the request answers without a connection (a path held there, 28.11 item 2): [ask] is asked at once.
     * Without [attempt] (a request that cannot be raced: a body file, a stand-in transport), one host at a time.
     */
    fun <T> request(role: HostRole, stage: String?, first: String? = null, attempt: ((host: String, origin: String) -> Preconnected?)? = null,
                    ask: (host: String, origin: String) -> HostAnswer<T>): Asked<T> {
        refresh()
        val (order0, probe) = role.order(clock())
        val order = if (first != null && first !in role.hosts) listOf(first) + order0 else order0
        if (attempt != null) return hedged(role, stage, order, probe, attempt, ask)
        val asked = ArrayList<String>()
        val requested = ArrayList<String>()
        var head: HostAnswer<T>? = null
        var retryAfter: Int? = null
        // 40.6: every answer not taken is a hop of this thread's operation, and of this request's own chain (its failover
        // report's when no operation records them)
        val own = OpChain.Recorder()
        fun told(h: String, a: HostAnswer<T>) {
            val hop = a.hop ?: return
            if (!a.asked || stage == null) return
            val m = OpChain.hop(stage, hop.reason, role.name, h, hop.status, hop.errorName, hop.errorCode)
            own.add(m)
            OpChain.current()?.add(m)
        }
        fun chain() = OpChain.current()?.chain() ?: own.chain()
        for (h in order) {
            asked += h
            val a = ask(h, origin(h))
            if (a.asked) requested += h
            if (a.cls != AnswerClass.TAKEN) told(h, a)
            if (a.cls != AnswerClass.UNREACHABLE) {
                role.settle(h, clock(), probe)
                // 28.7: a report needs the first host asked and the host it ended on asked (not a held 429's answer)
                head?.let { f ->
                    failedOver(Failover(role.name, asked[0], h, f.reason ?: "network", f.status, clock() / 1000, stage, f.check, chain()),
                        report = f.asked && a.asked)
                }
                return Asked(a, asked, h, null, requested)
            }
            if (head == null) head = a
            a.retryAfter?.let { r -> retryAfter = maxOf(retryAfter ?: 0, r) }
        }
        val f = head!!
        failedOver(Failover(role.name, asked[0], null, f.reason ?: "network", f.status, clock() / 1000, stage, f.check, chain()))
        return Asked(f, asked, null, retryAfter, requested)
    }

    /**
     * 28.12: one request whose hosts' connects are raced ([HedgedConnects], [HedgePlan]). Each host that connects carries
     * the request in turn through [ask] (the transport takes its connection); a host that failed to connect is read
     * through [ask] too, so its 24.3 reason, its counts and its hop are the request code's own. The request ends on the
     * first answer that is taken, refused or a slow down; it is unreachable when every host was (the first host's answer
     * describes it, 28.3 item 4). Every host started is asked (`fallback`, 28.12 item 8); the first host's failover reason
     * is `connect_timeout` when it had no answer.
     */
    private fun <T> hedged(role: HostRole, stage: String?, order: List<String>, probe: Boolean,
                           attempt: (host: String, origin: String) -> Preconnected?, ask: (host: String, origin: String) -> HostAnswer<T>): Asked<T> {
        val plan = HedgePlan(order, SlowConnect.hedgeMs, SlowConnect.budgetMs)
        val answers = HashMap<String, HostAnswer<T>>()
        var retryAfter: Int? = null
        val own = OpChain.Recorder()
        fun told(h: String, a: HostAnswer<T>) {
            val hop = a.hop ?: return
            if (!a.asked || stage == null) return
            val m = OpChain.hop(stage, hop.reason, role.name, h, hop.status, hop.errorName, hop.errorCode)
            own.add(m)
            OpChain.current()?.add(m)
        }
        fun chain() = OpChain.current()?.chain() ?: own.chain()
        val race = HedgedConnects(plan, { h -> attempt(h, origin(h)) })
        // a host whose answer came without a request (a path held there, 28.11 item 2) is not asked (28.7)
        val notAsked = HashSet<String>()
        var ended: Pair<String, HostAnswer<T>>? = null
        try {
            loop@ while (true) {
                val step = race.next()
                val (h, a) = when (step) {
                    is HedgedConnects.Step.Over -> break@loop
                    is HedgedConnects.Step.Failed -> step.host to ConnectHandoff.with(Preconnected.failed(step.error)) { ask(step.host, origin(step.host)) }
                    is HedgedConnects.Step.Carry -> step.host to ConnectHandoff.with(step.attempt) { ask(step.host, origin(step.host)) }
                    is HedgedConnects.Step.Direct -> step.host to ask(step.host, origin(step.host))
                }
                if (!a.asked) notAsked += h
                if (a.cls != AnswerClass.TAKEN) told(h, a)
                if (a.cls != AnswerClass.UNREACHABLE) {
                    ended = h to a
                    break@loop
                }
                answers[h] = a
                a.retryAfter?.let { r -> retryAfter = maxOf(retryAfter ?: 0, r) }
                if (step !is HedgedConnects.Step.Failed) race.unreachable(h, a.reason ?: "network")
            }
        } finally {
            race.close()
        }
        val asked = plan.attempts.keys.toList()
        val requested = asked.filter { it !in notAsked }
        val head = answers[order[0]]
        ended?.let { (h, a) ->
            role.settle(h, clock(), probe)
            if (h != order[0]) {
                failedOver(Failover(role.name, order[0], h, head?.reason ?: "connect_timeout", head?.status, clock() / 1000, stage, head?.check, chain()),
                    report = (head?.asked ?: true) && a.asked)
            }
            return Asked(a, asked, h, null, requested, race.slower)
        }
        val f = head ?: answers.values.firstOrNull() ?: HostAnswer.unreachable(null, ConnectTimeout(SlowConnect.budgetMs), "connect_timeout", null)
        failedOver(Failover(role.name, order[0], null, f.reason ?: "network", f.status, clock() / 1000, stage, f.check, chain()))
        return Asked(f, asked, null, retryAfter, requested, race.slower)
    }

    /** The host that ended a model file's attempts (28.4: each resume of 16.2 on the next host) becomes `P`. */
    fun settled(role: HostRole, host: String, probe: Boolean) = role.settle(host, clock(), probe)

    /**
     * A request whose first host was unreachable: noted for diagnose(), and when another host ended it ([Failover.to]),
     * the silent `failover` report of its stage. [report] false: the first host, or the host the request ended on, was not
     * asked (a model file's path held there, 28.11 item 2), and no report goes out (28.7: both were asked).
     */
    fun failedOver(f: Failover, report: Boolean = true) {
        lastFailover = f
        if (report && f.to != null && f.stage in FAILOVER_STAGES) try { onFailover(f) } catch (_: Exception) {}
    }

    companion object {
        /** 28.7: the stages whose requests go to a host of 28.1, each with its silent `failover` report. */
        val FAILOVER_STAGES = setOf("config", "register", "attest", "lease", "manifest", "download", "sharing", "events")

        /**
         * A Client's endpoints: the built-in sets, or, for a test build's API URL (a stand-in), that one `api` host and the
         * built-in `models` set.
         */
        @JvmStatic
        fun of(apiUrl: String, clock: () -> Long = System::currentTimeMillis): Endpoints {
            val u = apiUrl.trimEnd('/')
            if (u == QuranLabApi.DEFAULT_API) return Endpoints(clock = clock)
            val name = u.substringAfter("://")
            return Endpoints(HostRole("api", listOf(name)), origin = { h -> if (h == name) u else "https://$h" }, clock = clock)
        }

        /** A test build's hosts: each role's names, and where each name is reached (28.1: a test build may replace them). */
        @JvmStatic
        fun mapped(api: List<String>, models: List<String>, origins: Map<String, String>, clock: () -> Long = System::currentTimeMillis): Endpoints =
            Endpoints(HostRole("api", api), HostRole("models", models), { h -> origins[h] ?: "https://$h" }, clock)
    }
}

/**
 * Contract 28.12 (SDK 4.0.5): the hedged connect of one request, as a plan of what to do at each event, with
 * no thread and no clock of its own: the vectors replay it on theirs (`endpoints_40.json` `hedges`, kind `connect`), and
 * [HedgedConnects] runs it on the network. Times are ms from the request's start.
 *
 * - The order's first host starts at once ([begin]); while no attempt carries the request, the next host starts at once
 *   when an attempt ends unreachable, and [hedgeMs] after the last start ([due]).
 * - An attempt that started is never ended for being slow: it connects, fails, or the budget ends it.
 * - The first attempt that connects carries the request ([Act.Send]); one that connects while another carries is held,
 *   and carries next if the carrier's answer is unreachable ([unreachable]).
 * - The budget: no start and no connect after [budgetMs] from the start, or [hedgeMs] after the last host's start when
 *   later ([deadline]); what is still connecting then is unreachable, `connect_timeout` ([Act.TimedOut]).
 */
internal class HedgePlan(val order: List<String>, private val hedgeMs: Long, private val budgetMs: Long) {
    enum class State { CONNECTING, HELD, CARRYING, DONE }

    class Attempt(val host: String, val startedAt: Long) {
        var state = State.CONNECTING
        var connectedAt: Long? = null
        /** Its 24.3 reason once it is over unreachable. */
        var reason: String? = null
    }

    sealed class Act {
        class Start(val host: String) : Act()
        class Send(val host: String) : Act()
        /** The budget ended this attempt while it was connecting. */
        class TimedOut(val host: String) : Act()
        /** No attempt is left: the request is unreachable on every host. */
        object End : Act()
    }

    /** Every attempt started, in the order they started. */
    val attempts = LinkedHashMap<String, Attempt>()
    private var nextIndex = 0
    private var lastStart = 0L
    var ended = false
        private set

    private fun carrying() = attempts.values.any { it.state == State.CARRYING }

    private fun start(now: Long): Act {
        val h = order[nextIndex++]
        attempts[h] = Attempt(h, now)
        lastStart = now
        return Act.Start(h)
    }

    fun begin(now: Long = 0): List<Act> = listOf(start(now))

    /** The budget's end once the order's last host has started; null before (every host starts before the request can
     *  end at the budget). */
    fun deadline(): Long? = if (nextIndex < order.size) null else maxOf(budgetMs, lastStart + hedgeMs)

    private fun pastBudget(now: Long) = deadline()?.let { now >= it } ?: false

    /** When [due] has something to do: the next start (while nothing carries) or the budget's end; null: nothing. */
    fun nextDue(): Long? {
        if (ended) return null
        val hedge = if (nextIndex < order.size && !carrying()) lastStart + hedgeMs else null
        return listOfNotNull(hedge, deadline()).minOrNull()
    }

    fun due(now: Long): List<Act> {
        if (ended) return emptyList()
        val d = deadline()
        if (d != null && now >= d) {
            val out = ArrayList<Act>()
            for (a in attempts.values) if (a.state == State.CONNECTING) {
                a.state = State.DONE
                a.reason = "connect_timeout"
                out += Act.TimedOut(a.host)
            }
            if (!carrying()) {
                ended = true
                out += Act.End
            }
            return out
        }
        if (nextIndex < order.size && !carrying() && now >= lastStart + hedgeMs) return listOf(start(now))
        return emptyList()
    }

    /** [h]'s connect finished at [now]. Empty when it is no longer wanted (the caller closes it). */
    fun connected(h: String, now: Long): List<Act> {
        val a = attempts[h] ?: return emptyList()
        if (ended || a.state != State.CONNECTING) return emptyList()
        a.connectedAt = now
        if (carrying()) {
            a.state = State.HELD
            return emptyList()
        }
        a.state = State.CARRYING
        return listOf(Act.Send(h))
    }

    /** Whether [h] is held: connected, waiting to carry. */
    fun held(h: String): Boolean = attempts[h]?.state == State.HELD

    /** [h] failed to connect at [now] ([reason]: 24.3's). */
    fun failed(h: String, now: Long, reason: String): List<Act> {
        val a = attempts[h] ?: return emptyList()
        if (ended || a.state == State.DONE) return emptyList()
        a.state = State.DONE
        a.reason = reason
        return afterUnreachable(now)
    }

    /** The carrier [h]'s answer was unreachable (28.12 item 5). */
    fun unreachable(h: String, now: Long, reason: String): List<Act> = failed(h, now, reason)

    /** The request ended on an answer: nothing more starts or carries. */
    fun finish() {
        ended = true
    }

    private fun afterUnreachable(now: Long): List<Act> {
        if (carrying()) return emptyList()
        attempts.values.filter { it.state == State.HELD }.minByOrNull { it.connectedAt ?: Long.MAX_VALUE }?.let {
            it.state = State.CARRYING
            return listOf(Act.Send(it.host))
        }
        if (nextIndex < order.size && !pastBudget(now)) return listOf(start(now))
        if (attempts.values.none { it.state == State.CONNECTING }) {
            ended = true
            return listOf(Act.End)
        }
        return emptyList()
    }
}

/**
 * Contract 28.12 on the network: runs a [HedgePlan], each attempt's connect on a thread of its own ([open] makes the
 * host's connection for the request; nothing of the request is sent), and gives the request's thread what to do next
 * ([next]): carry the request on a connected host, or read a host's failure through the request's own code. [close]
 * closes every attempt the request did not use and names those that were still connecting (28.12 item 9: they count
 * as `timeout`).
 */
internal class HedgedConnects(
    private val plan: HedgePlan,
    private val open: (host: String) -> Preconnected?,
    private val abort: HttpAbort? = HttpAbort.current(),
    private val budgetMs: Long = SlowConnect.budgetMs,
) : AutoCloseable {
    sealed class Step {
        class Carry(val host: String, val attempt: Preconnected) : Step()
        class Failed(val host: String, val error: IOException) : Step()
        /** A host the request answers without a connection (a path held there): asked at once, then [unreachable] or the end. */
        class Direct(val host: String) : Step()
        object Over : Step()
    }

    private val t0 = System.nanoTime()
    private fun now(): Long = (System.nanoTime() - t0) / 1_000_000
    private val events = java.util.concurrent.LinkedBlockingQueue<Pair<String, Any>>()
    private val made = java.util.concurrent.ConcurrentHashMap<String, Preconnected>()
    private val steps = ArrayDeque<Step>()
    @Volatile private var closed = false
    // SDK 4.1.0: everything [init]'s first connect thread can touch is set before [init] starts it. Declared below it
    // (4.0.5), a connect that ended before the constructor ran on met a null lock: a NullPointerException on a daemon
    // thread, which ends an Android app (a developer's crash report)
    private val lock = Any()
    private val slowerHosts = ArrayList<String>()
    @Volatile private var abortTold = false

    init {
        apply(plan.begin(0))
    }

    private fun apply(acts: List<HedgePlan.Act>) {
        for (a in acts) when (a) {
            is HedgePlan.Act.Start -> launch(a.host)
            is HedgePlan.Act.Send -> made.remove(a.host)?.let { steps.addLast(Step.Carry(a.host, it)) }
            is HedgePlan.Act.TimedOut -> {
                made.remove(a.host)?.close()
                steps.addLast(Step.Failed(a.host, ConnectTimeout(budgetMs)))
            }
            HedgePlan.Act.End -> {}
        }
    }

    private fun launch(h: String) {
        val p = try {
            open(h) ?: run {
                steps.addLast(Step.Direct(h))
                return
            }
        } catch (e: IOException) {
            events.put(h to e)
            return
        } catch (e: RuntimeException) {
            events.put(h to IOException(e.message, e))
            return
        }
        made[h] = p
        Thread({
            val r: Any = try {
                ai.quranlab.tajweedformer.permitted { p.connect() }
                p
            } catch (e: java.net.SocketTimeoutException) {
                // the platform's bound per address (28.12 item 7) ended the host's connect
                ConnectTimeout(SlowConnect.ADDRESS_MS.toLong(), e)
            } catch (e: IOException) {
                e
            } catch (e: RuntimeException) {
                IOException(e.message, e)
            }
            // a connection made after the request ended (or was ended) is closed at once, never left open
            synchronized(lock) {
                if (closed && r is Preconnected) r.close() else events.put(h to r)
            }
        }, "tajweedformer-connect-race").apply { isDaemon = true }.also { t ->
            t.start()
            startedForTests?.invoke(t)
        }
    }

    /** What the request does next: blocks until a host carries it, a host failed, or nothing is left. */
    fun next(): Step {
        while (true) {
            if (abort?.aborted == true && !abortTold) {
                // the app's thread ended the request (its abort closed every attempt): the request fails as ended, never
                // as a host that did not answer
                abortTold = true
                closeAll()
                steps.clear()
                return Step.Failed(plan.attempts.keys.first(), IOException("the request was ended"))
            }
            steps.removeFirstOrNull()?.let { return it }
            if (plan.ended || closed) return Step.Over
            val due = plan.nextDue()
            // nothing to wait for (no connect in flight, nothing due): the request has no host left
            if (due == null && plan.attempts.values.none { it.state == HedgePlan.State.CONNECTING }) return Step.Over
            val wait = due?.let { it - now() }
            abort?.inFlight { closeAll() }
            val ev = try {
                when {
                    wait == null -> events.poll(1_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                    wait <= 0 -> events.poll()
                    else -> events.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            } finally {
                abort?.inFlight(null)
            }
            if (ev == null) {
                if (due != null && now() >= due) apply(plan.due(now()))
                continue
            }
            val (h, r) = ev
            if (r is Preconnected) {
                val acts = plan.connected(h, now())
                // connected while not wanted (another carried and the request ended, or the budget took it): closed
                if (acts.isEmpty() && !plan.held(h)) {
                    made.remove(h)
                    r.close()
                }
                apply(acts)
            } else {
                val e = r as IOException
                if (plan.attempts[h]?.state == HedgePlan.State.DONE) continue // ended already (the budget, a close)
                made.remove(h)?.close()
                steps.addLast(Step.Failed(h, e))
                apply(plan.failed(h, now(), reasonOf(e)))
            }
        }
    }

    /** The carrier [h]'s answer (or a [Step.Direct] host's) was unreachable ([reason]: 24.3's): a held host carries
     *  next, or the next one starts. */
    fun unreachable(h: String, reason: String) {
        apply(plan.unreachable(h, now(), reason))
    }

    /** The hosts whose attempt was still connecting when the request ended (closed now). */
    val slower: List<String> get() = slowerHosts

    private fun closeAll() {
        synchronized(lock) { closed = true }
        for ((_, p) in made) p.close()
    }

    override fun close() {
        slowerHosts += plan.attempts.values.filter { it.state == HedgePlan.State.CONNECTING }.map { it.host }
        plan.finish()
        closeAll()
        made.clear()
        // connections that were made but not read yet
        while (true) {
            val (_, r) = events.poll() ?: break
            (r as? Preconnected)?.close()
        }
    }

    companion object {
        /** A test's hook on each connect thread just started (on the thread that started it, the constructor's for the
         *  first host): it may wait for that thread, so a connect that ends during the construction is not left to luck. */
        @Volatile internal var startedForTests: ((Thread) -> Unit)? = null

        /** 24.3's reason of an attempt that did not connect. */
        fun reasonOf(e: Throwable): String = when {
            ErrorRules.connectTimedOut(e) -> "connect_timeout"
            ErrorRules.timedOut(e) -> "timeout"
            else -> "network"
        }
    }
}
