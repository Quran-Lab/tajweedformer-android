package ai.quranlab.tajweedformer

/**
 * native/reference_jni.c: the engine's open reader of the reference data (tajweed/src/reference.c, zf_tajweed.h API
 * version 5), compiled into the SDK's JNI library, never the Quran Lab Core. Handles are the
 * reader's pointers. The library is the one [ai.quranlab.tajweedformer.core.CoreLibrary] loads.
 */
internal object ReferenceNative {
    /** A table from a file, or 0 with [err]`[0]` the reader's reason. [all]: ZF_TAJWEED_REFERENCE_ALL. */
    @JvmStatic external fun open(path: String, all: Boolean, err: Array<String?>): Long
    /** The builder that takes the table's bytes in pieces (43.4.2 step 4), or 0. */
    @JvmStatic external fun buildBegin(size: Long, all: Boolean): Long
    /** 0, or -1 when the bytes are refused (and every later put is). */
    @JvmStatic external fun buildPut(builder: Long, bytes: ByteArray, off: Int, n: Int): Int
    /** The table, or 0 with [err]`[0]` set; the builder is freed either way. */
    @JvmStatic external fun buildEnd(builder: Long, err: Array<String?>): Long
    @JvmStatic external fun buildAbort(builder: Long)
    @JvmStatic external fun close(table: Long)
    /** The SHA-256 of the tokens.txt the table's ids are of. */
    @JvmStatic external fun tokensSha256(table: Long): ByteArray?
    /** An ayah's units, then per unit its word (two halves of one array), or null. */
    @JvmStatic external fun units(table: Long, surah: Int, ayah: Int): IntArray?
    /** An ayah's record in the canonical JSON of 43.5.4, or null. */
    @JvmStatic external fun ayahJson(table: Long, surah: Int, ayah: Int): String?
    /** The wajh names in id order. */
    @JvmStatic external fun names(table: Long): Array<String>

    /** Whether the JNI library with the reader is loaded. */
    val available: Boolean get() = ai.quranlab.tajweedformer.core.CoreLibrary.available.let { ai.quranlab.tajweedformer.core.CoreLibrary.jniLoaded }
}
