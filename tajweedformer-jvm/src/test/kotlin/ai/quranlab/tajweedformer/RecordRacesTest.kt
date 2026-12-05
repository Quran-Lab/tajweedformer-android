package ai.quranlab.tajweedformer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * SDK 4.1.0, found by OwedKinds38Test failing only under the full suite's load: two small records the SDK rewrites
 * whole had a race each.
 *
 * - The verified stamps (`.verified.json` of a build): every store makes its own [VerifiedStamps] for the same file,
 *   and 4.0.5's lock was the instance's. Two downloads of one build at once (the app's call and the platform's work)
 *   wrote the same temporary file together: a sharing violation on Windows (`storage_failed` from `prefetch()`), a
 *   torn or lost record elsewhere.
 * - The owed record (`download.json`): a rename that could not replace (the desktop JVM on Windows) deleted the record
 *   first, so a reader could find none, and a Client's settle that read none removed every owed entry (the program of
 *   the accelerator was then never resumed). And each Client had its own lock for the one file.
 */
class RecordRacesTest : OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-races-").toFile().also { dirs += it }

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    /** Two stamps of one file (two stores of one build) recording from two threads at once: no failure, no record lost. */
    @Test
    fun twoStoresOfOneBuildRecordTheirStampsWithoutLosingOne() {
        val dir = temp()
        val file = File(dir, VerifiedStamps.FILE_NAME)
        val per = 150
        val files = (0 until 2 * per).map { i -> File(dir, "f$i.bin").also { it.writeBytes(byteArrayOf(i.toByte())) } }
        val failure = AtomicReference<Throwable>()
        val start = CountDownLatch(1)
        val threads = (0 until 2).map { t ->
            val stamps = VerifiedStamps(file)
            Thread {
                start.await()
                try {
                    for (i in t * per until (t + 1) * per) stamps.record(files[i], 1, "%064x".format(i))
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                }
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(60_000) }
        assertEquals("no write failed", null, failure.get()?.toString())
        val again = VerifiedStamps(file)
        val kept = files.withIndex().count { (i, f) -> again.verified(f, 1, "%064x".format(i)) }
        assertEquals("every stamp kept", 2 * per, kept)
    }

    /** A reader of the owed record (one that reads it now and then, outside its lock, as a Client of another storage
     *  root or the platform's work may) while it is rewritten again and again: it never finds it missing, and every
     *  write goes through. */
    @Test
    fun theOwedRecordIsNeverMissingWhileItIsRewritten() {
        val f = File(temp(), "download.json")
        val d = OwedDownload(OwedDownload.ACCELERATOR, "b", "v4.0", "c16_l64", OwedDownload.SDK, null, true)
        OwedRecord.write(f, OwedRecord("4.0.0", listOf(d)))
        val stop = AtomicReference(false)
        val missing = AtomicInteger()
        val reads = AtomicInteger()
        val reader = Thread {
            while (!stop.get()) {
                if (OwedRecord.read(f) == null) missing.incrementAndGet()
                reads.incrementAndGet()
                Thread.sleep(1)
            }
        }.apply { start() }
        val writes = (0 until 400).count { i ->
            try {
                OwedRecord.write(f, OwedRecord("4.0.$i", listOf(d)))
                true
            } catch (_: Exception) {
                false
            }
        }
        stop.set(true)
        reader.join(10_000)
        assertTrue("the reader read: ${reads.get()}", reads.get() > 0)
        assertEquals("writes", 400, writes)
        assertEquals("reads that found no record (of ${reads.get()})", 0, missing.get())
    }

    /** One lock per file, whatever object asks. */
    @Test
    fun oneLockPerFile() {
        val dir = temp()
        assertTrue(OwedRecord.lockFor(File(dir, "download.json")) === OwedRecord.lockFor(File(File(dir, "."), "download.json")))
        assertTrue(OwedRecord.lockFor(File(dir, "download.json")) !== OwedRecord.lockFor(File(dir, "other.json")))
    }
    /** The update record changed from two threads at once (the update's thread and a Client's open, two
     *  Clients of one storage): every change kept. */
    @Test
    fun twoThreadsChangingTheUpdateRecordLoseNothing() {
        val f = File(temp(), "update.json")
        UpdateRecord.write(f, UpdateRecord("b2", "v4.0", "4.1.0", "https://cdn.quranlab.ai/models/x/b2/sdk/v4.0/", true))
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val threads = listOf<(UpdateRecord) -> UpdateRecord>({ it.copy(deaths = it.deaths + 1) }, { it.copy(leaseFails = it.leaseFails + 1) }).map { change ->
            Thread {
                start.await()
                try { repeat(200) { UpdateRecord.edit(f, "b2", change) } } catch (e: Throwable) { failure.compareAndSet(null, e) }
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(60_000) }
        assertEquals(null, failure.get()?.toString())
        val r = UpdateRecord.read(f)!!
        assertEquals("deaths", 200, r.deaths)
        assertEquals("lease fails", 200, r.leaseFails)
        assertEquals("another build's record is not changed", null, UpdateRecord.edit(f, "b3") { it.copy(deaths = 9) })
    }

    /** A hold more than 21,600 s ahead ends at once; one within it holds. */
    @Test
    fun aHoldTooFarAheadEndsAtOnce() {
        val now = 1_790_000_000_000L
        assertEquals(0L, UpdateRecord.live(now + 10L * 86_400_000, now))
        assertEquals(now + 21_600_000, UpdateRecord.live(now + 21_600_000, now))
    }
}
