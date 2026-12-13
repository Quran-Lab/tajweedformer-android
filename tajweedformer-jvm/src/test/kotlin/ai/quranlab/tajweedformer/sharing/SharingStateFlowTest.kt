package ai.quranlab.tajweedformer.sharing

import ai.quranlab.tajweedformer.OpenChecked
import ai.quranlab.tajweedformer.TajweedSharing
import ai.quranlab.tajweedformer.cloud.CloudOptions
import ai.quranlab.tajweedformer.cloud.QuranLabCloud
import ai.quranlab.tajweedformer.cloud.StubQlab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `client.sharing.isOnFlow` (SDK 4.1.2): an app's own settings row follows it, so its value is `isOn` at every moment,
 * whoever changed the state. Checked on the consent state itself (every way its answer changes, and a state read from
 * the file) and on a cloud against [StubQlab]: the learner's yes, the settings switch both ways, the three ends of a
 * deletion (nothing shared, not taken, taken), and a collector on another thread that sees the change.
 */
class SharingStateFlowTest : OpenChecked() {
    private lateinit var storage: File
    private var stub: StubQlab? = null

    @Before fun up() {
        storage = Files.createTempDirectory("tj-share-flow").toFile()
    }

    @After fun down() {
        stub?.close()
        if (::storage.isInitialized) storage.deleteRecursively()
    }

    private fun StateFlow<Boolean>.agrees(state: ConsentState, what: String) =
        assertEquals("$what: the flow is isOn", state.granted, value)

    @Test fun theFlowIsTheAnswerAfterEveryChangeOfTheConsentState() {
        val file = File(storage, "state.json")
        var now = 1_700_000_000_000L
        val s = ConsentState(file) { now }
        val flow = s.grantedFlow
        assertFalse(flow.value)
        flow.agrees(s, "a new install")
        s.grant("share-2026-11-09")
        assertTrue(flow.value)
        flow.agrees(s, "a yes on the sheet")
        s.setFromSettings(false, "share-2026-11-09")
        assertFalse(flow.value)
        flow.agrees(s, "the switch off")
        s.setFromSettings(true, "share-2026-11-09")
        assertTrue(flow.value)
        flow.agrees(s, "the switch on")
        // already on: the version agreed to stays, and nothing changes
        s.setFromSettings(true, "share-2026-12-31")
        assertTrue(flow.value)
        // the server is being asked to delete: the file says no, this process still says yes
        assertTrue(s.deletionAsked())
        assertTrue("while the server is asked, sharing is still on", flow.value)
        s.deletionRefused()
        assertTrue("a deletion the server did not take changes nothing", flow.value)
        assertTrue(s.deletionAsked())
        s.afterDeletion()
        assertFalse("a deletion the server took turns it off", flow.value)
        flow.agrees(s, "after a deletion")
        s.deletionFinished()
        assertFalse(flow.value)
        // the ask's own decisions: a "setting" event decided as on, then a new launch, change nothing of the answer
        s.setFromSettings(true, "share-2026-11-09")
        now += 1_000
        s.decide(ShareAsk.Event("launch"), null, ShareAsk.Now(now, 0))
        assertTrue(flow.value)
        flow.agrees(s, "after a launch")
        // a state read from the file starts at the stored answer
        assertTrue(ConsentState(file) { now }.grantedFlow.value)
        s.setFromSettings(false, "share-2026-11-09")
        assertFalse(ConsentState(file) { now }.grantedFlow.value)
    }

    private fun cloud(s: StubQlab): QuranLabCloud {
        val c = s.cloud(storage, CloudOptions(s.key, contributions = true, apiUrl = s.base, trustedKeys = listOf(s.publicKey)))
        c.refreshConfig()
        return c
    }

    @Test fun theFlowFollowsTheSheetTheSwitchAndEachEndOfADeletion() {
        val s = StubQlab().also { stub = it }
        val c = cloud(s)
        val sharing = c.sharing
        val flow = sharing.isOnFlow
        assertSame("one flow for the client's sharing", flow, sharing.isOnFlow)
        assertFalse(flow.value)
        // a collector on another thread sees the learner's yes
        runBlocking {
            val seen = async(Dispatchers.Default) { withTimeout(10_000) { flow.first { it } } }
            sharing.accept()
            assertTrue(seen.await())
        }
        assertTrue(sharing.isOn)
        assertTrue(flow.value)
        sharing.setOn(false)
        assertFalse(flow.value)
        sharing.setOn(true)
        assertTrue(flow.value)

        // nothing was shared yet (no contributor): the deletion asks nothing and sharing is off
        assertEquals(Sharing.Deletion.NOTHING_SHARED, sharing.deleteEverything())
        assertFalse(flow.value)
        assertEquals(sharing.isOn, flow.value)

        // a contributor (made at the first share), then a deletion the server does not take: nothing changes
        sharing.setOn(true)
        sharing.contributor.binding()
        s.offlineFor = { r -> r.url.endsWith("/v1/contributions/challenge") }
        assertEquals(Sharing.Deletion.OFFLINE, sharing.deleteEverything())
        s.offlineFor = null
        assertTrue("a deletion that was not taken leaves sharing on", flow.value)

        // taken: off, and a collector waiting for it hears it
        runBlocking {
            val seen = async(Dispatchers.Default) { withTimeout(10_000) { flow.first { !it } } }
            assertEquals(Sharing.Deletion.ACCEPTED, sharing.deleteEverything())
            assertFalse(seen.await())
        }
        assertFalse(sharing.isOn)
        assertFalse(flow.value)

        // a new process on the same storage starts at the stored answer
        sharing.setOn(true)
        val next = cloud(s)
        assertTrue(next.sharing.isOnFlow.value)
    }

    /** The public property is read-only and typed `StateFlow<Boolean>` (Java reads it as `isOnFlow()`, as `isOn()`). */
    @Test fun thePublicPropertyIsAReadOnlyStateFlow() {
        val getter = TajweedSharing::class.java.getMethod("isOnFlow")
        assertEquals(StateFlow::class.java, getter.returnType)
        assertTrue("no setter", TajweedSharing::class.java.methods.none { it.name == "setIsOnFlow" })
        val t = getter.genericReturnType.typeName
        assertTrue(t, t.endsWith("StateFlow<java.lang.Boolean>"))
    }
}
