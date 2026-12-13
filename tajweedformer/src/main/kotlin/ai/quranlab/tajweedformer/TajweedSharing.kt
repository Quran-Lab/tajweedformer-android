package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.sharing.Contribution
import ai.quranlab.tajweedformer.sharing.Sharing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Recitation sharing, reached through `client.sharing`. Every learner is asked, under the same ask rules in every
 * app, and the choice is theirs: they can say "Not now", stop, or delete what they shared at any time. No app turns
 * the ask off or is exempted from it. The SDK asks with its own sheet at a quiet moment (at most three times; a yes is
 * never asked again), and while the learner said yes ([isOn]) every take is shared whole, in the background.
 * Developers never receive recordings.
 *
 * What an app does with it: nothing (the default), or a settings row ([isOn] or [isOnFlow], [setOn]), its own moment
 * to ask ([ask]), its own wording ([setWording]), the learner's deletion ([delete], [recoveryCode]), and, when it
 * captures audio between takes itself, [feed]. On Android an app's own settings rows open the SDK's own dialogs for
 * the other three rows: `showWhatIsShared`, `confirmDelete` and `showRecoveryCode` (SDK 4.1.2).
 */
public class TajweedSharing internal constructor(private val client: TajweedClient) {
    internal val inner: Sharing get() = client.cloud.sharing

    /**
     * The SDK may ask here now: a signed config is in force, Quran Lab's incident switch (`flags.contributions`, for
     * every app at once) is not off, and this device may upload. Being asked is not consent.
     */
    public val isAvailable: Boolean get() = inner.available

    /** The learner said yes and has not turned it off. */
    public val isOn: Boolean get() = inner.isOn

    /**
     * [isOn] as a `StateFlow`, for an app's own settings row (SDK 4.1.2): its value is always [isOn], and it changes
     * whenever sharing goes on or off, whoever changes it: [setOn], the learner's "Share" on the SDK's sheet, a
     * deletion ([delete], or `confirmDelete` on Android), and the SDK's own settings rows. It may be collected on any
     * thread; in Compose, `val on by client.sharing.isOnFlow.collectAsState()`.
     *
     * A deletion changes it only once Quran Lab's server took the request: while the request is on its way sharing
     * is still on, and a deletion the server did not take changes nothing.
     */
    public val isOnFlow: StateFlow<Boolean> get() = inner.isOnFlow

    /**
     * The settings switch. Off ends the upload in progress and deletes the queue of recordings not sent yet; the SDK
     * then never asks again. From the moment the call returns the SDK hands nothing more to the system; what the
     * system had already taken into its send buffer may still go out, which can be the whole segment that was being
     * sent. Nothing after it is sent. The call returns within three seconds, also when a request hangs.
     * On, while sharing is not available ([isAvailable] false), is the error `sharing_unavailable`.
     */
    public fun setOn(on: Boolean) {
        if (on && !inner.available) throw RecognizerException.SharingUnavailable()
        inner.setOn(on)
    }

    /**
     * Asks now, at the app's moment, when an ask is due by the SDK's own rules (SDK 4.0, SHARE_ASK_40): after a
     * finished take of this app session, with no take running, not twice in a day, at most three per install, never
     * after a yes or after the switch was turned off; the minute of recitation the SDK's own ask waits for does not
     * apply. Returns whether an ask is being shown (the sheet, or for a re-ask the card). While sharing is not
     * available ([isAvailable] false) it shows nothing and returns false (SHARE_ASK_40 20.5, decision `not_offered`):
     * no error, as on Apple.
     */
    public fun ask(): Boolean {
        // SDK 4.0 (SHARE_ASK_40 20.5): only when an ask is due by the same rules, never at launch or during a take;
        // counted once it is on screen. Not offered: the decision is not_offered, and nothing is shown
        return inner.askNow()
    }

    /**
     * Audio the app already captures OUTSIDE takes (before the first, between them, after the last), mono float in
     * -1..1 at [sampleRate]. With it a shared recording starts about a second before a take and ends half a second
     * after it, so speech is not cut at the edges. The last second is kept in memory only; the model never sees it.
     * While sharing is off or the learner has not said yes, the samples are dropped at once and nothing is kept.
     * An app that uses `model.listen()` does not need this.
     */
    public fun feed(samples: FloatArray, sampleRate: Int) {
        if (sampleRate !in 8_000..192_000) throw RecognizerException.UnsupportedAudioFormat("$sampleRate Hz")
        inner.feed(samples, sampleRate)
    }

    /**
     * The outbox: one entry per recording, oldest first, each with `status` (`queued`, `uploaded` or `failed`),
     * `day` (UTC), `durationMs`, `bytes`, `segments` and `takes`.
     */
    public val items: List<Map<String, Any>>
        get() = inner.items.map { c: Contribution ->
            linkedMapOf<String, Any>("status" to c.status.name.lowercase(), "day" to c.day, "durationMs" to c.durationMs,
                "bytes" to c.bytes, "segments" to c.segments, "takes" to c.takes)
        }

    /**
     * The learner's summary from Quran Lab (the gratitude line): `you` (`sessions`, `minutes`), `app` (`contributors`,
     * `minutes`; null under ten contributors) and `all`. Null when nothing was shared or the call fails.
     */
    public suspend fun summary(): Map<String, Any?>? = withContext(Dispatchers.IO) { try { inner.summary() } catch (_: Exception) { null } }

    /**
     * "Delete what I shared": everything this learner shared from this app is deleted from Quran Lab's servers, the
     * queue is emptied and sharing is turned off. The upload in progress is ended before the server is asked (as
     * with `setOn(false)`: what the system had already taken of the segment being sent may still go out). Returns
     * true when the request was accepted (or nothing had been shared), false when there was no connection or the
     * server refused it: then nothing changed and it can be tried again. Fails with `storage_failed` when the device
     * cannot read this learner's contributor id, device key or recovery code: then the server is not asked and nothing
     * changes.
     */
    public suspend fun delete(): Boolean = withContext(Dispatchers.IO) {
        when (inner.deleteEverything()) {
            Sharing.Deletion.ACCEPTED, Sharing.Deletion.NOTHING_SHARED -> true
            else -> false
        }
    }

    /**
     * The learner's recovery code, for deleting what they shared when the device is lost; null before anything was
     * shared, and while the device cannot read it. Show it only to the learner, on request.
     */
    public val recoveryCode: String? get() = inner.recoveryCode()

    /**
     * The app's own wording for the sharing sheet: deck key to text (null or empty: Quran Lab's wording again). An
     * unknown key or an empty text is `invalid_argument` and nothing changes. A learner who agrees from then on
     * agrees to these words, recorded under their own consent version; a learner who already agreed is not asked
     * again. Your text must say honestly what is sent, to whom, why, and how to stop and delete.
     */
    public fun setWording(overrides: Map<String, String>?) {
        guard { inner.setWording(overrides) }
    }
}
