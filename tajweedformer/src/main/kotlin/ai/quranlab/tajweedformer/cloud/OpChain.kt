package ai.quranlab.tajweedformer.cloud

/**
 * Contract 40.6 (SDK 4.0.5, `tools/attest40.py` `hop` and `chain`): the cause chain of an operation (a lease attempt with
 * its token, challenge and attest; a config refresh). A hop is every answer of a Quran Lab host that was not taken
 * (unreachable, a refusal, a slow down; one per host asked, recorded by [Endpoints.request]) and every failure of the
 * platform's attestation (Key Attestation, Play Integrity, recorded where it fails). A report carries the last
 * [MAX] hops of the operation its cause ended, in the order they happened, as `error.chain`; a host is `first` (under
 * quranlab.ai) or `standby`, never a name.
 *
 * The operation's hops are kept per thread: [begin] where an operation starts, [end] where it ends; a request made on a
 * thread with no operation records nothing beyond its own [Failover].
 */
internal object OpChain {
    const val MAX = 8

    /** The hops of one operation, as 40.6 objects (snake_case, each value through 24.2's pattern). */
    class Recorder {
        private val hops = ArrayList<Map<String, Any?>>()

        @Synchronized fun add(h: Map<String, Any?>?) {
            h ?: return
            hops += h
            while (hops.size > 4 * MAX) hops.removeAt(0)
        }

        /** The last [MAX] hops, or null when there is none. */
        @Synchronized fun chain(): List<Map<String, Any?>>? = hops.takeLast(MAX).ifEmpty { null }
    }

    private val current = ThreadLocal<Recorder?>()

    /** Starts an operation on this thread; returns its recorder and the one it replaced (for [end]). */
    fun begin(): Pair<Recorder, Recorder?> {
        val before = current.get()
        val r = Recorder()
        current.set(r)
        return r to before
    }

    /** The operation [begin] started ended: the recorder before it is this thread's again. */
    fun end(started: Pair<Recorder, Recorder?>) {
        if (started.second == null) current.remove() else current.set(started.second)
    }

    /** This thread's operation, or null. */
    fun current(): Recorder? = current.get()

    /** One hop of this thread's operation (nothing when none is running). */
    fun add(stage: String, reason: String, hostRole: String? = null, host: String? = null, httpStatus: Int? = null, errorName: String? = null,
            errorCode: String? = null) {
        current.get()?.add(hop(stage, reason, hostRole, host, httpStatus, errorName, errorCode))
    }

    /** A hop's `host`: `first` for a host under quranlab.ai (28.1's first hosts), `standby` for any other host. */
    fun hostOf(name: String): String = if (name == "quranlab.ai" || name.endsWith(".quranlab.ai")) "first" else "standby"

    /** The order of a hop's fields (40.6 item 1). */
    val FIELDS = listOf("stage", "host_role", "host", "http_status", "reason", "error_name", "error_code")

    /**
     * One hop as a report sends it: each value through 24.2's pattern for its field, a value that fails left out (never
     * cut); null for a hop whose stage or reason fails (dropped). [host] a host name (made `first` or `standby`), or one of
     * those two already.
     */
    fun hop(stage: String?, reason: String?, hostRole: String? = null, host: String? = null, httpStatus: Int? = null, errorName: String? = null,
            errorCode: String? = null): Map<String, Any?>? {
        if (stage == null || stage !in ErrorRules.STAGES || reason == null || !ErrorRules.TOKEN.matches(reason)) return null
        val h = LinkedHashMap<String, Any?>()
        h["stage"] = stage
        if (hostRole in ErrorRules.HOST_ROLES) {
            h["host_role"] = hostRole
            if (host != null) {
                val role = if ('.' in host) hostOf(host) else host.takeIf { it == "first" || it == "standby" }
                role?.let { h["host"] = it }
            }
        }
        if (httpStatus != null && httpStatus in 100..599) h["http_status"] = httpStatus
        h["reason"] = reason
        ErrorRules.token(errorName, ErrorRules.ERROR_NAME)?.let { h["error_name"] = it }
        ErrorRules.token(errorCode, ErrorRules.ERROR_CODE)?.let { h["error_code"] = it }
        return FIELDS.filter { it in h }.associateWithTo(LinkedHashMap()) { h[it] }
    }

    /** A hop read back (a report kept on disk, a hop of the vectors): its fields through [hop] again, numbers as JSON
     *  gives them. */
    fun hopOf(m: Map<*, *>): Map<String, Any?>? = hop(m["stage"] as? String, m["reason"] as? String, m["host_role"] as? String, m["host"] as? String,
        (m["http_status"] as? Number)?.let { n -> n.toInt().takeIf { it.toDouble() == n.toDouble() } }, m["error_name"] as? String, m["error_code"] as? String)

    /** The report's `chain` of [hops] (in the order they happened): the last [MAX] that are hops, or null. */
    fun chain(hops: List<Map<*, *>>?): List<Map<String, Any?>>? = hops?.mapNotNull { hopOf(it) }?.takeLast(MAX)?.ifEmpty { null }

    /** diagnose()'s camelCase form of a hop (40.6 item 2). */
    fun camel(h: Map<String, Any?>): Map<String, Any?> = h.entries.associateTo(LinkedHashMap()) { (k, v) ->
        when (k) {
            "host_role" -> "hostRole"
            "http_status" -> "httpStatus"
            "error_name" -> "errorName"
            "error_code" -> "errorCode"
            else -> k
        } to v
    }
}
