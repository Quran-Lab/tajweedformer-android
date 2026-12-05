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
            val o = try { Json.parse(AtomicFiles.readText(f) ?: return null) as? Map<*, *> } catch (_: Exception) { null } ?: return null
            val version = o["version"] as? String
            val list = o["downloads"] as? List<*>
                ?: return OwedRecord(version, listOf(OwedDownload(OwedDownload.FIRST_INSTALL, null, null, null, OwedDownload.APP, null, true)))
            return OwedRecord(version, list.mapNotNull { OwedDownload.of(it as? Map<*, *>) })
        }

        /**
         * Written whole, atomically (a write cut by the process's end leaves the record before it), and replaced in one
         * step ([AtomicFiles.replace]): a reader never finds no record while it is written. Before 4.1.0 a rename that
         * could not replace (the desktop JVM on Windows) deleted the record first, and a Client that read it then found
         * nothing owed: its settle removed every entry (OwedKinds38Test under load).
         */
        fun write(f: File, r: OwedRecord) {
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(Json.write(r.json()))
            AtomicFiles.replace(tmp, f, "the owed record")
        }

        /** The lock of the owed record [f], one per file in the process: every Client on the same storage (an app's and
         *  the platform's work, two Clients of one install) reads and writes the record one at a time. */
        fun lockFor(f: File): Any = AtomicFiles.lockFor(f)
    }
}

/** SDK 4.1.0: small records written whole and replaced in one step, one lock per file in the process. */
internal object AtomicFiles {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun lockFor(f: File): Any = locks.computeIfAbsent(f.absoluteFile.normalize().invariantSeparatorsPath) { Any() }

    /** [f]'s text, or null when there is no file. On Windows a read that meets a replace in progress fails for a moment
     *  (the file is being replaced, not missing): tried again for up to 200 ms. */
    fun readText(f: File): String? {
        repeat(10) {
            try {
                return f.readText()
            } catch (e: java.io.IOException) {
                if (!f.exists()) return null
                Thread.sleep(20)
            }
        }
        return f.readText()
    }

    /**
     * [tmp] put in place of [f] in one step. On the desktop JVM on Windows a rename never replaces a file and a reader
     * holding [f] makes a replace fail for a moment: an atomic replace, tried again for up to 200 ms. Android's rename
     * replaces in place.
     */
    fun replace(tmp: File, f: File, what: String) {
        repeat(10) {
            try {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (_: Exception) {
                if (tmp.renameTo(f)) return
                Thread.sleep(20)
            }
        }
        throw java.io.IOException("$what could not be written")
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

/**
 * SDK 4.1.0 (the rule that an update never stops a working install; contract section 44), `models/update.json`: the newer
 * build the signed config names while the build current.json names stays current and open. [folder] is where its files
 * come from (a folder a lease answer named, [confirmed]; else the folder every lease answer names for the build, 18.4.1
 * item 4); [ready] once its CPU set is on the device; [prepared] once its lease is kept and its files installed where the
 * Core allowed it (the background's window, no lease on the learner's path).
 *
 * The trial's state (44.3, 44.4): [sentinel] the stage (`open` or `warm`) while its open or warm chunk runs, cleared after
 * it; [deaths] the build's deaths found with the sentinel set (cleared by a passed trial or a config that names another
 * build: another record); [fresh] its device forms were made by this trial's own install step, until the trial ends;
 * [window] the Core took its lease in a window that has not ended (a death in it is found at the next start: 44.5 item 2).
 * [holdUntilMs] no window or trial before (ms, the device's clock: 44.6 item 2's hold after a not-now that came after its
 * lease); [leaseFails] and [leaseRetryAtMs] the row of its own lease attempts that brought no lease (44.6 item 3: never the
 * build in use's row); [fetchAfterMs] the next try of a fetch whose manifest a check refused.
 * [refused] once it failed (44.4): never downloaded or tried again until the config names another build, with
 * [failedStage], [failedCode] and [failedDay] (UTC), and [reportedAtMs] when its one report was made. No identifier, no
 * URL with a key, no token.
 */
internal data class UpdateRecord(
    val build: String,
    val modelId: String,
    val version: String?,
    val folder: String,
    val confirmed: Boolean,
    val ready: Boolean = false,
    val refused: Boolean = false,
    val prepared: Boolean = false,
    val holdUntilMs: Long = 0,
    val sentinel: String? = null,
    val deaths: Int = 0,
    val fresh: Boolean = false,
    val window: Boolean = false,
    val leaseFails: Int = 0,
    val leaseRetryAtMs: Long = 0,
    val fetchAfterMs: Long = 0,
    val failedStage: String? = null,
    val failedCode: String? = null,
    val failedDay: String? = null,
    val reportedAtMs: Long = 0,
) {
    fun json(): Map<String, Any?> = linkedMapOf("build" to build, "model_id" to modelId, "version" to version, "folder" to folder,
        "confirmed" to confirmed, "ready" to ready, "refused" to refused, "prepared" to prepared, "hold_until_ms" to holdUntilMs,
        "sentinel" to sentinel, "deaths" to deaths, "fresh" to fresh, "window" to window, "lease_fails" to leaseFails,
        "lease_retry_at_ms" to leaseRetryAtMs, "fetch_after_ms" to fetchAfterMs, "failed_stage" to failedStage,
        "failed_code" to failedCode, "failed_day" to failedDay, "reported_at_ms" to reportedAtMs)

    companion object {
        /** The next try of a fetch whose manifest a check refused (a host's answer, a config that
         *  names another version): tried again later, never refused for it, and never held as a trial is (44.4). */
        const val MANIFEST_HOLD_MS = 3_600_000L

        fun read(f: File): UpdateRecord? {
            val o = try { Json.parse(AtomicFiles.readText(f) ?: return null) as? Map<*, *> } catch (_: Exception) { null } ?: return null
            fun long(k: String) = (o[k] as? Double)?.toLong() ?: 0L
            return UpdateRecord(o["build"] as? String ?: return null, o["model_id"] as? String ?: return null, o["version"] as? String,
                o["folder"] as? String ?: return null, o["confirmed"] == true, o["ready"] == true, o["refused"] == true,
                o["prepared"] == true, long("hold_until_ms"), (o["sentinel"] as? String)?.takeIf { it == "open" || it == "warm" },
                long("deaths").toInt(), o["fresh"] == true, o["window"] == true, long("lease_fails").toInt(), long("lease_retry_at_ms"),
                long("fetch_after_ms"), o["failed_stage"] as? String, o["failed_code"] as? String, o["failed_day"] as? String,
                long("reported_at_ms"))
        }

        /**
         * Written whole, atomically (a write cut by the process's end leaves the record before it), and replaced in one
         * step: a reader never finds no record while it is written. On the desktop JVM on Windows a rename never replaces
         * a file and a reader holding it makes a replace fail for a moment: tried again for up to 200 ms (as the lease
         * folder's records are, [ai.quranlab.tajweedformer.core.LeaseClient]); Android's rename replaces in place.
         */
        fun write(f: File, r: UpdateRecord) = synchronized(AtomicFiles.lockFor(f)) {
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeText(Json.write(r.json()))
            AtomicFiles.replace(tmp, f, "the update record")
        }

        /**
         * [build]'s record read, changed by [change] and written back as one step under the record's
         * per-file lock in the process (every Client, the platform's work, the update's thread), so no change made
         * meanwhile is lost. Null when the record is another build's or there is none. Throws when it cannot be written.
         */
        fun edit(f: File, build: String, change: (UpdateRecord) -> UpdateRecord): UpdateRecord? = synchronized(AtomicFiles.lockFor(f)) {
            val r = read(f)?.takeIf { it.build == build } ?: return null
            val n = change(r)
            if (n != r) write(f, n)
            n
        }

        /** A hold (ms, the device's clock) more than 21,600 s after [now] ends at once (44.6 item 2, 28.11
         *  item 3: a clock set back, or a value written wrong, never holds an update for longer). */
        fun live(holdMs: Long, now: Long): Long = if (holdMs - now > UpdateOutcomes.HOLD_S * 1000) 0L else holdMs
    }
}
