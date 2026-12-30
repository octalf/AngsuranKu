package com.freehtmltoapk.shell

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar

internal fun MainActivity.showSplash() {
    val frame = FrameLayout(this).apply {
        setBackgroundColor(config.splashBackground)
        isClickable = true
    }
    val custom: Bitmap? = try { assets.open("fhta/splash.png").use { BitmapFactory.decodeStream(it) } } catch (e: Exception) { null }
    if (custom != null && config.splashFullImage) {
        frame.addView(ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(custom) }, FrameLayout.LayoutParams(-1, -1))
        // Optional loader over the full-screen image, near the bottom.
        if (config.splashLoaderOverImage) splashLoaderView()?.let { (v, lp) ->
            frame.addView(v, FrameLayout.LayoutParams(lp.width, lp.height, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(72) })
        }
    } else {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val size = dp(config.splashIconSizeDp.coerceIn(48, 320))
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (custom != null) setImageBitmap(custom) else setImageDrawable(applicationInfo.loadIcon(packageManager))
            if (config.splashIconRadiusDp > 0) {
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(config.splashIconRadiusDp).toFloat())
                }
            }
        }
        column.addView(image, LinearLayout.LayoutParams(size, size))
        if (config.splashTagline.isNotBlank()) column.addView(android.widget.TextView(this).apply {
            text = config.splashTagline
            setTextColor(if (isLight(config.splashBackground)) Color.parseColor("#374151") else Color.parseColor("#E5E7EB"))
            textSize = 16f; gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), 0)
        })
        splashLoaderView()?.let { (v, lp) -> column.addView(v, LinearLayout.LayoutParams(lp.width, lp.height).apply { topMargin = dp(28) }) }
        frame.addView(column, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
    }
    // The video splash plays over everything above (which stays as the fallback if the video cannot play).
    if (SplashVideo.shouldPlay(this, config.splashVideo)) {
        val v = SplashVideo(this, config.splashVideo!!) { runOnUiThread { if (splashPageReady || !config.splashWaitForLoad) hideSplashSoon() } }
        splashVideo = v
        // The frame paints the background: a TextureView throws on setBackground (found on the phone 2026-11-13).
        frame.addView(v.view(), FrameLayout.LayoutParams(-1, -1))
        if (v.skip) frame.setOnClickListener { v.finish(); splash?.let { s -> s.removeCallbacks(splashHide); s.post(splashHide) } }
    }
    (window.decorView as ViewGroup).addView(frame, ViewGroup.LayoutParams(-1, -1))
    splash = frame
    splashShownAt = System.currentTimeMillis()
    if (!config.splashWaitForLoad) hideSplashSoon() else splashFallback.postDelayed({ hideSplashSoon() }, 10_000) // cleared in onDestroy
}

/** The splash loader with its configured size/thickness/colour, or null for "none". */
internal fun MainActivity.splashLoaderView(): Pair<View, ViewGroup.LayoutParams>? {
    val tint = android.content.res.ColorStateList.valueOf(config.splashLoaderColor)
    return when (config.splashLoader) {
        "circle" -> {
            val px = dp(config.splashLoaderSizeDp)
            Pair(ProgressBar(this).apply { indeterminateTintList = tint }, ViewGroup.LayoutParams(px, px))
        }
        "bar" -> Pair(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true; indeterminateTintList = tint
        }, ViewGroup.LayoutParams(dp(config.splashLoaderSizeDp * 4), dp(config.splashLoaderThicknessDp)))
        else -> null
    }
}

internal fun MainActivity.hideSplashSoon() {
    splashPageReady = true
    val s = splash ?: return
    // A video still playing: the splash goes when it ends (SplashVideo calls back), never cutting it off.
    if (splashVideo?.done == false) return
    val wait = (config.splashMinMs - (System.currentTimeMillis() - splashShownAt)).coerceAtLeast(0)
    s.postDelayed(splashHide, wait)
}
