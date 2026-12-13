package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.sharing.ContributorKeyStore
import ai.quranlab.tajweedformer.sharing.ContributorKeys
import ai.quranlab.tajweedformer.sharing.FileContributorKeyStore
import ai.quranlab.tajweedformer.sharing.PlainSecretBox
import ai.quranlab.tajweedformer.sharing.SecretBox
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Executors

/**
 * A local stand-in for Quran Lab's API and the upload storage on 127.0.0.1 (never a production host), following the
 * server's closed schemas (an unknown field is 400 `invalid_body` naming it), its config signing (Ed25519 over
 * the exact body, key id, ETag), its tokens, presigned segment URLs, the device-key deletion and the
 * telemetry v2 schema. Records every request; any request with an `Origin` header is refused as an
 * `apps` key's would be.
 */
/** The 4.0 fields of a telemetry body (SPEC 17.1, 17.8, 17.9) and the app-reported ones among them (as the server's
 *  SDK 4 schema has them; TelemetryEvents4Test runs the server's own validator on the SDK's bodies). */
internal val FIELDS_40 = setOf("app_ayahs", "app_surah_ayahs", "juz_ayahs", "hour_speech_s", "take_s", "session_s", "learner", "learner_gap",
    "streak", "repeat_ayahs", "recited_takes", "lease", "judged", "judged_surah_ayahs", "correct_surah_ayahs", "judged_tenure", "trend",
    // 34.6 (SDK 4.0.2), 37 (SDK 4.0.5): the server takes them in any SDK 4 body
    "hosts", "api", "ready",
    // ANALYTICS_40 22.7.4 (SDK 4.1.0): the server takes them in any SDK 4 body
    "ayah_counts", "ayah_counts_dropped")
internal val REPORTABLE_40 = listOf("app_ayahs", "app_surah_ayahs", "words", "rule_checks", "rule_flags", "judged", "judged_surah_ayahs",
    "correct_surah_ayahs", "judged_tenure", "trend")

internal class StubQlab : AutoCloseable {
    class Seen(val method: String, val path: String, val query: String, val headers: Map<String, String>, val body: ByteArray) {
        @Suppress("UNCHECKED_CAST")
        val json: Map<String, Any?>? get() = try { Json.parse(String(body, Charsets.UTF_8)) as? Map<String, Any?> } catch (_: Exception) { null }
        fun q(name: String): String? = query.split('&').map { it.split('=', limit = 2) }.firstOrNull { it[0] == name }?.getOrNull(1)
    }

    class Reply(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
        companion object {
            fun json(status: Int, o: Any?) = Reply(status, Json.write(o).toByteArray(), mapOf("content-type" to "application/json"))
            fun error(status: Int, code: String) = json(status, mapOf("error" to code, "message" to code))
        }
    }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"
    val seen: MutableList<Seen> = Collections.synchronizedList(ArrayList())

    // the signing key of the config
    private val ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val publicKey: ByteArray = ed.public.encoded.copyOfRange(ed.public.encoded.size - 32, ed.public.encoded.size)
    val keyId: String = RemoteConfig.keyId(publicKey)

    val key = "qlk_v1_testkey01_" + "A".repeat(22)

    /** SDK 4.1.2: a second key of the same app (its development key), taken as [key] is. Its tokens
     *  name it (`k`), and its config names [recommendedOther] when that is set. */
    val otherKey = "qlk_v1_devkey02_" + "B".repeat(22)

    /** The `recommended` entry of [otherKey]'s config; null: [recommended], as [key]'s. */
    @Volatile var recommendedOther: Map<String, Any?>? = null

    /** The key id a request's key header names ([key]'s when it names none of the two). */
    fun keyIdOf(s: Seen): String = if (s.headers["x-qlab-key"] == otherKey) "devkey02" else "testkey01"

    // what the stub serves
    /** The portal's 2.0.1 change (platform client doc 7.1): incident reports may carry `message` and `detail`. Off, a
     *  2.0.0 server: such a body is a 400. */
    @Volatile var incidentsAccepted = false
    @Volatile var flags: Map<String, Any?> = mapOf("analytics" to true, "issues" to true, "contributions" to true, "upload_trust" to mapOf("android" to "attested"),
        "play_integrity_project_number" to PROJECT_NUMBER, "metrics" to emptyMap<String, Any?>())
    /** More top-level fields of the signed config (`sdk_latest`, `accel_deny`, fields no SDK knows). */
    @Volatile var extra: Map<String, Any?> = emptyMap()
    /** The config's `inference` field (the portal's Response time); null: absent. A 3.x install gets no `tajweed` block. */
    @Volatile var inference: Map<String, Any?>? = mapOf("context" to "c24_l72")
    /** The config's `recommended` entry; null: the server offers this SDK no model build. */
    @Volatile var recommended: Map<String, Any?>? = mapOf("model" to "Quran-Lab/tajweedformer-v4", "model_id" to "v4.0", "folder" to "sdk/v4.0",
        "revision" to "v4.0+abc", "version" to "4.0.0", "source" to "cdn")
    /**
     * The model versions the server has a build of for this SDK. With it set the stub answers a pin
     * (`model_version=x.y.z`) as the server does: a version it has gets that version's build with `source: pin`; one it
     * does not have gets the normal choice plus `pin: {version, status: "unavailable"}`. Null: the pin is not looked at.
     */
    @Volatile var versions: Set<String>? = null
    @Volatile var expiresIn = 86_400L
    @Volatile var tamper = false
    @Volatile var down = false
    /**
     * A request held in flight (a server that does not answer): every request [which] says true for (method, path)
     * waits here until [release] opens, and [arrived] opens when the first one waits. Held after its body was read
     * (the request is in [seen], its answer is what waits), or with [beforeBody] before the server reads the body:
     * the client is then still sending it (a large segment on a slow network), and the request is in [seen] only
     * if its whole body came after the release. [cut] counts the ones whose body ended early, [cutBytes] is the most
     * the server got of one of them (what had left the client when it ended the request), and [handled] opens when
     * the first held request is through, whole or cut.
     */
    class Hold(val beforeBody: Boolean = false, val which: (String, String) -> Boolean) {
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val handled = java.util.concurrent.CountDownLatch(1)
        @Volatile var cut = 0
        @Volatile var cutBytes = 0L
        internal fun wait() {
            arrived.countDown()
            release.await(120, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    @Volatile var hold: Hold? = null
    /** An answer for every API request, whatever its route (a server that refuses the app outright); null: the routes. */
    @Volatile var everything: ((Seen) -> Reply?)? = null
    /** The app identifier the clients made here register with. */
    @Volatile var appId = "org.example.recite"
    /** The system does not let the app use the network (Android without the INTERNET permission): every request of
     *  the clients made here ends in the SecurityException the platform throws. */
    @Volatile var notPermitted = false
    /** A request this says true for gets no answer (an IOException), as [down] does for every request. */
    @Volatile var offlineFor: ((HttpRequest) -> Boolean)? = null
    /** Runs in the client's transport when the answer to a request has arrived (a test ends the process there). */
    @Volatile var afterSend: ((HttpRequest, HttpResponse) -> Unit)? = null
    @Volatile var batch = 20
    /** The 2.0.3 server's `POST /v1/uploads/{id}/takes`. Off: a server without the route (404 `not_found`). */
    @Volatile var takesRoute = true
    /** The take list stored per upload id (the last one sent replaces the earlier). */
    val takes: MutableMap<String, List<Map<String, Any?>>> = Collections.synchronizedMap(HashMap())
    /** Uploads deleted on the server (410 `upload_deleted` to a take list). */
    val deletedUploads: MutableSet<String> = Collections.synchronizedSet(HashSet())
    /**
     * Milliseconds added to the clock of the clients made here: a test moves time on (past the join window of a
     * shared recording, say) without sleeping.
     */
    @Volatile var skewMs = 0L
    /** The clock of the clients made here. */
    val clock: () -> Long = { System.currentTimeMillis() + skewMs }
    /** The integrity token Play would give for a request hash (the stub's "Google" accepts only this). */
    fun integrityToken(hash: String) = "pi.$hash"

    /** The stub's Play: an integrity token for a request hash, and the project number of each request it was asked. */
    val integrityAsked: MutableList<Long> = Collections.synchronizedList(ArrayList())
    fun play(hash: String, project: Long): String {
        integrityAsked.add(project)
        return integrityToken(hash)
    }
    @Volatile var integrityRefuses = false
    /** Per-route overrides: return a reply to take over (by request count of that route, 1-based). */
    val overrides: MutableMap<String, (Int, Seen) -> Reply?> = Collections.synchronizedMap(HashMap())

    val objects: MutableMap<String, ByteArray> = Collections.synchronizedMap(sortedMapOf())
    private val bound = Collections.synchronizedMap(HashMap<String, String>())
    val revoked: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val nonces = Collections.synchronizedSet(HashSet<String>())
    private var batches = 0
    private var tokenN = 0
    val attestedTokens: MutableSet<String> = Collections.synchronizedSet(HashSet())
    /** Every token this stub issued. */
    val issuedTokens: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** Whether [token] is one this stub issued. */
    fun issued(token: String): Boolean = token in issuedTokens

    init {
        server.executor = Executors.newFixedThreadPool(4)
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    override fun close() = server.stop(0)

    /** The requests so far, copied under the list's lock (a request recorded meanwhile never breaks a reader). */
    private fun snap(): List<Seen> = synchronized(seen) { seen.toList() }

    fun seen(path: String) = snap().filter { it.path == path }
    val puts: List<Seen> get() = snap().filter { it.method == "PUT" }
    fun starts() = snap().filter { it.method == "POST" && it.path == "/v1/uploads" }
    fun urlCalls(id: String) = snap().filter { it.path == "/v1/uploads/$id/urls" }.mapNotNull { it.q("from")?.toInt() }
    /** Every take list call for an upload, in order. */
    fun takeCalls(id: String) = snap().filter { it.method == "POST" && it.path == "/v1/uploads/$id/takes" }
    fun segments(id: String) = objects.filterKeys { it.startsWith("v1/$id/seg-") }.toSortedMap().values.toList()

    private fun handle(ex: HttpExchange) {
        val held = hold?.takeIf { it.which(ex.requestMethod, ex.requestURI.path) }
        if (held != null && held.beforeBody) held.wait()
        val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.last() }
        // a client that ended its request while it was sending the body: the server has no request
        val got = java.io.ByteArrayOutputStream()
        val whole = try {
            ex.requestBody.copyTo(got)
            got.size().toLong() == (headers["content-length"]?.toLongOrNull() ?: got.size().toLong())
        } catch (_: java.io.IOException) {
            false
        }
        if (!whole) {
            held?.let {
                it.cutBytes = maxOf(it.cutBytes, got.size().toLong())
                it.cut++
                it.handled.countDown()
            }
            ex.close()
            return
        }
        val s = Seen(ex.requestMethod, ex.requestURI.path, ex.requestURI.rawQuery ?: "", headers, got.toByteArray())
        seen.add(s)
        if (held != null && !held.beforeBody) held.wait()
        held?.handled?.countDown()
        val r = try { route(s) } catch (e: Exception) { Reply.error(500, "stub_error: ${e.message}") }
        for ((k, v) in r.headers) ex.responseHeaders.add(k, v)
        if (r.status == 304) ex.sendResponseHeaders(304, -1) else {
            ex.sendResponseHeaders(r.status, if (r.body.isEmpty()) -1 else r.body.size.toLong())
            if (r.body.isNotEmpty()) ex.responseBody.use { it.write(r.body) }
        }
        ex.close()
    }

    private fun count(path: String) = snap().count { it.path == path }

    private fun route(s: Seen): Reply {
        everything?.invoke(s)?.let { return it }
        if (s.headers.containsKey("origin")) return Reply.error(403, "key_type_mismatch")
        overrides[s.path]?.invoke(count(s.path), s)?.let { return it }
        if (s.path.startsWith("/r2/")) return r2(s)
        return when ("${s.method} ${s.path}") {
            // the strict form an SDK 4.0.5 takes, a new one each time
            "GET /v1/attest/challenge" -> needKey(s) ?: Reply.json(200, mapOf("challenge" to challenge(count(s.path)), "expires_in" to 300))
            "POST /v1/attest" -> attest(s)
            "GET /v1/config" -> config(s)
            "POST /v1/register" -> needToken(s) ?: closed(s, setOf("platform", "bundle_id", "app_name", "app_version", "sdk_version", "model_revision", "new_install"))
                ?: Reply.json(200, mapOf("ok" to true, "app_id" to "android:org.example.recite", "store_status" to "unlisted"))
            "POST /v1/events" -> needToken(s) ?: events(s)
            "POST /v1/issues" -> needToken(s) ?: issueAnswer?.invoke(s) ?: if (s.json?.get("kind") == "error") errorReport(s) else
                closed(s, setOf("day", "platform", "sdk_version", "app_version", "os_version", "device_class", "backend", "revision", "kind", "code", "frames") +
                (if (incidentsAccepted && s.json?.get("kind") in setOf("accelerator_failover", "promotion_failed")) setOf("message", "detail") else emptySet()))
                ?: Reply.json(202, mapOf("ok" to true))
            "POST /v1/uploads" -> uploadStart(s)
            "POST /v1/contributions/challenge" -> noCredential(s) ?: closed(s, setOf("app", "contributor"))
                ?: Reply.json(200, mapOf("nonce" to "d1.${System.currentTimeMillis() / 1000 + 300}.${"n".repeat(18)}${count(s.path).toString().padStart(4, '0')}.${"s".repeat(22)}", "expires_in" to 300))
            "POST /v1/contributions/delete" -> delete(s)
            "GET /v1/contributions/summary" -> needToken(s) ?: Reply.json(200, mapOf("you" to mapOf("sessions" to 3, "minutes" to 12.4), "app" to null, "all" to mapOf("contributors" to 120, "minutes" to 5000.0)))
            else -> when {
                s.method == "POST" && s.path.matches(Regex("^/v1/uploads/[0-9a-f]{32}/urls$")) -> uploadUrls(s)
                takesRoute && s.method == "POST" && s.path.matches(Regex("^/v1/uploads/[0-9a-f]{32}/takes$")) -> uploadTakes(s)
                else -> Reply.error(404, "not_found")
            }
        }
    }

    /** A challenge in the strict form, the [n]-th of this stub, ending 300 s after the stub's clock. */
    fun challenge(n: Int): String {
        val tail = "%022d".format(n)
        return "c1.${clock() / 1000 + 300}.$tail.${"B".repeat(22)}"
    }

    /** Takes over the answer to `POST /v1/issues` (a 503, a 429) when it returns one. */
    @Volatile var issueAnswer: ((Seen) -> Reply?)? = null

    /** An error report: the top level of section 7 with
     *  `error` and without `message`, `frames`, `detail`; the closed `error` object, with 4.0.1's `host_role` (`api`,
     *  `models`, `web_frame`) and `fallback` (a bool) of section 28.7, which the server takes. */
    private fun errorReport(s: Seen): Reply {
        closed(s, setOf("day", "platform", "sdk_version", "app_version", "os_version", "device_class", "backend", "revision", "kind", "code", "error"))?.let { return it }
        val e = s.json?.get("error") as? Map<*, *> ?: return Reply.json(400, mapOf("error" to "invalid_body", "message" to "error: required"))
        val allowed = setOf("stage", "reason", "http_status", "error_name", "error_code", "count", "retries", "first_launch", "first_report", "build",
            "device_model", "ram_tier", "storage_free", "abi", "web", "host_role", "fallback", "chain")
        e.keys.firstOrNull { it !in allowed }?.let { return Reply.json(400, mapOf("error" to "invalid_body", "message" to "error.$it: unknown field")) }
        if (e.containsKey("host_role") && e["host_role"] !in ErrorRules.HOST_ROLES) return Reply.json(400, mapOf("error" to "invalid_body", "message" to "error.host_role"))
        if (e.containsKey("fallback") && e["fallback"] !is Boolean) return Reply.json(400, mapOf("error" to "invalid_body", "message" to "error.fallback"))
        // SDK 4.0.5 (ATTEST_40 40.7 item 1, as the server checks it): `chain`, 1 to 8 closed hops
        chainProblem(e["chain"], e.containsKey("chain"))?.let { return Reply.json(400, mapOf("error" to "invalid_body", "message" to it)) }
        if (e["stage"] !in ErrorRules.STAGES || (e["reason"] as? String)?.let { ErrorRules.TOKEN.matches(it) } != true) {
            return Reply.json(400, mapOf("error" to "invalid_body", "message" to "error.stage or error.reason"))
        }
        return Reply.json(202, mapOf("ok" to true))
    }

    /** 40.7 item 1 as the server checks `error.chain`: the field that is wrong, or null. */
    fun chainProblem(v: Any?, present: Boolean): String? {
        if (!present) return null
        val list = v as? List<*> ?: return "error.chain"
        if (list.size !in 1..8) return "error.chain"
        for ((i, x) in list.withIndex()) {
            val h = x as? Map<*, *> ?: return "error.chain[$i]"
            h.keys.firstOrNull { it !in ai.quranlab.tajweedformer.cloud.OpChain.FIELDS }?.let { return "error.chain[$i].$it" }
            if (h["stage"] !in ErrorRules.STAGES) return "error.chain[$i].stage"
            if ((h["reason"] as? String)?.let { ErrorRules.TOKEN.matches(it) } != true) return "error.chain[$i].reason"
            if (h.containsKey("host_role") && h["host_role"] !in ErrorRules.HOST_ROLES) return "error.chain[$i].host_role"
            if (h.containsKey("host") && h["host"] !in setOf("first", "standby")) return "error.chain[$i].host"
            if (h.containsKey("http_status") && (h["http_status"] as? Double)?.let { it == Math.floor(it) && it in 100.0..599.0 } != true) return "error.chain[$i].http_status"
            if (h.containsKey("error_name") && (h["error_name"] as? String)?.let { ErrorRules.ERROR_NAME.matches(it) } != true) return "error.chain[$i].error_name"
            if (h.containsKey("error_code") && (h["error_code"] as? String)?.let { ErrorRules.ERROR_CODE.matches(it) } != true) return "error.chain[$i].error_code"
        }
        return null
    }

    /** The error reports the stub accepted (their bodies), in order. */
    fun errorReports(): List<Map<String, Any?>> = seen("/v1/issues").mapNotNull { it.json }.filter { it["kind"] == "error" }

    private fun needKey(s: Seen): Reply? = if (s.headers["x-qlab-key"] == key || s.headers["x-qlab-key"] == otherKey) null else Reply.error(401, "invalid_key")

    private fun tokenOf(s: Seen): String? = s.headers["authorization"]?.removePrefix("Bearer ")?.takeIf { it.startsWith("qlt_v1.") }

    private fun needToken(s: Seen): Reply? {
        if (s.headers["x-qlab-key"] != null && s.headers["authorization"] != null) return Reply.error(400, "invalid_request")
        val t = tokenOf(s) ?: return if (s.headers["x-qlab-key"] == key || s.headers["x-qlab-key"] == otherKey) null else Reply.error(401, "unauthorized")
        return if (t.endsWith(".revoked")) Reply.error(401, "invalid_token") else null
    }

    private fun noCredential(s: Seen): Reply? =
        if (s.headers["x-qlab-key"] != null || s.headers["authorization"] != null) Reply.error(403, "credential_not_accepted") else null

    /** Closed schema: any field outside [allowed] is 400 naming it. */
    private fun closed(s: Seen, allowed: Set<String>): Reply? {
        val o = s.json ?: return Reply.error(400, "invalid_json")
        val bad = o.keys.firstOrNull { it !in allowed } ?: return null
        return Reply.json(400, mapOf("error" to "invalid_body", "message" to "json.$bad: unknown field"))
    }

    internal fun token(attested: Boolean, keyId: String = "testkey01"): String {
        val payload = linkedMapOf<String, Any?>("app" to "android:org.example.recite", "att" to attested, "exp" to System.currentTimeMillis() / 1000 + 86_400, "k" to keyId)
        if (attested) payload["via"] = "pi"
        val t = "qlt_v1." + Base64.getUrlEncoder().withoutPadding().encodeToString(Json.write(payload).toByteArray()) + ".sig${++tokenN}"
        if (attested) attestedTokens.add(t)
        issuedTokens.add(t)
        return t
    }

    private fun attest(s: Seen): Reply {
        needKey(s)?.let { return it }
        val o = s.json ?: return Reply.error(400, "invalid_json")
        closed(s, setOf("platform", "bundle_id", "challenge", "integrity_token", "team_id", "key_id", "attestation"))?.let { return it }
        val it = o["integrity_token"] as? String ?: return Reply.json(200, mapOf("token" to token(false, keyIdOf(s)), "expires_in" to 86_400, "attested" to false))
        if (o["platform"] != "android" || o["challenge"] == null) return Reply.error(400, "invalid_body")
        if (integrityRefuses) return Reply.error(401, "attestation_failed")
        val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256((o["challenge"] as String).toByteArray()))
        if (it != integrityToken(hash)) return Reply.error(401, "attestation_failed")
        return Reply.json(200, mapOf("token" to token(true, keyIdOf(s)), "expires_in" to 86_400, "attested" to true))
    }

    private fun configBody(issuedAt: Long, pin: String? = null, other: Boolean = false): Map<String, Any?> {
        val has = versions
        val pinned = pin != null && has != null && pin in has
        val recommended = (if (other) recommendedOther else null) ?: recommended
        val b = linkedMapOf<String, Any?>("v" to 1, "app" to "android:org.example.recite", "channel" to "stable", "issued_at" to issuedAt,
            "expires_at" to issuedAt + expiresIn, "models" to emptyMap<String, Any?>(),
            "recommended" to (if (pinned) recommended?.plus(mapOf("version" to pin, "source" to "pin")) else recommended),
            "denylist" to listOf(mapOf("platform" to "android", "device_class" to "SM-A1*", "backend_forced" to "exact", "reason" to "npu bug")),
            "flags" to flags)
        inference?.let { b["inference"] = it }
        if (pin != null && has != null && !pinned) b["pin"] = mapOf("version" to pin, "status" to "unavailable")
        b.putAll(extra)
        return b
    }

    private fun config(s: Seen): Reply {
        needToken(s)?.let { return it }
        if (s.q("sdk") != ai.quranlab.tajweedformer.SdkInfo.VERSION) return Reply.error(400, "invalid_query")
        if (tokenOf(s) == null && (s.q("platform") == null || s.q("bundle_id") == null)) return Reply.error(400, "invalid_query")
        val now = System.currentTimeMillis() / 1000
        val pin = s.q("model_version")
        // 50.2: the config of the key the token names
        val other = tokenOf(s)?.let { ai.quranlab.tajweedformer.KeyBuilds.tokenKey(it) } == "devkey02"
        val content = Json.write(configBody(0, pin, other).filterKeys { it != "issued_at" && it != "expires_at" })
        val etag = "\"" + sha256(content.toByteArray()).copyOf(16).hex() + "\""
        if (s.headers["if-none-match"] == etag) return Reply(304)
        val body = Json.write(configBody(now, pin, other)).toByteArray()
        val sig = Signature.getInstance("Ed25519").apply { initSign(ed.private); update(body) }.sign()
        val sent = if (tamper) body.copyOf().also { it[it.size - 2] = '0'.code.toByte() } else body
        return Reply(200, sent, mapOf("content-type" to "application/json", "x-qlab-signature" to "ed25519=" + Base64.getUrlEncoder().withoutPadding().encodeToString(sig),
            "x-qlab-key-id" to keyId, "etag" to etag, "cache-control" to "private, max-age=300"))
    }

    private val hist = mapOf(
        "fallbacks" to setOf("non_finite", "deadline", "ane_unavailable", "npu_unavailable", "model_load", "thermal", "memory", "other"),
        "latency_ms" to setOf("le_5", "le_10", "le_20", "le_40", "le_80", "le_160", "le_320", "gt_320"),
        "rtf" to setOf("le_0_1", "le_0_25", "le_0_5", "le_1", "gt_1"),
        "cold_start_ms" to setOf("le_250", "le_500", "le_1000", "le_2000", "le_4000", "gt_4000"),
        "model_load_ms" to setOf("le_250", "le_500", "le_1000", "le_2000", "le_4000", "gt_4000"),
        "checks_on" to setOf("letters", "vowels", "length", "madd", "gemination", "qalqalah", "lazim"),
        "session_flag_pct" to setOf("le_1", "le_2", "le_5", "le_10", "le_20", "gt_20"),
        "margin" to setOf("le_0_5", "le_1", "le_2", "le_4", "le_8", "gt_8"),
        "confidence" to setOf("le_0_5", "le_0_7", "le_0_8", "le_0_9", "le_0_95", "gt_0_95"),
        "self_test" to setOf("pass", "fail"), "thermal" to setOf("transitions", "throttled_sessions"),
        "madd" to setOf("c2", "c4", "c6", "flagged"), "words" to setOf("scored", "flagged"),
    )

    /** A JSON body as the stub reads it. */
    @Suppress("UNCHECKED_CAST")
    fun parse(b: ByteArray): Map<String, Any?> = Json.parse(String(b, Charsets.UTF_8)) as Map<String, Any?>

    /** The `report_id`s recorded (a repeat is answered 202 duplicate and writes nothing). */
    val reports: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /** Telemetry v2's closed schema (as the server checks it), with the 2.0.1 fields. */
    @Suppress("UNCHECKED_CAST")
    private fun events(s: Seen): Reply {
        // QLAB_BODY_DUMP (a folder): every body sent here is kept, so the server's own schema can be run on them
        System.getenv("QLAB_BODY_DUMP")?.let { d -> File(d).apply { mkdirs() }.resolve("events-${System.nanoTime()}.json").writeBytes(s.body) }
        // 22.7.3 item 3: an SDK 4 body up to 65,536 bytes, 32,768 for an earlier SDK's
        val cap = if (ai.quranlab.tajweedformer.ModelManifest.versionAtLeast(s.json?.get("sdk_version") as? String ?: "0", "4.0.0")) 64 * 1024 else 32 * 1024
        if (s.body.size > cap) return Reply.error(413, "too_large")
        val o = s.json ?: return Reply.error(400, "invalid_json")
        fun bad(why: String) = Reply.json(400, mapOf("error" to "invalid_body", "message" to why))
        val top = setOf("v", "day", "product", "platform", "sdk_version", "app_version", "device", "cohorts", "coverage", "downloads",
            "report_id", "launches", "ayahs", "surah_ayahs", "words", "rule_checks", "rule_flags", "share_asked", "share_yes", "share_no",
            "promotions", "reported") + FIELDS_40
        o.keys.firstOrNull { it !in top }?.let { return bad("json.$it: unknown field") }
        // SDK 3.0: `reported` lists exactly those of the app-reported fields that are in the body; from 4.0 (17.1) the
        // measured `ayahs` and `surah_ayahs` are never listed, the app's are `app_*`, and `coverage` is not sent
        val v40 = ai.quranlab.tajweedformer.ModelManifest.versionAtLeast(o["sdk_version"] as? String ?: "0", "4.0.0")
        val six = if (v40) REPORTABLE_40 else listOf("ayahs", "surah_ayahs", "coverage", "words", "rule_checks", "rule_flags")
        val reported = (o["reported"] as? List<Any?>) ?: emptyList()
        if (reported.any { it !in six } || reported.toSet().size != reported.size) return bad("reported: unknown or repeated name")
        for (k in six) if (o.containsKey(k) != (k in reported)) return bad("reported: $k")
        if (v40 && o.containsKey("coverage")) return bad("coverage: not from 4.0")
        ayahCountsProblem(o)?.let { return bad(it) }
        val rid = o["report_id"] as? String
        if (o.containsKey("report_id") && (rid == null || !Regex("^[0-9a-f]{32}$").matches(rid))) return bad("report_id")
        for (k in listOf("launches", "ayahs", "words", "share_asked", "share_yes", "share_no")) {
            if (o.containsKey(k)) { val n = o[k] as? Double ?: return bad(k); if (n < 0 || n > 10_000_000 || n != Math.floor(n)) return bad(k) }
        }
        (o["surah_ayahs"] as? Map<String, Any?>)?.keys?.firstOrNull { (it.toIntOrNull() ?: 0) !in 1..114 }?.let { return bad("surah_ayahs.$it") }
        val checks = (o["rule_checks"] as? Map<String, Any?>) ?: emptyMap()
        val flags = (o["rule_flags"] as? Map<String, Any?>) ?: emptyMap()
        if (checks.size > 32 || flags.size > 32) return bad("rule_checks: at most 32 keys")
        for (k in checks.keys + flags.keys) if (!Regex("^[a-z][a-z0-9_]{0,23}$").matches(k)) return bad("rule key $k")
        for ((k, f) in flags) {
            val c = checks[k] as? Double ?: return bad("rule_flags.$k not in rule_checks")
            if ((f as Double) > c) return bad("rule_flags.$k > rule_checks.$k")
        }
        if (o["v"] != 2.0 || o["product"] != "android" || o["platform"] != "android") return bad("v/product/platform")
        val dev = o["device"] as Map<String, Any?>
        dev.keys.firstOrNull { it !in setOf("class", "soc", "os_major", "ram_tier") }?.let { return bad("json.device.$it") }
        if (!Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,23}$").matches(dev["class"] as String)) return bad("device.class")
        val cohorts = o["cohorts"] as List<Map<String, Any?>>
        if (cohorts.size > 16) return bad("cohorts: at most 16")
        // the 3.x cohort (closed): no preset, word level, checks, classes, flag percentages, madd or words
        val ck = setOf("revision", "build", "context", "backend", "sessions", "minutes", "chunks", "aborted", "takes", "audio_s", "speech_s",
            "silence_s", "compute_s", "tokens") + hist.keys.filter { it !in setOf("checks_on", "session_flag_pct") }
        for (c in cohorts) {
            c.keys.firstOrNull { it !in ck }?.let { return bad("json.cohorts.$it: unknown field") }
            if (!Regex("^c\\d{1,3}_l\\d{1,4}$").matches(c["context"] as String)) return bad("context")
            if (!Regex("^(cpu|ane|gpu|npu:[A-Za-z0-9][A-Za-z0-9_.-]{0,23})$").matches(c["backend"] as String)) return bad("backend")
            (c["build"] as? String)?.let { if (!Regex("^[0-9a-f]{40}$").matches(it)) return bad("build") }
            for ((h, names) in hist) (c[h] as? Map<String, Any?>)?.keys?.firstOrNull { it !in names }?.let { return bad("json.cohorts.$h.$it") }
            (c["tokens"] as? Map<String, Any?>)?.let { t ->
                if (t.size > 8 || t.keys.any { !Regex("^[a-z][a-z0-9_]{0,31}$").matches(it) }) return bad("tokens")
            }
        }
        (o["coverage"] as? Map<String, Any?>)?.keys?.firstOrNull { (it.toIntOrNull() ?: 0) !in 1..114 }?.let { return bad("coverage.$it") }
        if (((o["downloads"] as? List<*>)?.size ?: 0) > 8) return bad("downloads")
        // a download names its model version, a promotion its accelerator (src/events2.js REVISION, src/accel.js ACCELERATOR)
        val revision = Regex("^[A-Za-z0-9][A-Za-z0-9._+@-]{0,63}$")
        (o["downloads"] as? List<Map<String, Any?>>)?.forEachIndexed { i, d -> if (!revision.matches(d["revision"] as? String ?: "")) return bad("downloads[$i].revision") }
        // 38.8: resumed_kb, resume_ms, continued, handed, restarted
        val v405 = ai.quranlab.tajweedformer.ModelManifest.versionAtLeast(o["sdk_version"] as? String ?: "0", "4.0.5")
        (o["downloads"] as? List<Map<String, Any?>>)?.forEachIndexed { i, d ->
            if (!v405) ContinuityRules.FIELDS.firstOrNull { d.containsKey(it) }?.let { return bad("downloads[$i].$it: from SDK 4.0.5") }
            ContinuityRules.problem(d)?.let { return bad("downloads[$i].$it") }
        }
        (o["promotions"] as? List<Map<String, Any?>>)?.forEachIndexed { i, p ->
            if (!Regex("^(ane|gpu|npu(:[A-Za-z0-9][A-Za-z0-9_.-]{0,23})?)$").matches(p["backend"] as? String ?: "")) return bad("promotions[$i].backend")
            if (!revision.matches(p["revision"] as? String ?: "")) return bad("promotions[$i].revision")
        }
        val day = java.time.LocalDate.parse(o["day"] as String)
        if (day.isBefore(java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(7))) return bad("day: older than 7 days")
        if (rid != null && !reports.add(rid)) return Reply.json(202, mapOf("ok" to true, "points" to 0, "duplicate" to true))
        return Reply.json(202, mapOf("ok" to true, "points" to cohorts.size * 7))
    }

    /** SDK 4.0 (SHARING_40.md 19.4.4): the uploads started as FLAC, whose URLs end `.oga`. */
    private val flacUploads: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private fun urls(id: String, from: Int, status: Int): Reply {
        val b = synchronized(this) { ++batches }
        val exp = System.currentTimeMillis() / 1000 + 604_800
        val ext = if (id in flacUploads) "oga" else "opus"
        val list = (from until from + batch).map { n ->
            mapOf("n" to n, "expires_at" to exp, "url" to "$base/r2/qlab-contributions/v1/$id/seg-%05d.$ext?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Expires=604800&X-Amz-SignedHeaders=content-type%%3Bhost&X-Amz-Signature=b$b-$n".format(n))
        }
        return Reply.json(status, mapOf("id" to id, "urls" to list))
    }

    @Suppress("UNCHECKED_CAST")
    private fun uploadStart(s: Seen): Reply {
        needToken(s)?.let { return it }
        val t = tokenOf(s) ?: return Reply.error(401, "unauthorized")
        if (flags["contributions"] == false) return Reply.error(403, "contributions_disabled")
        val trust = (flags["upload_trust"] as? Map<String, Any?>)?.get("android") ?: "attested"
        if (trust == "attested" && t !in attestedTokens) return Reply.error(403, "attestation_required")
        val id = s.headers["x-qlab-id"] ?: ""
        if (!Regex("^[0-9a-f]{32}$").matches(id)) return Reply.error(400, "invalid_body")
        // consent_text_sha256: the 2.0.1 server's field (custom wording), 64 lower-case hex next to a custom- version
        closed(s, setOf("format", "audio", "decode", "consent_version", "contributor", "contributor_key", "recovery_hash", "day", "device_class", "os_major",
            "consent_text_sha256", "take_seq", "gap_ms_prev", "device_model"))?.let { return it }
        val o = s.json!!
        (o["consent_text_sha256"] as? String)?.let { h ->
            if (!Regex("^[0-9a-f]{64}$").matches(h) || o["consent_version"] != "custom-" + h.take(24)) return Reply.error(400, "invalid_body")
        }
        val audio = o["audio"] as Map<String, Any?>
        audio.keys.firstOrNull { it !in setOf("codec", "container", "sample_rate", "channels", "input_sample_rate", "input_route", "bits_per_sample") }
            ?.let { return Reply.json(400, mapOf("error" to "invalid_body", "message" to "json.audio.$it")) }
        // SHARING_40.md 19.5 as the server checks it
        (o["device_model"] as? String)?.let { if (!Regex("^[A-Za-z0-9][A-Za-z0-9 _.,+()/-]{0,63}$").matches(it)) return Reply.error(400, "invalid_body") }
        if (o.containsKey("device_model") && o["device_model"] !is String) return Reply.error(400, "invalid_body")
        val rate = (audio["sample_rate"] as? Double)?.toInt()
        when (audio["codec"]) {
            "flac" -> {
                val sdk = ((o["decode"] as? Map<String, Any?>)?.get("sdk_version") as? String)?.substringBefore('.')?.toIntOrNull() ?: 0
                if (rate == null || rate !in 8_000..192_000 || rate == 48_000 || audio["bits_per_sample"] != 16.0 || sdk < 4 ||
                    (audio["input_sample_rate"] != null && (audio["input_sample_rate"] as? Double)?.toInt() != rate)) return Reply.error(400, "invalid_body")
            }
            "opus" -> if (rate != 48_000 || audio.containsKey("bits_per_sample")) return Reply.error(400, "invalid_body")
            else -> return Reply.error(400, "invalid_body")
        }
        (o["decode"] as Map<String, Any?>).keys.firstOrNull { it !in setOf("model_revision", "model_build", "backend", "weights_sha256", "sdk_version") }
            ?.let { return Reply.json(400, mapOf("error" to "invalid_body", "message" to "json.decode.$it")) }
        (o["gap_ms_prev"] as? Double)?.let { g -> if (g < 0 || g > 3_600_000 || g % 100 != 0.0) return Reply.error(400, "invalid_body") }
        (o["take_seq"] as? Double)?.let { q -> if (q < 1 || q != Math.floor(q)) return Reply.error(400, "invalid_body") }
        val c = o["contributor"] as String
        val k = o["contributor_key"] as? String
        if (c in revoked) return Reply.error(403, "contributor_revoked")
        val prev = bound[c]
        if (prev != null && prev != k) return Reply.error(409, "contributor_key_mismatch")
        if (prev == null && k != null) bound[c] = k
        val again = starts().count { it.headers["x-qlab-id"] == id } > 1
        if (audio["codec"] == "flac") flacUploads.add(id)
        return urls(id, 1, if (again) 200 else 201)
    }

    private fun uploadUrls(s: Seen): Reply {
        needToken(s)?.let { return it }
        if (!Regex("^[0-9a-f]{32}$").matches(s.headers["x-qlab-contributor"] ?: "")) return Reply.error(400, "invalid_body")
        val id = s.path.removePrefix("/v1/uploads/").take(32)
        return urls(id, s.q("from")?.toIntOrNull() ?: 0, 200)
    }

    /** Milliseconds of audio the stub holds for an upload: the last page's granule position less the pre-skip, at 48 kHz. */
    fun receivedMs(id: String): Long {
        val d = segments(id).fold(ByteArray(0)) { a, b -> a + b }
        var at = 0
        var granule = 0L
        var preSkip = 0L
        var page = 0
        while (at + 27 <= d.size) {
            val n = d[at + 26].toInt() and 0xff
            var len = 0
            for (i in 0 until n) len += d[at + 27 + i].toInt() and 0xff
            if (page == 0) preSkip = ((d[at + 27 + n + 10].toInt() and 0xff) or ((d[at + 27 + n + 11].toInt() and 0xff) shl 8)).toLong()
            var g = 0L
            for (i in 0 until 8) g = g or ((d[at + 6 + i].toLong() and 0xff) shl (8 * i))
            granule = g
            at += 27 + n + len
            page++
        }
        return maxOf(0L, granule - preSkip) / 48
    }

    /**
     * `POST /v1/uploads/{id}/takes` (SDK 2.0.3) as the server checks it: the token and `x-qlab-contributor`, the upload
     * known under that contributor (404 `not_found` otherwise), 410 for a deleted upload, a closed body
     * `{"takes":[{"start_ms","gap_ms"}]}` of 2 to 256 entries, the first `{0, 0}`, `start_ms` whole and strictly
     * increasing and no further than the received audio plus 1000 ms, `gap_ms` 0 to 60000 in hundreds (10000
     * before). The list
     * replaces any earlier one; 204.
     */
    @Suppress("UNCHECKED_CAST")
    private fun uploadTakes(s: Seen): Reply {
        needToken(s)?.let { return it }
        if (tokenOf(s) == null) return Reply.error(401, "unauthorized")
        val who = s.headers["x-qlab-contributor"] ?: ""
        if (!Regex("^[0-9a-f]{32}$").matches(who)) return Reply.error(400, "invalid_body")
        val id = s.path.removePrefix("/v1/uploads/").take(32)
        if (id in deletedUploads) return Reply.error(410, "upload_deleted")
        val start = starts().firstOrNull { it.headers["x-qlab-id"] == id } ?: return Reply.error(404, "not_found")
        if (start.json?.get("contributor") != who) return Reply.error(404, "not_found")
        if (s.body.size > 16 * 1024) return Reply.error(413, "too_large")
        closed(s, setOf("takes"))?.let { return it }
        fun bad(why: String) = Reply.json(400, mapOf("error" to "invalid_body", "message" to why))
        val list = s.json!!["takes"] as? List<*> ?: return bad("json.takes")
        if (list.size !in 2..256) return bad("json.takes: 2 to 256 entries")
        val received = receivedMs(id)
        var last = -1.0
        for ((i, x) in list.withIndex()) {
            val o = x as? Map<String, Any?> ?: return bad("json.takes[$i]")
            o.keys.firstOrNull { it != "start_ms" && it != "gap_ms" }?.let { return bad("json.takes[$i].$it: unknown field") }
            val at = o["start_ms"] as? Double ?: return bad("json.takes[$i].start_ms")
            val gap = o["gap_ms"] as? Double ?: return bad("json.takes[$i].gap_ms")
            if (at != Math.floor(at) || gap != Math.floor(gap)) return bad("json.takes[$i]: whole numbers")
            if (i == 0 && (at != 0.0 || gap != 0.0)) return bad("json.takes[0]: 0, 0")
            if (i > 0 && at <= last) return bad("json.takes[$i].start_ms: not increasing")
            if (at > received + 1000) return bad("json.takes[$i].start_ms: past the received audio ($received ms)")
            if (gap < 0 || gap > 60_000 || gap % 100 != 0.0) return bad("json.takes[$i].gap_ms")
            last = at
        }
        takes[id] = list as List<Map<String, Any?>>
        return Reply(204)
    }

    private fun r2(s: Seen): Reply {
        if (s.method != "PUT") return Reply.error(405, "method")
        if (s.headers["content-type"] != "audio/ogg") return Reply(403, "<Error><Code>SignatureDoesNotMatch</Code></Error>".toByteArray())
        val key = s.path.removePrefix("/r2/qlab-contributions/")
        objects[key] = s.body
        return Reply(200)
    }

    private fun delete(s: Seen): Reply {
        noCredential(s)?.let { return it }
        closed(s, setOf("app", "contributor", "nonce", "timestamp", "action", "signature"))?.let { return it }
        val o = s.json!!
        val nonce = o["nonce"] as String
        if (!nonces.add(nonce)) return Reply.error(401, "nonce_invalid")
        val msg = ContributorKeys.deletionMessage(o["app"] as String, o["contributor"] as String, nonce, (o["timestamp"] as Double).toLong(), o["action"] as String)
        val k = bound[o["contributor"] as String]
        if (k != null && verify(k, msg.toByteArray(), Base64.getUrlDecoder().decode(o["signature"] as String))) {
            revoked.add(o["contributor"] as String)
            val ids = starts().filter { it.json?.get("contributor") == o["contributor"] }.mapNotNull { it.headers["x-qlab-id"] }.toSet()
            objects.keys.removeIf { key -> ids.any { key.startsWith("v1/$it/") } }
            deletedUploads.addAll(ids)
            deletions++
        }
        return Reply.json(202, mapOf("ok" to true))
    }

    @Volatile var deletions = 0

    private fun verify(pointB64: String, msg: ByteArray, sig: ByteArray): Boolean {
        val p = Base64.getUrlDecoder().decode(pointB64)
        val ap = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
        val spec = ap.getParameterSpec(ECParameterSpec::class.java)
        val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, p.copyOfRange(1, 33)), BigInteger(1, p.copyOfRange(33, 65))), spec))
        return try { Signature.getInstance("SHA256withECDSA").apply { initVerify(pub); update(msg) }.verify(sig) } catch (_: Exception) { false }
    }

    companion object {
        /** The Play Integrity project number of the stub's signed config (`flags.play_integrity_project_number`). */
        const val PROJECT_NUMBER = "123456789012"

        /**
         * ANALYTICS_40 22.7.4 item 1 (the contract's `per_ayah40.py problem()`): the server's answer to a body's
         * `ayah_counts` and `ayah_counts_dropped`: null when it takes them, else its 400 text, the first fault in the
         * order the server checks (the schema's shape, then the Hafs table and the pairing).
         */
        @Suppress("UNCHECKED_CAST")
        fun ayahCountsProblem(b: Map<String, Any?>): String? {
            val c = b["ayah_counts"]
            if (c != null) {
                if (c !is Map<*, *>) return "body.ayah_counts: expected object"
                if (c.size > 2_000) return "body.ayah_counts: at most 2000 keys"
                for ((k, v) in c) {
                    if (!Regex("^[1-9][0-9]{0,2}:[1-9][0-9]{0,2}$").matches(k as String)) return "body.ayah_counts.$k: invalid key"
                    val n = v as? Number
                    if (n == null || n.toDouble() != Math.floor(n.toDouble())) return "body.ayah_counts.$k: expected integer"
                    if (n.toDouble() < 1 || n.toDouble() > 10_000_000) return "body.ayah_counts.$k: out of range"
                }
            }
            val dr = b["ayah_counts_dropped"]
            if (dr != null) {
                val n = dr as? Number
                if (n == null || n.toDouble() != Math.floor(n.toDouble())) return "body.ayah_counts_dropped: expected integer"
                if (n.toDouble() < 1 || n.toDouble() > 6_236) return "body.ayah_counts_dropped: out of range"
            }
            for (k in (c as? Map<String, Any?>)?.keys ?: emptySet()) {
                val s = k.substringBefore(':').toInt()
                val a = k.substringAfter(':').toInt()
                if (s > 114 || a > ai.quranlab.tajweedformer.Quran.AYAHS[s - 1]) return "body.ayah_counts.$k: no such ayah (Hafs numbering)"
            }
            if (dr != null && c == null) return "body.ayah_counts_dropped: only with body.ayah_counts"
            return null
        }
    }

    // ---- a configured client against this stub ----

    /**
     * A Client's platform on [storage]. [firstLaunch] false (the default): an install that has started before, so the
     * marker of an earlier start is there before the Client starts (SDK 3.1.5: the SDK's own sharing ask waits for a
     * later launch than the first); true: the storage as a new install has it.
     */
    fun environment(storage: File, scheduler: CloudScheduler = CloudScheduler.Manual, integrity: IntegrityProvider? = IntegrityProvider { h, n -> play(h, n) },
                    clock: () -> Long = this.clock, device: DeviceProfile = DeviceProfile("Pixel8", "tensor_g3", 15, "15", "8_16"),
                    debugBuild: Boolean = false, log: (String) -> Unit = {},
                    keys: ContributorKeyStore? = null, box: SecretBox? = null, firstLaunch: Boolean = false,
                    appVersion: String = "3.1", appBuild: String? = null): CloudEnvironment {
        if (!firstLaunch) File(storage, "cloud/started").let { if (!it.exists()) { it.parentFile.mkdirs(); it.writeText("") } }
        return CloudEnvironment(storage, AppIdentity(appId, appVersion, "Recite", build = appBuild), device, keys ?: FileContributorKeyStore(File(storage, "keys")),
            box ?: PlainSecretBox, integrity, scheduler, transport, clock, { "built_in" }, { "en-US" }, debugBuild, log = log)
    }

    /** The client's network: offline (an IOException, no answer) while [down]. */
    val transport: HttpTransport = UrlConnectionTransport(5_000, 10_000).let { real ->
        HttpTransport { r ->
            if (notPermitted) throw SecurityException("Permission denied (missing INTERNET permission?)")
            if (down || offlineFor?.invoke(r) == true) throw java.io.IOException("offline") else real.send(r).also { afterSend?.invoke(r, it) }
        }
    }

    fun cloud(storage: File, options: CloudOptions = CloudOptions(key, contributions = true, apiUrl = base, trustedKeys = listOf(publicKey)),
              scheduler: CloudScheduler = CloudScheduler.Manual, integrity: IntegrityProvider? = IntegrityProvider { h, n -> play(h, n) },
              clock: () -> Long = this.clock, keys: ContributorKeyStore? = null, box: SecretBox? = null, firstLaunch: Boolean = false) =
        QuranLabCloud(options, environment(storage, scheduler, integrity, clock, keys = keys, box = box, firstLaunch = firstLaunch))
}
