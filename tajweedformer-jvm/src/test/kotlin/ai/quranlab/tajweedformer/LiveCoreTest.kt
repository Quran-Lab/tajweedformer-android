package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.ProtectedKit.b64u
import ai.quranlab.tajweedformer.ProtectedKit.hex
import ai.quranlab.tajweedformer.ProtectedKit.sha256
import ai.quranlab.tajweedformer.ProtectedKit.unb64u
import ai.quranlab.tajweedformer.cloud.AppIdentity
import ai.quranlab.tajweedformer.cloud.HttpRequest
import ai.quranlab.tajweedformer.cloud.HttpResponse
import ai.quranlab.tajweedformer.cloud.QuranLabApi
import ai.quranlab.tajweedformer.cloud.QuranLabKey
import ai.quranlab.tajweedformer.core.CoreLibrary
import ai.quranlab.tajweedformer.core.CoreTajweedEngine
import ai.quranlab.tajweedformer.core.FileStateVault
import ai.quranlab.tajweedformer.core.Golden
import ai.quranlab.tajweedformer.core.LeaseClient
import ai.quranlab.tajweedformer.core.LiveDecide
import ai.quranlab.tajweedformer.core.LiveJudge
import ai.quranlab.tajweedformer.core.ProtectedBuild
import ai.quranlab.tajweedformer.core.SoftwareIdentity
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Contract 30.3 and 30.4 on the REAL model through the host Core (scripts/build_host_core.sh) and its protected test
 * build (TJ_CORE_TEST_BUILD), with a recitation (TJ_CORE_CLIP: 16 kHz float32, 50 s or more; skipped without it):
 *
 * - a replay that is not exact lines up through the Core's resampler. The take is pushed at 16 kHz and at 48 kHz (a
 *   phone's microphone); a fresh stream is then fed from the replay plan's first sample (the decide's 16 kHz sample,
 *   x 3 at 48 kHz), and its chunk i is compared with the take's chunk `first + i` from 33 chunks after its first
 *   (STEADY_CHUNKS): the log-probability distance of the aligned pairs is far below that of pairs a chunk apart, and a
 *   window of the first three is within the golden rule (a commit is possible).
 */
class LiveCoreTest : OpenChecked() {
    private val dirs = ArrayList<File>()
    private fun temp(): File = Files.createTempDirectory("tj-livecore-").toFile().also { dirs += it }

    @After
    fun cleanUp() = dirs.forEach { it.deleteRecursively() }

    private val tb: File? = (System.getProperty("TJ_CORE_TEST_BUILD") ?: System.getenv("TJ_CORE_TEST_BUILD"))?.let(::File)
        ?.takeIf { File(it, "cdn/sdk/v4.0/manifest.json").isFile }
    private val keyId = "apps-one"
    private val key = QuranLabKey.parse("qlk_v1_${keyId}_" + "a".repeat(22))!!
    private val app = AppIdentity("org.example.recite", "1.0")

    private fun clip(): FloatArray? {
        val f = (System.getProperty("TJ_CORE_CLIP") ?: System.getenv("TJ_CORE_CLIP"))?.let(::File)?.takeIf { it.isFile } ?: return null
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(b.remaining()).also { b.get(it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun api(manifest: ModelManifest): QuranLabApi = QuranLabApi("http://stub", transport(manifest))

    @Suppress("UNCHECKED_CAST")
    private fun transport(manifest: ModelManifest): (HttpRequest) -> HttpResponse = { r: HttpRequest ->
        val path = r.url.substringAfter("http://stub").substringBefore('?')
        val b = r.body?.let { Json.parse(String(it)) as Map<String, Any?> }
        fun reply(status: Int, o: Any?) = HttpResponse(status, mapOf("content-type" to "application/json"), Json.write(o).toByteArray())
        val now = System.currentTimeMillis() / 1000
        when (path) {
            "/v1/attest/challenge" -> reply(200, mapOf("challenge" to "c1.${now + 300}.${"A".repeat(22)}.${"B".repeat(22)}", "expires_in" to 300))
            "/v1/attest" -> {
                val ik = unb64u(b!!["install_key"] as String)
                reply(200, mapOf("token" to "qlt_v1.e30.s", "expires_in" to 86_400, "attested" to false,
                    "install_cert" to ProtectedKit.cert("android:${app.bundleId}", "android", keyId, hex(sha256(ik)),
                        hex(sha256(unb64u(b["install_sign_key"] as String))), att = "none", hw = 0, iat = now, exp = now + 86_400, recheck = 0)))
            }
            "/v1/model-key" -> {
                val ik = unb64u(b!!["install_key"] as String)
                val kid = hex(manifest.encryption!!.keyId)
                val bytes = ProtectedKit.lease(ProtectedKit.LeaseFields(flags = 0, iat = now - 60, exp = now + 86_340, refreshAfter = now + 43_140,
                    keyId = kid, build = hex(b["build"] as String), installHash = sha256(ik), model = b["model"] as String, version = b["version"] as String),
                    ik, buildKey = ProtectedKit.buildKeyFor(kid, b["model"] as String, b["version"] as String))
                reply(200, linkedMapOf("v" to 1, "lease" to b64u(bytes), "iat" to now - 60, "exp" to now + 86_340, "refresh_after" to now + 43_140,
                    "base" to "https://cdn.quranlab.ai/models/x/y/${b["build"]}/sdk/v4.0/", "install_cert" to b["install_cert"]))
            }
            else -> reply(404, mapOf("error" to "not_found"))
        }
    }

    /** The test build placed and installed, its lease in force: [body] with it. */
    private fun withBuild(body: (ProtectedBuild) -> Unit) {
        val dir = temp()
        val buildDir = File(dir, "models/v4.0/build")
        buildDir.mkdirs()
        val src = File(tb!!, "cdn/sdk/v4.0")
        val bytes = File(src, "manifest.json").readBytes()
        val m = ModelManifest.parse(bytes)
        File(buildDir, "manifest.json").writeBytes(bytes)
        for (e in m.files) {
            val from = File(src, e.path)
            if (!from.isFile) continue
            val to = if (e.encoding == ModelManifest.Encoding.QLE1) File(buildDir, "cdn/${e.localPath}") else File(buildDir, e.path)
            to.parentFile.mkdirs()
            from.copyTo(to, overwrite = true)
        }
        val l = LeaseClient(File(dir, "core"), SoftwareIdentity(File(dir, "core/keys")), FileStateVault(File(dir, "core/vault")),
            api(m), key, app, token = { "qlt_v1.e30.s" }, invalidateToken = {}, adoptToken = {}, integrity = null,
            projectNumber = { null }, removeModels = { true })
        try {
            val pb = ProtectedBuild(buildDir, m, bytes, l)
            pb.install(m.files, { e -> File(pb.cdnDir, e.localPath).isFile }, { e -> File(pb.cdnDir, e.localPath) })
            body(pb)
        } finally {
            l.close()
        }
    }

    /** [x] from [from] to [to] through a new CPU stream, 20 ms a push: its chunks. */
    private fun run(engine: CoreTajweedEngine, x: FloatArray, from: Int, to: Int, rate: Int): List<HeadValues> {
        val s = engine.createStream(HeadId.entries.toSet())
        try {
            val out = ArrayList<HeadValues>()
            var at = from
            val piece = rate / 50
            while (at < to) {
                val k = minOf(piece, to - at)
                out += s.pushAudio(x, at, k)
                at += k
            }
            return out
        } finally {
            s.close()
        }
    }

    private fun lpDistance(a: HeadValues, b: HeadValues): Double {
        val x = a[HeadId.LOG_PROBS]!!
        val y = b[HeadId.LOG_PROBS]!!
        var s = 0.0
        for (i in x.indices) s += Math.abs(x[i] - y[i]).toDouble()
        return s / x.size
    }

    @Test
    fun aReplayThatIsNotExactLinesUpThroughTheResampler() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        assumeTrue("TJ_CORE_TEST_BUILD names no test build", tb != null)
        val clip16 = clip()
        assumeTrue("TJ_CORE_CLIP names no recitation of 50 s or more", clip16 != null && clip16.size >= 50 * 16_000)
        val ctx = "c16_l64"
        val w = LiveDecide.shadowChunks(ctx)
        withBuild { pb ->
            for (rate in listOf(16_000, 48_000)) {
                // one engine thread: a shared test machine's pool would spin under load
                val engine = CoreTajweedEngine(pb, ctx, threads = 1, sampleRate = rate)
                try {
                    val x = Golden.resample(clip16!!.copyOf(50 * 16_000), 16_000, rate)
                    val n16 = 45L * 16_000
                    val take = run(engine, x, 0, (45L * rate).toInt(), rate)
                    val plan = LiveDecide.replayPlan(ctx, n16)
                    assertTrue("a replay that is not exact", !plan.exact)
                    val from = (plan.fromSample * rate / 16_000).toInt()
                    val replay = run(engine, x, from, (45L * rate).toInt(), rate)
                    val f = plan.firstChunk
                    val steady = 33
                    val n = minOf(replay.size, take.size - f - 1)
                    var aligned = 0.0
                    var shifted = 0.0
                    for (i in steady until n) {
                        aligned += lpDistance(replay[i], take[f + i])
                        shifted += lpDistance(replay[i], take[f + i + 1])
                    }
                    aligned /= (n - steady)
                    shifted /= (n - steady)
                    val verdicts = (0 until 3).map { j ->
                        val a = replay.subList(steady + j * w, steady + (j + 1) * w)
                        val c = take.subList(f + steady + j * w, f + steady + (j + 1) * w)
                        LiveJudge.judge(a, c, null)
                    }
                    println("$rate Hz: replay from 16 kHz sample ${plan.fromSample} (take chunk $f), ${replay.size} chunks; " +
                        "log_probs distance aligned ${"%.4f".format(aligned)}, a chunk apart ${"%.4f".format(shifted)}; " +
                        "windows ${verdicts.map { "${it.first}: ${it.second}" }}")
                    assertTrue("$rate Hz: the replay's chunks line up with the take's", aligned * 4 < shifted)
                    assertTrue("$rate Hz: one of the first three windows is within the golden rule", verdicts.any { it.first })
                } finally {
                    engine.close()
                }
            }
        }
    }
}
