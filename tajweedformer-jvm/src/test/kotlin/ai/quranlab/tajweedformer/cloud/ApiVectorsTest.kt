package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Contract section 37 (`API_40.md`, SDK 4.0.5), `vectors/api_40.json` of contract 9fa3085 (kept in the test resources,
 * byte for byte): `routes` (18), `classes` (21), `buckets`, the accepted `telemetry` entries rebuilt by the SDK, and
 * `sends` (9 cases of one install's steps through the real [Telemetry] store on a fake clock: the bodies it seals).
 * Each test fails when it reads fewer cases than the file holds.
 */
class ApiVectorsTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val dirs = ArrayList<File>()
    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel8", "tensor_g3", 14, "14"))

    @After
    fun cleanUp() {
        dirs.forEach { it.deleteRecursively() }
        ApiCounts.send = true
    }

    private val bytes: ByteArray by lazy { javaClass.getResourceAsStream("/steering/api_40.json")!!.use { it.readBytes() } }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any?> by lazy { Json.parse(String(bytes, Charsets.UTF_8)) as Map<String, Any?> }

    @Test
    fun theContractsCopyIsByteForByte() {
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "api_40.json").takeIf { it.isFile } ?: return
        org.junit.Assert.assertArrayEquals(theirs.readBytes(), bytes)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theRoutes() {
        val cases = doc["routes"] as List<Map<String, Any?>>
        assertEquals(18, cases.size)
        for (c in cases) assertEquals("${c["method"]} ${c["path"]}", c["route"], ApiRoutes.of(c["method"] as String, c["path"] as String))
        assertEquals(ApiRoutes.ALL, (doc["telemetry"] as Map<String, Any?>)["routes"])
    }

    private fun answer(route: String, a: Map<*, *>): Pair<ApiClass.Reading, String?> {
        val status = (a["status"] as? Number)?.toInt()
        val err = a["error"] as? String
        return ApiClass.of(route, status, taken = a["not_answer"] != true, apiError = a["json_error"] == true, conditional = a["conditional"] == true,
            cut = a["cut"] == true, noStatus = if (err == null || err == "other") "no_answer" else err)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theClasses() {
        val cases = doc["classes"] as List<Map<String, Any?>>
        assertEquals(21, cases.size)
        for (c in cases) {
            val (reading, cls) = answer(c["route"] as String, c["answer"] as Map<*, *>)
            assertEquals(c["name"] as String, c["class"], cls)
            assertEquals(c["name"] as String, c["reading"], when (reading) {
                ApiClass.Reading.TAKEN -> "taken"
                ApiClass.Reading.REFUSAL -> "refusal"
                ApiClass.Reading.SLOW_DOWN -> "slow_down"
                ApiClass.Reading.UNREACHABLE -> "unreachable"
            })
        }
        // the one mapper of hosts and api (37.8 item 1)
        assertEquals((doc["telemetry"] as Map<String, Any?>)["fail_keys"], FailClass.KEYS)
        assertEquals((doc["telemetry"] as Map<String, Any?>)["proto_keys"], FailClass.PROTO_KEYS)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theBuckets() {
        val b = doc["buckets"] as Map<String, Any?>
        assertEquals((b["total_ms_bounds"] as List<Number>).map { it.toDouble() }, ApiCounts.MS_BOUNDS.toList())
        assertEquals((b["connect_ms_bounds"] as List<Number>).map { it.toDouble() }, ApiCounts.MS_BOUNDS.toList())
        assertEquals((b["ready_s_bounds"] as List<Number>).map { it.toDouble() }, ApiCounts.S_BOUNDS.toList())
        for (x in b["ms"] as List<Map<String, Any?>>) assertEquals("${x["ms"]} ms", (x["bucket"] as Number).toInt(), ApiCounts.bucket((x["ms"] as Number).toDouble(), ApiCounts.MS_BOUNDS))
        for (x in b["s"] as List<Map<String, Any?>>) assertEquals("${x["s"]} s", (x["bucket"] as Number).toInt(), ApiCounts.bucket((x["s"] as Number).toDouble(), ApiCounts.S_BOUNDS))
    }

    /** Numbers as whole numbers, `fail` and `proto` without zeros (a key left out is 0). */
    private fun norm(v: Any?, key: String? = null): Any? = when (v) {
        is Number -> v.toLong()
        is Map<*, *> -> v.entries.mapNotNull { (k, x) ->
            val n = norm(x, k as String)
            if ((key == "fail" || key == "proto") && n == 0L) null else k to n
        }.toMap().toSortedMap()
        is List<*> -> v.map { norm(it) }
        else -> v
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theAcceptedEntriesAsTheSdkBuildsThem() {
        val t = doc["telemetry"] as Map<String, Any?>
        val api = t["api"] as List<Map<String, Any?>>
        val ready = t["ready"] as List<Map<String, Any?>>
        assertEquals(34, api.size)
        assertEquals(8, ready.size)
        var built = 0
        for (c in api.filter { it["accepted"] == true }) {
            val a = DayAggregate()
            for (e in c["api"] as List<Map<String, Any?>>) {
                val x = ApiEntry()
                x.requests = (e["requests"] as Number).toInt()
                (e["fail"] as Map<*, *>).forEach { (k, n) -> x.fail[k as String] = (n as Number).toInt() }
                (e["total_ms"] as List<*>).forEachIndexed { i, n -> x.total[i] = (n as Number).toInt() }
                x.newConn = (e["new_conn"] as Number).toInt(); x.reused = (e["reused"] as Number).toInt()
                (e["connect_ms"] as List<*>).forEachIndexed { i, n -> x.connect[i] = (n as Number).toInt() }
                (e["proto"] as Map<*, *>).forEach { (k, n) -> x.proto[FailClass.PROTO_KEYS.indexOf(k as String)] = (n as Number).toInt() }
                (e["moves"] as List<*>).forEach { m -> m as Map<*, *>; x.moves[(m["to"] as String) to (m["why"] as String)] = (m["n"] as Number).toInt() }
                a.api[ApiEntry.key(e["host"] as String, e["route"] as String)] = x
            }
            val got = TelemetryPayload.apiEntries(a).map { (norm(it) as Map<String, Any?>) - "day_first" }
            val want = (c["api"] as List<Map<String, Any?>>).map { (norm(it) as Map<String, Any?>) - "day_first" }
            assertEquals(c["name"] as String, want, got)
            built++
        }
        for (c in ready.filter { it["accepted"] == true }) {
            val r = c["ready"] as Map<String, Any?>
            val x = ReadyCounts()
            (r["first"] as List<*>).forEachIndexed { i, n -> x.first[i] = (n as Number).toInt() }
            (r["later"] as List<*>).forEachIndexed { i, n -> x.later[i] = (n as Number).toInt() }
            x.notReady = (r["not_ready"] as Number).toInt()
            assertEquals(c["name"] as String, norm(r), norm(x.json((r["day_first"] as Number).toInt() == 1)))
            built++
        }
        assertTrue(built >= 12)
    }

    /**
     * 37.8 item 6: an idle install. Each send is an events request counted in the next delta; for an hour of send
     * points (every 15 minutes) nothing is sealed, and the first delta with other content carries the held counts.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun anIdleInstallSendsNothingUntilItHasSomethingElse() {
        val dir = Files.createTempDirectory("tj-api40-idle-").toFile().also { dirs += it }
        var now = java.time.LocalDate.parse("2026-11-24").atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli() + 10 * 3_600_000L
        val t = Telemetry(dir) { now }
        val sealed = { (File(dir, "sealed").listFiles() ?: emptyArray()).count { it.name.endsWith(".json") } }
        repeat(4) {
            // the send of the previous delta, taken
            t.api(HostNames.API[0], "events", ApiRequest(null, 60.0, true, null, "h1"))
            assertEquals("a delta of the events route's own taken sends is not sealed", 0, t.seal(ctx))
            now += Telemetry.SEND_INTERVAL_MS
        }
        assertEquals(0, sealed())
        // then a take, or here a launch: the next send point carries the held counts beside it
        t.launch()
        assertEquals(1, t.seal(ctx))
        val body = Json.parse(File(dir, "sealed").listFiles()!!.single { it.name.endsWith(".json") }.readText()) as Map<String, Any?>
        val api = body["api"] as List<Map<String, Any?>>
        assertEquals(listOf("events"), api.map { it["route"] })
        assertEquals(4.0, api[0]["requests"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theSends() {
        val cases = doc["sends"] as List<Map<String, Any?>>
        assertEquals("9 cases, and 37.4's 5 of an idle install", 14, cases.size)
        val day0 = java.time.LocalDate.parse("2026-11-24").atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        for (c in cases) {
            val name = c["name"] as String
            val dir = Files.createTempDirectory("tj-api40-").toFile().also { dirs += it }
            var now = day0 + 10 * 3_600_000L
            val t = Telemetry(dir) { now }
            val bodies = ArrayList<Map<String, Any?>>()
            val seen = HashSet<String>()
            fun collect() {
                for (f in (File(dir, "sealed").listFiles() ?: emptyArray()).filter { it.name.endsWith(".json") }.sortedBy { it.name }) {
                    if (seen.add(f.name)) bodies += Json.parse(f.readText()) as Map<String, Any?>
                }
            }
            for (s in c["steps"] as List<List<Any?>>) {
                when (s[0]) {
                    "call" -> {
                        val route = s[1] as String
                        val hosts = s[2] as List<String>
                        val answers = s[3] as List<Map<String, Any?>>
                        for ((i, a) in answers.withIndex()) {
                            val (reading, cls) = answer(route, a)
                            val status = (a["status"] as? Number)?.toInt()
                            val whole = status != null && a["cut"] != true
                            val reused = when (a["conn"]) { "new" -> false; "reused" -> true; else -> null }
                            t.api(hosts[i], route, ApiRequest(cls, if (whole) (a["ms"] as? Number)?.toDouble() else null, reused,
                                (a["connect_ms"] as? Number)?.toDouble(), a["proto"] as? String))
                            if (reading != ApiClass.Reading.UNREACHABLE) break
                            if (i + 1 < hosts.size) t.apiMove(hosts[i], route, hosts[i + 1], cls!!)
                        }
                    }
                    "ready" -> when (s[1]) {
                        "not_ready" -> t.ready(false, null)
                        else -> t.ready(s[1] == "first", (s[2] as Number).toDouble())
                    }
                    // `other`: the delta carries something beside api and ready (here a launch)
                    "seal" -> { if (s.getOrNull(1) == "other") t.launch(); t.seal(ctx); collect() }
                    "midnight" -> { if (s.getOrNull(1) == "other") t.launch(); now = day0 + 86_400_000L + 1_000 }
                    "off" -> t.enabled = false
                    else -> throw AssertionError("$name: a step ${s[0]}")
                }
            }
            val want = c["bodies"] as List<Map<String, Any?>>
            assertEquals("$name: the bodies", want.size, bodies.size)
            for ((i, w) in want.withIndex()) {
                val b = bodies[i]
                assertEquals("$name body $i: its day", w["day"], b["day"])
                assertEquals("$name body $i: api", norm(w["api"] ?: emptyList<Any?>()), norm(b["api"] ?: emptyList<Any?>()))
                assertEquals("$name body $i: ready", norm(w["ready"]), norm(b["ready"]))
            }
        }
    }
}
