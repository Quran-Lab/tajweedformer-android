package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.DownloadRuleServer.Do
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

/**
 * Contract 38.5 item 2 (SDK 4.0.5): the kept bytes of a resume are hashed beside the transfer (the SHA-256 streamed over
 * them while the new bytes arrive), never read whole before it. Until 4.0.4 the part's first bytes were read into the
 * digest after the answer's status and before its first body byte ([PartHash.upTo]). Here the reader of the kept bytes
 * is held ([PartHash.readerHold]) while the whole body arrives and is written; the digest is still the file's.
 */
class HashBeside38Test : OpenChecked() {
    private val dirs = ArrayList<File>()
    private lateinit var server: DownloadRuleServer
    private lateinit var served: File

    private fun dir() = Files.createTempDirectory("tj-hash38-").toFile().also { dirs.add(it) }

    private fun sha(b: ByteArray, n: Int = b.size): String =
        MessageDigest.getInstance("SHA-256").apply { update(b, 0, n) }.digest().joinToString("") { "%02x".format(it) }

    @Before
    fun start() {
        served = dir()
        server = DownloadRuleServer(served)
    }

    @After
    fun stop() {
        PartHash.readerHold = null
        server.close()
        dirs.forEach { it.deleteRecursively() }
    }

    @Test(timeout = 300_000)
    fun theBodyIsTakenWhileTheKeptBytesAreNotYetRead() {
        val bytes = ByteArray(6 shl 20).also { java.util.Random(385).nextBytes(it) }
        val start = 4 shl 20
        val part = File(dir(), "f.part").also { it.writeBytes(bytes.copyOf(start)) }
        val h = PartHash(part)
        val hold = CountDownLatch(1)
        PartHash.readerHold = hold
        h.beside(start.toLong())
        // the copy appends the body and hands each buffer over: none waits for the kept bytes
        java.io.FileOutputStream(part, true).use { out ->
            var at = start
            while (at < bytes.size) {
                val n = minOf(64 shl 10, bytes.size - at)
                out.write(bytes, at, n)
                // were a buffer to wait for the reader (held until after this loop), the test would hang here
                h.addAt(at.toLong(), bytes, at, n)
                at += n
            }
        }
        assertEquals("nothing of the kept bytes read while the body came", 0L, h.bytes)
        hold.countDown()
        h.endBeside(stop = false)
        assertEquals("the reader read the kept bytes and what was written after them", bytes.size.toLong(), h.bytes)
        assertEquals(bytes.size.toLong() to sha(bytes), h.finish())
    }

    @Test
    fun aReaderThatCatchesUpHandsTheDigestToTheCopy() {
        val bytes = ByteArray(3 shl 20).also { java.util.Random(386).nextBytes(it) }
        val start = 1 shl 20
        val part = File(dir(), "f.part").also { it.writeBytes(bytes.copyOf(start)) }
        val h = PartHash(part)
        h.beside(start.toLong())
        // the reader is let run first: the kept bytes in the digest, then every buffer straight in
        val until = System.currentTimeMillis() + 120_000
        while (h.bytes < start && System.currentTimeMillis() < until) Thread.sleep(5)
        assertEquals(start.toLong(), h.bytes)
        java.io.FileOutputStream(part, true).use { out ->
            var at = start
            while (at < bytes.size) {
                val n = minOf(100_000, bytes.size - at)
                out.write(bytes, at, n)
                h.addAt(at.toLong(), bytes, at, n)
                at += n
                assertEquals("straight into the digest", at.toLong(), h.bytes)
            }
        }
        h.endBeside(stop = false)
        assertEquals(bytes.size.toLong() to sha(bytes), h.finish())
    }

    @Test
    fun aCutCopyStopsTheReaderAndTheNextResumeGoesOn() {
        val bytes = ByteArray(5 shl 20).also { java.util.Random(387).nextBytes(it) }
        val start = 3 shl 20
        val part = File(dir(), "f.part").also { it.writeBytes(bytes.copyOf(start)) }
        val h = PartHash(part)
        val hold = CountDownLatch(1)
        PartHash.readerHold = hold
        h.beside(start.toLong())
        java.io.FileOutputStream(part, true).use { out ->
            out.write(bytes, start, 1000)
            h.addAt(start.toLong(), bytes, start, 1000)
        }
        // the transfer is cut: the reader stops without reading on
        hold.countDown()
        h.endBeside(stop = true)
        assertTrue(h.bytes <= start + 1000L)
        PartHash.readerHold = null
        // the next resume from the kept bytes: the digest is the file's again
        val from = start + 1000
        h.beside(from.toLong())
        java.io.FileOutputStream(part, true).use { out ->
            out.write(bytes, from, bytes.size - from)
            h.addAt(from.toLong(), bytes, from, bytes.size - from)
        }
        h.endBeside(stop = false)
        assertEquals(bytes.size.toLong() to sha(bytes), h.finish())
    }

    @Test
    fun aResumeThroughTheDownloaderHasItsWholeBodyWrittenBeforeAKeptByteIsHashed() {
        val bytes = ByteArray(8 shl 20).also { java.util.Random(388).nextBytes(it) }
        File(served, "f.bin").writeBytes(bytes)
        val e = ModelManifest.FileEntry("f.bin", bytes.size.toLong(), sha(bytes), listOf("*"), "*", "*", "weights",
            ModelManifest.Need.REQUIRED, ModelManifest.Encoding.IDENTITY)
        val root = dir()
        val kept = 6 shl 20
        File(root, "f.bin.part").writeBytes(bytes.copyOf(kept))
        File(root, "f.bin.part.v").writeText(server.etag)
        server.plan = { _, _, _ -> Do.Serve }
        val hold = CountDownLatch(1)
        PartHash.readerHold = hold
        // the whole body on the device lets the reader go: until then no kept byte was read into the digest
        val whole = AtomicLong(-1)
        val part = File(root, "f.bin.part")
        val watch = Thread {
            val until = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < until) {
                if (part.length() >= bytes.size) {
                    whole.set(part.length())
                    break
                }
                Thread.sleep(2)
            }
            hold.countDown()
        }.apply { isDaemon = true; start() }
        val d = ModelDownloader(root, server.base, UrlConnectionTransport(), null, RangePlan.DEFAULT, RetryPlan.NONE)
        val r = d.fetch(e)
        watch.join(5_000)
        assertTrue(r.ok)
        assertEquals("one request, from the kept byte", listOf("bytes=$kept-"), server.requests.map { it.range })
        assertEquals("the whole body written while the kept bytes waited", bytes.size.toLong(), whole.get())
        assertArrayEquals(bytes, File(root, "f.bin").readBytes())
    }
}
