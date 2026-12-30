package com.freehtmltoapk.shell

import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import com.freehtmltoapk.shell.MainActivity.ErrorKind

internal class ShellWebClient(private val a: MainActivity) : WebViewClient() {
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = a.run {
        if (config.httpProxy && request.url.host == ShellConfig.ASSET_HOST && request.url.path == "/__fhta_proxy")
            return@run NativeHttp.proxy(request, proxyUserAgent, allowed = bridgeAllowed(), allowPrivate = config.httpProxyPrivate)
        return@run shellAssets.serveAsset(request.url)
    }


    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = a.run {
        val uri = request.url
        val scheme = uri.scheme?.lowercase() ?: return@run false
        if (scheme == "http" || scheme == "https") {
            if (isInternal(uri) || !request.isForMainFrame) return@run false
            openExternal(uri.toString()); return@run true
        }
        if (scheme == "data" && request.isForMainFrame) { handleDownload(uri.toString(), null, null, null); return@run true }
        if (scheme == "about" || scheme == "data" || scheme == "blob" || scheme == "javascript") return@run false

        if (config.deepLinkScheme.isNotBlank() && scheme == config.deepLinkScheme.lowercase()) {
            deepLinkTarget(Intent(Intent.ACTION_VIEW, uri))?.let { view.loadUrl(it) }; return@run true
        }
        // tel:, mailto:, sms:, whatsapp:, intent:, market: … go to the system, but only from a user tap in the
        // main frame: iframes (ads, embeds) and timers must not be able to start other apps.
        if (!request.isForMainFrame || !request.hasGesture()) return@run true
        openExternal(uri.toString()); return@run true
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        a.run {
            if (url != null) currentUrl = url
            updateCloseButton(url)
        }
    }

    override fun onPageCommitVisible(view: WebView, url: String?) {
        a.run {
            loadWatchdog.removeCallbacksAndMessages(null) // content is on screen: a slow sub-resource must not replace it
        }
    }

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        a.run {
            if (url != null) currentUrl = url
            updateCloseButton(url)
            interceptBack = false // a new document has to opt in again
            if (billingReady) billing.onPageStarted()
            if (adsReady && url != null && !url.startsWith("data:")) ads.onPageStarted()
            // Push starts after the first page starts loading, never at cold start / behind the splash.
            if (url != null && url != MainActivity.ERROR_URL && !url.startsWith("data:")) push.onPageStarted()
            if (config.jsBridge && !shellAssets.documentStartScripts && url != null && !url.startsWith(ShellConfig.ASSET_ORIGIN) && !url.startsWith("data:")) view.evaluateJavascript(shellAssets.earlyScript, null)
            if (!shellAssets.darkBackgroundStart && url != null && !url.startsWith("data:")) shellAssets.darkBackgroundScript?.let { view.evaluateJavascript(it, null) }
            if (!shellAssets.scrollbarStart && url != null && !url.startsWith("data:")) shellAssets.scrollbarScript?.let { view.evaluateJavascript(it, null) }
            loadWatchdog.removeCallbacksAndMessages(null)
            if (url != null && !url.startsWith("data:") && config.pageTimeoutMs > 0) loadWatchdog.postDelayed({
                if (view.progress < 100 && !isFinishing) { view.stopLoading(); showOfflinePage(url, "The page took too long to respond", ErrorKind.TIMEOUT) }
            }, config.pageTimeoutMs)
            if (config.progressBar && url?.startsWith("data:") != true) { progress.progress = 5; progress.visibility = View.VISIBLE }
        }
    }

    override fun onPageFinished(view: WebView, url: String?) {
        a.run {
            loadWatchdog.removeCallbacksAndMessages(null)
            chrome.onPageChanged(url, view.title, view.canGoBack())
            progress.visibility = View.GONE
            hideRefreshSpinner()
            if (url == MainActivity.ERROR_URL) showingErrorPage = true // also when reached through history
            else if (url != null && !url.startsWith("data:") && !(showingErrorPage && url.trimEnd('/') == failedUrl?.trimEnd('/'))) showingErrorPage = false
            // The owner's CSS/JS and our page extras are for real pages, not for the error page.
            if (url != MainActivity.ERROR_URL && url?.startsWith("data:") != true) injectPageExtras(view)
            // Old WebViews without document-start scripts: the style from onPageStarted can be lost with the old document.
            if (!shellAssets.scrollbarStart && url != null && !url.startsWith("data:")) shellAssets.scrollbarScript?.let { view.evaluateJavascript(it, null) }
            if (url != null && url != MainActivity.ERROR_URL && !url.startsWith("data:")) { ads.onPageLoaded(); push.onPageFinished() }
            // Remote update: the app's own page loaded, so a version on trial is good; its banner shows on own pages.
            if (url != null && url != MainActivity.ERROR_URL && !url.startsWith("data:") && !url.contains("/__fhta_") && bridgeAllowed() && config.update != null) {
                if (!showingErrorPage) RemoteUpdate.pageOk(this)
                RemoteUpdate.bannerScript(this)?.let { view.evaluateJavascript(it, null) }
            }
            if (url?.contains("/__fhta_block") == false && url != MainActivity.ERROR_URL) showingUpdateBlock = false
            if (config.splashWaitForLoad) hideSplashSoon()
            CookieManager.getInstance().flush()
        }
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        a.run {
            if (!request.isForMainFrame) return@run
            // A remote update on trial that cannot even load its page goes back to the last good version at once.
            if (config.update != null && request.url.host == ShellConfig.ASSET_HOST && RemoteUpdate.pageFailed(this)) { recreate(); return@run }
            val code = error.errorCode
            val desc = error.description?.toString() ?: ""
            when (code) {
                ERROR_HOST_LOOKUP, ERROR_CONNECT, ERROR_TIMEOUT, ERROR_PROXY_AUTHENTICATION, ERROR_IO, ERROR_UNKNOWN ->
                    showOfflinePage(request.url.toString(), desc, if (isOnline()) ErrorKind.SERVER else ErrorKind.OFFLINE)
                ERROR_BAD_URL, ERROR_REDIRECT_LOOP, ERROR_UNSUPPORTED_SCHEME, ERROR_FAILED_SSL_HANDSHAKE ->
                    showOfflinePage(request.url.toString(), desc, ErrorKind.SERVER)
            }
        }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        a.run {
            if (request.isForMainFrame && response.statusCode >= 500 && request.url.host != ShellConfig.ASSET_HOST) {
                showOfflinePage(request.url.toString(), "HTTP ${response.statusCode} ${response.reasonPhrase ?: ""}", ErrorKind.SERVER)
            }
        }
    }

    override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
        a.run {
            handler.cancel() // never proceed on bad certificates (Play policy)
            // Only a bad certificate on the page itself replaces it; a sub-resource (ad, font, tracker) is just dropped.
            val main = currentUrl?.trimEnd('/')
            if (view.progress < 100 && main != null && error.url?.trimEnd('/') == main) showOfflinePage(error.url, "The security certificate is not trusted", ErrorKind.SSL)
        }
    }

    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail?): Boolean = a.run {
        // Recreate instead of crashing the whole app when the renderer dies; onCreate shows the error page
        // after repeated crashes instead of looping. As in AppMint: the dead WebView is detached and destroyed
        // first (onPause/onSaveInstanceState must not touch it), and a renderer Android reclaimed while the app
        // was in the background is rebuilt on return@run without counting as a crash.
        (view.parent as? ViewGroup)?.removeView(view)
        runCatching { view.destroy() }
        if (view !== webView) return@run true
        webViewDead = true
        MainActivity.crashedUrl = currentUrl
        if (!isActivityResumed) { recreateOnResume = true; return@run true }
        val now = System.currentTimeMillis()
        if (now - MainActivity.lastRendererCrash > 60_000) MainActivity.rendererCrashes = 0
        MainActivity.lastRendererCrash = now; MainActivity.rendererCrashes++
        recreate(); return@run true
    }
}

internal fun MainActivity.injectPageExtras(view: WebView) {
    val sb = StringBuilder()
    if (config.jsBridge) sb.append(shellAssets.bridgeScripts)
    if (config.injectCss.isNotBlank()) {
        sb.append("(function(){if(document.getElementById('__fhta_css'))return;var s=document.createElement('style');s.id='__fhta_css';s.textContent=")
            .append(JSONObject.quote(config.injectCss)).append(";(document.head||document.documentElement).appendChild(s);})();")
    }
    if (config.disableLongPress) {
        sb.append("(function(){var s=document.createElement('style');s.textContent='*{-webkit-touch-callout:none;-webkit-user-select:none;user-select:none}input,textarea{-webkit-user-select:text;user-select:text}';(document.head||document.documentElement).appendChild(s);})();")
    }
    if (config.injectJs.isNotBlank()) sb.append("try{").append(config.injectJs).append("\n}catch(e){console.error(e)}")
    if (sb.isNotEmpty()) view.evaluateJavascript(sb.toString(), null)
}
