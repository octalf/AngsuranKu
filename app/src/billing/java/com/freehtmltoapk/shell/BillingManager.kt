package com.freehtmltoapk.shell

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.webkit.JavascriptInterface
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Google Play in-app products and subscriptions for the page (FreeApp.billing), sold under the developer's
 * own Play account. Lessons from AppMint's billing: calls made before Play connects wait for it instead of
 * answering "nothing", a refused purchase sheet is reported (it fires no callback), pending payments are
 * reported but never unlock, every purchase is acknowledged (also at the launch restore, or Google refunds it
 * after 3 days), and the owned list is kept on the phone so it answers instantly and offline.
 * Owning a "Remove ads" product turns the app's ads off.
 */
class BillingManager(private val activity: MainActivity, cfg: JSONObject) : PurchasesUpdatedListener {

    val enabled = cfg.optBoolean("enabled", false)
    private val removeAds = ids(cfg.optJSONArray("removeAds"))
    private val consumables = ids(cfg.optJSONArray("consumables"))
    private val licenseKey = cfg.optString("licenseKey").trim()
    private val prefs = activity.getSharedPreferences("fhta_billing", Context.MODE_PRIVATE)
    @Volatile private var destroyed = false
    @Volatile private var connecting = false
    /** Calls that arrived before the connection finished; run with true once connected, false if Play is unavailable. */
    private val waiting = mutableListOf<(Boolean) -> Unit>()
    /** The buy() call waiting for each product's purchase sheet: product ID to reply ID. */
    private val buying = mutableMapOf<String, String>()
    @Volatile private var lastBuy: String? = null
    /** The purchase sheet now open replaces another subscription (upgrade / downgrade). */
    @Volatile private var replacing = false
    /** Consumables found at a restore that the page has not received yet: purchase token to purchase. */
    private val undelivered = linkedMapOf<String, Purchase>()
    /** True once the page subscribed with FreeApp.billing.on(); waiting consumables go out from then on. */
    @Volatile private var listening = false

    private fun deliverWaiting() {
        val waiting = synchronized(undelivered) { undelivered.values.toList().also { undelivered.clear() } }
        for (p in waiting) { delivered(p, restored = true); consume(p.purchaseToken, null) }
    }

    /** Called once on the main thread when a "Remove ads" product is owned (now or from an earlier launch). */
    var onAdFree: (() -> Unit)? = null
    /** Called on the main thread when the last "Remove ads" product stops being owned (subscription ended, refund). */
    var onAdsBack: (() -> Unit)? = null

    private val client: BillingClient? = if (!enabled) null else try {
        BillingClient.newBuilder(activity).setListener(this)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .build()
    } catch (e: Throwable) { null }

    val jsInterface: Any? get() = if (enabled) this else null

    fun start() {
        if (!enabled) return
        if (adFree()) onAdFree?.invoke()
        connect { ok -> if (ok) restore(null) else event("unavailable") }
    }

    /** A new document is loading: waiting consumables are held until that page listens again. */
    fun onPageStarted() { listening = false }

    fun adFree(): Boolean = removeAds.isNotEmpty() && owned().any { it in removeAds }

    fun destroy() {
        destroyed = true
        synchronized(waiting) { waiting.clear() }
        runCatching { client?.endConnection() }
    }

    // ------------------------------------------------------------- connection

    private fun connect(then: (Boolean) -> Unit) {
        val c = client ?: return then(false)
        if (c.isReady) return then(true)
        synchronized(waiting) { waiting.add(then) }
        if (connecting) return
        connecting = true
        try {
            c.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(r: BillingResult) { connecting = false; flush(r.responseCode == BillingResponseCode.OK) }
                // enableAutoServiceReconnection reconnects on the next call; nothing to do here.
                override fun onBillingServiceDisconnected() { connecting = false }
            })
        } catch (e: Throwable) { connecting = false; flush(false) }
    }

    private fun flush(ok: Boolean) {
        val queued = synchronized(waiting) { waiting.toList().also { waiting.clear() } }
        if (!destroyed) queued.forEach { runCatching { it(ok) } }
    }

    // ----------------------------------------------------------------- owned

    fun owned(): Set<String> = prefs.getStringSet("owned", emptySet())?.toSet() ?: emptySet()

    private fun saveOwned(now: Set<String>) {
        val before = owned()
        if (now == before) return
        prefs.edit().putStringSet("owned", now).apply()
        event("owned", JSONObject().put("owned", JSONArray(now.sorted())))
        if (removeAds.isNotEmpty() && now.any { it in removeAds } && before.none { it in removeAds }) activity.runOnUiThread { onAdFree?.invoke() }
        if (removeAds.isNotEmpty() && before.any { it in removeAds } && now.none { it in removeAds }) activity.runOnUiThread { onAdsBack?.invoke() }
    }

    /**
     * Asks Play for everything the user owns (one-time products, then subscriptions) and saves the result.
     * A failed query keeps the saved list: a paying user never loses access because Play was briefly unreachable.
     */
    private fun restore(reply: ((List<Purchase>?) -> Unit)?) {
        val c = client ?: return reply?.invoke(null) ?: Unit
        query(c, ProductType.INAPP) { inapp ->
            query(c, ProductType.SUBS) { subs ->
                if (inapp == null || subs == null) { reply?.invoke(null); return@query }
                val valid = (inapp + subs).filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && !it.isSuspended && verified(it) }
                for (p in valid) {
                    // A consumable bought while the app was closed (or killed mid-purchase): it waits until the page
                    // listens (FreeApp.billing.on), then is handed over and used up. Consuming it earlier could lose the coins.
                    if (p.products.any { it in consumables }) synchronized(undelivered) { undelivered[p.purchaseToken] = p }
                    else if (!p.isAcknowledged) acknowledge(p)
                }
                if (listening) deliverWaiting()
                saveOwned(valid.filter { p -> p.products.none { it in consumables } }.flatMap { it.products }.toSet())
                reply?.invoke(valid)
            }
        }
    }

    private fun query(c: BillingClient, type: String, done: (List<Purchase>?) -> Unit) = try {
        c.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build()) { r, list ->
            done(if (r.responseCode == BillingResponseCode.OK) list else null)
        }
    } catch (e: Throwable) { done(null) }

    // -------------------------------------------------------------- products

    /** Play's details for [ids]; IDs Play does not know are left out (not created yet, or not active). */
    private fun details(ids: List<String>, done: (List<ProductDetails>?) -> Unit) {
        val c = client ?: return done(null)
        if (ids.isEmpty()) return done(emptyList())
        fun ask(type: String, wanted: List<String>, next: (List<ProductDetails>?) -> Unit) = try {
            c.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(wanted.map {
                QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build()
            }).build()) { r, res -> next(if (r.responseCode == BillingResponseCode.OK) res.productDetailsList else null) }
        } catch (e: Throwable) { next(null) }
        ask(ProductType.INAPP, ids) { inapp ->
            val rest = ids - (inapp ?: emptyList()).map { it.productId }.toSet()
            if (rest.isEmpty()) return@ask done(inapp)
            ask(ProductType.SUBS, rest) { subs -> done(if (inapp == null && subs == null) null else (inapp ?: emptyList()) + (subs ?: emptyList())) }
        }
    }

    private fun productJson(d: ProductDetails): JSONObject {
        val o = JSONObject().put("id", d.productId).put("title", d.name).put("description", d.description)
            .put("owned", d.productId in owned()).put("consumable", d.productId in consumables)
        val one = d.oneTimePurchaseOfferDetails
        if (one != null) {
            o.put("type", "inapp").put("price", one.formattedPrice).put("priceMicros", one.priceAmountMicros).put("currency", one.priceCurrencyCode)
        } else {
            val offers = JSONArray()
            d.subscriptionOfferDetails?.forEach { s ->
                val phases = s.pricingPhases.pricingPhaseList
                offers.put(JSONObject().put("basePlan", s.basePlanId).put("offer", s.offerId ?: JSONObject.NULL).put("tags", JSONArray(s.offerTags))
                    .put("phases", JSONArray(phases.map { ph ->
                        JSONObject().put("price", ph.formattedPrice).put("priceMicros", ph.priceAmountMicros).put("currency", ph.priceCurrencyCode)
                            .put("period", ph.billingPeriod).put("cycles", ph.billingCycleCount)
                    })))
            }
            // The regular price is the last phase of the base plan (earlier phases are free trials and intro prices).
            val base = d.subscriptionOfferDetails?.firstOrNull { it.offerId == null } ?: d.subscriptionOfferDetails?.firstOrNull()
            val last = base?.pricingPhases?.pricingPhaseList?.lastOrNull()
            o.put("type", "subs").put("offers", offers)
            if (last != null) o.put("price", last.formattedPrice).put("priceMicros", last.priceAmountMicros).put("currency", last.priceCurrencyCode).put("period", last.billingPeriod)
        }
        return o
    }

    // --------------------------------------------------------------- buying

    /**
     * [replace] = the subscription product the user owns now (upgrade / downgrade between products): its purchase
     * token is looked up and handed to Play with a replacement mode. Without an owned [replace] it is a normal purchase.
     */
    private fun launch(id: String, productId: String, offer: String?, replace: String? = null, mode: String = "auto") {
        val c = client
        if (replace == null || c == null) return launchWith(id, productId, offer, null, mode)
        query(c, ProductType.SUBS) { list ->
            val old = list.orEmpty().firstOrNull { it.purchaseState == Purchase.PurchaseState.PURCHASED && replace in it.products && productId !in it.products }
            launchWith(id, productId, offer, old?.purchaseToken, mode)
        }
    }

    private fun launchWith(id: String, productId: String, offer: String?, oldToken: String?, mode: String) {
        details(listOf(productId)) { list ->
            val d = list?.firstOrNull() ?: return@details fail(id, productId, if (list == null) "unavailable" else "not_found")
            val token = if (d.oneTimePurchaseOfferDetails != null) null else {
                val subs = d.subscriptionOfferDetails.orEmpty()
                (subs.firstOrNull { offer != null && (it.offerId == offer || it.basePlanId == offer) } ?: subs.firstOrNull { it.offerId == null } ?: subs.firstOrNull())?.offerToken
                    ?: return@details fail(id, productId, "not_found")
            }
            val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(
                BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d).apply { if (token != null) setOfferToken(token) }.build()
            )).apply {
                // Switching between subscription products: Play replaces the old one instead of selling a second.
                if (oldToken != null && token != null) setSubscriptionUpdateParams(BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                    .setOldPurchaseToken(oldToken).setSubscriptionReplacementMode(replacementMode(mode)).build())
            }.build()
            replacing = oldToken != null && token != null
            activity.runOnUiThread {
                if (destroyed || activity.isFinishing) return@runOnUiThread fail(id, productId, "unavailable")
                synchronized(buying) { buying[productId] = id }
                lastBuy = productId
                // A sheet that cannot open fires no purchase callback: report it here or the page waits forever.
                val r = try { client?.launchBillingFlow(activity, params) } catch (e: Throwable) { null }
                if (r == null || r.responseCode != BillingResponseCode.OK) {
                    synchronized(buying) { buying.remove(productId) }
                    if (r?.responseCode == BillingResponseCode.ITEM_ALREADY_OWNED) alreadyOwned(id, productId) else fail(id, productId, reason(r?.responseCode), r?.debugMessage)
                }
            }
        }
    }

    override fun onPurchasesUpdated(r: BillingResult, purchases: List<Purchase>?) {
        val code = r.responseCode
        if (code == BillingResponseCode.OK && purchases != null) {
            for (p in purchases) {
                val waitingId = synchronized(buying) { p.products.firstNotNullOfOrNull { buying.remove(it) } }
                when {
                    // Cash, bank transfer and some wallets confirm later: tell the page, unlock nothing until it is paid.
                    p.purchaseState == Purchase.PurchaseState.PENDING -> {
                        event("pending", JSONObject().put("products", JSONArray(p.products)))
                        if (waitingId != null) reply(waitingId, false, JSONObject().put("error", "pending").put("products", JSONArray(p.products)))
                    }
                    p.purchaseState != Purchase.PurchaseState.PURCHASED -> if (waitingId != null) reply(waitingId, false, JSONObject().put("error", "error"))
                    !verified(p) -> if (waitingId != null) reply(waitingId, false, JSONObject().put("error", "verification_failed"))
                    else -> {
                        val json = delivered(p, restored = false)
                        if (p.products.any { it in consumables }) consume(p.purchaseToken, null) else { acknowledge(p); saveOwned(owned() + p.products) }
                        // After a plan switch the old product is gone (or goes at renewal): ask Play for the real list.
                        if (replacing) { replacing = false; restore(null) }
                        if (waitingId != null) reply(waitingId, true, json)
                    }
                }
            }
            return
        }
        val product = lastBuy
        val waitingId = product?.let { synchronized(buying) { buying.remove(it) } }
        if (code == BillingResponseCode.ITEM_ALREADY_OWNED && product != null && waitingId != null) return alreadyOwned(waitingId, product)
        if (waitingId != null) fail(waitingId, product, reason(code), r.debugMessage)
    }

    /** Fires the page's "purchase" event: the one place paid content should be unlocked. */
    private fun delivered(p: Purchase, restored: Boolean): JSONObject {
        val json = purchaseJson(p).put("restored", restored)
        event("purchase", JSONObject(json.toString()))
        return json
    }

    private fun alreadyOwned(id: String, productId: String) = restore { list ->
        val p = list?.firstOrNull { productId in it.products }
        // An unconsumed consumable blocks buying it again: hand it over and use it up now.
        if (p != null && productId in consumables) {
            synchronized(undelivered) { undelivered.remove(p.purchaseToken) }
            reply(id, true, delivered(p, restored = true)); consume(p.purchaseToken, null)
        } else if (p != null) reply(id, true, purchaseJson(p).put("alreadyOwned", true))
        else reply(id, false, JSONObject().put("error", "already_owned").put("product", productId))
    }

    private fun fail(id: String, productId: String?, reason: String, message: String? = null) {
        val o = JSONObject().put("error", reason).put("product", productId ?: "")
        if (!message.isNullOrBlank()) o.put("message", message)
        event("failed", JSONObject(o.toString()))
        reply(id, false, o)
    }

    private fun purchaseJson(p: Purchase) = JSONObject()
        .put("id", p.products.firstOrNull() ?: "").put("products", JSONArray(p.products))
        .put("token", p.purchaseToken).put("orderId", p.orderId ?: "").put("time", p.purchaseTime)
        .put("quantity", p.quantity).put("autoRenewing", p.isAutoRenewing)
        .put("consumable", p.products.any { it in consumables })
        .put("state", when (p.purchaseState) { Purchase.PurchaseState.PURCHASED -> "purchased"; Purchase.PurchaseState.PENDING -> "pending"; else -> "unknown" })

    private fun acknowledge(p: Purchase) {
        if (p.isAcknowledged) return
        runCatching { client?.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) { } }
    }

    private fun consume(token: String, done: ((Boolean) -> Unit)?) {
        val c = client ?: return done?.invoke(false) ?: Unit
        try { c.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(token).build()) { r, _ -> done?.invoke(r.responseCode == BillingResponseCode.OK) } }
        catch (e: Throwable) { done?.invoke(false) }
    }

    /** With the app's licence key from Play Console, purchases whose signature does not match are refused. */
    private fun verified(p: Purchase): Boolean = verify(licenseKey, p.originalJson, p.signature)

    // ---------------------------------------------------------------- JS side

    private fun event(name: String, extra: JSONObject = JSONObject()) = activity.dispatchEvent("fhta:billing", extra.put("event", name))
    private fun reply(id: String, ok: Boolean, data: JSONObject) = activity.dispatchEvent("fhta:billingReply", data.put("id", id).put("ok", ok))

    /** Every call waits for the connection; a page that is not the app's own gets "not_allowed". */
    private fun call(id: String, block: () -> Unit) {
        if (!activity.bridgeAllowed()) return reply(id, false, JSONObject().put("error", "not_allowed"))
        connect { ok -> if (!ok) reply(id, false, JSONObject().put("error", "unavailable")) else try { block() } catch (e: Throwable) {
            reply(id, false, JSONObject().put("error", "error").put("message", e.message ?: ""))
        } }
    }

    @JavascriptInterface fun products(id: String, idsJson: String) = call(id) {
        val wanted = ids(runCatching { JSONArray(idsJson) }.getOrNull()).toList().take(100)
        details(wanted) { list ->
            if (list == null) reply(id, false, JSONObject().put("error", "unavailable"))
            else reply(id, true, JSONObject().put("products", JSONArray(list.map { productJson(it) })).put("missing", JSONArray(wanted - list.map { it.productId }.toSet())))
        }
    }

    @JavascriptInterface fun buy(id: String, productId: String, offer: String?) = call(id) {
        val pid = productId.trim()
        if (!PRODUCT_ID.matches(pid)) return@call reply(id, false, JSONObject().put("error", "not_found").put("product", pid))
        if (synchronized(buying) { buying.isNotEmpty() }) return@call reply(id, false, JSONObject().put("error", "busy").put("product", pid))
        launch(id, pid, offer?.takeIf { it.isNotBlank() })
    }

    /** buy() that replaces the owned subscription [oldProductId]; [mode]: upgrade | downgrade | auto, see [replacementMode]. */
    @JavascriptInterface fun buyReplace(id: String, productId: String, offer: String?, oldProductId: String, mode: String?) = call(id) {
        val pid = productId.trim(); val old = oldProductId.trim()
        if (!PRODUCT_ID.matches(pid) || !PRODUCT_ID.matches(old)) return@call reply(id, false, JSONObject().put("error", "not_found").put("product", pid))
        if (synchronized(buying) { buying.isNotEmpty() }) return@call reply(id, false, JSONObject().put("error", "busy").put("product", pid))
        launch(id, pid, offer?.takeIf { it.isNotBlank() }, old.takeIf { it != pid }, mode ?: "auto")
    }

    @JavascriptInterface fun restorePurchases(id: String) = call(id) {
        restore { list ->
            if (list == null) reply(id, false, JSONObject().put("error", "unavailable"))
            else reply(id, true, JSONObject().put("purchases", JSONArray(list.map { purchaseJson(it) })).put("owned", JSONArray(owned().sorted())))
        }
    }

    @JavascriptInterface fun consumePurchase(id: String, productOrToken: String) = call(id) {
        restoreTokens { tokens ->
            val token = tokens[productOrToken] ?: productOrToken.takeIf { t -> tokens.containsValue(t) }
                ?: return@restoreTokens reply(id, false, JSONObject().put("error", "not_owned"))
            consume(token) { ok ->
                if (ok) saveOwned(owned() - tokens.filterValues { it == token }.keys)
                reply(id, ok, if (ok) JSONObject() else JSONObject().put("error", "error"))
            }
        }
    }

    /** Unconsumed one-time purchases right now: product ID to purchase token. */
    private fun restoreTokens(done: (Map<String, String>) -> Unit) {
        val c = client ?: return done(emptyMap())
        query(c, ProductType.INAPP) { list ->
            done(list.orEmpty().filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }.flatMap { p -> p.products.map { it to p.purchaseToken } }.toMap())
        }
    }

    @JavascriptInterface fun ownedJson(): String = if (activity.bridgeAllowed()) JSONArray(owned().sorted()).toString() else "[]"
    @JavascriptInterface fun isOwned(productId: String): Boolean = activity.bridgeAllowed() && productId in owned()
    @JavascriptInterface fun isAdFree(): Boolean = activity.bridgeAllowed() && adFree()

    /** The page subscribed to purchase events: consumables bought while the app was closed go out now. */
    @JavascriptInterface fun listen() { if (activity.bridgeAllowed()) { listening = true; deliverWaiting() } }

    /** Google Play's subscription screen, where users cancel or change a plan (Play policy asks apps to link to it). */
    @JavascriptInterface fun manageSubscriptions(productId: String?) = activity.runOnUiThread {
        if (!activity.bridgeAllowed()) return@runOnUiThread
        val u = Uri.parse("https://play.google.com/store/account/subscriptions").buildUpon()
        if (!productId.isNullOrBlank()) u.appendQueryParameter("sku", productId).appendQueryParameter("package", activity.packageName)
        activity.openExternal(u.build().toString())
    }

    companion object {
        /** Play product IDs: lowercase letters, digits, underscores and periods, starting with a letter or digit. */
        val PRODUCT_ID = Regex("^[a-z0-9][a-z0-9._]{0,138}$")

        fun ids(a: JSONArray?): Set<String> =
            if (a == null) emptySet() else (0 until a.length()).map { a.optString(it).trim() }.filter { PRODUCT_ID.matches(it) }.toSet()

        /**
         * How Play swaps one subscription for another. upgrade: the new plan starts now and the user pays the
         * price difference for the rest of the period (CHARGE_PRORATED_PRICE). downgrade: the current plan runs to
         * its renewal date, then the cheaper one starts (DEFERRED). auto / unknown direction: the new plan starts
         * now and the unused time is credited (WITH_TIME_PRORATION), which is valid in both directions.
         */
        fun replacementMode(mode: String): Int = when (mode) {
            "upgrade" -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_PRORATED_PRICE
            "downgrade" -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED
            else -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION
        }

        fun reason(code: Int?): String = when (code) {
            BillingResponseCode.USER_CANCELED -> "cancelled"
            BillingResponseCode.ITEM_UNAVAILABLE -> "not_found"
            BillingResponseCode.ITEM_ALREADY_OWNED -> "already_owned"
            BillingResponseCode.ITEM_NOT_OWNED -> "not_owned"
            BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.SERVICE_UNAVAILABLE, BillingResponseCode.SERVICE_DISCONNECTED -> "unavailable"
            BillingResponseCode.NETWORK_ERROR -> "network"
            // Usually an app not installed from Google Play, or a version Play has not seen (upload it to a testing track).
            BillingResponseCode.DEVELOPER_ERROR -> "developer_error"
            else -> "error"
        }

        /** True without a key (Google Play is trusted), else the purchase must carry a valid SHA1withRSA signature. */
        fun verify(base64Key: String, signedData: String, signature: String): Boolean {
            if (base64Key.isBlank()) return true
            return try {
                val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(base64Key, Base64.DEFAULT)))
                Signature.getInstance("SHA1withRSA").run {
                    initVerify(key); update(signedData.toByteArray(Charsets.UTF_8)); verify(Base64.decode(signature, Base64.DEFAULT))
                }
            } catch (e: Exception) { false }
        }

        const val SHIM = """
(function(){
  var B = window.AndroidAppBilling; if (!B || !window.FreeApp || window.FreeApp.billing) return;
  var n = 0;
  function call(fn){ return new Promise(function(res, rej){
    var id = 'b' + (++n) + Math.random().toString(36).slice(2, 7);
    function h(e){ var d = e.detail; if (!d || d.id !== id) return; window.removeEventListener('fhta:billingReply', h);
      if (d.ok) res(d); else { var err = new Error(d.message || d.error); err.code = d.error; err.product = d.product; rej(err); } }
    window.addEventListener('fhta:billingReply', h); fn(id);
  }); }
  function owned(){ try { return JSON.parse(B.ownedJson()); } catch (e) { return []; } }
  window.FreeApp.billing = {
    available: true,
    products: function(ids){ return call(function(id){ B.products(id, JSON.stringify([].concat(ids || []))); }).then(function(d){ var l = d.products; l.missing = d.missing || []; return l; }); },
    buy: function(productId, opts){ return call(function(id){ if (opts && opts.replace && B.buyReplace) B.buyReplace(id, String(productId), opts.offer || null, String(opts.replace), String(opts.mode || 'auto')); else B.buy(id, String(productId), (opts && opts.offer) || null); }); },
    restore: function(){ return call(function(id){ B.restorePurchases(id); }); },
    consume: function(productOrToken){ return call(function(id){ B.consumePurchase(id, String(productOrToken)); }); },
    owned: owned,
    isOwned: function(productId){ return B.isOwned(String(productId)); },
    isAdFree: function(){ return B.isAdFree(); },
    manageSubscriptions: function(productId){ B.manageSubscriptions(productId || null); },
    on: function(cb){ var h = function(e){ cb(e.detail); }; window.addEventListener('fhta:billing', h); B.listen(); return function(){ window.removeEventListener('fhta:billing', h); }; }
  };
})();
"""
    }
}
