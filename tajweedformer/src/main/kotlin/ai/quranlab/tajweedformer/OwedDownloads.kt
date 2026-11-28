package ai.quranlab.tajweedformer

import java.io.File

/**
 * One owed download: what the next start needs to go on with it, and nothing it must ask the
 * server for first. [kind] is one of [KINDS]; [by] `app` or `sdk`; [folder] the build's folder as a lease answer named
 * it (where its files come from), [confirmed] whether an answer named that folder (38.6: bytes from a folder no answer
 * named are used only once one does). No identifier, no URL with a key, no token.
 */
internal data class OwedDownload(
    val kind: String,
    val build: String?,
    val modelId: String?,
    val context: String?,
    val by: String,
    val folder: String?,
    val confirmed: Boolean,
) {
    fun json(): Map<String, Any?> = linkedMapOf("kind" to kind, "build" to build, "model_id" to modelId, "context" to context,
        "by" to by, "folder" to folder, "confirmed" to confirmed)

    companion object {
        const val FIRST_INSTALL = "first_install"
        const val CONTEXT = "context"
        const val REFERENCE = "reference"
        const val UPDATE = "update"
        const val ACCELERATOR = "accelerator"

        /** The contract's kinds, the app's first (38.5 item 3: the order of the start's resume). */
        val KINDS = listOf(FIRST_INSTALL, CONTEXT, REFERENCE, UPDATE, ACCELERATOR)

        const val APP = "app"
        const val SDK = "sdk"

        fun of(o: Map<*, *>?): OwedDownload? {
            o ?: return null
            val kind = o["kind"] as? String ?: return null
            if (kind !in KINDS) return null
            return OwedDownload(kind, o["build"] as? String, o["model_id"] as? String, o["context"] as? String,
                (o["by"] as? String)?.takeIf { it == APP || it == SDK } ?: if (kind in listOf(UPDATE, ACCELERATOR)) SDK else APP,
                o["folder"] as? String, o["confirmed"] as? Boolean ?: true)
        }
    }
}

/**
 * The owed record, `models/download.json`: [version], the app's version pin (the field every SDK read
 * since 3.1.3), and [downloads], one entry per owed download. A file an earlier SDK wrote (the pin alone, 4.0.4 and
 * before) is the CPU set's download, asked by the app, from the folder the lease record names (38.3 item 4: vector
 * `left_by_404`): every Android SDK fetched only after a lease answer named it, so it is confirmed.
 */
internal class OwedRecord(val version: String?, val downloads: List<OwedDownload>) {
    fun json(): Map<String, Any?> = linkedMapOf("version" to version, "downloads" to downloads.map { it.json() })

    /** The CPU set's download (the app's first install of the build). */
    fun cpu(): OwedDownload? = downloads.firstOrNull { it.kind == OwedDownload.FIRST_INSTALL }

    fun with(d: OwedDownload): OwedRecord =
        OwedRecord(version, downloads.filterNot { it.kind == d.kind && it.context == d.context } + d)

    companion object {
        fun read(f: File): OwedRecord? {
            val o = try { Json.parse(f.readText()) as? Map<*, *> } catch (_: Exception) { null } ?: return null
            val version = o["version"] as? String
            val list = o["downloads"] as? List<*>
                ?: return OwedRecord(version, listOf(OwedDownload(OwedDownload.FIRST_INSTALL, null, null, null, OwedDownload.APP, null, true)))
            return OwedRecord(version, list.mapNotNull { OwedDownload.of(it as? Map<*, *>) })
        }

        /** Written whole, atomically (a write cut by the process's end leaves the record before it). */
        fun write(f: File, r: OwedRecord) {
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(Json.write(r.json()))
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) throw java.io.IOException("the owed record could not be written")
            }
        }
    }
}

/**
 * Contract 38.6, a lease asked beside a resume: what the answer does to the kept bytes of the owed download. The
 * actions are the vectors' (`continuity_40.json` `lease`): `confirm` (the answer names the bytes' folder),
 * `keep`, `drop_unconfirmed` (the bytes no answer confirmed go), `refetch_from_answer` (the files come from the
 * answer's folder), `remove_models` (a stop, 15.3).
 */
internal object KeptBytes {
    /** What ended a lease asked beside a resume, by 18.4.7.1's table and the answer's folder. */
    enum class LeaseAnswer(val key: String) {
        SAME_FOLDER("same_folder"), OTHER_FOLDER("other_folder"), NO_FOLDER("no_folder"),
        REFUSED("refused"), STOP("stop"), UNREACHABLE("unreachable");

        companion object {
            fun of(key: String): LeaseAnswer = values().first { it.key == key }
        }
    }

    const val CONFIRM = "confirm"
    const val KEEP = "keep"
    const val DROP_UNCONFIRMED = "drop_unconfirmed"
    const val REFETCH_FROM_ANSWER = "refetch_from_answer"
    const val REMOVE_MODELS = "remove_models"

    fun onLease(confirmed: Boolean, answer: LeaseAnswer): List<String> = when (answer) {
        LeaseAnswer.STOP -> listOf(REMOVE_MODELS)
        LeaseAnswer.SAME_FOLDER -> listOf(CONFIRM)
        // from 4.0.5 an answer that never came keeps them, still unconfirmed
        LeaseAnswer.UNREACHABLE -> listOf(KEEP)
        // bytes whose folder an answer already named are dropped by no later answer but a stop
        else -> if (confirmed) listOf(KEEP) else when (answer) {
            LeaseAnswer.OTHER_FOLDER -> listOf(DROP_UNCONFIRMED, REFETCH_FROM_ANSWER)
            else -> listOf(DROP_UNCONFIRMED)
        }
    }
}
