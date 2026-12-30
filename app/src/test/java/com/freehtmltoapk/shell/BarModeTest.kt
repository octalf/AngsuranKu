package com.freehtmltoapk.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * "Hide status bar only" (customer request 2026-11-26): the status bar goes, the navigation buttons
 * stay and the page ends above them, through every path that touches the bars.
 */
class BarModeTest {
    @Test fun builderChoice() {
        assertEquals(BarMode.NONE, BarMode.fromConfig(fullscreen = false, hideStatusBar = false))
        assertEquals(BarMode.STATUS, BarMode.fromConfig(fullscreen = false, hideStatusBar = true))
        assertEquals(BarMode.ALL, BarMode.fromConfig(fullscreen = true, hideStatusBar = false))
        assertEquals(BarMode.ALL, BarMode.fromConfig(fullscreen = true, hideStatusBar = true))
    }

    @Test fun pageCall() {
        assertEquals(BarMode.STATUS, BarMode.fromPage("status"))
        assertEquals(BarMode.STATUS, BarMode.fromPage(" Status "))
        assertEquals(BarMode.ALL, BarMode.fromPage("all"))
        assertEquals(BarMode.ALL, BarMode.fromPage("true"))
        assertEquals(BarMode.NONE, BarMode.fromPage("none"))
        assertEquals(BarMode.NONE, BarMode.fromPage("false"))
        assertNull(BarMode.fromPage("sideways"))
        assertNull(BarMode.fromPage(null))
    }

    @Test fun videoHidesBothThenTheAppModeComesBack() {
        for (m in BarMode.values()) {
            assertEquals(BarMode.ALL, BarMode.shown(m, videoFullscreen = true))
            assertEquals(m, BarMode.shown(m, videoFullscreen = false))
        }
        assertTrue(BarMode.STATUS.hidesStatus); assertFalse(BarMode.STATUS.hidesNav)
        assertTrue(BarMode.ALL.hidesStatus); assertTrue(BarMode.ALL.hidesNav)
        assertFalse(BarMode.NONE.hidesStatus); assertFalse(BarMode.NONE.hidesNav)
    }

    @Test fun pageEndsAboveTheNavigationButtons() {
        // Portrait, 3-button navigation 144 px, status bar 96 px (stable value before Android 11), no notch drawn into.
        assertArrayEquals(intArrayOf(0, 144, 0, 0), BarInsets.of(BarMode.STATUS, 96, 144, 0, 0, cutoutTop = 0))
        // A notch the app draws into: the page still starts below it.
        assertArrayEquals(intArrayOf(80, 144, 0, 0), BarInsets.of(BarMode.STATUS, 96, 144, 0, 0, cutoutTop = 80))
        // Landscape: the buttons are at the side and keep their space there.
        assertArrayEquals(intArrayOf(0, 0, 0, 132), BarInsets.of(BarMode.STATUS, 96, 0, 0, 132, cutoutTop = 0))
        assertArrayEquals(intArrayOf(0, 0, 0, 0), BarInsets.of(BarMode.ALL, 96, 144, 0, 132, cutoutTop = 80))
        assertArrayEquals(intArrayOf(96, 144, 0, 0), BarInsets.of(BarMode.NONE, 96, 144, 0, 0, cutoutTop = 0))
    }

    @Test fun underTheCameraHoleOnlyWhenAsked() {
        // Galaxy A36 numbers: status bar 101, hole 92, buttons 135.
        // New projects / FreeApp.fullscreen('status'): the page goes up under the hole, like Fullscreen.
        assertArrayEquals(intArrayOf(0, 135, 0, 0), BarInsets.of(BarMode.STATUS, 92, 135, 0, 0, cutoutTop = 92, underCutout = true))
        // Landscape: the hole's side strip is used too, the buttons keep theirs.
        assertArrayEquals(intArrayOf(0, 0, 0, 135), BarInsets.of(BarMode.STATUS, 0, 0, 92, 135, cutoutTop = 0, underCutout = true, barsLeft = 0, barsRight = 135))
        // Projects saved before 2026-11-26: exactly the released layout, page below the hole.
        assertArrayEquals(intArrayOf(92, 135, 0, 0), BarInsets.of(BarMode.STATUS, 92, 135, 0, 0, cutoutTop = 92))
        assertArrayEquals(intArrayOf(0, 0, 92, 135), BarInsets.of(BarMode.STATUS, 0, 0, 92, 135, cutoutTop = 0, barsLeft = 0, barsRight = 135))
        // Other modes ignore the flag.
        assertArrayEquals(intArrayOf(92, 135, 0, 0), BarInsets.of(BarMode.NONE, 92, 135, 0, 0, cutoutTop = 92, underCutout = true))
        assertArrayEquals(intArrayOf(0, 0, 0, 0), BarInsets.of(BarMode.ALL, 92, 135, 0, 0, cutoutTop = 92, underCutout = false))
    }

    @Test fun holeFlagWiring() {
        assertTrue(src("ShellConfig.kt").contains("json.optBoolean(\"statusUnderCutout\", false)"))
        assertTrue(src("ShellLayout.kt").contains("val underCutout = statusUnderCutout && config.drawUnderCutout"))
        assertTrue(src("NativeBridge.kt").contains("if (it == BarMode.STATUS) activity.statusUnderCutout = true"))
    }

    private fun src(name: String) = File("src/main/java/com/freehtmltoapk/shell/$name").readText()

    @Test fun everyPathGoesThroughTheOneBarState() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("setBarMode(BarMode.fromConfig(config.fullscreen, config.hideStatusBar))"))
        // Re-applied when focus comes back (dialog, ad, picker) and after rotation.
        val focus = main.substringAfter("override fun onWindowFocusChanged").substringBefore("override fun ")
        assertTrue(focus.contains("applySystemBars()"))
        // Existing apps that hide no bar: nothing new runs on focus or rotation.
        assertTrue(focus.contains("shownBarMode != BarMode.NONE"))
        val rotation = main.substringAfter("override fun onConfigurationChanged").substringBefore("config.darkMode != \"auto\"")
        assertTrue("bars must be re-applied before the dark-mode early return", rotation.contains("applySystemBars()"))
        assertTrue(rotation.contains("shownBarMode != BarMode.NONE"))
        // Leaving a video's own fullscreen returns to the app's mode, not to "both bars shown".
        val chrome = src("ShellChromeClient.kt").substringAfter("override fun onHideCustomView").substringBefore("override fun ")
        assertTrue(chrome.contains("applySystemBars()"))
        assertFalse(chrome.contains("config.fullscreen"))
        // Insets come from the shown mode.
        assertTrue(src("ShellLayout.kt").contains("BarInsets.of(shownBarMode"))
        // The old one-off paths are gone.
        for (f in File("src").walkTopDown().filter { it.isFile && it.extension == "kt" && !it.invariantSeparatorsPath.startsWith("src/test/") }) {
            val t = f.readText()
            assertFalse(f.name, t.contains("hideStatusOnly(") || t.contains("applyFullscreen(") || t.contains("isFullscreen"))
        }
    }

    @Test fun pageApiPassesStatusThrough() {
        val bridge = src("NativeBridge.kt")
        assertTrue(bridge.contains("fun setBarMode(mode: String?)"))
        assertTrue(bridge.contains("fun getBarMode(): String"))
        val shim = bridge.substringAfter("fullscreen: function(on){").substringBefore("},")
        // 'status' reaches the shell; true/false keep their old meaning (both bars hidden / shown).
        assertTrue(shim.contains("on === 'status'"))
        assertTrue(shim.contains("(on ? 'all' : 'none')"))
        assertFalse("fullscreen() with no argument must keep leaving fullscreen", shim.contains("getBarMode"))
        assertTrue(bridge.contains("barMode: function(){ return A.getBarMode(); }"))
    }

    // Customer 2026-12-18 (bottom tabs floated a nav bar's height above the buttons): the WebView must not get
    // the insets we already padded, or env(safe-area-inset-bottom) and the keyboard count twice.
    @Test fun webViewGetsOnlyTheInsetsNotPaddedAway() {
        assertArrayEquals(intArrayOf(0, 0, 0, 0), BarInsets.remaining(intArrayOf(0, 63, 0, 126), intArrayOf(0, 63, 0, 126)))
        // Status bar hidden: its space is the page's, so the page still sees the top inset.
        assertArrayEquals(intArrayOf(0, 63, 0, 0), BarInsets.remaining(intArrayOf(0, 63, 0, 126), intArrayOf(0, 0, 0, 126)))
        assertArrayEquals(intArrayOf(0, 0, 0, 0), BarInsets.remaining(intArrayOf(0, 0, 0, 126), intArrayOf(0, 0, 0, 900)))
        val layout = src("ShellLayout.kt")
        assertFalse("the root must not pass the full insets on", layout.contains("applyInsets(insets); insets }"))
        assertTrue(layout.contains("insets.inset(pad[2], pad[0], pad[3], usedBottom)"))
    }
}
