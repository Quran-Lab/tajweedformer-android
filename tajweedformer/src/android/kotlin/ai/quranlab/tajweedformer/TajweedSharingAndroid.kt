@file:JvmName("TajweedSharingAndroid")

package ai.quranlab.tajweedformer

import android.app.Activity

// The SDK's own dialogs of the settings rows, for an app that draws its own rows (SDK 4.1.2). Each opens the same
// dialog as the row of SharingSettingsView and Compose's SharingSettings: the SDK's words, its confirmation, and the
// learner's own choice in it. The app never handles a deletion or the recovery code itself. From Java:
// TajweedSharingAndroid.confirmDelete(client.getSharing(), activity).

/**
 * "What is shared": the SDK's dialog with the full disclosure, in the learner's language, over [activity]. Call it
 * on the main thread, from the app's own settings row.
 *
 * ```
 * client.sharing.showWhatIsShared(activity)
 * ```
 */
@JvmOverloads
public fun TajweedSharing.showWhatIsShared(activity: Activity, theme: SharingTheme = SharingTheme.current) {
    SharingDialogs.whatIsShared(activity, inner, theme)
}

/**
 * "Delete what I shared": the SDK's confirmation over [activity]; when the learner confirms, the signed request
 * (the device key signs; no app credential can delete), then its outcome (deleted, or failed with "Try again").
 * Call it on the main thread, from the app's own settings row.
 *
 * [done] runs on the main thread once the request's outcome is on screen, whatever it was, and not when the learner
 * cancels. After a deletion Quran Lab's server took, sharing is off: [TajweedSharing.isOnFlow] says so as well, so
 * an app's switch that follows it needs no [done].
 *
 * ```
 * client.sharing.confirmDelete(activity)
 * ```
 */
@JvmOverloads
public fun TajweedSharing.confirmDelete(activity: Activity, theme: SharingTheme = SharingTheme.current, done: (() -> Unit)? = null) {
    SharingDialogs.confirmDelete(activity, inner, theme, done)
}

/**
 * "Show my recovery code": the learner's code for deleting what they shared when this device is lost, in the SDK's
 * dialog over [activity], in a window that screenshots and screen recording cannot capture. Nothing is shown while
 * there is no code (nothing was shared yet) or it cannot be read. Call it on the main thread, from the app's own
 * settings row.
 *
 * ```
 * client.sharing.showRecoveryCode(activity)
 * ```
 */
@JvmOverloads
public fun TajweedSharing.showRecoveryCode(activity: Activity, theme: SharingTheme = SharingTheme.current) {
    SharingDialogs.showRecoveryCode(activity, inner, theme)
}
