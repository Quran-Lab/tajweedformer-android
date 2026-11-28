package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.CloudBridge
import ai.quranlab.tajweedformer.DownloadEnd
import ai.quranlab.tajweedformer.DownloadResult
import ai.quranlab.tajweedformer.DownloadWork
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.KeptBytes
import ai.quranlab.tajweedformer.OwedDownload
import ai.quranlab.tajweedformer.OwedRecord
import ai.quranlab.tajweedformer.SdkInfo
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The server's checks of 38.8's fields of a `downloads` entry, line for line `downloads_problem` of the contract's
 * tools/continuity40.py: the first field it refuses, or null. [continued] and [restarted] are the lists the server
 * takes (the vectors' `constants`). [StubQlab] runs it on every `downloads` entry it is sent.
 */
internal object ContinuityRules {
    /** The five fields, taken in the bodies of SDK 4.0.5 and later only. */
    val FIELDS = listOf("resumed_kb", "resume_ms", "continued", "handed", "restarted")
    val CONTINUED = listOf("start", "call", "system")
    val RESTART_WHY = listOf("validator", "too_long", "hash", "map", "other")
    const val RESUME_MS_COUNTS = 9

    private fun count(v: Any?): Boolean = v is Number && v !is Boolean && v.toDouble() == Math.floor(v.toDouble()) &&
        v.toDouble() in 0.0..10_000_000.0

    private fun n(v: Any?): Double = (v as? Number)?.toDouble() ?: 0.0

    fun problem(e: Map<*, *>, continued: List<String> = CONTINUED, restarted: List<String> = RESTART_WHY): String? {
        for (k in listOf("resumed_kb", "handed")) if (e.containsKey(k) && !count(e[k])) return k
        if (e.containsKey("resume_ms")) {
            val v = e["resume_ms"]
            if (v !is List<*> || v.size != RESUME_MS_COUNTS || !v.all { count(it) }) return "resume_ms"
        }
        for ((field, keys) in listOf("continued" to continued, "restarted" to restarted)) {
            if (!e.containsKey(field)) continue
            val o = e[field] as? Map<*, *> ?: return field
            for ((k, v) in o) if (k !in keys || !count(v)) return "$field.$k"
        }
        val ms = (e["resume_ms"] as? List<*>)?.sumOf { n(it) } ?: 0.0
        if (ms > n((e["continued"] as? Map<*, *>)?.get("start"))) return "resume_ms"
        if (n(e["resumed_kb"]) != 0.0 && ((e["continued"] as? Map<*, *>)?.values?.sumOf { n(it) } ?: 0.0) == 0.0) return "resumed_kb"
        return null
    }
}

/**
 * Contract 38.8 (SDK 4.0.5), `continuity_40.json` of contract 9fa3085 (byte for byte): `telemetry` (11 entries the server
 * takes or refuses) and `resume_ms_buckets` (12). Each accepted entry's continuity fields are built by the SDK's own
 * recording ([Telemetry.downloadEnded]) and payload ([TelemetryPayload]), and come out as the vector's; each refused
 * entry, put into a day file as it is (or into the counts in memory), comes out as a body the server takes. Fails when it
 * reads fewer cases than the file holds. The bodies are a 4.0.5 SDK's ([TelemetryPayload.sdkVersion]): the server takes
 * the fields from 4.0.5 on, and the SDK holds them in a body of an earlier version.
 */
class Continuity38VectorsTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val dirs = ArrayList<File>()
    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel8", "tensor_g3", 14, "14"))
    private val rev = "4.0.5"
    private val build = "d4644956d4644956d4644956d4644956d4644956"
    private val fields = listOf("resumed_kb", "resume_ms", "continued", "handed", "restarted")

    @Before
    fun asA405Sdk() {
        TelemetryPayload.sdkVersion = "4.0.5"
    }

    @After
    fun cleanUp() {
        dirs.forEach { it.deleteRecursively() }
        DownloadCounts.sendContinuity = true
        TelemetryPayload.sdkVersion = SdkInfo.VERSION
    }

    private fun temp(): File = Files.createTempDirectory("tj-cont38-").toFile().also { dirs += it }

    private val bytes: ByteArray by lazy { javaClass.getResourceAsStream("/steering/continuity_40.json")!!.use { it.readBytes() } }

    @Suppress("UNCHECKED_CAST")
    private val doc: Map<String, Any?> by lazy { Json.parse(String(bytes, Charsets.UTF_8)) as Map<String, Any?> }

    @Suppress("UNCHECKED_CAST")
    private val constants: Map<String, Any?> get() = doc["constants"] as Map<String, Any?>

    private val bounds: List<Long> get() = (constants["RESUME_MS_BOUNDS"] as List<*>).map { (it as Number).toLong() }

    /** Every number as a Long, lists and maps alike. */
    private fun norm(v: Any?): Any? = when (v) {
        is Boolean -> v
        is Number -> v.toLong()
        is List<*> -> v.map { norm(it) }
        is Map<*, *> -> v.entries.associate { it.key to norm(it.value) }
        else -> v
    }

    /** The continuity fields of an entry (absent: left out). */
    private fun continuity(e: Map<*, *>?): Map<String, Any?> = fields.filter { e?.containsKey(it) == true }.associateWith { norm(e!![it]) }

    private fun rules(e: Map<*, *>) = ContinuityRules.problem(e, constants["CONTINUED"] as List<String>, constants["RESTART_WHY"] as List<String>)

    @Suppress("UNCHECKED_CAST")
    private fun entries(body: Map<String, Any?>?): List<Map<String, Any?>> = (body?.get("downloads") as? List<Map<String, Any?>>) ?: emptyList()

    @Test
    fun theContractsCopyIsByteForByte() {
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "continuity_40.json").takeIf { it.isFile } ?: return
        assertArrayEquals(theirs.readBytes(), bytes)
    }

    @Test
    fun theConstantsAreTheContracts() {
        assertEquals(bounds, DownloadCounts.RESUME_MS_BOUNDS)
        assertEquals(constants["RESTART_WHY"], DownloadCounts.RESTART_WHY)
        assertEquals(constants["CONTINUED"], DownloadCounts.CONTINUED)
        assertEquals(ContinuityRules.CONTINUED, DownloadCounts.CONTINUED)
        assertEquals(ContinuityRules.RESTART_WHY, DownloadCounts.RESTART_WHY)
        assertEquals(ContinuityRules.RESUME_MS_COUNTS, bounds.size + 1)
    }

    /** A time of each `resume_ms` count: its lower bound (0 for the first). */
    private fun msOf(bucket: Int): Long = if (bucket == 0) 0L else bounds[bucket - 1]

    /**
     * The download ends that make [entry]'s counts: one per `continued` count (the kept kB on the first, the times of
     * `resume_ms` on the `start` ones, `handed` on the first ones), and one with the `restarted` counts.
     */
    private fun endsOf(entry: Map<*, *>): List<TajweedObserver.DownloadEnded> {
        val out = ArrayList<TajweedObserver.DownloadEnded>()
        val cont = (entry["continued"] as? Map<*, *>) ?: emptyMap<String, Any?>()
        val times = ArrayDeque<Long>()
        (entry["resume_ms"] as? List<*>)?.forEachIndexed { i, n -> repeat((n as Number).toInt()) { times.addLast(msOf(i)) } }
        var kb = (entry["resumed_kb"] as? Number)?.toLong() ?: 0L
        var handed = (entry["handed"] as? Number)?.toInt() ?: 0
        for (k in ContinuityRules.CONTINUED) repeat(((cont[k] as? Number)?.toInt() ?: 0)) {
            out += TajweedObserver.DownloadEnded(rev, "android-cpu", build, resumed = kb > 0, resumedKb = kb, continued = k,
                handed = handed-- > 0, resumeMs = if (k == "start") times.removeFirstOrNull() else null)
            kb = 0
        }
        assertTrue("every handed and resume_ms count has its download", handed <= 0 && times.isEmpty())
        (entry["restarted"] as? Map<*, *>)?.let { r ->
            out += TajweedObserver.DownloadEnded(rev, "android-cpu", build, restarted = r.entries.associate { (k, v) -> k as String to (v as Number).toInt() })
        }
        return out
    }

    /** A day file with one `downloads` entry: the base counts and [entry]'s fields as they are. */
    private fun dayWith(entry: Map<*, *>): DayAggregate = DayAggregate.fromStore(Json.parse(Json.write(linkedMapOf(
        "cohorts" to emptyList<Any?>(),
        "downloads" to listOf(linkedMapOf<String, Any?>("revision" to rev, "build" to build, "profile" to "android-cpu", "bytes" to 5000,
            "success" to 1, "failed" to 0, "resumed" to 1).apply { for ((k, v) in entry) put(k as String, v) }),
    ))))

    @Suppress("UNCHECKED_CAST")
    private fun body(a: DayAggregate): Map<String, Any?>? =
        TelemetryPayload.build("2026-11-23", a, ctx, "0".repeat(32))?.let { Json.parse(String(it, Charsets.UTF_8)) as Map<String, Any?> }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theTelemetryCases() {
        val cases = doc["telemetry"] as List<Map<String, Any?>>
        assertEquals("38.10: telemetry (11)", 11, cases.size)
        var read = 0
        for ((i, c) in cases.withIndex()) {
            val entry = c["entry"] as Map<*, *>
            val refused = c["refused"] as String?
            val name = "telemetry[$i] ${Json.write(entry)}"
            // the server's checks, as the test reads them, give the vector's verdict
            assertEquals(name, refused, rules(entry))
            if (refused == null) {
                // the SDK's own counts: the download ends that make them, recorded, then the body
                val t = Telemetry(temp(), { 1_795_000_000_000L })
                t.download(TajweedObserver.Download(rev, "android-cpu", 5000, true, false, build))
                for (e in endsOf(entry)) t.downloadEnded(e)
                val got = entries(t.peek(ctx)).single()
                assertEquals("$name: built from its downloads", continuity(entry), continuity(got))
                assertNull(name, rules(got))
                // and kept in the day file as they are, then sent the same
                val again = entries(body(dayWith(entry))).single()
                assertEquals("$name: from the day file", continuity(entry), continuity(again))
            } else {
                // the refused entry in a day file: what the SDK sends of it is taken, and is not the entry's refused field
                val got = entries(body(dayWith(entry))).single()
                assertNull("$name: the SDK's body of it: ${Json.write(got)}", rules(got))
                assertFalse("$name: the SDK sent what the server refuses", continuity(got) == continuity(entry))
            }
            read++
        }
        assertEquals("every case of the file", cases.size, read)
    }

    /**
     * The counts in memory set past what any recording makes (a count below 0, keys outside the lists, more resume times
     * than starts, kB with no continued download): the body is still one the server takes, the largest `resume_ms` counts
     * giving way, and every count bounded.
     */
    @Test
    fun noCountsInMemoryMakeABodyTheServerRefuses() {
        val shapes = listOf<(DownloadCounts) -> Unit>(
            { it.resumedKb = -1 },
            { it.resumedKb = 10 },
            { it.resumeMs[1] = 1 },
            { it.resumeMs[8] = 3; it.resumeMs[0] = 1; it.continued["start"] = 2 },
            { it.continued["later"] = 1 },
            { it.restarted["cut"] = 1 },
            { it.handed = -4 },
            { it.resumedKb = 50_000_000_000; it.continued["call"] = Int.MAX_VALUE; it.handed = Int.MAX_VALUE; it.restarted["hash"] = Int.MAX_VALUE },
            { it.resumeMs.fill(Int.MAX_VALUE); it.continued["start"] = Int.MAX_VALUE },
        )
        for ((i, shape) in shapes.withIndex()) {
            val a = DayAggregate()
            a.downloads[DownloadKey(rev, "android-cpu", build)] = DownloadCounts(5000, 1, 0, 1).also(shape)
            val got = entries(body(a)).single()
            assertNull("shape $i: ${Json.write(got)}", rules(got))
        }
        // the trimmed one: 2 starts, 4 times: the two largest go
        val a = DayAggregate()
        a.downloads[DownloadKey(rev, "android-cpu", build)] = DownloadCounts(5000, 1, 0, 1).also(shapes[3])
        assertEquals(listOf(1L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 1L), norm(entries(body(a)).single()["resume_ms"]))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theResumeMsBuckets() {
        val cases = doc["resume_ms_buckets"] as List<Map<String, Any?>>
        assertEquals("38.10: resume_ms_buckets (12)", 12, cases.size)
        val t = Telemetry(temp(), { 1_795_000_000_000L })
        val want = LongArray(bounds.size + 1)
        var read = 0
        for (c in cases) {
            val ms = (c["ms"] as Number).toLong()
            val bucket = (c["bucket"] as Number).toInt()
            assertEquals("$ms ms", bucket, DownloadCounts.resumeBucket(ms))
            t.downloadEnded(TajweedObserver.DownloadEnded(rev, "android-cpu", build, resumed = true, resumedKb = 1, continued = "start", resumeMs = ms))
            want[bucket]++
            read++
        }
        assertEquals("every case of the file", cases.size, read)
        val got = entries(t.peek(ctx)).single()
        assertEquals(want.toList(), norm(got["resume_ms"]))
        assertEquals(mapOf("start" to cases.size.toLong()), norm(got["continued"]))
        assertEquals(cases.size.toLong(), norm(got["resumed"]))
        assertNull(rules(got))
    }

    /** `resume_ms` is counted only beside `continued.start`: a download another carrier continued, or none, has no time. */
    @Test
    fun aTimeIsCountedOnlyWithTheStartsResume() {
        val t = Telemetry(temp(), { 1_795_000_000_000L })
        t.downloadEnded(TajweedObserver.DownloadEnded(rev, "android-cpu", build, resumed = true, resumedKb = 3, continued = "system", handed = true, resumeMs = 120))
        t.downloadEnded(TajweedObserver.DownloadEnded(rev, "android-cpu", build, resumeMs = 120, resumedKb = 9))
        t.downloadEnded(TajweedObserver.DownloadEnded(rev, "android-cpu", build, continued = "later", resumeMs = 120))
        val got = entries(t.peek(ctx)).single()
        assertEquals(mapOf("resumed_kb" to 3L, "continued" to mapOf("system" to 1L), "handed" to 1L), continuity(got))
        assertNull(rules(got))
    }

    /**
     * The switch off ([DownloadCounts.sendContinuity]), or a body of an SDK before 4.0.5 (the server refuses the fields
     * there): the counts are kept with the day across send points (a new process too), and never sent; an entry that
     * holds only them is no entry of the body, and no reason to send one. Switched on, in a 4.0.5 body, the next send
     * point sends them.
     */
    @Test
    fun switchedOffTheCountsAreKeptAndNotSent() = held({ DownloadCounts.sendContinuity = false }) { DownloadCounts.sendContinuity = true }

    @Test
    fun belowSdk405TheCountsAreKeptAndNotSent() = held({ TelemetryPayload.sdkVersion = "4.0.4" }) { TelemetryPayload.sdkVersion = "4.0.5" }

    private fun held(hold: () -> Unit, release: () -> Unit) {
        val dir = temp()
        val clock = { 1_795_000_000_000L }
        hold()
        val t = Telemetry(dir, clock)
        t.download(TajweedObserver.Download(rev, "android-cpu", 5000, true, false, build))
        t.downloadEnded(TajweedObserver.DownloadEnded(rev, "android-cpu", build, resumed = true, resumedKb = 20, continued = "call",
            restarted = mapOf("hash" to 1)))
        assertEquals(1, t.seal(ctx))
        val sent = Json.parse(t.pendingReports().single().readText()) as Map<*, *>
        val e = entries(sent as Map<String, Any?>).single()
        assertEquals(emptyMap<String, Any?>(), continuity(e))
        assertEquals(1L, norm(e["resumed"]))
        assertTrue("held counts alone are nothing to send", t.openDays().isEmpty())
        assertEquals(0, t.seal(ctx))
        // a new process of the install, the fields sent again (the switch on, a 4.0.5 body): they go with its next send point
        release()
        val t2 = Telemetry(dir, clock)
        assertEquals(listOf(Day.of(clock())), t2.openDays())
        assertEquals(1, t2.seal(ctx))
        val later = t2.pendingReports().map { Json.parse(it.readText()) as Map<String, Any?> }.single { it["report_id"] != sent["report_id"] }
        val e2 = entries(later).single()
        assertEquals(mapOf("resumed_kb" to 20L, "continued" to mapOf("call" to 1L), "restarted" to mapOf("hash" to 1L)), continuity(e2))
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf("bytes", "success", "failed", "resumed").map { norm(e2[it]) })
        assertNull(rules(e2))
        assertEquals(0, t2.seal(ctx))
    }

    /**
     * Through [CloudBridge] to the stand-in's `POST /v1/events` (which runs [ContinuityRules] on every entry): a download
     * of two files that both went on from kept bytes is `resumed` once (until 4.0.4, once per file), with its kB and who
     * carried it; the stand-in takes the body.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun aDownloadIsResumedOnceWhateverItsFiles() {
        val stub = StubQlab()
        try {
            val c = stub.cloud(temp())
            c.refreshConfig()
            val br = CloudBridge(c)
            br.onDownloadFinished(DownloadResult("layers.zfw.qle", "weights", 3_000, 4_063, 1_063, true, revision = "4.0.0"))
            br.onDownloadFinished(DownloadResult("frames.zfw.qle", "frames", 200, 1_263, 1_063, true, revision = "4.0.0"))
            br.onDownloadEnded(DownloadEnd("4.0.0", "weights", 2_126, "call", false, null, mapOf("other" to 1)))
            // a file of no model version is no download of a model
            br.onDownloadEnded(DownloadEnd("", "weights", 9_000, "call", false, null, emptyMap()))
            c.background()
            c.deliver()
            val ev = stub.seen("/v1/events").last()
            assertTrue("the stand-in took it", c.telemetry.pendingReports().isEmpty())
            val e = entries(ev.json!!).single()
            assertEquals(2L, norm(e["success"]))
            assertEquals(1L, norm(e["resumed"]))
            assertEquals(mapOf("resumed_kb" to 2L, "continued" to mapOf("call" to 1L), "restarted" to mapOf("other" to 1L)), continuity(e))
        } finally {
            stub.close()
        }
    }

    @Test
    fun theLeaseVectors() {
        @Suppress("UNCHECKED_CAST")
        val cases = doc["lease"] as List<Map<String, Any?>>
        var n = 0
        for (c in cases) {
            val got = KeptBytes.onLease(c["confirmed"] as Boolean, KeptBytes.LeaseAnswer.of(c["answer"] as String))
            assertEquals(Json.write(c), c["actions"], got)
            n++
        }
        assertEquals("every case read", 12, n)
        assertEquals(cases.size, n)
    }

    @Test
    fun aRecordOf404IsTheCpuSetsAndConfirmed() {
        // 38.3 item 4 (vector `left_by_404`): the pin alone is the CPU set's download, asked by the app
        val f = File(temp(), "download.json")
        f.writeText(Json.write(linkedMapOf("version" to "4.0")))
        val r = OwedRecord.read(f)!!
        assertEquals("4.0", r.version)
        assertEquals(OwedDownload(OwedDownload.FIRST_INSTALL, null, null, null, OwedDownload.APP, null, true), r.cpu())
        OwedRecord.write(f, r.with(r.cpu()!!.copy(folder = "https://cdn.quranlab.ai/x/", confirmed = false)))
        val back = OwedRecord.read(f)!!
        assertEquals("4.0", back.version)
        assertEquals(1, back.downloads.size)
        assertEquals(false, back.cpu()!!.confirmed)
    }

    @Test
    fun theLeaveVectors() {
        // 38.4: what each platform does for a download in flight when the app leaves; Android's work as it is asked of
        // the system ([DownloadWork], ModelDownloads), its `handed` count in Continued38ClientTest (the work while the app
        // is away). The other platforms' cases are their SDKs'
        @Suppress("UNCHECKED_CAST")
        val cases = doc["leave"] as List<Map<String, Any?>>
        var android = 0
        var others = 0
        for (c in cases) {
            val st = c["state"] as Map<*, *>
            if (st["platform"] != "android") {
                others++
                continue
            }
            android++
            val w = DownloadWork.of((st["api_level"] as Number).toInt())
            @Suppress("UNCHECKED_CAST")
            val acts = (c["actions"] as List<List<Any?>>).map { a -> a.map { norm(it) } }
            assertEquals(c["name"] as String, listOf("work", if (w.keep) "keep" else "replace", w.expedited, w.network), acts.single { it[0] == "work" })
            assertEquals(c["name"] as String, listOf("count", "handed", 1L), acts.single { it[0] == "count" })
        }
        assertEquals("every case read", cases.size, android + others)
        assertEquals(6, cases.size)
        assertEquals(2, android)
    }
}
