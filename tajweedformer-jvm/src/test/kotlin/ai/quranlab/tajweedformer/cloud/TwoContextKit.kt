package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.ClientPlatform
import ai.quranlab.tajweedformer.ModelManifest
import ai.quranlab.tajweedformer.NetworkPolicy
import ai.quranlab.tajweedformer.ProtectedKit
import ai.quranlab.tajweedformer.ProtectedKit.b64u
import ai.quranlab.tajweedformer.ProtectedKit.hex
import ai.quranlab.tajweedformer.ProtectedKit.sha256
import ai.quranlab.tajweedformer.ProtectedKit.unb64u
import ai.quranlab.tajweedformer.RetryPlan
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedClientOptions
import ai.quranlab.tajweedformer.core.DispatchLibrary
import java.io.File
import java.nio.file.Files

/**
 * A fresh install's Client on the desktop JVM with the REAL Core (as ClientModelOpenTest), serving the two-context
 * test build (`two_context_build/`, scripts/testdata/make_two_context_build.py: the contract's synthetic build with a
 * second context, c24_l256, and a self-test set) at the folder the lease names, on the model host of a test build's
 * endpoints. The connection the platform reports is the test's ([network]). Every request of the build is recorded
 * by [served]; the API's by [stub].
 */
internal class TwoContextKit : AutoCloseable {
    val stub = StubQlab()
    private val dirs = ArrayList<File>()
    val served: ServedModel
    val manifest: ModelManifest

    /** The lease's flags (18.4.6): bit 3 (8) allows accelerator programs. */
    @Volatile var leaseFlags = 0

    /**
     * What the platform says the network is. SDK 4.0.2 asks the platform nothing else: 4.0.1's `isUnmetered()` and
     * `saveData()` are gone from [NetworkPolicy], so with the system's data saver on the platform's only answer is
     * `metered` (Android's report then, [ai.quranlab.tajweedformer.android.AndroidNetwork]).
     */
    @Volatile var connection = "unmetered"

    /** How often the SDK asked the platform for the connection. */
    val connectionAsked = java.util.concurrent.atomic.AtomicInteger()

    /** The SDK's network-back callbacks (40.2 item 4) of the clients made here. */
    private val watchers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Called at every ask of the connection, on the asking thread (a test holds one there). */
    @Volatile var atConnection: (() -> Unit)? = null

    val network = object : NetworkPolicy {
        override fun connection(): String {
            connectionAsked.incrementAndGet()
            atConnection?.invoke()
            return connection
        }

        override fun watch(onUsable: () -> Unit): () -> Unit {
            watchers += onUsable
            return { watchers -= onUsable }
        }
    }

    /** The platform's network turns usable again (ConnectivityManager's callback on Android). */
    fun networkBack() = watchers.forEach { it() }

    /** SDK 4.0.5: the `att` of the install certificates the attest gives (`none`, `play`, `keyattest`). */
    @Volatile var attestAtt = "none"

    /** The install's attest (`POST /v1/attest` with install keys) gets no answer while this is set (a network moment). */
    @Volatile var attestOffline = false

    /** Every attest with install keys the clients sent, answered or not (its body), in order. */
    private val attests = java.util.concurrent.CopyOnWriteArrayList<Map<String, Any?>>()

    /** The bodies of every attest with install keys the clients sent, answered or not, in order. */
    fun attestBodies(): List<Map<String, Any?>> = attests.toList()

    /** The `install_key` of every attest with install keys, in order. */
    fun attestKeys(): List<String> = attests.mapNotNull { it["install_key"] as? String }

    /** The lease's `iat` and `exp` in place of the kit's own times (unix seconds); null: the kit's. */
    @Volatile var leaseTimes: (() -> Pair<Long, Long>)? = null

    /** Play Integrity fails with this code (`NETWORK_ERROR`, ...) while it is set; null: the stand-in's Play answers. */
    @Volatile var playFails: String? = null

    /** A server without 40.7 item 2: `unattested` on a lease request is `400 invalid_body`. */
    @Volatile var unattestedRefused = false

    init {
        val src = File(javaClass.getResource("/two_context_build/manifest.json")!!.toURI()).parentFile
        // a copy of its own: a test may make the server lose a file
        val dir = temp()
        src.copyRecursively(dir)
        served = ServedModel.ofFolder(dir)
        manifest = ModelManifest.parse(File(dir, ModelManifest.FILE_NAME).readBytes())
        stub.inference = null
        stub.recommended = mapOf("model" to ServedModel.REPO, "model_id" to "v4.0", "folder" to ServedModel.FOLDER, "revision" to served.build,
            "version" to manifest.version, "key_id" to manifest.encryption!!.keyId, "source" to "cdn")
        stub.overrides["/v1/attest/challenge"] = { n, _ ->
            StubQlab.Reply.json(200, mapOf("challenge" to "c1.${now() + 300}.${"A".repeat(21)}${'A' + (n % 26)}.${"B".repeat(22)}", "expires_in" to 300))
        }
        stub.overrides["/v1/attest"] = { _, q ->
            val b = q.json
            if (b == null || !b.containsKey("install_key")) null else {
                val ik = unb64u(b["install_key"] as String)
                val sk = unb64u(b["install_sign_key"] as String)
                // the stand-in judges the evidence: Play's token or a chain makes [attestAtt], nothing makes `att none`
                val att = if (b.containsKey("integrity_token") || b.containsKey("key_attestation")) attestAtt else "none"
                // the token and the certificate name the key that asked (18.4.3; contract 50.2 item 5)
                val keyId = stub.keyIdOf(q)
                StubQlab.Reply.json(200, mapOf("token" to stub.token(att != "none", keyId), "expires_in" to 86_400, "attested" to (att != "none"),
                    "install_cert" to ProtectedKit.cert("android:${stub.appId}", "android", keyId, hex(sha256(ik)), hex(sha256(sk)), att = att,
                        hw = 0, iat = now(), exp = now() + 30L * 86_400, recheck = 0)))
            }
        }
        // the install's attest without an answer while [attestOffline]
        val before = stub.offlineFor
        stub.offlineFor = { r ->
            val install = r.method == "POST" && r.url.endsWith("/v1/attest") && r.body?.let { String(it).contains("\"install_key\"") } == true
            @Suppress("UNCHECKED_CAST")
            if (install) attests += ai.quranlab.tajweedformer.Json.parse(String(r.body!!)) as Map<String, Any?>
            (attestOffline && install) || before?.invoke(r) == true
        }
        stub.overrides["/v1/model-key"] = { n, q ->
            // 40.7 item 2: `unattested` only with an `att none` certificate (and not at all on a server without it)
            val un = q.json?.get("unattested")
            val att = (q.json?.get("install_cert") as? String)?.let { ai.quranlab.tajweedformer.core.InstallCert.parse(it)?.att }
            if (un != null && (unattestedRefused || att != "none" || un !in setOf("unsupported", "extension", "no_team", "apple_unavailable", "play_unavailable"))) {
                StubQlab.Reply.json(400, mapOf("error" to "invalid_body", "message" to "json.unattested"))
            } else leaseReply?.invoke(n) ?: leaseFor?.invoke(q.json?.get("build") as? String ?: "") ?: leaseAnswer(q)
        }
    }

    /** For the n-th lease request (from 1): an answer in place of the lease (a 503 `lease_unavailable`); null: the lease. */
    @Volatile var leaseReply: ((Int) -> StubQlab.Reply?)? = null

    /** For a lease request of a build: an answer in place of the lease; null: the lease (it may wait first, a slow answer). */
    @Volatile var leaseFor: ((build: String) -> StubQlab.Reply?)? = null

    /** Seconds from a lease's `iat` to its `refresh_after` (0: due at once). */
    @Volatile var refreshAfterS = 43_200L

    /** Seconds from a lease's `iat` to its `exp`: a lease that lapses soon (38.5). */
    @Volatile var leaseLifeS = 86_400L

    /** How long before the answer the lease's `iat` is (s). */
    @Volatile var leaseIatAgoS = 60L

    /** The boot clock the Core of the clients made here reads (ms; null: the system's). A test moves it back: a reboot. */
    @Volatile var bootMs: (() -> Long)? = null

    /** The platform's lifecycle hook of the clients made here (Android: the activity lifecycle); null: none. */
    @Volatile var lifecycle: ((ai.quranlab.tajweedformer.TajweedClient) -> (() -> Unit))? = null

    private fun leaseAnswer(q: StubQlab.Seen): StubQlab.Reply {
        run {
            val b = q.json!!
            val ik = unb64u(b["install_key"] as String)
            val times = leaseTimes?.invoke()
            val iat = times?.first ?: (now() - leaseIatAgoS)
            val exp = times?.second ?: (iat + leaseLifeS)
            val lease = ProtectedKit.lease(ProtectedKit.LeaseFields(flags = leaseFlags, iat = iat, exp = exp, refreshAfter = iat + refreshAfterS,
                keyId = hex(manifest.encryption!!.keyId), build = hex(b["build"] as String), installHash = sha256(ik),
                model = b["model"] as String, version = b["version"] as String), ik)
            return StubQlab.Reply.json(200, linkedMapOf("v" to 1, "lease" to b64u(lease), "iat" to iat, "exp" to exp, "refresh_after" to iat + refreshAfterS,
                "base" to baseOf(b["build"] as String), "install_cert" to b["install_cert"]))
        }
    }

    private val api = HostNames.API[0]
    private val cdn = HostNames.MODELS[0]
    /** SDK 4.1.0: the lease answers name the build's folder as the server does, under `/models` (18.4.1 item
     *  4: the folder an update downloads from before its lease); off, under the host's root as the other tests have it. */
    @Volatile var modelsPath = false

    /** The folder a lease of [build] names (the served build, or one of [ServedModel.others]). */
    private fun baseOf(build: String) = "https://$cdn${if (modelsPath) "/models" else ""}/${ServedModel.REPO}/$build/${ServedModel.FOLDER}/"

    fun temp(): File = Files.createTempDirectory("tj-twoctx-").toFile().also { dirs += it }

    private fun now() = System.currentTimeMillis() / 1000

    /** One install's storage (a new process of the same install: [client] again on it). */
    val storage: File = temp()

    /**
     * A Client of this install. [soc] and a dispatch library for it: the accelerator gate fetches the build's program
     * for that SoC (the test build has one for tensor_g4); [downloads]: the platform's background job; [autoLaunch]: the
     * Client's own start (the launch, and the resume of an owed download, 38.5), which the tests otherwise drive.
     */
    fun client(engine: ai.quranlab.tajweedformer.TajweedEngineFactory = CountingEngines(), soc: String? = null,
               downloads: BackgroundDownloads? = null, appVersion: String = "3.1", appBuild: String? = null,
               autoLaunch: Boolean = false, apiHosts: List<String> = listOf(api), key: String = stub.key): TajweedClient {
        // [apiHosts]: the `api` role's hosts (28.1's names), every one answered by the stand-in
        val ep = Endpoints.mapped(apiHosts, listOf(cdn), apiHosts.associateWith { stub.base } + mapOf(cdn to served.url))
        val play = IntegrityProvider { h, n -> playFails?.let { throw IntegrityFailure(it) } ?: stub.play(h, n) }
        val platform = ClientPlatform(cloud = stub.environment(storage, integrity = play, appVersion = appVersion, appBuild = appBuild), apiUrl = stub.base, endpoints = ep,
            trustedKeys = listOf(stub.publicKey, ProtectedKit.signerPublic), engine = engine, modelRetry = RetryPlan.NONE,
            network = network, soc = soc, downloads = downloads,
            dispatch = { s -> DispatchLibrary.Resolution(DispatchLibrary.Folder(temp(), "libedgetpu_litert.so", "lib:test:$s", false), null) },
            coreClock = bootMs?.let { b -> ({ System.currentTimeMillis() }) to { b() } }, lifecycle = lifecycle)
        return TajweedClient(key, TajweedClientOptions(), platform, autoLaunch = autoLaunch)
    }

    /**
     * A newer build of the model (the config's next build, an update): the same files under a manifest of another
     * revision, signed with the contract's test signer, served beside the first. Returns its build id.
     */
    fun newerBuild(edit: (MutableMap<String, Any?>, File) -> Unit = { _, _ -> }): String {
        val dir = temp()
        served.root.copyRecursively(dir, overwrite = true)
        val f = File(dir, ModelManifest.FILE_NAME)
        @Suppress("UNCHECKED_CAST")
        val m = LinkedHashMap(ai.quranlab.tajweedformer.Json.parse(f.readText()) as Map<String, Any?>)
        m["revision"] = "v4.1-two-contexts-402-newer"
        edit(m, dir)
        val text = ModelManifest.parse(ai.quranlab.tajweedformer.Json.write(m).toByteArray()).signedMessage
        m["signature"] = java.util.Base64.getEncoder().encodeToString(ProtectedKit.Ed.sign(ProtectedKit.signerSeed, text))
        f.writeText(ai.quranlab.tajweedformer.Json.write(m))
        val build = sha256(f.readBytes()).joinToString("") { "%02x".format(it) }.take(40)
        served.others = served.others + (build to dir)
        return build
    }

    /** The config names [build] (the served one, or one of [newerBuild]). */
    fun offer(build: String) {
        stub.recommended = stub.recommended!! + mapOf("revision" to build)
        // the offer comes in a later session: the config the device holds is older than 300 s, so the next process asks
        // again (28.11 item 5: within 300 s of the last config a new process asks none)
        staleConfig()
    }

    /** [key]'s config on the device was answered more than 300 s ago (its own fresh stamp, contract 50.2 item 2). */
    fun staleConfig(key: String = stub.key) {
        File(ai.quranlab.tajweedformer.KeyBuilds.dir(storage, ai.quranlab.tajweedformer.KeyBuilds.tagOf(key)), "config.at").takeIf { it.isFile }
            ?.writeText((System.currentTimeMillis() - 301_000L).toString())
    }

    /** The paths of the build asked for, in order. */
    fun paths(): List<String> = served.paths()

    /** The CDN paths of [context]'s own files (its graph, graph data and frames). */
    fun contextFiles(context: String): List<String> = manifest.files.filter { it.context == context && it.role in setOf("graph", "graph-data", "frames") }
        .map { it.path }.sorted()

    /** The CDN path of the build's reference data. */
    val reference: String get() = manifest.files.single { it.role == "reference" }.path

    /** The CDN path of the NPU program of tensor_g4. */
    val program: String get() = manifest.files.single { it.role == "npu-model" }.path

    override fun close() {
        served.close()
        stub.close()
        dirs.forEach { it.deleteRecursively() }
    }
}
