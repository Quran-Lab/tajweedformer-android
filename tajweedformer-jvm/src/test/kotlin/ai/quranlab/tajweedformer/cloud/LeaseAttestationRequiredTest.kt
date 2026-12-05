package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.ErrorCatalogue
import ai.quranlab.tajweedformer.Json
import ai.quranlab.tajweedformer.TajweedClient
import ai.quranlab.tajweedformer.TajweedError
import ai.quranlab.tajweedformer.TajweedErrorCause
import ai.quranlab.tajweedformer.core.CoreLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ERRORS_40 24.14 (SDK 4.0.5): a lease refused for attestation (`403 lease_attestation_required`, a strict app's
 * production install that is not attested, PROTECTED_MODEL 18.4.4), through the public Client with the REAL Core and
 * the two-context test build (TwoContextKit; its attest answers `att none`, `recheck 0`). The words and the cause the
 * app gets, not a stop, the 10 minutes an app's call is answered with no request, and the attest again for another
 * release of the app. Every case counts the requests the stand-in server received.
 */
class LeaseAttestationRequiredTest : ai.quranlab.tajweedformer.OpenChecked() {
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

    /** A new process of the install (the one before it closed), of the app's [appVersion] and [appBuild]. */
    private fun client(appVersion: String = "3.1", appBuild: String? = null): TajweedClient {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        return kit.client(appVersion = appVersion, appBuild = appBuild).also { clients += it }
    }

    private fun asked() = kit.stub.seen("/v1/model-key").size
    /** The install's attests (an attest body with install keys; the app token's own attest has none). */
    private fun attested() = kit.stub.seen("/v1/attest").count { it.json?.containsKey("install_key") == true }

    private fun refuseEveryLease() {
        kit.leaseReply = { _ -> StubQlab.Reply.error(403, "lease_attestation_required") }
    }

    private suspend fun refusal(call: suspend () -> Unit): TajweedError {
        try {
            call()
        } catch (e: TajweedError) {
            return e
        }
        fail("no error")
        throw AssertionError()
    }

    @Suppress("UNCHECKED_CAST")
    private val words: Map<String, Any?> by lazy {
        ((Json.parse(String(ErrorCatalogue.bytes(), Charsets.UTF_8)) as Map<String, Any?>)["errors"] as List<Map<String, Any?>>)
            .single { it["code"] == "server_rejected" }.let { (it["reasons"] as Map<String, Map<String, Any?>>).getValue("lease_attestation_required") }
    }

    /** 24.14 items 1 and 2: the reason's message, its Android fix, and the cause lease / refused / 403. */
    @Suppress("UNCHECKED_CAST")
    private fun isTheRefusal(e: TajweedError) {
        assertEquals("server_rejected", e.code)
        assertEquals(words["message"], e.message)
        assertEquals(((words["platforms"] as Map<String, Map<String, String>>).getValue("android")).getValue("fix"), e.fix)
        assertEquals(TajweedErrorCause("lease", "refused", 403, null, "lease_attestation_required"), e.errorCause)
    }

    /**
     * 24.14 item 4: model() and prefetch() within 10 minutes of the refusal get the same error, with the same cause, and
     * ask nothing; so does a new process of the install (the refusal is kept beside lease.json). At 9 minutes still none;
     * after 10 the call asks. Another release of the app (its version, or its build) asks at once.
     */
    @Test
    fun aRefusalIsAnsweredAgainForTenMinutesWithNoRequest() = runBlocking {
        withTimeout(240_000) {
            refuseEveryLease()
            var c = client()
            isTheRefusal(refusal { c.model() })
            assertEquals(1, asked())
            isTheRefusal(refusal { c.model() })
            isTheRefusal(refusal { c.prefetch() })
            assertEquals("no request within the 10 minutes", 1, asked())
            assertTrue(File(kit.storage, "core/lease_refused.json").isFile)
            c = client()
            isTheRefusal(refusal { c.model() })
            assertEquals("a new process within the 10 minutes asks nothing", 1, asked())
            kit.stub.skewMs += 9 * 60_000L
            isTheRefusal(refusal { c.model() })
            assertEquals("9 minutes on: still the refusal, no request", 1, asked())
            kit.stub.skewMs += 2 * 60_000L
            isTheRefusal(refusal { c.model() })
            assertEquals("past the 10 minutes the call asks", 2, asked())
            isTheRefusal(refusal { client(appVersion = "3.2").model() })
            assertEquals("another version asks at once", 3, asked())
            isTheRefusal(refusal { client(appVersion = "3.2", appBuild = "42").model() })
            assertEquals("another build asks at once", 4, asked())
            isTheRefusal(refusal { clients.single().model() })
            assertEquals("the same release again: no request", 4, asked())
        }
    }

    /**
     * 24.14 item 3: not a stop. A lease the install holds still opens the model after a refresh was refused, nothing is
     * removed; and another release of the app with that lease does not attest again (a new install key would leave the
     * lease behind), while its own refresh is refused too.
     */
    @Test
    fun aHeldLeaseStillOpensTheModelAfterTheRefusal() = runBlocking {
        withTimeout(240_000) {
            // each lease due for its refresh at once (valid for 24 h): the minute tick refreshes in the background
            kit.refreshAfterS = 0
            val c = client()
            c.model().close()
            Thread.sleep(1_000)
            val files = File(kit.storage, "models").walkTopDown().filter { it.isFile }.map { it.path }.toSet()
            assertTrue(files.isNotEmpty())
            // SDK 4.1.0: a lease due at once is held to its schedule (the floor at least): the SDK's clock moves past it
            kit.stub.skewMs += ai.quranlab.tajweedformer.core.LeaseClient.FLOOR_MS + 1_000
            val before = asked()
            refuseEveryLease()
            c.tick()
            until { asked() > before }
            Thread.sleep(500)
            val refused = asked()
            c.model().close()
            assertEquals("the held lease opens the model with no request", refused, asked())
            val after = File(kit.storage, "models").walkTopDown().filter { it.isFile }.map { it.path }.toSet()
            assertTrue("nothing removed: ${files - after}", after.containsAll(files))
            // another release with the lease held: it opens, and no attest again while the lease holds
            val attests = attested()
            val next = client(appVersion = "3.2")
            next.model().close()
            assertEquals(refused, asked())
            // its refresh, after 18.4.7.3's wait (at most 30 minutes): asked and refused, still no attest. SDK 4.1.0: the
            // SDK's clock moves to the row's own time, not past it (it moved past the floor already, and the judged
            // attestation's hour since the first attest is not to pass here)
            val row = (ai.quranlab.tajweedformer.Json.parse(File(kit.storage, "core/lease.json").readText()) as Map<*, *>)["next_try_ms"] as Double
            kit.stub.skewMs += maxOf(0L, row.toLong() - kit.stub.clock()) + 1_000
            next.tick()
            until { asked() > refused }
            Thread.sleep(500)
            assertEquals("no attest while a valid lease is held", attests, attested())
            next.model().close()
        }
    }

    /**
     * 24.14 item 5: a certificate of `att none`, `recheck 0` is attested again before the next lease ask when the app's
     * version or build is not the one it attested with (recorded with the certificate); the same release asks with the
     * certificate it has.
     */
    @Test
    fun anUnattestedInstallAttestsAgainForAnotherRelease() = runBlocking {
        withTimeout(240_000) {
            val atAsk = CopyOnWriteArrayList<Int>()
            kit.leaseReply = { _ -> atAsk.add(attested()); StubQlab.Reply.error(403, "lease_attestation_required") }
            isTheRefusal(refusal { client().model() })
            // the first install's attest
            val first = attested()
            assertEquals(1, first)
            assertEquals(mapOf("app_version" to "3.1", "app_build" to null), Json.parse(File(kit.storage, "core/install_cert_app.json").readText()))
            // the same release, past the 10 minutes: it asks with the certificate it has
            kit.stub.skewMs += 11 * 60_000L
            isTheRefusal(refusal { client().model() })
            assertEquals(2, asked())
            assertEquals(first, attested())
            // another version: attested again, then asked (in that order)
            isTheRefusal(refusal { client(appVersion = "3.2").model() })
            assertEquals(3, asked())
            assertEquals(first + 1, attested())
            assertEquals("the attest came before the ask", first + 1, atAsk.last())
            assertEquals("3.2", (Json.parse(File(kit.storage, "core/install_cert_app.json").readText()) as Map<*, *>)["app_version"])
            // that release again: no attest
            kit.stub.skewMs += 11 * 60_000L
            isTheRefusal(refusal { client(appVersion = "3.2").model() })
            assertEquals(4, asked())
            assertEquals(first + 1, attested())
            // another build of it: attested again
            isTheRefusal(refusal { client(appVersion = "3.2", appBuild = "77").model() })
            assertEquals(5, asked())
            assertEquals(first + 2, attested())
        }
    }

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(50)
    }
}
