package ai.quranlab.tajweedformer.core

import java.io.File

/**
 * SDK 4.0.5 (spec fix 17, 11-25): a boot id that is a guess stays the one the last launch handed the Core while the boot
 * clock has not gone back since.
 *
 * Core c3 takes a changed boot id for a reboot and adds the whole uptime to its clock: a held lease expires and fresh
 * leases come refused as expired. On iOS 18 the Apple SDK's id followed `kern.boottime`, which moves at every calendar
 * correction; here the guesses are the boot's start to the minute, the wall clock less the boot clock, which a wall
 * clock change moves the same way (Android without `Settings.Global.BOOT_COUNT`, the desktop JVM off Linux). With the
 * id kept, c3 sees a new boot only when the boot clock went back (a real reboot), and the first launch after the update
 * keeps the id c3 stored. True kernel ids (BOOT_COUNT, Linux's boot_id) are handed over as before. A Core of spec fix 17
 * reads no boot id at all.
 */
internal object StickyBootId {
    /** The kept pair: the id (64 hex) and the boot clock (ms) when it was stored. */
    data class Stored(val idHex: String, val ms: Long)

    /**
     * The id for this process, and what to store: the stored id while the boot clock is not below its stored reading
     * (the same boot by the counter), else [derive]'s (a reboot, the first launch, or a stored pair that is not one).
     */
    fun choose(stored: Stored?, nowMs: Long, derive: () -> ByteArray): Pair<ByteArray, Stored> {
        if (stored != null && nowMs >= stored.ms) {
            val kept = unhex(stored.idHex)
            if (kept != null && kept.size == 32) return kept to Stored(stored.idHex, nowMs)
        }
        val id = derive()
        return id to Stored(hex(id), nowMs)
    }

    fun read(file: File): Stored? = try {
        val lines = file.readText(Charsets.UTF_8).split('\n')
        if (lines.size >= 3 && lines[0] == HEAD) lines[2].toLongOrNull()?.let { Stored(lines[1], it) } else null
    } catch (_: Exception) {
        null
    }

    /** Stored whole or not at all (a temporary file renamed); a failure only means the next launch derives again. */
    fun write(file: File, s: Stored) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText("$HEAD\n${s.idHex}\n${s.ms}\n", Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (_: Exception) {
        }
    }

    private val chosen = HashMap<String, ByteArray>()

    /** Once per process and file: the stored pair read, the id chosen, the pair stored again with this reading. */
    fun process(file: File, nowMs: Long, derive: () -> ByteArray): ByteArray = synchronized(chosen) {
        chosen[file.absolutePath]?.let { return it.copyOf() }
        val (id, store) = choose(read(file), nowMs, derive)
        write(file, store)
        chosen[file.absolutePath] = id
        id.copyOf()
    }

    /** Tests: forget the ids this process chose. */
    fun reset() = synchronized(chosen) { chosen.clear() }

    private const val HEAD = "quranlab-boot-id 1"

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0 || s.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}
