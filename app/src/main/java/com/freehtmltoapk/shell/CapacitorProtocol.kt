package com.freehtmltoapk.shell

/**
 * Pure (no Android classes) half of the Capacitor emulation: which plugin methods exist and who
 * serves them, the JSON envelopes Capacitor's JS core expects back, and the Preferences logic.
 * [CapacitorBridge] adapts it to the WebView; [CapacitorShim.SCRIPT] is the page side.
 *
 * The table is the single source of truth: `PluginHeaders` (what @capacitor/core uses to decide a
 * plugin exists natively) is generated from it, and any call outside it is answered UNIMPLEMENTED.
 */
internal object CapacitorProtocol {
    enum class Route { NATIVE, JS }

    /** Methods Kotlin answers itself (synchronously). */
    val NATIVE: Map<String, List<String>> = mapOf(
        "Preferences" to listOf("configure", "get", "set", "remove", "keys", "clear"),
    )

    /** Methods the page script answers on top of window.FreeApp (every handler is `H['Plugin.method']`). */
    val JS: Map<String, List<String>> = mapOf(
        "Haptics" to listOf("impact", "notification", "vibrate", "selectionStart", "selectionChanged", "selectionEnd"),
        "Share" to listOf("share", "canShare"),
        "Clipboard" to listOf("write", "read"),
        "Toast" to listOf("show"),
        "Dialog" to listOf("alert", "confirm"),
        "ActionSheet" to listOf("showActions"),
        "Camera" to listOf("getPhoto", "pickImages", "checkPermissions", "requestPermissions"),
        "Geolocation" to listOf("getCurrentPosition", "watchPosition", "clearWatch", "checkPermissions", "requestPermissions"),
        "LocalNotifications" to listOf("schedule", "cancel", "getPending", "areEnabled", "checkPermissions", "requestPermissions"),
        "Device" to listOf("getInfo", "getId", "getBatteryInfo", "getLanguageCode", "getLanguageTag"),
        "App" to listOf("getInfo", "getState", "getLaunchUrl", "exitApp", "minimizeApp", "openUrl", "canOpenUrl"),
        "AppLauncher" to listOf("canOpenUrl", "openUrl"),
        "Browser" to listOf("open", "close"),
        "StatusBar" to listOf("setBackgroundColor", "setStyle", "setOverlaysWebView", "hide", "show", "getInfo"),
        "SplashScreen" to listOf("show", "hide"),
        "Network" to listOf("getStatus"),
        "Keyboard" to listOf("show", "hide"),
        // Popular plugins mapped onto features the shell already has (owner, 2026-11-12).
        "Filesystem" to listOf(
            "readFile", "writeFile", "appendFile", "deleteFile", "mkdir", "rmdir", "readdir", "getUri", "stat", "rename", "copy",
            "checkPermissions", "requestPermissions",
        ),
        "TextToSpeech" to listOf("speak", "stop", "getSupportedLanguages", "getSupportedVoices", "isLanguageSupported", "openInstall"),
        "KeepAwake" to listOf("keepAwake", "allowSleep", "isSupported", "isKeptAwake"),
        "InAppReview" to listOf("requestReview"),
        // One name for both @capacitor-mlkit/barcode-scanning (scan) and @capacitor-community/barcode-scanner (startScan).
        "BarcodeScanner" to listOf(
            "scan", "isSupported", "checkPermissions", "requestPermissions", "isGoogleBarcodeScannerModuleAvailable",
            "installGoogleBarcodeScannerModule", "startScan", "stopScan", "prepare", "hideBackground", "showBackground", "checkPermission",
        ),
        // The rest of the official plugins that make sense on Android (owner, 2026-11-12).
        "CapacitorBarcodeScanner" to listOf("scanBarcode"),
        "ScreenOrientation" to listOf("orientation", "lock", "unlock"),
        "PrivacyScreen" to listOf("enable", "disable", "isEnabled"),
        "Motion" to emptyList(), // events only: accel, orientation
        "InAppBrowser" to listOf("openInExternalBrowser", "openInSystemBrowser", "openInWebView", "close"),
        "ScreenReader" to listOf("isEnabled", "speak"),
        "FileViewer" to listOf(
            "openDocumentFromLocalPath", "openDocumentFromResources", "openDocumentFromUrl",
            "previewMediaContentFromLocalPath", "previewMediaContentFromResources", "previewMediaContentFromUrl",
        ),
    )

    /** Every Capacitor plugin inherits these from its base class. */
    val LISTENER_METHODS = listOf("addListener", "removeListener", "removeAllListeners")

    /** Methods whose result arrives repeatedly (callback style) rather than once (promise style). */
    private val CALLBACK = setOf("addListener", "watchPosition")

    fun routeOf(plugin: String, method: String): Route? = when {
        NATIVE[plugin]?.contains(method) == true -> Route.NATIVE
        JS[plugin]?.contains(method) == true -> Route.JS
        (NATIVE.containsKey(plugin) || JS.containsKey(plugin)) && method in LISTENER_METHODS -> Route.JS
        else -> null
    }

    /** The `PluginHeaders` array handed to @capacitor/core: `[{name, methods:[{name, rtype}]}]`. */
    fun headersJson(): String {
        val sb = StringBuilder("[")
        var first = true
        for (name in (NATIVE.keys + JS.keys).toSortedSet()) {
            val methods = (NATIVE[name].orEmpty() + JS[name].orEmpty() + LISTENER_METHODS).distinct()
            if (!first) sb.append(',')
            first = false
            sb.append("{\"name\":").append(quote(name)).append(",\"methods\":[")
            sb.append(methods.joinToString(",") { "{\"name\":${quote(it)},\"rtype\":\"${if (it in CALLBACK) "callback" else "promise"}\"}" })
            sb.append("]}")
        }
        return sb.append(']').toString()
    }

    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c.code < 0x20 || c == ' ' || c == ' ' -> sb.append(String.format("\\u%04x", c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    /** `Capacitor.fromNative` payload for a success. [dataJson] must already be valid JSON. */
    fun success(callbackId: String, plugin: String, method: String, dataJson: String = "{}") =
        "{\"callbackId\":${quote(callbackId)},\"pluginId\":${quote(plugin)},\"methodName\":${quote(method)},\"success\":true,\"data\":$dataJson}"

    fun error(callbackId: String, plugin: String, method: String, message: String, code: String? = null) =
        "{\"callbackId\":${quote(callbackId)},\"pluginId\":${quote(plugin)},\"methodName\":${quote(method)},\"success\":false," +
            "\"error\":{\"message\":${quote(message)}${if (code != null) ",\"code\":${quote(code)}" else ""}}}"

    fun unimplemented(callbackId: String, plugin: String, method: String) =
        error(callbackId, plugin, method, "\"$plugin.$method()\" is not implemented on android", "UNIMPLEMENTED")

    // ---- Preferences ------------------------------------------------------------------------------

    interface KeyValueStore {
        fun get(key: String): String?
        fun set(key: String, value: String)
        fun remove(key: String)
        fun keys(): Collection<String>
        fun clear()
    }

    const val DEFAULT_GROUP = "CapacitorStorage"
    const val MAX_VALUE = 2 * 1024 * 1024
    private val GROUP = Regex("[A-Za-z0-9_.-]{1,64}")

    fun validGroup(g: String?) = g != null && GROUP.matches(g)

    /** Result data JSON for a Preferences call, or throws [IllegalArgumentException] with Capacitor's wording. */
    fun preferences(store: KeyValueStore, method: String, key: String?, value: String?): String = when (method) {
        "get" -> { requireKey(key); "{\"value\":${store.get(key!!)?.let { quote(it) } ?: "null"}}" }
        "set" -> {
            requireKey(key)
            require(value != null) { "The value argument is required" }
            require(value.length <= MAX_VALUE) { "The value is too large" }
            store.set(key!!, value); "{}"
        }
        "remove" -> { requireKey(key); store.remove(key!!); "{}" }
        "keys" -> "{\"keys\":[" + store.keys().sorted().joinToString(",") { quote(it) } + "]}"
        "clear" -> { store.clear(); "{}" }
        else -> throw IllegalArgumentException("unknown method")
    }

    private fun requireKey(key: String?) = require(!key.isNullOrEmpty()) { "Key must be provided" }
}
