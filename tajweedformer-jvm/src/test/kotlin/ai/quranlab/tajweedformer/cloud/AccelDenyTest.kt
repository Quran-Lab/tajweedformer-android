package ai.quranlab.tajweedformer.cloud

import ai.quranlab.tajweedformer.OpenChecked
import ai.quranlab.tajweedformer.SdkInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The signed config's `accel_deny` (platform client doc, section 3): every field matching and not, prefix patterns,
 * absent optional fields, `until` past and future, malformed rules skipped one by one, the accelerator kind (a rule for
 * `gpu` leaves the NPU alone). The controller's side (no promotion, the next session on the CPU, a running one not
 * touched, counted once, no incident) is in AcceleratorTest.
 */
class AccelDenyTest : OpenChecked() {
    private lateinit var stub: StubQlab
    private lateinit var dir: File
    private var now = 1_762_700_000_000L

    @Before fun up() {
        stub = StubQlab()
        dir = Files.createTempDirectory("tj-deny").toFile()
    }

    @After fun down() {
        stub.close()
        dir.deleteRecursively()
    }

    private val base = mapOf("platform" to "android", "os_version" to "16", "device_class" to "Pixel10", "accelerator" to "npu",
        "model_revision" to "v4.0-2026-11-09", "sdk_version" to SdkInfo.VERSION, "reason" to "Tensor G5 dispatch bug")

    /** The values of this device (the stub's device profile: Pixel10, Android 16). */
    private fun denied(vararg rules: Map<String, Any?>, accelerator: String = "npu:tensor_g5", osBuild: String = "16/BD1A.250101.001/12345678",
                       model: String = "Pixel 10", chip: String = "tensor_g5", delegate: String = "LiteRtDispatch_GoogleTensor/2.2.0"): String? {
        stub.extra = mapOf("accel_deny" to rules.toList())
        val c = QuranLabCloud(CloudOptions(stub.key, apiUrl = stub.base, trustedKeys = listOf(stub.publicKey)),
            stub.environment(File(dir, "c${System.nanoTime()}"), clock = { now }, device = DeviceProfile("Pixel10", "tensor_g5", 16, "16", "8_16")))
        c.refreshConfig()
        return c.accelDenied(accelerator, "v4.0-2026-11-09", osBuild, model, chip, delegate)
    }

    /**
     * The Tensor NPU off for SDK 4.0 until a program faster than the CPU exists. The rule as the server signs it
     * (patterns `*`, `prefix*` or exact), matched as
     * this SDK matches it: the SoC id is the chip.
     */
    @Test fun theTensorRuleForSdk40() {
        // the rule as the server first wrote it names SDK 4.0 ("4.0*"): it does not reach SDK 4.1.0, so the server's
        // rule must name 4.1 as well (here "4.*") for this SDK's Tensor phones to stay on the CPU engine
        val as1118 = mapOf("platform" to "android", "os_version" to "*", "device_class" to "*", "model_revision" to "*",
            "sdk_version" to "4.0*", "accelerator" to "npu", "chip" to "tensor_g*",
            "reason" to "Tensor NPU slower than the CPU engine")
        assertNull("SDK ${ai.quranlab.tajweedformer.SdkInfo.VERSION} is not 4.0*", denied(as1118, accelerator = "npu:tensor_g4", chip = "tensor_g4"))
        val rule = as1118 + ("sdk_version" to "4.*")
        for (soc in listOf("tensor_g3", "tensor_g4", "tensor_g5")) {
            assertEquals(soc, "Tensor NPU slower than the CPU engine", denied(rule, accelerator = "npu:$soc", chip = soc))
        }
        assertNull("Exynos 2600", denied(rule, accelerator = "npu:exynos2600", chip = "exynos2600"))
        assertNull("Exynos 2500", denied(rule, accelerator = "npu:exynos2500", chip = "exynos2500"))
        assertNull("another SDK version", denied(rule + ("sdk_version" to "3.1*")))
        assertNull("the Neural Engine of an Apple SDK is another kind", denied(rule, accelerator = "ane", chip = "tensor_g5"))
    }

    @Test fun everyRequiredFieldMatchesOrNot() {
        assertEquals("Tensor G5 dispatch bug", denied(base))
        for ((k, other) in listOf("platform" to "apple", "os_version" to "15", "device_class" to "Pixel9", "accelerator" to "ane",
            "model_revision" to "v4.0-2026-11-01", "sdk_version" to "2.0.0")) {
            assertNull("$k = $other", denied(base + (k to other)))
        }
    }

    @Test fun optionalFieldsMatchOrNotAndAbsentMatchesAnything() {
        for ((k, yes, no) in listOf(Triple("os_build", "16/BD1A*", "15/*"), Triple("device_model", "Pixel_10", "Pixel_9"),
            Triple("chip", "tensor_g5", "tensor_g4"), Triple("delegate", "LiteRtDispatch_GoogleTensor/2.2.0", "LiteRtDispatch_GoogleTensor/2.3*"))) {
            assertNotNull("$k = $yes", denied(base + (k to yes)))
            assertNull("$k = $no", denied(base + (k to no)))
        }
    }

    @Test fun prefixAndStarPatterns() {
        assertNotNull(denied(base + ("os_version" to "1*") + ("device_class" to "Pixel*") + ("model_revision" to "v4.0-*")))
        // the SDK's own line (3.0.* for 3.0.x, 3.1.* for 3.1.x)
        assertNotNull(denied(base + ("sdk_version" to SdkInfo.VERSION.substringBeforeLast('.') + ".*") + ("accelerator" to "*")))
        assertNull(denied(base + ("device_class" to "SM-*")))
        assertNull(denied(base + ("os_version" to "1")))
    }

    @Test fun untilInThePastIsIgnoredInTheFutureApplies() {
        assertNull(denied(base + ("until" to now / 1000 - 1)))
        assertNotNull(denied(base + ("until" to now / 1000 + 3600)))
    }

    @Test fun malformedRulesAreSkippedOneByOne() {
        val good = base + ("reason" to "good rule")
        assertEquals("good rule", denied(base - "platform", base + ("chip" to 5), base + ("until" to "tomorrow"), base + ("os_version" to listOf("16")), good))
        assertNull(denied(base - "accelerator"))
    }

    @Test fun aRuleForAnotherAcceleratorKindLeavesTheNpuAlone() {
        assertNull(denied(base + ("accelerator" to "gpu")))
        assertNull(denied(base + ("accelerator" to "ane")))
        assertNotNull(denied(base + ("accelerator" to "npu")))
        assertNull("no config field: nothing denied", denied())
    }
}
