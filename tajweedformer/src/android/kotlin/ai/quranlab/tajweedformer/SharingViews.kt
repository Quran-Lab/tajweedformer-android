package ai.quranlab.tajweedformer

import ai.quranlab.tajweedformer.sharing.ConsentState
import ai.quranlab.tajweedformer.sharing.SheetDesign
import ai.quranlab.tajweedformer.sharing.SheetExit
import ai.quranlab.tajweedformer.sharing.Sharing
import ai.quranlab.tajweedformer.sharing.SharingCopy
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The look of the SDK's sharing sheets (consent, thanks, settings and their dialogs; Views toolkit; the
 * Compose module's `SharingStyle` is the same for Compose). Since 3.1.1 the sheets follow Quran Lab's sheet design,
 * the same on Android, Apple and web: by default its colours, light or dark with the system's night mode, and the
 * accent of the app's theme (`android:colorAccent`, when the app's theme or a library theme it uses sets it), else
 * Quran Lab's green. A theme changes how the words look, never the words, the order of the sheet or the name "Quran
 * Lab" at its top, so it does not change the consent version. Set it once with
 * `SharingTheme.current = SharingTheme(...)`: the SDK's own sheets and [SharingSettingsView] use it.
 */
public class SharingTheme @JvmOverloads constructor(
    /** The sheet's background colour (an ARGB int); null: the design's (white, or near-black in the dark). */
    public val background: Int? = null,
    /** The text colour; null: the design's. */
    public val text: Int? = null,
    /** The hadith's reference and other secondary text; null: the design's. */
    public val secondaryText: Int? = null,
    /**
     * The accent: the share button's fill, "Not now"'s label and tint, the icons, the switch. Both buttons use it: the
     * two choices have equal weight. null: the app theme's `android:colorAccent`, else Quran Lab's. When it is under
     * 4.5 to 1 as a label on its own tint, the "Not now" label and the icons use the text colour.
     */
    public val accent: Int? = null,
    /** The sheet's corner radius (28 since 3.1.1); the cards and buttons scale theirs by the same factor. */
    public val cornerRadiusDp: Float = 28f,
    /** The body font (and the titles', unless [titleTypeface] is set); the sheet sets the weight. */
    public val typeface: Typeface? = null,
    /** The title's size (26 since 3.1.1); its line height follows. */
    public val titleSizeSp: Float = 26f,
    /** The body's size (15.5 since 3.1.1); the other running text scales with it. */
    public val bodySizeSp: Float = 15.5f,
    /** The titles' font; null: [typeface] in bold. */
    public val titleTypeface: Typeface? = null,
    /**
     * Light or dark (3.1.1): null follows the system's night mode (as the activity sees it), or a dark [background]
     * when one is given; true or false fixes it.
     */
    public val dark: Boolean? = null,
) {
    public companion object {
        /** The look of the SDK's own sharing sheets in this process. */
        @JvmStatic
        @Volatile
        public var current: SharingTheme = SharingTheme()
    }

    /** The look of one sheet in [ctx] (the activity: its night mode and its theme's accent) for the deck [copy]. */
    internal fun look(ctx: Context, copy: SharingCopy): SheetLook {
        val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val dark = dark ?: background?.let { SheetDesign.isDark(SheetDesign.opaque(it, SheetDesign.WHITE)) } ?: night
        val colors = SheetDesign.colors(dark, background, text, secondaryText, accent ?: appAccent(ctx), moreContrast = SheetContrast.more(ctx))
        return SheetLook(colors, SheetDesign.radiusFactor(cornerRadiusDp), typeface, titleTypeface,
            if (titleSizeSp > 0f) titleSizeSp / 26f else 1f, if (bodySizeSp > 0f) bodySizeSp / 15.5f else 1f, copy.lang, copy.rtl)
    }

    /**
     * The accent of the app's theme: `android:colorAccent` as the activity's theme resolves it, when the app's theme (or
     * a library theme it uses, such as AppCompat's) sets it. The framework's own default (a resource of the `android`
     * package) is not the app's: then null, and the sheet takes Quran Lab's.
     */
    private fun appAccent(ctx: Context): Int? {
        val tv = TypedValue()
        if (!ctx.theme.resolveAttribute(android.R.attr.colorAccent, tv, true)) return null
        if (tv.resourceId != 0 && (tv.resourceId ushr 24) == 0x01) return null
        if (tv.resourceId != 0) return try { ctx.getColor(tv.resourceId) } catch (_: Exception) { null }
        return if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) tv.data else null
    }
}

/** The one button label the copy deck has no key for (closing a message). */
internal object SdkText {
    const val CLOSE = "OK"
}

/**
 * The consent sheet as Views, in the design of [SheetDesign]: what [SharingDialogs.consent] puts in its window, and
 * what the screenshot tests draw. [onShare] and [onNotNow] are the two buttons; the frame's [SheetFrame.onOutside] and
 * the panel's [SheetPanel.onDragDismiss] are for the dialog to set.
 */
internal fun consentSheet(ctx: Context, c: SharingCopy, variant: ConsentState.Variant, theme: SharingTheme,
                          onShare: () -> Unit, onNotNow: () -> Unit): SheetFrame {
    val k = SheetKit(ctx, theme.look(ctx, c))
    // the disclosure, each line whole, in this order, with its icon
    val rows = listOf(SheetIcon.MIC to c["sheet.what"], SheetIcon.SHIELD to c["sheet.who"], SheetIcon.TOGGLE to c["sheet.control"])
    val col = k.column()
    col.addView(k.header())
    col.addView(k.title(c["sheet.title"]), k.gap(SheetDesign.HEADER_GAP))
    if (variant == ConsentState.Variant.REASK) col.addView(k.body(c["reask"]), k.gap(SheetDesign.BLOCK_GAP))
    col.addView(k.body(c["sheet.body"]), k.gap(SheetDesign.BLOCK_GAP))
    col.addView(k.card(rows.map { (icon, line) -> k.row(icon, line) }), k.gap(SheetDesign.BLOCK_GAP))
    c.hadith?.let { col.addView(k.hadith(it, c.hadithRef), k.gap(SheetDesign.BLOCK_GAP)) }
    col.addView(k.mistakes(c["sheet.mistakes"]), k.gap(SheetDesign.BLOCK_GAP))
    val share = k.button(c["sheet.share"], primary = true)
    val notNow = k.button(c["sheet.not_now"], primary = false)
    share.setOnClickListener { onShare() }
    notNow.setOnClickListener { onNotNow() }
    return k.frame(col, share, notNow)
}

/** The SDK's own sheets and dialogs over an activity (the Views toolkit; the Compose module has its own). */
internal object SharingDialogs {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "quranlab-sharing-ui").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    /**
     * Shows what the SDK asked for (a consent sheet, the share card, the thank-you, the impact line), with the app's own
     * wording where it set one. A sheet or card is counted right before it goes on screen ([Sharing.SheetRequest.Consent.shown]),
     * and shown only when the SDK's decision allows it (SHARE_ASK_40 20.6); the SDK takes it back with `onDismiss`.
     */
    @JvmStatic
    @JvmOverloads
    fun show(activity: Activity, sharing: Sharing, request: Sharing.SheetRequest, theme: SharingTheme = SharingTheme()) {
        when (request) {
            is Sharing.SheetRequest.Consent -> {
                if (!request.shown()) return
                val d = consentDialog(activity, sharing.copy, request.variant, theme) { exit -> exit.record(sharing) }
                // taken back by the SDK (the switch turned, a new app session): closed without an answer
                request.onDismiss = { main.post { d.setOnDismissListener(null); if (d.isShowing) d.dismiss() } }
                d.show()
            }
            is Sharing.SheetRequest.Card -> SharingCards.show(activity, sharing, request, theme)
            is Sharing.SheetRequest.Thanks -> message(activity, sharing.copy, sharing.copy["thanks"], theme)
            is Sharing.SheetRequest.Impact -> message(activity, sharing.copy, sharing.copy.impactMinutes(request.minutes), theme)
        }
    }

    internal fun dp(ctx: Context, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    /**
     * The consent sheet: the deck's lines in the design's order, two equal choices, nothing pre-ticked. A bottom sheet
     * on a phone, a centred card on a wide screen. What each ending records is 3.1.0's rule ([SheetExit]): "Share" a
     * yes, "Not now" a no, and closing it without a button (back, a tap beside it, a drag down) a no, as 3.1.0's
     * cancelable dialog did; a sheet whose window goes with its activity records nothing.
     */
    @JvmStatic
    @JvmOverloads
    fun consent(activity: Activity, sharing: Sharing, variant: ConsentState.Variant, theme: SharingTheme = SharingTheme()) {
        consentDialog(activity, sharing.copy, variant, theme) { exit -> exit.record(sharing) }.show()
    }

    /**
     * The consent sheet's dialog, not shown yet; [onExit] hears how it ended, once at most, in 3.1.0's order: a button
     * first records its answer and then closes the dialog; a dismissal that no button caused is [SheetExit.CLOSED].
     * A dialog whose window is removed with its activity (a configuration change, the activity finishing) is not
     * dismissed, and [onExit] hears nothing, as in 3.1.0. [startAtEnd]: the device test's pictures.
     */
    internal fun consentDialog(activity: Activity, c: SharingCopy, variant: ConsentState.Variant, theme: SharingTheme,
                               startAtEnd: Boolean = false, onExit: (SheetExit) -> Unit): Dialog {
        var answered = false
        var d: Dialog? = null
        val frame = consentSheet(activity, c, variant, theme,
            onShare = { answered = true; onExit(SheetExit.SHARE); d?.dismiss() },
            onNotNow = { answered = true; onExit(SheetExit.NOT_NOW); d?.dismiss() })
        frame.panel.box.startAtEnd = startAtEnd
        // a cancelable dialog, as 3.1.0's: the back gesture closes it
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d = dialog
        dialog.setCancelable(true)
        dialog.setContentView(frame)
        dialog.window?.let { SheetWindow.prepare(it, SheetWindow.wide(activity), !theme.look(activity, c).colors.dark) }
        frame.onOutside = { dialog.dismiss() }
        frame.panel.onDragDismiss = { dialog.dismiss() }
        // dismissing the sheet without a button counts as "Not now", as in 3.1.0
        dialog.setOnDismissListener { if (!answered) onExit(SheetExit.CLOSED) }
        return dialog
    }

    /** A centred card dialog (the thank-you, the impact line, What is shared, the deletion's steps, the recovery code). */
    private fun dialog(activity: Activity, k: SheetKit, content: View, secure: Boolean = false): Dialog {
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        if (secure) d.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val card = FrameLayout(activity)
        card.background = GradientDrawable().apply { setColor(k.c.background); cornerRadius = k.dpf(SheetDesign.SHEET_RADIUS * k.look.radiusFactor) }
        // left to right always: the drawing mirrors itself in a right to left deck (SheetKit)
        card.layoutDirection = View.LAYOUT_DIRECTION_LTR
        val scroll = ScrollView(activity)
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(content)
        card.addView(scroll)
        d.setContentView(card)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val dm = activity.resources.displayMetrics
        d.window?.setLayout(min((dm.widthPixels * 0.92).toInt(), k.dp(SheetDesign.CARD_MAX_WIDTH)), ViewGroup.LayoutParams.WRAP_CONTENT)
        return d
    }

    private fun column(k: SheetKit) = LinearLayout(k.ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = k.dp(SheetDesign.SIDE)
        setPadding(p, p, p, p)
    }

    /** A row of buttons of equal width (the design's buttons; the last one is the action), in the deck's direction. */
    private fun buttons(k: SheetKit, vararg b: Button): LinearLayout = k.buttonRow(*b)

    private fun message(activity: Activity, copy: SharingCopy, line: String?, theme: SharingTheme, secure: Boolean = false, title: String? = null,
                        retry: Pair<String, () -> Unit>? = null) {
        val k = SheetKit(activity, theme.look(activity, copy))
        val col = column(k)
        title?.let { col.addView(k.title(it), k.gap(0f)) }
        line?.let { col.addView(k.body(it), k.gap(if (title != null) SheetDesign.HEADER_GAP else 0f)) }
        val ok = k.button(if (retry != null) copy["delete.cancel"] else SdkText.CLOSE, primary = retry == null)
        val again = retry?.let { k.button(it.first, primary = true) }
        col.addView(if (again != null) buttons(k, ok, again) else buttons(k, ok), k.gap(SheetDesign.BLOCK_GAP + 4f))
        val d = dialog(activity, k, col, secure)
        ok.setOnClickListener { d.dismiss() }
        retry?.let { (_, action) -> again?.setOnClickListener { d.dismiss(); action() } }
        d.show()
    }

    /** "What is shared": the full disclosure. */
    @JvmStatic
    @JvmOverloads
    fun whatIsShared(activity: Activity, sharing: Sharing, theme: SharingTheme = SharingTheme()) =
        message(activity, sharing.copy, sharing.copy["what.detail"], theme, title = sharing.copy["settings.what"])

    /**
     * "Delete what I shared": the SDK's confirmation, then the signed request (the device key signs;
     * no app credential can delete). The only way an app reaches deletion is to open this dialog;
     * the learner confirms.
     */
    @JvmStatic
    @JvmOverloads
    fun confirmDelete(activity: Activity, sharing: Sharing, theme: SharingTheme = SharingTheme(), done: (() -> Unit)? = null) {
        val c = sharing.copy
        val k = SheetKit(activity, theme.look(activity, c))
        val col = column(k)
        col.addView(k.title(c["settings.delete"]))
        col.addView(k.body(c.deletion("delete.confirm")), k.gap(SheetDesign.HEADER_GAP))
        val cancel = k.button(c["delete.cancel"], primary = false)
        val del = k.button(c["delete.action"], primary = true)
        col.addView(buttons(k, cancel, del), k.gap(SheetDesign.BLOCK_GAP + 4f))
        val d = dialog(activity, k, col)
        cancel.setOnClickListener { d.dismiss() }
        del.setOnClickListener {
            del.isEnabled = false
            d.dismiss()
            delete(activity, sharing, theme, done)
        }
        d.show()
    }

    /** The signed deletion request, then its outcome: done, or failed with "Try again". */
    private fun delete(activity: Activity, sharing: Sharing, theme: SharingTheme, done: (() -> Unit)?) {
        io.execute {
            // the device cannot read the learner's contributor (SDK 3.1.4): nothing was asked, nothing changed. The deck
            // has no sentence for it and its network sentence would be untrue, so only the title and "Try again"
            val r = try { sharing.deleteEverything() } catch (_: Exception) { null }
            main.post {
                if (activity.isFinishing) return@post
                val c = sharing.copy
                when (r) {
                    null -> message(activity, c, null, theme, title = c["delete.failed.title"],
                        retry = c["delete.retry"] to { delete(activity, sharing, theme, done) })
                    Sharing.Deletion.ACCEPTED, Sharing.Deletion.NOTHING_SHARED -> message(activity, c, c.deletion("delete.done"), theme)
                    else -> message(activity, c, c["delete.failed.network"], theme, title = c["delete.failed.title"],
                        retry = c["delete.retry"] to { delete(activity, sharing, theme, done) })
                }
                done?.invoke()
            }
        }
    }

    /** The recovery code, shown only to the learner, in a window screenshots and screen recording cannot capture. */
    @JvmStatic
    @JvmOverloads
    fun showRecoveryCode(activity: Activity, sharing: Sharing, theme: SharingTheme = SharingTheme()) {
        io.execute {
            val code = sharing.recoveryCode()
            main.post {
                if (code == null || activity.isFinishing) return@post
                val c = sharing.copy
                val k = SheetKit(activity, theme.look(activity, c))
                val col = column(k)
                col.addView(k.title(c["recovery.reveal"]))
                col.addView(k.body(c["recovery.keep"]), k.gap(SheetDesign.HEADER_GAP))
                col.addView(k.text(c["recovery.hint"], SheetDesign.row(k.look.script), k.c.secondary), k.gap(SheetDesign.HADITH_GAP))
                col.addView(TextView(activity, null, 0, 0).apply {
                    text = code
                    setTextColor(k.c.text)
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    textDirection = View.TEXT_DIRECTION_LTR
                    inputType = InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    setTextIsSelectable(false)
                }, k.gap(SheetDesign.BLOCK_GAP))
                val ok = k.button(SdkText.CLOSE, primary = true)
                col.addView(buttons(k, ok), k.gap(SheetDesign.BLOCK_GAP + 4f))
                val d = dialog(activity, k, col, secure = true)
                ok.setOnClickListener { d.dismiss() }
                d.show()
            }
        }
    }
}

/**
 * SDK 4.0's re-ask card (SHARE_ASK_40 20.6), Views: non-blocking, in the activity's own window (no dim, no focus taken,
 * no dialog), at the bottom above the system bar, at most 480 wide, in the sheet's colours and type with a corner
 * radius of 18: the emblem, the line (announced politely once, never focused), and two equal buttons, "See how it
 * helps" (the accent) and "Not now" (the tint). No timeout: it stays until a button, or until the SDK takes it back
 * (a take starts, the app leaves).
 */
internal object SharingCards {
    private val main = Handler(Looper.getMainLooper())

    fun show(activity: Activity, sharing: Sharing, r: Sharing.SheetRequest.Card, theme: SharingTheme) {
        val content = activity.findViewById<ViewGroup>(android.R.id.content) as? FrameLayout
        if (content == null || activity.isFinishing) {
            sharing.notShown(r)
            return
        }
        if (!r.shown()) return
        val c = sharing.copy
        val k = SheetKit(activity, theme.look(activity, c))
        var done = false
        lateinit var view: View
        fun remove() {
            if (done) return
            done = true
            content.removeView(view)
        }
        view = card(k, r.line, r.openLabel, r.notNowLabel, onOpen = { remove(); r.open() }, onNotNow = { remove(); r.notNow() })
        r.onDismiss = { main.post { remove() } }
        val dm = activity.resources.displayMetrics
        val side = k.dp(16f)
        val lp = FrameLayout.LayoutParams(min(dm.widthPixels - 2 * side, k.dp(SheetDesign.CARD_MAX_WIDTH)), ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL)
        // above the navigation bar where the app draws behind it
        val frame = android.graphics.Rect()
        content.getWindowVisibleDisplayFrame(frame)
        val at = IntArray(2)
        content.getLocationInWindow(at)
        lp.bottomMargin = side + maxOf(0, at[1] + content.height - frame.bottom)
        content.addView(view, lp)
    }

    /** The card's views. */
    internal fun card(k: SheetKit, line: String, open: String, notNow: String, onOpen: () -> Unit, onNotNow: () -> Unit): View {
        val box = LinearLayout(k.ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = k.rounded(k.c.background, CARD_RADIUS)
            elevation = k.dpf(6f)
            val p = k.dp(16f)
            setPadding(p, p, p, p)
            // touches on the card stay on the card
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val row = LinearLayout(k.ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val emblem = FrameLayout(k.ctx).apply {
            background = k.rounded(k.c.tint, SheetDesign.EMBLEM_RADIUS)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(android.widget.ImageView(k.ctx).apply { setImageDrawable(SheetIconDrawable(SheetIcon.WAVEFORM, k.c.accentInk)) },
                FrameLayout.LayoutParams(k.dp(SheetDesign.GLYPH), k.dp(SheetDesign.GLYPH), android.view.Gravity.CENTER))
        }
        val text = k.body(line).apply {
            setTextColor(k.c.text)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val e = LinearLayout.LayoutParams(k.dp(SheetDesign.EMBLEM), k.dp(SheetDesign.EMBLEM))
        val t = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        if (k.look.rtl) {
            t.rightMargin = k.dp(12f)
            row.addView(text, t)
            row.addView(emblem, e)
        } else {
            t.leftMargin = k.dp(12f)
            row.addView(emblem, e)
            row.addView(text, t)
        }
        box.addView(row)
        val o = k.button(open, primary = true).apply { setOnClickListener { onOpen() } }
        val n = k.button(notNow, primary = false).apply { setOnClickListener { onNotNow() } }
        box.addView(k.buttonRow(o, n), k.gap(12f))
        return box
    }

    /** The card's corner radius (20.6): 18 at the design's scale. */
    const val CARD_RADIUS = 18f
}

/**
 * The settings switch's taps (SDK 4.1.2), for both toolkits' settings rows: run in the order they came, off the main
 * thread (turning sharing off ends the upload in progress, which can take up to three seconds), one at a time. While
 * taps wait, the rows draw the learner's last tap and leave the state's changes aside; once none waits they draw the
 * state again ([Sharing.isOnFlow]).
 */
internal object SettingsTaps {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "quranlab-sharing-switch").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    /** [sharing]'s switch to [on]; [done] runs on the main thread afterwards, whatever came of it. */
    fun setOn(sharing: Sharing, on: Boolean, done: () -> Unit) {
        io.execute {
            try {
                sharing.setOn(on)
            } catch (_: Exception) {
                // the state says what is in force; the rows draw it again after [done]
            } finally {
                main.post(done)
            }
        }
    }
}

/**
 * The settings rows, ready to place in an app's settings screen: "Share my recitations" (a switch:
 * off ends the upload in progress and deletes the unsent queue, whatever words the learner agreed to), "What is
 * shared", "Delete what I shared", and the recovery code (once something was shared). Deletion and the code open the
 * SDK's own dialogs, after the learner confirms. Since 3.1.1 in the colours and type of the sharing sheet. Since 4.1.2
 * the switch slides between on and off, and while the rows are on screen they follow every change of the state
 * (`client.sharing.isOnFlow`), such as a deletion from the app's own row; [refresh] is no longer needed for that.
 *
 * An app that draws its own rows instead uses `client.sharing.isOnFlow` and `setOn` for the switch and
 * `showWhatIsShared`, `confirmDelete` and `showRecoveryCode` for the other three.
 *
 * ```
 * settingsLayout.addView(SharingSettingsView(activity, client))
 * ```
 */
public class SharingSettingsView @JvmOverloads constructor(
    private val activity: Activity,
    client: TajweedClient,
    private val theme: SharingTheme = SharingTheme.current,
) : LinearLayout(activity) {
    private val sharing: Sharing = client.cloud.sharing
    private val toggle: SheetSwitch

    /** Taps of the switch not yet run ([SettingsTaps]). */
    private var pending = 0
    private var watch: Job? = null

    init {
        orientation = VERTICAL
        val c = sharing.copy
        val k = SheetKit(activity, theme.look(activity, c))
        // left to right always: the rows mirror themselves in a right to left deck (SheetKit)
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        val type = SheetDesign.body(k.look.script).scaled(k.look.bodyScale)
        val (switchRow, sw) = k.switchRow(c["settings.toggle"], type, 8f) { on ->
            pending++
            SettingsTaps.setOn(sharing, on) {
                pending--
                if (pending == 0) refresh()
            }
        }
        toggle = sw
        toggle.set(sharing.isOn, notify = false)
        switchRow.minimumHeight = k.dp(SheetDesign.SETTINGS_ROW)
        addView(switchRow, rowParams())
        addView(rowText(k, type, c["settings.what"]) { SharingDialogs.whatIsShared(activity, sharing, theme) }, rowParams())
        addView(rowText(k, type, c["settings.delete"]) { SharingDialogs.confirmDelete(activity, sharing, theme) { refresh() } }, rowParams())
        addView(rowText(k, type, c["recovery.reveal"]) { SharingDialogs.showRecoveryCode(activity, sharing, theme) }, rowParams())
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // the state as it is now, then every change of it while the rows are on screen
        watch?.cancel()
        watch = CoroutineScope(Dispatchers.Main.immediate).launch {
            sharing.isOnFlow.collect { on -> if (pending == 0) toggle.set(on, notify = false) }
        }
    }

    override fun onDetachedFromWindow() {
        watch?.cancel()
        watch = null
        super.onDetachedFromWindow()
    }

    private fun rowParams() = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun rowText(k: SheetKit, type: SheetDesign.Type, s: String, click: () -> Unit) = k.text(s, type, k.c.text).apply {
        val p = k.dp(12f)
        setPadding(0, p, 0, p)
        minHeight = k.dp(SheetDesign.SETTINGS_ROW)
        gravity = android.view.Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        setOnClickListener { click() }
    }

    /** Re-reads the state. Since 4.1.2 the rows follow the state by themselves while they are on screen. */
    public fun refresh() { toggle.set(sharing.isOn, notify = false) }
}
