package ai.quranlab.tajweedformer.android

import ai.quranlab.tajweedformer.BackgroundDownloads
import ai.quranlab.tajweedformer.Cancellation
import ai.quranlab.tajweedformer.Continued
import ai.quranlab.tajweedformer.DownloadWork
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * The model download goes on when the learner leaves the app or the system ends its process (SDK 3.1.3): when a
 * download of the model starts (`client.model()`, `prefetch`), one WorkManager job is enqueued, as the accelerator's
 * preparation and the telemetry already are. Its worker ([ModelDownloadWorker]) continues the download from what is on
 * the device (the complete ranges of the large file) once the job runs: at once in the app's process, where it waits
 * for the app's own call and keeps the process from being frozen or reclaimed first while the download runs; in a new
 * process when the old one was ended (then with the client made from the options saved last time).
 *
 * Why this and nothing heavier: a regular job needs no permission, no manifest entry in the app, no foreground service
 * and no notification, and works from API 26 on. The system gives a running job about ten minutes and then stops and
 * reschedules it; a CPU install (55 MB) takes 22 s on a typical 4G link and about 90 s on a weak one, and a stopped
 * job continues from the complete ranges. A user-initiated data transfer job (Android 14) or a `dataSync` foreground
 * service would run longer, but each needs a permission in the app's manifest and a notification.
 *
 * The job runs on any network (`NetworkType.CONNECTED`): SDK 4.0.2 never waits for Wi-Fi (section 33). A download that
 * fails for good (a refusal, the daily limit) is not continued, and nothing is once the model was removed. One job at a
 * time (unique work, replaced by the latest call): the Client enqueues it again at its start while a download is owed,
 * so a job 4.0.1 queued for an unmetered network only is replaced by one that is not (33.3).
 */
internal class ModelDownloads(context: Context) : BackgroundDownloads {
    private val app = context.applicationContext
    private val wm by lazy { WorkManager.getInstance(app) }

    /**
     * SDK 4.0.5: unique work kept (`KEEP`: a running job is never cancelled by a new download's start),
     * on any network, with no initial delay; expedited from API 31 (below it expedited work runs as a foreground service
     * with a notification, which the SDK never posts).
     */
    override fun owe() = enqueue(ExistingWorkPolicy.KEEP)

    override fun oweReplacing() = enqueue(ExistingWorkPolicy.REPLACE)

    private fun enqueue(policy: ExistingWorkPolicy) {
        try {
            val w = DownloadWork.of(android.os.Build.VERSION.SDK_INT)
            val b = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            if (w.expedited) b.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            wm.enqueueUniqueWork(WORK, policy, b.build())
        } catch (_: Exception) {
            // WorkManager not initialised in this process (an app's own configuration that is not ready): the download
            // goes on while the process does, and the next start resumes it (38.5)
        }
    }

    override fun settled() {
        try { wm.cancelUniqueWork(WORK) } catch (_: Exception) {}
    }

    companion object {
        /** The unique work of the model download. */
        const val WORK = "tajweedformer-model-download"
    }
}

/**
 * Continues the model download the app started ([ai.quranlab.tajweedformer.TajweedClient.continueDownload]): in the
 * app's process with the app's client, or in a process WorkManager started, with the client made from the options
 * saved last time ([AndroidPlatform.restore]). Its class name is kept in WorkManager's database: it stays.
 */
internal class ModelDownloadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    /**
     * SDK 4.0.5: the system stopped this run (its 10 minutes, its quotas, the network it needs gone).
     * WorkManager does not interrupt a [Worker]'s thread: the stop ends the download's requests itself, so the run
     * returns at once with every byte that arrived kept and the owed record in place.
     */
    private val stop = Cancellation()

    override fun onStopped() {
        stop.cancel()
    }

    override fun doWork(): Result {
        val c = AndroidPlatform.restore(applicationContext) ?: return Result.success()
        val debug = applicationContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debug) DebugHooks.log("SDK job started in process ${android.os.Process.myPid()} (run ${runAttemptCount + 1})")
        val did = c.continueDownload(stop = stop)
        if (debug) DebugHooks.log("SDK job $did in process ${android.os.Process.myPid()}${if (stop.isCancelled) " (stopped by the system)" else ""}")
        if (stop.isCancelled) {
            // a stop that is not a cancel is run again by WorkManager; the work is asked for again while the download is
            // owed (KEEP: the run being stopped is never replaced, and nothing is added when it is still queued). The
            // SDK's own cancel ([ModelDownloads.settled]) comes only once nothing is owed
            if (c.downloadOwed) try { ModelDownloads(applicationContext).owe() } catch (_: Exception) {}
            return Result.retry()
        }
        // SDK 4.0.5: the work never gives up while the download is owed (until 4.0.4 it ended after 8
        // runs and nothing queued it again); a run the system stops keeps its bytes and is retried
        return when (did) {
            Continued.RETRY -> Result.retry()
            Continued.DONE, Continued.GAVE_UP -> Result.success()
        }
    }
}
