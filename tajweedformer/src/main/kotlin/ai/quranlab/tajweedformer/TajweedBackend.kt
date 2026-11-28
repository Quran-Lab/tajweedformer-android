package ai.quranlab.tajweedformer


/**
 * What ran or will run the model: the CPU engine or an accelerator, and where the accelerator's promotion stands.
 * Plain data, read from a Model (`model.backend`: what the next Session will use), a Session or a chunk.
 *
 * SDK 4.0 runs takes on the CPU engine inside the Quran Lab Core, or on the phone's NPU once the Core has the build's
 * program ready from its own memory and it passed its golden test against the CPU (`stage` promoted). A take whose
 * accelerator fails goes on on the CPU (`stage` demoted, `reason` failover).
 */
public class TajweedBackend internal constructor(
    /** `cpu` or `accelerator`. */
    public val kind: Kind,
    /** `cpu`, or the accelerator build: `npu:<soc>` (for example `npu:tensor_g4`). */
    public val name: String,
    /** Where the promotion stands. */
    public val stage: Stage,
    /** Null, or the stable reason code of a failed or demoted promotion (the codes of the incident reports:
     *  `golden_mismatch`, `compile_error`, `failover`, `denylist`, ...). SDK 4.0.5: `not_attested` on the CPU when the
     *  lease in force allows no accelerator program (an install that is not attested). */
    public val reason: String? = null,
) {
    public enum class Kind { CPU, ACCELERATOR }

    public enum class Stage {
        /** No accelerator on this device, or its promotion has not started or did not succeed. */
        CPU,
        DOWNLOADING,
        COMPILING,
        TESTING,
        /** The accelerator passed its test: takes run on it. */
        PROMOTED,
        /** The accelerator was promoted and then taken back to the CPU after a failure in a take. */
        DEMOTED,
    }

    override fun equals(other: Any?): Boolean =
        other is TajweedBackend && other.kind == kind && other.name == name && other.stage == stage && other.reason == reason

    override fun hashCode(): Int = listOf(kind, name, stage, reason).hashCode()

    override fun toString(): String = "TajweedBackend(${kind.name.lowercase()}, $name, ${stage.name.lowercase()}" + (reason?.let { ", $it" } ?: "") + ")"

    internal companion object {
        val CPU = TajweedBackend(Kind.CPU, "cpu", Stage.CPU)


        /** The CPU after the accelerator failed in a take (the 2.0.2 failover). */
        val DEMOTED = TajweedBackend(Kind.CPU, "cpu", Stage.DEMOTED, "failover")

        /** SDK 4.0.5: the CPU because the lease in force allows no accelerator program. */
        val NOT_ATTESTED = TajweedBackend(Kind.CPU, "cpu", Stage.CPU, "not_attested")

        /** The Backend that ran a chunk. */
        fun ofChunk(b: Backend, soc: String?): TajweedBackend =
            if (b == Backend.NPU) TajweedBackend(Kind.ACCELERATOR, "npu:${soc ?: "unknown"}", Stage.PROMOTED) else CPU
    }
}
