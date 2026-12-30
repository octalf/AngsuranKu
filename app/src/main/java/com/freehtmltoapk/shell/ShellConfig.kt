package com.freehtmltoapk.shell

import android.content.Context
import android.graphics.Color
import org.json.JSONObject

/**
 * Runtime configuration written by the builder into assets/fhta/config.json.
 * Every field has a safe default so a missing or partial file still runs.
 */
class ShellConfig(private val json: JSONObject) {

    val name: String get() = json.optString("name", "")
    val isUrlMode: Boolean get() = json.optString("mode", "local") == "url"
    val url: String get() = json.optString("url", "")
    val entry: String get() = json.optString("entry", "index.html").trimStart('/')

    val orientation: String get() = json.optString("orientation", "auto")
    val fullscreen: Boolean get() = json.optBoolean("fullscreen", false)
    val statusBarColor: Int get() = color("statusBarColor", Color.WHITE)
    val navBarColor: Int get() = color("navBarColor", Color.WHITE)
    /** Bar colours when the phone is in dark mode (null = automatic, see MainActivity.barColorFor). */
    val statusBarColorDark: Int? get() = optColor("statusBarColorDark")
    val navBarColorDark: Int? get() = optColor("navBarColorDark")
    val backgroundColor: Int get() = color("backgroundColor", Color.WHITE)
    /** Background used when the phone is in dark mode (null = same as [backgroundColor]). */
    val backgroundColorDark: Int? get() = json.optString("backgroundColorDark", "").takeIf { it.isNotBlank() }?.let { parseColor(it, backgroundColor) }

    private val splash: JSONObject get() = json.optJSONObject("splash") ?: JSONObject()
    val splashEnabled: Boolean get() = splash.optBoolean("enabled", true)
    val splashBackground: Int get() = parseColor(splash.optString("background", ""), backgroundColor)
    val splashMinMs: Long get() = splash.optLong("minMs", 1000L)
    val splashWaitForLoad: Boolean get() = splash.optBoolean("waitForLoad", true)

    val pullToRefresh: Boolean get() = json.optBoolean("pullToRefresh", true)
    val progressBar: Boolean get() = json.optBoolean("progressBar", true)
    val progressColor: Int get() = color("progressColor", Color.parseColor("#3B82F6"))
    val zoom: Boolean get() = json.optBoolean("zoom", false)
    /** "browser" opens off-site links externally, "inapp" keeps everything in the WebView. */
    val externalLinks: String get() = json.optString("externalLinks", "browser")
    val internalHosts: List<String>
        get() = json.optJSONArray("internalHosts")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
    val keepScreenOn: Boolean get() = json.optBoolean("keepScreenOn", false)
    val confirmExit: Boolean get() = json.optBoolean("confirmExit", true)
    val desktopMode: Boolean get() = json.optBoolean("desktopMode", false)
    val userAgent: String get() = cleanUserAgent(json.optString("userAgent", ""))
    val userAgentSuffix: String get() = cleanUserAgent(json.optString("userAgentSuffix", ""))
    val spaFallback: Boolean get() = json.optBoolean("spaFallback", true)
    val offlinePage: Boolean get() = json.optBoolean("offlinePage", true)
    val jsBridge: Boolean get() = json.optBoolean("jsBridge", true)
    val cacheMode: String get() = json.optString("cache", "default")
    val textZoom: Int get() = json.optInt("textZoom", 100)
    val thirdPartyCookies: Boolean get() = json.optBoolean("thirdPartyCookies", true)
    val darkMode: String get() = json.optString("darkMode", "light")
    /**
     * In dark mode, also recolour pages that have no dark theme of their own (Chrome's automatic
     * darkening). Off = pages only get prefers-color-scheme: dark and keep their own colours, which is
     * right for sites that already have a dark design. Missing in configs from older builders = on (old behaviour).
     */
    val darkenPages: Boolean get() = json.optBoolean("darkenPages", true)
    /** Hide the page scrollbars (the WebView's own bars and CSS scrollbars inside the page). */
    val hideScrollbars: Boolean get() = json.optBoolean("hideScrollbars", false)
    /** With externalLinks = "inapp": show a close button while another website is open inside the app. */
    val externalCloseButton: Boolean get() = json.optBoolean("externalCloseButton", true)
    val injectCss: String get() = json.optString("injectCss", "")
    val injectJs: String get() = json.optString("injectJs", "")
    val disableLongPress: Boolean get() = json.optBoolean("disableLongPress", false)
    val blockScreenshots: Boolean get() = json.optBoolean("blockScreenshots", false)
    val swipeNavigation: Boolean get() = json.optBoolean("swipeNavigation", false)
    val deepLinkScheme: String get() = json.optString("deepLinkScheme", "")
    /** Test-only: use Google's FakeReviewManager for FreeApp.review(). */
    val playReviewTest: Boolean get() = json.optBoolean("playReviewTest", false)
    // Splash look
    val splashLoader: String get() = splash.optString("loader", "none")        // circle | bar | none
    val splashLoaderColor: Int get() = parseColor(splash.optString("loaderColor", ""), progressColor)
    val splashIconSizeDp: Int get() = splash.optInt("iconSize", 112)
    val splashIconRadiusDp: Int get() = splash.optInt("iconRadius", 24)
    val splashFadeMs: Long get() = splash.optLong("fadeMs", 250L)
    /** The video splash settings ({fit, skip, when, maxMs}), or null for none. */
    val splashVideo: org.json.JSONObject? get() = splash.optJSONObject("video")
    val splashFullImage: Boolean get() = splash.optBoolean("fullImage", false)
    val splashTagline: String get() = splash.optString("tagline", "")
    val splashLoaderSizeDp: Int get() = splash.optInt("loaderSize", 40).coerceIn(16, 120)
    val splashLoaderThicknessDp: Int get() = splash.optInt("loaderThickness", 6).coerceIn(2, 24)
    val splashLoaderOverImage: Boolean get() = splash.optBoolean("loaderOverImage", false)
    /** Runtime permissions to request once at first launch (empty = ask only when the page needs them). */
    val launchPermissions: List<String> get() = json.optJSONArray("launchPermissions")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

    // System bars
    val statusBarAlpha: Int get() = json.optInt("statusBarAlpha", 100)
    val navBarAlpha: Int get() = json.optInt("navBarAlpha", 100)
    val statusIcons: String get() = json.optString("statusIcons", "auto")      // auto | dark | light
    val navIcons: String get() = json.optString("navIcons", "auto")
    val hideStatusBar: Boolean get() = json.optBoolean("hideStatusBar", false)
    val drawUnderCutout: Boolean get() = json.optBoolean("cutout", true)
    /** Status-only mode draws under the camera hole; absent (projects before 2026-11-26) = page stays below it. */
    val statusUnderCutout: Boolean get() = json.optBoolean("statusUnderCutout", false)

    // WebView switches
    private val web: JSONObject get() = json.optJSONObject("webview") ?: JSONObject()
    val javaScript: Boolean get() = web.optBoolean("javaScript", true)
    val domStorage: Boolean get() = web.optBoolean("domStorage", true)
    val wideViewport: Boolean get() = web.optBoolean("wideViewport", true)
    val overviewMode: Boolean get() = web.optBoolean("overviewMode", true)
    val geolocation: Boolean get() = web.optBoolean("geolocation", true)
    val mixedContent: String get() = web.optString("mixedContent", "compat")  // compat | always | never
    val autoplay: Boolean get() = web.optBoolean("autoplay", true)
    val historyBack: Boolean get() = json.optBoolean("historyBack", true)

    val ads: org.json.JSONObject get() = json.optJSONObject("ads") ?: org.json.JSONObject()
    val billing: org.json.JSONObject get() = json.optJSONObject("billing") ?: org.json.JSONObject()
    /** Push notifications (push shells only): { provider: "fcm", projectId, senderId, apiKey, appId }; see PushManager. */
    val push: org.json.JSONObject get() = json.optJSONObject("push") ?: org.json.JSONObject()
    /** Remote update (RemoteUpdate.kt): { publicKey, base, baseVersion }; null = this app never takes updates. */
    val update: org.json.JSONObject? get() = json.optJSONObject("update")?.takeIf { it.optString("publicKey").isNotEmpty() }
    /**
     * No-code monetize rules (docs/MONETISATION.md "Monetize rules"): { rules: {...}, remote: true,
     * remoteUrl: "https://freehtmltoapk.com/api/appcfg/" }. Applied by MonetizeRules; empty = nothing injected.
     */
    val monetize: org.json.JSONObject get() = json.optJSONObject("monetize") ?: org.json.JSONObject()
    val httpProxy: Boolean get() = json.optBoolean("httpProxy", false)
    /** Let the http proxy / FreeApp.http reach loopback, LAN and link-local addresses (off: SSRF guard). */
    val httpProxyPrivate: Boolean get() = json.optBoolean("httpProxyPrivate", false)
    /** Send COOP/COEP on bundled pages (SharedArrayBuffer); off because COEP breaks most third-party iframes. */
    val crossOriginIsolated: Boolean get() = json.optBoolean("crossOriginIsolated", false)
    val pageTimeoutMs: Long get() = json.optLong("pageTimeoutMs", 25000L)
    val nav: org.json.JSONObject get() = json.optJSONObject("nav") ?: org.json.JSONObject()

    /** Key for the protected web files (protect/AssetCipher), or null when the app was built without protection. */
    fun assetKey(packageName: String): ByteArray? =
        com.freehtmltoapk.shell.protect.AssetCipher.key(json.optString("p1", ""), json.optString("p2", ""), packageName)

    private fun color(key: String, def: Int) = parseColor(json.optString(key, ""), def)
    private fun optColor(key: String): Int? = json.optString(key, "").takeIf { it.isNotBlank() }?.let { v ->
        runCatching { Color.parseColor(v.trim()) }.getOrNull()
    }

    companion object {
        const val ASSET_HOST = "appassets.androidplatform.net"
        const val ASSET_ORIGIN = "https://$ASSET_HOST"

        /** Builder output carries encrypted config.bin; exported Android Studio projects use plain config.json. */
        fun load(context: Context): ShellConfig {
            runCatching {
                val blob = context.assets.open("fhta/config.bin").use { it.readBytes() }
                return ShellConfig(RemoteUpdate.patchConfig(context, JSONObject(String(decrypt(context.packageName, blob), Charsets.UTF_8))))
            }
            return try {
                ShellConfig(RemoteUpdate.patchConfig(context, JSONObject(context.assets.open("fhta/config.json").bufferedReader().use { it.readText() })))
            } catch (e: Exception) {
                ShellConfig(JSONObject())
            }
        }

        // Must match apkcore ConfigCrypto: key = SHA-256("fhta-config-v1:" + package), nonce(12) || AES-GCM, AAD = package.
        private fun decrypt(pkg: String, blob: ByteArray): ByteArray {
            val key = javax.crypto.spec.SecretKeySpec(java.security.MessageDigest.getInstance("SHA-256").digest("fhta-config-v1:$pkg".toByteArray()), "AES")
            val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, blob, 0, 12))
            c.updateAAD(pkg.toByteArray())
            return c.doFinal(blob, 12, blob.size - 12)
        }

        /**
         * A user agent the WebView accepts. WebSettings.setUserAgentString throws "Invalid HTTP header value"
         * on a line break or control character (crash reports 2026-11: a whole HTML page pasted into the
         * field), so those become spaces; a value with HTML in it is dropped for the default user agent.
         * Same rule as the builder's Project.cleanUserAgent.
         */
        fun cleanUserAgent(value: String): String {
            val v = value.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").replace(Regex(" {2,}"), " ").trim()
            return if ('<' in v || '>' in v) "" else v.take(500)
        }

        fun parseColor(value: String, def: Int): Int = try {
            if (value.isBlank()) def else Color.parseColor(value.trim())
        } catch (e: IllegalArgumentException) {
            def
        }
    }
}
