package ai.quranlab.tajweedformer

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * SDK 4.1.0, contract 43.3: the pack the signed config names (`reference`), used only when every field is present and
 * well formed: `riwaya` `hafs`; the three hashes 64 lowercase hex digits; both sizes from 1 to 64 MiB; and `path` exactly
 * `/reference/<riwaya>/<sha256>/expected_tj3.zfx.gz`. Otherwise the config names no pack.
 */
internal class ReferencePackSpec(
    val riwaya: String,
    val path: String,
    val sha256: String,
    val size: Long,
    val gzSha256: String,
    val gzSize: Long,
    val tokensSha256: String,
) {
    companion object {
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private const val MAX = 67_108_864L

        fun of(v: Any?): ReferencePackSpec? {
            val o = v as? Map<*, *> ?: return null
            val riwaya = o["riwaya"] as? String ?: return null
            if (riwaya != "hafs") return null
            val sha = (o["sha256"] as? String)?.takeIf { HEX64.matches(it) } ?: return null
            val gzSha = (o["gz_sha256"] as? String)?.takeIf { HEX64.matches(it) } ?: return null
            val tokens = (o["tokens_sha256"] as? String)?.takeIf { HEX64.matches(it) } ?: return null
            fun size(k: String): Long? = (o[k] as? Double)?.takeIf { it == Math.floor(it) && it >= 1 && it <= MAX }?.toLong()
            val size = size("size") ?: return null
            val gzSize = size("gz_size") ?: return null
            val path = (o["path"] as? String)?.takeIf { it == "/reference/$riwaya/$sha/expected_tj3.zfx.gz" } ?: return null
            return ReferencePackSpec(riwaya, path, sha, size, gzSha, gzSize, tokens)
        }
    }
}

/**
 * SDK 4.1.0, contract 43.4: the packs stored on this device, under `<storage>/reference/` beside the model folders (so
 * `removeModels()` and every eviction of model builds leave them), and the fetch of the one the config names.
 */
internal class ReferencePacks(
    /** `<storage>/reference`. */
    val root: File,
    private val http: HttpTransport,
    /** Where the downloaded bytes are appended (tests: a full disk). */
    private val output: (File) -> java.io.OutputStream = { f -> java.io.FileOutputStream(f, true) },
    /** The Client's cancellation: its close ends a fetch in progress, and a fetch after it asks nothing. */
    private val cancel: Cancellation = Cancellation(),
    /** The tokens (`tokens_sha256`, lowercase) of the model builds still on the device: 43.4.2 step 6 keeps their packs. */
    private val onDevice: () -> Set<String> = { emptySet() },
    /** The `models` hosts' origins in their failover order (28.1, 28.2), each with no trailing slash. */
    private val hosts: () -> List<String>,
) {

    /** Where [spec]'s plain table is stored (43.4.2 step 5). */
    fun file(spec: ReferencePackSpec): File = File(root, "${spec.riwaya}/${spec.sha256}/expected_tj3.zfx")

    /** [spec]'s table when it is stored, whole. */
    fun stored(spec: ReferencePackSpec): File? = file(spec).takeIf { it.isFile && it.length() == spec.size }

    /** A stored table whose header names [tokensSha256] (header bytes 72 to 103), or null. */
    fun storedFor(tokensSha256: String): File? {
        val dirs = File(root, "hafs").listFiles { f -> f.isDirectory } ?: return null
        for (d in dirs.sortedBy { it.name }) {
            val f = File(d, "expected_tj3.zfx")
            if (f.isFile && tokensOf(f) == tokensSha256) return f
        }
        return null
    }

    /**
     * 43.4.2: [spec]'s pack from the `models` hosts, no key and no token, checked at every step, stored atomically; the
     * other packs of its riwaya go. With the pack stored already: no network call. A failure is `reference_missing` with
     * `pack_download` (no bytes) or `pack_mismatch` (bytes that did not check, or a table the reader refused), and
     * nothing is stored then.
     */
    fun fetch(spec: ReferencePackSpec, call: Cancellation? = null): File {
        // the Client's close ends the fetch as `cancelled`; the caller's own cancellation
        // ([call], a coroutine's) as a CancellationException, in the wait for another fetch and in the download alike
        val stop = Cancellation()
        val links = listOfNotNull(cancel.whenCancelled { stop.cancel() }, call?.whenCancelled { stop.cancel() })
        try {
            stopIfCancelled(stop, call)
            stored(spec)?.let { return it }
            val dir = File(root, spec.riwaya)
            if (!dir.isDirectory && !dir.mkdirs()) throw failure("pack_download", "download", "storage", null)
            // one fetch of the riwaya's packs at a time: in the process (one lock per riwaya folder, whatever Client asks,
            // waited for interruptibly) and across processes (a file lock beside the packs, which one JVM may hold once)
            val inProcess = folderLock(dir)
            try {
                inProcess.lockInterruptibly()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw kotlinx.coroutines.CancellationException("the wait for the pack's fetch was cancelled").also { it.initCause(e) }
            }
            try {
                stopIfCancelled(stop, call)
                java.io.RandomAccessFile(File(dir, ".lock"), "rw").use { lockFile ->
                    lockOf(lockFile.channel, stop, call).use {
                        stored(spec)?.let { return it }
                        fetchLocked(spec, dir, stop, call)
                    }
                }
            } finally {
                inProcess.unlock()
            }
            return file(spec)
        } catch (e: java.nio.channels.ClosedByInterruptException) {
            throw kotlinx.coroutines.CancellationException("the wait for the pack's fetch was cancelled").also { it.initCause(e) }
        } catch (e: java.nio.channels.FileLockInterruptionException) {
            throw kotlinx.coroutines.CancellationException("the wait for the pack's fetch was cancelled").also { it.initCause(e) }
        } finally {
            links.forEach { try { it.close() } catch (_: Exception) {} }
        }
    }

    /** The file lock beside the packs, which another process may hold: waited for in steps, so the Client's close and the
     *  caller's cancellation end the wait (a blocking lock() woke for neither, and a cancel surfaced
     *  as FileLockInterruptionException). */
    private fun lockOf(ch: java.nio.channels.FileChannel, stop: Cancellation, call: Cancellation?): java.nio.channels.FileLock {
        while (true) {
            ch.tryLock()?.let { return it }
            stopIfCancelled(stop, call)
            try {
                Thread.sleep(LOCK_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw kotlinx.coroutines.CancellationException("the wait for the pack's fetch was cancelled").also { it.initCause(e) }
            }
        }
    }

    /** The fetch ends here when it was cancelled: `cancelled` for the Client's close, else the caller's cancellation. */
    private fun stopIfCancelled(stop: Cancellation, call: Cancellation?) {
        if (cancel.isCancelled) throw RecognizerException.Cancelled()
        if (stop.isCancelled || call?.isCancelled == true) throw kotlinx.coroutines.CancellationException("the pack's fetch was cancelled")
    }

    private fun fetchLocked(spec: ReferencePackSpec, dir: File, stop: Cancellation, call: Cancellation?) {
        val part = File(dir, ".${spec.gzSha256}.gz.part")
        // what an earlier fetch left whole (a reset after its last byte, a kill while it was checked) is
        // checked first: good bytes are used, bad ones go and the pack is fetched again; a longer file goes
        if (part.length() > spec.gzSize || (part.length() == spec.gzSize && sha256(part) != spec.gzSha256)) part.delete()
        if (part.length() < spec.gzSize) download(spec, part, stop, call)
        // step 2: the bytes received, exactly
        if (part.length() != spec.gzSize || sha256(part) != spec.gzSha256) {
            part.delete()
            throw failure("pack_mismatch", "download", "hash", null)
        }
        val folder = File(dir, spec.sha256)
        folder.mkdirs()
        val tmp = File(folder, "expected_tj3.zfx.tmp")
        try {
            inflateAndCheck(spec, part, tmp)
            // step 5: atomically in place
            val dst = file(spec)
            if (!tmp.renameTo(dst)) {
                java.nio.file.Files.move(tmp.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: TajweedError) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            tmp.delete()
            throw failure("pack_download", "download", "storage", null, e)
        } finally {
            part.delete()
        }
        // step 6 (amended 2026-12-05, contract 7040f8e): every other pack of the riwaya goes, except one whose tokens are
        // those of a build still on the device (the build in use while a new build is pending, section 44). A build with this
        // pack's tokens reads this pack, so an older pack with them goes. When the builds cannot be listed, no other pack
        // goes this time (the next fetch prunes)
        val keep = try { onDevice() - spec.tokensSha256 } catch (_: Exception) { null } ?: return
        dir.listFiles { f -> f.isDirectory && f.name != spec.sha256 }?.forEach { d ->
            // a pack that cannot be read is kept (only a readable non-table, or a folder with
            // no table, is no pack)
            val t = try { readTokens(File(d, "expected_tj3.zfx")) } catch (_: Exception) { return@forEach }
            if (t !in keep) d.deleteRecursively()
        }
    }

    /** Step 1: the `.gz` from the first host that has it, resumed by range from what an earlier try kept; a 404 is
     *  "not here" (the next host), a redirect is never followed. */
    private fun download(spec: ReferencePackSpec, part: File, stop: Cancellation, call: Cancellation?) {
        var reason = "network"
        var status: Int? = null
        var cause: Throwable? = null
        // a host's answer read to its end: its bytes are checked (a size that is not gz_size is a mismatch, not a download)
        var complete = false
        for (origin in hosts()) {
            if (complete || part.length() >= spec.gzSize) break
            stopIfCancelled(stop, call)
            val have = part.length()
            val headers = if (have > 0) mapOf("Range" to "bytes=$have-") else emptyMap()
            val r = try {
                http.get(origin + spec.path, headers, stop)
            } catch (e: IOException) {
                reason = if (e is java.net.SocketTimeoutException) "timeout" else "network"; status = null; cause = e
                continue
            }
            // a cancellation ends a read that waits for bytes
            val reading = stop.whenCancelled { r.abort() }
            try {
                when {
                    r.code == 200 -> {
                        // the whole file: what was kept goes. An answer that declares another
                        // length is another object (a portal): nothing of it is read or kept; one that declares none is
                        // kept only when it ends whole (a cut leaves nothing to resume from)
                        part.delete()
                        val declared = declaredLength(r)
                        if (declared != null && declared != spec.gzSize) {
                            reason = "http"; status = r.code; cause = null
                        } else {
                            try {
                                copy(r, part, spec.gzSize, stop, call)
                            } catch (e: Throwable) {
                                // bytes of an answer that declared no length are never resumed, however it ended (a cut,
                                // a cancel, a full disk)
                                if (declared == null) part.delete()
                                throw e
                            }
                            complete = rightLength(part, spec)
                            if (!complete) { reason = "http"; status = r.code; cause = null }
                        }
                    }
                    r.code == 206 && have > 0 && r.headers["content-range"]?.trim() == "bytes $have-${spec.gzSize - 1}/${spec.gzSize}" -> {
                        val declared = declaredLength(r)
                        if (declared != null && declared != spec.gzSize - have) {
                            // the range it declares is not the rest: no resume from it, and what was kept goes
                            part.delete()
                            reason = "http"; status = r.code; cause = null
                        } else {
                            copy(r, part, spec.gzSize, stop, call)
                            complete = rightLength(part, spec)
                            if (!complete) { reason = "http"; status = r.code; cause = null }
                        }
                    }
                    r.code == 404 -> { reason = "http"; status = 404 }
                    r.code in 300..399 -> { reason = "redirect"; status = r.code }
                    r.code == 429 -> { reason = "rate_limited"; status = 429 }
                    else -> { reason = "http"; status = r.code; if (r.code == 206 || r.code == 416) part.delete() }
                }
            } catch (e: StorageFull) {
                // the device's storage, not the host: no other host is asked
                throw failure("pack_download", "download", "storage", null, e.cause)
            } catch (e: IOException) {
                reason = if (e is java.net.SocketTimeoutException) "timeout" else "network"; status = null; cause = e
            } finally {
                try { reading.close() } catch (_: Exception) {}
                try { r.body.close() } catch (_: Exception) {}
            }
        }
        // a read a cancellation ended is that cancellation, not the network
        stopIfCancelled(stop, call)
        // no answer brought its bytes to their end: nothing to check (what came is kept, and resumed by range next time)
        if (!complete) throw failure("pack_download", "download", reason, status, cause)
    }

    /** The answer's declared body length (`content-length`), or null. */
    private fun declaredLength(r: HttpResponse): Long? = r.headers["content-length"]?.trim()?.toLongOrNull()

    /** Contract 43.7 (amended 2026-12-05, 1.23.4): a 2xx answer read to its end whose bytes are not `gz_size` long is no
     *  pack (a host that served another object, a captive portal): `pack_download` (download, http) with its status, no
     *  security signal, and nothing of it is kept; only bytes of the right length that fail their hash are `pack_mismatch`
     *  (download, hash). */
    private fun rightLength(part: File, spec: ReferencePackSpec): Boolean {
        if (part.length() == spec.gzSize) return true
        part.delete()
        return false
    }

    /** The answer's body after what [part] holds, at most to [max] bytes in all (a longer body fails the size check). */
    private fun copy(r: HttpResponse, part: File, max: Long, stop: Cancellation, call: Cancellation?) {
        val out = try { output(part) } catch (e: IOException) { throw StorageFull(e) }
        out.use {
            val buf = ByteArray(64 * 1024)
            var n = part.length()
            while (true) {
                stopIfCancelled(stop, call)
                val k = r.body.read(buf)
                if (k < 0) break
                try { out.write(buf, 0, k) } catch (e: IOException) { throw StorageFull(e) }
                n += k
                if (n > max) break
            }
        }
    }

    /** A write of the downloaded bytes failed (the device's storage: full, or not writable). */
    private class StorageFull(cause: IOException) : IOException(cause.message, cause)

    /** Steps 3 and 4 as one stream: inflated at most to `size` + 1 bytes, hashed, written to [tmp] and fed to the reader
     *  (every section, ZF_TAJWEED_REFERENCE_ALL), whose table must name `tokens_sha256`. */
    private fun inflateAndCheck(spec: ReferencePackSpec, gz: File, tmp: File) {
        if (!ReferenceNative.available) throw failure("pack_mismatch", "verify", "invalid", null)
        val md = MessageDigest.getInstance("SHA-256")
        val builder = ReferenceNative.buildBegin(spec.size, true)
        if (builder == 0L) throw failure("pack_mismatch", "verify", "invalid", null)
        var ended = false
        try {
            var n = 0L
            var refused = false
            try {
                GZIPInputStream(gz.inputStream(), 64 * 1024).use { input ->
                    java.io.FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (n <= spec.size) {
                            val k = input.read(buf, 0, minOf(buf.size.toLong(), spec.size + 1 - n).toInt().coerceAtLeast(1))
                            if (k < 0) break
                            md.update(buf, 0, k)
                            out.write(buf, 0, k)
                            if (!refused && n + k <= spec.size && ReferenceNative.buildPut(builder, buf, 0, k) != 0) refused = true
                            n += k
                        }
                        out.fd.sync()
                    }
                }
            } catch (e: java.util.zip.ZipException) {
                throw failure("pack_mismatch", "download", "hash", null, e)
            } catch (e: java.io.EOFException) {
                throw failure("pack_mismatch", "download", "hash", null, e)
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (n != spec.size || sha != spec.sha256) throw failure("pack_mismatch", "download", "hash", null)
            val err = arrayOfNulls<String>(1)
            ended = true
            val table = ReferenceNative.buildEnd(builder, err)
            if (refused || table == 0L) {
                if (table != 0L) ReferenceNative.close(table)
                throw failure("pack_mismatch", "verify", "invalid", null, IllegalStateException(err[0] ?: "the reader refused the table"))
            }
            try {
                val tokens = ReferenceNative.tokensSha256(table)?.joinToString("") { "%02x".format(it) }
                if (tokens != spec.tokensSha256) throw failure("pack_mismatch", "verify", "incompatible", null)
            } finally {
                ReferenceNative.close(table)
            }
        } finally {
            if (!ended) ReferenceNative.buildAbort(builder)
        }
    }

    companion object {
        /** One lock per riwaya folder in the process. */
        private val folderLocks = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

        private fun folderLock(dir: File): java.util.concurrent.locks.ReentrantLock =
            folderLocks.computeIfAbsent(dir.absoluteFile.normalize().invariantSeparatorsPath) { java.util.concurrent.locks.ReentrantLock() }

        /** The tokens (`tokens_sha256`, lowercase) of every build folder under [models] (`<storage>/models/<model>/<build>`).
         *  A build whose manifest cannot be read throws, so step 6 deletes nothing then (its
         *  tokens are not known). */
        fun tokensOfBuilds(models: File): Set<String> =
            (models.listFiles { f -> f.isDirectory } ?: emptyArray()).flatMap { m -> (m.listFiles { f -> f.isDirectory } ?: emptyArray()).toList() }
                .map { b -> ModelManifest.read(b).tokensSha256.lowercase() }
                .toSet()

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val k = i.read(buf)
                    if (k < 0) break
                    md.update(buf, 0, k)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** [tokensOf], but a file that exists and cannot be read throws (step 6 keeps its pack); null for a missing file or
         *  one that is no table. */
        fun readTokens(f: File): String? {
            if (!f.exists()) return null
            java.io.RandomAccessFile(f, "r").use { r ->
                if (r.length() < 104) return null
                val b = ByteArray(104)
                r.readFully(b)
                if (String(b, 0, 8, Charsets.US_ASCII) != "ZFTJEXP1") return null
                return b.copyOfRange(72, 104).joinToString("") { "%02x".format(it) }
            }
        }

        /** How often a wait for another process's file lock looks again. */
        private const val LOCK_POLL_MS = 50L

        /** The tokens.txt SHA-256 a table's header names (bytes 72 to 103), or null. */
        fun tokensOf(f: File): String? = try {
            java.io.RandomAccessFile(f, "r").use { r ->
                if (r.length() < 104) return null
                val b = ByteArray(104)
                r.readFully(b)
                if (String(b, 0, 8, Charsets.US_ASCII) != "ZFTJEXP1") return null
                b.copyOfRange(72, 104).joinToString("") { "%02x".format(it) }
            }
        } catch (_: Exception) {
            null
        }

        /** 43.7: `reference_missing`, its cause naming the pack's failure. */
        fun failure(code: String, stage: String, reason: String, status: Int?, cause: Throwable? = null): TajweedError =
            RecognizerException.ReferenceMissing(cause).at(stage, reason, status, code)
    }
}

/**
 * An open pack (43.4.3): opened at the first call that reads it and kept with the model until the model closes. With
 * [all] every section is kept (`words`, `crossAyah`, `names`); without, only the units (a `units()` of a build that
 * ships no table of its own).
 */
internal class OpenPack private constructor(private var handle: Long, val all: Boolean) : AutoCloseable {
    private val lock = Any()

    fun units(surah: Int, ayah: Int): Pair<IntArray, IntArray>? = synchronized(lock) {
        val a = ReferenceNative.units(live(), surah, ayah) ?: return null
        val n = a.size / 2
        a.copyOfRange(0, n) to a.copyOfRange(n, a.size)
    }

    fun ayah(surah: Int, ayah: Int): ReferenceRecords.Ayah? = synchronized(lock) {
        ReferenceNative.ayahJson(live(), surah, ayah)?.let { ReferenceRecords.parse(it) }
    }

    fun names(): List<String> = synchronized(lock) { ReferenceNative.names(live()).toList() }

    private fun live(): Long = handle.takeIf { it != 0L } ?: throw RecognizerException.SessionClosed()

    override fun close() = synchronized(lock) {
        if (handle != 0L) ReferenceNative.close(handle)
        handle = 0L
    }

    companion object {
        /** [f] opened by the reader, or `pack_mismatch` (`verify`, `invalid`). */
        fun open(f: File, all: Boolean): OpenPack {
            if (!ReferenceNative.available) throw ReferencePacks.failure("pack_mismatch", "verify", "invalid", null)
            val err = arrayOfNulls<String>(1)
            val h = ReferenceNative.open(f.path, all, err)
            if (h == 0L) throw ReferencePacks.failure("pack_mismatch", "verify", "invalid", null, IllegalStateException(err[0] ?: "the reader refused the table"))
            return OpenPack(h, all)
        }
    }
}
