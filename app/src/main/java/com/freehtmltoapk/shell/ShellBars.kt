package com.freehtmltoapk.shell

import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.LinearLayout

internal fun MainActivity.computeBarColors() {
    statusColor = blend(barColorFor(config.statusBarColor, config.statusBarColorDark), config.statusBarAlpha)
    navColor = blend(barColorFor(config.navBarColor, config.navBarColorDark), config.navBarAlpha)
}

internal fun MainActivity.barColorFor(light: Int, dark: Int?): Int = pickBarColor(isNightMode(), light, dark, config.backgroundColorDark)

/**
 * A bar's colour now. At night only plain white turns dark: every app starts with white bars, so white can not be
 * told apart from "never chosen". Any other colour, light ones too, was picked by the creator and stays.
 */
internal fun pickBarColor(night: Boolean, light: Int, dark: Int?, backgroundDark: Int?): Int = when {
    !night -> light
    dark != null -> dark
    (light and 0xFFFFFF) == 0xFFFFFF -> backgroundDark ?: Color.BLACK
    else -> light
}

internal fun MainActivity.buildCloseButton(): View = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    visibility = View.GONE
    setPadding(dp(16), 0, dp(4), 0)
    val lock = android.widget.TextView(context).apply { text = "🔒"; textSize = 12f; setPadding(0, 0, dp(8), 0) }
    val host = android.widget.TextView(context).apply {
        textSize = 14f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    val x = android.widget.TextView(context).apply {
        text = "✕"; textSize = 20f; gravity = Gravity.CENTER; includeFontPadding = false
        contentDescription = "Close"
        isClickable = true; isFocusable = true
        val ripple = android.util.TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)) setBackgroundResource(ripple.resourceId)
        setOnClickListener { closeExternalSite() }
    }
    addView(lock, LinearLayout.LayoutParams(-2, -2))
    addView(host, LinearLayout.LayoutParams(0, -2, 1f))
    addView(x, LinearLayout.LayoutParams(dp(44), dp(44)))
    closeHost = host; closeX = x
    lock.tag = "lock"
    styleCloseButton()
}

internal fun MainActivity.styleCloseButton() {
    val bar = closeButton as? LinearLayout ?: return
    val night = isNightMode()
    val fg = if (night) Color.rgb(0xE8, 0xEA, 0xED) else Color.rgb(0x20, 0x21, 0x24)
    bar.setBackgroundColor(if (night) Color.rgb(0x20, 0x21, 0x24) else Color.rgb(0xF1, 0xF3, 0xF4))
    closeHost?.setTextColor(fg); closeX?.setTextColor(fg)
}

/** Shows the bar only while the main frame is on a website that is not the app's own. */
internal fun MainActivity.updateCloseButton(url: String?) {
    val b = closeButton ?: return
    val uri = url?.let { Uri.parse(it) }
    val external = uri != null && url != MainActivity.ERROR_URL && (uri.scheme == "http" || uri.scheme == "https") && !isOwnSite(uri)
    if (external) {
        closeHost?.text = uri!!.host?.removePrefix("www.") ?: url
        (b as? LinearLayout)?.findViewWithTag<View>("lock")?.visibility = if (uri.scheme == "https") View.VISIBLE else View.GONE
    }
    val show = external && customView == null
    if ((b.visibility == View.VISIBLE) != show) b.visibility = if (show) View.VISIBLE else View.GONE
}

/** Back to the last page of the app's own site, or the start page when there is none in history. */
internal fun MainActivity.closeExternalSite() {
    val list = webView.copyBackForwardList()
    var i = list.currentIndex - 1
    while (i >= 0) {
        val u = list.getItemAtIndex(i)?.url
        if (u != null && u != MainActivity.ERROR_URL && !u.startsWith("data:") && isOwnSite(Uri.parse(u))) break
        i--
    }
    if (i >= 0) webView.goBackOrForward(i - list.currentIndex) else loadHome()
}

internal fun MainActivity.setBarColors(status: String?, nav: String?) {
    barsFromPage = true
    if (status != null) statusColor = ShellConfig.parseColor(status, statusColor)
    if (nav != null) navColor = ShellConfig.parseColor(nav, navColor)
    topBar.setBackgroundColor(statusColor)
    bottomBar.setBackgroundColor(navColor)
    root.setBackgroundColor(navColor)
    updateBarIcons()
}

@Suppress("DEPRECATION")
internal fun MainActivity.updateBarIcons() {
    val lightStatus = when (config.statusIcons) { "dark" -> true; "light" -> false; else -> isLight(statusColor) }
    val lightNav = when (config.navIcons) { "dark" -> true; "light" -> false; else -> isLight(navColor) }
    if (Build.VERSION.SDK_INT >= 30) {
        val c = window.insetsController ?: return
        c.setSystemBarsAppearance(
            (if (lightStatus) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0) or
                (if (lightNav) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0),
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
    } else if (Build.VERSION.SDK_INT >= 23) {
        var flags = window.decorView.systemUiVisibility
        flags = if (lightStatus) flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        if (Build.VERSION.SDK_INT >= 26) {
            flags = if (lightNav) flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        }
        window.decorView.systemUiVisibility = flags
    }
}

/** Bars are painted views, so "transparency" mixes the bar color into the page background. */
internal fun MainActivity.blend(c: Int, alphaPercent: Int): Int {
    val a = alphaPercent.coerceIn(0, 100) / 100f
    val b = pageBackground
    return Color.rgb((Color.red(c) * a + Color.red(b) * (1 - a)).toInt(), (Color.green(c) * a + Color.green(b) * (1 - a)).toInt(), (Color.blue(c) * a + Color.blue(b) * (1 - a)).toInt())
}

internal fun MainActivity.isLight(c: Int): Boolean =
    (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) > 160

/** The app's (or the page's) choice of hidden bars; see [BarMode]. */
internal fun MainActivity.setBarMode(mode: BarMode) {
    barMode = mode
    applySystemBars()
}

/**
 * Puts the bars on screen as [MainActivity.shownBarMode] says. Called at start, on a mode change, when
 * a video enters or leaves its own fullscreen, after rotation and whenever the window gets focus back
 * (a dialog, an ad or another app can bring the bars back). Safe to call again with nothing changed.
 */
@Suppress("DEPRECATION")
internal fun MainActivity.applySystemBars() {
    val mode = shownBarMode
    if (Build.VERSION.SDK_INT >= 30) {
        window.insetsController?.let { c ->
            val hide = when (mode) { BarMode.ALL -> WindowInsets.Type.systemBars(); BarMode.STATUS -> WindowInsets.Type.statusBars(); BarMode.NONE -> 0 }
            val show = when (mode) { BarMode.ALL -> 0; BarMode.STATUS -> WindowInsets.Type.navigationBars(); BarMode.NONE -> WindowInsets.Type.systemBars() }
            if (show != 0) c.show(show)
            if (hide != 0) { c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; c.hide(hide) }
        }
    } else {
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (mode.hidesStatus) flags = flags or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        if (mode.hidesNav) flags = flags or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        // Keep the light-icon bits in the same write, so re-applying never flickers the icons.
        val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or (if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
        flags = flags or (window.decorView.systemUiVisibility and light)
        if (window.decorView.systemUiVisibility != flags) window.decorView.systemUiVisibility = flags
        updateBarIcons()
    }
    root.requestApplyInsets()
}

internal fun MainActivity.applyOrientation(value: String) {
    requestedOrientation = when (value) {
        "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        "sensor_portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        "sensor_landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        "sensor" -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
}
