package com.freehtmltoapk.shell

import android.content.Context
import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import org.json.JSONObject

internal fun MainActivity.buildLayout() {
    root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    topBar = View(this).apply { setBackgroundColor(statusColor) }
    bottomBar = View(this).apply { setBackgroundColor(navColor) }
    content = FrameLayout(this).apply { setBackgroundColor(pageBackground) }
    webView = (firstWebView ?: WebView(this)).apply { setBackgroundColor(pageBackground) }
    firstWebView = null
    content.addView(webView, FrameLayout.LayoutParams(-1, -1))

    progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = android.content.res.ColorStateList.valueOf(config.progressColor)
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
        visibility = View.GONE
    }
    content.addView(progress, FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP).apply { topMargin = -dp(1) })

    refreshSpinner = RefreshIndicator(this).apply {
        setColors(isNightMode(), null)
        visibility = View.GONE
    }
    content.addView(refreshSpinner, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(8) })

    chrome = NavChrome(this, MonetizeRules.navWithRestore(config))
    root.addView(topBar, LinearLayout.LayoutParams(-1, 0))
    chrome.buildToolbar()?.let { root.addView(it) }
    adTop = FrameLayout(this).apply { visibility = View.GONE }
    root.addView(adTop, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
    if (config.externalLinks == "inapp" && config.externalCloseButton) {
        closeButton = buildCloseButton()
        root.addView(closeButton, LinearLayout.LayoutParams(-1, dp(44)))
    }
    root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
    adBottom = FrameLayout(this).apply { visibility = View.GONE }
    root.addView(adBottom, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
    chrome.buildTabs()?.let { root.addView(it) }
    root.addView(bottomBar, LinearLayout.LayoutParams(-1, 0))
    setContentView(root)
    chrome.attachDrawer(window.decorView as ViewGroup)

    // targetSdk 35 forces edge-to-edge, so we paint our own bar backgrounds and pad for insets/IME.
    if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
    else @Suppress("DEPRECATION") {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
    if (Build.VERSION.SDK_INT >= 28) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (config.drawUnderCutout) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
        }
    }
    if (Build.VERSION.SDK_INT >= 29) { window.isNavigationBarContrastEnforced = false; window.isStatusBarContrastEnforced = false }
    // The WebView gets only what our own padding did not already take, so a page's env(safe-area-inset-*)
    // and the keyboard are not counted twice (customer 2026-12-18: bottom tabs floated one nav bar above it).
    root.setOnApplyWindowInsetsListener { _, insets -> applyInsets(insets) }
    updateBarIcons()
}

@Suppress("DEPRECATION")
internal fun MainActivity.applyInsets(insets: WindowInsets): WindowInsets {
    val top: Int; val bottom: Int; val left: Int; val right: Int; val ime: Int; val cutoutTop: Int
    val barsLeft: Int; val barsRight: Int
    if (Build.VERSION.SDK_INT >= 30) {
        val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        top = sys.top; bottom = sys.bottom; left = sys.left; right = sys.right
        cutoutTop = insets.getInsets(WindowInsets.Type.displayCutout()).top
        val bars = insets.getInsets(WindowInsets.Type.systemBars())
        barsLeft = bars.left; barsRight = bars.right
        ime = insets.getInsets(WindowInsets.Type.ime()).bottom
    } else {
        top = insets.systemWindowInsetTop; bottom = insets.systemWindowInsetBottom
        left = insets.systemWindowInsetLeft; right = insets.systemWindowInsetRight
        cutoutTop = if (Build.VERSION.SDK_INT >= 28) insets.displayCutout?.safeInsetTop ?: 0 else 0
        barsLeft = left; barsRight = right
        ime = 0 // pre-30 adjustResize already shrinks the window
    }
    // Hidden bars give their space to the page; with only the status bar hidden the page still ends
    // above the navigation buttons (and beside them in landscape).
    val underCutout = statusUnderCutout && config.drawUnderCutout
    val pad = BarInsets.of(shownBarMode, top, bottom, left, right, cutoutTop, underCutout, barsLeft, barsRight)
    topBar.layoutParams = (topBar.layoutParams as LinearLayout.LayoutParams).apply { height = pad[0] }
    val usedBottom = maxOf(pad[1], ime)
    bottomBar.layoutParams = (bottomBar.layoutParams as LinearLayout.LayoutParams).apply { height = usedBottom }
    root.setPadding(pad[2], 0, pad[3], 0)
    root.setBackgroundColor(navColor)
    // What the children (the WebView) still overlap: the bars and keyboard minus the space we reserved above.
    return if (Build.VERSION.SDK_INT >= 29) insets.inset(pad[2], pad[0], pad[3], usedBottom)
    else {
        val r = BarInsets.remaining(intArrayOf(left, top, right, bottom), intArrayOf(pad[2], pad[0], pad[3], usedBottom))
        insets.replaceSystemWindowInsets(r[0], r[1], r[2], r[3])
    }
}

/**
 * Bar colours for the current light/dark mode. In dark mode without an explicit dark colour, a
 * light bar colour (the default white) becomes the dark page background (or black), so the app no
 * longer shows a white top bar above a dark page; a dark or brand colour the owner chose is kept.
 */

/** First launch only: ask for the permissions the developer chose to request up front. */
internal fun MainActivity.askLaunchPermissions() {
    val prefs = getSharedPreferences("fhta_perm", Context.MODE_PRIVATE)
    if (prefs.getBoolean("launch_asked", false)) return
    val perms = config.launchPermissions.filter { hasDeclared(it) && (it != Manifest.permission.POST_NOTIFICATIONS || Build.VERSION.SDK_INT >= 33) &&
        (it != Manifest.permission.ACTIVITY_RECOGNITION || Build.VERSION.SDK_INT >= 29) &&
        (!it.startsWith("android.permission.READ_MEDIA_") || Build.VERSION.SDK_INT >= 33) }
    if (perms.isEmpty()) return
    prefs.edit().putBoolean("launch_asked", true).apply()
    requestRuntime(perms.toTypedArray(), anyGranted = true) { dispatchEvent("fhta:launchPermissions", JSONObject().put("done", true)) }
}

/** Android System WebView is missing, disabled or updating: say what to do instead of crashing on launch. */
internal fun MainActivity.showNoWebViewScreen() {
    val pad = dp(28)
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER; setPadding(pad, pad, pad, pad)
        setBackgroundColor(Color.WHITE)
    }
    box.addView(android.widget.TextView(this).apply {
        text = "This app needs Android System WebView.\n\nIt is missing, turned off or being updated on this phone. Update or turn it on in Google Play, then open the app again."
        textSize = 17f; setTextColor(Color.BLACK); gravity = android.view.Gravity.CENTER
    })
    box.addView(android.widget.Button(this).apply {
        text = "Open Google Play"
        setOnClickListener {
            safeStart(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.webview")))
                || safeStart(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")))
        }
    }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })
    setContentView(box)
}
