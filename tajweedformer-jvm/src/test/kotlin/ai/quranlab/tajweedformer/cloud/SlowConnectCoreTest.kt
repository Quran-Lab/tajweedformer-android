package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.ClientPlatform
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.ModelManifest
import ai.quranlab.tajweedformer.ProtectedKit
import ai.quranlab.tajweedformer.ProtectedKit.b64u
import ai.quranlab.tajweedformer.ProtectedKit.hex
import ai.quranlab.tajweedformer.ProtectedKit.sha256
import ai.quranlab.tajweedformer.ProtectedKit.unb64u
import ai.quranlab.tajweedformer.RetryPlan
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedClientOptions
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.core.CoreLibrary
import ai.quranlab.tajweedformer.sharing.FileContributorKeyStore
import ai.quranlab.tajweedformer.sharing.PlainSecretBox
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Contract 28.12 (SDK 4.0.5) on a whole first launch with the REAL Core (the host build, as ClientModelOpenTest): a
 * fresh install's `TajweedClient.model()` (the config, the token with its challenge and attest, the attest with the
 * install keys, the challenge and the lease, the manifest and every container of the CPU set) through the SDK's own
 * transports, against two `api` hosts and two `models` hosts behind TLS fronts: the first host of each role takes 6 s
 * to connect (its handshake held), the second never answers. 4.0.5's 5 s bound, one host at a time, fails the launch
 * with `needs_connection`; 28.12 opens the model.
 */
class SlowConnectCoreTest : ai.quranlab.tajweedformer.OpenChecked() {
    private val stub = StubQlab()
    private val dirs = ArrayList<File>()
    private val fronts = ArrayList<SlowFront>()
    private val served = ArrayList<ServedModel>()
    private val clients = ArrayList<TajweedClient>()
    private var factoryBefore: SSLSocketFactory? = null

    @Before
    fun need() {
        assumeTrue("the host Core is not built (scripts/build_host_core.sh): ${CoreLibrary.loadError}", CoreLibrary.available)
        factoryBefore = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(SlowTls.client.socketFactory)
    }

    @After
    fun down() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        factoryBefore?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
        fronts.forEach { it.close() }
        served.forEach { it.close() }
        stub.close()
        dirs.forEach { it.deleteRecursively() }
    }

    private fun temp(): File = Files.createTempDirectory("tj-slowcore-").toFile().also { dirs += it }
    private fun now() = System.currentTimeMillis() / 1000
    private fun port(url: String) = url.substringAfterLast(':').toInt()

    @Suppress("UNCHECKED_CAST")
    private fun serve(): Pair<ServedModel, ModelManifest> {
        val v = ProtectedKit.vector("manifest_40.json")
        val dir = temp()
        val bytes = Json.write(v["manifest"]).toByteArray()
        File(dir, ModelManifest.FILE_NAME).writeBytes(bytes)
        for ((p, h) in v["containers_hex"] as Map<String, String>) File(dir, p).also { it.parentFile.mkdirs() }.writeBytes(hex(h))
        return ServedModel.ofFolder(dir).also { served += it } to ModelManifest.parse(bytes)
    }

    /** A fresh install's Client whose first hosts take [connectMs] to connect and whose second hosts never answer;
     *  [legacy]: 4.0.5's transports (5 s to connect, one host at a time). */
    private fun client(connectMs: Long, legacy: Boolean): Pair<TajweedClient, ServedModel> {
        val (s, m) = serve()
        val api = HostNames.API.take(2)
        val cdn = HostNames.MODELS.take(2)
        val base = "https://${cdn[0]}/${ServedModel.REPO}/${s.build}/${ServedModel.FOLDER}/"
        stub.recommended = mapOf("model" to ServedModel.REPO, "model_id" to "v4.0", "folder" to ServedModel.FOLDER, "revision" to s.build,
            "version" to m.version, "key_id" to m.encryption!!.keyId, "source" to "cdn")
        val keyId = QuranLabKey.parse(stub.key)!!.keyId
        stub.overrides["/v1/attest/challenge"] = { n, _ ->
            StubQlab.Reply.json(200, mapOf("challenge" to "c1.${now() + 300}.${"A".repeat(21)}${'A' + (n % 26)}.${"B".repeat(22)}", "expires_in" to 300))
        }
        stub.overrides["/v1/attest"] = { _, q ->
            val b = q.json
            if (b == null || !b.containsKey("install_key")) null else {
                val ik = unb64u(b["install_key"] as String)
                val sk = unb64u(b["install_sign_key"] as String)
                StubQlab.Reply.json(200, mapOf("token" to stub.token(false), "expires_in" to 86_400, "attested" to false,
                    "install_cert" to ProtectedKit.cert("android:${stub.appId}", "android", keyId, hex(sha256(ik)), hex(sha256(sk)), att = "none",
                        hw = 0, iat = now(), exp = now() + 30L * 86_400, recheck = 0)))
            }
        }
        stub.overrides["/v1/model-key"] = { _, q ->
            val b = q.json!!
            val ik = unb64u(b["install_key"] as String)
            val iat = now() - 60
            val exp = iat + 86_400
            val lease = ProtectedKit.lease(ProtectedKit.LeaseFields(flags = 0, iat = iat, exp = exp, refreshAfter = iat + 43_200,
                keyId = hex(m.encryption!!.keyId), build = hex(b["build"] as String), installHash = sha256(ik),
                model = b["model"] as String, version = b["version"] as String), ik)
            StubQlab.Reply.json(200, linkedMapOf("v" to 1, "lease" to b64u(lease), "iat" to iat, "exp" to exp, "refresh_after" to iat + 43_200,
                "base" to base, "install_cert" to b["install_cert"]))
        }
        fun front(port: Int, ms: Long) = SlowFront(port, ms).also { fronts += it }
        val ep = Endpoints.mapped(api, cdn, mapOf(api[0] to front(port(stub.base), connectMs).origin, api[1] to front(0, -1).origin,
            cdn[0] to front(port(s.url), connectMs).origin, cdn[1] to front(0, -1).origin))
        val http: HttpTransport = if (legacy) UrlConnectionTransport(UrlConnectionTransport.CONNECT_TIMEOUT_MS, 60_000, hedged = false) else UrlConnectionTransport()
        val modelHttp = if (legacy) ai.quranlab.tajweedformer.UrlConnectionTransport(UrlConnectionTransport.CONNECT_TIMEOUT_MS, hedged = false)
            else ai.quranlab.tajweedformer.UrlConnectionTransport()
        val dir = temp()
        val env = CloudEnvironment(dir, AppIdentity(stub.appId, "3.1", "Recite"), DeviceProfile("Pixel8", "tensor_g3", 15, "15", "8_16"),
            FileContributorKeyStore(File(dir, "keys")), PlainSecretBox, IntegrityProvider { h, n -> stub.play(h, n) }, CloudScheduler.Manual,
            http, stub.clock)
        val platform = ClientPlatform(cloud = env, apiUrl = stub.base, endpoints = ep, trustedKeys = listOf(stub.publicKey, ProtectedKit.signerPublic),
            engine = CountingEngines(), modelHttp = modelHttp, modelRetry = RetryPlan(longArrayOf(10, 10, 10, 10, 10)))
        return TajweedClient(stub.key, TajweedClientOptions(), platform, autoLaunch = false).also { clients += it } to s
    }

    @Test
    fun aFirstLaunchWhoseFirstHostsTake6sToConnect() = runBlocking {
        // 4.0.5: every host cut at 5 s, the launch needs a connection
        val (old, _) = client(6_000, legacy = true)
        val t0 = System.nanoTime()
        val code = try { old.model(); "opened" } catch (e: TajweedError) { e.code }
        val oldMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals("4.0.5's bound", "needs_connection", code)
        // one Client per process: the 4.0.5 one goes before the next install's
        old.close()
        clients.remove(old)
        // 28.12: the model opens, every request answered by the first host of its role
        val (c, s) = client(6_000, legacy = false)
        val t1 = System.nanoTime()
        val m = c.model()
        val ms = (System.nanoTime() - t1) / 1_000_000
        println("first launch with the Core, 6 s connects: 4.0.5 failed ($code) after $oldMs ms, 28.12 opened the model in $ms ms")
        assertEquals(s.build, m.build)
        assertEquals("one lease", 1, stub.seen("/v1/model-key").size)
        val paths = s.paths()
        assertTrue("the manifest: $paths", ModelManifest.FILE_NAME in paths)
        assertTrue("the weights' container: $paths", "layers.zfw.qle" in paths)
        // the second hosts never got a byte (their handshakes are never answered)
        assertTrue(fronts.filterIndexed { i, _ -> i % 2 == 1 }.all { it.forwarded.get() == 0L })
    }
}
