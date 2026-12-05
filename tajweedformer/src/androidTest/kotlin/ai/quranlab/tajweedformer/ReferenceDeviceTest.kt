package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.core.CoreLibrary
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Contract section 43 on a real phone: the engine's open reader built into the SDK's JNI library for the phone's ABI
 * (armeabi-v7a on the Alcatel phones) reads `table.zfx` of the reference vectors, and the records of its 12 vector
 * ayahs, written back as canonical JSON, are the vector files byte for byte, as on the desktop JVM (Reference43Test).
 * No network, no key, no model. Times are logged (tag Reference43).
 */
@RunWith(AndroidJUnit4::class)
class ReferenceDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.cacheDir, "reference43-test")

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun res(name: String): ByteArray = javaClass.getResourceAsStream("/reference_vectors/$name")!!.use { it.readBytes() }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun theTablesRecordsAreTheVectorsOnThePhone() {
        CoreLibrary.available
        assertTrue("the JNI library loads: ${CoreLibrary.loadError}", CoreLibrary.jniLoaded)
        val index = Json.parse(String(res("index.json"), Charsets.UTF_8)) as Map<String, Any?>
        val vectors = index["vectors"] as List<Map<String, Any?>>
        val inTable = ((index["table"] as Map<String, Any?>)["vector_ayahs"] as List<List<Double>>).map { it[0].toInt() to it[1].toInt() }
        dir.mkdirs()
        val table = File(dir, "table.zfx").also { it.writeBytes(res("table.zfx")) }
        val t0 = System.nanoTime()
        OpenPack.open(table, all = true).use { p ->
            Log.i("Reference43", "table.zfx opened on ${Build.SUPPORTED_ABIS[0]}, API ${Build.VERSION.SDK_INT}: ${(System.nanoTime() - t0) / 1e6} ms")
            for ((s, a) in inTable) {
                val v = vectors.single { (it["surah"] as Double).toInt() == s && (it["ayah"] as Double).toInt() == a }
                val r = p.ayah(s, a)!!
                assertEquals("$s:$a", String(res(v["file"] as String), Charsets.US_ASCII),
                    ReferenceRecords.canonical(r.surah, r.ayah, r.words, r.crossAyah) + "\n")
                val units = ArrayList<Int>()
                r.words.forEachIndexed { i, w -> if (i > 0) units += 1; units += w.units.toList() }
                assertEquals("$s:$a units", units, p.units(s, a)!!.first.toList())
            }
            assertEquals(listOf("taamanna_ikhtilas", "nakhluqkum_naqis"), p.names())
        }
        Log.i("Reference43", "12 vector ayahs as the contract's bytes in ${(System.nanoTime() - t0) / 1e6} ms")
    }
}
