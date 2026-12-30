package com.freehtmltoapk.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import org.json.JSONObject
import java.io.File
import com.freehtmltoapk.shell.ShellStrings as S


class MainActivity : Activity() {

    internal val shellAssets = ShellAssets(this)
    // WebSettings must be read on the UI thread; shouldInterceptRequest runs on a worker.
    /** Cached on the UI thread; bridge methods run on the JavaBridge thread and must not touch WebView. */
    @Volatile var proxyUserAgent: String? = null
        internal set
    lateinit var webView: WebView
        internal set
    lateinit var config: ShellConfig
        internal set
    internal lateinit var bridge: NativeBridge
    internal lateinit var extra: ExtraBridge
    internal lateinit var ads: AdsManager
    internal val adsReady get() = ::ads.isInitialized
    internal lateinit var billing: BillingManager
    internal val billingReady get() = ::billing.isInitialized
    /** No-code monetize rules (banner placement, interstitial triggers, rewarded unlocks, product locks). */
    internal lateinit var monetize: MonetizeRules
    /** Push notifications (a no-op outside the push shells); reads the config lazily, after onCreate set it. */
    internal val push = PushManager(this)
    internal lateinit var adTop: FrameLayout
    internal lateinit var adBottom: FrameLayout
    internal lateinit var root: LinearLayout
    internal lateinit var topBar: View
    internal lateinit var bottomBar: View
    lateinit var content: FrameLayout
        internal set
    internal lateinit var progress: ProgressBar
    internal lateinit var refreshSpinner: RefreshIndicator
    /** Close (×) button shown while another website is open inside the app (externalLinks = "inapp"). */
    internal var closeButton: View? = null
    /** True once the page set the bar colours itself (FreeApp.statusBar): light/dark switches keep them. */
    internal var barsFromPage = false
    internal var splash: View? = null
    internal var splashShownAt = 0L
    /** The playing video splash, if any; the splash waits for it as well as for the first page. */
    internal var splashVideo: SplashVideo? = null
    internal var splashPageReady = false
    internal var customView: View? = null
    internal var customViewCallback: WebChromeClient.CustomViewCallback? = null
    internal var fileCallback: ValueCallback<Array<Uri>>? = null
    internal var cameraOutput: Uri? = null
    private var lastBackPress = 0L
    lateinit var sensors: SensorHub
        internal set
    internal lateinit var chrome: NavChrome
    /** Kept instead of WebView.getWebChromeClient(), which only exists from API 26. */
    internal lateinit var chromeClient: ShellChromeClient
    var interceptBack = false
    /** Last main-frame URL (set on the UI thread in onPageStarted/doUpdateVisitedHistory) so bridge threads never touch the WebView. */
    @Volatile var currentUrl: String? = null
        internal set
    /** The main WebView's renderer died and the view was destroyed: nothing may touch it any more. */
    internal var webViewDead = false
    /** The renderer died while the app was not on screen: rebuild when it comes back, not now. */
    internal var recreateOnResume = false
    /** Android System WebView is missing, disabled or updating: a native notice is shown instead of the app. */
    internal var noWebView = false
    internal var firstWebView: WebView? = null
    private val resultCallbacks = HashMap<Int, (Int, Intent?) -> Unit>()
    private var nextResultCode = 1000
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    internal var showingErrorPage = false
    /** The app's hidden bars (builder choice, then the page's FreeApp.fullscreen); see [BarMode]. */
    internal var barMode = BarMode.NONE
    /** STATUS draws under the camera hole: the project's choice (new projects), or the page asked for 'status'. */
    internal var statusUnderCutout = false
    /** What is on screen now: a video in its own fullscreen hides both bars. */
    internal val shownBarMode: BarMode get() = BarMode.shown(barMode, customView != null)
    internal var statusColor = Color.WHITE
    internal var navColor = Color.WHITE
    private val declared: Set<String> by lazy {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toSet() ?: emptySet()
    }
    private val permissionCallbacks = HashMap<Int, (Boolean) -> Unit>()
    private var nextRequestCode = 100
    var lastDeepLink: String? = null
        internal set

    internal val homeUrl: String
        // "/" not "/index.html": React / Vue routers (BrowserRouter) only match "/" as home; "/index.html" showed their 404 page.
        get() = if (config.isUrlMode) config.url else "${ShellConfig.ASSET_ORIGIN}/" + (if (config.entry.substringAfterLast('/') == "index.html") config.entry.removeSuffix("index.html") else config.entry)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = ShellConfig.load(this)
        sensors = SensorHub(this)
        Thread { runCatching { Notifier.rearmAll(applicationContext) } }.start() // OEM force-stop clears alarms
        computeBarColors()
        if (config.blockScreenshots) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (config.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyOrientation(config.orientation)
        window.setBackgroundDrawable(ColorDrawable(pageBackground))

        // WebView can be missing, disabled or mid-update (MissingWebViewPackageException and similar):
        // explain it with a native screen instead of crashing on launch.
        firstWebView = runCatching { WebView(this) }.getOrNull()
        if (firstWebView == null) { noWebView = true; showNoWebViewScreen(); return }

        buildLayout()
        configureWebView()
        statusUnderCutout = config.statusUnderCutout
        setBarMode(BarMode.fromConfig(config.fullscreen, config.hideStatusBar))
        if (config.splashEnabled) showSplash()
        // Billing first: a "Remove ads" product bought earlier must stop ads before they load.
        billing.start()
        ads.attach(adTop, adBottom)
        monetize.start()
        registerBack()
        sweepCache()
        // After the splash is up so the system dialog appears over it, not over a blank window.
        window.decorView.post { askLaunchPermissions() }

        failedUrl = savedInstanceState?.getString(STATE_FAILED_URL)
        if (rendererCrashes >= 2) {
            // Two renderer crashes in a row (page OOM and the like): stop the recreate loop and show the error page.
            val u = crashedUrl ?: homeUrl
            rendererCrashes = 0; crashedUrl = null
            if (config.offlinePage) showOfflinePage(u, "The page stopped responding", ErrorKind.SERVER) else webView.loadUrl(homeUrl)
        } else if (savedInstanceState?.getString(STATE_URL)?.takeIf { it.isNotBlank() && it != ERROR_URL } != null) {
            // Back from the background after the process was reclaimed: reopen the page the person was on.
            webView.loadUrl(savedInstanceState.getString(STATE_URL)!!)
        } else {
            // A notification tapped while the app was closed opens its page first (push shells only).
            val deep = deepLinkTarget(intent) ?: push.pendingClick(intent)?.let { pushTarget(it) }
            val first = deep ?: homeUrl
            // Remote update: the maintenance screen or "please update" instead of the app (RemoteUpdate.kt).
            val blocking = updateBlockingPage()
            if (blocking != null) showUpdateBlockingPage(blocking)
            // Remote start page with no network: show the offline page at once instead of after a timeout.
            else if (config.offlinePage && !first.startsWith(ShellConfig.ASSET_ORIGIN) && !isOnline()) showOfflinePage(first, "net::ERR_INTERNET_DISCONNECTED")
            else webView.loadUrl(first)
        }
        RemoteUpdate.checkSoon(this, config.update, gapMs = RemoteUpdate.START_GAP_MS)
    }

    /** The remote update's full-screen page (maintenance / please update) in the app's colours, or null. */
    internal fun updateBlockingPage(): String? {
        if (config.update == null) return null
        val bg = String.format("#%06X", 0xFFFFFF and pageBackground)
        val fg = if (isLight(pageBackground)) "#1F2937" else "#E5E7EB"
        return RemoteUpdate.blockingPage(this, bg, fg, String.format("#%06X", 0xFFFFFF and config.progressColor))
    }

    internal var showingUpdateBlock = false
    private fun showUpdateBlockingPage(html: String) {
        showingUpdateBlock = true
        webView.loadDataWithBaseURL(ShellConfig.ASSET_ORIGIN + "/__fhta_block", html, "text/html", "utf-8", null)
    }

    internal var closeHost: android.widget.TextView? = null
    internal var closeX: android.widget.TextView? = null

    /**
     * Slim bar shown above another website opened inside the app: its address on the left (so people
     * see they are still in the app, on another site) and a × on the right that returns to the app.
     * A bar instead of a floating button so it never covers the other site's own header buttons.
     */

    /** One shared runnable so onDestroy can remove exactly our splash posts (not everything on the ViewRoot handler). */
    internal val splashHide = Runnable {
        val s = splash ?: return@Runnable
        splash = null
        splashVideo?.let { v -> s.postDelayed({ v.release() }, config.splashFadeMs.coerceIn(0, 2000) + 100) }
        splashVideo = null
        s.animate().alpha(0f).setDuration(config.splashFadeMs.coerceIn(0, 2000)).withEndAction { (s.parent as? ViewGroup)?.removeView(s) }.start()
    }

    /** The page background for the current light/dark system mode. */
    val pageBackground: Int get() = config.backgroundColorDark?.takeIf { isNightMode() } ?: config.backgroundColor

    fun isNight() = isNightMode()

    internal fun isNightMode() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Side-menu "Restore purchases" (added by MonetizeRules.navWithRestore): the page script asks Google Play again. */
    fun restorePurchases() {
        if (noWebView || webViewDead || isDestroyed) return
        webView.evaluateJavascript("window.__fhtaMonetize&&window.__fhtaMonetize.restore()", null)
    }

    internal var failedUrl: String? = null

    enum class ErrorKind { OFFLINE, SERVER, TIMEOUT, SSL }

    internal val loadWatchdog = Handler(Looper.getMainLooper())
    internal val splashFallback = Handler(Looper.getMainLooper())

    @Deprecated("Activity result API is androidx-only")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        resultCallbacks.remove(requestCode)?.let { it(resultCode, data); return }
        if (requestCode != REQ_FILE) { super.onActivityResult(requestCode, resultCode, data); return }
        val cb = fileCallback ?: return
        fileCallback = null
        if (resultCode != RESULT_OK) { cb.onReceiveValue(null); return }
        val uris = ArrayList<Uri>()
        data?.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { uris += it } }
        data?.data?.let { if (it !in uris) uris += it }
        if (uris.isEmpty()) cameraOutput?.let { out ->
            val f = File(FilesProvider.sharedDir(this), out.lastPathSegment ?: "")
            if (f.exists() && f.length() > 0) uris += out
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    fun startForResult(intent: Intent, cb: (Int, Intent?) -> Unit) {
        val code = nextResultCode++
        resultCallbacks[code] = cb
        try { startActivityForResult(intent, code) } catch (e: Exception) { resultCallbacks.remove(code); cb(RESULT_CANCELED, null) }
    }

    /** Launches another app; never crashes when no app (or an OEM-stripped screen) can handle it. */
    fun safeStart(intent: Intent, failMessage: String = "No app can handle this action"): Boolean = try {
        startActivity(intent); true
    } catch (e: Exception) {
        if (!isFinishing) Toast.makeText(this, failMessage, Toast.LENGTH_SHORT).show()
        dispatchEvent("fhta:error", JSONObject().put("action", intent.action ?: "").put("message", e.javaClass.simpleName))
        false
    }

    fun setToolbarTitle(t: String) { setTitle(t); chrome.setTitle(t) }
    fun goBackOrNothing() { if (webView.canGoBack()) webView.goBack() }
    fun appLabel(): String = applicationInfo.loadLabel(packageManager).toString()
    fun haptic() = webView.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)

    /** Resolves a menu target: absolute URLs as-is, paths against the site root (or the website for URL apps). */
    fun resolveNavUrl(target: String): String? {
        val t = target.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        val base = if (config.isUrlMode) config.url.substringBefore("?").let { u -> Uri.parse(u).let { "${it.scheme}://${it.authority}" } } else ShellConfig.ASSET_ORIGIN
        return base + "/" + t.trimStart('/')
    }

    fun sharePage() {
        val url = webView.url?.takeUnless { it.startsWith(ShellConfig.ASSET_ORIGIN) || it.startsWith("data:") }
        val text = listOfNotNull(webView.title, url).joinToString("\n").ifBlank { appLabel() }
        safeStart(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share"))
    }

    // ----------------------------------------------------------- permissions

    fun hasDeclared(permission: String) = permission in declared

    /** Safe from any thread: all bookkeeping happens on the UI thread. [cb] runs on the UI thread. */
    fun requestRuntime(perms: Array<String>, anyGranted: Boolean = false, cb: (Boolean) -> Unit) = runOnUiThread {
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { cb(true); return@runOnUiThread }
        val code = nextRequestCode++
        permissionCallbacks[code] = cb
        pendingAny[code] = anyGranted
        askedBefore.addAll(missing)
        requestPermissions(missing.toTypedArray(), code)
    }

    /** Permissions this app has asked for at least once (rationale is only meaningful after a first ask). */
    val askedBefore: MutableSet<String> by lazy {
        java.util.Collections.synchronizedSet(getSharedPreferences("fhta_perm", MODE_PRIVATE).getStringSet("asked", emptySet())!!.toMutableSet())
    }

    private val pendingAny = HashMap<Int, Boolean>()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val cb = permissionCallbacks.remove(requestCode) ?: return
        val any = pendingAny.remove(requestCode) ?: false
        runCatching { getSharedPreferences("fhta_perm", MODE_PRIVATE).edit().putStringSet("asked", HashSet(askedBefore)).apply() }
        val ok = if (any) grantResults.any { it == PackageManager.PERMISSION_GRANTED }
        else grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        cb(ok)
    }

    fun dispatchEvent(name: String, detail: JSONObject) = runOnUiThread {
        if (noWebView || webViewDead || isDestroyed) return@runOnUiThread
        webView.evaluateJavascript("window.dispatchEvent(new CustomEvent(${JSONObject.quote(name)},{detail:$detail}))", null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (noWebView || webViewDead) return
        // A notification tapped after the last activity closed (push shells only; the link is kept in memory).
        push.pendingClick(intent)?.let { openPushLink(it); return }
        val target = deepLinkTarget(intent) ?: return
        dispatchEvent("fhta:deeplink", JSONObject().put("url", lastDeepLink))
        webView.loadUrl(target)
    }

    // ------------------------------------------------------------ lifecycle

    private fun registerBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
    }

    @Deprecated("Pre-33 back handling")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        if (::webView.isInitialized && !webViewDead && !showingErrorPage) {
            webView.evaluateJavascript("(typeof window.handleAndroidSystemBack === 'function') ? window.handleAndroidSystemBack() : 'EXIT'") { res ->
                if (res != "\"HANDLED\"") runOnUiThread { proceedDefaultBack() }
            }
            return
        }
        proceedDefaultBack()
    }

    private fun proceedDefaultBack() {
        when {
            extra.closeOverlay() -> Unit
            customView != null -> chromeClient.onHideCustomView()
            chrome.isDrawerOpen() -> chrome.closeDrawer()
            ::monetize.isInitialized && monetize.closeSheetOnBack { handleBack() } -> Unit
            interceptBack -> dispatchEvent("fhta:back", JSONObject())
            // From an error page never step back into the URL that just failed (that loops forever).
            showingErrorPage -> if (!backPastError()) exitOrConfirm()
            config.historyBack && webView.canGoBack() -> if (!backSkipping(null)) exitOrConfirm()
            else -> exitOrConfirm()
        }
    }

    private fun exitOrConfirm() {
        if (config.confirmExit && System.currentTimeMillis() - lastBackPress > 2000) {
            lastBackPress = System.currentTimeMillis()
            Toast.makeText(this, S.get(S.K.PRESS_BACK), Toast.LENGTH_SHORT).show()
        } else finish()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // A dialog, an ad, a picker or the notification shade can bring hidden bars back.
        // Apps that hide no bar are left exactly as before (nothing to restore).
        if (hasFocus && !noWebView && ::root.isInitialized && shownBarMode != BarMode.NONE) applySystemBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation: the navigation buttons move to the side; keep the chosen bars hidden and re-measure.
        if (!noWebView && ::root.isInitialized && shownBarMode != BarMode.NONE) applySystemBars()
        if (noWebView || webViewDead || config.darkMode != "auto") return
        applyDarkMode()
        // Switching light/dark while open: repaint the areas that show the page background.
        if (config.backgroundColorDark != null) {
            val bg = pageBackground
            window.setBackgroundDrawable(ColorDrawable(bg)); content.setBackgroundColor(bg)
            if (!extra.isCameraBehind) webView.setBackgroundColor(bg)
        }
        // ...and the top and bottom bars, unless the page picked their colours itself.
        if (!barsFromPage) {
            computeBarColors()
            topBar.setBackgroundColor(statusColor); bottomBar.setBackgroundColor(navColor); root.setBackgroundColor(navColor)
            updateBarIcons()
        }
        refreshSpinner.setColors(isNightMode(), null)
        styleCloseButton()
        chrome.applyTheme()
    }

    /**
     * Dark mode "Off" / "Always" pin the app to a light / dark configuration, so the theme, isNightMode()
     * and the page's prefers-color-scheme all agree; "Follow system" leaves the phone's setting.
     */
    override fun attachBaseContext(newBase: Context) {
        val mode = runCatching { ShellConfig.load(newBase).darkMode }.getOrDefault("light")
        if (mode == "light" || mode == "dark") {
            val c = Configuration(newBase.resources.configuration)
            c.uiMode = (c.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (mode == "dark") Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            // applyOverrideConfiguration, not super.attachBaseContext(createConfigurationContext(c)): a configuration
            // context is not this Activity, and PrintManager.print() then threw "Can print only from an activity"
            // (every print crashed apps with dark mode Off/Always; phone check 2026-11-25).
            super.attachBaseContext(newBase)
            applyOverrideConfiguration(c)
        } else super.attachBaseContext(newBase)
    }

    /**
     * Dark mode has two parts. The page is always told the phone is dark (prefers-color-scheme: dark,
     * from the night theme), so sites with their own dark design switch to it. Recolouring pages that
     * have no dark design (Chrome's automatic darkening) only happens with darkenPages: on sites that
     * already are dark it shifted greys and borders and fought the site's own theme.
     */
    internal fun applyDarkMode() {
        val s = webView.settings
        val dark = config.darkMode == "dark" || (config.darkMode == "auto" && isNightMode())
        if (Build.VERSION.SDK_INT >= 33) s.isAlgorithmicDarkeningAllowed = dark && config.darkenPages
        else if (Build.VERSION.SDK_INT >= 29) {
            // Android 10-12: FORCE_DARK_ON is what makes prefers-color-scheme dark; the strategy decides
            // whether pages without dark styles are also darkened by the browser.
            @Suppress("DEPRECATION")
            s.forceDark = if (dark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
            runCatching {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.FORCE_DARK_STRATEGY)) @Suppress("DEPRECATION")
                    androidx.webkit.WebSettingsCompat.setForceDarkStrategy(s,
                        if (config.darkenPages) androidx.webkit.WebSettingsCompat.DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING
                        else androidx.webkit.WebSettingsCompat.DARK_STRATEGY_WEB_THEME_DARKENING_ONLY)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (noWebView) return
        // Only the page address, never webView.saveState(): a long history or big form state went over the
        // ~1 MB Binder limit (TransactionTooLargeException when the app went to the background; AppMint).
        val url = if (showingErrorPage) failedUrl else currentUrl
        url?.takeIf { it.length < 8000 }?.let { outState.putString(STATE_URL, it) }
        outState.putString(STATE_FAILED_URL, failedUrl) // Back from a restored error page must still skip the failed URL
    }

    /** True between onResume and onPause (NFC reader mode and similar need the foreground). */
    var isActivityResumed = false
        internal set

    /** Back on screen: look for an update (at most every 3 h) and show a maintenance screen switched on meanwhile. */
    private fun remoteUpdateOnResume() {
        if (noWebView || webViewDead || config.update == null) return
        RemoteUpdate.checkSoon(this, config.update)
        if (!showingUpdateBlock) updateBlockingPage()?.let { showUpdateBlockingPage(it) }
    }

    override fun onResume() {
        super.onResume(); isActivityResumed = true
        if (noWebView) return
        if (recreateOnResume) { recreateOnResume = false; recreate(); return } // renderer reclaimed in the background
        if (!webViewDead) webView.onResume()
        sensors.resumeAll()
        ads.resume()
        remoteUpdateOnResume()
        dispatchEvent("fhta:resume", JSONObject())
    }

    override fun onPause() {
        isActivityResumed = false
        if (noWebView) { super.onPause(); return }
        dispatchEvent("fhta:pause", JSONObject())
        if (::monetize.isInitialized) monetize.onPause()
        ads.pause()
        sensors.pauseAll(); if (!webViewDead) webView.onPause()
        runCatching { CookieManager.getInstance().flush() }; super.onPause()
    }

    override fun onStart() {
        super.onStart()
        if (noWebView) return
        if (::extra.isInitialized) extra.foregrounded()
        if (!hasDeclared(Manifest.permission.ACCESS_NETWORK_STATE)) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                dispatchEvent("fhta:network", JSONObject().put("online", true))
                // Back online while the offline page is showing: retry by itself.
                runOnUiThread { if (showingErrorPage && !isFinishing) webView.postDelayed({ if (showingErrorPage && isOnline()) reloadPage() }, 600) }
            }
            override fun onLost(network: android.net.Network) = dispatchEvent("fhta:network", JSONObject().put("online", cm.activeNetwork != null))
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); networkCallback = cb }
    }

    override fun onStop() {
        // Really in the background (not just our own permission dialog / review sheet): release
        // camera, NFC, location and recording; the page is told with "interrupted" events.
        if (::extra.isInitialized) extra.backgrounded()
        networkCallback?.let { cb -> runCatching { (getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(cb) } }
        networkCallback = null
        super.onStop()
    }

    override fun onDestroy() {
        loadWatchdog.removeCallbacksAndMessages(null)
        splashFallback.removeCallbacksAndMessages(null)
        splash?.removeCallbacks(splashHide)
        if (!noWebView) {
            runCatching { bridge.shutdown() }
            runCatching { extra.shutdown() }
            runCatching { ads.destroy() }
            runCatching { billing.destroy() }
            runCatching { push.destroy() }
            if (!webViewDead) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                runCatching { webView.destroy() }
            }
        }
        super.onDestroy()
    }

    /** Shared copies, camera captures and recordings older than a day are leftovers: sweep them in the background. */
    private fun sweepCache() = Thread {
        val cutoff = System.currentTimeMillis() - 24 * 3600_000L
        listOf(FilesProvider.sharedDir(this), cacheDir).forEach { dir ->
            dir.listFiles()?.forEach { f ->
                val ours = dir != cacheDir || f.name.startsWith("rec_") || f.name.startsWith("capture_") || f.name.startsWith("photo_")
                if (ours && f.isFile && f.lastModified() < cutoff) runCatching { f.delete() }
            }
        }
    }.apply { priority = Thread.MIN_PRIORITY }.start()

    internal fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        internal const val REQ_FILE = 42
        /** History/base URL of the built-in error page. */
        const val ERROR_URL = "https://appassets.androidplatform.net/__fhta/error"
        private const val STATE_FAILED_URL = "fhta_failedUrl"
        private const val STATE_URL = "fhta_url"
        /** Shared hosting suffixes where every subdomain belongs to someone else (never "same site"). */
        internal val MULTI_TENANT = setOf("github.io", "netlify.app", "vercel.app", "pages.dev", "web.app", "firebaseapp.com", "herokuapp.com", "surge.sh", "glitch.me", "repl.co")
        // Renderer-crash bookkeeping survives recreate() (same process) so onCreate can break the loop.
        internal var rendererCrashes = 0
        internal var lastRendererCrash = 0L
        internal var crashedUrl: String? = null
    }
}
