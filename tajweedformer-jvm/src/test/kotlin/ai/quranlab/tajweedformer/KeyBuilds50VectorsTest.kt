package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.AppIdentity
import ai.quranlab.tajweedformer.cloud.AppToken
import ai.quranlab.tajweedformer.cloud.QuranLabApi
import ai.quranlab.tajweedformer.cloud.QuranLabKey
import ai.quranlab.tajweedformer.cloud.TokenProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Contract section 50 (`vectors/key_builds_50.json`, quranlab-contract b42ebe18477388c8dc0379a005c4c527b2e056be, 1.34.0):
 * `key_id`, `token`, `stored`, `in_use` and `prune_keeps` through the SDK's own code (50.6 item 3; `lease` is the
 * server's). The key id and the tag a Client's state is kept under ([KeyBuilds.keyIdOf], [KeyBuilds.tagOf]); a stored
 * token as [TokenProvider] reads it from its key's folder ([KeyBuilds.tokenUse]); whose stored state is, with the files
 * where a storage folder keeps them, moved by the start's [KeyBuilds.adopt]; each key's build in use from its record
 * after that adoption, and what the open does with it ([KeyBuilds.open], which the Client's update decision uses); and
 * the builds a prune keeps ([KeyBuilds.kept], which every prune of the Client uses).
 */
@Suppress("UNCHECKED_CAST")
class KeyBuilds50VectorsTest : OpenChecked() {
    private fun copy(): ByteArray = javaClass.getResourceAsStream("/vectors40/key_builds_50.json")!!.use { it.readBytes() }

    private val v: Map<String, Any?> by lazy { Json.parse(String(copy(), Charsets.UTF_8)) as Map<String, Any?> }

    private fun cases(k: String): List<Map<String, Any?>> = (v[k] as List<Map<String, Any?>>).also {
        assertEquals("the file's own count of $k", ((v["counts"] as Map<String, Double>)[k])!!.toInt(), it.size)
    }

    private val dirs = ArrayList<File>()

    private fun temp(): File = Files.createTempDirectory("tj-keybuilds50-").toFile().also { dirs += it }

    @After
    fun down() {
        dirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun theCopyIsTheContractsByteForByte() {
        val sha = MessageDigest.getInstance("SHA-256").digest(copy()).joinToString("") { "%02x".format(it) }
        assertEquals("the contract's key_builds_50.json at b42ebe1", "ca5f02429a922729043a1fca128f8a028bb30847ae5e39410bb0af431a6cd376", sha)
        assertEquals("1.34.0", v["version"])
        val dir = System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR") ?: return
        val theirs = File(dir, "key_builds_50.json").takeIf { it.isFile } ?: return
        assertArrayEquals(theirs.readBytes(), copy())
    }

    @Test
    fun theKeyIdOfEveryKey() {
        for (c in cases("key_id")) {
            val key = c["key"] as String
            val id = c["key_id"] as String?
            assertEquals(c["name"] as String, id, KeyBuilds.keyIdOf(key))
            // the tag a Client's state is kept under: its key id, else a stable name no key id has
            val tag = KeyBuilds.tagOf(key)
            if (id != null) assertEquals(c["name"] as String, id, tag)
            else assertTrue(c["name"] as String, tag.startsWith("_") && tag == KeyBuilds.tagOf(key) && KeyBuilds.keyIdOf("qlk_v1_${tag}_" + "A".repeat(22)) == null)
        }
    }

    @Test
    fun aStoredTokenIsSentOnlyByItsOwnKey() {
        var throughProvider = 0
        for (c in cases("token")) {
            val name = c["name"] as String
            val id = c["key_id"] as String?
            val token = c["token"] as String
            val use = c["use"] as Boolean
            assertEquals(name, use, KeyBuilds.tokenUse(id, token))
            // the Client's token provider, its key's stored token in its key's folder: cached (sent while fresh) only when it
            // is this key's or names none. At clock 0 the vectors' tokens with a payload are fresh; the others are never
            // sent for that reason, whatever their key
            if (id == null || !AppToken.parse(token).fresh(0)) continue
            val dir = KeyBuilds.dir(temp(), id).apply { mkdirs() }
            File(dir, "token.json").writeText(token)
            val p = TokenProvider(QuranLabApi(), QuranLabKey.parse("qlk_v1_${id}_" + "A".repeat(22))!!, AppIdentity("org.example.recite", "1.0", "Recite"),
                dir, null, clock = { 0L })
            assertEquals(name, use, p.cachedFresh()?.token == token)
            throughProvider++
        }
        assertEquals("the cases read through the token provider", 5, throughProvider)
    }

    @Test
    fun theStoredStateIsTheKeysItWasAskedUnder() {
        for (c in cases("stored")) {
            val name = c["name"] as String
            val id = c["key_id"] as String
            val storedKey = c["stored_key"] as String?
            val tokenKey = c["token_key"] as String?
            val owner = c["owner"] as String
            assertEquals(name, owner, KeyBuilds.owner(id, storedKey, tokenKey))
            assertEquals(name, c["use"] as Boolean, owner == id)
            // on disk: state with a key in its key's folder; state of before section 50 in `cloud/` itself, beside the token
            // a 4.1.1 Client stored there. The start of this key's Client moves what is of before to its owner
            val storage = temp()
            val cloud = File(storage, "cloud").apply { mkdirs() }
            val at = if (storedKey != null) KeyBuilds.dir(storage, storedKey).apply { mkdirs() } else cloud
            File(at, "config.body").writeText("{}")
            File(at, "config.meta.json").writeText("{}")
            tokenKey?.let { File(cloud, "token.json").writeText(token(it)) }
            KeyBuilds.adopt(storage, id)
            assertTrue("$name: the config is its owner's", File(KeyBuilds.dir(storage, owner), "config.body").isFile)
            assertEquals("$name: this key's Client has it", c["use"] as Boolean, File(KeyBuilds.dir(storage, id), "config.body").isFile)
            assertFalse("$name: nothing of before stays in cloud/", File(cloud, "config.body").exists() || File(cloud, "token.json").exists())
            tokenKey?.let { assertEquals("$name: the token is its key's", token(it), File(KeyBuilds.dir(storage, it), "token.json").readText()) }
        }
    }

    @Test
    fun eachKeyOpensOnlyItsOwnBuildInUse() {
        for (c in cases("in_use")) {
            val name = c["name"] as String
            val id = c["key_id"] as String
            val storage = temp()
            val models = File(storage, "models").apply { mkdirs() }
            for (r in c["records"] as List<Map<String, Any?>>) record(KeyBuilds.currentFile(models, r["key"] as String), r["build"] as String)
            // a record of before section 50 (`models/current.json`), beside the stored token of the key that owns the state
            val legacy = c["legacy"] as Map<String, Any?>?
            legacy?.let {
                record(File(models, KeyBuilds.CURRENT_BEFORE), it["build"] as String)
                File(storage, "cloud").mkdirs()
                File(storage, "cloud/token.json").writeText(token(it["owner"] as String))
            }
            val had = KeyBuilds.currentFile(models, id).isFile
            KeyBuilds.adopt(storage, id)
            val inUse = KeyBuilds.inUse(models, id)
            val want = "in_use ${c["in_use"]} adopted ${c["adopted"]} open ${c["open"]}"
            val got = "in_use $inUse adopted ${!had && inUse != null} open ${KeyBuilds.open(inUse, c["config"] as String?)}"
            assertEquals(name, want, got)
            // the record of before is gone: its owner's own record now, unless that key had one already (which wins)
            if (legacy != null) {
                assertFalse(name, File(models, KeyBuilds.CURRENT_BEFORE).exists())
                val owner = legacy["owner"] as String
                val ownerHad = (c["records"] as List<Map<String, Any?>>).firstOrNull { it["key"] == owner }?.get("build")
                assertEquals(name, ownerHad ?: legacy["build"], KeyBuilds.inUse(models, owner))
            }
        }
    }

    @Test
    fun aPruneKeepsEveryBuildAKeysRecordNames() {
        for (c in cases("prune_keeps")) {
            val models = File(temp(), "models").apply { mkdirs() }
            for (r in c["records"] as List<Map<String, Any?>>) record(KeyBuilds.currentFile(models, r["key"] as String), r["build"] as String)
            (c["legacy"] as String?)?.let { record(File(models, KeyBuilds.CURRENT_BEFORE), it) }
            assertEquals(c["name"] as String, c["kept"] as List<String>, KeyBuilds.kept(models, c["keep"] as String?).toList())
        }
    }

    /** A current-build record as the Client writes it (44.1). */
    private fun record(f: File, build: String) {
        f.writeText(Json.write(linkedMapOf("model_id" to "v4.0", "repo" to "Quran-Lab/tajweedformer-v4", "build" to build, "version" to "4.0.0",
            "folder" to "sdk/v4.0", "key_id" to null)))
    }

    /** A stored app token naming [k] (its signature made up, as the vectors' are). */
    private fun token(k: String): String =
        "qlt_v1." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(Json.write(linkedMapOf("v" to 1, "app" to "android:x", "att" to false,
            "exp" to 1797000000, "k" to k)).toByteArray()) + "." + "x".repeat(43)
}
