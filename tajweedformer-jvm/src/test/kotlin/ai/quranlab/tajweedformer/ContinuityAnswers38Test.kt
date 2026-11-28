package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.DownloadRuleServer.Do
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Contract 38.6 (SDK 4.0.5), `continuity_40.json` `answer` (9 cases): the first answer to a resume and what it does
 * (`go_on`, `failed_attempt`, `beside`, `restart`) and which start-over it counts, replayed through the downloader's own
 * resume ([ModelDownloader.fetch]) against a server that gives that answer. The file and the kept bytes are the vectors'
 * scaled by 1/64 (54,765,312 bytes from 20,000,000: 855,708 from 312,500). A case that is not a single partial file
 * (`single` false) is a part 4.0.1 left in 8 MiB ranges, with its map, its first range complete (9 MiB, from 8 MiB).
 * Fails when it read fewer cases than the file holds. The relaunch case `ranges_401` (4.0.1's ranges, their validator
 * gone) is replayed here too, at the vectors' own size: its 8 MiB ranges do not fit the test build's weights.
 */
class ContinuityAnswers38Test : OpenChecked() {
    private val dirs = ArrayList<File>()
    private val servers = ArrayList<DownloadRuleServer>()

    private fun dir() = Files.createTempDirectory("tj-ans38-").toFile().also { dirs.add(it) }

    @After
    fun stop() {
        servers.forEach { it.close() }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Suppress("UNCHECKED_CAST")
    private val cases: List<Map<String, Any?>> by lazy {
        val doc = Json.parse(String(javaClass.getResourceAsStream("/steering/continuity_40.json")!!.readBytes(), Charsets.UTF_8)) as Map<String, Any?>
        doc["answer"] as List<Map<String, Any?>>
    }

    private fun n(v: Any?): Long = (v as Number).toLong()

    /** The server's answer for the case: the plan of its first request, and of every one after it. */
    private fun plan(a: Map<*, *>, from: Long, size: Long): (String, String?, Int) -> Do {
        val first: Do = when (val status = n(a["status"]).toInt()) {
            206 -> when {
                a["start"] != null && n(a["start"]) / 64 != from -> Do.WrongStart206(n(a["start"]) / 64 - from)
                a["total"] != null && n(a["total"]) != 54_765_312L -> Do.WrongTotal206(n(a["total"]) - 54_765_312L)
                else -> Do.Serve
            }
            200 -> if (n(a["length"]) == 54_765_312L) Do.Whole else Do.ShortOk(n(a["length"]))
            else -> Do.Status(status)
        }
        return { _, _, k -> if (k == 1) first else Do.Serve }
    }

    @Test
    fun theAnswerVectors() {
        var read = 0
        for (c in cases) {
            read++
            val name = c["name"] as String
            val f = c["file"] as Map<*, *>
            val a = c["answer"] as Map<*, *>
            val single = f["single"] as Boolean
            val size = if (single) n(f["size"]) / 64 else 9L shl 20
            val from = if (single) n(f["from"]) / 64 else 8L shl 20
            val ifRange = f["if_range"] as Boolean
            val bytes = ByteArray(size.toInt()).also { java.util.Random(name.hashCode().toLong()).nextBytes(it) }
            val served = dir()
            File(served, "m.bin").writeBytes(bytes)
            val server = DownloadRuleServer(served).also { servers += it }
            val root = dir()
            val e = ModelManifest.FileEntry("m.bin", size, sha(bytes), listOf("*"), "*", "*", "weights",
                ModelManifest.Need.REQUIRED, ModelManifest.Encoding.IDENTITY)
            val part = File(root, "m.bin.part")
            val validator = File(root, "m.bin.part.v")
            val map = File(root, "m.bin" + RangedFetch.MAP_SUFFIX)
            if (single) {
                part.writeBytes(bytes.copyOf(from.toInt()))
                if (ifRange) validator.writeText(server.etag)
                // a Range sent alone: no validator kept (another host gave the bytes), and the server ignores If-Range
            } else {
                // 4.0.1's 8 MiB ranges: the first complete (the part pre-sized), its map; If-Range only with a validator
                part.writeBytes(bytes.copyOf(size.toInt()).also { b -> for (i in from.toInt() until b.size) b[i] = 0 })
                map.writeText(Json.write(linkedMapOf("v" to 1, "size" to size, "range" to from, "done" to listOf(0))))
                if (ifRange) validator.writeText(server.etag)
            }
            server.plan = plan(a, from, size)
            val keptBefore = part.readBytes()
            val tally = DownloadTally(DownloadCarrier.APP_CALL)
            val d = ModelDownloader(root, server.base, UrlConnectionTransport(), null, RangePlan.DEFAULT, RetryPlan.NONE)
            val failed = try { d.fetch(e, tally = tally); null } catch (x: TajweedError) { x }
            val end = tally.end("", "weights")
            val restarted = end.restarted.keys.singleOrNull()
            // the resume's request (a part in ranges asks for each missing range: the one after the complete first)
            val want = if (single) "bytes=$from-" else "bytes=$from-${size - 1}"
            val first = server.requests.firstOrNull { it.range == want }
            assertTrue("$name: a request $want: ${server.requests}", first != null)
            assertEquals("$name: If-Range", if (ifRange) server.etag else null, first!!.ifRange)
            val action = (c["action"] as List<*>).single()
            when (action) {
                "go_on" -> {
                    assertEquals("$name: done", null, failed)
                    assertArrayEquals(name, bytes, File(root, "m.bin").readBytes())
                    assertEquals("$name: the rest from the kept byte, once", 1, server.requests.size)
                }
                "beside" -> {
                    // written beside the kept bytes, then in their place: the file whole from this one answer
                    assertEquals("$name: done", null, failed)
                    assertArrayEquals(name, bytes, File(root, "m.bin").readBytes())
                    assertTrue("$name: nothing left beside", !File(part.path + ModelDownloader.NEW_SUFFIX).exists())
                }
                "failed_attempt" -> {
                    // 16.1 refuses it: a failed attempt, the kept bytes as they were, nothing started over
                    assertEquals("$name: ${server.requests}", "download_failed", failed?.code)
                    assertArrayEquals("$name: the kept bytes stay", keptBefore, part.readBytes())
                    if (!single) assertTrue("$name: the map stays", map.isFile)
                }
                "restart" -> {
                    assertEquals("$name", "download_failed", failed?.code)
                    assertTrue("$name: the kept bytes go", !part.exists() || part.length() == 0L)
                }
                else -> throw AssertionError("$name: an action this replay does not know: $action")
            }
            assertEquals("$name: restarted", c["restarted"], restarted)
        }
        assertEquals("every case read", cases.size, read)
        assertEquals(9, read)
    }

    @Test
    fun theRelaunchOf401sRangesWithoutTheirValidator() {
        @Suppress("UNCHECKED_CAST")
        val doc = Json.parse(String(javaClass.getResourceAsStream("/steering/continuity_40.json")!!.readBytes(), Charsets.UTF_8)) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val c = (doc["relaunch"] as List<Map<String, Any?>>).single { it["name"] == "ranges_401" }
        val st = c["state"] as Map<*, *>
        val file = ((st["owed"] as List<*>).single() as Map<*, *>)["files"].let { (it as List<*>).single() as Map<*, *> }
        assertEquals("no validator", null, file["validator"])
        val size = n(file["size"])
        val have = (file["have"] as List<*>).map { r -> (r as List<*>).let { n(it[0]) to n(it[1]) } }
        val range = RangePlan.COMPLETE_STORED.rangeSize
        val bytes = ByteArray(size.toInt()).also { java.util.Random(401).nextBytes(it) }
        val served = dir()
        File(served, "m.bin").writeBytes(bytes)
        val server = DownloadRuleServer(served).also { servers += it }
        val root = dir()
        // the part as 4.0.1 left it: the complete ranges in place, the map naming them, no validator
        val p = ByteArray(size.toInt())
        for ((a, b) in have) System.arraycopy(bytes, a.toInt(), p, a.toInt(), (b - a).toInt())
        File(root, "m.bin.part").writeBytes(p)
        val done = (0 until ((size + range - 1) / range).toInt()).filter { k -> have.any { (a, b) -> k * range >= a && minOf((k + 1) * range, size) <= b } }
        File(root, "m.bin" + RangedFetch.MAP_SUFFIX).writeText(Json.write(linkedMapOf("v" to 1, "size" to size, "range" to range, "done" to done)))
        val e = ModelManifest.FileEntry("m.bin", size, sha(bytes), listOf("*"), "*", "*", "weights", ModelManifest.Need.REQUIRED, ModelManifest.Encoding.IDENTITY)
        val tally = DownloadTally(DownloadCarrier.APP_CALL)
        val d = ModelDownloader(root, server.base, UrlConnectionTransport(), null, RangePlan.DEFAULT, RetryPlan.NONE)
        assertTrue(d.fetch(e, tally = tally).ok)
        @Suppress("UNCHECKED_CAST")
        val want = (c["actions"] as List<List<Any?>>).filter { it[0] == "request" }
        assertEquals(want.map { it[3] }, server.requests.map { it.range })
        assertEquals(want.map { it[4] }, server.requests.map { it.ifRange })
        val kb = n((c["actions"] as List<*>).map { it as List<*> }.single { it[0] == "count" && it[1] == "resumed_kb" }[2])
        val end = tally.end("", "weights")
        assertEquals(kb, end.keptBytes / 1000)
        assertEquals(emptyMap<String, Int>(), end.restarted)
        assertArrayEquals(bytes, File(root, "m.bin").readBytes())
    }
}
