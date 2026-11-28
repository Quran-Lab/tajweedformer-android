package ai.quranlab.tajweedformer

/**
 * Keeps a model download going when the app leaves the foreground or its process ends (SDK 3.1.3). The Client says
 * when a download of the model's CPU set starts ([owe]) and when nothing more is owed ([settled]); in between the
 * platform runs [TajweedClient.continueDownload] by itself, in the app's process or in a new one, until it answers
 * [Continued.DONE] or [Continued.GAVE_UP]. Android: one WorkManager job on any network (SDK 4.0.2: never only on
 * Wi-Fi), with no foreground service and no notification ([ai.quranlab.tajweedformer.android.ModelDownloads]). The desktop JVM has
 * none: there the process is the app.
 */
internal interface BackgroundDownloads {
    /** A download starts: continue it when the app leaves or the process ends, on any network. SDK 4.0.5 (contract
     *  38.4): a job already queued or running is kept, never replaced (replacing cancels a running job). */
    fun owe()

    /** Section 33.3: a job an earlier SDK queued (4.0.1's could wait for Wi-Fi) is replaced by one on any network. */
    fun oweReplacing() = owe()

    /** Nothing is owed any more: the model is on the device, it was removed, or what stopped it is not for retrying. */
    fun settled()
}

/** What a background continuation did. */
internal enum class Continued {
    /** Nothing was owed, or the model's CPU set is on the device now. */
    DONE,

    /** The network failed, or the continuation was ended: to be tried again later. */
    RETRY,

    /** It cannot go on by itself (a refusal, the daily limit, the storage): nothing more until the app asks. */
    GAVE_UP,
}

/**
 * SDK 4.0.5: how the owed download's work is asked of the system
 * on a device of [apiLevel]: unique work kept while it is queued or runs (`KEEP`: never `REPLACE`, which cancels a
 * running job), on any network (`CONNECTED`), with no initial delay; expedited from API 31 (below it expedited work runs
 * as a foreground service with a notification, which the SDK never posts).
 */
internal data class DownloadWork(val keep: Boolean, val expedited: Boolean, val network: String) {
    companion object {
        const val CONNECTED = "connected"

        fun of(apiLevel: Int): DownloadWork = DownloadWork(keep = true, expedited = apiLevel >= 31, network = CONNECTED)
    }
}
