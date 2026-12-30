package com.freehtmltoapk.shell

import android.content.Context
import android.Manifest
import android.view.View
import com.freehtmltoapk.shell.ShellStrings as S
import com.freehtmltoapk.shell.MainActivity.ErrorKind

internal fun MainActivity.isOnline(): Boolean {
    if (!hasDeclared(Manifest.permission.ACCESS_NETWORK_STATE)) return true
    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}

internal fun MainActivity.showOfflinePage(url: String?, description: String, kind: ErrorKind = ErrorKind.OFFLINE) {
    if (!config.offlinePage || isFinishing) return
    hideSplashSoon()
    failedUrl = url
    showingErrorPage = true
    val bg = String.format("#%06X", 0xFFFFFF and pageBackground)
    val accent = String.format("#%06X", 0xFFFFFF and config.progressColor)
    val dark = !isLight(pageBackground)
    val fg = if (dark) "#E5E7EB" else "#1F2937"
    val (icon, heading, message) = when (kind) {
        ErrorKind.OFFLINE -> Triple("&#128268;", S.get(S.K.OFFLINE_T), S.get(S.K.OFFLINE_M))
        ErrorKind.SERVER -> Triple("&#9888;&#65039;", S.get(S.K.SERVER_T), S.get(S.K.SERVER_M))
        ErrorKind.TIMEOUT -> Triple("&#9203;", S.get(S.K.TIMEOUT_T), S.get(S.K.TIMEOUT_M))
        ErrorKind.SSL -> Triple("&#128274;", S.get(S.K.SSL_T), S.get(S.K.SSL_M))
    }
    val html = """<!doctype html><html dir="${if (android.text.TextUtils.getLayoutDirectionFromLocale(java.util.Locale.getDefault()) == View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr"}"><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;background:$bg;color:$fg;font-family:system-ui,sans-serif;text-align:center}
.c{padding:32px;max-width:320px}.i{font-size:56px;margin-bottom:12px}h1{font-size:20px;margin:0 0 8px}p{opacity:.7;font-size:14px;margin:0 0 24px;line-height:1.5}
button{background:$accent;color:#fff;border:0;border-radius:24px;padding:12px 32px;font-size:15px;font-weight:600}</style></head>
<body><div class="c"><div class="i">${icon}</div><h1>${heading}</h1><p>${message}<br><small>${android.text.TextUtils.htmlEncode(description)}</small></p>
<button onclick="window.AndroidApp ? AndroidApp.reload() : history.back()">${android.text.TextUtils.htmlEncode(S.get(S.K.RETRY))}</button></div></body></html>"""
    // A fixed URL makes the error page recognisable in history (Back skips it, onPageFinished keeps the flag).
    webView.loadDataWithBaseURL(MainActivity.ERROR_URL, html, "text/html", "utf-8", MainActivity.ERROR_URL)
}
