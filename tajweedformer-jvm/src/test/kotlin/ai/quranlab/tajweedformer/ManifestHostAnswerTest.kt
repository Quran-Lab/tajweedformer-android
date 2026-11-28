package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.Endpoints
import ai.quranlab.tajweedformer.cloud.Failover
import ai.quranlab.tajweedformer.cloud.HostRole
import ai.quranlab.tajweedformer.cloud.ModelHostMeter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ConnectException
import java.net.URI
import java.nio.file.Files

/**
 * Contract 28.3, the erratum of 2026-11-26 (SDK 4.0.5; Apple 62addde): a build's `manifest.json` that verifies (its
 * SHA-256 starts with the build asked for, signed) but that this SDK cannot run (16.1's compatibility check alone
 * fails) is the request's answer on the host that gave it. No other host is asked, the request ends in
 * `model_incompatible`, its cause says `fallback` false unless an earlier host was unreachable, and the host counts it as
 * a file of its own (34.6), not as unreachable. A manifest that does not verify (unsigned, another build's bytes) is still
 * unreachable on its host, and the next host is asked. Red before 4.0.5: every host asked, `fallback` true.
 */
class ManifestHostAnswerTest : OpenChecked() {
    private val dirs = ArrayList<File>()

    @After
    fun cleanUp() {
        dirs.forEach { it.deleteRecursively() }
    }

    private fun temp(): File = Files.createTempDirectory("tj-mhost-").toFile().also { dirs.add(it) }

    /** What each `models` host counted (34.6). */
    private class Meter : ModelHostMeter {
        val requests = HashMap<String, Int>()
        val unreachable = HashMap<String, Int>()
        val files = HashMap<String, Int>()
        val fails = ArrayList<Pair<String, String>>()
        private fun add(m: HashMap<String, Int>, h: String) = synchronized(this) { m[h] = (m[h] ?: 0) + 1 }
        override fun request(host: String, ttfbMs: Long?) = add(requests, host)
        override fun unreachable(host: String) = add(unreachable, host)
        override fun transfer(host: String, bytes: Long, nanos: Long) {}
        override fun file(host: String) = add(files, host)
        override fun fail(host: String, cls: String) {
            synchronized(this) { fails += host to cls }
        }
    }

    /** One manifest request across [A] and [B] (P first), each host answered by [answers]: bytes, or null for no answer. */
    private class Run(val answers: Map<String, ByteArray?>, val expectBuild: String?, val verifier: ManifestVerifier = TestKit.verifier) {
        val meter = Meter()
        val reports = ArrayList<Failover>()
        val e = Endpoints(models = HostRole("models", listOf(A, B))).also { e ->
            e.meter = meter
            e.onFailover = { f -> synchronized(reports) { reports += f } }
        }
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val transport = HttpTransport { url, _ ->
            val host = URI(url).host
            asked += host
            val body = answers[host] ?: throw ConnectException("Connection refused")
            HttpResponse(200, mapOf("content-type" to "application/json", "content-length" to "${body.size}"), ByteArrayInputStream(body))
        }

        fun manifest(root: File): Throwable? = try {
            ModelStore(root, BASE, transport, null, verifier, expectBuild = expectBuild, retry = RetryPlan(longArrayOf(10)), endpoints = e)
                .manifest(refresh = true)
            null
        } catch (x: TajweedError) {
            x
        }
    }

    /** A signed manifest of a build that needs SDK 4.0.6 (this SDK is 4.0.5), [revision] making other bytes. */
    private fun later(revision: String = "v4.0-later.1"): ByteArray =
        TestKit.sign(TestKit.manifest(TestKit.v4Files(), minSdk = "4.0.6", revision = revision)).toJson().toByteArray(Charsets.UTF_8)

    private fun build(bytes: ByteArray) = TestKit.sha(bytes).take(40)

    @Test
    fun theBuildsOwnManifestThatThisSdkCannotRunIsTheFirstHostsAnswer() {
        assertFalse("this SDK is below 4.0.6", ModelManifest.versionAtLeast(SdkInfo.VERSION, "4.0.6"))
        val bytes = later()
        val run = Run(mapOf(A to bytes, B to bytes), build(bytes))
        val root = temp()
        val x = run.manifest(root)
        assertTrue("model_incompatible, not $x", x is RecognizerException.ModelIncompatible)
        val c = (x as TajweedError).cause40!!
        assertEquals(listOf("manifest", "incompatible", "models", false), listOf(c.stage, c.reason, c.hostRole, c.fallback))
        assertEquals("no other host is asked", listOf(A), run.asked.toList())
        assertEquals("the host that gave it stays P", A, run.e.models.preferred().first)
        assertNull("no host was unreachable", run.e.lastFailover)
        assertTrue("no failover report", run.reports.isEmpty())
        // 34.6: one request of A, its file (the build's manifest), not unreachable and in no class of 34.9.1
        assertEquals(mapOf(A to 1), run.meter.requests)
        assertEquals(mapOf(A to 1), run.meter.files)
        assertTrue(run.meter.unreachable.isEmpty())
        assertTrue(run.meter.fails.isEmpty())
        assertFalse("nothing is kept on the device", File(root, ModelManifest.FILE_NAME).exists())
    }

    @Test
    fun afterAnUnreachableFirstHostTheSecondHostsAnswerEndsItWithFallback() {
        val bytes = later()
        // A gives no answer (a refused connection); B gives the build's own manifest
        val run = Run(mapOf(A to null, B to bytes), build(bytes))
        val x = run.manifest(temp())
        assertTrue("model_incompatible, not $x", x is RecognizerException.ModelIncompatible)
        val c = (x as TajweedError).cause40!!
        // two hosts were asked: fallback is true (28.7), as the erratum's exception says
        assertEquals(listOf("manifest", "incompatible", "models", true), listOf(c.stage, c.reason, c.hostRole, c.fallback))
        assertEquals(listOf(A, B), run.asked.toList())
        assertEquals("the host whose answer ended it is P", B, run.e.models.preferred().first)
        val f = run.e.lastFailover!!
        assertEquals(listOf("models", A, B, "network"), listOf(f.role, f.from, f.to, f.reason))
        assertEquals("the silent failover report of the manifest", listOf(A to B), run.reports.map { it.from to it.to })
        assertEquals(mapOf(A to 1), run.meter.unreachable)
        assertEquals(mapOf(B to 1), run.meter.files)
    }

    @Test
    fun aManifestThatDoesNotVerifyIsStillUnreachableAndTheNextHostIsAsked() {
        // another build's bytes (a later build too, so only the checksum, checked first, refuses them) on A, the build
        // asked for on B: B's answer ends the request
        val asked = later()
        val other = later("v4.0-later.2")
        val wrong = Run(mapOf(A to other, B to asked), build(asked))
        val x = wrong.manifest(temp())
        assertTrue("model_incompatible from B, not $x", x is RecognizerException.ModelIncompatible)
        assertEquals(listOf(A, B), wrong.asked.toList())
        assertEquals(true, (x as TajweedError).cause40!!.fallback)
        assertEquals(mapOf(A to 1), wrong.meter.unreachable)
        assertEquals(mapOf(B to 1), wrong.meter.files)
        assertEquals("invalid_answer", wrong.e.lastFailover!!.reason)

        // unsigned (a build that needs 4.0.6 too, so only the signature, checked before the version, refuses it): every
        // host asked, and the first host's refusal is the error
        val unsigned = TestKit.manifest(TestKit.v4Files(), minSdk = "4.0.6").toJson().toByteArray(Charsets.UTF_8)
        val u = Run(mapOf(A to unsigned, B to unsigned), build(unsigned))
        val y = u.manifest(temp())
        assertTrue("signature_invalid, not $y", y is RecognizerException.SignatureInvalid)
        assertEquals(listOf(A, B), u.asked.toList())
        assertEquals(listOf("manifest", "signature", true), (y as TajweedError).cause40!!.let { listOf(it.stage, it.reason, it.fallback) })
        assertEquals(mapOf(A to 1, B to 1), u.meter.unreachable)
        assertTrue(u.meter.files.isEmpty())
        assertNull("every host was unreachable: P stays", u.e.lastFailover!!.to)
        assertEquals(A, u.e.models.preferred().first)

        // a verifier that does not require the signature never makes an unsigned manifest a host's answer
        val lax = Run(mapOf(A to unsigned, B to unsigned), build(unsigned), ManifestVerifier(TestKit.verifier.trustedKeys, requireSignature = false))
        val z = lax.manifest(temp())
        assertTrue("model_incompatible, not $z", z is RecognizerException.ModelIncompatible)
        assertEquals(listOf(A, B), lax.asked.toList())

        // without the build asked for (no checksum to hold the bytes to), it is unreachable as before
        val bytes = later()
        val any = Run(mapOf(A to bytes, B to bytes), null)
        if (any.manifest(temp()) !is RecognizerException.ModelIncompatible) fail("model_incompatible")
        assertEquals(listOf(A, B), any.asked.toList())
    }

    private companion object {
        const val A = "cdn.quranlab.ai"
        const val B = "cdn-b.tajweedformer.com"
        const val BASE = "https://cdn.quranlab.ai/models/Quran-Lab/tajweedformer-v4/4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b/sdk/v4.0/"
    }
}
