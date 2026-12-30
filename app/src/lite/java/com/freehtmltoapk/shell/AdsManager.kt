package com.freehtmltoapk.shell

import android.widget.FrameLayout
import org.json.JSONObject

/** The lite shell has no ads SDK; every call is a no-op so apps stay tiny. */
@Suppress("UNUSED_PARAMETER")
class AdsManager(activity: MainActivity, cfg: JSONObject) {
    val jsInterface: Any? get() = null
    fun attach(top: FrameLayout, bottom: FrameLayout) = Unit
    fun onPageLoaded() = Unit
    fun onPageStarted() = Unit
    fun pause() = Unit
    fun resume() = Unit
    fun destroy() = Unit
    fun goAdFree() = Unit
    fun adsBack() = Unit

    companion object {
        const val SHIM = ""
    }
}
