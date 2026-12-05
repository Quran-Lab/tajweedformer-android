package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/**
 * Contract section 43 (`sdk_4.0.0/REFERENCE_FULL.md`, quranlab-contract 62111d4): the whole reference data from the
 * public pack, read by the engine's open reader built into the SDK's JNI library (native/reference, tajweedformer-sdk
 * 8815042, API version 5), and the 43.8 tests:
 *
 * 1. each vector's `words()` and `crossAyah()`, written back as the canonical JSON with one LF, equal the file's bytes:
 *    on `table.zfx` for its 12 ayahs always, on the pack for all 41 where the pack is at hand (TJ_REFERENCE_PACK);
 * 2. `units()` equals the record's units with the bar between words;
 * 3. `names()` equals `index.json` `names`;
 * 4. a pack whose `gz_sha256`, `sha256`, size or tokens do not check is `pack_mismatch` and nothing is stored; before
 *    `fetch()` the call is `pack_download`, and `words(2, 287)` is `invalid_argument`;
 * 5. a second `fetch()` makes no request (and `removeModels()` leaves `<storage>/reference`: TajweedClientReferenceTest);
 * 6. with the pack at hand, every ayah against `all_ayahs`.
 *
 * The fetch runs against a stand-in `models` host list ([Hosts]); the pack's `.gz` is made here from `table.zfx` with
 * Python's gzip settings (level 9, mtime 0), or is the pack's own `.gz` where it is at hand.
 */
@Suppress("UNCHECKED_CAST")
class Reference43Test : OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-ref43-").toFile().also { dirs += it }

    @Before
    fun need() = assumeTrue("the host JNI library is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}",
        CoreLibrary.available.let { CoreLibrary.jniLoaded })

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    private fun res(name: String): ByteArray = javaClass.getResourceAsStream("/reference_vectors/$name")!!.use { it.readBytes() }
    private val index: Map<String, Any?> by lazy { Json.parse(String(res("index.json"), Charsets.UTF_8)) as Map<String, Any?> }
    private val vectors: List<Map<String, Any?>> get() = index["vectors"] as List<Map<String, Any?>>
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun int(v: Any?) = (v as Double).toInt()

    /** The pack where it is at hand (TJ_REFERENCE_PACK, the pack's plain table); null without it. */
    private val pack: File? by lazy {
        (System.getProperty("TJ_REFERENCE_PACK") ?: System.getenv("TJ_REFERENCE_PACK") ?: "")
            .let(::File).takeIf { it.isFile && it.length() == 5_489_848L }
    }

    private fun table(): File = File(temp(), "table.zfx").also { it.writeBytes(res("table.zfx")) }

    private fun canonical(p: OpenPack, s: Int, a: Int): String {
        val r = p.ayah(s, a)!!
        return ReferenceRecords.canonical(r.surah, r.ayah, r.words, r.crossAyah) + "\n"
    }

    // ------------------------------------------------------------------ the vectors

    @Test
    fun theVectorsAreTheContractsByteForByte() {
        assertEquals(41, vectors.size)
        for (v in vectors) assertEquals(v["file"] as String, v["sha256"], sha(res(v["file"] as String)))
        val t = index["table"] as Map<String, Any?>
        assertEquals(t["sha256"], sha(res("table.zfx")))
        // where the contract is at hand, byte for byte its folder
        val dir = (System.getProperty("TJ_VECTORS40_DIR") ?: System.getenv("TJ_VECTORS40_DIR"))?.let { File(File(it).parentFile, "reference_vectors") } ?: return
        if (!dir.isDirectory) return
        for (n in vectors.map { it["file"] as String } + listOf("index.json", "table.zfx")) assertArrayEquals(n, File(dir, n).readBytes(), res(n))
    }

    /** 43.10: the reader is the engine's, vendored unchanged from tajweedformer-sdk 8815042 (API version 5). */
    @Test
    fun theReaderIsTheEnginesUnchanged() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "native/reference").isDirectory }
        assertEquals("be69ca944af9be621670b2bde89fa771eaa56213f5b6e7a242ab712bded8eb17", sha(File(root, "native/reference/reference.c").readBytes()))
        assertEquals("34820e8c5752de4e7099c83deddb6427c95e193c202874c3934de9ba7204de5b", sha(File(root, "native/reference/zf_tajweed.h").readBytes()))
        assertTrue(File(root, "native/reference/zf_tajweed.h").readText().contains("#define ZF_TAJWEED_API_VERSION 5"))
    }

    /** 43.8 tests 1 to 3 on table.zfx: its 12 vector ayahs, their units, and the names. */
    @Test
    fun theTablesRecordsAreTheVectorsByteForByte() {
        val inTable = ((index["table"] as Map<String, Any?>)["vector_ayahs"] as List<List<Double>>).map { it[0].toInt() to it[1].toInt() }
        assertEquals(12, inTable.size)
        OpenPack.open(table(), all = true).use { p ->
            for ((s, a) in inTable) {
                val v = vectors.single { int(it["surah"]) == s && int(it["ayah"]) == a }
                assertEquals("$s:$a", String(res(v["file"] as String), Charsets.US_ASCII), canonical(p, s, a))
                unitsAreTheRecords(p, s, a)
            }
            // a table of surah prefixes holds the names its ayahs use, in the pack's order
            val names = index["names"] as List<String>
            assertEquals(listOf("taamanna_ikhtilas", "nakhluqkum_naqis"), p.names())
            assertEquals(p.names(), names.filter { it in p.names() })
        }
    }

    /** 43.8 tests 1 to 3 on the pack: all 41 vectors, where the pack is at hand. */
    @Test
    fun thePacksRecordsAreTheVectorsByteForByte() {
        val f = pack
        assumeTrue("the pack is not at hand (TJ_REFERENCE_PACK)", f != null)
        OpenPack.open(f!!, all = true).use { p ->
            for (v in vectors) {
                val s = int(v["surah"]); val a = int(v["ayah"])
                assertEquals("$s:$a", String(res(v["file"] as String), Charsets.US_ASCII), canonical(p, s, a))
                unitsAreTheRecords(p, s, a)
            }
            assertEquals(index["names"], p.names())
        }
    }

    /** 43.8 test 6: every ayah of the pack against `all_ayahs` (size, SHA-256 and FNV-1a 64). */
    @Test
    fun everyAyahOfThePackIsAllAyahs() {
        val f = pack
        assumeTrue("the pack is not at hand (TJ_REFERENCE_PACK)", f != null)
        val all = index["all_ayahs"] as Map<String, Any?>
        val md = MessageDigest.getInstance("SHA-256")
        // tools/reference_full.py's fnv1a64: its offset is 1469598103934665603 (the contract's value, as written there)
        var fnv = 1469598103934665603L
        var bytes = 0L
        OpenPack.open(f!!, all = true).use { p ->
            for (s in 1..114) for (a in 1..Quran.AYAHS[s - 1]) {
                val b = canonical(p, s, a).toByteArray(Charsets.US_ASCII)
                md.update(b)
                for (x in b) { fnv = fnv xor (x.toLong() and 0xff); fnv *= 0x100000001b3L }
                bytes += b.size
            }
        }
        assertEquals((all["bytes"] as Double).toLong(), bytes)
        assertEquals(all["sha256"], md.digest().joinToString("") { "%02x".format(it) })
        assertEquals(all["fnv1a64"], java.lang.Long.toUnsignedString(fnv, 16).padStart(16, '0'))
    }

    /** 43.8 test 2: `units()` (here the reader's, which `units()` of a build without its own table reads) equals the
     *  record's units with the bar (id 1) between words; every word's offset points at its first unit. */
    private fun unitsAreTheRecords(p: OpenPack, s: Int, a: Int) {
        val r = p.ayah(s, a)!!
        val expected = ArrayList<Int>()
        r.words.forEachIndexed { i, w ->
            if (i > 0) expected += 1
            assertEquals("$s:$a word $i offset", expected.size, w.offset)
            expected += w.units.toList()
        }
        assertEquals("$s:$a units", expected, p.units(s, a)!!.first.toList())
    }

    // ------------------------------------------------------------------ the config's pack (43.3)

    private fun specOf(gz: ByteArray, plain: ByteArray, tokens: String = TOKENS, sha: String = sha(plain)) = ReferencePackSpec.of(mapOf(
        "riwaya" to "hafs", "path" to "/reference/hafs/$sha/expected_tj3.zfx.gz", "sha256" to sha, "size" to plain.size.toDouble(),
        "gz_sha256" to sha(gz), "gz_size" to gz.size.toDouble(), "tokens_sha256" to tokens))!!

    @Test
    fun aConfigsPackIsUsedOnlyWhenEveryFieldIsWellFormed() {
        val ok = mapOf("riwaya" to "hafs", "path" to "/reference/hafs/$PACK/expected_tj3.zfx.gz", "sha256" to PACK, "size" to 5489848.0,
            "gz_sha256" to "bfb40e817aaece513b2700a14ab26943b135288948eec7677e11ca9baa82cf53", "gz_size" to 1001765.0, "tokens_sha256" to TOKENS)
        val s = ReferencePackSpec.of(ok)
        assertNotNull(s)
        assertEquals(5_489_848L, s!!.size)
        assertNotNull("a field added later is ignored", ReferencePackSpec.of(ok + ("later" to 1.0)))
        for (bad in listOf(ok + ("riwaya" to "warsh"), ok + ("sha256" to PACK.uppercase()), ok + ("size" to 0.0), ok + ("gz_size" to 67_108_865.0),
            ok + ("size" to 1.5), ok + ("path" to "/reference/hafs/$PACK/other.gz"), ok - "tokens_sha256", ok + ("gz_sha256" to "abc"))) {
            assertNull("$bad", ReferencePackSpec.of(bad))
        }
    }

    // ------------------------------------------------------------------ fetch (43.4.2)

    /** The `models` hosts: per origin, the answer to a GET of a path (null: no answer, an IOException). */
    private class Hosts(val answers: Map<String, (String, Map<String, String>) -> HttpResponse?>) : HttpTransport {
        val asked = ArrayList<Pair<String, Map<String, String>>>()
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            asked += url to headers
            val origin = url.substringBefore("/reference/")
            return answers[origin]?.invoke(url.removePrefix(origin), headers) ?: throw IOException("no answer from $origin")
        }
    }

    private fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun ok(b: ByteArray) = HttpResponse(200, mapOf("content-type" to "application/gzip", "content-length" to "${b.size}"), ByteArrayInputStream(b))
    private fun status(code: Int) = HttpResponse(code, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun packs(root: File, hosts: Hosts) = ReferencePacks(root, hosts) { listOf("https://cdn.quranlab.ai", "https://cdn-b.quranlab.ai") }

    private fun failureOf(f: () -> Unit): TajweedError = try { f(); throw AssertionError("no failure") } catch (e: TajweedError) { e }

    private fun cause(e: TajweedError) = e.errorCause!!.let { listOf(e.code, it.stage, it.reason, it.errorCode) }

    /** 43.4.2 and 43.8 test 5: the pack from the first host that has it (a 404 is "not here"), checked, stored where 43.4.2
     *  says, with no key and no token; a second fetch makes no request. */
    @Test
    fun fetchStoresThePackOnceFromTheFirstHostThatHasIt() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> status(404) }, "https://cdn-b.quranlab.ai" to { p, _ -> if (p == spec.path) ok(gz) else status(404) }))
        val root = File(temp(), "reference")
        File(root, "hafs/0000000000000000000000000000000000000000000000000000000000000000").apply { mkdirs(); File(this, "expected_tj3.zfx").writeText("old") }
        val f = packs(root, hosts).fetch(spec)
        assertEquals(File(root, "hafs/${spec.sha256}/expected_tj3.zfx"), f)
        assertArrayEquals(plain, f.readBytes())
        assertEquals(listOf("https://cdn.quranlab.ai${spec.path}", "https://cdn-b.quranlab.ai${spec.path}"), hosts.asked.map { it.first })
        assertTrue("no key and no token", hosts.asked.all { (_, h) -> h.keys.none { it.lowercase() in setOf("x-qlab-key", "authorization") } })
        assertEquals("every other pack folder goes", listOf(spec.sha256), File(root, "hafs").listFiles { f -> f.isDirectory }!!.map { it.name })
        packs(root, hosts).fetch(spec)
        assertEquals("a second fetch makes no request", 2, hosts.asked.size)
    }

    /** 43.4.2 step 1: a download cut short is resumed by range at the next host. */
    @Test
    fun aCutDownloadIsResumedByRange() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val half = gz.size / 2
        val hosts = Hosts(mapOf(
            "https://cdn.quranlab.ai" to { _, _ -> HttpResponse(200, mapOf("content-length" to "${gz.size}"), object : java.io.InputStream() {
                var i = 0
                override fun read(): Int = if (i < half) gz[i++].toInt() and 0xff else throw IOException("connection reset")
            }) },
            "https://cdn-b.quranlab.ai" to { _, h ->
                val from = h["Range"]!!.removePrefix("bytes=").removeSuffix("-").toInt()
                HttpResponse(206, mapOf("content-range" to "bytes $from-${gz.size - 1}/${gz.size}"), ByteArrayInputStream(gz.copyOfRange(from, gz.size)))
            }))
        val f = packs(File(temp(), "reference"), hosts).fetch(spec)
        assertArrayEquals(plain, f.readBytes())
        assertEquals("bytes=$half-", hosts.asked[1].second["Range"])
    }

    /** 43.8 test 4: bytes that do not check are `pack_mismatch`, and nothing is stored. */
    @Test
    fun aPackThatDoesNotCheckIsPackMismatchAndNothingIsStored() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val good = specOf(gz, plain)
        // bytes of the right length that do not hash to gz_sha256
        val other = gz.copyOf().also { it[gz.size / 2] = (it[gz.size / 2] + 1).toByte() }
        fun fetch(spec: ReferencePackSpec, body: ByteArray): Pair<TajweedError, File> {
            val root = File(temp(), "reference")
            val e = failureOf { packs(root, Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(body) }))).fetch(spec) }
            return e to root
        }
        val cases = listOf(
            "gz_sha256" to fetch(good, other),
            "sha256" to fetch(specOf(gz, plain, sha = sha(plain + byteArrayOf(0))), gz),
            "size" to fetch(ReferencePackSpec(good.riwaya, good.path, good.sha256, good.size + 1, good.gzSha256, good.gzSize, good.tokensSha256), gz))
        for ((what, r) in cases) {
            assertEquals(what, listOf("reference_missing", "download", "hash", "pack_mismatch"), cause(r.first))
            assertTrue("$what: nothing stored", File(r.second, "hafs").walkTopDown().none { it.isFile && it.name == "expected_tj3.zfx" })
        }
        // a table for other tokens: the reader takes it, its header names other tokens
        val (e, root) = fetch(specOf(gz, plain, tokens = "11".repeat(32)), gz)
        assertEquals(listOf("reference_missing", "verify", "incompatible", "pack_mismatch"), cause(e))
        assertTrue(File(root, "hafs").walkTopDown().none { it.isFile && it.name == "expected_tj3.zfx" })
        // a table the reader refuses
        val broken = plain.copyOf().also { it[200] = (it[200] + 1).toByte() }
        val bgz = gzip(broken)
        val (e2, _) = fetch(specOf(bgz, broken), bgz)
        assertEquals(listOf("reference_missing", "verify", "invalid", "pack_mismatch"), cause(e2))
    }

    /** Contract 43.7 (amended 2026-12-05, 1.23.4): a 2xx whose length is not `gz_size` (shorter, longer, a captive portal's
     *  page, a resumed range that ends short) is `pack_download` (download, http) with its status, not a hash failure (no
     *  security signal), and nothing of it is kept; an earlier version said `pack_mismatch` (download, hash). */
    @Test
    fun aWrongLength2xxIsPackDownloadHttp() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val good = specOf(gz, plain)
        for ((what, body) in listOf("shorter" to gz.copyOf(gz.size - 1), "longer" to gz + byteArrayOf(0, 0), "a portal" to "<html>sign in</html>".toByteArray())) {
            val root = File(temp(), "reference")
            val both = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(body) }, "https://cdn-b.quranlab.ai" to { _, _ -> ok(body) }))
            val e = failureOf { packs(root, both).fetch(good) }
            assertEquals(what, listOf("reference_missing", "download", "http", "pack_download"), cause(e))
            assertEquals("$what: the next host asked too", 2, both.asked.size)
            assertEquals("$what: its status", 200, e.errorCause!!.httpStatus)
            assertTrue("$what: nothing kept", File(root, "hafs").walkTopDown().none { it.isFile && it.name != ".lock" })
        }
        // a resumed range that ends short: 206, and nothing of it kept either
        val root = File(temp(), "reference")
        File(root, "hafs").mkdirs()
        File(root, "hafs/.${good.gzSha256}.gz.part").writeBytes(gz.copyOf(100))
        val shortRange: (String, Map<String, String>) -> HttpResponse? = { _, _ ->
            HttpResponse(206, mapOf("content-range" to "bytes 100-${gz.size - 1}/${gz.size}"), ByteArrayInputStream(gz.copyOfRange(100, gz.size - 10)))
        }
        val short = Hosts(mapOf("https://cdn.quranlab.ai" to shortRange, "https://cdn-b.quranlab.ai" to { _, _ -> ok(gz.copyOf(5)) }))
        val e = failureOf { packs(root, short).fetch(good) }
        assertEquals(listOf("reference_missing", "download", "http", "pack_download"), cause(e))
        assertEquals("the last host's answer", 200, e.errorCause!!.httpStatus)
        assertTrue("nothing kept", File(root, "hafs").walkTopDown().none { it.isFile && it.name.endsWith(".part") })
    }

    /** Bytes are resumed only from an answer whose declared length was the pack's. A portal's 200 (another length) cut
     *  by a reset leaves nothing, so the next host's answer is the whole pack (an earlier version kept the portal's
     *  bytes, resumed them with the next host's 206 and failed pack_mismatch/hash); alone, such a host is pack_download
     *  (download, http). */
    @Test
    fun bytesOfAnAnswerOfAnotherLengthAreNeverResumed() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val page = "<html>sign in to the hotel's network</html>".toByteArray()
        val portal: (String, Map<String, String>) -> HttpResponse? = { _, _ ->
            HttpResponse(200, mapOf("content-length" to "${page.size * 4}"), object : java.io.InputStream() {
                var i = 0
                override fun read(): Int = if (i < page.size) page[i++].toInt() and 0xff else throw IOException("connection reset")
            })
        }
        val good: (String, Map<String, String>) -> HttpResponse? = { _, h ->
            val range = h["Range"]
            if (range == null) ok(gz) else {
                val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                HttpResponse(206, mapOf("content-range" to "bytes $from-${gz.size - 1}/${gz.size}"), ByteArrayInputStream(gz.copyOfRange(from, gz.size)))
            }
        }
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to portal, "https://cdn-b.quranlab.ai" to good))
        val f = packs(File(temp(), "reference"), hosts).fetch(spec)
        assertArrayEquals(plain, f.readBytes())
        assertNull("the next host was asked for the whole pack", hosts.asked[1].second["Range"])
        // the portal alone
        val root = File(temp(), "reference")
        val alone = Hosts(mapOf("https://cdn.quranlab.ai" to portal, "https://cdn-b.quranlab.ai" to portal))
        val e = failureOf { packs(root, alone).fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "http", "pack_download"), cause(e))
        assertTrue("nothing kept", File(root, "hafs").walkTopDown().none { it.isFile && it.name.endsWith(".part") })
    }

    /** Bytes of an answer that declared no length are never kept for a resume, however the answer ended: the Client's
     *  close between two reads, a full disk. */
    @Test
    fun bytesOfAnAnswerOfNoDeclaredLengthAreNeverKept() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        // the Client closes while the answer drips (its abort ends no read here)
        val root = File(temp(), "reference")
        val closing = Cancellation()
        val drip: (String, Map<String, String>) -> HttpResponse? = { _, _ ->
            HttpResponse(200, mapOf("content-type" to "application/gzip"), object : java.io.InputStream() {
                var i = 0
                override fun read(): Int = if (i < gz.size) { if (i == gz.size / 2) closing.cancel(); gz[i++].toInt() and 0xff } else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (i >= gz.size) return -1
                    if (i >= gz.size / 2) closing.cancel()
                    val n = minOf(len, 64, gz.size - i)
                    System.arraycopy(gz, i, b, off, n)
                    i += n
                    return n
                }
            }, onAbort = {})
        }
        val e = failureOf { ReferencePacks(root, Hosts(mapOf("https://cdn.quranlab.ai" to drip)), cancel = closing) { listOf("https://cdn.quranlab.ai") }.fetch(spec) }
        assertEquals("cancelled", e.code)
        assertTrue("nothing kept", File(root, "hafs").walkTopDown().none { it.isFile && it.name.endsWith(".part") })
        // a full disk after some bytes
        val root2 = File(temp(), "reference")
        val full = ReferencePacks(root2, Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ ->
            HttpResponse(200, mapOf("content-type" to "application/gzip"), ByteArrayInputStream(gz))
        })), output = { f ->
            object : java.io.FileOutputStream(f, true) {
                var n = 0
                override fun write(b: ByteArray, off: Int, len: Int) {
                    // some bytes are written, then the disk is full
                    if (n > 0) throw IOException("No space left on device")
                    super.write(b, off, minOf(len, 1000))
                    n += minOf(len, 1000)
                    throw IOException("No space left on device")
                }
            }
        }) { listOf("https://cdn.quranlab.ai") }
        val e2 = failureOf { full.fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "storage", "pack_download"), cause(e2))
        assertTrue("nothing kept", File(root2, "hafs").walkTopDown().none { it.isFile && it.name.endsWith(".part") })
    }

    /** Step 6 keeps what it cannot read: a pack whose table cannot be read, and every pack while a build's manifest
     *  cannot be read (its tokens unknown). An earlier version deleted both. */
    @Test
    fun theFetchKeepsWhatItCannotRead() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val storage = temp()
        val models = File(storage, "models")
        fun stored(name: String, tokens: String) = File(storage, "reference/hafs/$name/expected_tj3.zfx").apply {
            parentFile.mkdirs()
            val b = plain.copyOf()
            for (i in 0 until 32) b[72 + i] = tokens.substring(2 * i, 2 * i + 2).toInt(16).toByte()
            writeBytes(b)
        }
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))
        fun fetch() = ReferencePacks(File(storage, "reference"), hosts, onDevice = { ReferencePacks.tokensOfBuilds(models) }) { listOf("https://cdn.quranlab.ai") }.fetch(spec)
        // a table that cannot be read (here a folder where the file should be)
        File(storage, "reference/hafs/${"ee".repeat(32)}/expected_tj3.zfx").mkdirs()
        // a build whose manifest cannot be read, beside one that reads
        File(models, "m/b1").mkdirs()
        File(models, "m/b1/manifest.json").writeBytes(javaClass.getResourceAsStream("/two_context_build/manifest.json")!!.use { it.readBytes() })
        File(models, "m/b2/manifest.json").mkdirs()
        stored("bb".repeat(32), "44".repeat(32))
        fetch()
        val left = File(storage, "reference/hafs").listFiles { f -> f.isDirectory }!!.map { it.name }.toSet()
        assertEquals("nothing it cannot read went", setOf(spec.sha256, "ee".repeat(32), "bb".repeat(32)), left)
    }

    /** A fetch waiting for another process's lock beside the packs ends with the
     *  Client's close (cancelled) and with its coroutine's cancellation, never a FileLockInterruptionException and never
     *  waiting on. */
    @Test
    fun aWaitForAnotherProcesssLockEndsWithACloseOrACancel() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val root = File(temp(), "reference")
        File(root, "hafs").mkdirs()
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val other = ProcessBuilder(javaBin, "-Xmx32m", "-cp", System.getProperty("java.class.path"), "ai.quranlab.tajweedformer.HoldFileLock",
            File(root, "hafs/.lock").path).redirectErrorStream(true).start()
        try {
            val out = other.inputStream.bufferedReader()
            assertEquals("the other process holds the lock", "locked", out.readLine())
            val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))
            // the Client's close
            val closing = Cancellation()
            val r = TajweedReference(emptyList(), temp(), null, TOKENS,
                packs = ReferencePacks(root, hosts, cancel = closing) { listOf("https://cdn.quranlab.ai") }, named = { spec })
            var e: Throwable? = null
            val t = Thread { try { runBlocking { r.fetch() } } catch (x: Throwable) { e = x } }.apply { start() }
            t.join(500)
            assertTrue("it waits for the lock", t.isAlive)
            closing.cancel()
            t.join(5_000)
            assertFalse("the close ended the wait", t.isAlive)
            assertTrue("cancelled: $e", e is TajweedError && (e as TajweedError).code == "cancelled")
            // the coroutine's cancellation
            val r2 = reference(root, hosts, spec)
            val job = launch(kotlinx.coroutines.Dispatchers.Default) { r2.fetch() }
            kotlinx.coroutines.delay(500)
            assertFalse(job.isCompleted)
            job.cancel()
            val ended = kotlinx.coroutines.withTimeoutOrNull(5_000) { job.join(); true } ?: false
            assertTrue("the cancel ended the wait", ended)
            assertTrue("as a cancellation", job.isCancelled)
            assertEquals("nothing asked", 0, hosts.asked.size)
        } finally {
            other.outputStream.close()
            other.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            other.destroyForcibly()
        }
    }

    /** 43.7: no host answers: `pack_download` on `download` with that failure's reason; a host's error status is `http`. */
    @Test
    fun noBytesIsPackDownload() {
        val plain = res("table.zfx")
        val spec = specOf(gzip(plain), plain)
        val e = failureOf { packs(File(temp(), "reference"), Hosts(emptyMap())).fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "network", "pack_download"), cause(e))
        val e2 = failureOf { packs(File(temp(), "reference"), Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> status(503) }, "https://cdn-b.quranlab.ai" to { _, _ -> status(503) }))).fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "http", "pack_download"), cause(e2))
        assertEquals(503, e2.errorCause!!.httpStatus)
        val e3 = failureOf { packs(File(temp(), "reference"), Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> status(302) }, "https://cdn-b.quranlab.ai" to { _, _ -> status(302) }))).fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "redirect", "pack_download"), cause(e3))
    }

    /** A full-length `.part` left by an earlier fetch (a reset after the last byte, a kill while it was
     *  hashed or inflated) goes through the hash check: good bytes are stored with no request; bad ones are dropped and
     *  the pack is fetched again. An earlier version failed every later fetch with pack_download and no request. */
    @Test
    fun aFullLengthPartGoesThroughTheHashCheck() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        for (good in listOf(true, false)) {
            val root = File(temp(), "reference")
            File(root, "hafs").mkdirs()
            File(root, "hafs/.${spec.gzSha256}.gz.part").writeBytes(if (good) gz else ByteArray(gz.size))
            val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))
            val f = packs(root, hosts).fetch(spec)
            assertArrayEquals("good $good", plain, f.readBytes())
            assertEquals("good $good: requests", if (good) 0 else 1, hosts.asked.size)
            assertFalse(File(root, "hafs/.${spec.gzSha256}.gz.part").exists())
        }
    }

    /** A full disk while the bytes are written is `storage` (43.7), and no other host is asked; a read
     *  that times out is `timeout`, whatever its message. */
    @Test
    fun aFullDiskIsStorageAndATimeoutIsTimeout() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }, "https://cdn-b.quranlab.ai" to { _, _ -> ok(gz) }))
        val full = ReferencePacks(File(temp(), "reference"), hosts, output = { _ ->
            object : java.io.OutputStream() {
                override fun write(b: Int) = throw IOException("No space left on device")
                override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("No space left on device")
            }
        }) { listOf("https://cdn.quranlab.ai", "https://cdn-b.quranlab.ai") }
        val e = failureOf { full.fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "storage", "pack_download"), cause(e))
        assertEquals("no other host is asked", 1, hosts.asked.size)
        val slow = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ ->
            HttpResponse(200, mapOf("content-length" to "${gz.size}"), object : java.io.InputStream() {
                override fun read(): Int = throw java.net.SocketTimeoutException()
            })
        }))
        val e2 = failureOf { ReferencePacks(File(temp(), "reference"), slow) { listOf("https://cdn.quranlab.ai") }.fetch(spec) }
        assertEquals(listOf("reference_missing", "download", "timeout", "pack_download"), cause(e2))
    }

    /** Two Clients of one storage fetching the same pack at once make one download; a fetch of a
     *  Client that was closed (its cancellation) asks nothing. */
    @Test
    fun onePackFetchAtATimeAndTheClientsCancellation() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val root = File(temp(), "reference")
        val first = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> first.countDown(); go.await(10, java.util.concurrent.TimeUnit.SECONDS); ok(gz) }))
        val a = Thread { packs(root, hosts).fetch(spec) }.apply { start() }
        assertTrue(first.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val b = Thread { packs(root, hosts).fetch(spec) }.apply { start() }
        b.join(500)
        go.countDown()
        a.join(10_000); b.join(10_000)
        assertEquals("one download", 1, hosts.asked.size)
        assertArrayEquals(plain, packs(root, hosts).stored(spec)!!.readBytes())
        val closed = Cancellation().also { it.cancel() }
        val none = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))
        val c = ReferencePacks(File(temp(), "reference"), none, cancel = closed) { listOf("https://cdn.quranlab.ai") }
        assertEquals("a closed Client's fetch is cancelled", "cancelled", failureOf { c.fetch(spec) }.code)
        assertEquals("nothing asked", 0, none.asked.size)
    }

    /** An answer whose body waits for bytes until the request is aborted, as a socket read does: it ignores the thread's
     *  interrupt. [reading] counts down once a read waits. */
    private class Stalled {
        val reading = java.util.concurrent.CountDownLatch(1)
        @Volatile var aborted = false
        val body = object : java.io.InputStream() {
            override fun read(): Int {
                reading.countDown()
                while (!aborted) try { Thread.sleep(5) } catch (_: InterruptedException) {}
                throw IOException("aborted")
            }
        }
        fun response() = HttpResponse(200, mapOf("content-type" to "application/gzip"), body, onAbort = { aborted = true })
    }

    /** Two packs of one riwaya fetched at once in one process: the second waits for the first (the file lock beside the
     *  packs is held once per JVM; an earlier version threw OverlappingFileLockException) and then gets its own
     *  outcome. */
    @Test
    fun twoPacksOfOneRiwayaAtOnceWaitForEachOther() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val good = specOf(gz, plain)
        val other = specOf(gz, plain, sha = "77".repeat(32))
        val root = File(temp(), "reference")
        val first = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { p, _ -> if (p == good.path) { first.countDown(); go.await(10, java.util.concurrent.TimeUnit.SECONDS) }; ok(gz) }))
        var a: Throwable? = null
        var b: Throwable? = null
        val ta = Thread { try { packs(root, hosts).fetch(good) } catch (e: Throwable) { a = e } }.apply { start() }
        assertTrue(first.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val tb = Thread { try { packs(root, hosts).fetch(other) } catch (e: Throwable) { b = e } }.apply { start() }
        tb.join(500)
        go.countDown()
        ta.join(10_000); tb.join(10_000)
        assertNull("the first pack: $a", a)
        assertTrue("the second waited and checked its own bytes: $b", b is TajweedError && (b as TajweedError).errorCause?.errorCode == "pack_mismatch")
        assertArrayEquals(plain, packs(root, hosts).stored(good)!!.readBytes())
    }

    /** A fetch that waits for another fetch of the riwaya ends when its coroutine is cancelled (an earlier version
     *  waited on a monitor for the other one to end). */
    @Test
    fun aFetchWaitingForAnotherEndsWithItsCoroutine() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val root = File(temp(), "reference")
        val first = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> first.countDown(); go.await(20, java.util.concurrent.TimeUnit.SECONDS); ok(gz) }))
        val ta = Thread { try { packs(root, hosts).fetch(spec) } catch (_: Throwable) {} }.apply { start() }
        try {
            assertTrue(first.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val r = reference(root, hosts, spec)
            val job = launch(kotlinx.coroutines.Dispatchers.Default) { r.fetch() }
            kotlinx.coroutines.delay(300)
            job.cancel()
            val ended = kotlinx.coroutines.withTimeoutOrNull(5_000) { job.join(); true } ?: false
            assertTrue("the waiting fetch ended with its coroutine", ended)
        } finally {
            go.countDown()
            ta.join(10_000)
        }
    }

    /** A download that runs ends when its coroutine is cancelled: the read is aborted (an earlier version ended it only
     *  for the Client's close); what came is kept for the next fetch. */
    @Test
    fun aRunningDownloadEndsWithItsCoroutine() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val stalled = Stalled()
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> stalled.response() }))
        val r = reference(File(temp(), "reference"), hosts, spec)
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { r.fetch() }
        try {
            assertTrue(kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { stalled.reading.await(10, java.util.concurrent.TimeUnit.SECONDS) })
            job.cancel()
            val ended = kotlinx.coroutines.withTimeoutOrNull(5_000) { job.join(); true } ?: false
            assertTrue("the download ended with its coroutine", ended)
            assertTrue("its read was aborted", stalled.aborted)
        } finally {
            stalled.aborted = true
        }
    }

    /** The Client's close while its pack downloads ends the app's fetch() with the SDK's `cancelled` (an earlier
     *  version: a bare CancellationException, once the read came back). */
    @Test
    fun aCloseMidFetchIsCancelled() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val stalled = Stalled()
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> stalled.response() }))
        val closing = Cancellation()
        val packs = ReferencePacks(File(temp(), "reference"), hosts, cancel = closing) { listOf("https://cdn.quranlab.ai") }
        val r = TajweedReference(emptyList(), temp(), null, TOKENS, packs = packs, named = { spec })
        var e: Throwable? = null
        val t = Thread { try { runBlocking { r.fetch() } } catch (x: Throwable) { e = x } }.apply { start() }
        try {
            assertTrue(stalled.reading.await(10, java.util.concurrent.TimeUnit.SECONDS))
            closing.cancel()
            t.join(5_000)
            assertFalse("the fetch ended", t.isAlive)
            assertTrue("cancelled: $e", e is TajweedError && (e as TajweedError).code == "cancelled")
        } finally {
            stalled.aborted = true
            t.join(5_000)
        }
    }

    // ------------------------------------------------------------------ model.reference (43.4.1, 43.4.3, 43.7)

    private fun reference(root: File, hosts: Hosts, named: ReferencePackSpec?, tokens: String = TOKENS) =
        TajweedReference(emptyList(), temp(), null, tokens, packs = packs(root, hosts), named = { named })

    /** 43.8 test 4 and 43.7: before fetch() `pack_download` (verify, missing) and `words(2, 287)` `invalid_argument`; after
     *  it the records, the units and the names; the pack stays the one in force with no config. */
    @Test
    fun theRecordsComeFromThePackAfterFetch() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val root = File(temp(), "reference")
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))
        val r = reference(root, hosts, spec)
        assertFalse(r.isDownloaded)
        assertEquals(listOf("reference_missing", "verify", "missing", "pack_download"), cause(failureOf { r.words(1, 1) }))
        assertEquals("invalid_argument", failureOf { r.words(2, 287) }.code)
        r.fetch()
        assertTrue(r.isDownloaded)
        val v = vectors.single { int(it["surah"]) == 1 && int(it["ayah"]) == 2 }
        assertEquals(String(res(v["file"] as String), Charsets.US_ASCII),
            ReferenceRecords.canonical(1, 2, r.words(1, 2), r.crossAyah(1, 2)) + "\n")
        assertEquals(listOf("taamanna_ikhtilas", "nakhluqkum_naqis"), r.names())
        val expected = ArrayList<Int>()
        r.words(1, 2).forEachIndexed { i, w -> if (i > 0) expected += 1; expected += w.units.toList() }
        assertEquals("units() of a build without its own table reads the pack", expected, r.units(1, 2).toList())
        r.close()
        // no config in force: the stored pack with the model's tokens is in force, offline
        val offline = reference(root, Hosts(emptyMap()), null)
        assertTrue(offline.isDownloaded)
        assertEquals(listOf("taamanna_ikhtilas", "nakhluqkum_naqis"), offline.names())
        offline.close()
    }

    /** 43.4.3 (amended 2026-12-05, contract 49a3afe): a build that ships its own table which is not on the device reads
     *  the pack in force for units(), when the pack names the model's tokens; with no such pack its error is as before. */
    @Test
    fun unitsReadThePackWhenTheBuildsOwnTableIsNotOnTheDevice() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val root = File(temp(), "reference")
        packs(root, Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))).fetch(spec)
        val own = ModelManifest.FileEntry("expected_tj3.zfx.qle", 100, "00".repeat(32), listOf("*"), "*", "*", "reference",
            ModelManifest.Need.OPTIONAL, ModelManifest.Encoding.QLE1)
        fun ref(packed: Boolean) = TajweedReference(listOf(own), temp(), null, TOKENS, installed = { false },
            table = { throw AssertionError("the Core's table is not on the device") },
            packs = packs(if (packed) root else File(temp(), "reference"), Hosts(emptyMap())), named = { spec })
        val r = ref(packed = true)
        val words = r.words(1, 2)
        val expected = ArrayList<Int>()
        words.forEachIndexed { i, w -> if (i > 0) expected += 1; expected += w.units.toList() }
        assertEquals("units() reads the pack", expected, r.units(1, 2).toList())
        r.close()
        assertEquals("without the pack: reference_missing as before", "reference_missing", failureOf { ref(packed = false).units(1, 2) }.code)
    }

    /** 43.7: the config names no pack and none is stored: `pack_mismatch` (verify, missing); a pack for other tokens:
     *  `pack_mismatch` (verify, incompatible), at the call and at fetch(). */
    @Test
    fun noUsablePackIsPackMismatch() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val none = reference(File(temp(), "reference"), Hosts(emptyMap()), null)
        assertEquals(listOf("reference_missing", "verify", "missing", "pack_mismatch"), cause(failureOf { none.names() }))
        val other = reference(File(temp(), "reference"), Hosts(emptyMap()), specOf(gz, plain, tokens = "22".repeat(32)))
        assertEquals(listOf("reference_missing", "verify", "incompatible", "pack_mismatch"), cause(failureOf { other.crossAyah(1, 1) }))
        assertEquals(listOf("reference_missing", "verify", "incompatible", "pack_mismatch"), cause(failureOf { runBlocking { other.fetch() } }))
    }

    /** 43.4.1 and 43.4.2 (amended 2026-12-05, contract 7040f8e): while the config names a new build's pack (other tokens,
     *  section 44), the stored pack with this model's tokens is the one in force: isDownloaded, a fetch() that asks
     *  nothing, its records. With none stored: not downloaded, and fetch() is `pack_mismatch` (verify, incompatible). */
    @Test
    fun aNewBuildsNamedPackLeavesThisModelsStoredPackInForce() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val root = File(temp(), "reference")
        packs(root, Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))).fetch(specOf(gz, plain))
        val newBuilds = specOf(gz, plain, tokens = "22".repeat(32), sha = "33".repeat(32))
        val none = Hosts(emptyMap())
        val r = reference(root, none, newBuilds)
        assertTrue("the pack in force is stored", r.isDownloaded)
        r.fetch()
        assertEquals("fetch() asks nothing", 0, none.asked.size)
        assertEquals(listOf("taamanna_ikhtilas", "nakhluqkum_naqis"), r.names())
        r.close()
        val bare = reference(File(temp(), "reference"), none, newBuilds)
        assertFalse(bare.isDownloaded)
        assertEquals(listOf("reference_missing", "verify", "incompatible", "pack_mismatch"), cause(failureOf { runBlocking { bare.fetch() } }))
        assertEquals(0, none.asked.size)
    }

    /** 43.4.1 (amended 2026-12-05, contract 7040f8e): isDownloaded and fetch() agree. A build whose own reference file is
     *  not on the device, the config naming no pack, and a stored pack with the model's tokens: on the device, fetch()
     *  asks for nothing, and units() reads that pack (43.4.3). */
    @Test
    fun isDownloadedAndFetchAgreeWhenTheConfigNamesNoPack() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val root = File(temp(), "reference")
        packs(root, Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))).fetch(specOf(gz, plain))
        val own = ModelManifest.FileEntry("expected_tj3.zfx.qle", 100, "00".repeat(32), listOf("*"), "*", "*", "reference",
            ModelManifest.Need.OPTIONAL, ModelManifest.Encoding.QLE1)
        val none = Hosts(emptyMap())
        // no store: a download of the build's own file would be reference_missing
        val r = TajweedReference(listOf(own), temp(), null, TOKENS, installed = { false },
            table = { throw AssertionError("the Core's table is not on the device") }, packs = packs(root, none), named = { null })
        assertTrue(r.isDownloaded)
        r.fetch()
        assertEquals(0, none.asked.size)
        val expected = ArrayList<Int>()
        r.words(1, 2).forEachIndexed { i, w -> if (i > 0) expected += 1; expected += w.units.toList() }
        assertEquals(expected, r.units(1, 2).toList())
        r.close()
    }

    /** 43.4.2 step 6 (amended 2026-12-05, contract 7040f8e): a fetch keeps the pack of a build still on the device (the
     *  build in use while a new build is pending) and drops the rest: one whose tokens no build here has, an older one
     *  with the fetched pack's tokens (the builds with them read the new one), and one that is not a table. The builds'
     *  tokens come from their manifests. */
    @Test
    fun theFetchKeepsThePackOfABuildStillOnTheDevice() {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val storage = temp()
        val models = File(storage, "models")
        // the build in use, with the manifest of two_context_build: its tokens are not the fetched pack's
        val inUse = File(models, "m/b1").apply { mkdirs() }
        File(inUse, "manifest.json").writeBytes(javaClass.getResourceAsStream("/two_context_build/manifest.json")!!.use { it.readBytes() })
        val inUseTokens = ModelManifest.read(inUse).tokensSha256.lowercase()
        assertTrue(inUseTokens != spec.tokensSha256)
        assertEquals(setOf(inUseTokens), ReferencePacks.tokensOfBuilds(models))
        fun stored(name: String, tokens: String?) = File(storage, "reference/hafs/$name/expected_tj3.zfx").apply {
            parentFile.mkdirs()
            val b = plain.copyOf()
            if (tokens == null) b.fill(0, 0, 8) else for (i in 0 until 32) b[72 + i] = tokens.substring(2 * i, 2 * i + 2).toInt(16).toByte()
            writeBytes(b)
        }
        stored("aa".repeat(32), inUseTokens)
        stored("bb".repeat(32), "44".repeat(32))
        stored("cc".repeat(32), TOKENS)
        stored("dd".repeat(32), null)
        val hosts = Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(gz) }))
        ReferencePacks(File(storage, "reference"), hosts, onDevice = { ReferencePacks.tokensOfBuilds(models) }) { listOf("https://cdn.quranlab.ai") }.fetch(spec)
        assertEquals(setOf(spec.sha256, "aa".repeat(32)), File(storage, "reference/hafs").listFiles { f -> f.isDirectory }!!.map { it.name }.toSet())
        assertEquals("the build in use's pack is still in force for its tokens", File(storage, "reference/hafs/${"aa".repeat(32)}/expected_tj3.zfx"),
            packs(File(storage, "reference"), Hosts(emptyMap())).storedFor(inUseTokens))
    }

    /** Every reference call is where a failure reaches the app: it leaves as a TajweedError (never
     *  another throwable) and is counted as an error report (24.1), the pack's cause with it (a hash on download is the
     *  security signal of 24.9). */
    @Test
    fun referenceFailuresReachTheAppAsTajweedErrorsAndAreReported() = runBlocking {
        val plain = res("table.zfx")
        val gz = gzip(plain)
        val spec = specOf(gz, plain)
        val broken = ReferencePacks(File(temp(), "reference"), Hosts(emptyMap())) { throw IllegalStateException("no hosts list") }
        val r = TajweedReference(emptyList(), temp(), null, TOKENS, packs = broken, named = { spec })
        val e = try { r.fetch(); null } catch (x: Throwable) { x }
        assertTrue("a TajweedError: $e", e is TajweedError)
        assertTrue("reported", (e as TajweedError).reachedApp.get())
        val bad = gzip(plain + byteArrayOf(1))
        val hashed = TajweedReference(emptyList(), temp(), null, TOKENS,
            packs = packs(File(temp(), "reference"), Hosts(mapOf("https://cdn.quranlab.ai" to { _, _ -> ok(bad) }))), named = { spec })
        val e2 = try { hashed.fetch(); null } catch (x: TajweedError) { x }
        assertTrue("the pack's hash failure is reported with its cause", e2 != null && e2.reachedApp.get() && e2.errorCause?.reason == "hash")
        for (call in listOf<() -> Unit>({ r.words(1, 1) }, { r.crossAyah(1, 1) }, { r.names() }, { r.units(1, 1) })) {
            val x = failureOf(call)
            assertTrue("reported: ${x.code}", x.reachedApp.get())
        }
    }

    private companion object {
        const val PACK = "4e17b776b3b88b4d6d45f39ebf49654aa9593501ce7053b18152e57f1271cdc6"
        const val TOKENS = "66fe6eb81b15506270f9e3c6efb0724cda757cd54326f26ca4bcd6be4f3b2aa4"
    }
}
