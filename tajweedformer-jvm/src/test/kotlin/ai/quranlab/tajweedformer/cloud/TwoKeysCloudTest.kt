package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.KeyBuilds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Contract 50.2 items 1 and 2 (SDK 4.1.2), with no Core: two keys of one app (its production key and its development
 * key) on one storage folder, one after the other, as an app's release and debug builds on one device. Each sends only
 * its own app token, asks its config with only its own ETag, and has only its own config in force (and its own fresh
 * stamp: the other key's answer never spares it a request). A store of 4.1.1 is the key's its token names.
 */
class TwoKeysCloudTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val stub = StubQlab()
    private val storage: File = Files.createTempDirectory("tj-twokeys-").toFile()
    private val a = "a".repeat(40)
    private val b = "b".repeat(40)

    init {
        stub.recommended = stub.recommended!! + ("revision" to a)
        stub.recommendedOther = stub.recommended!! + ("revision" to b)
    }

    @After
    fun down() {
        stub.close()
        storage.deleteRecursively()
    }

    private fun production() = stub.cloud(storage)
    private fun development() = stub.cloud(storage, CloudOptions(stub.otherKey, contributions = true, apiUrl = stub.base, trustedKeys = listOf(stub.publicKey)))

    /** The keys the app tokens sent since request [from] name (one entry per request that carried one). */
    private fun tokenKeys(from: Int): List<String?> = stub.seen.drop(from).mapNotNull { s ->
        s.headers["authorization"]?.removePrefix("Bearer ")?.let { KeyBuilds.tokenKey(it) }
    }

    private fun configAsks(from: Int) = stub.seen.drop(from).filter { it.path == "/v1/config" }

    @Test
    fun eachKeySendsOnlyItsOwnTokenAndUsesOnlyItsOwnConfig() {
        val p = production()
        assertEquals(a, p.refreshConfig()?.recommendedRevision)
        assertTrue(p.configFresh())
        // the development key on the same storage: the production key's config, ETag and fresh stamp are not its own
        val d = development()
        assertNull("another key's config is never in force", d.currentConfig)
        assertFalse("another key's answer is no fresh config of this key", d.configFresh())
        val n1 = stub.seen.size
        assertEquals(b, d.refreshConfigIfOlder()?.recommendedRevision)
        assertEquals("one config request", 1, configAsks(n1).size)
        assertNull("not conditional on another key's ETag", configAsks(n1).single().headers["if-none-match"])
        assertEquals("its own token only", listOf<String?>("devkey02"), tokenKeys(n1).distinct())
        // the production key again: its own token (no new one) and its own config, in force and fresh with no request
        val p2 = production()
        assertEquals(a, p2.currentConfig?.recommendedRevision)
        assertTrue(p2.configFresh())
        val n2 = stub.seen.size
        assertEquals(a, p2.refreshConfigIfOlder()?.recommendedRevision)
        assertEquals("no request inside its own fresh stamp", n2, stub.seen.size)
        // asked again: conditional on its own ETag (a 304), with its own stored token
        assertEquals(a, p2.refreshConfig()?.recommendedRevision)
        assertTrue("its own ETag", configAsks(n2).single().headers["if-none-match"] != null)
        assertTrue("no token asked: its own was kept", stub.seen.drop(n2).none { it.path == "/v1/attest" })
        assertEquals(listOf<String?>("testkey01"), tokenKeys(n2).distinct())
        // and the development key's own config is still its own
        assertEquals(b, development().currentConfig?.recommendedRevision)
    }

    @Test
    fun aStoredTokenOfAnotherKeyIsNeverSent() {
        val p = production()
        p.refreshConfig()
        // the production key's token where the development key keeps its own (a store that went wrong): never sent
        val mine = KeyBuilds.dir(storage, "devkey02").apply { mkdirs() }
        File(KeyBuilds.dir(storage, "testkey01"), "token.json").copyTo(File(mine, "token.json"))
        val n = stub.seen.size
        development().refreshConfig()
        assertTrue("a token of its own asked", stub.seen.drop(n).any { it.path == "/v1/attest" && it.headers["x-qlab-key"] == stub.otherKey })
        assertEquals(listOf<String?>("devkey02"), tokenKeys(n).distinct())
    }

    /** 50.6 item 2 (the cloud's part; the build in use's is KeyOwnBuilds50Test's): a store of 4.1.1 (no key) whose token
     *  names the production key is the production key's, also when the development key starts first. */
    @Test
    fun aStoreOfBefore50IsTheKeysItsTokenNames() {
        production().refreshConfig()
        // as 4.1.1 kept it: the key's state in cloud/ itself, its record models/current.json
        val cloud = File(storage, "cloud")
        val own = KeyBuilds.dir(storage, "testkey01")
        own.listFiles()!!.forEach { assertTrue(it.renameTo(File(cloud, it.name))) }
        assertTrue(own.delete())
        File(storage, "models").mkdirs()
        File(storage, "models/current.json").writeText("""{"model_id":"v4.0","repo":"r","build":"$a","version":"4.0.0","folder":"sdk/v4.0","key_id":null}""")
        val n = stub.seen.size
        val d = development()
        assertNull("the development key does not take it", d.currentConfig)
        assertFalse(File(cloud, "token.json").exists() || File(cloud, "config.body").exists() || File(storage, "models/current.json").exists())
        assertEquals("the production key adopted the record", a, KeyBuilds.inUse(File(storage, "models"), "testkey01"))
        assertNull("the development key has no build in use", KeyBuilds.inUse(File(storage, "models"), "devkey02"))
        assertEquals(b, d.refreshConfig()?.recommendedRevision)
        assertEquals(listOf<String?>("devkey02"), tokenKeys(n).distinct())
        // the production key finds its own config, fresh stamp and token where they were moved: no request at all
        val n2 = stub.seen.size
        val p = production()
        assertEquals(a, p.refreshConfigIfOlder()?.recommendedRevision)
        assertEquals(n2, stub.seen.size)
        assertTrue(p.tokens!!.cachedFresh() != null)
    }
}
