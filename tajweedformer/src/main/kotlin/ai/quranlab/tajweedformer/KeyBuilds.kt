package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.cloud.QuranLabKey
import ai.quranlab.tajweedformer.cloud.b64urlDecode
import ai.quranlab.tajweedformer.cloud.hex
import ai.quranlab.tajweedformer.cloud.sha256
import java.io.File

/**
 * SDK 4.1.2: what a storage folder keeps for each key. The default storage is
 * the app's own, so an app's debug build with its development key and its release build with its production key share
 * it on one device. Up to 4.1.1 the folder kept one app token, one signed config and one build in use, and a Client sent
 * the token and opened the build in use that another key's config had named (a release build opened the development
 * key's beta build, 2026-12-12).
 *
 * - A key's stored state (50.2 items 1 and 2): its app token, its signed config with its ETag, pin and fresh stamp, and
 *   its remembered refusal are in `cloud/keys/<key id>/` ([dir]); a Client reads and writes only its own. A stored token
 *   that names another key is never sent ([tokenUse]).
 * - A key's build in use (item 3): its current-build record is `models/current.<key id>.json` and its update's record
 *   `models/update.<key id>.json` ([currentFile], [updateFile]). A Client opens, trials against, re-leases and keeps only
 *   its own; with no record of its own its open is a first install of the build its config names ([open]).
 * - Shared (item 4): the build folders and their device forms, the kept leases, the install's keys and certificate, the
 *   rollout bucket, telemetry and the sharing state. A prune keeps every build a key's record names ([kept]).
 *
 * What was stored before section 50 (in `cloud/` and `models/` themselves, with no key) is the key's that the stored
 * token names, else the starting Client's own ([owner]), and moves to that key's place at the first start of this SDK
 * ([adopt]).
 */
internal object KeyBuilds {
    /** 18.4.3: an app token, `qlt_v1.` or `qlt_v2.`, its payload (base64url of a JSON object), `.` and its signature. */
    private val TOKEN = Regex("^qlt_v[12]\\.([A-Za-z0-9_-]{16,640})\\.([A-Za-z0-9_-]+)$")

    /** 50.1: the key id of a developer key `qlk_v1_<id>_<22 base64url>`, or null for a string of no key's form. */
    fun keyIdOf(key: String?): String? = QuranLabKey.parse(key)?.keyId

    /** The name a Client's state is kept under: its key id; for a string of no key's form (no such key reaches the server)
     *  `_` and 16 hex digits of its SHA-256, never a key id (one has no `_`). */
    fun tagOf(key: String?): String = keyIdOf(key) ?: ("_" + sha256((key ?: "").toByteArray(Charsets.UTF_8)).hex().take(16))

    /** 50.1: the key a stored app token names (its payload's `k`), or null: none, or a payload that cannot be read. */
    fun tokenKey(token: String?): String? {
        val m = TOKEN.matchEntire(token ?: return null) ?: return null
        val claims = try { Json.parse(String(b64urlDecode(m.groupValues[1]), Charsets.UTF_8)) } catch (_: Exception) { return null }
        return ((claims as? Map<*, *>)?.get("k") as? String)?.takeIf { it.isNotEmpty() }
    }

    /** 50.2 item 1: the Client of [own] sends a stored token only when it names that key, or no key. */
    fun tokenUse(own: String?, token: String?): Boolean = tokenKey(token).let { it == null || it == own }

    /** 50.2 item 2: whose stored state is: the key it was written with, else (written before section 50) the key the stored
     *  token names, else the Client's own. A Client uses it only when that is its own key. */
    fun owner(own: String, storedKey: String?, tokenKey: String?): String = storedKey ?: tokenKey ?: own

    /** 50.2 item 3, what the app's open does with [inUse] (the key's own build in use, or null) while the config in force
     *  names [config] (or none): the build in use ([IN_USE]), the build in use while [config] downloads and trials
     *  ([IN_USE_UPDATE], 44.2), a first install of [config] ([FIRST_INSTALL]), or nothing to open ([NEEDS_CONNECTION]). */
    fun open(inUse: String?, config: String?): String = when {
        inUse != null -> if (config == null || config == inUse) IN_USE else IN_USE_UPDATE
        config != null -> FIRST_INSTALL
        else -> NEEDS_CONNECTION
    }

    const val IN_USE = "in_use"
    const val IN_USE_UPDATE = "in_use_update"
    const val FIRST_INSTALL = "first_install"
    const val NEEDS_CONNECTION = "needs_connection"

    /** [tag]'s stored state: `<storage>/cloud/keys/<tag>`. */
    fun dir(storage: File, tag: String): File = File(File(File(storage, "cloud"), "keys"), tag)

    /** [tag]'s current-build record (44.1): `models/current.<tag>.json`. */
    fun currentFile(models: File, tag: String): File = File(models, "current.$tag.json")

    /** [tag]'s update record (44.2, [UpdateRecord]): `models/update.<tag>.json`. */
    fun updateFile(models: File, tag: String): File = File(models, "update.$tag.json")

    /** The records of before section 50, one per storage folder. */
    const val CURRENT_BEFORE = "current.json"
    const val UPDATE_BEFORE = "update.json"
    private val CURRENT = Regex("^current\\.[a-z0-9_-]+\\.json$")
    private val UPDATE = Regex("^update\\.[a-z0-9_-]+\\.json$")

    /** The signed config's files, kept and moved as one. */
    private val CONFIG = listOf("config.body", "config.meta.json", "config.at", "config.pin")

    private fun buildOf(f: File): String? {
        val text = try { AtomicFiles.readText(f) } catch (_: Exception) { null } ?: return null
        return try { (Json.parse(text) as? Map<*, *>)?.get("build") as? String } catch (_: Exception) { null }
    }

    /** [tag]'s build in use: the build its own current-build record names, or null. */
    fun inUse(models: File, tag: String): String? = buildOf(currentFile(models, tag))

    /**
     * 50.2 item 4: the builds a prune keeps, with [also] (the build just made current, an update kept beside it): every
     * build a key's current-build record names (a record of before section 50 that has not moved too), and each key's update
     * that has not failed (44.2 item 2 for each key: the build downloading beside its build in use). [except]: a record
     * that does not count (the update record of the build being refused).
     */
    fun kept(models: File, vararg also: String?, except: File? = null): Set<String> {
        val out = sortedSetOf<String>()
        also.forEach { b -> b?.let { out += it } }
        for (f in models.listFiles() ?: emptyArray()) {
            if (!f.isFile || f == except) continue
            when {
                f.name == CURRENT_BEFORE || CURRENT.matches(f.name) -> buildOf(f)?.let { out += it }
                f.name == UPDATE_BEFORE || UPDATE.matches(f.name) -> UpdateRecord.read(f)?.takeIf { !it.refused }?.let { out += it.build }
            }
        }
        return out
    }

    /**
     * 50.2 items 2 and 3: what the storage kept before section 50 (no key: `cloud/` itself, `models/current.json`,
     * `models/update.json`) is the key's that the stored token names, else [own]'s ([owner]). It moves to that key's place
     * here, at the start of a Client, before anything of it is read or written (a token written later would name another
     * owner): the record becomes that key's own record (it adopts it) when it has none, and goes when it has one (its own
     * record wins). The token moves last, so what cannot move now is judged the same at the next start. Returns that key,
     * or null when nothing was kept before. Never throws.
     */
    fun adopt(storage: File, own: String): String? {
        val cloud = File(storage, "cloud")
        val models = File(storage, "models")
        val token = File(cloud, "token.json")
        val before = (CONFIG + "refused.json").map { File(cloud, it) } + File(models, CURRENT_BEFORE) + File(models, UPDATE_BEFORE)
        if (!token.isFile && before.none { it.isFile }) return null
        val owner = owner(own, null, tokenKey(try { token.readText().trim() } catch (_: Exception) { null }))
        val dir = dir(storage, owner)
        try {
            move(File(models, CURRENT_BEFORE), currentFile(models, owner))
            move(File(models, UPDATE_BEFORE), updateFile(models, owner))
            // the signed config with its ETag, pin and fresh stamp, as one: only to a key with no config of its own
            val config = CONFIG.map { File(cloud, it) }
            if (File(dir, "config.body").isFile || File(dir, "config.meta.json").isFile) config.forEach { it.delete() }
            else config.forEach { move(it, File(dir, it.name)) }
            move(File(cloud, "refused.json"), File(dir, "refused.json"))
            move(token, File(dir, "token.json"))
        } catch (_: Exception) {
        }
        return owner
    }

    /** [from] (kept before section 50) becomes [to] when there is none; else it goes (the key's own wins). */
    private fun move(from: File, to: File) {
        if (!from.isFile) return
        if (to.isFile) { from.delete(); return }
        to.parentFile?.mkdirs()
        java.nio.file.Files.move(from.toPath(), to.toPath())
    }
}
