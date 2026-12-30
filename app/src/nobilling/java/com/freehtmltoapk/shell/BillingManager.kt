package com.freehtmltoapk.shell

import org.json.JSONObject

/** Shells without Google Play Billing: every call is a no-op, so apps that sell nothing don't carry the library. */
@Suppress("UNUSED_PARAMETER")
class BillingManager(activity: MainActivity, cfg: JSONObject) {
    val jsInterface: Any? get() = null
    var onAdFree: (() -> Unit)? = null
    var onAdsBack: (() -> Unit)? = null
    fun start() = Unit
    fun onPageStarted() = Unit
    fun adFree(): Boolean = false
    fun destroy() = Unit

    companion object {
        const val SHIM = ""
    }
}
