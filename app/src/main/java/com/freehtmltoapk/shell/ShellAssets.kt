package com.freehtmltoapk.shell

import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView

/** Serves the bundled web app from assets and owns the early-injected shim scripts. */
internal class ShellAssets(private val a: MainActivity) {
    private val config get() = a.config
    private val assets get() = a.assets
    private val pageBackground get() = a.pageBackground
    private fun isLight(c: Int) = a.isLight(c)

    private companion object {
        /** Above this, local HTML is injected by streaming instead of being read whole. */
        const val LARGE_HTML = 4 * 1024 * 1024
    }

    /** Serves bundled site files from assets/www at https://appassets.androidplatform.net/. */
    fun serveAsset(uri: Uri): WebResourceResponse? {
        if (uri.host != ShellConfig.ASSET_HOST) return null
        if (uri.path == "/__fhta_proxy") return null // handled with the full request in shouldInterceptRequest
        // "Try again" on the maintenance screen: check now; over → the app, still on → the screen again.
        if (uri.path == "/__fhta_retry") {
            val over = RemoteUpdate.retryNow(a, config.update)
            val page = if (over) "<!doctype html><script>location.replace(" + org.json.JSONObject.quote(a.homeUrl) + ")</script>" else a.updateBlockingPage() ?: ""
            return WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), page.byteInputStream(Charsets.UTF_8))
        }
        var path = Uri.decode(uri.path ?: "/").trimStart('/')
        if (path.isEmpty() || path.endsWith("/")) path += "index.html"
        if (path.contains("..")) return notFound()
        val opened = openAsset("www/$path")
            ?: openAsset("www/$path/index.html")?.also { path = "$path/index.html" }
            ?: openAsset("www/$path.html")?.also { path = "$path.html" }
            ?: if (config.spaFallback && !path.substringAfterLast('/').contains('.')) {
                openAsset("www/${config.entry}")?.also { path = config.entry }
            } else null
        opened ?: return notFound()
        val headers = HashMap<String, String>()
        headers["Access-Control-Allow-Origin"] = "*"
        headers["Cache-Control"] = "no-cache"
        // Opt-in: COEP blocks third-party iframes (YouTube, Maps, payment pages) that do not send COEP themselves.
        if (config.crossOriginIsolated) {
            headers["Cross-Origin-Opener-Policy"] = "same-origin"
            headers["Cross-Origin-Embedder-Policy"] = "credentialless"
        }
        val mime = mimeFor(path)
        val encoding = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg")) "utf-8" else null
        if (mime == "text/html" && (config.jsBridge || config.httpProxy)) {
            // Very large pages (exported docs, single-file builds): inject into the head without
            // holding the whole file in memory. UTF-8 only; the proxy rewrite needs the full text.
            if (runCatching { opened.available() }.getOrDefault(0) > LARGE_HTML && !config.httpProxy) streamWithShims(opened)?.let { stream ->
                return WebResourceResponse(mime, "utf-8", 200, "OK", headers, stream)
            }
            // Decode with the page's own charset (BOM / <meta charset>), then serve as UTF-8.
            // A protected page that fails to decrypt (edited APK) is a missing page, not a crash.
            val raw = try { opened.use { it.readBytes() } } catch (e: java.io.IOException) { return notFound() }
            var html = String(raw, htmlCharset(raw)).removePrefix("\uFEFF")
            if (config.httpProxy) html = ProxyRewrite.html(html)
            if (config.jsBridge) html = injectEarly(html)
            return WebResourceResponse(mime, "utf-8", 200, "OK", headers, html.byteInputStream(Charsets.UTF_8))
        }
        return WebResourceResponse(mime, encoding, 200, "OK", headers, opened)
    }

    /** True when the shims are registered as document-start scripts (no onPageStarted race). */
    var documentStartScripts = false
    var darkBackgroundStart = false
    var scrollbarStart = false

    /** "Hide the scroll bar": also hides CSS scrollbars of the page and of scrolling boxes inside it. */
    val scrollbarScript: String? by lazy {
        if (!config.hideScrollbars) return@lazy null
        """(function(){ if (window.__fhtaNoScrollbar) return; window.__fhtaNoScrollbar = 1;
  var st = document.createElement("style");
  st.textContent = "::-webkit-scrollbar{display:none!important;width:0!important;height:0!important}html,body,*{scrollbar-width:none!important;-ms-overflow-style:none!important}";
  (document.head || document.documentElement).appendChild(st);
})();"""
    }

    val earlyScript by lazy { EarlyShim.script(config.httpProxy) + bridgeScripts }

    /**
     * In dark mode Chrome paints its own dark canvas (#121212) over the WebView background, so the
     * "dark mode background" would never show. Give the root that colour instead, but only while the
     * page leaves both html and body transparent (pages with their own background are untouched).
     */
    val darkBackgroundScript: String? by lazy {
        val c = config.backgroundColorDark ?: return@lazy null
        val hex = String.format("#%06X", 0xFFFFFF and c)
        """(function(){ if (window.__fhtaDarkBg || window.top !== window) return; window.__fhtaDarkBg = 1;
  var mq = matchMedia("(prefers-color-scheme: dark)"), st = document.createElement("style");
  st.textContent = "html{background-color:$hex}";
  function clear(v){ return !v || v === "transparent" || v === "rgba(0, 0, 0, 0)"; }
  function check(){
    if (!mq.matches) { st.disabled = true; return; }
    st.disabled = true;
    var own = document.body && (!clear(getComputedStyle(document.documentElement).backgroundColor) || !clear(getComputedStyle(document.body).backgroundColor));
    st.disabled = !!own;
  }
  (document.head || document.documentElement).appendChild(st); st.disabled = !mq.matches;
  document.addEventListener("DOMContentLoaded", check); addEventListener("load", check);
  if (mq.addEventListener) mq.addEventListener("change", check); else if (mq.addListener) mq.addListener(check);
})();"""
    }

    // Order matters: FreeApp core, then extensions, then the AndroidAPI compatibility layer.
    val bridgeScripts by lazy { NativeBridge.BRIDGE_SHIM + ExtraBridge.SHIM + AdsManager.SHIM + BillingManager.SHIM + MonetizeRules.SHIM + PushManager.SHIM + CompatShim.SCRIPT + CapacitorShim.SCRIPT + NativeBridge.READY }


    /** Puts our shims first in <head> so page scripts can use FreeApp and exports from line one. */
    private fun injectEarly(html: String): String {
        val tag = "<script>" + earlyScript.replace("</script", "<\\/script") + "</script>"
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
        if (head != null) return html.substring(0, head.range.last + 1) + tag + html.substring(head.range.last + 1)
        val htmlTag = Regex("<html[^>]*>", RegexOption.IGNORE_CASE).find(html)
        if (htmlTag != null) return html.substring(0, htmlTag.range.last + 1) + tag + html.substring(htmlTag.range.last + 1)
        return tag + html
    }


    /** Reads up to 64 KB, injects the shims after <head>, then streams the rest untouched. */
    private fun streamWithShims(input: java.io.InputStream): java.io.InputStream? {
        val head = ByteArray(65536)
        var n = 0
        while (n < head.size) { val r = input.read(head, n, head.size - n); if (r < 0) break; n += r }
        val text = String(head, 0, n, Charsets.ISO_8859_1) // byte-preserving view to find the tag
        val m = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(text) ?: Regex("<html[^>]*>", RegexOption.IGNORE_CASE).find(text)
        val cut = (m?.range?.last ?: -1) + 1
        val tag = ("<script>" + earlyScript.replace("</script", "<\\/script") + "</script>").toByteArray(Charsets.UTF_8)
        val prefix = java.io.ByteArrayOutputStream(n + tag.size).apply { write(head, 0, cut); write(tag); write(head, cut, n - cut) }.toByteArray()
        return java.io.SequenceInputStream(prefix.inputStream(), input)
    }

    private fun htmlCharset(b: ByteArray): java.nio.charset.Charset {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return Charsets.UTF_8
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return Charsets.UTF_16LE
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return Charsets.UTF_16BE
        val head = String(b, 0, minOf(b.size, 2048), Charsets.ISO_8859_1)
        val name = Regex("""<meta[^>]+charset\s*=\s*["']?\s*([A-Za-z0-9_\-:.]+)""", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
        return name?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
    }

    /** Bundled files, decrypted on the fly when the builder protected them (protect/ProtectedAssets). */
    private val bundled by lazy { com.freehtmltoapk.shell.protect.ProtectedAssets(assets, config.assetKey(a.packageName)) }

    /**
     * A file of the app: from the remote update in use when there is one (it then is the whole app: a file it does not
     * have does not exist), else from the APK. Protected files are decrypted either way.
     */
    fun openAsset(path: String): java.io.InputStream? {
        if (path.startsWith("www/") && RemoteUpdate.replacesFiles(a)) return runCatching { RemoteUpdate.open(a, path.removePrefix("www/"), RemoteUpdate.contentKey(config.update, a.packageName)) }.getOrNull()
        return bundled.open(path)
    }

    /** A friendly page for a missing bundled file (only reached with the SPA fallback off). */
    private fun notFound(): WebResourceResponse {
        val bg = String.format("#%06X", 0xFFFFFF and pageBackground)
        val fg = if (isLight(pageBackground)) "#1F2937" else "#E5E7EB"
        val accent = String.format("#%06X", 0xFFFFFF and config.progressColor)
        val home = ShellConfig.ASSET_ORIGIN + "/" + config.entry
        val html = "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>404</title>" +
            "<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:$bg;color:$fg;font-family:system-ui,sans-serif;text-align:center}" +
            ".c{padding:32px;max-width:320px}.i{font-size:56px}h1{font-size:20px;margin:8px 0}p{opacity:.7;font-size:14px;margin:0 0 24px}" +
            "a{display:inline-block;background:$accent;color:#fff;border-radius:24px;padding:12px 32px;text-decoration:none;font-weight:600}</style></head>" +
            "<body><div class=\"c\"><div class=\"i\">&#128269;</div><h1>Page not found</h1><p>This page isn't part of the app.</p><a href=\"$home\">OK</a></div></body></html>"
        return WebResourceResponse("text/html", "utf-8", 404, "Not Found", mapOf("Access-Control-Allow-Origin" to "*"), html.byteInputStream())
    }

    fun mimeFor(path: String): String = when (val ext = path.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "js", "mjs", "cjs" -> "text/javascript"
        "css" -> "text/css"
        "json", "map" -> "application/json"
        "webmanifest" -> "application/manifest+json"
        "wasm" -> "application/wasm"
        "svg" -> "image/svg+xml"
        "txt" -> "text/plain"
        "xml" -> "application/xml"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "mp3" -> "audio/mpeg"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "py" -> "text/x-python"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
