package ai.quranlab.tajweedformer.core

/**
 * The order the install's keys are made in on Android ([ai.quranlab.tajweedformer.core.android.KeystoreIdentity]),
 * kept apart from the Keystore so the desktop JVM tests it.
 *
 * The agreement key is tried in StrongBox with the attest's challenge (where the phone has StrongBox), then in the TEE
 * with it, then in the TEE without it:
 *
 * - StrongBox failing in any way, not only with `StrongBoxUnavailableException`, falls back to the TEE, where the key
 *   is still in secure hardware and still attested;
 * - a Keystore that makes keys but cannot sign a Key Attestation chain (a Redmi Note 9 with a MediaTek beanpod
 *   keymaster on Android 10 fails with "Failed to generate attestation certificate chain" whatever the challenge)
 *   makes the same key without the challenge, and the attest sends no chain. The install is then one without usable
 *   hardware attestation and the server decides: Play Integrity where the signed config names it,
 *   else unattested. Nothing is hidden or faked. Before, such a phone never got the model (`storage_failed`).
 *
 * The signing key has no challenge: StrongBox, then the TEE. Each failed try's partial Keystore entry is discarded
 * before the next. When every try fails, the first try's failure is thrown (it says why the key the install wanted
 * could not be made), the later ones suppressed in it.
 */
internal object KeyMaking {
    /** One try: in StrongBox or not, with the attest's challenge or not. */
    data class Try(val strongBox: Boolean, val attest: Boolean)

    /** The tries in order, for the agreement key ([attest] true) or the signing key ([attest] false). */
    fun order(strongBoxPresent: Boolean, attest: Boolean): List<Try> = buildList {
        if (strongBoxPresent) add(Try(strongBox = true, attest = attest))
        add(Try(strongBox = false, attest = attest))
        if (attest) add(Try(strongBox = false, attest = false))
    }

    /** Runs [make] for each of [tries] until one returns, [discard] after each one that throws; the try that made it. */
    fun first(tries: List<Try>, make: (Try) -> Unit, discard: () -> Unit): Try {
        var failure: Exception? = null
        for (t in tries) {
            try {
                make(t)
                return t
            } catch (e: Exception) {
                if (failure == null) failure = e else failure.addSuppressed(e)
                try { discard() } catch (_: Exception) {}
            }
        }
        throw failure ?: IllegalArgumentException("no try to make the key")
    }

    /**
     * The chain the attest sends for a key: a Key Attestation chain is the leaf and at least one issuer. A key made
     * without the challenge has only the Keystore's own self-signed certificate, which attests nothing: nothing is
     * sent for it (an empty `key_attestation`, as on a phone with no attestation at all).
     */
    fun chainToSend(chain: List<ByteArray>?): List<ByteArray> = if (chain == null || chain.size < 2) emptyList() else chain
}
