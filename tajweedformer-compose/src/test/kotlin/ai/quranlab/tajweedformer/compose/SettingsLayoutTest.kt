package ai.quranlab.tajweedformer.compose

import ai.quranlab.tajweedformer.SharingTheme
import ai.quranlab.tajweedformer.SheetKit
import ai.quranlab.tajweedformer.SheetSwitch
import ai.quranlab.tajweedformer.sharing.SheetDesign
import ai.quranlab.tajweedformer.sharing.SharingCopy
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The settings rows (SDK 4.1.2): the design's switch at rest exactly as before in both toolkits, its move between on
 * and off, and the app's own switch in its place in Compose (`SharingSettings(client, switch = ...)`), with the row
 * still the one switch for a screen reader and a tap, as tall as before, and mirrored by the deck.
 */
class SettingsLayoutTest : SheetTestBase() {
    private val white = 0xFFFFFFFF.toInt()

    private fun SemanticsNode.role() = config.getOrNull(SemanticsProperties.Role)
    private fun SemanticsNode.toggle() = config.getOrNull(SemanticsProperties.ToggleableState)

    /** The rows for [lang] and [on], over the light backdrop; what each callback heard. */
    private class Heard {
        val toggles = ArrayList<Boolean>()
        var what = 0
        var delete = 0
        var code = 0
    }

    private fun rows(lang: String, on: Boolean, heard: Heard = Heard(), dark: Boolean = false, style: SharingStyle = SharingStyle(),
                     switch: (@androidx.compose.runtime.Composable (Boolean, (Boolean) -> Unit) -> Unit)? = null) = screen(dark) {
        Box(Modifier.fillMaxWidth()) {
            SettingsRows(SharingCopy.forLanguage(lang), style, on, onToggle = { heard.toggles += it }, onWhat = { heard.what++ },
                onDelete = { heard.delete++ }, onCode = { heard.code++ }, switch = switch)
        }
    }

    /** The colour at the centre of a box of [p] (an ARGB picture), opaque. */
    private fun at(p: Picture, x: Float, y: Float) = p.at(x.toInt(), y.toInt()) or (0xFF shl 24)

    /**
     * The four rows in the deck's words and order; the first is one switch (role, state, its words) for a screen reader
     * and a tap; each of the others calls its own dialog. The design's switch at rest: the thumb (white) at the trailing
     * end when on and the leading end when off, the track in the accent or the off colour, mirrored in a right to left
     * deck. 48 dp a row at the default text size.
     */
    @Test fun theRowsAndTheDesignsSwitchAtRest() {
        for (lang in listOf("en", "ar")) for (dark in listOf(false, true)) for (on in listOf(false, true)) {
            val c = SharingCopy.forLanguage(lang)
            val what = "$lang dark=$dark on=$on"
            use(Case(lang, dark = dark))
            val heard = Heard()
            val v = rows(lang, on, heard, dark)
            var row = androidx.compose.ui.geometry.Rect.Zero
            val picture = shoot(v) {
                val nodes = v.nodes()
                val switches = nodes.filter { it.role() == Role.Switch }
                assertEquals("$what: one switch", 1, switches.size)
                val s = switches.single()
                assertEquals("$what: the switch's words", c["settings.toggle"], s.text())
                assertEquals("$what: its state", if (on) ToggleableState.On else ToggleableState.Off, s.toggle())
                row = s.rect()
                val labels = listOf(c["settings.what"], c["settings.delete"], c["recovery.reveal"])
                val texts = v.nodes(merged = false).mapNotNull { it.text() }
                assertEquals("$what: the rows in the deck's order", listOf(c["settings.toggle"]) + labels, texts)
                s.config[SemanticsActions.OnClick].action!!.invoke()
                for (l in labels) nodes.single { it.text() == l && it.config.contains(SemanticsActions.OnClick) }.config[SemanticsActions.OnClick].action!!.invoke()
            }
            assertEquals("$what: a tap on the row turns it the other way", listOf(!on), heard.toggles)
            assertEquals("$what: each row its own dialog", Triple(1, 1, 1), Triple(heard.what, heard.delete, heard.code))
            assertEquals("$what: 48 dp", px(SheetDesign.SETTINGS_ROW).toFloat(), row.height, 1f)
            // the design's switch at the trailing edge of the deck (the left in Arabic), centred in the row
            val k = SharingTheme(dark = dark).look(ctx, c).colors
            val rtl = c.rtl
            val w = px(SheetDesign.SWITCH_W).toFloat()
            val h = px(SheetDesign.SWITCH_H).toFloat()
            val left = if (rtl) row.left else row.right - w
            val cy = row.center.y
            val thumbX = left + SheetDesign.thumbCentre(w, h, px(SheetDesign.THUMB_INSET).toFloat(), if (on) 1f else 0f, rtl)
            assertEquals("$what: the thumb", white, at(picture, thumbX, cy))
            // the track beside the thumb, on the side away from it
            val trackX = if ((thumbX - left) < w / 2) left + w - h / 4 else left + h / 4
            assertEquals("$what: the track %06X".format(at(picture, trackX, cy) and 0xFFFFFF), if (on) k.accent else k.switchOff, at(picture, trackX, cy))
        }
    }

    /**
     * The app's own switch (here Material 3's, under the app's theme) in the design's place: it is given the state, and
     * its change is the row's tap; the row stays the only switch for a screen reader (Material's switch adds no node),
     * keeps its words and its height (the switch's own 48 dp touch padding does not make it taller), and the switch sits
     * at the trailing edge of the deck's direction.
     */
    @Test fun theAppsSwitchTakesTheDesignsPlace() {
        val brand = Color(0xFF6A1B9A)
        for (lang in listOf("en", "ar")) for (on in listOf(false, true)) {
            val c = SharingCopy.forLanguage(lang)
            val what = "$lang on=$on"
            use(Case(lang))
            val heard = Heard()
            var given: Boolean? = null
            var change: ((Boolean) -> Unit)? = null
            val v = screen(false) {
                MaterialTheme(colorScheme = lightColorScheme(primary = brand)) {
                    Box(Modifier.fillMaxWidth()) {
                        SettingsRows(c, SharingStyle(), on, onToggle = { heard.toggles += it }, onWhat = {}, onDelete = {}, onCode = {},
                            switch = { checked, onCheckedChange ->
                                given = checked
                                change = onCheckedChange
                                Switch(checked, onCheckedChange)
                            })
                    }
                }
            }
            var row = androidx.compose.ui.geometry.Rect.Zero
            var text = androidx.compose.ui.geometry.Rect.Zero
            shoot(v) {
                val nodes = v.nodes()
                val switches = nodes.filter { it.role() == Role.Switch }
                assertEquals("$what: one switch for a screen reader, the row", 1, switches.size)
                val s = switches.single()
                assertEquals("$what: its state", if (on) ToggleableState.On else ToggleableState.Off, s.toggle())
                // what a screen reader is given (the merged tree, where a cleared subtree has no nodes): one toggleable node
                assertEquals("$what: nothing else can be toggled", 1, nodes.count { it.config.contains(SemanticsProperties.ToggleableState) })
                assertEquals("$what: nothing else can be clicked in the row", 1,
                    nodes.count { it.config.contains(SemanticsActions.OnClick) && it.rect().overlaps(s.rect()) })
                row = s.rect()
                text = v.nodes(merged = false).single { it.text() == c["settings.toggle"] }.rect()
                s.config[SemanticsActions.OnClick].action!!.invoke()
            }
            assertEquals("$what: the switch is given the state", on, given)
            change!!.invoke(!on)
            assertEquals("$what: the row's tap and the switch's change are the same", listOf(!on, !on), heard.toggles)
            assertEquals("$what: as tall as the design's row", px(SheetDesign.SETTINGS_ROW).toFloat(), row.height, 1f)
            // the switch is beside the words, on their trailing side: the words end at least the gap before the row's end
            if (c.rtl) assertTrue("$what: the switch at the left", text.left >= row.left + px(SheetDesign.SWITCH_W + SheetDesign.ICON_GAP) - 1)
            else assertTrue("$what: the switch at the right", text.right <= row.right - px(SheetDesign.SWITCH_W + SheetDesign.ICON_GAP) + 1)
        }
    }

    /**
     * Compose: the design's switch moves between off and on in [SheetDesign.SWITCH_MS], on the frame clock: drawn at
     * once at first, then through values between the two ends, never back, and at rest on the new end.
     */
    @Test fun theDesignsSwitchSlidesInCompose() {
        use(Case("en"))
        val drawn = ArrayList<Float>()
        val v = screen(false) {
            var on by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                // two frames at rest, then the learner's tap
                withFrameNanos { }
                withFrameNanos { }
                on = true
            }
            val p by rememberSwitchProgress(on)
            Canvas(Modifier.size(10.dp)) { drawn += p }
        }
        frames.onFrame = { _, _ -> }
        paparazzi.gif(v, start = 0, end = 600, fps = 50)
        assertEquals("drawn at once at first", 0f, drawn.first(), 0f)
        assertEquals("at rest on the new end", 1f, drawn.last(), 0f)
        val between = drawn.filter { it > 0f && it < 1f }
        assertTrue("values between the ends: $drawn", between.size >= 3)
        assertTrue("it never goes back: $drawn", drawn.zipWithNext().all { (a, b) -> b >= a })
    }

    /**
     * Views: the same move, on the platform's animation clock. A state set before the switch is on screen is drawn at
     * once; a change on screen passes through values between the two ends; the drawing at rest is unchanged.
     */
    @Test fun theDesignsSwitchSlidesInViews() {
        use(Case("en"))
        val c = SharingCopy.forLanguage("en")
        val k = SheetKit(ctx, SharingTheme().look(ctx, c))
        val (row, sw) = k.switchRow(c["settings.toggle"], SheetDesign.body(SheetDesign.Script.LATIN), 8f) {}
        sw.set(true, notify = false)
        assertEquals("not on screen: at once", 1f, sw.progress, 0f)
        sw.set(false, notify = false)
        assertEquals(0f, sw.progress, 0f)
        val screen = FrameLayout(ctx).apply {
            setBackgroundColor(Screens.backdrop(false))
            addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val seen = ArrayList<Float>()
        var last: Picture? = null
        frames.onFrame = { i, shrunk ->
            seen += sw.progress
            if (i == 1) sw.set(true, notify = false)
            last = Picture.of(shrunk)
        }
        paparazzi.gif(screen, start = 0, end = 600, fps = 50)
        assertEquals("at rest before the change", 0f, seen.first(), 0f)
        assertEquals("at rest on the new end", 1f, seen.last(), 0f)
        assertTrue("values between the ends: $seen", seen.count { it > 0f && it < 1f } >= 3)
        assertTrue("it never goes back: $seen", seen.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(last != null)
        // the row is still one switch, checked now
        assertTrue(sw.isChecked)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, sw.importantForAccessibility)
        assertTrue("the whole row takes the tap", row.isClickable)
    }

    /** Views and Compose draw the design's switch at rest the same: the thumb and the track at the same pixels. */
    @Test fun theViewsAndComposeSwitchesAgreeAtRest() {
        for (lang in listOf("en", "ar")) for (on in listOf(false, true)) {
            val c = SharingCopy.forLanguage(lang)
            use(Case(lang))
            val k = SheetKit(ctx, SharingTheme().look(ctx, c))
            val sw = SheetSwitch(ctx, k.c, c.rtl)
            sw.set(on, notify = false)
            val w = px(SheetDesign.SWITCH_W)
            val h = px(SheetDesign.SWITCH_H)
            val views = FrameLayout(ctx).apply {
                setBackgroundColor(Screens.backdrop(false))
                addView(sw, FrameLayout.LayoutParams(w, h))
            }
            val a = shoot(views)
            val compose = screen(false) { SheetSwitchDrawing({ if (on) 1f else 0f }, rememberLook(SharingStyle(), c)) }
            val b = shoot(compose)
            var differ = 0
            for (y in 2 until h - 2) for (x in 2 until w - 2) {
                // anti-aliased edges may differ by a little; the fills must be the same
                if (SheetDesign.contrast(a.at(x, y) or (0xFF shl 24), b.at(x, y) or (0xFF shl 24)) > 1.2) differ++
            }
            assertTrue("$lang on=$on: $differ pixels differ", differ <= w * 2)
        }
    }
}
