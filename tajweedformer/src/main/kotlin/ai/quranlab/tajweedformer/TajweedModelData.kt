package ai.quranlab.tajweedformer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.File

/** The model's vocabulary (`tokens.txt`): ids and names, read only. V4 has 38 tokens. */
public class TajweedTokens internal constructor(private val vocabulary: Vocabulary) {
    /** How many tokens the model has. */
    public val count: Int get() = vocabulary.size

    /** The CTC blank's id (0). */
    public val blank: Int get() = vocabulary.blank

    /** The id of the word bar `|`, the token the model writes between words. */
    public val wordBar: Int get() = ModelFolder.WORD_BOUNDARY

    /** The name of a token; an id outside the vocabulary is `invalid_argument`. */
    public fun name(id: Int): String {
        if (id !in 0 until vocabulary.size) throw RecognizerException.InvalidAppOption("token id", "$id is not 0..${vocabulary.size - 1}")
        return vocabulary.symbol(id)
    }

    /** The id of a token name, or null when the model has no such token. */
    public fun id(name: String): Int? = vocabulary.names.indexOf(name).takeIf { it >= 0 }

    /** Every name, by id. */
    public val names: List<String> get() = vocabulary.names
}

/**
 * One of the sample clips a model folder carries (its self-test clips): a short real recitation, for examples, tests
 * and simulators. `model.listen(from = clip)` runs it through the same path as the microphone.
 */
public class TajweedClip internal constructor(
    /** The clip's name, for example `Husary_001001`. */
    public val name: String,
    /** `clean` (a plain recitation) or `planted` (a recitation with one spliced sound, used by the accelerator test). */
    public val kind: String,
    /** Its length in ms. */
    public val durationMs: Long,
    internal val file: File,
    internal val sampleRate: Int,
) {
    override fun toString(): String = "TajweedClip($name, $kind, $durationMs ms)"
}

/**
 * The reference data of a model build: for each ayah, the units (token ids) a correct recitation is expected to give,
 * and where its words end. Read-only data, like the calibration: the SDK never aligns it with a take, never compares
 * and never reads it itself. It is not part of the first download: call [fetch] once (with a connection) before
 * [units].
 *
 * SDK 4.1.0: the whole reference data, from the public pack the signed config names: each word's
 * units, what is expected at each unit, its madd entries and every legal form ([words]), the forms read across the
 * ayah's boundaries ([crossAyah]) and the khilaf names ([names]). [fetch] downloads the pack once per install (it is
 * kept beside the model folders, so `removeModels()` leaves it). The first call of [words], [crossAyah] or [names]
 * reads a few megabytes: call it off the main thread.
 *
 * ```
 * val reference = model.reference ?: return          // this build has none
 * reference.fetch()
 * val units = reference.units(surah = 1, ayah = 2)   // token ids, the word bar between words
 * val words = reference.words(surah = 1, ayah = 2)   // each word's units, flags, madd entries and forms
 * ```
 */
public class TajweedReference internal constructor(
    private val files: List<ModelManifest.FileEntry>,
    private val dir: File,
    private val store: ModelStore?,
    /** SHA-256 of the model's tokens.txt: the table must have been built for the same vocabulary. */
    private val tokensSha256: String,
    /** SDK 4.0: whether the Core has the table in its device form (installed with the model); null: a plain file. */
    private val installed: (() -> Boolean)? = null,
    /** SDK 4.0: the open model's table (the Core reads it at the first lookup, R3); null: none. */
    private val table: (() -> ReferenceTable)? = null,
    /** SDK 4.1.0: the install's stored packs and their fetch (43.4); null: none. */
    private val packs: ReferencePacks? = null,
    /** The pack the signed config in force names, or null. */
    private val named: () -> ReferencePackSpec? = { null },
) {
    private val lock = Any()

    /** The pack opened with every section (43.4.3), kept until the model closes. */
    private var packAll: OpenPack? = null

    /** The pack opened for its units only (a build that ships no table of its own). */
    private var packUnits: OpenPack? = null

    @Volatile private var closed = false

    private fun inPlace(): Boolean = installed?.invoke() ?: files.all { e ->
        val f = File(dir, e.localPath)
        if (store != null) store.downloader.isInPlace(e) else f.isFile && f.length() == e.localSize
    }

    /** 43.4.1: the pack in force: the named one when it is stored (and for the model's tokens), else a stored pack with the
     *  model's tokens; null: none. */
    private fun packInForce(): File? {
        val p = packs ?: return null
        val n = named()
        if (n != null && n.tokensSha256 == tokensSha256) p.stored(n)?.let { return it }
        return p.storedFor(tokensSha256)
    }

    /**
     * Whether the reference data is on this device, so that [fetch] has nothing to do. SDK 4.1.0 (43.4.1, amended
     * 2026-12-05): the pack in force for the model is stored (the named pack when it names the model's tokens, else a
     * stored pack with the model's tokens, as while the config names a new build's pack); or the config names no pack and
     * the build's own file is here.
     */
    public val isDownloaded: Boolean get() {
        val n = named()
        val p = packs
        if (p != null) {
            if (n != null && n.tokensSha256 == tokensSha256) return p.stored(n) != null
            if (p.storedFor(tokensSha256) != null) return true
            if (n != null) return false
        }
        if (files.isEmpty()) return false
        return inPlace()
    }

    /**
     * Downloads and verifies the reference data, once; a no-op when it is on the device. Without a connection, or
     * when the download fails, the error is `reference_missing`. SDK 4.0: the model brings its reference data with it
     * when it opens, so this is a no-op then; one fetched later is ready from the next `client.model()`.
     *
     * SDK 4.1.0: when the signed config names a pack, the pack (once per install; with it stored no
     * request is made). A failure is `reference_missing` whose `errorCause.errorCode` is `pack_download` (its bytes could
     * not be had) or `pack_mismatch` (they did not check, or the pack is for another model's tokens); nothing is stored
     * then, and the pack in force is unchanged. When the config names no pack, the build's own reference file, as before.
     */
    public suspend fun fetch(): Unit = guard { fetchIn() }

    private suspend fun fetchIn() {
        val n = named()
        val p = packs
        if (n != null && p != null) {
            if (n.tokensSha256 != tokensSha256) {
                // 43.4.2 (amended 2026-12-05): the named pack is for other tokens (a new build's, pending under section 44):
                // nothing is fetched; a stored pack with the model's tokens is all this model reads
                if (p.storedFor(tokensSha256) != null) return
                throw ReferencePacks.failure("pack_mismatch", "verify", "incompatible", null)
            }
            if (p.stored(n) != null) return
            // the caller's cancellation ends the wait for another fetch and a download that
            // runs (its read aborted at once), not only the Client's close
            coroutineScope {
                val call = Cancellation()
                val watch = launch { try { awaitCancellation() } finally { call.cancel() } }
                try {
                    runInterruptible(Dispatchers.IO) { p.fetch(n, call) }
                } finally {
                    watch.cancel()
                }
            }
            return
        }
        if (files.isEmpty()) {
            if (p?.storedFor(tokensSha256) != null) return
            throw ReferencePacks.failure("pack_mismatch", "verify", "missing", null)
        }
        if (inPlace()) return
        // the config names no pack and a stored pack with the model's tokens is in force: on the device already (43.4.1,
        // isDownloaded agrees), and units() reads it
        if (p?.storedFor(tokensSha256) != null) return
        val s = store ?: throw RecognizerException.ReferenceMissing()
        try {
            runInterruptible(Dispatchers.IO) { for (e in files) s.downloader.fetch(e) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the system does not let the app use the network: that, not a missing file, is what to fix
            if (e.cause is NetworkNotPermitted) throw RecognizerException.NetworkNotPermitted(e)
            // Quran Lab refused the key or the app (SPEC 15.3, 15.4): that refusal, with its fix
            if (e is TajweedError && (e.code == "invalid_key" || e.code == "server_rejected")) throw e
            throw RecognizerException.ReferenceMissing(e)
        }
    }

    private fun open(): ReferenceTable = synchronized(lock) {
        // 43.4.3 (amended 2026-12-05): whenever the build's own table is not on the device (a build that ships none, or one
        // whose optional reference file was never fetched), the pack in force with the model's tokens (no lease, no key,
        // offline)
        if (files.isEmpty() || (!inPlace() && packInForce() != null)) {
            val pack = packAll ?: packUnits ?: openPack(all = false).also { packUnits = it }
            return ReferenceTable { surah, ayah -> pack.units(surah, ayah) }
        }
        if (!inPlace()) throw RecognizerException.ReferenceMissing()
        table?.invoke() ?: throw RecognizerException.ReferenceMissing(IllegalStateException("no reader for this build's reference data"))
    }

    /** 43.7: the pack in force opened, or why there is none: the named pack not stored yet (`pack_download`), none named
     *  and none stored, or one for other tokens (`pack_mismatch`). */
    private fun openPack(all: Boolean): OpenPack {
        if (closed) throw RecognizerException.SessionClosed()
        val f = packInForce()
        if (f == null) {
            val n = named()
            if (n != null && n.tokensSha256 != tokensSha256) throw ReferencePacks.failure("pack_mismatch", "verify", "incompatible", null)
            if (n != null) throw ReferencePacks.failure("pack_download", "verify", "missing", null)
            throw ReferencePacks.failure("pack_mismatch", "verify", "missing", null)
        }
        return OpenPack.open(f, all)
    }

    /** The pack in force with every section, opened at the first call and kept until the model closes. */
    private fun records(): OpenPack = synchronized(lock) {
        packAll ?: openPack(all = true).also { packAll = it }
    }

    /**
     * The expected units of an ayah, exactly as the table has them: the token ids in reading order, with the word
     * bar (`model.tokens.wordBar`) between words, in the continuing form (the first word as at the start of a
     * recitation, the last in its pausal form). Names: `model.tokens.name(id)`. Before [fetch] the error is
     * `reference_missing`; a surah or ayah the Quran does not have is `invalid_argument`.
     */
    public fun units(surah: Int, ayah: Int): IntArray = guard {
        Quran.check(surah, ayah, ayah)
        open().units(surah, ayah)?.first
            ?: throw RecognizerException.InvalidAppOption("surah, ayah", "$surah:$ayah is not in the reference data")
    }

    /**
     * SDK 4.1.0: the ayah's phonetic words, in order: each word's units in the canonical reading, what
     * the reference expects at each unit, its madd entries and every legal form. Read from the pack in force; the errors
     * are those of [units] (`reference_missing` names the pack's failure in `errorCause`).
     */
    public fun words(surah: Int, ayah: Int): List<TajweedReferenceWord> = guard { ayah(surah, ayah).words }

    /** SDK 4.1.0: the forms read in wasl across the ayah's two boundaries. */
    public fun crossAyah(surah: Int, ayah: Int): TajweedReferenceCrossAyah = guard { ayah(surah, ayah).crossAyah }

    /** SDK 4.1.0: the khilaf (wajh) names the pack uses, in id order. */
    public fun names(): List<String> = guard { records().names() }

    private fun ayah(surah: Int, ayah: Int): ReferenceRecords.Ayah {
        Quran.check(surah, ayah, ayah)
        return records().ayah(surah, ayah)
            ?: throw RecognizerException.InvalidAppOption("surah, ayah", "$surah:$ayah is not in the reference data")
    }

    /** The word (0-based) of each unit of [units], as the table has it (a word bar belongs to the word before it). */
    internal fun wordOfUnit(surah: Int, ayah: Int): IntArray? = open().units(surah, ayah)?.second

    internal fun close() = synchronized(lock) {
        closed = true
        packAll?.close()
        packUnits?.close()
        packAll = null
        packUnits = null
    }
}

/** A reference table's lookup: the ayah's unit ids and, per unit, its word (0-based); null for an ayah it does not have. */
internal fun interface ReferenceTable {
    fun units(surah: Int, ayah: Int): Pair<IntArray, IntArray>?
}

/** The ayah counts of the 114 surahs, for validating a surah and ayah range an app passes in. */
internal object Quran {
    val AYAHS = intArrayOf(
        7, 286, 200, 176, 120, 165, 206, 75, 129, 109, 123, 111, 43, 52, 99, 128, 111, 110, 98, 135, 112, 78, 118, 64, 77, 227, 93, 88, 69,
        60, 34, 30, 73, 54, 45, 83, 182, 88, 75, 85, 54, 53, 89, 59, 37, 35, 38, 29, 18, 45, 60, 49, 62, 55, 78, 96, 29, 22, 24, 13, 14, 11,
        11, 18, 12, 12, 30, 52, 52, 44, 28, 28, 20, 56, 40, 31, 50, 40, 46, 42, 29, 19, 36, 25, 22, 17, 19, 26, 30, 20, 15, 21, 11, 8, 8, 19,
        5, 8, 8, 11, 11, 8, 3, 9, 5, 4, 7, 3, 6, 3, 5, 4, 5, 6,
    )

    /** Throws `invalid_argument` unless 1 <= surah <= 114 and 1 <= ayahFrom <= ayahTo <= the surah's ayah count. */
    fun check(surah: Int, ayahFrom: Int, ayahTo: Int) {
        if (surah !in 1..114) throw RecognizerException.InvalidAppOption("surah", "$surah is not 1..114")
        val n = AYAHS[surah - 1]
        if (ayahFrom < 1 || ayahTo < ayahFrom || ayahTo > n) {
            throw RecognizerException.InvalidAppOption("ayah", "$ayahFrom..$ayahTo is not inside surah $surah (1..$n)")
        }
    }

    /** SDK 4.1.0 (ANALYTICS_40 22.7.2 item 4): whether [first]..[last] of [surah] is a range of this table (Hafs). */
    fun inTable(surah: Int, first: Int, last: Int): Boolean = surah in 1..114 && first >= 1 && first <= last && last <= AYAHS[surah - 1]
}
