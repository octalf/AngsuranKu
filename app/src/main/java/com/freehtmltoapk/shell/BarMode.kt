package com.freehtmltoapk.shell

/**
 * Which system bars the app hides. ONE state for every path: the creator's choice in the builder
 * (Fullscreen = ALL, "Hide status bar only" = STATUS), the page's `FreeApp.fullscreen(...)`, and a
 * video's own fullscreen (always ALL while it plays, then the app's mode again).
 * Pure Kotlin so the rules are unit-tested (BarModeTest).
 */
internal enum class BarMode {
    NONE, STATUS, ALL;

    val hidesStatus: Boolean get() = this != NONE
    val hidesNav: Boolean get() = this == ALL

    companion object {
        /** Fullscreen wins over "Hide status bar only" (the builder shows the second only while Fullscreen is off). */
        fun fromConfig(fullscreen: Boolean, hideStatusBar: Boolean): BarMode = when {
            fullscreen -> ALL
            hideStatusBar -> STATUS
            else -> NONE
        }

        /**
         * `FreeApp.fullscreen(arg)`: true / 'all' hide both bars, 'status' hides only the status bar,
         * false / 'none' show both. Anything else is not a mode: null, and the bars stay as they are.
         */
        fun fromPage(arg: String?): BarMode? = when (arg?.trim()?.lowercase()) {
            "true", "all", "1" -> ALL
            "status" -> STATUS
            "false", "none", "0", "" -> NONE
            else -> null
        }

        /** What is on screen: a video in its own fullscreen hides both bars, whatever the app's mode. */
        fun shown(app: BarMode, videoFullscreen: Boolean): BarMode = if (videoFullscreen) ALL else app
    }
}

/**
 * Space the shell keeps free for the system bars, as {top, bottom, left, right}.
 * ALL: nothing. NONE: the bars' (and cutout's) own insets.
 * STATUS: the navigation buttons keep their space, so the page ends above them (beside them in landscape).
 * At the top: with [underCutout] the page goes up under the camera hole like Fullscreen and the
 * cutout's side strip in landscape is used too ([barsLeft]/[barsRight] = bars without the cutout);
 * without it (projects saved before 2026-11-26) the page stays below the hole: [cutoutTop], as the
 * released shell did. Before Android 11 LAYOUT_STABLE keeps reporting the status bar's height after
 * it is hidden, so STATUS never takes [sysTop].
 */
internal object BarInsets {
    fun of(mode: BarMode, sysTop: Int, sysBottom: Int, sysLeft: Int, sysRight: Int, cutoutTop: Int,
           underCutout: Boolean = false, barsLeft: Int = sysLeft, barsRight: Int = sysRight): IntArray = when (mode) {
        BarMode.ALL -> intArrayOf(0, 0, 0, 0)
        BarMode.STATUS -> if (underCutout) intArrayOf(0, sysBottom, barsLeft, barsRight) else intArrayOf(cutoutTop, sysBottom, sysLeft, sysRight)
        BarMode.NONE -> intArrayOf(sysTop, sysBottom, sysLeft, sysRight)
    }

    /** Insets [sys] (left, top, right, bottom) left over after [used] (same order) was padded away; never negative. */
    fun remaining(sys: IntArray, used: IntArray): IntArray = IntArray(4) { maxOf(0, sys[it] - used[it]) }
}
