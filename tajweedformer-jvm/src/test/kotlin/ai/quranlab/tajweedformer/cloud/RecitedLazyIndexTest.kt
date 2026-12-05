package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.OpenChecked
import ai.quranlab.tajweedformer.RecitedReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import ai.quranlab.tajweedformer.core.RecitedJournal
import ai.quranlab.tajweedformer.core.RecitedResult

/**
 * The recited-ayah index loader, as a low-memory phone (an Alcatel 1) needs it. The client loads it at the model's open
 * (a load at its first use put it near the process's peak: +2.59 MB of peak RSS against 3.1.6, over the +2 MB budget), at
 * most once per open; a load that failed is tried again where `qlc_recited_finish` reads it, at a counted take's end
 * and at the recovery of a take a kill cut short, and never at a take's start, while it is fed, or for a take that
 * counts nothing.
 *
 * SDK 4.1.0 (one ayah search per take): the Core's journal is a stand-in here ([Journal]) that keeps the open take and
 * says every search it ran. A take the app reported is never searched (during the take, after its end within the wait,
 * or after a kill) and its take in the Core is closed with an empty one; a take with no report is searched once, when
 * it is counted (the next take's start, the fold after 30 s, the Client's close), never at its end.
 */
class RecitedLazyIndexTest : OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-ri-").toFile().also { dirs += it }

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    @Test
    fun theIndexIsLoadedAtMostOncePerOpenAndOnlyWhenAsked() {
        val loads = ArrayList<String>()
        val l = RecitedIndexLoader<String> { b -> loads += b }
        assertFalse("nothing prepared: nothing to load", l.ensure())
        l.prepare("build-1")
        assertTrue("preparing loads nothing", loads.isEmpty())
        assertTrue(l.ensure())
        assertTrue(l.ensure())
        assertEquals("once per open", listOf("build-1"), loads)
        // the next open (the same build or another): loaded again at its first use
        l.prepare("build-2")
        assertTrue(l.ensure())
        assertEquals(listOf("build-1", "build-2"), loads)
        // an open whose build has no index installed
        l.prepare(null)
        assertFalse(l.ensure())
        assertEquals(2, loads.size)
    }

    @Test
    fun aFailedLoadIsTriedAgainAtTheNextUse() {
        var fail = true
        val tries = AtomicInteger()
        val l = RecitedIndexLoader<String> { tries.incrementAndGet(); if (fail) throw IllegalStateException("qlc_recited_index") }
        l.prepare("b")
        assertFalse(l.ensure())
        fail = false
        assertTrue(l.ensure())
        assertTrue(l.ensure())
        assertEquals(2, tries.get())
    }

    @Test
    fun twoCountsAtOnceLoadItOnce() {
        val tries = AtomicInteger()
        val gate = CountDownLatch(1)
        val l = RecitedIndexLoader<String> { tries.incrementAndGet(); gate.await() }
        l.prepare("b")
        val threads = List(4) { Thread { l.ensure() }.apply { start() } }
        Thread.sleep(100)
        gate.countDown()
        threads.forEach { it.join(5_000) }
        assertEquals(1, tries.get())
    }

    @Test
    fun theCountAsksForTheIndexOnlyWhereItReadsIt() {
        val root = temp()
        val asked = AtomicInteger()
        val t = Telemetry(File(root, "telemetry")) { 1_800_000_000_000L }
        var rc = RecitedCount(File(root, "core"), t, { 1_800_000_000_000L }, core = { null }, ensureIndex = { asked.incrementAndGet(); true })
        rc.indexReady = true
        // a take started, fed and reported, then cancelled: it counts nothing and never needs the index
        val s1 = Any()
        rc.takeStarted(s1)
        rc.report(s1, RecitedReport(1, 1, 7))
        rc.takeEnded(s1, false)
        assertEquals("not at a take's start, while it is fed, or for a take that counts nothing", 0, asked.get())
        // a take open when the process is killed: the next process's recovery reads the index, once
        val s2 = Any()
        rc.takeStarted(s2)
        rc.report(s2, RecitedReport(2, 1, 5))
        rc = RecitedCount(File(root, "core"), t, { 1_800_000_000_000L }, core = { null }, ensureIndex = { asked.incrementAndGet(); true })
        rc.indexReady = true
        rc.recover()
        assertEquals("the recovery of a take a kill cut short", 1, asked.get())
        // nothing to recover: nothing loaded
        rc.recover()
        assertEquals(1, asked.get())
        // the index could not be loaded: the cut take still counts, as not found
        val s3 = Any()
        rc.takeStarted(s3)
        rc.report(s3, RecitedReport(3, 1, 4))
        val failing = RecitedCount(File(root, "core"), t, { 1_800_000_000_000L }, core = { null }, ensureIndex = { false })
        failing.indexReady = true
        failing.recover()
        failing.flush()
        @Suppress("UNCHECKED_CAST")
        val takes = (t.peek(TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel10", "tensor_g5", 16, "16")))!!["recited_takes"]
            as Map<String, Any?>)
        assertEquals(2.0, takes["recovered"])
    }

    /** The Core's recited journal as the count meets it: the open take, the takes finished, every search run. */
    private class Journal(val result: RecitedResult = RecitedResult(true, 67, 1, 5, 90)) : RecitedJournal {
        var open: Long? = null
        val finished = LinkedHashMap<Long, RecitedResult>()
        val searches = ArrayList<Long>()
        val begun = ArrayList<Long>()

        override fun recitedBegin(take: Long): Boolean {
            begun += take
            if (take in finished) return true
            open = take
            return false
        }
        override fun recitedOpen(): Long? = open
        override fun recitedFinish(take: Long, flags: Int): RecitedResult {
            searches += take
            finished[take]?.let { return it }
            check(open == take) { "take $take is not open (open: $open)" }
            open = null
            finished[take] = result
            return result
        }
        override fun recitedDone(): List<Pair<Long, RecitedResult>> = finished.entries.map { it.key to it.value }
        override fun recitedReported(take: Long): Boolean = take in finished
    }

    private val ctx = TelemetryContext(AppIdentity("org.example.recite", "1.0"), DeviceProfile("Pixel10", "tensor_g5", 16, "16"))

    @Suppress("UNCHECKED_CAST")
    private fun body(t: Telemetry): Map<String, Any?> = t.peek(ctx) ?: emptyMap()

    @Test
    fun aTakeTheAppReportedIsNeverSearched() {
        val root = temp()
        val now = 1_800_000_000_000L
        val t = Telemetry(File(root, "telemetry")) { now }
        val j = Journal()
        val rc = RecitedCount(File(root, "core"), t, { now }, core = { j })
        rc.indexReady = true
        // reported during the take: counted from the app's range at once, never searched
        val s1 = Any()
        rc.takeStarted(s1)
        assertEquals(1L, j.open)
        rc.report(s1, RecitedReport(112, 1, 4))
        rc.takeEnded(s1, true)
        assertTrue("no search at the take's end: ${j.searches}", j.searches.isEmpty())
        // its take in the Core is closed with an empty one, so no restart searches it
        assertEquals(1L xor RecitedCount.BLANK_MASK, j.open)
        // reported after the end, within the wait: it still wins, and the search never runs
        val s2 = Any()
        rc.takeStarted(s2)
        rc.takeEnded(s2, true)
        assertTrue("no search at the take's end: ${j.searches}", j.searches.isEmpty())
        assertEquals("the take waits open in the Core for the app's report", 2L, j.open)
        rc.report(s2, RecitedReport(103, 1, 3))
        rc.flush()
        assertTrue("a reported take is never searched: ${j.searches}", j.searches.isEmpty())
        assertEquals(2L xor RecitedCount.BLANK_MASK, j.open)
        val b = body(t)
        assertEquals(7.0, b["app_ayahs"])
        assertEquals(mapOf("103" to 3.0, "112" to 4.0), b["app_surah_ayahs"])
        assertEquals(null, b["ayahs"])
        assertEquals(null, b["ayah_counts"])
    }

    @Test
    fun aTakeWithNoReportIsSearchedOnceWhenItIsCounted() {
        val root = temp()
        val now = 1_800_000_000_000L
        val t = Telemetry(File(root, "telemetry")) { now }
        val j = Journal()
        val rc = RecitedCount(File(root, "core"), t, { now }, core = { j })
        rc.indexReady = true
        val s1 = Any()
        rc.takeStarted(s1)
        rc.takeEnded(s1, true)
        assertTrue("not at the take's end", j.searches.isEmpty())
        // the next take starts: the one before it is searched first, then the new one begins in the Core
        val s2 = Any()
        rc.takeStarted(s2)
        assertEquals(listOf(1L), j.searches)
        assertEquals(2L, j.open)
        // a report for the take before, once the next one started: nothing (its count is done)
        rc.report(s1, RecitedReport(1, 1, 7))
        rc.takeEnded(s2, true)
        // the Client closes (or 30 s pass, or the app leaves): the waiting take is searched then, once
        rc.close()
        assertEquals(listOf(1L, 2L), j.searches)
        val b = body(t)
        assertEquals(10.0, b["ayahs"])
        assertEquals(mapOf("67:1" to 2.0, "67:2" to 2.0, "67:3" to 2.0, "67:4" to 2.0, "67:5" to 2.0), b["ayah_counts"])
        assertEquals(null, b["app_ayahs"])
    }

    @Test
    fun aKillLeavesTheOneSearchOrNone() {
        val root = temp()
        val now = 1_800_000_000_000L
        val t = Telemetry(File(root, "telemetry")) { now }
        val j = Journal()
        var rc = RecitedCount(File(root, "core"), t, { now }, core = { j })
        rc.indexReady = true
        // a take reported during it, open at a kill: the next process's recovery does not search it
        val s1 = Any()
        rc.takeStarted(s1)
        rc.report(s1, RecitedReport(108, 1, 3))
        rc = RecitedCount(File(root, "core"), t, { now }, core = { j })
        rc.indexReady = true
        rc.recover()
        assertTrue("the recovery searched a reported take: ${j.searches}", j.searches.isEmpty())
        assertEquals(1L xor RecitedCount.BLANK_MASK, j.open)
        assertEquals(3.0, body(t)["app_ayahs"])
        // a take that ended with no report and waited for one when the process ended: before the model is open again
        // (no index) it waits on; the recovery at the open searches it, once
        val s2 = Any()
        rc.takeStarted(s2)
        rc.takeEnded(s2, true)
        rc = RecitedCount(File(root, "core"), t, { now }, core = { j })
        rc.flush()
        assertTrue("searched before the index was there: ${j.searches}", j.searches.isEmpty())
        rc.indexReady = true
        rc.recover()
        assertEquals(listOf(2L), j.searches)
        assertEquals(5.0, body(t)["ayahs"])
        rc.flush()
        assertEquals(listOf(2L), j.searches)
    }
}
