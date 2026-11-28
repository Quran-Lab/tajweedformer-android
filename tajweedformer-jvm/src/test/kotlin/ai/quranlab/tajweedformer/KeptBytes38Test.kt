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

/**
 * Contract 38.6 (SDK 4.0.5), the `validator` row: a 200 that answered a resume with If-Range (the file changed on that
 * host) is written beside the kept bytes; when that transfer is cut, what arrived is kept under its own validator and
 * takes the old bytes' place, and the next request goes on from there with that validator. Until 4.0.4 the cut whole
 * file was deleted and the next call fetched it from byte 0 again.
 */
class KeptBytes38Test : OpenChecked() {
    private val dirs = ArrayList<File>()
    private lateinit var server: DownloadRuleServer
    private lateinit var served: File

    private fun dir() = Files.createTempDirectory("tj-kept38-").toFile().also { dirs.add(it) }

    @Before
    fun start() {
        served = dir()
        server = DownloadRuleServer(served)
    }

    @After
    fun stop() {
        server.close()
        dirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun aCutWholeFileBesideTheKeptBytesIsKeptUnderItsValidator() {
        val bytes = ByteArray(2 shl 20).also { java.util.Random(38).nextBytes(it) }
        File(served, "f.bin").writeBytes(bytes)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val e = ModelManifest.FileEntry("f.bin", bytes.size.toLong(), sha, listOf("*"), "*", "*", "weights",
            ModelManifest.Need.REQUIRED, ModelManifest.Encoding.IDENTITY)
        val root = dir()
        // an earlier call's bytes, under the validator of the file as it was
        File(root, "f.bin.part").writeBytes(ByteArray(512 shl 10) { 7 })
        File(root, "f.bin.part.v").writeText("\"v1\"")
        server.etag = "\"v2\""
        val cutAt = 1L shl 20
        server.plan = { _, _, _ -> Do.Cut(cutAt) }
        val d = ModelDownloader(root, server.base, UrlConnectionTransport(), null, RangePlan.DEFAULT, RetryPlan.NONE)
        val failed = try { d.fetch(e); null } catch (x: TajweedError) { x }
        assertEquals("download_failed", failed?.code)
        assertEquals("one request, with If-Range of the old bytes", listOf("\"v1\""), server.requests.map { it.ifRange })
        // what arrived of the new file is kept, under its validator; the old bytes are gone
        val part = File(root, "f.bin.part")
        assertEquals(cutAt, part.length())
        assertArrayEquals(bytes.copyOf(cutAt.toInt()), part.readBytes())
        assertEquals("\"v2\"", File(root, "f.bin.part.v").readText().trim())
        assertTrue("nothing is left beside", !File(root, "f.bin.part" + ModelDownloader.NEW_SUFFIX).exists())
        // the next call goes on from the kept byte, with the new validator
        server.plan = { _, _, _ -> Do.Serve }
        server.requests.clear()
        val r = d.fetch(e)
        assertTrue(r.ok)
        assertEquals(listOf("bytes=$cutAt-"), server.requests.map { it.range })
        assertEquals(listOf("\"v2\""), server.requests.map { it.ifRange })
        assertArrayEquals(bytes, File(root, "f.bin").readBytes())
    }
}
