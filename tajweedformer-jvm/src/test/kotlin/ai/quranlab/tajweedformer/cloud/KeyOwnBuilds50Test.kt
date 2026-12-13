package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.KeyBuilds
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Contract 50.6 items 1 and 2 (SDK 4.1.2, a key's own builds), through the public Client with the REAL Core
 * ([TwoContextKit]): an app's production key, whose config names one build (stable), and its development key, whose
 * config names another (beta), on one storage folder, one Client after the other, as the release and debug builds of
 * one app on one device (the report of 2026-12-12: the release build opened the development key's beta build).
 *
 * - Each Client sends only its own key's app token, never asks its config with the other key's ETag, and opens only its
 *   own key's build in use; the other key's build is never opened, and neither build's folder is pruned while its key's
 *   record names it. A Client whose key is not the install certificate's attests before its first lease (50.2 item 5).
 * - A store of 4.1.1 (the state in `cloud/` itself, the record `models/current.json`) is the key's that its token names:
 *   the development key starting first installs its own build, and the production key then opens the build it had,
 *   with nothing downloaded again.
 */
class KeyOwnBuilds50Test : ai.quranlab.tajweedformer.OpenChecked() {
    private lateinit var kit: TwoContextKit

    @Before
    fun up() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        kit = TwoContextKit()
        kit.modelsPath = true
    }

    @After
    fun down() {
        if (::kit.isInitialized) kit.close()
    }

    private val models: File get() = File(kit.storage, "models")
    private fun folder(build: String): File = File(File(models, "v4.0"), build)

    /** A Client of [key] opens a Model and closes; the build it opened. */
    private fun open(key: String): String = runBlocking {
        val c = kit.client(key = key)
        try { c.model().use { it.build } } finally { c.close() }
    }

    /** The keys the app tokens sent since request [from] name (one entry per request that carried one). */
    private fun tokenKeys(from: Int): Set<String?> = kit.stub.seen.drop(from).mapNotNull { s ->
        s.headers["authorization"]?.removePrefix("Bearer ")?.let { KeyBuilds.tokenKey(it) }
    }.toSet()

    private fun configAsks(from: Int) = kit.stub.seen.drop(from).filter { it.path == "/v1/config" }

    /** The development key's beta build beside the production key's stable one: (stable, beta). */
    private fun twoBuilds(): Pair<String, String> {
        val stable = kit.served.build
        val beta = kit.newerBuild()
        kit.stub.recommendedOther = kit.stub.recommended!! + ("revision" to beta)
        return stable to beta
    }

    @Test
    fun twoKeysOnOneStorageEachOpenOnlyTheirOwnBuild() = runBlocking {
        withTimeout(240_000) {
            val (stable, beta) = twoBuilds()
            assertEquals(stable, open(kit.stub.key))
            // the development key: a first install of its own build, with its own token and config
            val n1 = kit.stub.seen.size
            assertEquals("the development key opens its own build", beta, open(kit.stub.otherKey))
            assertEquals(setOf<String?>("devkey02"), tokenKeys(n1))
            assertTrue("never the production key's ETag", configAsks(n1).isNotEmpty() && configAsks(n1).all { it.headers["if-none-match"] == null })
            // 50.2 item 5: the certificate was the production key's, so it attested under its own key before its first lease
            val firstLease = kit.stub.seen.drop(n1).indexOfFirst { it.path == "/v1/model-key" }
            assertTrue("a lease asked", firstLease >= 0)
            assertTrue("an attest of its own key before it", kit.stub.seen.drop(n1).take(firstLease).any {
                it.path == "/v1/attest" && it.headers["x-qlab-key"] == kit.stub.otherKey && String(it.body).contains("\"install_key\"")
            })
            assertTrue("the production key's build stays", folder(stable).isDirectory)
            // the production key again: its own build in use, never the development key's newer one
            kit.staleConfig()
            val n2 = kit.stub.seen.size
            assertEquals("the production key opens its own build", stable, open(kit.stub.key))
            assertEquals(setOf<String?>("testkey01"), tokenKeys(n2))
            assertTrue("the development key's build stays", folder(beta).isDirectory)
            assertEquals(stable, KeyBuilds.inUse(models, "testkey01"))
            assertEquals(beta, KeyBuilds.inUse(models, "devkey02"))
            // and the development key again: its own build, with nothing pruned
            assertEquals(beta, open(kit.stub.otherKey))
            assertTrue(folder(stable).isDirectory && folder(beta).isDirectory)
            assertFalse("no record of before section 50", File(models, KeyBuilds.CURRENT_BEFORE).exists())
        }
    }

    @Test
    fun aStoreOfBefore50IsAdoptedByTheKeyItsTokenNames() = runBlocking {
        withTimeout(240_000) {
            val (stable, beta) = twoBuilds()
            assertEquals(stable, open(kit.stub.key))
            // as 4.1.1 kept it: the key's state in cloud/ itself, its record models/current.json
            val cloud = File(kit.storage, "cloud")
            val own = KeyBuilds.dir(kit.storage, "testkey01")
            own.listFiles()!!.forEach { assertTrue(it.renameTo(File(cloud, it.name))) }
            assertTrue(own.delete())
            assertTrue(KeyBuilds.currentFile(models, "testkey01").renameTo(File(models, KeyBuilds.CURRENT_BEFORE)))
            val stableFiles = kit.paths().count { it.startsWith("$stable/") }
            // the development key starts first: the store is the production key's (its token names it), so it installs its own
            assertEquals("the development key never opens the production key's build in use", beta, open(kit.stub.otherKey))
            assertFalse(File(models, KeyBuilds.CURRENT_BEFORE).exists())
            assertEquals("the production key's record, adopted", stable, KeyBuilds.inUse(models, "testkey01"))
            assertTrue(folder(stable).isDirectory)
            // the production key opens the build it had, with nothing of it downloaded again
            kit.staleConfig()
            assertEquals(stable, open(kit.stub.key))
            assertEquals("nothing of the build in use downloaded again", stableFiles, kit.paths().count { it.startsWith("$stable/") })
            assertNull(File(cloud, "token.json").takeIf { it.exists() })
        }
    }
}
