package com.freehtmltoapk.shell

import android.content.Intent

/** Shells without push notifications: every call is a no-op, so apps without Notifications carry no push SDK. */
@Suppress("UNUSED_PARAMETER")
class PushManager(activity: MainActivity) {
    val jsInterface: Any? get() = null
    fun onPageStarted() = Unit
    fun onPageFinished() = Unit
    fun pendingClick(intent: Intent?): String? = null
    fun destroy() = Unit

    companion object {
        const val SHIM = ""
    }
}
