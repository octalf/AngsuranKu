package com.freehtmltoapk.shell

import android.content.Intent
import android.net.Uri
import android.webkit.WebView

/** myscheme://path/page.html?x=1 → bundled page; https links → loaded directly. */
internal fun MainActivity.deepLinkTarget(intent: Intent?): String? {
    val data = intent?.data ?: return null
    if (intent.action != Intent.ACTION_VIEW) return null
    // Any app can send us a VIEW intent (the activity is exported for the launcher): only our own site may be loaded.
    if (data.scheme == "http" || data.scheme == "https") {
        if (!isInternal(data)) return null
        lastDeepLink = data.toString(); return data.toString()
    }
    lastDeepLink = data.toString()
    val path = ((data.host ?: "") + (data.path ?: "")).trim('/')
    val query = data.encodedQuery?.let { "?$it" } ?: ""
    val fragment = data.encodedFragment?.let { "#$it" } ?: ""
    if (config.isUrlMode) {
        val base = config.url.trimEnd('/')
        return if (path.isEmpty()) base + query + fragment else "$base/$path$query$fragment"
    }
    return if (path.isEmpty()) homeUrl + query + fragment else "${ShellConfig.ASSET_ORIGIN}/$path$query$fragment"
}

/**
 * A push notification's link, by the deep-link rules: the app's own pages (or any website with "Open inside
 * the app") load in the WebView, other http(s) sites open in the browser, the app's own scheme maps like a
 * deep link, anything else (javascript:, file:, intent: ...) is ignored. Returns the URL to load, or null.
 */
internal fun MainActivity.pushTarget(raw: String): String? {
    val t = raw.trim()
    // "/orders/42": a page of this app (the sender's "page of the app" link), on the app's own origin.
    if (t.startsWith("/") && !t.startsWith("//") && t.none { it.isWhitespace() }) {
        val home = runCatching { Uri.parse(homeUrl) }.getOrNull() ?: return null
        val origin = (home.scheme ?: return null) + "://" + (home.encodedAuthority ?: return null)
        return origin + t
    }
    val uri = runCatching { Uri.parse(t) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme == "http" || scheme == "https") {
        if (uri.host.isNullOrBlank()) return null
        if (isInternal(uri)) return uri.toString()
        openExternal(uri.toString()); return null
    }
    if (config.deepLinkScheme.isNotBlank() && scheme == config.deepLinkScheme.lowercase()) return deepLinkTarget(Intent(Intent.ACTION_VIEW, uri))
    return null
}

/** Opens a tapped notification's link (see [pushTarget]); true when the WebView started loading it. */
internal fun MainActivity.openPushLink(raw: String): Boolean {
    if (noWebView || webViewDead || isDestroyed || isFinishing) return false
    val target = pushTarget(raw) ?: return false
    webView.loadUrl(target)
    return true
}
