package com.freehtmltoapk.shell

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.Toast
import kotlin.math.abs
import com.freehtmltoapk.shell.ShellStrings as S

/** Pull-to-refresh and optional horizontal swipe for back/forward, without androidx. */
@SuppressLint("ClickableViewAccessibility")
internal fun MainActivity.setupGestures() {
    var downX = 0f; var downY = 0f; var atTop = false
    val threshold = dp(110)
    webView.setOnTouchListener { _, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; atTop = webView.scrollY == 0 }
            MotionEvent.ACTION_MOVE -> if (config.pullToRefresh && webView.title != "Kartu Tagihan" && atTop) {
                val dy = e.y - downY
                if (dy > dp(24) && abs(e.x - downX) < dy && webView.scrollY == 0) {
                    if (!refreshSpinner.isSpinning) {
                        refreshSpinner.visibility = View.VISIBLE
                        val f = (dy - dp(24)) / threshold
                        refreshSpinner.translationY = (dy - dp(24)).coerceAtMost(threshold.toFloat()) * 0.6f
                        refreshSpinner.alpha = f.coerceIn(0.3f, 1f)
                        refreshSpinner.scaleX = (0.6f + 0.4f * f).coerceAtMost(1f); refreshSpinner.scaleY = refreshSpinner.scaleX
                        refreshSpinner.setPull(f)
                    }
                } else if (refreshSpinner.visibility == View.VISIBLE && !refreshSpinner.isSpinning && dy <= dp(24)) refreshSpinner.visibility = View.GONE
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dy = e.y - downY; val dx = e.x - downX
                if (refreshSpinner.isSpinning) { /* already refreshing */ }
                else if (config.pullToRefresh && webView.title != "Kartu Tagihan" && atTop && dy - dp(24) > threshold && webView.scrollY == 0) {
                    refreshSpinner.startSpinning()
                    reloadPage()
                    refreshSpinner.postDelayed({ hideRefreshSpinner() }, 3000)
                } else hideRefreshSpinner()
                if (config.swipeNavigation && abs(dx) > dp(160) && abs(dy) < dp(60) && e.actionMasked == MotionEvent.ACTION_UP) {
                    val edge = dp(32)
                    if (dx > 0 && downX < edge && webView.canGoBack()) webView.goBack()
                    else if (dx < 0 && downX > webView.width - edge && webView.canGoForward()) webView.goForward()
                }
            }
        }
        false
    }
}

internal fun MainActivity.hideRefreshSpinner() {
    if (refreshSpinner.visibility != View.VISIBLE) return
    refreshSpinner.animate().alpha(0f).scaleX(0.4f).scaleY(0.4f).setDuration(180).withEndAction {
        refreshSpinner.visibility = View.GONE; refreshSpinner.translationY = 0f
        refreshSpinner.scaleX = 1f; refreshSpinner.scaleY = 1f
        refreshSpinner.stopSpinning()
    }.start()
}

/** True while our offline/error page is on screen (WebView 155 reports it as an empty data: URL after a reload). */
internal fun MainActivity.onErrorPage(): Boolean {
    val u = webView.url
    return showingErrorPage || u == MainActivity.ERROR_URL || (failedUrl != null && u != null && u.startsWith("data:"))
}

internal fun MainActivity.reloadPage() = runOnUiThread {
    if (onErrorPage()) {
        // Retrying while still offline would only rebuild the same error page.
        if (!isOnline()) { Toast.makeText(this, S.get(S.K.OFFLINE_T), Toast.LENGTH_SHORT).show(); return@runOnUiThread }
        showingErrorPage = false
        webView.loadUrl(failedUrl ?: homeUrl)
    } else webView.reload()
}

/**
 * Back from an error page: skip the error entry and the URL that failed (going back to it would
 * just fail again) and land on the last good page; false when there is none.
 */
internal fun MainActivity.backPastError(): Boolean = backSkipping(failedUrl)

/** Goes back to the nearest real page, skipping error-page entries (and [alsoSkip]); false when there is none. */
internal fun MainActivity.backSkipping(alsoSkip: String?): Boolean {
    val list = webView.copyBackForwardList()
    val skip = alsoSkip?.trimEnd('/')
    var i = list.currentIndex - 1
    while (i >= 0) {
        val u = list.getItemAtIndex(i)?.url
        if (u != null && u != MainActivity.ERROR_URL && !u.startsWith("data:") && u.trimEnd('/') != skip) break
        i--
    }
    if (i < 0) return false
    showingErrorPage = false
    webView.goBackOrForward(i - list.currentIndex)
    return true
}

internal fun MainActivity.loadHome() = webView.loadUrl(homeUrl)
