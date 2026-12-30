package com.freehtmltoapk.shell

import android.content.Context
import android.content.SharedPreferences
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * Exposed to pages as `window.AndroidAppCap`; the Capacitor emulation in [CapacitorShim] talks to it.
 * Same origin gate as FreeApp: only the app's own pages get anything but an UNAVAILABLE error.
 * Real Capacitor code is NOT included; this only answers the wire protocol (see docs/CAPACITOR.md).
 */
class CapacitorBridge(private val activity: MainActivity) {
    private var group = CapacitorProtocol.DEFAULT_GROUP
    private fun sp(): SharedPreferences = activity.getSharedPreferences(group, Context.MODE_PRIVATE)

    private val store = object : CapacitorProtocol.KeyValueStore {
        override fun get(key: String) = sp().getString(key, null)
        override fun set(key: String, value: String) { sp().edit().putString(key, value).apply() }
        override fun remove(key: String) { sp().edit().remove(key).apply() }
        override fun keys(): Collection<String> = sp().all.keys
        override fun clear() { sp().edit().clear().apply() }
    }

    /** JSON `PluginHeaders` for @capacitor/core. Harmless on any origin (names only). */
    @JavascriptInterface fun headers(): String = CapacitorProtocol.headersJson()

    /**
     * One plugin call (Capacitor's `{callbackId, pluginId, methodName, options}`). Returns the
     * `fromNative` JSON when Kotlin answers it, or "" when the page script serves it on FreeApp.
     */
    @JavascriptInterface
    fun dispatch(callJson: String): String {
        var id = "-1"; var plugin = ""; var method = ""
        return try {
            val call = JSONObject(callJson)
            id = call.optString("callbackId", "-1"); plugin = call.optString("pluginId"); method = call.optString("methodName")
            val route = CapacitorProtocol.routeOf(plugin, method) ?: return CapacitorProtocol.unimplemented(id, plugin, method)
            if (!activity.bridgeAllowed()) return CapacitorProtocol.error(id, plugin, method, "Native features are only available to the app's own pages", "UNAVAILABLE")
            if (route == CapacitorProtocol.Route.JS) return ""
            val o = call.optJSONObject("options") ?: JSONObject()
            if (method == "configure") {
                val g = o.optString("group", CapacitorProtocol.DEFAULT_GROUP)
                if (!CapacitorProtocol.validGroup(g)) return CapacitorProtocol.error(id, plugin, method, "Invalid group name")
                group = g
                return CapacitorProtocol.success(id, plugin, method)
            }
            val key = if (o.has("key") && !o.isNull("key")) o.optString("key") else null
            val value = if (o.has("value") && !o.isNull("value")) o.optString("value") else null
            CapacitorProtocol.success(id, plugin, method, CapacitorProtocol.preferences(store, method, key, value))
        } catch (e: IllegalArgumentException) {
            CapacitorProtocol.error(id, plugin, method, e.message ?: "Invalid call")
        } catch (e: Exception) {
            CapacitorProtocol.error(id, plugin, method, e.javaClass.simpleName + ": " + (e.message ?: ""), "UNAVAILABLE")
        }
    }
}
