package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Contract 34.6, 34.9.1 and 34.9.7: the closed `hosts` body as the server reads it, the test's own reading. */
internal object HostsRules {
    private val BASE = setOf("role", "host", "files", "bytes", "requests", "unreachable", "hedged", "slow_switches", "ttfb_ms", "kbps")
    private val OPTIONAL = setOf("fail", "proto", "day_first", "moves", "outcome")
    private val MOVE_WHY = FailClass.KEYS + listOf("slow", "hedge")
    private val OUTCOME = setOf("moved", "failed", "cancelled", "paused", "ready", "not_ready")

    private fun whole(v: Any?, min: Long = 0) = (v as? Number)?.toDouble()?.let { it >= min && it <= 10_000_000_000_000.0 && it == Math.floor(it) } == true
    private fun count(v: Any?, min: Long = 0) = whole(v, min) && (v as Number).toDouble() <= 10_000_000

    fun takes(hosts: Any?): Boolean {
        val l = hosts as? List<*> ?: return false
        if (l.size > PerHostCounts.MAX_HOSTS) return false
        val seen = HashSet<String>()
        var moves = 0
        for (x in l) {
            val h = x as? Map<*, *> ?: return false
            if (!h.keys.containsAll(BASE) || !(h.keys - BASE).all { it in OPTIONAL }) return false
            if (h["role"] != "models") return false
            val name = h["host"] as? String ?: return false
            if (!HostNames.allowed(name) || name != name.lowercase() || !seen.add(name)) return false
            if (!listOf("files", "bytes", "requests", "unreachable", "hedged", "slow_switches").all { whole(h[it]) }) return false
            val ttfb = h["ttfb_ms"] as? List<*> ?: return false
            val kbps = h["kbps"] as? List<*> ?: return false
            if (ttfb.size != 9 || kbps.size != 10 || !(ttfb + kbps).all { whole(it) }) return false
            if (h.containsKey("fail") && !closed(h["fail"], FailClass.KEYS.toSet())) return false
            if (h.containsKey("proto") && !closed(h["proto"], FailClass.PROTO_KEYS.toSet())) return false
            if (h.containsKey("day_first")) {
                val d = h["day_first"]
                if (d !is Number || (d.toDouble() != 0.0 && d.toDouble() != 1.0)) return false
            }
            if (h.containsKey("moves")) {
                val ms = h["moves"] as? List<*> ?: return false
                val pairs = HashSet<Pair<Any?, Any?>>()
                for (m in ms) {
                    val o = m as? Map<*, *> ?: return false
                    if (o.keys != setOf("to", "why", "n")) return false
                    val to = o["to"] as? String ?: return false
                    if (!HostNames.allowed(to) || to == name) return false
                    if (o["why"] !in MOVE_WHY || !count(o["n"], 1)) return false
                    if (!pairs.add(to to o["why"])) return false
                }
                moves += ms.size
            }
            if (h.containsKey("outcome")) {
                val o = h["outcome"] as? Map<*, *> ?: return false
                if (!o.keys.all { it in OUTCOME }) return false
                for ((k, v) in o) if (k == "failed") { if (!closed(v, FailClass.KEYS.toSet())) return false } else if (!count(v)) return false
            }
        }
        return moves <= PerHostCounts.MAX_MOVES
    }

    private fun closed(v: Any?, keys: Set<String>): Boolean {
        val o = v as? Map<*, *> ?: return false
        return o.all { (k, n) -> k in keys && count(n) }
    }
}

/**
 * Contract 34.9 (SDK 4.0.4's fields and send, in Android from 4.0.5), `steering_40.json` of contract 3c79fdb:
 * `telemetry` (36 cases: the server's verdict by the test's reading, and each accepted body of 34.9 and 34.9.7 built by
 * the SDK from the same counts), and `hosts_send` (8 cases of one install's steps through the real [Telemetry] store
 * with a fake clock: the bodies it seals, in order, and what is sent).
 */
class Steering49VectorsTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val dirs = ArrayList<File>()
    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel8", "tensor_g3", 14, "14"))

    @After
    fun cleanUp() {
        dirs.forEach { it.deleteRecursively() }
        PerHostCounts.sendFailProto = true
        PerHostCounts.sendMoves = true
    }

    private fun temp(): File = Files.createTempDirectory("tj-hosts49-").toFile().also { dirs += it }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any?> by lazy {
        Json.parse(javaClass.getResourceAsStream("/steering/steering_40.json")!!.use { it.readBytes().toString(Charsets.UTF_8) }) as Map<String, Any?>
    }

    /** An entry with numbers as whole numbers, and `fail`, `proto` and `outcome` without their zeros (a key left out is 0). */
    private fun norm(h: Map<*, *>): Map<String, Any?> = h.entries.associate { (k, v) -> k as String to normValue(k, v) }.toSortedMap()

    private fun normValue(k: String, v: Any?): Any? = when {
        v is Number -> v.toLong()
        v is List<*> && k == "moves" -> v.map { norm(it as Map<*, *>) }
        v is List<*> -> v.map { (it as? Number)?.toLong() ?: it }
        v is Map<*, *> -> v.entries.mapNotNull { (a, b) ->
            when (b) {
                is Number -> b.toLong().takeIf { it != 0L }?.let { a as String to it }
                is Map<*, *> -> (a as String) to normValue(a, b)
                else -> a as String to b
            }
        }.toMap().toSortedMap()
        else -> v
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theBodiesOf349AndTheServersVerdicts() {
        val t = doc["telemetry"] as Map<String, Any?>
        assertEquals(FailClass.KEYS, t["fail_keys"])
        assertEquals(FailClass.PROTO_KEYS, t["proto_keys"])
        assertEquals((t["moves_max"] as Number).toInt(), PerHostCounts.MAX_MOVES)
        val cases = t["cases"] as List<Map<String, Any?>>
        assertEquals("34.6's 11, 34.9's 12 and 34.9.7's 13", 36, cases.size)
        for (c in cases) assertEquals(c["name"] as String, c["accepted"], HostsRules.takes(c["hosts"]))
        PerHostCounts.sendFailProto = true
        PerHostCounts.sendMoves = true
        var built = 0
        for (c in cases.drop(11).filter { it["accepted"] == true }) {
            val hosts = c["hosts"] as List<Map<String, Any?>>
            val a = DayAggregate()
            for (h in hosts) {
                val name = h["host"] as String
                val counts = HostCounts.fromStore(h.filterKeys { it !in setOf("fail", "proto", "moves", "outcome") })!!.second
                (h["fail"] as? Map<*, *>)?.forEach { (k, v) -> counts.fail[k as String] = (v as Number).toInt() }
                (h["proto"] as? Map<*, *>)?.forEach { (k, v) -> counts.proto[FailClass.PROTO_KEYS.indexOf(k as String)] = (v as Number).toInt() }
                (h["moves"] as? List<*>)?.forEach { m -> m as Map<*, *>; counts.moves[(m["to"] as String) to (m["why"] as String)] = (m["n"] as Number).toInt() }
                (h["outcome"] as? Map<*, *>)?.forEach { (k, v) ->
                    if (k == "failed") (v as Map<*, *>).forEach { (cls, n) -> counts.outcomeFailed[cls as String] = (n as Number).toInt() }
                    else counts.outcome[k as String] = (v as Number).toInt()
                }
                a.hosts[name] = counts
                a.dayHosts.add(name)
                if ((h["day_first"] as? Number)?.toInt() == 0) a.sealedHosts.add(name)
            }
            val body = TelemetryPayload.build("2026-11-22", a, ctx, "0".repeat(32))?.let { Json.parse(String(it, Charsets.UTF_8)) as Map<String, Any?> }
            val got = (body?.get("hosts") as List<Map<String, Any?>>)
            assertTrue("${c["name"]}: the SDK's body is taken", HostsRules.takes(got))
            // the vector's entries, each field the SDK sends; a field the vector leaves out is the SDK's zero
            for ((i, h) in hosts.withIndex()) {
                val mine = norm(got[i])
                val theirs = norm(h)
                // an empty `moves` or `outcome` is left out by the SDK (34.9.7: a key left out is none)
                for ((k, v) in theirs) assertEquals("${c["name"]}: ${h["host"]} $k", v,
                    mine[k] ?: when (k) { "moves" -> emptyList<Any?>(); "outcome" -> sortedMapOf<String, Any?>(); else -> null })
                if ("day_first" !in theirs) assertEquals(1L, mine["day_first"])
            }
            built++
        }
        assertTrue(built >= 6)
    }

    /** One step's sending: the waiting bodies oldest first, each with the next answer (202, lost, 503, none). */
    private class Wire {
        val posts = ArrayList<Pair<String, Any?>>()
        val counted = LinkedHashSet<String>()
    }

    @Suppress("UNCHECKED_CAST")
    private fun send(t: Telemetry, answers: List<Any?>?, ids: Map<String, String>, wire: Wire) {
        val pending = t.pendingReports()
        val list = answers ?: List(pending.size) { 202.0 }
        for ((i, f) in pending.withIndex()) {
            if (i >= list.size) break
            val id = ids[Regex("\\.([0-9a-f]{32})\\.json$").find(f.name)!!.groupValues[1]]!!
            val a = list[i]
            when (a) {
                "none" -> { wire.posts += id to "not sent"; return }
                "lost" -> { wire.posts += id to "lost"; wire.counted += id }
                503.0 -> { wire.posts += id to 503L; return }
                else -> { wire.posts += id to 202L; wire.counted += id; t.dropReport(f) }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theSendAfterADownload() {
        val hs = doc["hosts_send"] as Map<String, Any?>
        assertEquals((hs["dl_sends"] as Number).toInt(), PerHostCounts.dlSends)
        val cases = hs["cases"] as List<Map<String, Any?>>
        assertEquals(8, cases.size)
        val day0 = java.time.LocalDate.parse((hs["days"] as List<String>)[0]).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        for (c in cases) {
            val name = c["name"] as String
            val dir = temp()
            var now = day0 + 10 * 3_600_000L
            val clock = { now }
            var t = Telemetry(dir, clock)
            val sealed = ArrayList<Map<String, Any?>>()
            // the SDK's report ids, r1, r2, ... in seal order
            val ids = LinkedHashMap<String, String>()
            val sealedDir = File(dir, "sealed")
            fun collect() {
                val files = (sealedDir.listFiles() ?: emptyArray()).filter { it.name.endsWith(".json") }.sortedBy { it.name }
                for (f in files) {
                    val id = Regex("\\.([0-9a-f]{32})\\.json$").find(f.name)!!.groupValues[1]
                    if (id in ids) continue
                    ids[id] = "r${ids.size + 1}"
                    sealed += Json.parse(f.readText()) as Map<String, Any?>
                }
            }
            val wire = Wire()
            for (s in c["steps"] as List<Map<String, Any?>>) {
                when (s["do"]) {
                    "count" -> t.addForTest(s["host"] as String, s["add"] as Map<*, *>)
                    "download_end" -> { t.sealHosts(ctx); collect(); send(t, s["answers"] as List<Any?>?, ids, wire) }
                    "send_point" -> { t.seal(ctx); collect(); send(t, s["answers"] as List<Any?>?, ids, wire) }
                    "midnight" -> now = day0 + 86_400_000L + 1_000
                    "restart" -> { t = Telemetry(dir, clock); t.seal(ctx); collect(); send(t, s["answers"] as List<Any?>?, ids, wire) }
                    "analytics_off" -> t.enabled = false
                    else -> throw AssertionError("$name: a step ${s["do"]}")
                }
            }
            val want = c["sealed"] as List<Map<String, Any?>>
            assertEquals("$name: the bodies sealed", want.size, sealed.size)
            for ((i, w) in want.withIndex()) {
                val b = sealed[i]
                assertEquals("$name ${w["id"]}: its day", w["day"], b["day"])
                if (w["kind"] == "download") {
                    // 34.9.2 item 2: the head, cohorts [], report_id and hosts, nothing else
                    assertEquals("$name ${w["id"]}", setOf("v", "day", "product", "platform", "sdk_version", "app_version", "device", "cohorts", "report_id", "hosts"), b.keys)
                    assertEquals(emptyList<Any?>(), b["cohorts"])
                }
                val wh = (w["hosts"] as List<Map<String, Any?>>).map { norm(it) }
                val bh = ((b["hosts"] as? List<Map<String, Any?>>) ?: emptyList()).map { norm(it) }
                assertEquals("$name ${w["id"]}: its hosts", wh, bh)
            }
            val posts = (c["posts"] as List<Map<String, Any?>>).map { p ->
                p["id"] as String to when (val a = p["answer"]) { is Number -> a.toLong(); else -> a }
            }
            assertEquals("$name: what was sent", posts, wire.posts)
            assertEquals("$name: nothing waits", (c["waiting"] as List<*>).size, t.pendingReports().size)
        }
    }

    @Test
    fun theWireBodyOfASendAfterADownload() {
        @Suppress("UNCHECKED_CAST")
        val w = (doc["hosts_send"] as Map<String, Any?>)["wire_body"] as Map<String, Any?>
        assertTrue(HostsRules.takes(w["hosts"]))
    }
}
