package ai.quranlab.tajweedformer

/*
 * SDK 4.1.0, contract section 43 (REFERENCE_FULL.md 43.5, 43.6): the whole reference data of an ayah, read from the
 * public pack by the engine's open reader. Data for the app's own judge: the SDK never aligns these records with a take
 * and never compares them with what was heard.
 */

/** A madd entry's class (43.5.1). */
public enum class TajweedMaddClass {
    /** Tabee'i, badal, ewad: 2 counts. */
    FIXED2,
    MUTTASIL,
    /** Munfasil, aared, silah kubra. */
    FREE,
    LAZIM,
    /** A leen or ghunna length riding on a consonant, not on the madd ladder. */
    CONSONANT_LENGTH,
}

/** Whether a madd entry's length is fixed or free (43.5.1). */
public enum class TajweedMaddKind { FIXED, FREE }

/** How a form begins: after a stop or at the start (`IBTIDA`), or continuing a reading (`WASL`). */
public enum class TajweedFormStart { IBTIDA, WASL }

/** How a form ends: a stop follows (`WAQF`), or the reading goes on (`WASL`). */
public enum class TajweedFormEnd { WAQF, WASL }

/** A form's mode: `PLAIN` exactly when it ends in wasl; at a stop `SUKUN`, `RAWM` or `ISHMAM`. */
public enum class TajweedFormMode { PLAIN, SUKUN, RAWM, ISHMAM }

/**
 * What the reference expects at one unit of a word (the token flags of the table, decoded). Each class is the index of
 * the head of the same name, so a judge compares them with the heads directly.
 */
public class TajweedReferenceUnitFlags internal constructor(
    /** A shadda: the unit is the single consonant, held. */
    public val geminate: Boolean,
    /** A qalqalah site of the release check: b, j, d, T or q with no vowel after it. */
    public val qalqalahSite: Boolean,
    /** 0 none, 1 sughra, 2 kubra (`attr_qalqalah`). */
    public val qalqalah: Int,
    /** 0 none, 1 plain, 2 mushaddadah, 3 ikhfa, 4 idgham with ghunna (`attr_ghunna`). */
    public val ghunna: Int,
    /** 0 thin, 1 heavy, 2 low heavy (`attr_tafkheem`). */
    public val tafkheem: Int,
) {
    override fun toString(): String = "TajweedReferenceUnitFlags(geminate=$geminate, qalqalahSite=$qalqalahSite, qalqalah=$qalqalah, ghunna=$ghunna, tafkheem=$tafkheem)"
}

/** One madd entry of a word: the counts its length may have. */
public class TajweedReferenceMadd internal constructor(
    /** The index in the word's `units`. */
    public val unit: Int,
    public val maddClass: TajweedMaddClass,
    public val kind: TajweedMaddKind,
    /** The counts the rules allow, ascending, each 0 to 7. */
    public val allowed: IntArray,
    /** The counts a judge accepts, ascending; it may hold counts [allowed] does not. */
    public val accepted: IntArray,
    /** The count of the canonical reading. */
    public val canonical: Int,
    /** The unit is a long vowel on a madd letter: the madd ladder applies only to these. */
    public val maddLetter: Boolean,
) {
    override fun toString(): String = "TajweedReferenceMadd(unit=$unit, maddClass=$maddClass, kind=$kind, canonical=$canonical)"
}

/** One legal form of a word: its units (no word bar) under its boundary states. */
public class TajweedReferenceForm internal constructor(
    public val start: TajweedFormStart,
    public val end: TajweedFormEnd,
    public val mode: TajweedFormMode,
    /** The form is read in wasl across the ayah's boundary. */
    public val crossAyah: Boolean,
    /** The khilaf reading the form belongs to (one of `names()`), or null. */
    public val wajh: String?,
    public val units: IntArray,
) {
    override fun toString(): String = "TajweedReferenceForm($start, $end, $mode, crossAyah=$crossAyah, wajh=$wajh, ${units.size} units)"
}

/** One phonetic word of an ayah, as `units()` numbers them. */
public class TajweedReferenceWord internal constructor(
    /** The 0-based word. */
    public val index: Int,
    /** The index in `units()` of the word's first unit. */
    public val offset: Int,
    /** The word's units in the canonical reading, no word bar. */
    public val units: IntArray,
    /** What the reference expects at each unit, one per unit. */
    public val flags: List<TajweedReferenceUnitFlags>,
    /** The word's madd entries, in unit order. */
    public val madd: List<TajweedReferenceMadd>,
    /** Every legal form of the word, in the table's order, cross-ayah forms last. */
    public val forms: List<TajweedReferenceForm>,
    /** A stop may follow this word (false between the letter names of a muqatta'at word). */
    public val stoppableAfter: Boolean,
) {
    override fun toString(): String = "TajweedReferenceWord(index=$index, offset=$offset, ${units.size} units, ${forms.size} forms)"
}

/** The forms read in wasl across an ayah's two boundaries. */
public class TajweedReferenceCrossAyah internal constructor(
    /** The first word's forms read on from the previous ayah (empty for the first ayah of a surah). */
    public val previous: List<TajweedReferenceForm>,
    /** The last word's forms read on into the next ayah (empty for the last ayah of a surah). */
    public val next: List<TajweedReferenceForm>,
) {
    override fun toString(): String = "TajweedReferenceCrossAyah(${previous.size} previous, ${next.size} next)"
}

/**
 * The records of an ayah from the canonical JSON the reader writes (43.5.4, `zf_tajweed_reference_ayah_json`), and back:
 * [canonical] writes exactly those bytes, which the tests compare with the vectors.
 */
internal object ReferenceRecords {
    class Ayah(val surah: Int, val ayah: Int, val words: List<TajweedReferenceWord>, val crossAyah: TajweedReferenceCrossAyah)

    @Suppress("UNCHECKED_CAST")
    fun parse(json: String): Ayah {
        val o = Json.parse(json) as Map<String, Any?>
        val c = o["crossAyah"] as Map<String, Any?>
        return Ayah(int(o["surah"]), int(o["ayah"]), (o["words"] as List<Map<String, Any?>>).map(::word),
            TajweedReferenceCrossAyah((c["previous"] as List<Map<String, Any?>>).map(::form), (c["next"] as List<Map<String, Any?>>).map(::form)))
    }

    private fun int(v: Any?): Int = (v as Double).toInt()

    @Suppress("UNCHECKED_CAST")
    private fun ints(v: Any?): IntArray = (v as List<Double>).map { it.toInt() }.toIntArray()

    @Suppress("UNCHECKED_CAST")
    private fun word(w: Map<String, Any?>) = TajweedReferenceWord(int(w["index"]), int(w["offset"]), ints(w["units"]),
        (w["flags"] as List<Map<String, Any?>>).map { f ->
            TajweedReferenceUnitFlags(f["geminate"] == true, f["qalqalahSite"] == true, int(f["qalqalah"]), int(f["ghunna"]), int(f["tafkheem"]))
        },
        (w["madd"] as List<Map<String, Any?>>).map { m ->
            TajweedReferenceMadd(int(m["unit"]), maddClass(m["maddClass"] as String), if (m["kind"] == "free") TajweedMaddKind.FREE else TajweedMaddKind.FIXED,
                ints(m["allowed"]), ints(m["accepted"]), int(m["canonical"]), m["maddLetter"] == true)
        },
        (w["forms"] as List<Map<String, Any?>>).map(::form), w["stoppableAfter"] == true)

    private fun form(f: Map<String, Any?>) = TajweedReferenceForm(
        if (f["start"] == "ibtida") TajweedFormStart.IBTIDA else TajweedFormStart.WASL,
        if (f["end"] == "waqf") TajweedFormEnd.WAQF else TajweedFormEnd.WASL,
        TajweedFormMode.valueOf((f["mode"] as String).uppercase()), f["crossAyah"] == true, f["wajh"] as String?, ints(f["units"]))

    private fun maddClass(s: String): TajweedMaddClass = when (s) {
        "fixed2" -> TajweedMaddClass.FIXED2
        "muttasil" -> TajweedMaddClass.MUTTASIL
        "free" -> TajweedMaddClass.FREE
        "lazim" -> TajweedMaddClass.LAZIM
        "consonant_length" -> TajweedMaddClass.CONSONANT_LENGTH
        else -> throw IllegalArgumentException("madd class $s")
    }

    /** The JSON spelling of each enum (43.5.4). */
    fun spell(c: TajweedMaddClass): String = if (c == TajweedMaddClass.CONSONANT_LENGTH) "consonant_length" else c.name.lowercase()

    /** 43.5.4: the record of an ayah, keys in the tables' order, no whitespace, no escapes. */
    fun canonical(surah: Int, ayah: Int, words: List<TajweedReferenceWord>, cross: TajweedReferenceCrossAyah): String {
        val b = StringBuilder()
        b.append("{\"surah\":").append(surah).append(",\"ayah\":").append(ayah).append(",\"words\":[")
        words.forEachIndexed { i, w -> if (i > 0) b.append(','); word(b, w) }
        b.append("],\"crossAyah\":{\"previous\":[")
        cross.previous.forEachIndexed { i, f -> if (i > 0) b.append(','); form(b, f) }
        b.append("],\"next\":[")
        cross.next.forEachIndexed { i, f -> if (i > 0) b.append(','); form(b, f) }
        return b.append("]}}").toString()
    }

    private fun ints(b: StringBuilder, a: IntArray) {
        b.append('[')
        a.forEachIndexed { i, v -> if (i > 0) b.append(','); b.append(v) }
        b.append(']')
    }

    private fun word(b: StringBuilder, w: TajweedReferenceWord) {
        b.append("{\"index\":").append(w.index).append(",\"offset\":").append(w.offset).append(",\"units\":")
        ints(b, w.units)
        b.append(",\"flags\":[")
        w.flags.forEachIndexed { i, f ->
            if (i > 0) b.append(',')
            b.append("{\"geminate\":").append(f.geminate).append(",\"qalqalahSite\":").append(f.qalqalahSite).append(",\"qalqalah\":").append(f.qalqalah)
                .append(",\"ghunna\":").append(f.ghunna).append(",\"tafkheem\":").append(f.tafkheem).append('}')
        }
        b.append("],\"madd\":[")
        w.madd.forEachIndexed { i, m ->
            if (i > 0) b.append(',')
            b.append("{\"unit\":").append(m.unit).append(",\"maddClass\":\"").append(spell(m.maddClass)).append("\",\"kind\":\"").append(m.kind.name.lowercase())
                .append("\",\"allowed\":")
            ints(b, m.allowed)
            b.append(",\"accepted\":")
            ints(b, m.accepted)
            b.append(",\"canonical\":").append(m.canonical).append(",\"maddLetter\":").append(m.maddLetter).append('}')
        }
        b.append("],\"forms\":[")
        w.forms.forEachIndexed { i, f -> if (i > 0) b.append(','); form(b, f) }
        b.append("],\"stoppableAfter\":").append(w.stoppableAfter).append('}')
    }

    private fun form(b: StringBuilder, f: TajweedReferenceForm) {
        b.append("{\"start\":\"").append(f.start.name.lowercase()).append("\",\"end\":\"").append(f.end.name.lowercase()).append("\",\"mode\":\"")
            .append(f.mode.name.lowercase()).append("\",\"crossAyah\":").append(f.crossAyah).append(",\"wajh\":")
        if (f.wajh == null) b.append("null") else b.append('"').append(f.wajh).append('"')
        b.append(",\"units\":")
        ints(b, f.units)
        b.append('}')
    }
}
