package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Contract section 43 through the public Client ([TwoContextKit], the real Core): the signed config's `reference`
 * (43.3) reaches `model.reference` (43.4.1, 43.7), and `removeModels()` leaves the stored packs (43.4.2, 43.8 test 5).
 * The records themselves, the fetch and its errors: Reference43Test.
 */
class ReferencePackClientTest : ai.quranlab.tajweedformer.OpenChecked() {
    private lateinit var kit: TwoContextKit
    private val clients = ArrayList<TajweedClient>()

    @Before
    fun up() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        kit = TwoContextKit()
    }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        if (::kit.isInitialized) kit.close()
    }

    private fun client(): TajweedClient = kit.client().also { clients += it }

    private fun spec(tokens: String, sha: String = "ab".repeat(32)) = mapOf("riwaya" to "hafs", "path" to "/reference/hafs/$sha/expected_tj3.zfx.gz",
        "sha256" to sha, "size" to 24476, "gz_sha256" to "cd".repeat(32), "gz_size" to 9000, "tokens_sha256" to tokens)

    private fun failure(f: () -> Unit): TajweedError = try { f(); throw AssertionError("no failure") } catch (e: TajweedError) { e }

    /** The config names a pack for the model's tokens that is not stored: `pack_download` (verify, missing) before
     *  fetch(); one for other tokens: `pack_mismatch` (verify, incompatible). */
    @Test
    fun theConfigsPackReachesTheModelsReference() = runBlocking {
        withTimeout(120_000) {
            val tokens = kit.manifest.tokensSha256
            kit.stub.extra = mapOf("reference" to spec(tokens))
            val c = client()
            c.model().use { m ->
                val r = m.reference
                assertNotNull(r)
                assertFalse("the named pack is not stored", r!!.isDownloaded)
                val e = failure { r.words(1, 1) }
                assertEquals(listOf("reference_missing", "verify", "missing", "pack_download"), e.errorCause!!.let { listOf(e.code, it.stage, it.reason, it.errorCode) })
                assertEquals("invalid_argument", failure { r.words(2, 287) }.code)
            }
            c.close(); clients.remove(c)
            kit.stub.extra = mapOf("reference" to spec("11".repeat(32)))
            File(kit.storage, "cloud/config.at").takeIf { it.isFile }?.writeText((System.currentTimeMillis() - 301_000L).toString())
            val c2 = client()
            c2.model().use { m ->
                val e = failure { m.reference!!.crossAyah(1, 1) }
                assertEquals(listOf("reference_missing", "verify", "incompatible", "pack_mismatch"), e.errorCause!!.let { listOf(e.code, it.stage, it.reason, it.errorCode) })
            }
        }
    }

    /** 43.4.1 and 43.4.2 (amended 2026-12-05, contract 7040f8e): a stored pack with the model's tokens is the pack in force
     *  whatever else the config names: isDownloaded, and fetch() asks for nothing, while the config names another build's
     *  pack (a new build pending under section 44, the build in use keeping its own) and while it names none. */
    @Test
    fun aStoredPackWithTheModelsTokensIsInForceWhateverElseTheConfigNames() = runBlocking {
        withTimeout(120_000) {
            val tokens = kit.manifest.tokensSha256.lowercase()
            val table = javaClass.getResourceAsStream("/reference_vectors/table.zfx")!!.use { it.readBytes() }
            for (i in 0 until 32) table[72 + i] = tokens.substring(2 * i, 2 * i + 2).toInt(16).toByte()
            File(kit.storage, "reference/hafs/${"ee".repeat(32)}/expected_tj3.zfx").apply { parentFile.mkdirs(); writeBytes(table) }
            for (named in listOf(spec("11".repeat(32)), null)) {
                kit.stub.extra = if (named != null) mapOf("reference" to named) else emptyMap()
                File(kit.storage, "cloud/config.at").takeIf { it.isFile }?.writeText((System.currentTimeMillis() - 301_000L).toString())
                val c = client()
                c.model().use { m ->
                    val r = m.reference!!
                    val what = if (named != null) "another build's pack named" else "no pack named"
                    assertTrue("$what: isDownloaded", r.isDownloaded)
                    val asked = kit.paths().size
                    r.fetch()
                    assertEquals("$what: fetch() asks for no file of the build", asked, kit.paths().size)
                    assertTrue("$what: and for no pack", kit.stub.seen.none { it.path.startsWith("/reference/") })
                }
                c.close(); clients.remove(c)
            }
        }
    }

    /** 43.4.2: the packs are kept beside the model folders; removeModels() leaves them. */
    @Test
    fun removeModelsLeavesTheStoredPacks() = runBlocking {
        withTimeout(120_000) {
            val pack = File(kit.storage, "reference/hafs/${"ab".repeat(32)}/expected_tj3.zfx")
            pack.parentFile.mkdirs()
            pack.writeBytes(javaClass.getResourceAsStream("/reference_vectors/table.zfx")!!.use { it.readBytes() })
            val c = client()
            c.model().close()
            c.removeModels()
            assertFalse("the model folders went", File(kit.storage, "models").exists())
            assertTrue("the pack stays", pack.isFile)
        }
    }
}
