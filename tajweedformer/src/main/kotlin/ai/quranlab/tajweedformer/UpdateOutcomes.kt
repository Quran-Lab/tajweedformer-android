package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.Core
import ai.quranlab.tajweedformer.core.CoreException
import ai.quranlab.tajweedformer.core.LeaseFailure

/**
 * Contract section 44.4 (`sdk_4.0.0/UPDATE_41.md`, SDK 4.1.0) as `tools/update_outcomes.py` writes it: how a new
 * build's trial ended. Only two things fail a build: the Core's `QLC_E_FILE` or `QLC_E_MANIFEST` at the install, the
 * open or the warm chunk on device forms this trial installed, and the second process death of the build found with
 * the sentinel set. Everything else is not now. What each costs: the hold of 44.6 item 2 (after the new build's lease
 * was accepted in the trial, but never for a take or a busy install, 44.7), the one report (`update_failed`,
 * `trial:<stage>:<code>`), and the host or security signal that still goes out for a fetch (44.4, "Not now").
 *
 * The update's code ([TajweedClient]) classifies every way a trial ends here, and UpdateOutcomes44VectorsTest replays
 * `vectors/update_outcomes_44.json` on the same function.
 */
internal object UpdateOutcomes {
    /** 44.6 item 2: the hold after a not-now that came after the new build's lease (s). */
    const val HOLD_S = 21_600L

    /** 44.4 "Failed" item 1: the build's deaths with the sentinel set that fail it. */
    const val DEATHS_TO_FAIL = 2

    const val FETCH = "fetch"
    const val WAIT = "wait"
    const val LEASE = "lease"
    const val INSTALL = "install"
    const val OPEN = "open"
    const val WARM = "warm"

    const val PASSED = "passed"
    const val FAILED = "failed"
    const val NOT_NOW = "not_now"

    /**
     * How the trial ended. [holdS]: the hold before the build is tried again; [reportCode]: the `update_failed` issue's
     * code (failed only); [signal]: the issue kind of a host or security signal that still goes out; [dropDeviceForms]:
     * the build's device forms are removed (refused when not fresh: the next trial installs fresh ones).
     */
    class Outcome(val expected: String, val holdS: Long, val reportCode: String?, val signal: String?, val dropDeviceForms: Boolean = false) {
        val failed: Boolean get() = expected == FAILED
        override fun toString() = "$expected hold $holdS report $reportCode signal $signal${if (dropDeviceForms) " drop" else ""}"
    }

    /**
     * A condition the SDK found that ended the trial (44.6 item 1's free checks, 44.7's take, no runtime): `offline`,
     * `no_network_permitted`, `files_incomplete`, `no_space`, `take_running`, `take_started`, `no_runtime`.
     */
    class NotNow(val condition: String, cause: Throwable? = null) : RuntimeException("the update is not tried now: $condition", cause) {
        override fun fillInStackTrace(): Throwable = this
    }

    /** The process ended (found at the next start): `crash`, or `oom_kill` where the platform says it was for memory. */
    class Died(val why: String) : RuntimeException("the process ended: $why") {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * The outcome of a trial that ended at [stage] with [e] (null: nothing ended it, it passed). [fresh]: the device forms
     * were made by this trial's own install step (44.1); [afterLease]: the Core accepted the new build's lease in this
     * trial; [deaths]: for a [Died] found with the sentinel set, this build's deaths with it, this one included (0: a death
     * outside the sentinel, which counts nothing). The open's one re-lease (44.6 item 4) is made by the open itself
     * ([ai.quranlab.tajweedformer.core.ProtectedBuild]) before its failure reaches here.
     */
    fun of(stage: String, e: Throwable?, fresh: Boolean, afterLease: Boolean, deaths: Int = 0): Outcome {
        if (e == null) return Outcome(PASSED, 0, null, null)
        val core = coreStatus(e)
        val inTrial = stage == INSTALL || stage == OPEN || stage == WARM
        // (a) the new build's own files after a fresh install
        if (inTrial && core != null && (core.first == Core.E_FILE || core.first == Core.E_MANIFEST)) {
            if (fresh) return Outcome(FAILED, 0, "trial:$stage:${code(core.first, core.second)}", null)
            return Outcome(NOT_NOW, hold(stage, e, core, afterLease), null, null, dropDeviceForms = true)
        }
        // (b) the second death of this build with the sentinel set
        val died = e as? Died
        if (died != null && deaths >= DEATHS_TO_FAIL && (stage == OPEN || stage == WARM)) return Outcome(FAILED, 0, "trial:$stage:${died.why}", null)
        return Outcome(NOT_NOW, hold(stage, e, core, afterLease), null, if (stage == FETCH) signal(e) else null)
    }

    /** 44.6 item 2 and 44.7: a not-now after the new build's lease holds the build, unless a take ended it (a wait for a
     *  take, an install refused as busy, an install a take interrupted). */
    private fun hold(stage: String, e: Throwable, core: Pair<Int, Int>?, afterLease: Boolean): Long {
        if (!afterLease || stage == WAIT || core?.first == Core.E_BUSY) return 0
        val condition = chain(e).firstNotNullOfOrNull { (it as? NotNow)?.condition }
        if (condition == "take_running" || condition == "take_started") return 0
        return HOLD_S
    }

    /** 44.4 "Not now": a manifest that does not verify (`signature_invalid`), a file whose SHA-256 is not the manifest's
     *  (`checksum_mismatch`), a redirect a system transfer followed (`model_redirected`, Apple's; Android follows none). */
    private fun signal(e: Throwable): String? {
        for (x in chain(e)) {
            if (x is RecognizerException.SignatureInvalid) return "signature_invalid"
            if (x is RecognizerException.ChecksumMismatch) return "checksum_mismatch"
            if (x is TajweedError) when (x.cause40?.reason) {
                "signature" -> return "signature_invalid"
                "hash" -> return "checksum_mismatch"
                "redirect_followed" -> return "model_redirected"
            }
        }
        return null
    }

    /** The Core's status and detail behind [e], when a Core call ended it ([CoreException], or the SDK error it became). */
    fun coreStatus(e: Throwable): Pair<Int, Int>? {
        for (x in chain(e)) {
            if (x is CoreException) return x.status to x.detail
            if (x is TajweedError) x.core40?.let { return it }
        }
        return null
    }

    /** 44.4 "Failed" item 2: a Core status by its name without `QLC_E_` in lower case, then `:` and the detail when it is
     *  not 0 (`file:15`, `manifest`), as 24.3 names a Core status at the open. */
    fun code(status: Int, detail: Int): String {
        val name = when (status) {
            Core.E_ARG -> "arg"; Core.E_NOMEM -> "nomem"; Core.E_STORAGE -> "storage"; Core.E_MANIFEST -> "manifest"
            Core.E_NEEDS_CONNECTION -> "needs_connection"; Core.E_LEASE -> "lease"; Core.E_FILE -> "file"; Core.E_ENGINE -> "engine"
            Core.E_STOPPED -> "stopped"; Core.E_KEYSTORE -> "keystore"; Core.E_BUSY -> "busy"
            else -> "status${Math.abs(status)}"
        }
        return if (detail != 0) "$name:$detail" else name
    }

    /** [e] and what is behind it: its causes, a lease failure's error, at most 8 deep. */
    private fun chain(e: Throwable): Sequence<Throwable> = generateSequence(e) { x -> (x as? LeaseFailure)?.error ?: x.cause }.take(8)
}
