package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.StickyBootId
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * SDK 4.0.5 (spec fix 17, 11-25): a boot id that is a guess (the boot's start to the minute, which a wall clock change
 * moves without a reboot) stays the last launch's while the boot clock has not gone back ([StickyBootId]); Core c3
 * added the whole uptime at each change of the id. True kernel ids are handed over as before.
 */
class StickyBootIdTest : OpenChecked() {
    private val a = ByteArray(32) { 0xA1.toByte() }
    private val b = ByteArray(32) { 0xB2.toByte() }
    private val dir: File = Files.createTempDirectory("sticky").toFile()

    @After
    fun tearDown() {
        StickyBootId.reset()
        dir.deleteRecursively()
    }

    private fun hex(x: ByteArray) = x.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun firstLaunchDerivesAndStores() {
        var derived = 0
        val (id, store) = StickyBootId.choose(null, 5_000) { derived++; a }
        assertArrayEquals(a, id)
        assertEquals(1, derived)
        assertEquals(StickyBootId.Stored(hex(a), 5_000), store)
    }

    @Test
    fun sameBootKeepsTheStoredIdWhateverTheDerivedOneSays() {
        val stored = StickyBootId.Stored(hex(a), 864_000_000)
        var derived = 0
        val (id, store) = StickyBootId.choose(stored, 864_000_000 + 7_200_000) { derived++; b }
        assertArrayEquals(a, id)
        assertEquals(0, derived)
        assertEquals(864_000_000L + 7_200_000, store.ms)
        assertArrayEquals("the same reading: the same boot", a, StickyBootId.choose(stored, 864_000_000) { b }.first)
    }

    @Test
    fun aBootClockThatWentBackIsANewBoot() {
        val (id, store) = StickyBootId.choose(StickyBootId.Stored(hex(a), 864_000_000), 60_000) { b }
        assertArrayEquals(b, id)
        assertEquals(StickyBootId.Stored(hex(b), 60_000), store)
    }

    @Test
    fun aStoredPairThatIsNotOneIsDerivedAgain() {
        for (bad in listOf("", "zz", hex(ByteArray(31)), hex(a).uppercase())) {
            assertArrayEquals(bad, b, StickyBootId.choose(StickyBootId.Stored(bad, 1), 2) { b }.first)
        }
        File(dir, "garbage").writeText("not a pair")
        assertEquals(null, StickyBootId.read(File(dir, "garbage")))
        assertEquals(null, StickyBootId.read(File(dir, "missing")))
    }

    @Test
    fun oncePerProcessAndKeptInTheFileAcrossLaunches() {
        val f = File(dir, "core/boot-id")
        assertArrayEquals(a, StickyBootId.process(f, 10_000) { a })
        // later in the same process the guess moved (a wall clock change): the process keeps its id
        assertArrayEquals(a, StickyBootId.process(f, 20_000) { b })
        assertEquals(StickyBootId.Stored(hex(a), 10_000), StickyBootId.read(f))
        // the next launch on the same boot: the stored id whatever the guess says
        StickyBootId.reset()
        assertArrayEquals(a, StickyBootId.process(f, 30_000) { b })
        assertEquals(StickyBootId.Stored(hex(a), 30_000), StickyBootId.read(f))
        // the next launch after a reboot: derived again
        StickyBootId.reset()
        assertArrayEquals(b, StickyBootId.process(f, 5_000) { b })
        assertFalse("no temporary file left", File(f.path + ".tmp").exists())
    }

    @Test
    fun theJvmIdKeepsTheGuessOnlyWhereTheKernelHasNoId() {
        val kernel = File(dir, "boot_id").apply { writeText("6f1b2c3d-0000-4000-8000-000000000001\n") }
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        assertArrayEquals("Linux's boot_id as before", sha.digest("6f1b2c3d-0000-4000-8000-000000000001".toByteArray()),
            bootId(dir, 1_000, kernel))
        assertFalse("no file kept for a kernel id", File(dir, "core/boot-id").exists())
        val first = bootId(dir, 1_000, File(dir, "none"))
        assertEquals(StickyBootId.Stored(hex(first), 1_000), StickyBootId.read(File(dir, "core/boot-id")))
        StickyBootId.reset()
        assertArrayEquals("the next launch on the same boot: the same id", first, bootId(dir, 2_000, File(dir, "none")))
    }
}
