package com.freehtmltoapk.shell

import android.os.SystemClock
import android.view.View
import android.webkit.JavascriptInterface
import android.widget.FrameLayout
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.banner.AdSize
import com.google.android.libraries.ads.mobile.sdk.banner.AdView
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAd
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AgeRestrictedTreatment
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.common.RequestConfiguration
import com.google.android.libraries.ads.mobile.sdk.initialization.AdapterStatus
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAd
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAd
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.rewardedinterstitial.RewardedInterstitialAd
import com.google.android.libraries.ads.mobile.sdk.rewardedinterstitial.RewardedInterstitialAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.appopen.AppOpenAd
import com.google.android.libraries.ads.mobile.sdk.appopen.AppOpenAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAd
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdView
import com.google.android.libraries.ads.mobile.sdk.nativead.MediaView
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdLoader
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdLoaderCallback
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdRequest
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AdMob integration for the "ads" shell: GDPR/US-state consent via UMP first, then banner,
 * interstitial (manual, timed or every N page loads, with a frequency cap) and rewarded ads.
 * Any SDK failure is contained so a bad ID can never crash the app.
 */
class AdsManager(private val activity: MainActivity, private val cfg: JSONObject) {

    private val enabled = cfg.optBoolean("enabled", false)
    private val test = cfg.optBoolean("testMode", true)
    private fun unit(key: String, testId: String) = if (test) testId else cfg.optString(key).trim()
    private val bannerUnit get() = unit("bannerUnit", "ca-app-pub-3940256099942544/9214589741")
    private val interstitialUnit get() = unit("interstitialUnit", "ca-app-pub-3940256099942544/1033173712")
    private val rewardedUnit get() = unit("rewardedUnit", "ca-app-pub-3940256099942544/5224354917")
    private val rewardedInterstitialUnit get() = unit("rewardedInterstitialUnit", "ca-app-pub-3940256099942544/5354046379")
    private val appOpenUnit get() = unit("appOpenUnit", "ca-app-pub-3940256099942544/9257395921")
    private val nativeUnit get() = unit("nativeUnit", "ca-app-pub-3940256099942544/2247696110")
    /** A per-placement unit from the rules (ignored in test mode, like every override). */
    private fun pick(override: String?, dflt: String) = override?.trim()?.takeIf { it.isNotBlank() && !test } ?: dflt

    private var topSlot: FrameLayout? = null
    private var bottomSlot: FrameLayout? = null
    private var banner: AdView? = null
    private var bannerLoaded = false
    private var interstitial: InterstitialAd? = null
    private var rewarded: RewardedAd? = null
    private var rewardedInterstitial: RewardedInterstitialAd? = null
    private var appOpen: AppOpenAd? = null
    private var appOpenLoadedAt = 0L
    /** Native ads and inline banners positioned over placeholder elements of the page (id -> view), see [overlay]. */
    private val overlays = HashMap<String, Overlay>()
    private class Overlay(val kind: String, var view: View?, var nativeAd: NativeAd? = null, var loading: Boolean = false)
    private var lastFullScreen = 0L
    private var pageLoads = 0
    private val started = AtomicBoolean(false)
    /** True once MobileAds.initialize has returned. The SDK refuses every ad call before that, while [started] is already true. */
    @Volatile private var sdkReady = false
    @Volatile private var destroyed = false
    /** False between pause() and resume(); auto interstitials never show in the background. */
    @Volatile private var foreground = true
    /** True while a full-screen ad is being shown; a second show is rejected instead of replacing the callback. */
    private var showing = false
    private var periodicArmed = false
    /** The user bought "Remove ads": no banner or interstitial from now on. Rewarded ads stay, the user asks for those. */
    @Volatile private var adFree = false
    private lateinit var consent: ConsentInformation
    private val timer = android.os.Handler(android.os.Looper.getMainLooper())
    private val periodic = object : Runnable {
        override fun run() {
            if (destroyed || !periodicArmed) return
            if (foreground) showInterstitialNow(auto = true)
            timer.postDelayed(this, cfg.optInt("interstitialEverySec", 0) * 1000L)
        }
    }

    val jsInterface: Any? get() = if (enabled) this else null

    fun attach(top: FrameLayout, bottom: FrameLayout) {
        topSlot = top; bottomSlot = bottom
        if (!enabled || (adFree && !cfg.optBoolean("rewardedEnabled"))) return
        try {
            consent = UserMessagingPlatform.getConsentInformation(activity)
            val params = ConsentRequestParameters.Builder().setTagForUnderAgeOfConsent(cfg.optBoolean("childDirected", false)).build()
            consent.requestConsentInfoUpdate(activity, params, {
                UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) { _ -> if (consent.canRequestAds()) start() }
            }, { _ -> if (consent.canRequestAds()) start() })
            if (consent.canRequestAds()) start() // consent from a previous session
        } catch (e: Throwable) {
            // Consent could not be determined: leave ads off rather than serving without consent.
            android.util.Log.w("AdsManager", "UMP consent failed, ads disabled", e)
            activity.dispatchEvent("fhta:ads", JSONObject().put("event", "initFailed").put("error", "consent_failed"))
        }
    }

    private fun start() {
        if (destroyed || !started.compareAndSet(false, true)) return
        Thread {
            // Next-Gen takes the AdMob app id in code (InitializationConfig). It is the same id the UMP SDK still
            // reads from the manifest, so take it from there — the generator writes the creator's real id (or a test id).
            // The request configuration (test devices, child-directed) is applied in onInitialized: in 1.7.0
            // MobileAds.setRequestConfiguration() THROWS when called before initialize, which left ads dead.
            try {
                MobileAds.initialize(activity, InitializationConfig.Builder(admobAppId()).build()) { sdkReady = true; activity.runOnUiThread { onInitialized() } }
                sdkReady = true
            } catch (e: Throwable) {
                started.set(false) // the next attach or adsBack may try again
                activity.dispatchEvent("fhta:ads", JSONObject().put("event", "initFailed").put("error", e.message ?: ""))
            }
        }.start()
    }

    private fun onInitialized() {
        if (destroyed || activity.isFinishing || activity.isDestroyed) return
        // Next-Gen: the request configuration must be set AFTER initialize (it throws if set before), and before the
        // first ad load below so test devices take effect. child-directed moved from TAG_FOR_CHILD_DIRECTED_TREATMENT
        // to AgeRestrictedTreatment.
        try {
            val devices = cfg.optJSONArray("testDevices")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            MobileAds.setRequestConfiguration(RequestConfiguration.Builder().setTestDeviceIds(devices)
                .setAgeRestrictedTreatment(if (cfg.optBoolean("childDirected")) AgeRestrictedTreatment.CHILD else AgeRestrictedTreatment.UNSPECIFIED)
                .build())
        } catch (e: Throwable) { android.util.Log.w("AdsManager", "setRequestConfiguration failed", e) }
        activity.dispatchEvent("fhta:ads", JSONObject().put("event", "initialized").put("adapters", adapters()))
        if (!adFree && cfg.optBoolean("bannerEnabled") && cfg.optBoolean("bannerAuto", true)) loadBannerNow(null, cfg.optString("bannerPosition", "bottom"), true)
        if (!adFree && cfg.optBoolean("interstitialEnabled") && cfg.optBoolean("interstitialAuto", true)) loadInterstitialNow(null)
        if (cfg.optBoolean("rewardedEnabled") && cfg.optBoolean("rewardedAuto", true)) loadRewardedNow(null)
        // Ads already inside the web content (AdSense, H5 Games, IMA) are attributed correctly once the WebView is registered.
        try { MobileAds.registerWebView(activity.webView) } catch (_: Throwable) {}
        val every = cfg.optInt("interstitialEverySec", 0)
        if (!adFree && cfg.optBoolean("interstitialEnabled") && every >= 30) {
            periodicArmed = true
            if (foreground) timer.postDelayed(periodic, every * 1000L)
        }
    }

    private fun event(name: String, extra: JSONObject = JSONObject()) = activity.dispatchEvent("fhta:ads", extra.put("event", name))
    /** The AdMob app id for Next-Gen init, read from the manifest meta-data the generator writes (the same id UMP uses). */
    private fun admobAppId(): String = try {
        activity.packageManager.getApplicationInfo(activity.packageName, android.content.pm.PackageManager.GET_META_DATA)
            .metaData?.getString("com.google.android.gms.ads.APPLICATION_ID").orEmpty()
    } catch (_: Throwable) { "" }
    /** A full-screen / native ad request carries the unit id in Next-Gen (not a separate load-call argument). */
    private fun request(unit: String) = AdRequest.Builder(unit).build()
    /** A banner request: unit id + adaptive size, plus the Google "collapsible" extra when it should fold (top/bottom). */
    private fun bannerRequest(unit: String, size: AdSize, collapsible: String? = null) = BannerAdRequest.Builder(unit, size)
        .apply { if (collapsible != null) setGoogleExtrasBundle(Bundle().apply { putString("collapsible", collapsible) }) }.build()

    // ---------------------------------------------------------------- banner

    private fun loadBannerNow(unitOverride: String?, position: String, show: Boolean, collapsible: Boolean = false) {
        if (adFree) { event("bannerSkipped", JSONObject().put("reason", "ad_free")); return }
        val slot = (if (position == "top") topSlot else bottomSlot) ?: return
        try {
            banner?.let { (it.parent as? FrameLayout)?.removeView(it); it.destroy() }
            val view = AdView(activity)
            val widthDp = (activity.resources.displayMetrics.widthPixels / activity.resources.displayMetrics.density).toInt()
            val unit = unitOverride?.takeIf { it.isNotBlank() && !test } ?: bannerUnit
            val size = AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, widthDp)
            slot.addView(view, FrameLayout.LayoutParams(-1, -2))
            slot.visibility = if (show) View.VISIBLE else View.GONE
            banner = view
            // Next-Gen: size + unit go into the BannerAdRequest; click events arrive on the loaded ad's event callback.
            view.loadAd(bannerRequest(unit, size, if (collapsible) (if (position == "top") "top" else "bottom") else null), object : AdLoadCallback<BannerAd> {
                override fun onAdLoaded(ad: BannerAd) {
                    bannerLoaded = true; event("bannerLoaded")
                    ad.adEventCallback = object : BannerAdEventCallback {
                        override fun onAdClicked() = event("bannerClicked").let { }
                    }
                }
                override fun onAdFailedToLoad(adError: LoadAdError) { bannerLoaded = false; event("bannerFailed", JSONObject().put("message", adError.message)) }
            })
        } catch (e: Throwable) { event("bannerFailed", JSONObject().put("message", e.message ?: "")) }
    }

    // ---------------------------------------------------------- interstitial

    private fun loadInterstitialNow(unitOverride: String?) {
        try {
            val unit = unitOverride?.takeIf { it.isNotBlank() && !test } ?: interstitialUnit
            InterstitialAd.load(request(unit), object : AdLoadCallback<InterstitialAd> {
                override fun onAdLoaded(ad: InterstitialAd) { interstitial = ad; event("interstitialLoaded") }
                override fun onAdFailedToLoad(adError: LoadAdError) { interstitial = null; event("interstitialFailed", JSONObject().put("message", adError.message)) }
            })
        } catch (e: Throwable) { event("interstitialFailed", JSONObject().put("message", e.message ?: "")) }
    }

    private fun showInterstitialNow(auto: Boolean): Boolean {
        if (destroyed || activity.isFinishing) return false
        if (auto && !foreground) return false
        if (adFree) { if (!auto) event("interstitialSkipped", JSONObject().put("reason", "ad_free")); return false }
        val ad = interstitial ?: run { if (!auto) event("interstitialNotReady"); return false }
        if (showing) { event("interstitialSkipped", JSONObject().put("reason", "show_in_progress")); return false }
        val cap = cfg.optInt("minIntervalSec", 60) * 1000L
        if (SystemClock.elapsedRealtime() - lastFullScreen < cap) { event("interstitialSkipped", JSONObject().put("reason", "frequency_cap")); return false }
        showing = true
        ad.adEventCallback = object : InterstitialAdEventCallback {
            // Next-Gen fires these off the main thread; hop to main before touching showing/interstitial and reloading.
            override fun onAdShowedFullScreenContent() = event("interstitialShown").let { }
            override fun onAdDismissedFullScreenContent() = onMain {
                showing = false; interstitial = null; lastFullScreen = SystemClock.elapsedRealtime(); event("interstitialDismissed")
                if (!destroyed && cfg.optBoolean("interstitialAuto", true)) loadInterstitialNow(null)
            }
            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) = onMain {
                showing = false; interstitial = null; event("interstitialShowFailed", JSONObject().put("message", fullScreenContentError.message))
                if (!destroyed && cfg.optBoolean("interstitialAuto", true)) loadInterstitialNow(null)
            }
        }
        try { ad.show(activity) } catch (e: Throwable) {
            showing = false; interstitial = null; event("interstitialShowFailed", JSONObject().put("message", e.message ?: "")); return false
        }
        return true
    }

    // -------------------------------------------------------------- rewarded

    private fun loadRewardedNow(unitOverride: String?) {
        try {
            val unit = unitOverride?.takeIf { it.isNotBlank() && !test } ?: rewardedUnit
            RewardedAd.load(request(unit), object : AdLoadCallback<RewardedAd> {
                override fun onAdLoaded(ad: RewardedAd) { rewarded = ad; event("rewardedLoaded") }
                override fun onAdFailedToLoad(adError: LoadAdError) { rewarded = null; event("rewardedFailed", JSONObject().put("message", adError.message)) }
            })
        } catch (e: Throwable) { event("rewardedFailed", JSONObject().put("message", e.message ?: "")) }
    }

    private fun rewardError(id: String, error: String) =
        activity.dispatchEvent("fhta:reward", JSONObject().put("id", id).put("ok", false).put("error", error))

    private fun showRewardedNow(id: String) {
        if (destroyed || activity.isFinishing) { rewardError(id, "not_available"); return }
        val ad = rewarded ?: run { rewardError(id, "not_ready"); return }
        if (showing) { rewardError(id, "show_in_progress"); return }
        showing = true
        var earned: JSONObject? = null
        ad.adEventCallback = object : RewardedAdEventCallback {
            override fun onAdDismissedFullScreenContent() = onMain {
                showing = false; rewarded = null; lastFullScreen = SystemClock.elapsedRealtime()
                activity.dispatchEvent("fhta:reward", (earned ?: JSONObject().put("ok", false).put("error", "dismissed")).put("id", id))
                if (!destroyed && cfg.optBoolean("rewardedAuto", true)) loadRewardedNow(null)
            }
            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) = onMain {
                showing = false; rewarded = null; rewardError(id, fullScreenContentError.message)
                if (!destroyed && cfg.optBoolean("rewardedAuto", true)) loadRewardedNow(null)
            }
        }
        try { ad.show(activity) { item -> earned = JSONObject().put("ok", true).put("amount", item.amount).put("type", item.type) } }
        catch (e: Throwable) { showing = false; rewarded = null; rewardError(id, e.message ?: "show_failed") }
    }

    // ------------------------------------------------- rewarded interstitial

    private fun loadRewardedInterstitialNow(unitOverride: String?) {
        try {
            RewardedInterstitialAd.load(request(pick(unitOverride, rewardedInterstitialUnit)), object : AdLoadCallback<RewardedInterstitialAd> {
                override fun onAdLoaded(ad: RewardedInterstitialAd) { rewardedInterstitial = ad; event("rewardedInterstitialLoaded") }
                override fun onAdFailedToLoad(adError: LoadAdError) { rewardedInterstitial = null; event("rewardedInterstitialFailed", JSONObject().put("message", adError.message)) }
            })
        } catch (e: Throwable) { event("rewardedInterstitialFailed", JSONObject().put("message", e.message ?: "")) }
    }

    /** Shown only after the page's intro sheet (policy: the user is told an ad is coming and can skip it). */
    private fun showRewardedInterstitialNow(id: String) {
        if (destroyed || activity.isFinishing) { rewardError(id, "not_available"); return }
        val ad = rewardedInterstitial ?: run { rewardError(id, "not_ready"); return }
        if (showing) { rewardError(id, "show_in_progress"); return }
        showing = true
        var earned: JSONObject? = null
        ad.adEventCallback = object : RewardedInterstitialAdEventCallback {
            override fun onAdDismissedFullScreenContent() = onMain {
                showing = false; rewardedInterstitial = null; lastFullScreen = SystemClock.elapsedRealtime()
                activity.dispatchEvent("fhta:reward", (earned ?: JSONObject().put("ok", false).put("error", "dismissed")).put("id", id))
                if (!destroyed) loadRewardedInterstitialNow(null)
            }
            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) = onMain {
                showing = false; rewardedInterstitial = null; rewardError(id, fullScreenContentError.message)
                if (!destroyed) loadRewardedInterstitialNow(null)
            }
        }
        try { ad.show(activity) { item -> earned = JSONObject().put("ok", true).put("amount", item.amount).put("type", item.type) } }
        catch (e: Throwable) { showing = false; rewardedInterstitial = null; rewardError(id, e.message ?: "show_failed") }
    }

    // -------------------------------------------------------------- app open

    private fun loadAppOpenNow(unitOverride: String?) {
        try {
            AppOpenAd.load(request(pick(unitOverride, appOpenUnit)), object : AdLoadCallback<AppOpenAd> {
                override fun onAdLoaded(ad: AppOpenAd) { appOpen = ad; appOpenLoadedAt = SystemClock.elapsedRealtime(); event("appOpenLoaded") }
                override fun onAdFailedToLoad(adError: LoadAdError) { appOpen = null; event("appOpenFailed", JSONObject().put("message", adError.message)) }
            })
        } catch (e: Throwable) { event("appOpenFailed", JSONObject().put("message", e.message ?: "")) }
    }

    /** The rules script decides WHEN (on return from the background, never on a fresh first launch); this only shows a loaded ad. */
    private fun showAppOpenNow(): Boolean {
        if (destroyed || activity.isFinishing || adFree || showing) return false
        // Google: app open ads expire after four hours.
        val ad = appOpen?.takeIf { SystemClock.elapsedRealtime() - appOpenLoadedAt < 4 * 3600_000L } ?: run { appOpen = null; event("appOpenNotReady"); return false }
        showing = true
        ad.adEventCallback = object : AppOpenAdEventCallback {
            override fun onAdShowedFullScreenContent() = event("appOpenShown").let { }
            override fun onAdDismissedFullScreenContent() = onMain { showing = false; appOpen = null; lastFullScreen = SystemClock.elapsedRealtime(); event("appOpenDismissed"); if (!destroyed) loadAppOpenNow(null) }
            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) = onMain { showing = false; appOpen = null; event("appOpenShowFailed", JSONObject().put("message", fullScreenContentError.message)) }
        }
        try { ad.show(activity) } catch (e: Throwable) { showing = false; appOpen = null; return false }
        return true
    }

    // ---------------------------------------- overlays: native ads and inline banners over page placeholders

    /**
     * The page script reports a placeholder element's rectangle (device pixels, relative to the WebView) on every
     * scroll/resize; the native view follows it and hides when the element is off-screen or covered. Nothing is
     * ever drawn over content the user is interacting with: the view sits exactly where the page left room.
     */
    private fun overlayNow(id: String, kind: String, unitOverride: String?, template: String, l: Int, t: Int, w: Int, h: Int, visible: Boolean, cutTop: Int = 0, cutBottom: Int = 0) {
        if (adFree) { removeOverlayNow(id); return }
        val host = activity.content
        var o = overlays[id]
        if (o == null) {
            if (overlays.size >= 6 || w <= 0) return
            o = Overlay(kind, null); overlays[id] = o
            if (kind == "inline") {
                val view = AdView(activity)
                val d = activity.resources.displayMetrics.density
                val widthDp = (w / d).toInt().coerceAtLeast(200)
                // Never taller than its slot: an inline banner spilling over the app's own buttons breaks AdMob policy.
                val maxHDp = (h / d).toInt().coerceAtLeast(50)
                val unit = pick(unitOverride, bannerUnit)
                val size = AdSize.getInlineAdaptiveBannerAdSize(widthDp, maxHDp)
                val box = ScrollPass(activity) { activity.webView }.apply { addView(view, FrameLayout.LayoutParams(-1, -1)) }
                o.view = box
                host.addView(box, FrameLayout.LayoutParams(w, h.coerceAtLeast((50 * activity.resources.displayMetrics.density).toInt())))
                try {
                    view.loadAd(bannerRequest(unit, size), object : AdLoadCallback<BannerAd> {
                        // Next-Gen load callbacks arrive off the main thread; removeOverlayNow touches views + the map.
                        override fun onAdLoaded(ad: BannerAd) { event("inlineLoaded", JSONObject().put("id", id)) }
                        override fun onAdFailedToLoad(adError: LoadAdError) = onMain { event("inlineFailed", JSONObject().put("id", id).put("message", adError.message)); removeOverlayNow(id) }
                    })
                } catch (e: Throwable) { removeOverlayNow(id) }
            } else {
                o.loading = true
                try {
                    val unit = pick(unitOverride, nativeUnit)
                    // Next-Gen: NativeAdLoader + a single native type; click events arrive on the ad's own event callback.
                    NativeAdLoader.load(NativeAdRequest.Builder(unit, listOf(NativeAd.NativeAdType.NATIVE)).build(), object : NativeAdLoaderCallback {
                        // Next-Gen fires these off the main thread; building/adding the view and touching the map must be on main.
                        override fun onNativeAdLoaded(nativeAd: NativeAd) = onMain {
                            val cur = overlays[id]
                            if (cur == null || destroyed) { nativeAd.destroy(); return@onMain }
                            cur.loading = false; cur.nativeAd = nativeAd
                            nativeAd.adEventCallback = object : NativeAdEventCallback {
                                override fun onAdClicked() = event("nativeClicked", JSONObject().put("id", id)).let { }
                            }
                            // The media view must be at least 120x120 dp (AdMob native validator). A spot too small for that
                            // (a half-width card) gets the one-row layout without media instead.
                            val v = nativeView(nativeAd, fitTemplate(template, w, h))
                            val box = ScrollPass(activity) { activity.webView }.apply { addView(v, FrameLayout.LayoutParams(-1, -1)) }
                            cur.view = box
                            host.addView(box, FrameLayout.LayoutParams(w, h))
                            event("nativeLoaded", JSONObject().put("id", id))
                        }
                        override fun onAdFailedToLoad(adError: LoadAdError) = onMain { event("nativeFailed", JSONObject().put("id", id).put("message", adError.message)); removeOverlayNow(id) }
                        override fun onAdLoadingCompleted() {}
                    })
                } catch (e: Throwable) { removeOverlayNow(id) }
            }
        }
        val v = o.view ?: return
        val lp = (v.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(w, h)
        lp.leftMargin = l; lp.topMargin = t; lp.width = w; if (kind == "native") lp.height = h
        v.layoutParams = lp
        // The part under the app's own fixed bars (header, bottom menu) is cut off, so the bars stay visible and usable.
        v.clipBounds = if (cutTop > 0 || cutBottom > 0) android.graphics.Rect(0, cutTop, w, (lp.height.takeIf { it > 0 } ?: h) - cutBottom) else null
        v.visibility = if (visible && w > 0 && h > 0) View.VISIBLE else View.INVISIBLE
    }

    private fun removeOverlayNow(id: String) {
        val o = overlays.remove(id) ?: return
        o.view?.let { (it.parent as? ViewGroup)?.removeView(it); ((it as? ScrollPass)?.ad as? AdView)?.let { a -> runCatching { a.destroy() } } }
        runCatching { o.nativeAd?.destroy() }
    }

    private fun clearOverlays() { overlays.keys.toList().forEach { removeOverlayNow(it) } }

    /**
     * A NativeAdView in the app's colours: "Ad" label and AdChoices always visible (policy), headline, body, icon,
     * call to action; medium/large templates add the media view. Templates: small (one row), medium (card), large.
     */
    /** [template] if the spot ([w] x [h] px) has room for its media view, else "small" (no media). */
    private fun fitTemplate(template: String, w: Int, h: Int): String {
        if (template == "small") return template
        val d = activity.resources.displayMetrics.density
        return if (w / d < MEDIA_MIN_W_DP || h / d < MEDIA_MIN_H_DP) "small" else template
    }

    private fun nativeView(ad: NativeAd, template: String): NativeAdView {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val bg = activity.pageBackground
        val light = (0.299 * android.graphics.Color.red(bg) + 0.587 * android.graphics.Color.green(bg) + 0.114 * android.graphics.Color.blue(bg)) > 160
        val fg = if (light) android.graphics.Color.parseColor("#111827") else android.graphics.Color.parseColor("#F3F4F6")
        val accent = activity.config.progressColor
        val root = NativeAdView(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply { setColor(bg); cornerRadius = dp(12).toFloat(); setStroke(dp(1), android.graphics.Color.argb(40, 128, 128, 128)) }
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val badge = TextView(activity).apply {
            text = "Ad"; textSize = 11f; setTextColor(android.graphics.Color.WHITE); setPadding(dp(6), dp(1), dp(6), dp(1))
            background = android.graphics.drawable.GradientDrawable().apply { setColor(android.graphics.Color.parseColor("#F59E0B")); cornerRadius = dp(4).toFloat() }
        }
        val icon = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val headline = TextView(activity).apply { textSize = 15f; setTextColor(fg); typeface = android.graphics.Typeface.DEFAULT_BOLD; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val body = TextView(activity).apply { textSize = 13f; setTextColor(fg); alpha = 0.8f; maxLines = if (template == "small") 1 else 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        val cta = Button(activity).apply {
            textSize = 13f; setTextColor(android.graphics.Color.WHITE); isAllCaps = false
            background = android.graphics.drawable.GradientDrawable().apply { setColor(accent); cornerRadius = dp(20).toFloat() }
            setPadding(dp(14), 0, dp(14), 0); minHeight = dp(36); minimumHeight = dp(36)
        }
        val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(headline); texts.addView(body)
        top.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) })
        top.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        if (template == "small") top.addView(cta, LinearLayout.LayoutParams(-2, dp(36)).apply { leftMargin = dp(8) })
        val head = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // Next-Gen renders the AdChoices overlay itself (top-right by default) once the ad is registered.
        head.addView(badge); head.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        card.addView(head); card.addView(top, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        // The MediaView is created either way but only laid out for the card templates; registerNativeAd takes it below.
        val media = MediaView(activity).apply { imageScaleType = ImageView.ScaleType.CENTER_CROP }
        if (template != "small") {
            card.addView(media, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
            card.addView(cta, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(8) })
        }
        root.addView(card, ViewGroup.LayoutParams(-1, -1))
        root.headlineView = headline; root.bodyView = body; root.iconView = icon; root.callToActionView = cta
        headline.text = ad.headline
        body.text = ad.body ?: ""; body.visibility = if (ad.body.isNullOrBlank()) View.GONE else View.VISIBLE
        cta.text = ad.callToAction ?: "Open"
        ad.icon?.drawable?.let { icon.setImageDrawable(it) } ?: run { icon.visibility = View.GONE }
        // Next-Gen: register the ad and hand the MediaView here (replaces setNativeAd + the mediaView property).
        root.registerNativeAd(ad, media)
        return root
    }

    /** A new document is loading: overlays of the old page go away. */
    fun onPageStarted() = ui { clearOverlays() }

    // ------------------------------------------------------------- lifecycle

    /** Called when a "Remove ads" product is owned: banners and interstitials stop at once and for good. */
    fun goAdFree() {
        if (adFree) return
        adFree = true
        periodicArmed = false
        timer.removeCallbacks(periodic)
        banner?.let { (it.parent as? FrameLayout)?.removeView(it); runCatching { it.destroy() } }
        banner = null; bannerLoaded = false; interstitial = null
        topSlot?.visibility = View.GONE; bottomSlot?.visibility = View.GONE
        if (enabled) event("adFree")
    }

    /**
     * The ad-free product is no longer owned (a subscription ended, a refund): ads come back. The saved owned
     * list made this launch start ad-free; Play's fresh answer said otherwise (owner's phone 2026-11-11: locks
     * came back after Pro ended but ads stayed off and native slots were left empty).
     */
    fun adsBack() = ui {
        if (!adFree) return@ui
        adFree = false
        if (!enabled) return@ui
        if (!started.get()) { val t = topSlot; val b = bottomSlot; if (t != null && b != null) attach(t, b); return@ui }
        if (!sdkReady) return@ui // still starting: onInitialized loads the ads, adFree is already off
        if (cfg.optBoolean("bannerEnabled") && cfg.optBoolean("bannerAuto", true)) loadBannerNow(null, cfg.optString("bannerPosition", "bottom"), true)
        if (cfg.optBoolean("interstitialEnabled") && cfg.optBoolean("interstitialAuto", true)) loadInterstitialNow(null)
        val every = cfg.optInt("interstitialEverySec", 0)
        if (cfg.optBoolean("interstitialEnabled") && every >= 30 && !periodicArmed) {
            periodicArmed = true
            if (foreground) timer.postDelayed(periodic, every * 1000L)
        }
        event("adsBack")
    }


    fun onPageLoaded() {
        if (!enabled || !sdkReady || destroyed) return
        val every = cfg.optInt("interstitialEveryPages", 0)
        if (cfg.optBoolean("interstitialEnabled") && every > 0 && ++pageLoads % every == 0) showInterstitialNow(auto = true)
    }

    // Next-Gen AdView has no pause()/resume() (only destroy()); it ties its own refresh to the view's window lifecycle,
    // so the periodic-interstitial timer is the only thing this manager pauses in the background.
    fun pause() {
        foreground = false
        timer.removeCallbacks(periodic)
    }

    fun resume() {
        foreground = true
        if (periodicArmed && !destroyed) {
            timer.removeCallbacks(periodic)
            timer.postDelayed(periodic, cfg.optInt("interstitialEverySec", 0) * 1000L)
        }
    }

    fun destroy() {
        destroyed = true
        periodicArmed = false
        timer.removeCallbacksAndMessages(null)
        banner?.let { (it.parent as? FrameLayout)?.removeView(it); runCatching { it.destroy() } }
        banner = null; interstitial = null; rewarded = null; rewardedInterstitial = null; appOpen = null
        clearOverlays()
        topSlot = null; bottomSlot = null
    }

    /**
     * Every ad network in this app: the mediation adapters bundled in the APK ("installed") and the
     * ones the AdMob account has set up for this app ("configured", with their start-up result).
     * Which network serves an ad is decided by the account's mediation groups, not by the app.
     */
    private fun adapters(): JSONObject = JSONObject().apply {
        val status = try { MobileAds.getInitializationStatus()?.adapterStatusMap } catch (_: Throwable) { null } ?: emptyMap()
        fun entry(name: String) = optJSONObject(name) ?: JSONObject().also { put(name, it) }
        for ((name, cls) in KNOWN_ADAPTERS) {
            val installed = try { Class.forName(cls); true } catch (_: Throwable) { false }
            if (installed) entry(name).put("installed", true).put("configured", false)
        }
        status.forEach { (cls, st) ->
            val name = KNOWN_ADAPTERS.firstOrNull { it.second == cls }?.first ?: cls.substringAfterLast('.').removeSuffix("MediationAdapter")
            entry(name).put("configured", true)
                .put("installed", optJSONObject(name)?.optBoolean("installed") == true || cls == "com.google.android.gms.ads.MobileAds")
                .put("ready", st.initializationState == AdapterStatus.InitializationState.COMPLETE)
                .put("description", st.description ?: "")
                .put("latencyMs", st.latency)
        }
    }

    // ------------------------------------------------------------- JS bridge

    private fun ui(b: () -> Unit) = activity.runOnUiThread { if (!destroyed && !activity.isFinishing) b() }

    /**
     * Hop an off-main Next-Gen SDK callback onto the main thread. Unlike [ui] this has no finishing/destroyed guard:
     * full-screen dismiss/fail callbacks must still reset `showing` and the cached ad even as the app goes away, and
     * each body checks `destroyed` itself before reloading. Runs inline when already on main.
     */
    private fun onMain(b: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) b() else timer.post(b)
    }

    /** JS calls before the SDK is initialized (consent pending or denied) get an error event, like openAdInspector. */
    private fun ready(failEvent: String): Boolean {
        if (sdkReady) return true
        event(failEvent, JSONObject().put("message", "Ads are not initialized yet"))
        return false
    }

    @JavascriptInterface fun loadBanner(unit: String?, position: String?) = ui {
        if (ready("bannerFailed")) loadBannerNow(unit, position ?: cfg.optString("bannerPosition", "bottom"), true)
    }
    @JavascriptInterface fun showBanner(position: String?) = ui {
        if (!ready("bannerFailed")) return@ui
        val wanted = position ?: cfg.optString("bannerPosition", "bottom")
        val current = banner?.parent
        if (banner == null || (wanted == "top") != (current == topSlot)) loadBannerNow(null, wanted, true)
        else (current as? FrameLayout)?.visibility = View.VISIBLE
    }
    @JavascriptInterface fun hideBanner() = ui { topSlot?.visibility = View.GONE; bottomSlot?.visibility = View.GONE }
    @JavascriptInterface fun isBannerLoaded() = bannerLoaded
    @JavascriptInterface fun loadInterstitial(unit: String?) = ui { if (ready("interstitialFailed")) loadInterstitialNow(unit) }
    @JavascriptInterface fun showInterstitial() = ui { if (ready("interstitialShowFailed")) showInterstitialNow(auto = false) }
    @JavascriptInterface fun isInterstitialLoaded() = interstitial != null
    @JavascriptInterface fun loadRewarded(unit: String?) = ui { if (ready("rewardedFailed")) loadRewardedNow(unit) }
    @JavascriptInterface fun showRewarded(id: String) = ui { if (sdkReady) showRewardedNow(id) else rewardError(id, "not_initialized") }
    @JavascriptInterface fun isRewardedLoaded() = rewarded != null
    @JavascriptInterface fun loadBannerCollapsible(unit: String?, position: String?) = ui { if (ready("bannerFailed")) loadBannerNow(unit, position ?: cfg.optString("bannerPosition", "bottom"), true, collapsible = true) }
    @JavascriptInterface fun loadRewardedInterstitial(unit: String?) = ui { if (ready("rewardedInterstitialFailed")) loadRewardedInterstitialNow(unit) }
    @JavascriptInterface fun showRewardedInterstitial(id: String) = ui { if (sdkReady) showRewardedInterstitialNow(id) else rewardError(id, "not_initialized") }
    @JavascriptInterface fun isRewardedInterstitialLoaded() = rewardedInterstitial != null
    @JavascriptInterface fun loadAppOpen(unit: String?) = ui { if (ready("appOpenFailed")) loadAppOpenNow(unit) }
    @JavascriptInterface fun showAppOpen() = ui { if (ready("appOpenShowFailed")) showAppOpenNow() }
    @JavascriptInterface fun isAppOpenLoaded() = appOpen != null
    /** rectJson: {l,t,w,h,ct,cb,visible,template,unit}, device pixels relative to the WebView (ct / cb: cut off top / bottom). kind: "native" | "inline". */
    @JavascriptInterface fun overlay(id: String, kind: String, rectJson: String) = ui {
        if (!activity.bridgeAllowed() || !sdkReady || id.length > 40) return@ui
        val o = runCatching { JSONObject(rectJson) }.getOrNull() ?: return@ui
        overlayNow(id, if (kind == "inline") "inline" else "native", o.optString("unit").takeIf { it.isNotBlank() }, o.optString("template", "medium"),
            o.optInt("l"), o.optInt("t"), o.optInt("w").coerceIn(0, 4096), o.optInt("h").coerceIn(0, 4096), o.optBoolean("visible", true),
            o.optInt("ct").coerceIn(0, 4096), o.optInt("cb").coerceIn(0, 4096))
    }
    @JavascriptInterface fun removeOverlay(id: String) = ui { removeOverlayNow(id) }
    @JavascriptInterface fun privacyOptionsRequired(): Boolean = ::consent.isInitialized &&
        consent.privacyOptionsRequirementStatus == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED
    @JavascriptInterface fun showPrivacyOptions() = ui { UserMessagingPlatform.showPrivacyOptionsForm(activity) { } }
    @JavascriptInterface fun adapterStatus(): String = adapters().toString()
    /** Google's Ad Inspector (works on test devices; emulators always are). */
    @JavascriptInterface fun openAdInspector() = ui {
        if (!sdkReady) { event("inspectorFailed", JSONObject().put("message", "Ads are not initialized yet")); return@ui }
        try {
            MobileAds.openAdInspector { err ->
                if (err == null) event("inspectorClosed") else event("inspectorFailed", JSONObject().put("message", err.message ?: ""))
            }
        } catch (e: Throwable) { event("inspectorFailed", JSONObject().put("message", e.message ?: "")) }
    }

    companion object {
        /** Room the medium card needs: 120 dp of media plus the header, title row and button around it. */
        private const val MEDIA_MIN_W_DP = 150f
        private const val MEDIA_MIN_H_DP = 260f
        /** Google's official adapters bundled by the "mediation" shell (name to adapter class). */
        private val KNOWN_ADAPTERS = listOf(
            "AppLovin" to "com.google.ads.mediation.applovin.AppLovinMediationAdapter",
            "Meta Audience Network" to "com.google.ads.mediation.facebook.FacebookMediationAdapter",
            "Unity Ads" to "com.google.ads.mediation.unity.UnityMediationAdapter",
            "ironSource" to "com.google.ads.mediation.ironsource.IronSourceMediationAdapter",
            "Liftoff (Vungle)" to "com.google.ads.mediation.vungle.VungleMediationAdapter",
            "InMobi" to "com.google.ads.mediation.inmobi.InMobiMediationAdapter",
            "Pangle" to "com.google.ads.mediation.pangle.PangleMediationAdapter",
            "Mintegral" to "com.google.ads.mediation.mintegral.MintegralMediationAdapter",
            "DT Exchange" to "com.google.ads.mediation.fyber.FyberMediationAdapter",
            "Chartboost" to "com.google.ads.mediation.chartboost.ChartboostMediationAdapter",
        )
        const val SHIM = """
(function(){
  var G = window.AndroidAppAds; if (!G || !window.FreeApp || window.FreeApp.ads) return;
  window.FreeApp.ads = {
    loadBanner: function(unit, pos){ G.loadBanner(unit || null, pos || null); },
    showBanner: function(pos){ G.showBanner(pos || null); },
    hideBanner: function(){ G.hideBanner(); },
    isBannerLoaded: function(){ return G.isBannerLoaded(); },
    loadInterstitial: function(unit){ G.loadInterstitial(unit || null); },
    showInterstitial: function(){ G.showInterstitial(); },
    isInterstitialLoaded: function(){ return G.isInterstitialLoaded(); },
    loadRewarded: function(unit){ G.loadRewarded(unit || null); },
    loadCollapsibleBanner: function(unit, pos){ G.loadBannerCollapsible(unit || null, pos || null); },
    loadRewardedInterstitial: function(unit){ G.loadRewardedInterstitial(unit || null); },
    isRewardedInterstitialLoaded: function(){ return G.isRewardedInterstitialLoaded(); },
    showRewardedInterstitial: function(){ return new Promise(function(res, rej){
      var id = 'ri' + Math.random().toString(36).slice(2);
      function h(e){ if (e.detail && e.detail.id === id) { window.removeEventListener('fhta:reward', h); e.detail.ok ? res(e.detail) : rej(new Error(e.detail.error)); } }
      window.addEventListener('fhta:reward', h); G.showRewardedInterstitial(id);
    }); },
    loadAppOpen: function(unit){ G.loadAppOpen(unit || null); },
    showAppOpen: function(){ G.showAppOpen(); },
    isAppOpenLoaded: function(){ return G.isAppOpenLoaded(); },
    placeNative: function(id, rect){ G.overlay(String(id), 'native', JSON.stringify(rect || {})); },
    placeInlineBanner: function(id, rect){ G.overlay(String(id), 'inline', JSON.stringify(rect || {})); },
    removePlaced: function(id){ G.removeOverlay(String(id)); },
    trigger: function(name){ window.dispatchEvent(new CustomEvent('fhta:trigger', { detail: { name: String(name || '') } })); },
    isRewardedLoaded: function(){ return G.isRewardedLoaded(); },
    showRewarded: function(){ return new Promise(function(res, rej){
      var id = 'ad' + Math.random().toString(36).slice(2);
      function h(e){ if (e.detail && e.detail.id === id) { window.removeEventListener('fhta:reward', h); e.detail.ok ? res(e.detail) : rej(new Error(e.detail.error)); } }
      window.addEventListener('fhta:reward', h); G.showRewarded(id);
    }); },
    privacyOptionsRequired: function(){ return G.privacyOptionsRequired(); },
    showPrivacyOptions: function(){ G.showPrivacyOptions(); },
    adapterStatus: function(){ try { return JSON.parse(G.adapterStatus()); } catch (e) { return {}; } },
    openAdInspector: function(){ G.openAdInspector(); },
    on: function(cb){ var h = function(e){ cb(e.detail); }; window.addEventListener('fhta:ads', h); return function(){ window.removeEventListener('fhta:ads', h); }; }
  };
})();
"""
    }
}
