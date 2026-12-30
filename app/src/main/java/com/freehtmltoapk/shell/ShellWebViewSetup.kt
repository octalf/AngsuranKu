package com.freehtmltoapk.shell

import android.annotation.SuppressLint
import android.os.Build
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
internal fun MainActivity.configureWebView() {
    val s = webView.settings
    s.javaScriptEnabled = config.javaScript
    s.domStorageEnabled = config.domStorage
    @Suppress("DEPRECATION")
    s.databaseEnabled = true
    s.mediaPlaybackRequiresUserGesture = !config.autoplay
    s.javaScriptCanOpenWindowsAutomatically = true
    s.setSupportMultipleWindows(true)
    s.loadWithOverviewMode = config.overviewMode
    s.useWideViewPort = config.wideViewport
    s.allowFileAccess = false
    s.allowContentAccess = true
    s.setGeolocationEnabled(config.geolocation)
    s.mixedContentMode = when (config.mixedContent) {
        "always" -> WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        "never" -> WebSettings.MIXED_CONTENT_NEVER_ALLOW
        else -> WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    }
    s.textZoom = config.textZoom
    s.setSupportZoom(config.zoom)
    s.builtInZoomControls = config.zoom
    s.displayZoomControls = false
    s.cacheMode = when (config.cacheMode) {
        "no_cache" -> WebSettings.LOAD_NO_CACHE
        "cache_first" -> WebSettings.LOAD_CACHE_ELSE_NETWORK
        "cache_only" -> WebSettings.LOAD_CACHE_ONLY
        else -> WebSettings.LOAD_DEFAULT
    }
    if (config.userAgent.isNotBlank()) s.userAgentString = config.userAgent
    else if (config.desktopMode) s.userAgentString = s.userAgentString.replace("; wv", "").replace(" Mobile", "").replace(Regex("\\(Linux; Android [^)]*\\)"), "(X11; Linux x86_64)")
    if (config.userAgentSuffix.isNotBlank()) s.userAgentString = s.userAgentString + " " + config.userAgentSuffix
    proxyUserAgent = s.userAgentString
    applyDarkMode()
    if (config.hideScrollbars) {
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
    }

    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, config.thirdPartyCookies)

    bridge = NativeBridge(this)
    extra = ExtraBridge(this)
    ads = AdsManager(this, config.ads)
    billing = BillingManager(this, config.billing)
    billing.onAdFree = { ads.goAdFree() }
    billing.onAdsBack = { ads.adsBack() }
    monetize = MonetizeRules(this, config.monetize)
    if (config.jsBridge) ads.jsInterface?.let { webView.addJavascriptInterface(it, "AndroidAppAds") }
    if (config.jsBridge) billing.jsInterface?.let { webView.addJavascriptInterface(it, "AndroidAppBilling") }
    if (config.jsBridge) monetize.jsInterface?.let { webView.addJavascriptInterface(it, "AndroidAppMonetize") }
    if (config.jsBridge) push.jsInterface?.let { webView.addJavascriptInterface(it, "AndroidAppPush") }
    if (config.jsBridge) { webView.addJavascriptInterface(bridge, "AndroidApp"); webView.addJavascriptInterface(extra, "AndroidAppExt") }
    if (config.jsBridge) webView.addJavascriptInterface(CapacitorBridge(this), "AndroidAppCap")
    // WebView 101+: run the shims before any page script on every site (remote pages included),
    // instead of racing them from onPageStarted. The shims are idempotent, so the HTML injection
    // for local pages and the onPageStarted fallback stay harmless.
    shellAssets.documentStartScripts = config.jsBridge && runCatching {
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, shellAssets.earlyScript, setOf("*")); true
        } else false
    }.getOrDefault(false)
    shellAssets.darkBackgroundStart = shellAssets.darkBackgroundScript != null && runCatching {
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, shellAssets.darkBackgroundScript!!, setOf("*")); true
        } else false
    }.getOrDefault(false)

    shellAssets.scrollbarStart = shellAssets.scrollbarScript != null && runCatching {
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, shellAssets.scrollbarScript!!, setOf("*")); true
        } else false
    }.getOrDefault(false)

    if (config.disableLongPress) {
        webView.isLongClickable = false
        webView.setOnLongClickListener { true }
        webView.isHapticFeedbackEnabled = false
    }

    webView.webViewClient = ShellWebClient(this)
    chromeClient = ShellChromeClient(this)
    webView.webChromeClient = chromeClient
    webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
        handleDownload(url, userAgent, contentDisposition, mimeType)
    }

    if (Build.VERSION.SDK_INT >= 24) {
        ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest) = shellAssets.serveAsset(request.url)
        })
    }
    setupGestures()
}
