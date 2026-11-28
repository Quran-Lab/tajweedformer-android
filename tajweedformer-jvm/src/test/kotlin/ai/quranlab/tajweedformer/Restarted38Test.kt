package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.DownloadRuleServer.Do
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Contract 38.6 and 38.8 (SDK 4.0.5) at the downloader: each reason a file starts over, counted once where its kept bytes
 * go ([FetchStats.restart]), and the kept bytes a download used ([DownloadTally]): `validator` (a 200 to If-Range, in one
 * stream and in ranges), `other` (a 200 to the Range alone), `too_long` (a partial file longer than the file, a 416 to
 * its resume), `hash` (the whole file's SHA-256), `map` (stored ranges whose map cannot be read). What is not a start
 * over counts nothing (stored ranges without their validator go on with the Range alone, 38.11 item 3): a 416 to a range (vector `answer` `416_ranges`), a resume that goes
 * on. Against [DownloadRuleServer], which honours Range and If-Range.
 */
class Restarted38Test : OpenChecked() {
    private val dirs = ArrayList<File>()
    private lateinit var server: DownloadRuleServer
    private lateinit var served: File
    private val bytes = ByteArray(2 shl 20).also { java.util.Random(386).nextBytes(it) }
    private val kept = 512 shl 10

    private fun dir() = Files.createTempDirectory("tj-restart38-").toFile().also { dirs.add(it) }

    @Before
    fun start() {
        served = dir()
        File(served, "f.bin").writeBytes(bytes)
        server = DownloadRuleServer(served)
        DownloadTally.RESUME_TIMED.set(false)
    }

    @After
    fun stop() {
        server.close()
        dirs.forEach { it.deleteRecursively() }
        DownloadTally.RESUME_TIMED.set(false)
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun entry(sha256: String = sha(bytes)) = ModelManifest.FileEntry("f.bin", bytes.size.toLong(), sha256, listOf("*"), "*", "*", "weights",
        ModelManifest.Need.REQUIRED, ModelManifest.Encoding.IDENTITY)

    /** Ranges of 1 MiB from 1 MiB on (the file is two of them). */
    private val ranged = RangePlan(threshold = 1L shl 20, rangeSize = 1L shl 20, parallel = 1)

    /** One fetch of the file as one download; its end and its failure. */
    private fun fetch(root: File, plan: RangePlan = RangePlan.DEFAULT, retry: RetryPlan = RetryPlan.NONE, e: ModelManifest.FileEntry = entry(),
                      carrier: DownloadCarrier = DownloadCarrier.APP_CALL): Pair<DownloadEnd, TajweedError?> {
        val d = ModelDownloader(root, server.base, UrlConnectionTransport(), null, plan, retry)
        val t = DownloadTally(carrier)
        val x = try { d.fetch(e, tally = t); null } catch (x: TajweedError) { x }
        return t.end("r", e.role) to x
    }

    private fun part(root: File) = File(root, "f.bin.part")

    private fun map(root: File, done: List<Int>, range: Long = 1L shl 20) =
        File(root, "f.bin.part.ranges").writeText(Json.write(linkedMapOf("v" to 1, "size" to bytes.size, "range" to range, "done" to done)))

    private fun whole(root: File) = assertArrayEquals(bytes, File(root, "f.bin").readBytes())

    @Test
    fun keptBytesThatGoOnAreCountedAndStartNothingOver() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(kept))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        val (end, x) = fetch(root)
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=$kept-"), server.requests.map { it.range })
        assertEquals(kept.toLong(), end.keptBytes)
        assertEquals(emptyMap<String, Int>(), end.restarted)
        assertEquals("kept bytes of an earlier call: an app's call went on after a break", DownloadCarrier.CALL, end.continued)
        assertFalse(end.handed)
        assertNull("only the start's resume is timed", end.resumeMs)
    }

    /** A range a split kept beside the part (35.8) is kept bytes too (vector `relaunch` `split_ranges_35`). */
    @Test
    fun aRangeKeptBesideThePartCountsAsKeptBytes() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(kept))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        val lo = 1 shl 20
        File(root, "f.bin.part.r$lo").writeBytes(bytes.copyOfRange(lo, lo + kept))
        val (end, x) = fetch(root)
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=$kept-${lo - 1}", "bytes=${lo + kept}-"), server.requests.map { it.range })
        assertEquals(2L * kept, end.keptBytes)
        assertEquals(emptyMap<String, Int>(), end.restarted)
    }

    @Test
    fun aWholeFileForIfRangeIsValidator() {
        val root = dir()
        part(root).writeBytes(ByteArray(kept) { 7 })
        File(root, "f.bin.part.v").writeText("\"v1\"")
        server.etag = "\"v2\""
        val (end, x) = fetch(root)
        assertNull(x)
        whole(root)
        assertEquals(listOf("\"v1\""), server.requests.map { it.ifRange })
        assertEquals(mapOf(Restart.VALIDATOR to 1), end.restarted)
        assertEquals("the dropped bytes were not used", 0L, end.keptBytes)
        assertNull("nothing kept and no owed record: no break went on", end.continued)
    }

    @Test
    fun aWholeFileForTheRangeAloneIsOther() {
        val root = dir()
        part(root).writeBytes(ByteArray(kept) { 7 })
        // no validator beside the part: the Range alone; the host answers the whole file
        server.plan = { _, _, _ -> Do.Whole }
        val (end, x) = fetch(root)
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=$kept-"), server.requests.map { it.range })
        assertEquals(listOf(null), server.requests.map { it.ifRange })
        assertEquals(mapOf(Restart.OTHER to 1), end.restarted)
        assertEquals(0L, end.keptBytes)
    }

    @Test
    fun aPartLongerThanTheFileIsTooLong() {
        val root = dir()
        part(root).writeBytes(bytes + ByteArray(10))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        val (end, x) = fetch(root)
        assertNull(x)
        whole(root)
        assertEquals("the file from byte 0, without a Range", listOf(null), server.requests.map { it.range })
        assertEquals(mapOf(Restart.TOO_LONG to 1), end.restarted)
        assertEquals(0L, end.keptBytes)
    }

    @Test
    fun aRangedPrefixLongerThanTheFileIsTooLong() {
        val root = dir()
        part(root).writeBytes(bytes + ByteArray(10))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        val (end, x) = fetch(root, ranged)
        assertNull(x)
        whole(root)
        assertEquals(mapOf(Restart.TOO_LONG to 1), end.restarted)
    }

    @Test
    fun a416ToTheResumeIsTooLong() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(kept))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        server.plan = { _, _, _ -> Do.Status(416) }
        val (end, x) = fetch(root)
        assertEquals("download_failed", x?.code)
        assertFalse("the part was removed", part(root).exists())
        assertEquals(mapOf(Restart.TOO_LONG to 1), end.restarted)
        assertEquals(0L, end.keptBytes)
    }

    @Test
    fun a416ToARangeStartsNothingOver() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(1 shl 20))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        map(root, listOf(0))
        server.plan = { _, _, _ -> Do.Status(416) }
        val (end, x) = fetch(root, ranged)
        assertNotNull(x)
        assertEquals("the stored ranges stay", (1L shl 20), part(root).length())
        assertEquals(emptyMap<String, Int>(), end.restarted)
        assertEquals("they were used (not fetched again) by the attempt", (1L shl 20), end.keptBytes)
    }

    @Test
    fun aWrongSha256IsHash() {
        val root = dir()
        val (end, x) = fetch(root, e = entry(sha(ByteArray(4))))
        assertTrue("checksum: ${x?.code}", x is RecognizerException.ChecksumMismatch)
        assertFalse(part(root).exists())
        assertEquals(mapOf(Restart.HASH to 1), end.restarted)
    }

    @Test
    fun keptBytesWithAWrongSha256AreHashAndNotKept() {
        val root = dir()
        part(root).writeBytes(ByteArray(kept) { 7 })
        File(root, "f.bin.part.v").writeText("\"v1\"")
        val (end, x) = fetch(root)
        // SDK 4.0.5 (vector relaunch `full_bad_hash`): the file again from byte 0 in the same call, once
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=$kept-", null), server.requests.map { it.range })
        assertEquals(mapOf(Restart.HASH to 1), end.restarted)
        assertEquals("the bytes it dropped are no kept bytes it used", 0L, end.keptBytes)
        assertNull(end.continued)
    }

    @Test
    fun aMapThatCannotBeReadIsMap() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(1 shl 20))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        File(root, "f.bin.part.ranges").writeText("not a map")
        val (end, x) = fetch(root, ranged)
        assertNull(x)
        whole(root)
        assertEquals(mapOf(Restart.MAP to 1), end.restarted)
        assertEquals(0L, end.keptBytes)
    }

    @Test
    fun aMapOfAnotherPlanOnAOneStreamFileIsMap() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(1 shl 20))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        // ranges of 1 MiB: not the 8 MiB ranges 4.0.1 left (those are completed in their own ranges)
        map(root, listOf(0))
        val (end, x) = fetch(root)
        assertNull(x)
        whole(root)
        assertEquals(listOf(null), server.requests.map { it.range })
        assertEquals(mapOf(Restart.MAP to 1), end.restarted)
    }

    @Test
    fun storedRangesWithoutTheirValidatorGoOnWithTheRangeAlone() {
        // SDK 4.0.5 (38.11 item 3, vector relaunch `ranges_401`): until 4.0.4 they were thrown away (`map`)
        val root = dir()
        part(root).writeBytes(bytes.copyOf(1 shl 20))
        map(root, listOf(0))
        val (end, x) = fetch(root, ranged)
        assertNull(x)
        whole(root)
        assertEquals("the missing range, alone", listOf("bytes=${1 shl 20}-${(2 shl 20) - 1}"), server.requests.map { it.range })
        assertEquals(listOf(null), server.requests.map { it.ifRange })
        assertEquals(emptyMap<String, Int>(), end.restarted)
        assertEquals((1L shl 20), end.keptBytes)
    }

    @Test
    fun aWholeFileForARangesIfRangeIsValidator() {
        val root = dir()
        part(root).writeBytes(ByteArray(1 shl 20) { 7 })
        File(root, "f.bin.part.v").writeText("\"v1\"")
        map(root, listOf(0))
        server.etag = "\"v2\""
        val (end, x) = fetch(root, ranged)
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=${1 shl 20}-${(2 shl 20) - 1}"), server.requests.map { it.range })
        assertEquals(listOf("\"v1\""), server.requests.map { it.ifRange })
        assertEquals(mapOf(Restart.VALIDATOR to 1), end.restarted)
        assertEquals(0L, end.keptBytes)
    }

    /**
     * A whole file for If-Range, cut: what arrived takes the kept bytes' place (one start over, `validator`), and the
     * call's next attempt goes on from it by Range with its new validator; it is not asked whole again (which would drop
     * what arrived and start over a second time).
     */
    @Test
    fun aCutWholeFileGoesOnByRangeAndStartsOverOnce() {
        val root = dir()
        part(root).writeBytes(ByteArray(kept) { 7 })
        File(root, "f.bin.part.v").writeText("\"v1\"")
        server.etag = "\"v2\""
        val cutAt = 1L shl 20
        val asked = java.util.concurrent.atomic.AtomicInteger()
        server.plan = { _, _, _ -> if (asked.incrementAndGet() == 1) Do.Cut(cutAt) else Do.Serve }
        val (end, x) = fetch(root, retry = RetryPlan(longArrayOf(10)))
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=$kept-", "bytes=$cutAt-"), server.requests.map { it.range })
        assertEquals(listOf("\"v1\"", "\"v2\""), server.requests.map { it.ifRange })
        assertEquals(mapOf(Restart.VALIDATOR to 1), end.restarted)
    }

    /** The same when the ranges asked for the whole file (their first range answered 200 to If-Range): until 4.0.5's
     *  first part the next attempt asked for the whole file again, beside what had arrived, and dropped it. */
    @Test
    fun aCutWholeFileTheRangesAskedForGoesOnByRange() {
        val root = dir()
        part(root).writeBytes(ByteArray(1 shl 20) { 7 })
        File(root, "f.bin.part.v").writeText("\"v1\"")
        map(root, listOf(0))
        server.etag = "\"v2\""
        val cutAt = 3L shl 19
        val asked = java.util.concurrent.atomic.AtomicInteger()
        server.plan = { _, _, _ -> if (asked.incrementAndGet() == 1) Do.Cut(cutAt) else Do.Serve }
        val (end, x) = fetch(root, ranged, retry = RetryPlan(longArrayOf(10)))
        assertNull(x)
        whole(root)
        assertEquals(listOf("bytes=${1 shl 20}-${(2 shl 20) - 1}", "bytes=$cutAt-"), server.requests.map { it.range })
        assertEquals(listOf("\"v1\"", "\"v2\""), server.requests.map { it.ifRange })
        assertEquals(mapOf(Restart.VALIDATOR to 1), end.restarted)
    }

    /** 38.8 `resume_ms`: the start's resume, timed from the Client's creation to its first byte, once per process. */
    @Test
    fun theStartsResumeIsTimedOncePerProcess() {
        val root = dir()
        part(root).writeBytes(bytes.copyOf(kept))
        File(root, "f.bin.part.v").writeText("\"v1\"")
        val since = System.nanoTime()
        val (end, x) = fetch(root, carrier = DownloadCarrier(DownloadCarrier.START, owed = true, since = since))
        assertNull(x)
        assertEquals(DownloadCarrier.START, end.continued)
        val ms = end.resumeMs
        assertNotNull(ms)
        assertTrue("$ms ms", ms!! in 0..((System.nanoTime() - since) / 1_000_000))
        // another start's resume in the same process is not timed
        val again = dir()
        part(again).writeBytes(bytes.copyOf(kept))
        File(again, "f.bin.part.v").writeText("\"v1\"")
        val (end2, _) = fetch(again, carrier = DownloadCarrier(DownloadCarrier.START, owed = true, since = System.nanoTime()))
        assertEquals(DownloadCarrier.START, end2.continued)
        assertNull(end2.resumeMs)
    }

    /** An owed record alone: the download went on once a byte of it arrived; one that brought nothing did not go on. */
    @Test
    fun anOwedDownloadGoesOnWithItsFirstByte() {
        val (end, x) = fetch(dir(), carrier = DownloadCarrier(DownloadCarrier.SYSTEM, owed = true, handed = true))
        assertNull(x)
        assertEquals(DownloadCarrier.SYSTEM, end.continued)
        assertTrue(end.handed)
        assertEquals(0L, end.keptBytes)
        server.plan = { _, _, _ -> Do.Status(503) }
        val (none, y) = fetch(dir(), carrier = DownloadCarrier(DownloadCarrier.SYSTEM, owed = true, handed = true))
        assertNotNull(y)
        assertNull(none.continued)
        assertFalse(none.handed)
    }
}
