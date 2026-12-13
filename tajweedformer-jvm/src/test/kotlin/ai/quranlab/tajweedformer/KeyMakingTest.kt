package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.KeyMaking
import ai.quranlab.tajweedformer.core.KeyMaking.Try
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.ProviderException

/**
 * The order the Android install keys are made in ([KeyMaking], used by KeystoreIdentity): StrongBox falling back to
 * the TEE on any failure, and a Keystore that makes keys but cannot sign an attestation chain (a Redmi Note 9's
 * beanpod keymaster on Android 10: "Failed to generate attestation certificate chain") making the agreement key
 * without the challenge, with no chain sent. A Keystore that cannot make any key still fails with the first failure.
 */
class KeyMakingTest : OpenChecked() {
    private val sbAttested = Try(strongBox = true, attest = true)
    private val teeAttested = Try(strongBox = false, attest = true)
    private val teePlain = Try(strongBox = false, attest = false)
    private val sbPlain = Try(strongBox = true, attest = false)

    @Test
    fun theTriesInOrder() {
        assertEquals(listOf(sbAttested, teeAttested, teePlain), KeyMaking.order(strongBoxPresent = true, attest = true))
        assertEquals(listOf(teeAttested, teePlain), KeyMaking.order(strongBoxPresent = false, attest = true))
        // the signing key has no challenge: StrongBox, then the TEE
        assertEquals(listOf(sbPlain, teePlain), KeyMaking.order(strongBoxPresent = true, attest = false))
        assertEquals(listOf(teePlain), KeyMaking.order(strongBoxPresent = false, attest = false))
    }

    @Test
    fun aKeystoreThatAttestsMakesTheAttestedKeyAtOnce() {
        val tried = ArrayList<Try>()
        var discarded = 0
        val made = KeyMaking.first(KeyMaking.order(true, attest = true), { tried += it }) { discarded++ }
        assertEquals(sbAttested, made)
        assertEquals(listOf(sbAttested), tried)
        assertEquals(0, discarded)
    }

    @Test
    fun strongBoxFailingInAnyWayFallsBackToTheTeeStillAttested() {
        val tried = ArrayList<Try>()
        var discarded = 0
        // not StrongBoxUnavailableException: a StrongBox that is present but fails generation
        val made = KeyMaking.first(KeyMaking.order(true, attest = true), { t ->
            tried += t
            if (t.strongBox) throw ProviderException("Failed to generate key pair")
        }) { discarded++ }
        assertEquals(teeAttested, made)
        assertEquals(listOf(sbAttested, teeAttested), tried)
        assertEquals(1, discarded)
    }

    @Test
    fun aTeeThatCannotSignAnAttestationChainMakesThePlainKey() {
        val tried = ArrayList<Try>()
        var discarded = 0
        val made = KeyMaking.first(KeyMaking.order(false, attest = true), { t ->
            tried += t
            if (t.attest) throw ProviderException("Failed to generate attestation certificate chain", java.security.KeyStoreException("Unknown error"))
        }) { discarded++ }
        assertEquals(teePlain, made)
        assertEquals(listOf(teeAttested, teePlain), tried)
        // the partial entry of the refused try is discarded before the plain key is made
        assertEquals(1, discarded)
    }

    @Test
    fun aKeystoreThatMakesNoKeyFailsWithTheFirstFailure() {
        val first = ProviderException("Failed to generate attestation certificate chain")
        val second = ProviderException("Failed to generate key pair")
        var discarded = 0
        try {
            KeyMaking.first(KeyMaking.order(false, attest = true), { t -> throw if (t.attest) first else second }) { discarded++ }
            fail("no key was made")
        } catch (e: ProviderException) {
            assertSame(first, e)
            assertTrue(e.suppressed.contains(second))
        }
        assertEquals(2, discarded)
    }

    @Test
    fun aDiscardThatFailsDoesNotHideTheNextTry() {
        val made = KeyMaking.first(KeyMaking.order(false, attest = true), { t ->
            if (t.attest) throw ProviderException("Failed to generate attestation certificate chain")
        }) { throw IllegalStateException("no such entry") }
        assertEquals(teePlain, made)
    }

    @Test
    fun onlyAChainOfALeafAndItsIssuersIsSent() {
        val leaf = byteArrayOf(1)
        val issuer = byteArrayOf(2)
        assertEquals(emptyList<ByteArray>(), KeyMaking.chainToSend(null))
        assertEquals(emptyList<ByteArray>(), KeyMaking.chainToSend(emptyList()))
        // a key made without the challenge: the Keystore's self-signed certificate alone attests nothing
        assertEquals(emptyList<ByteArray>(), KeyMaking.chainToSend(listOf(leaf)))
        val chain = listOf(leaf, issuer)
        assertSame(chain, KeyMaking.chainToSend(chain))
    }
}
