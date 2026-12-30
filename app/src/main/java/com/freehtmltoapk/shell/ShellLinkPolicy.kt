package com.freehtmltoapk.shell

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.widget.Toast
import com.freehtmltoapk.shell.ShellStrings as S

/** True when the link should open inside the app: the app's own site, or anything with "Open inside the app". */
internal fun MainActivity.isInternal(uri: Uri): Boolean = config.externalLinks == "inapp" || isOwnSite(uri)

/** The app's own pages: the bundled site, the start page's site and the extra internal hosts. */
internal fun MainActivity.isOwnSite(uri: Uri): Boolean {
    val host = uri.host ?: return true
    if (host == ShellConfig.ASSET_HOST) return true
    val home = Uri.parse(homeUrl).host
    // Same site = same registrable domain, so m./www./en. redirects and subdomains stay in-app.
    if (home != null && siteOf(host) == siteOf(home)) return true
    return config.internalHosts.any { h -> host == h || host.endsWith(".$h") || siteOf(host) == siteOf(h) }
}

/** Approximate eTLD+1: "en.m.wikipedia.org" → "wikipedia.org", "shop.example.co.uk" → "example.co.uk". */
internal fun MainActivity.siteOf(host: String): String {
    val h = host.lowercase().trimEnd('.')
    val parts = h.split('.')
    if (parts.size <= 2 || host.all { it.isDigit() || it == '.' }) return h
    // Shared hosting: every subdomain is a different owner, so the full host is the site.
    if (parts.takeLast(2).joinToString(".") in MainActivity.MULTI_TENANT) return h
    val secondLevel = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go", "gob", "nic", "mil")
    val take = if (parts.last().length == 2 && parts[parts.size - 2] in secondLevel) 3 else 2
    return parts.takeLast(take).joinToString(".")
}

/** True for the app's own web origins: the bundled site or an internal host. Null/blank hosts (about:blank, data:) never qualify. */
internal fun MainActivity.originAllowed(url: String?): Boolean {
    val uri = Uri.parse(url ?: return false)
    val host = uri.host ?: return false
    if (host == ShellConfig.ASSET_HOST) return true
    // isOwnSite, not isInternal: with "Open inside the app" other websites load in the WebView,
    // but they must never reach the native bridge (files, contacts, SMS...).
    return (uri.scheme == "http" || uri.scheme == "https") && isOwnSite(uri)
}

/** Origin gate for the JS bridge and the native proxy: only the app's own pages may call native code. Safe from any thread. */
internal fun MainActivity.bridgeAllowed(): Boolean {
    val u = currentUrl ?: return true // nothing loaded yet: only our own first page can follow
    return u == MainActivity.ERROR_URL || originAllowed(u)
}

/** intent:// URIs from web content: no explicit component/selector (they bypass intent-filter matching) and no URI grants. */
internal fun MainActivity.sanitize(i: Intent): Intent {
    i.component = null
    i.selector = null
    i.flags = i.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION).inv()
    return i
}

internal fun MainActivity.openExternal(url: String) {
    try {
        val intent = if (url.startsWith("intent:")) sanitize(Intent.parseUri(url, Intent.URI_INTENT_SCHEME)) else Intent(Intent.ACTION_VIEW, Uri.parse(url))
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        if (url.startsWith("intent:")) {
            val parsed = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            val fallback = parsed.getStringExtra("browser_fallback_url")
            // Only a web fallback is honoured (never javascript:, file:, another intent: …).
            val fallbackUri = fallback?.let { Uri.parse(it) }?.takeIf { it.scheme?.lowercase() == "http" || it.scheme?.lowercase() == "https" }
            when {
                fallbackUri != null -> if (isInternal(fallbackUri)) webView.loadUrl(fallbackUri.toString()) else openExternal(fallbackUri.toString())
                parsed.`package` != null -> safeStart(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + parsed.`package`)))
                else -> Toast.makeText(this, S.get(S.K.NO_APP), Toast.LENGTH_SHORT).show()
            }

        } else Toast.makeText(this, S.get(S.K.NO_APP), Toast.LENGTH_SHORT).show()
    } catch (e: Exception) {
        Toast.makeText(this, "Cannot open link", Toast.LENGTH_SHORT).show()
    }
}
