package ai.quranlab.tajweedformer

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/**
 * The microphone's audio between the capture and the engine, for a `listen` take (SDK 4.1.1).
 *
 * Up to SDK 4.1.0 one loop read 20 ms from the recorder and then ran the engine on it before it read again. Android's
 * recorder keeps only what its buffer holds (about 80 ms as the SDK opened it), so an engine call longer than that lost
 * the audio that came meanwhile, with nothing to say so: on a Galaxy S22 two stalls of the engine cost 3.5 s of an 18 s
 * take, and the take's timeline fell behind the learner for good.
 *
 * Now the capture loop only reads and puts here; the engine loop takes from here as fast as the engine goes. A slow
 * chunk makes the engine fall behind, not the microphone, and the engine catches up with larger pieces ([take] joins
 * what waits, up to [MERGE_MS]). The pieces keep the time each was read ([Piece.takenAtMs], for the live promotion's
 * late chunks, contract 30.1). At most [MAX_MS] of audio waits: an engine that far behind is broken, and audio beyond
 * it is counted in [dropped], not kept.
 */
internal class MicBacklog(private val sampleRate: Int, maxMs: Int = MAX_MS) {
    /** [length] samples of [samples], the newest of them read at [takenAtMs]. */
    class Piece(val samples: FloatArray, val length: Int, val takenAtMs: Long)

    private val channel = Channel<Piece>(Channel.UNLIMITED)
    private val held = AtomicLong()
    private val max = sampleRate.toLong() * maxMs / 1000

    /** Samples the capture put, kept or not. */
    val captured = AtomicLong()

    /** Samples not kept because [MAX_MS] of audio were already waiting. */
    val dropped = AtomicLong()

    /** Audio waiting for the engine, in samples. */
    val waiting: Long get() = held.get()

    /** Keeps a buffer the capture read at [takenAtMs]; false once [close]d (the buffer is not kept then). */
    fun put(samples: FloatArray, takenAtMs: Long): Boolean {
        if (channel.isClosedForSend) return false
        captured.addAndGet(samples.size.toLong())
        if (held.get() + samples.size > max) {
            dropped.addAndGet(samples.size.toLong())
            return true
        }
        held.addAndGet(samples.size.toLong())
        if (channel.trySend(Piece(samples, samples.size, takenAtMs)).isSuccess) return true
        held.addAndGet(-samples.size.toLong())
        return false
    }

    /** The capture has stopped: what was kept can still be taken, then [take] gives null. */
    fun close() {
        channel.close()
    }

    /**
     * The next audio for the engine, joined with what waits behind it up to [mergeMs]; null once [close]d and
     * everything kept was taken. Suspends while nothing waits.
     */
    suspend fun take(mergeMs: Int = MERGE_MS): Piece? {
        val first = channel.receiveCatching().getOrNull() ?: return null
        val limit = sampleRate.toLong() * mergeMs / 1000
        var n = first.length
        var parts: ArrayList<Piece>? = null
        while (n < limit) {
            val next = channel.tryReceive().getOrNull() ?: break
            if (parts == null) parts = arrayListOf(first)
            parts.add(next)
            n += next.length
        }
        held.addAndGet(-n.toLong())
        if (parts == null) return first
        val out = FloatArray(n)
        var at = 0
        for (p in parts) {
            System.arraycopy(p.samples, 0, out, at, p.length)
            at += p.length
        }
        return Piece(out, n, parts.last().takenAtMs)
    }

    internal companion object {
        /** The most audio that waits for the engine. */
        const val MAX_MS = 60_000

        /** The most audio handed to the engine at once when it catches up. */
        const val MERGE_MS = 1_000
    }
}
