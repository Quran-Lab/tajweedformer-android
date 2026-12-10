package ai.quranlab.tajweedformer.sharing

import ai.quranlab.tajweedformer.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The consent state of recitation sharing, the same in every SDK. SDK 4.0 asks as SHARE_ASK_40 (section 20) says,
 * through [decide] ([ShareAsk]): never in the install's first 24 hours or before its third completed session, at a
 * good moment (a minute of recitation in this app session), at most once per app session and per calendar day, at
 * most 3 times per install ever ([asks], the asks that went on screen), each re-ask (a small card) at least 14 days
 * and 7 sessions after the first, then 30 days and 10 sessions after the second; a yes ends asking for good,
 * whatever deck, wording or SDK version comes later, and so does turning sharing off in the settings. Afterwards
 * only the settings switch turns sharing on or off.
 *
 * A grant keeps the consent version (and for the app's own wording its text hash) in force at the moment
 * of agreement; every shared session carries that version. Persisted as
 * `{"v":1,"consent","asks","lastAskSession","sessions","thanked","decidedAt","consentVersion","consentTextSha256",
 * "changes","deletedBelow","deletionUnfinished","installedAt","lastAskAt","lastAskDay"}` (the last three SDK 4.0's, 20.4).
 * The 2.0.0 file is the same without `consentTextSha256` and with `updateAsked` (read and dropped); its
 * `asks` carries over, and a 2.0.0 grant without a version reads as [LEGACY_CONSENT_VERSION].
 *
 * A file SDK 3.x wrote also has `guardian` (after `consentTextSha256`). SDK 4.0 has one sheet for every app (contract
 * section 26): it never reads that field, and writes it back as it found it ([passThrough]), so a grant 3.x recorded
 * is a grant like any other and stays one: no ask, sharing goes on.
 */
internal class ConsentState internal constructor(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    enum class Consent(val key: String) { UNKNOWN("unknown"), GRANTED("granted"), DECLINED("declined"), FINAL("final") }

    /** Which sheet to show: the first ask, or a re-ask after "Not now". */
    enum class Variant {
        FIRST,
        REASK,
        /** Never returned since 2.0.1: a learner who said yes is not asked again when the deck or the wording changes. */
        @Deprecated("Never returned since 2.0.1: a yes persists across decks, wording and SDK upgrades.")
        UPDATE,
    }

    /** [granted] as it changes: set by [consent]'s setter, in the same synchronized step as the change (SDK 4.1.2). */
    private val grantedNow = MutableStateFlow(false)

    /**
     * [granted] as a flow (SDK 4.1.2): its value is always [granted], and it changes with every change of [consent],
     * whoever makes it (the sheet's answer, the settings switch, a deletion, the ask's own decisions, the file read).
     */
    val grantedFlow: StateFlow<Boolean> = grantedNow.asStateFlow()

    var consent = Consent.UNKNOWN
        private set(value) {
            field = value
            grantedNow.value = value == Consent.GRANTED
        }
    var asks = 0; private set
    var lastAskSession = 0; private set
    var sessions = 0; private set
    /** SDK 4.0 (SHARE_ASK_40 20.4): the first launch with 4.0 or later (unix ms), the last ask on screen and its day. */
    var installedAt: Long? = null; private set
    var lastAskAt: Long? = null; private set
    var lastAskDay: Long? = null; private set
    /** This app session's part (20.4): in memory only. */
    var app = ShareAsk.App(); private set
    var thanked = false; private set
    var decidedAt: Long? = null; private set
    var consentVersion: String? = null; private set
    /** The SHA-256 of the app's own wording the learner agreed to ([SharingCopy.consentTextSha256]); null for the deck's. */
    var consentTextSha256: String? = null; private set

    /**
     * The `guardian` field of a file SDK 3.x wrote, exactly as read: never
     * read for anything, written back unchanged in its place; absent from a file 4.0 started.
     */
    private var passThrough: Map<String, Any?> = emptyMap()

    /**
     * How often the learner's answer changed between a yes and not a yes (SPEC 11.7): counted up when sharing goes
     * off, when a deletion is accepted, and when sharing comes on. Saved in the same write as the answer. Every
     * recording carries the count of its creation, so one made before a no is known as such after any restart.
     */
    @Volatile var changes = 0; private set

    /** The count at the last accepted "delete what I shared": whatever carries a lower one goes, its status too. */
    @Volatile var deletedBelow = 0; private set

    /** An accepted deletion is saved and its work on the device (the queue, the take count, the contributor) is not known to be done. */
    @Volatile var deletionUnfinished = false; private set

    /** "Delete what I shared" is asking the server ([deletionAsked]): whatever is written meanwhile already says no. */
    private var asking = false

    init { load() }

    val granted: Boolean get() = consent == Consent.GRANTED

    @Synchronized
    private fun load() {
        val o = ShareFiles.readJson(file) ?: return
        consent = Consent.values().firstOrNull { it.key == o["consent"] } ?: Consent.UNKNOWN
        asks = (o["asks"] as? Double)?.toInt() ?: 0
        lastAskSession = (o["lastAskSession"] as? Double)?.toInt() ?: 0
        sessions = (o["sessions"] as? Double)?.toInt() ?: 0
        thanked = o["thanked"] as? Boolean ?: false
        decidedAt = (o["decidedAt"] as? Double)?.toLong()
        consentVersion = o["consentVersion"] as? String
        consentTextSha256 = o["consentTextSha256"] as? String
        passThrough = if (o.containsKey(GUARDIAN_3X)) mapOf(GUARDIAN_3X to o[GUARDIAN_3X]) else emptyMap()
        installedAt = ShareAsk.integral(o["installedAt"])
        lastAskAt = ShareAsk.integral(o["lastAskAt"])
        lastAskDay = ShareAsk.integral(o["lastAskDay"])
        // a state from before 3.0.1 has no count: 0, as the recordings made then
        changes = (o["changes"] as? Double)?.toInt() ?: 0
        deletedBelow = (o["deletedBelow"] as? Double)?.toInt() ?: 0
        deletionUnfinished = o["deletionUnfinished"] as? Boolean ?: false
        // 2.0.0 recorded the deck version at every grant; a grant without one is read as 2.0.0's bundled deck
        if (consent == Consent.GRANTED && consentVersion == null) consentVersion = LEGACY_CONSENT_VERSION
    }

    /**
     * The device is behind the state in force: the last write failed (a full disk, a storage that refuses). The
     * state in force is the one in this process; every later change writes the whole state again, and [store] tries.
     */
    @Volatile var unsaved = false; private set

    /**
     * Stores the state. A write that fails changes nothing of the state in force and is not thrown at the learner's
     * tap: [unsaved] says so and the write is tried again at the next change of the state at the latest.
     */
    @Synchronized
    private fun save(): Boolean = try {
        write()
        unsaved = false
        true
    } catch (_: Exception) {
        unsaved = true
        false
    }

    /** The state is stored when the last write failed: tried again now. True when the device has the state in force. */
    @Synchronized
    fun store(): Boolean = if (unsaved) save() else true

    @Synchronized
    private fun write() {
        file.parentFile?.mkdirs()
        val o = linkedMapOf<String, Any?>("v" to 1, "consent" to consent.key, "asks" to asks, "lastAskSession" to lastAskSession,
            "sessions" to sessions, "thanked" to thanked, "decidedAt" to decidedAt, "consentVersion" to consentVersion,
            "consentTextSha256" to consentTextSha256)
        o.putAll(passThrough)
        o.putAll(linkedMapOf("changes" to changes, "deletedBelow" to deletedBelow, "deletionUnfinished" to deletionUnfinished,
            "installedAt" to installedAt, "lastAskAt" to lastAskAt, "lastAskDay" to lastAskDay))
        if (asking) {
            // the server is being asked to delete: a process that ends before its answer finds sharing off and every
            // recording from before it, because the file says so already. This process goes on as it was.
            o["consent"] = Consent.FINAL.key
            o["decidedAt"] = clock() / 1000
            o["changes"] = changes + 1
        }
        ShareFiles.writeJson(file, o)
    }

    /**
     * "Delete what I shared" is about to ask the server (SPEC 11.7, R5: the change of consent is on the device before
     * anything else is done about it). Until [afterDeletion] or [deletionRefused], everything this writes says that
     * sharing is off, one count on. Nothing changes in this process: the learner and the app see sharing as it was
     * while the server is asked.
     *
     * False when the device could not store it (a full disk, a storage that refuses the write). The server is asked
     * all the same (the learner's wish to have their recordings deleted outranks the order of a local write), and
     * nothing is left behind that a later write would store: the off is stored when the server took the deletion,
     * by [afterDeletion], by [deletionFinished], or by the next write that succeeds.
     */
    @Synchronized
    fun deletionAsked(): Boolean {
        asking = true
        return try {
            write()
            true
        } catch (_: Exception) {
            asking = false
            false
        }
    }

    /**
     * The server did not take the deletion: the earlier state is written back, as if nothing had been asked. When
     * that write fails, the earlier state is still what this process has and what its next write stores.
     */
    @Synchronized
    fun deletionRefused() {
        asking = false
        save()
    }

    /**
     * SDK 4.0's ask (SHARE_ASK_40 20.5): [event] through [ShareAsk.decide] on the stored state and this app session's
     * part; the new state kept (and written when a stored field changed). A "Not now" the decision makes by itself (a
     * card dismissed by a take start or taken back) is stored as [decline] stores it; a yes is stored by [grant] (the
     * version agreed to), never by the decision alone.
     */
    @Synchronized
    fun decide(event: ShareAsk.Event, config: Any?, now: ShareAsk.Now): ShareAsk.Decision {
        val before = ShareAsk.State(consent.key, asks, sessions, lastAskSession, installedAt, lastAskAt, lastAskDay, app)
        val d = ShareAsk.decide(before, event, config, now)
        val s = d.state
        val stored = s.copy(app = ShareAsk.App()) != before.copy(app = ShareAsk.App()) ||
            installedAt == null // the first launch with 4.0: its time is stored at once
        asks = s.asks
        sessions = s.sessions
        lastAskSession = s.lastAskSession
        installedAt = s.installedAt
        lastAskAt = s.lastAskAt
        lastAskDay = s.lastAskDay
        app = s.app
        if (s.consent != consent.key && (s.consent == Consent.DECLINED.key || s.consent == Consent.FINAL.key)) {
            consent = Consent.values().first { it.key == s.consent }
            decidedAt = clock() / 1000
        }
        if (stored) save()
        return d
    }

    /** The ask in hand (20.4), or null. */
    val askInHand: ShareAsk.Ask? get() = app.ask

    /**
     * The primary button: shared from now on, under [consentVersionNow] (a `custom-` version with the
     * [textSha256] of the app's own wording), the version every shared session carries from then on, whatever
     * deck or wording comes later.
     */
    @Synchronized
    @JvmOverloads
    fun grant(consentVersionNow: String, textSha256: String? = null) {
        // sharing comes on from a no or from no answer: whatever is on disk now is from before
        if (consent != Consent.GRANTED) changes++
        consent = Consent.GRANTED
        decidedAt = clock() / 1000
        consentVersion = consentVersionNow
        consentTextSha256 = textSha256
        save()
    }

    /**
     * The settings switch: on = granted under the version in force now (already on: the version agreed to
     * stays), off = final (never asked again; only the switch turns it on again).
     */
    @Synchronized
    @JvmOverloads
    fun setFromSettings(on: Boolean, consentVersionNow: String, textSha256: String? = null) {
        if (on && consent == Consent.GRANTED) {
            save()
            return
        }
        if (on) grant(consentVersionNow, textSha256) else {
            consent = Consent.FINAL
            decidedAt = clock() / 1000
            // in the same write as the no: every recording made so far is from before it
            changes++
            save()
        }
    }

    /** The thank-you shows once, after the first session uploaded while granted. Returns true the one time it should. */
    @Synchronized
    fun takeThanks(): Boolean {
        if (thanked || consent != Consent.GRANTED) return false
        thanked = true
        save()
        return true
    }

    /**
     * The server accepted "Delete what I shared": off, and a new contributor if the learner shares again. One write,
     * made before the device deletes anything: the no, the count (everything on the device is from before it, the
     * status of what was shared too) and the mark that the device's part is still to do ([deletionFinished]). The
     * count is the one [deletionAsked] already wrote.
     *
     * The state in this process is set first, whatever becomes of the write: sharing is off from here on, and every
     * later write stores it. A write that fails does not stop the deletion: the server took it.
     */
    @Synchronized
    fun afterDeletion() {
        asking = false
        consent = Consent.FINAL
        decidedAt = clock() / 1000
        thanked = false
        changes++
        deletedBelow = changes
        deletionUnfinished = true
        save()
    }

    /**
     * The device's part of an accepted deletion is done: the queue, the take count, the contributor. This is the
     * write after the queue was deleted: where the off could not be stored before (a full disk), it may be now that
     * the queue's files are gone. When it fails too, the next write that succeeds stores the off.
     */
    @Synchronized
    fun deletionFinished() {
        deletionUnfinished = false
        save()
    }

    companion object {
        /** The sheet is shown at most this many times per install, ever ([ShareAsk.HARD_MAX_ASKS]; the config may lower it). */
        const val MAX_ASKS = ShareAsk.HARD_MAX_ASKS

        /** The consent version of the deck SDK 2.0.0 bundled, for a 2.0.0 grant stored without one. */
        const val LEGACY_CONSENT_VERSION = "share-2026-11-07"

        /** The field of a 3.x state that 4.0 passes through unread ([passThrough]). */
        private const val GUARDIAN_3X = "guardian"
    }
}

/**
 * The copy deck (`quranlab.sharing-copy/1`): every string the sharing sheet, the thank-you, the settings
 * and the deletion show, per language, bundled byte for byte in the SDK (`sharing_copy/<lang>.json`).
 * [consentVersion] is sent with every shared session.
 *
 * With the app's own wording ([Sharing.setWording], [withWording]) the copy shows the app's strings, and
 * [consentVersion] is `custom-<24 hex>`, derived from the wording ([ConsentWording]); [consentTextSha256]
 * and [consentText] are its hash and canonical text.
 */
internal class SharingCopy private constructor(
    val lang: String,
    val version: String,
    /** The version the learner agrees to: the deck's, or `custom-<24 hex>` under the app's own wording. */
    val consentVersion: String,
    /** 0 since deck 2026-11-07.2 (deletion is immediate); older decks filled `{days}` with it. */
    val deleteDays: Int,
    /** `rtl` for Arabic and Urdu: lay the sheet out in this direction. */
    val rtl: Boolean,
    private val strings: Map<String, String>,
    private val minutes: Map<String, String>,
    /** The hadith line's source was verified (sunnah.com, Sahih Muslim 1631). */
    val hadithVerified: Boolean,
    /** `immediate` (the deck's `delete_timing`), or null for a deck without it. */
    val deleteTiming: String?,
    /** The deck's own consent version (the base a custom wording's version is derived from). */
    val deckConsentVersion: String,
    /** The app's own wording applied to this copy (key to text), empty for the deck's. */
    val wording: Map<String, String>,
) {
    /** A string of the deck (or the app's wording for it); [ENGLISH]'s when this language lacks it. */
    operator fun get(key: String): String = strings[key] ?: (if (this !== ENGLISH) ENGLISH.strings[key] else null) ?: ""

    /**
     * The deck itself has the re-ask card's three lines (SHARE_ASK_40 20.7; every deck from 2026-11-15.1, or the app's
     * wording), not through English's: a deck without them shows the 3.x re-ask sheet in its own language (20.6), as
     * the Apple and C SDKs read it.
     */
    val hasCard: Boolean get() = ConsentWording.CARD_KEYS.all { !strings[it].isNullOrEmpty() }

    /** The hadith line, or null when the deck has no verified wording. */
    val hadith: String? get() = if (hadithVerified) strings["sheet.hadith"]?.takeIf { it.isNotEmpty() } else null

    val hadithRef: String? get() = if (hadith != null) strings["sheet.hadith_ref"] else null

    /** `delete.confirm` and `delete.done`; decks before 2026-11-07.2 had a `{days}` placeholder, filled here. */
    fun deletion(key: String): String = get(key).replace("{days}", deleteDays.toString())

    /** `impact.minutes` for [n] whole minutes, in this language's plural form. */
    fun impactMinutes(n: Long): String {
        val form = minutes[plural(lang, n)] ?: minutes["other"] ?: ENGLISH.minutes["other"] ?: ""
        return form.replace("{minutes}", java.text.NumberFormat.getIntegerInstance(java.util.Locale(lang)).format(n))
    }

    /** SHA-256 (lower-case hex) of the canonical text of the app's wording, or null for the deck's own. */
    val consentTextSha256: String? by lazy { if (wording.isEmpty()) null else ConsentWording.sha256(deckConsentVersion, wording) }

    /** The canonical text the hash is computed over (to send to Quran Lab for review), or null for the deck's own. */
    val consentText: String? get() = if (wording.isEmpty()) null else ConsentWording.canonical(deckConsentVersion, wording)

    /**
     * This copy with the app's own wording (key to text; empty: the deck's own). Keys are the deck's
     * ([ConsentWording.KEYS]); an unknown key or an empty or blank text throws [IllegalArgumentException].
     */
    fun withWording(overrides: Map<String, String>): SharingCopy {
        val w = ConsentWording.validate(overrides)
        if (w.isEmpty()) return if (wording.isEmpty()) this else bundledOrEnglish(lang)
        val s = LinkedHashMap(baseStrings())
        val m = LinkedHashMap(baseMinutes())
        for ((k, v) in w) {
            if (k.startsWith(ConsentWording.MINUTES)) m[k.removePrefix(ConsentWording.MINUTES)] = v else s[k] = v
        }
        return SharingCopy(lang, version, ConsentWording.version(deckConsentVersion, w), deleteDays, rtl, s, m, hadithVerified, deleteTiming,
            deckConsentVersion, w)
    }

    private fun baseStrings(): Map<String, String> = if (wording.isEmpty()) strings else bundledOrEnglish(lang).strings
    private fun baseMinutes(): Map<String, String> = if (wording.isEmpty()) minutes else bundledOrEnglish(lang).minutes

    /** Every string key of the deck (not the plural lines). */
    val keys: Set<String> get() = strings.keys

    companion object {
        const val FORMAT = "quranlab.sharing-copy/1"

        /** The languages the deck ships. */
        val LANGUAGES = listOf("en", "ar", "id", "ur", "tr", "ms", "fr", "bn")

        /** CLDR cardinal plural category of an integer for the deck's languages. */
        @JvmStatic
        fun plural(lang: String, n: Long): String = when (lang) {
            "ar" -> when {
                n == 0L -> "zero"
                n == 1L -> "one"
                n == 2L -> "two"
                n % 100 in 3..10 -> "few"
                n % 100 in 11..99 -> "many"
                else -> "other"
            }
            "fr" -> when {
                n == 0L || n == 1L -> "one"
                n != 0L && n % 1_000_000 == 0L -> "many"
                else -> "other"
            }
            "bn" -> if (n == 0L || n == 1L) "one" else "other"
            "id", "ms" -> "other"
            else -> if (n == 1L) "one" else "other"
        }

        /**
         * Parses a deck file; throws when it is not `quranlab.sharing-copy/1`. Tolerates decks with or
         * without `delete_days` and `delete_timing`, and with or without the `recovery.*` and
         * `delete.failed.*` keys (a missing key reads as English's).
         */
        @Suppress("UNCHECKED_CAST")
        @JvmStatic
        fun parse(json: String): SharingCopy {
            val o = Json.parse(json) as Map<String, Any?>
            require(o["format"] == FORMAT) { "not a $FORMAT deck" }
            val s = o["strings"] as Map<String, Any?>
            val flat = LinkedHashMap<String, String>()
            for ((k, v) in s) if (v is String) flat[k] = v
            val minutes = (s["impact.minutes"] as? Map<String, Any?>)?.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }?.toMap() ?: emptyMap()
            val src = o["hadith_source"] as? Map<String, Any?>
            val cv = o["consent_version"] as String
            return SharingCopy(
                lang = o["lang"] as String,
                version = o["version"] as String,
                consentVersion = cv,
                deleteDays = (o["delete_days"] as? Double)?.toInt() ?: 0,
                rtl = o["dir"] == "rtl",
                strings = flat,
                minutes = minutes,
                hadithVerified = src?.get("verified_at") is String && src["url"] is String,
                deleteTiming = o["delete_timing"] as? String,
                deckConsentVersion = cv,
                wording = emptyMap(),
            )
        }

        private val cache = ConcurrentHashMap<String, SharingCopy>()

        private fun bundled(lang: String): SharingCopy? = cache[lang] ?: run {
            val c = SharingCopy::class.java.getResourceAsStream("/ai/quranlab/tajweedformer/sharing_copy/$lang.json")
                ?.use { it.readBytes().toString(Charsets.UTF_8) }?.let { try { parse(it) } catch (_: Exception) { null } }
            c?.also { cache[lang] = it }
        }

        private fun bundledOrEnglish(lang: String): SharingCopy = if (lang == "en") ENGLISH else bundled(lang) ?: ENGLISH

        /** The bundled deck for a locale (`ar-SA`, `ms_MY` -> `ar`, `ms`), English when the SDK has none. */
        @JvmStatic
        fun forLanguage(locale: String?): SharingCopy {
            val l = (locale ?: "en").lowercase().substringBefore('-').substringBefore('_').let { if (it == "in") "id" else it }
            if (l == "en" || l !in LANGUAGES) return ENGLISH
            return bundled(l) ?: ENGLISH
        }

        /** The English source deck. */
        @JvmStatic
        val ENGLISH: SharingCopy by lazy {
            SharingCopy::class.java.getResourceAsStream("/ai/quranlab/tajweedformer/sharing_copy/en.json")
                ?.use { it.readBytes().toString(Charsets.UTF_8) }?.let { parse(it) } ?: error("the SDK's English sharing deck is missing")
        }
    }
}

/**
 * The app's own consent wording (SDK 2.0.1), the same in every SDK and checked against the shared vectors:
 *
 * ```
 * canonical  = "quranlab.consent-text/1\n" + "base " + <deck consent_version> + "\n"
 *              + for each replaced key, sorted by its UTF-8 bytes: key + "\t" + escaped text + "\n"
 * escaped    = the text with \ -> \\, newline -> \n, carriage return -> \r, tab -> \t (nothing else)
 * consent_text_sha256 = SHA-256 of the canonical UTF-8 bytes, lower-case hex
 * consent_version     = "custom-" + its first 24 hex digits
 * ```
 *
 * The base version is in the text, so a grant under a new deck records a new version even when the app's
 * wording stayed the same (a learner who agreed earlier keeps the version recorded then). Tried and rejected: hashing the whole merged deck (a string the app never shows would change its
 * version); the language in the text (the deck's translations are one meaning).
 */
internal object ConsentWording {
    const val HEADER = "quranlab.consent-text/1\n"
    const val PREFIX = "custom-"
    /** A plural line of `impact.minutes` is replaced by category: `impact.minutes.one`, `impact.minutes.other`, ... */
    const val MINUTES = "impact.minutes."
    val CATEGORIES = listOf("zero", "one", "two", "few", "many", "other")

    /** SDK 4.0's card (SHARE_ASK_40 20.7): in every deck from 2026-11-15.1; kept here for a deck before it. */
    val CARD_KEYS = listOf("card.line", "card.open", "card.not_now")

    /** Every key an app may replace: the deck's strings, the plural lines of `impact.minutes` and the card's lines. */
    @JvmStatic
    val KEYS: Set<String> by lazy { SharingCopy.ENGLISH.keys + CATEGORIES.map { MINUTES + it } + CARD_KEYS }

    /** The overrides, checked: an unknown key or an empty or blank text throws [IllegalArgumentException]. */
    @JvmStatic
    fun validate(overrides: Map<String, String>): Map<String, String> {
        for ((k, v) in overrides) {
            require(k in KEYS) { "unknown copy key: $k" }
            require(v.isNotBlank()) { "empty text for $k" }
        }
        return LinkedHashMap(overrides)
    }

    private fun utf8Order(a: String, b: String): Int {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(x.size, y.size)) {
            val d = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return x.size - y.size
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    /** The canonical text of [overrides] over the deck version [base]. */
    @JvmStatic
    fun canonical(base: String, overrides: Map<String, String>): String {
        val b = StringBuilder(HEADER).append("base ").append(base).append('\n')
        for (k in overrides.keys.sortedWith(::utf8Order)) b.append(k).append('\t').append(escape(overrides.getValue(k))).append('\n')
        return b.toString()
    }

    /** The lower-case hex SHA-256 of the canonical text. */
    @JvmStatic
    fun sha256(base: String, overrides: Map<String, String>): String =
        MessageDigest.getInstance("SHA-256").digest(canonical(base, overrides).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** The consent version: [base] without overrides, else `custom-` and the hash's first 24 hex digits. */
    @JvmStatic
    fun version(base: String, overrides: Map<String, String>): String =
        if (overrides.isEmpty()) base else PREFIX + sha256(base, overrides).take(24)
}
