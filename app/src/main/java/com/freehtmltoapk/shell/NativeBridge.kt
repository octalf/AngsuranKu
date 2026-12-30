package com.freehtmltoapk.shell

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Exposed to pages as `window.AndroidApp`. A promise-friendly wrapper `window.FreeApp`
 * is injected by [BRIDGE_SHIM]. All methods run on a WebView binder thread, so anything
 * touching views hops to the UI thread.
 */
class NativeBridge(private val activity: MainActivity) {

    private val ctx: Context get() = activity
    private var tts: TextToSpeech? = null
    private val prefs by lazy { ctx.getSharedPreferences("fhta_bridge", Context.MODE_PRIVATE) }

    /** Origin gate: the interface is attached to every frame, so each entry point checks that the app's own page is in charge. */
    private fun guard() = activity.bridgeAllowed()

    /** Runs on the UI thread; bad input from JS (malformed JSON etc.) becomes an "fhta:error" event, never a crash. */
    private fun ui(block: () -> Unit) = activity.runOnUiThread {
        try { block() } catch (e: Exception) {
            activity.dispatchEvent("fhta:error", JSONObject().put("message", e.javaClass.simpleName + ": " + (e.message ?: "")))
        }
    }

    @JavascriptInterface fun toast(message: String) = ui { if (!guard()) return@ui; Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }

    @JavascriptInterface fun toastLong(message: String) = ui { if (!guard()) return@ui; Toast.makeText(ctx, message, Toast.LENGTH_LONG).show() }

    @JavascriptInterface
    fun vibrate(ms: Long) {
        if (!guard()) return
        if (!activity.hasDeclared(Manifest.permission.VIBRATE)) return
        val v = vibrator() ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(1, 10_000), VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") v.vibrate(ms)
    }

    @JavascriptInterface
    fun vibratePattern(patternJson: String): Boolean = vibratePatternRepeat(patternJson, -1)

    /** [repeat]: index in the pattern to loop from, or -1 for once (cancel with cancelVibrate). Returns false when not possible. */
    @JavascriptInterface
    fun vibratePatternRepeat(patternJson: String, repeat: Int): Boolean {
        if (!guard()) return false
        if (!activity.hasDeclared(Manifest.permission.VIBRATE)) return false
        val arr = runCatching { JSONArray(patternJson) }.getOrNull() ?: return false
        if (arr.length() == 0 || arr.length() > 64) return false
        val pattern = LongArray(arr.length()) { arr.optLong(it).coerceIn(0, 10_000) }
        val r = if (repeat in pattern.indices) repeat else -1
        val v = vibrator() ?: return false
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, r))
        else @Suppress("DEPRECATION") v.vibrate(pattern, r)
        return true
    }

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= 31)
        (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
    else ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    @JavascriptInterface
    fun share(text: String, title: String?) = ui { if (!guard()) return@ui;
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (!title.isNullOrBlank()) send.putExtra(Intent.EXTRA_SUBJECT, title)
        activity.safeStart(Intent.createChooser(send, title ?: "Share"))
    }

    /** Shares a base64 payload as a real file (image, pdf, …) through the system share sheet. */
    @JavascriptInterface
    fun shareFile(fileName: String, mimeType: String, base64: String): Boolean = if (!guard()) false else try {
        val f = File(FilesProvider.sharedDir(ctx), File(fileName).name)
        f.writeBytes(decodeBase64(base64))
        val uri = FilesProvider.uriFor(ctx, f)
        ui {
            val send = Intent(Intent.ACTION_SEND).setType(mimeType).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.safeStart(Intent.createChooser(send, fileName))
        }
        true
    } catch (e: Exception) {
        false
    }

    /** Shares a file from private app storage (FreeApp.fs) or a recording kept in the cache by name. */
    @JavascriptInterface
    fun shareAppFile(name: String, mimeType: String): Boolean = if (!guard()) false else try {
        val src = fsFile(name).takeIf { it.isFile } ?: File(ctx.cacheDir, File(name).name).takeIf { it.isFile } ?: error("not found")
        val f = File(FilesProvider.sharedDir(ctx), src.name)
        src.copyTo(f, overwrite = true)
        val mime = mimeType.ifBlank { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(src.extension.lowercase()) ?: "application/octet-stream" }
        val uri = FilesProvider.uriFor(ctx, f)
        ui {
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.safeStart(Intent.createChooser(send, src.name))
        }
        true
    } catch (e: Exception) { false }

    @JavascriptInterface
    fun copyToClipboard(text: String) = ui { if (!guard()) return@ui;
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", text))
    }

    @JavascriptInterface
    fun readClipboard(): String = runCatching { if (!guard()) return@runCatching "";
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
    }.getOrDefault("")


    @JavascriptInterface fun openExternal(url: String) = ui { if (!guard()) return@ui; activity.openExternal(url) }

    @JavascriptInterface
    fun getDeviceInfo(): String {
        if (!guard()) return NativeBridge.ORIGIN_DENIED
        val dm = ctx.resources.displayMetrics
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("brand", Build.BRAND)
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("language", Locale.getDefault().toLanguageTag())
            .put("screenWidth", dm.widthPixels)
            .put("screenHeight", dm.heightPixels)
            .put("density", dm.density.toDouble())
            .put("isTablet", ctx.resources.configuration.smallestScreenWidthDp >= 600)
            .put("darkMode", (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES)
            .toString()
    }

    @JavascriptInterface
    fun getAppInfo(): String {
        if (!guard()) return NativeBridge.ORIGIN_DENIED
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        return JSONObject()
            .put("packageName", ctx.packageName)
            .put("versionName", pi.versionName)
            .put("versionCode", code)
            .put("name", ctx.applicationInfo.loadLabel(ctx.packageManager).toString())
            .put("firstInstall", pi.firstInstallTime)
            .put("lastUpdate", pi.lastUpdateTime)
            .put("targetSdk", ctx.applicationInfo.targetSdkVersion)
            .put("deepLinkScheme", activity.config.deepLinkScheme)
            .put("minSdk", if (Build.VERSION.SDK_INT >= 24) ctx.applicationInfo.minSdkVersion else 0)
            .toString()
    }

    @JavascriptInterface
    fun isOnline(): Boolean = if (!guard()) false else networkType() != "none"

    @JavascriptInterface
    fun networkType(): String {
        if (!guard()) return ""
        if (!activity.hasDeclared(Manifest.permission.ACCESS_NETWORK_STATE)) return "unknown"
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }

    @JavascriptInterface
    fun getBattery(): String {
        if (!guard()) return NativeBridge.ORIGIN_DENIED
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return JSONObject()
            .put("level", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", if (Build.VERSION.SDK_INT >= 23) bm.isCharging else false)
            .toString()
    }

    @JavascriptInterface
    fun torch(on: Boolean): Boolean = if (!guard()) false else try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        if (id != null) { cm.setTorchMode(id, on); true } else false
    } catch (e: Exception) {
        false
    }

    @JavascriptInterface
    fun setKeepScreenOn(on: Boolean) = ui { if (!guard()) return@ui;
        if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** 0.0–1.0 for this window only; a negative value restores the system brightness. */
    @JavascriptInterface
    fun setBrightness(level: Float) = ui { if (!guard()) return@ui;
        val lp = activity.window.attributes
        lp.screenBrightness = if (level < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else level.coerceIn(0.01f, 1f)
        activity.window.attributes = lp
    }

    @JavascriptInterface fun setStatusBarColor(hex: String) = ui { if (!guard()) return@ui; activity.setBarColors(hex, null) }
    @JavascriptInterface fun setNavigationBarColor(hex: String) = ui { if (!guard()) return@ui; activity.setBarColors(null, hex) }
    @JavascriptInterface fun setFullscreen(on: Boolean) = ui { if (!guard()) return@ui; activity.setBarMode(if (on) BarMode.ALL else BarMode.NONE) }
    /** FreeApp.fullscreen('status' | 'all' | 'none' | true | false); an unknown value changes nothing. */
    @JavascriptInterface fun setBarMode(mode: String?) = ui { if (!guard()) return@ui; BarMode.fromPage(mode)?.let { if (it == BarMode.STATUS) activity.statusUnderCutout = true; activity.setBarMode(it) } }
    @JavascriptInterface fun getBarMode(): String = if (!guard()) "" else activity.barMode.name.lowercase()
    @JavascriptInterface fun setOrientation(value: String) = ui { if (!guard()) return@ui; activity.applyOrientation(value) }

    @JavascriptInterface
    fun notify(title: String, body: String) { if (!guard()) return; showNotification((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), title, body, "") }

    /**
     * Shows a notification with a known [id] (so it can be cancelled). Result "fhta:notification"
     * {id, ok, error?}: "not_enabled_in_app", "permission_denied" or "blocked" (turned off in settings).
     */
    @JavascriptInterface
    fun showNotification(id: Int, title: String, body: String, bigText: String) {
        if (!guard()) return
        fun result(ok: Boolean, error: String? = null) = activity.dispatchEvent("fhta:notification",
            JSONObject().put("id", id).put("ok", ok).apply { if (error != null) put("error", error) })
        if (Build.VERSION.SDK_INT >= 33) {
            if (!activity.hasDeclared(Manifest.permission.POST_NOTIFICATIONS)) { result(false, "not_enabled_in_app"); return }
            if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                activity.requestRuntime(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) { granted ->
                    if (granted) showNotification(id, title, body, bigText) else result(false, "permission_denied")
                }
                return
            }
        }
        result(Notifier.show(ctx, id, title, body, null, bigText), "blocked".takeIf { !notificationsEnabled() })
    }

    private fun notificationsEnabled() = (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()

    /** Saves a base64 (or data: URL) payload into the public Downloads folder. */
    @JavascriptInterface
    fun saveBase64File(fileName: String, mimeType: String, base64: String): Boolean {
        if (!guard()) return false
        val bytes = try { decodeBase64(base64) } catch (e: Throwable) {
            ui { Toast.makeText(ctx, e.message ?: "File too large", Toast.LENGTH_LONG).show() }
            return false
        }
        val legacy = Build.VERSION.SDK_INT < 29 && activity.hasDeclared(Manifest.permission.WRITE_EXTERNAL_STORAGE) &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        val write = { _: Boolean ->
            val where = try { saveToDownloads(ctx, fileName, mimeType, bytes) } catch (e: Exception) { null }
            activity.dispatchEvent("fhta:saved", JSONObject().put("name", fileName).put("ok", where != null).put("location", where ?: ""))
            ui { Toast.makeText(ctx, if (where != null) "Saved: $where" else "Could not save $fileName", Toast.LENGTH_SHORT).show() }
        }
        if (legacy) activity.requestRuntime(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)) { ok -> Thread { write(ok) }.start() }
        else Thread { write(true) }.start() // up to 48 MB: never on the bridge thread
        return true
    }


    @JavascriptInterface
    fun speak(text: String, lang: String?) {
        if (!guard()) return
        val t = tts
        if (t != null) { speakNow(t, text, lang); return }
        tts = TextToSpeech(ctx) { status -> if (status == TextToSpeech.SUCCESS) tts?.let { speakNow(it, text, lang) } }
    }

    private fun speakNow(t: TextToSpeech, text: String, lang: String?) {
        if (!lang.isNullOrBlank()) t.language = Locale.forLanguageTag(lang)
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "fhta")
    }

    @JavascriptInterface fun stopSpeaking() { if (!guard()) return; tts?.stop() }

    @JavascriptInterface
    fun print() = ui { if (!guard()) return@ui;
        if (activity.webView.progress < 100 || activity.webView.url == null) {
            activity.dispatchEvent("fhta:error", JSONObject().put("action", "print").put("message", "page_not_loaded")); return@ui
        }
        printer.printPage(activity.webView, ShellPrint.jobName(activity.title?.toString()))
    }

    /** A document the page built for printing in a popup or iframe (see ShellPrint and window.open in [JS]). */
    @JavascriptInterface
    fun printDocument(html: String, title: String) = ui { if (!guard()) return@ui
        printer.printDocument(html, activity.webView.url, ShellPrint.jobName(title.ifBlank { activity.title?.toString() }))
    }
    private val printer by lazy { ShellPrint(activity) }

    @JavascriptInterface fun setPref(key: String, value: String) { if (!guard()) return; prefs.edit().putString(key, value).apply() }
    @JavascriptInterface fun getPref(key: String): String? = if (!guard()) null else prefs.getString(key, null)
    @JavascriptInterface fun removePref(key: String) { if (!guard()) return; prefs.edit().remove(key).apply() }

    @JavascriptInterface
    fun hasPermission(name: String): Boolean {
        if (!guard()) return false
        if (implicitlyGranted(name)) return notificationsOrTrue(name)
        val perms = permissionGroup(name)
        return perms.isNotEmpty() && perms.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    /** Result arrives as `window` event "fhta:permission" with {name, granted}. */
    @JavascriptInterface
    fun requestPermission(name: String) {
        if (!guard()) return
        if (implicitlyGranted(name)) { activity.dispatchEvent("fhta:permission", JSONObject().put("name", name).put("granted", notificationsOrTrue(name))); return }
        val perms = permissionGroup(name).filter { activity.hasDeclared(it) }.toTypedArray()
        if (perms.isEmpty()) { activity.dispatchEvent("fhta:permission", JSONObject().put("name", name).put("granted", false)); return }
        perms.forEach { prefs.edit().putBoolean("asked_" + it, true).apply() }
        activity.requestRuntime(perms) { granted ->
            activity.dispatchEvent("fhta:permission", JSONObject().put("name", name).put("granted", granted))
        }
    }

    /** Android rationale: true only after the user refused once (never before the first ask). */
    @JavascriptInterface
    fun shouldShowRationale(name: String): Boolean {
        if (!guard()) return false
        if (implicitlyGranted(name)) return false
        val perms = permissionGroup(name).filter { activity.hasDeclared(it) }
        if (perms.isEmpty()) return false
        var r = false
        runBlockingUi { r = perms.any { activity.shouldShowRequestPermissionRationale(it) } }
        return r
    }

    /** "granted", "prompt" (can ask), "blocked" (denied forever; send users to settings) or "unavailable". */
    @JavascriptInterface
    fun permissionStatus(name: String): String {
        if (!guard()) return ""
        if (implicitlyGranted(name)) return if (notificationsOrTrue(name)) "granted" else "blocked"
        val perms = permissionGroup(name).filter { activity.hasDeclared(it) }
        if (perms.isEmpty()) return "unavailable"
        if (perms.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) return "granted"
        val asked = prefs.getBoolean("asked_" + perms.first(), false)
        var rationale = false
        runBlockingUi { rationale = perms.any { activity.shouldShowRequestPermissionRationale(it) } }
        return if (asked && !rationale) "blocked" else "prompt"
    }

    @JavascriptInterface
    fun http(id: String, requestJson: String) {
        if (!guard()) return
        val ua = activity.proxyUserAgent
        Thread {
            val res = try { NativeHttp.request(requestJson, ua, activity.config.httpProxyPrivate).put("id", id) }
            catch (e: Exception) { JSONObject().put("id", id).put("ok", false).put("status", 0).put("error", e.javaClass.simpleName + ": " + (e.message ?: "")) }
            activity.dispatchEvent("fhta:http", res)
        }.start()
    }

    @JavascriptInterface
    fun openAppSettings() = ui { if (!guard()) return@ui;
        activity.safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))
    }

    @JavascriptInterface fun getLaunchUrl(): String = if (!guard()) "" else activity.lastDeepLink ?: ""
    @JavascriptInterface fun reload() = ui { if (!guard()) return@ui; activity.reloadPage() }
    @JavascriptInterface fun goHome() = ui { if (!guard()) return@ui; activity.loadHome() }
    @JavascriptInterface fun clearCache() = ui { if (!guard()) return@ui; activity.webView.clearCache(true) }
    @JavascriptInterface fun exitApp() = ui { if (!guard()) return@ui; activity.finishAndRemoveTask() }
    @JavascriptInterface fun minimize() = ui { if (!guard()) return@ui; activity.moveTaskToBack(true) }

    // ---- sensors -------------------------------------------------------------------------------
    @JavascriptInterface fun sensorsAvailable(): String = if (!guard()) NativeBridge.ORIGIN_DENIED else activity.sensors.available()
    @JavascriptInterface fun sensorStart(type: String, intervalMs: Long): Boolean { if (!guard()) return false; var ok = false; runBlockingUi { ok = activity.sensors.start(type, intervalMs) }; return ok }
    @JavascriptInterface fun sensorStop(type: String) = ui { if (!guard()) return@ui; activity.sensors.stop(type) }
    @JavascriptInterface fun compass(on: Boolean): Boolean { if (!guard()) return false; var ok = false; runBlockingUi { ok = activity.sensors.compass(on) }; return ok }

    // ---- security --------------------------------------------------------------------------------
    /** Result: window event "fhta:biometric" {id, success, message}. */
    @JavascriptInterface
    fun biometric(id: String, title: String, subtitle: String) = ui { if (!guard()) return@ui;
        Biometrics.authenticate(activity, title, subtitle) { ok, msg ->
            activity.dispatchEvent("fhta:biometric", JSONObject().put("id", id).put("success", ok).put("message", msg))
        }
    }

    @JavascriptInterface
    fun biometricAvailable(): Boolean = guard() && Build.VERSION.SDK_INT >= 29 &&
        activity.hasDeclared(Manifest.permission.USE_BIOMETRIC) && // the builder strips the permission: canAuthenticate() would throw
        runCatching {
            ctx.getSystemService(android.hardware.biometrics.BiometricManager::class.java)?.let {
                @Suppress("DEPRECATION") it.canAuthenticate() == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
            } ?: false
        }.getOrDefault(false)

    @JavascriptInterface fun setSecure(on: Boolean) = ui { if (!guard()) return@ui;
        if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    @JavascriptInterface
    fun getDeviceId(): String = if (!guard()) "" else Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    // ---- contacts & intents ------------------------------------------------------------------------
    /** Opens the system contact picker (no permission needed). Result: "fhta:contact" {id, name, phone} or {id, cancelled}. */
    @JavascriptInterface
    fun pickContact(id: String) = ui { if (!guard()) return@ui;
        val pick = Intent(Intent.ACTION_PICK, android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
        activity.startForResult(pick) { code, data ->
            val out = JSONObject().put("id", id)
            val uri = data?.data
            if (code != android.app.Activity.RESULT_OK || uri == null) { activity.dispatchEvent("fhta:contact", out.put("cancelled", true)); return@startForResult }
            // Some pickers return URIs we may not read (SecurityException) or odd rows: report what we got, never crash.
            runCatching {
                ctx.contentResolver.query(uri, arrayOf(
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
                ), null, null, null)?.use { c -> if (c.moveToFirst()) out.put("name", c.getString(0)).put("phone", c.getString(1)) }
            }
            activity.dispatchEvent("fhta:contact", out)
        }
    }

    @JavascriptInterface fun call(number: String) = ui { if (!guard()) return@ui; activity.openExternal("tel:" + Uri.encode(number)) }
    @JavascriptInterface fun sms(number: String, body: String) = ui { if (!guard()) return@ui;
        activity.safeStart(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).putExtra("sms_body", body))
    }
    @JavascriptInterface fun email(to: String, subject: String, body: String) = ui { if (!guard()) return@ui;
        activity.safeStart(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            .putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, body))
    }
    @JavascriptInterface fun whatsapp(number: String, text: String) = ui { if (!guard()) return@ui;
        activity.openExternal("https://wa.me/" + number.filter { it.isDigit() } + "?text=" + Uri.encode(text))
    }
    @JavascriptInterface fun openMaps(query: String) = ui { if (!guard()) return@ui; activity.openExternal("geo:0,0?q=" + Uri.encode(query)) }
    @JavascriptInterface fun rateApp() = ui { if (!guard()) return@ui;
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + ctx.packageName))
        if (market.resolveActivity(ctx.packageManager) != null) activity.safeStart(market)
        else activity.openExternal("https://play.google.com/store/apps/details?id=" + ctx.packageName)
    }
    @JavascriptInterface fun openStore(packageName: String) = ui { if (!guard()) return@ui; activity.openExternal("https://play.google.com/store/apps/details?id=$packageName") }

    /** Times are epoch millis; opens the calendar app's "new event" screen (no permission needed). */
    @JavascriptInterface
    fun addCalendarEvent(title: String, startMs: Long, endMs: Long, location: String, description: String) = ui { if (!guard()) return@ui;
        val i = Intent(Intent.ACTION_INSERT, android.provider.CalendarContract.Events.CONTENT_URI)
            .putExtra(android.provider.CalendarContract.Events.TITLE, title)
            .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, if (endMs > startMs) endMs else startMs + 3600_000)
            .putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, location)
            .putExtra(android.provider.CalendarContract.Events.DESCRIPTION, description)
        activity.safeStart(i, "No calendar app found")
    }

    @JavascriptInterface fun openSystemSettings(which: String) = ui { if (!guard()) return@ui;
        val action = when (which) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "notifications" -> if (Build.VERSION.SDK_INT >= 26) Settings.ACTION_APP_NOTIFICATION_SETTINGS else Settings.ACTION_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val i = Intent(action)
        if (Build.VERSION.SDK_INT >= 26) i.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        activity.safeStart(i)
    }

    // ---- notifications -------------------------------------------------------------------------
    @JavascriptInterface
    fun scheduleNotification(id: Int, title: String, body: String, delayMs: Long, url: String?, repeatMs: Long, exact: Boolean) {
        if (!guard()) return
        val go = {
            val mode = Notifier.schedule(ctx, id, title, body, System.currentTimeMillis() + delayMs.coerceAtLeast(0), url, repeatMs, exact)
            activity.dispatchEvent("fhta:scheduled", JSONObject().put("id", id).put("ok", true).put("mode", mode)
                .apply { if (mode != "exact") put("warning", "Exact alarms are not allowed; the reminder may arrive a few minutes late.") })
        }
        fun refused(error: String) = activity.dispatchEvent("fhta:scheduled", JSONObject().put("id", id).put("ok", false).put("error", error))
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            if (activity.hasDeclared(Manifest.permission.POST_NOTIFICATIONS)) activity.requestRuntime(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) { if (it) go() else refused("permission_denied") }
            else refused("not_enabled_in_app")
        } else go()
    }
    @JavascriptInterface fun cancelNotification(id: Int) { if (!guard()) return; Notifier.cancel(ctx, id) }
    @JavascriptInterface fun listNotifications(): String = if (!guard()) "[]" else Notifier.list(ctx).toString()
    @JavascriptInterface fun canScheduleExact(): Boolean = if (!guard()) false else Notifier.canScheduleExact(ctx)
    @JavascriptInterface fun openExactAlarmSettings() = ui { if (!guard()) return@ui;
        if (Build.VERSION.SDK_INT >= 31) activity.safeStart(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + ctx.packageName)))
    }

    // ---- UI ---------------------------------------------------------------------------------------
    /** Native dialog. Result: "fhta:dialog" {id, button: index or -1 when dismissed}. */
    @JavascriptInterface
    fun dialog(id: String, title: String, message: String, buttonsJson: String) = ui { if (!guard()) return@ui;
        if (activity.isFinishing || activity.isDestroyed) return@ui
        val buttons = JSONArray(buttonsJson.ifBlank { "[\"OK\"]" })
        val b = android.app.AlertDialog.Builder(activity).setTitle(title.ifBlank { null }).setMessage(message)
        fun done(i: Int) = activity.dispatchEvent("fhta:dialog", JSONObject().put("id", id).put("button", i))
        if (buttons.length() > 0) b.setPositiveButton(buttons.getString(0)) { _, _ -> done(0) }
        if (buttons.length() > 1) b.setNegativeButton(buttons.getString(1)) { _, _ -> done(1) }
        if (buttons.length() > 2) b.setNeutralButton(buttons.getString(2)) { _, _ -> done(2) }
        b.setOnCancelListener { done(-1) }.show()
    }

    /** Bottom list picker. Result: "fhta:dialog" {id, button: chosen index or -1}. */
    @JavascriptInterface
    fun actionSheet(id: String, title: String, itemsJson: String) = ui { if (!guard()) return@ui;
        if (activity.isFinishing || activity.isDestroyed) return@ui
        val arr = JSONArray(itemsJson)
        val items = Array(arr.length()) { arr.getString(it) }
        android.app.AlertDialog.Builder(activity).setTitle(title.ifBlank { null })
            .setItems(items) { _, which -> activity.dispatchEvent("fhta:dialog", JSONObject().put("id", id).put("button", which)) }
            .setOnCancelListener { activity.dispatchEvent("fhta:dialog", JSONObject().put("id", id).put("button", -1)) }
            .show()
    }

    @JavascriptInterface fun haptic(kind: String) = ui { if (!guard()) return@ui;
        val c = when (kind) {
            "light", "tick" -> android.view.HapticFeedbackConstants.CLOCK_TICK
            "long" -> android.view.HapticFeedbackConstants.LONG_PRESS
            "confirm" -> if (Build.VERSION.SDK_INT >= 30) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.VIRTUAL_KEY
            "reject" -> if (Build.VERSION.SDK_INT >= 30) android.view.HapticFeedbackConstants.REJECT else android.view.HapticFeedbackConstants.LONG_PRESS
            else -> android.view.HapticFeedbackConstants.VIRTUAL_KEY
        }
        activity.webView.performHapticFeedback(c)
    }

    @JavascriptInterface fun hideKeyboard() = ui { if (!guard()) return@ui;
        (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(activity.webView.windowToken, 0)
    }

    /** When on, the hardware back button fires "fhta:back" instead of navigating. */
    @JavascriptInterface fun interceptBack(on: Boolean) { if (!guard()) return; activity.interceptBack = on }

    @JavascriptInterface fun setTitle(title: String) = ui { if (!guard()) return@ui; activity.setToolbarTitle(title) }

    /** Launcher long-press shortcuts: [{id,label,url}] (max 4). */
    @JavascriptInterface
    fun setShortcuts(json: String) = ui { if (!guard()) return@ui;
        if (Build.VERSION.SDK_INT < 25) return@ui
        val sm = ctx.getSystemService(android.content.pm.ShortcutManager::class.java) ?: return@ui
        val arr = JSONArray(json)
        val list = (0 until minOf(arr.length(), 4)).map { i ->
            val o = arr.getJSONObject(i)
            android.content.pm.ShortcutInfo.Builder(ctx, o.optString("id", "s$i"))
                .setShortLabel(o.optString("label", "Shortcut"))
                .setIcon(android.graphics.drawable.Icon.createWithResource(ctx, ctx.applicationInfo.icon))
                .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse(o.optString("url")), ctx, MainActivity::class.java))
                .build()
        }
        sm.dynamicShortcuts = list
    }

    @JavascriptInterface
    fun download(url: String, fileName: String) = ui { if (!guard()) return@ui; activity.downloadUrl(url, fileName) }

    // ---- private file storage ----------------------------------------------------------------------
    private fun fsFile(name: String): java.io.File {
        val root = java.io.File(ctx.filesDir, "web").apply { mkdirs() }
        val f = java.io.File(root, name)
        require(f.canonicalPath.startsWith(root.canonicalPath + java.io.File.separator)) { "bad path" }
        return f
    }
    @JavascriptInterface fun fsWrite(name: String, text: String, append: Boolean): Boolean = runCatching { if (!guard()) return@runCatching false;
        val f = fsFile(name); f.parentFile?.mkdirs(); if (append) f.appendText(text) else f.writeText(text); true
    }.getOrDefault(false)
    @JavascriptInterface fun fsRead(name: String): String? = runCatching { if (!guard()) return@runCatching null; fsFile(name).readText() }.getOrNull()
    @JavascriptInterface fun fsDelete(name: String): Boolean = runCatching { if (!guard()) return@runCatching false; fsFile(name).deleteRecursively() }.getOrDefault(false)
    @JavascriptInterface fun fsList(dir: String): String = runCatching { if (!guard()) return@runCatching "[]";
        val d = if (dir.isBlank()) java.io.File(ctx.filesDir, "web").apply { mkdirs() } else fsFile(dir)
        JSONArray(d.listFiles().orEmpty().map { JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", it.length()).put("modified", it.lastModified()).put("lastModified", it.lastModified()) }).toString()
    }.getOrDefault("[]")

    private fun runBlockingUi(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) { block(); return }
        val latch = java.util.concurrent.CountDownLatch(1)
        activity.runOnUiThread { try { block() } finally { latch.countDown() } }
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Permissions that are install-time (or absent) on this Android version, so there is nothing to ask. */
    private fun implicitlyGranted(name: String): Boolean = when (name.lowercase()) {
        "notifications", "android.permission.post_notifications" -> Build.VERSION.SDK_INT < 33
        "activity", "steps", "activity_recognition", "android.permission.activity_recognition" -> Build.VERSION.SDK_INT < 29
        else -> false
    }

    private fun notificationsOrTrue(name: String): Boolean =
        if (name.lowercase().contains("notification")) notificationsEnabled() else true

    private fun permissionGroup(name: String): List<String> = when (name.lowercase()) {
        "camera" -> listOf(Manifest.permission.CAMERA)
        "microphone", "audio" -> listOf(Manifest.permission.RECORD_AUDIO)
        "location" -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        "activity", "steps", "activity_recognition" -> if (Build.VERSION.SDK_INT >= 29) listOf(Manifest.permission.ACTIVITY_RECOGNITION) else emptyList()
        "storage" -> if (Build.VERSION.SDK_INT < 29) listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE) else emptyList()
        "photos", "media" -> if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES) else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> if (name.startsWith("android.permission.")) listOf(name) else emptyList()
    }

    fun shutdown() { tts?.shutdown(); tts = null }

    companion object {
        const val MAX_BYTES = 48 * 1024 * 1024
        /** Returned by JSON-producing bridge methods when the calling page is not one of the app's own origins. */
        const val ORIGIN_DENIED = """{"ok":false,"error":"origin"}"""

        fun decodeBase64(data: String): ByteArray {
            val raw = if (data.startsWith("data:")) data.substringAfter(',') else data
            if (raw.length / 4 * 3 > MAX_BYTES) throw IllegalArgumentException("File too large (max 48 MB)")
            return try { Base64.decode(raw, Base64.DEFAULT) } catch (e: OutOfMemoryError) { throw IllegalArgumentException("Not enough memory for this file") }
        }

        /** Strips characters Android filesystems reject and adds an extension from the MIME type. */
        fun cleanName(fileName: String, mimeType: String): String {
            var name = File(fileName).name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().ifBlank { "download" }
            val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType.substringBefore(';').trim())
            val generic = mimeType.isBlank() || mimeType.startsWith("application/octet-stream") || mimeType.startsWith("binary/")
            if (ext != null && !name.contains('.')) name = "$name.$ext"
            else if (ext != null && !generic) {
                // Fix a wrong extension ("report.bin" served as application/pdf -> "report.pdf").
                val cur = name.substringAfterLast('.').lowercase()
                val curMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(cur)
                if (curMime == null || curMime.substringBefore('/') != mimeType.substringBefore('/') ||
                    (curMime != mimeType.substringBefore(';').trim() && cur in setOf("bin", "dat", "tmp", "htm", "html", "txt"))) name = name.substringBeforeLast('.') + ".$ext"
            }
            return name.take(120)
        }


        /** Saves to the public Downloads folder; falls back to app storage. Returns a display location. */
        fun saveToDownloads(ctx: Context, fileName: String, mimeType: String, bytes: ByteArray): String {
            val safeName = cleanName(fileName, mimeType)
            val saveMime = DownloadNames.mimeFor(safeName, mimeType) { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
            try { savePublic(ctx, safeName, saveMime, bytes); return "Downloads/$safeName" } catch (e: Exception) { /* fall through */ }
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "downloads")
            dir.mkdirs()
            File(dir, safeName).writeBytes(bytes)
            return "App files/Download/$safeName"
        }

        /** [write] fills a new file in Downloads ([publicDir]) or the app's own download folder; a failed write leaves nothing behind. */
        fun saveStream(ctx: Context, name: String, mimeType: String, publicDir: Boolean, write: (java.io.OutputStream) -> Unit): String {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("cannot create file")
                try {
                    (resolver.openOutputStream(uri) ?: error("cannot write file")).use(write)
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) { runCatching { resolver.delete(uri, null, null) }; throw e }
                return "Downloads/$name"
            }
            @Suppress("DEPRECATION")
            val dir = if (publicDir) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                else ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "downloads")
            dir.mkdirs()
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            val f = generateSequence(0) { it + 1 }.map { File(dir, if (it == 0) name else name.substring(0, dot) + " ($it)" + name.substring(dot)) }.first { !it.exists() }
            try { f.outputStream().use(write) } catch (e: Exception) { f.delete(); throw e }
            if (publicDir) MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mimeType), null)
            return (if (publicDir) "Downloads/" else "App files/Download/") + f.name
        }

        private fun savePublic(ctx: Context, safeName: String, mimeType: String, bytes: ByteArray) {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("cannot create file")
                resolver.openOutputStream(uri)!!.use { it.write(bytes) }
                values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                val f = File(dir, safeName)
                f.writeBytes(bytes)
                MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mimeType), null)
            }
        }

        /** Injected on every page so web code can use promises and feature-detect the bridge. */
        /** Runs after every shim, so a freeappready listener also finds FreeApp.ads and FreeApp.billing. */
        const val READY = "(function(){ if (window.FreeApp && !window.__fhtaReady) { window.__fhtaReady = true; window.dispatchEvent(new Event('freeappready')); } })();"
        const val BRIDGE_SHIM = """
(function(){
  if (window.FreeApp || !window.AndroidApp) return;
  var A = window.AndroidApp;
  function j(s){ try { return JSON.parse(s); } catch(e) { return s; } }
  window.FreeApp = {
    isNative: true,
    toast: function(m){ A.toast(String(m)); },
    vibrate: function(p, repeat){ return Array.isArray(p) ? A.vibratePatternRepeat(JSON.stringify(p), repeat === undefined ? -1 : repeat) : (A.vibrate(p || 50), true); },
    share: function(text, title){ A.share(String(text), title || null); },
    shareFile: function(name, mime, base64){ return base64 === undefined ? A.shareAppFile(String(name), mime || '') : A.shareFile(name, mime, base64); },
    copy: function(t){ A.copyToClipboard(String(t)); },
    paste: function(){ return A.readClipboard(); },
    open: function(u){ A.openExternal(u); },
    device: function(){ return j(A.getDeviceInfo()); },
    app: function(){ return j(A.getAppInfo()); },
    battery: function(){ return j(A.getBattery()); },
    online: function(){ return A.isOnline(); },
    network: function(){ return A.networkType(); },
    torch: function(on){ return A.torch(!!on); },
    keepAwake: function(on){ A.setKeepScreenOn(!!on); },
    brightness: function(v){ A.setBrightness(v); },
    statusBar: function(c){ A.setStatusBarColor(c); },
    navigationBar: function(c){ A.setNavigationBarColor(c); },
    barMode: function(){ return A.getBarMode(); },
    fullscreen: function(on){ A.setBarMode(on === 'status' ? 'status' : (on ? 'all' : 'none')); },
    orientation: function(o){ A.setOrientation(o); },
    notify: function(t, b, opts){ opts = opts || {}; var id = opts.id || Math.floor(Math.random() * 1e9);
      var p = new Promise(function(res){
        function h(e){ if (e.detail && e.detail.id === id) { window.removeEventListener('fhta:notification', h); res(e.detail); } }
        window.addEventListener('fhta:notification', h);
      });
      A.showNotification(id, String(t), String(b || ''), String(opts.bigText || ''));
      p.id = id; return p; },
    speak: function(t, lang){ A.speak(String(t), lang || null); },
    stopSpeaking: function(){ A.stopSpeaking(); },
    print: function(){ A.print(); },
    store: { set: function(k,v){ A.setPref(k, JSON.stringify(v)); }, get: function(k){ var v = A.getPref(k); return v == null ? null : j(v); }, remove: function(k){ A.removePref(k); } },
    saveFile: function(name, mime, data){
      if (data instanceof Blob) {
        return new Promise(function(res){ var r = new FileReader(); r.onload = function(){ res(A.saveBase64File(name, mime || data.type, r.result)); }; r.readAsDataURL(data); });
      }
      return Promise.resolve(A.saveBase64File(name, mime, String(data)));
    },
    permissionStatus: function(n){ return A.permissionStatus(n); },
    http: function(req){
      if (typeof req === 'string') req = {url: req};
      return once('http', function(id){ A.http(id, JSON.stringify(req)); }).then(function(r){
        if (r.error) throw new Error(r.error);
        r.json = function(){ return JSON.parse(r.body); }; r.text = function(){ return r.body; };
        return r;
      });
    },
    hasPermission: function(n){ return A.hasPermission(n); },
    requestPermission: function(n){
      return new Promise(function(res){
        function h(e){ if (e.detail && e.detail.name === n) { window.removeEventListener('fhta:permission', h); res(e.detail.granted); } }
        window.addEventListener('fhta:permission', h); A.requestPermission(n);
      });
    },
    openSettings: function(){ A.openAppSettings(); },
    launchUrl: function(){ return A.getLaunchUrl(); },
    reload: function(){ A.reload(); },
    home: function(){ A.goHome(); },
    clearCache: function(){ A.clearCache(); },
    exit: function(){ A.exitApp(); },
    minimize: function(){ A.minimize(); },
    on: function(name, cb){ var h = function(e){ cb(e.detail); }; window.addEventListener('fhta:' + name, h); return function(){ window.removeEventListener('fhta:' + name, h); }; },
    sensors: {
      available: function(){ return j(A.sensorsAvailable()); },
      start: function(type, cb, intervalMs){
        var h = function(e){ if (e.detail.type === type) cb(e.detail); };
        window.addEventListener('fhta:sensor', h);
        if (!A.sensorStart(type, intervalMs || 100)) { window.removeEventListener('fhta:sensor', h); return null; }
        return function(){ window.removeEventListener('fhta:sensor', h); A.sensorStop(type); };
      },
      stop: function(type){ A.sensorStop(type); }
    },
    compass: function(cb){
      var h = function(e){ cb(e.detail); };
      window.addEventListener('fhta:compass', h);
      if (!A.compass(true)) { window.removeEventListener('fhta:compass', h); return null; }
      return function(){ window.removeEventListener('fhta:compass', h); A.compass(false); };
    },
    biometricAvailable: function(){ return A.biometricAvailable(); },
    biometric: function(title, subtitle){ return once('biometric', function(id){ A.biometric(id, title || '', subtitle || ''); }).then(function(d){ return d.success; }); },
    secure: function(on){ A.setSecure(!!on); },
    deviceId: function(){ return A.getDeviceId(); },
    pickContact: function(){ return once('contact', function(id){ A.pickContact(id); }).then(function(d){ return d.cancelled ? null : {name: d.name, phone: d.phone}; }); },
    call: function(n){ A.call(String(n)); },
    sms: function(n, body){ A.sms(String(n), body || ''); },
    email: function(to, subject, body){ A.email(to || '', subject || '', body || ''); },
    whatsapp: function(n, text){ A.whatsapp(String(n), text || ''); },
    maps: function(q){ A.openMaps(String(q)); },
    rate: function(){ A.rateApp(); },
    openStore: function(pkg){ A.openStore(pkg); },
    calendar: function(ev){ A.addCalendarEvent(ev.title || '', +new Date(ev.start), ev.end ? +new Date(ev.end) : 0, ev.location || '', ev.description || ''); },
    systemSettings: function(which){ A.openSystemSettings(which || ''); },
    scheduleNotification: function(title, body, delayMs, opts){ opts = opts || {}; var id = Math.trunc(+opts.id) || Math.floor(Math.random() * 1e9); A.scheduleNotification(id, String(title), String(body || ''), delayMs || 0, opts.url || null, opts.repeatMs || 0, !!opts.exact); return id; },
    scheduleNotificationResult: function(id){ return new Promise(function(res){
      function h(e){ if (e.detail && e.detail.id === id) { window.removeEventListener('fhta:scheduled', h); res(e.detail); } }
      window.addEventListener('fhta:scheduled', h); }); },
    scheduledNotifications: function(){ return j(A.listNotifications()); },
    canScheduleExact: function(){ return A.canScheduleExact(); },
    openExactAlarmSettings: function(){ A.openExactAlarmSettings(); },
    cancelNotification: function(id){ A.cancelNotification(Math.trunc(+id) || 0); },
    // Replaced by the push shells (PushManager.SHIM); without push it says so.
    notifyUser: function(){ var e = new Error('Push notifications are not turned on in this app'); e.code = 'not_enabled'; return Promise.reject(e); },
    alert: function(message, title){ return once('dialog', function(id){ A.dialog(id, title || '', String(message), JSON.stringify(['OK'])); }).then(function(){}); },
    confirm: function(message, title, ok, cancel){ return once('dialog', function(id){ A.dialog(id, title || '', String(message), JSON.stringify([ok || 'OK', cancel || 'Cancel'])); }).then(function(d){ return d.button === 0; }); },
    actionSheet: function(items, title){ return once('dialog', function(id){ A.actionSheet(id, title || '', JSON.stringify(items)); }).then(function(d){ return d.button; }); },
    haptic: function(kind){ A.haptic(kind || 'tap'); },
    hideKeyboard: function(){ A.hideKeyboard(); },
    interceptBack: function(on){ A.interceptBack(!!on); },
    setTitle: function(t){ A.setTitle(String(t)); },
    shortcuts: function(list){ A.setShortcuts(JSON.stringify(list || [])); },
    download: function(url, name){ A.download(url, name || ''); },
    fs: {
      write: function(n, t){ return A.fsWrite(n, String(t), false); },
      append: function(n, t){ return A.fsWrite(n, String(t), true); },
      read: function(n){ return A.fsRead(n); },
      remove: function(n){ return A.fsDelete(n); },
      list: function(d){ return j(A.fsList(d || '')); }
    }
  };
  function once(evt, start){
    return new Promise(function(res){
      var id = 'r' + Math.random().toString(36).slice(2);
      function h(e){ if (e.detail && e.detail.id === id) { window.removeEventListener('fhta:' + evt, h); res(e.detail); } }
      window.addEventListener('fhta:' + evt, h); start(id);
    });
  }
  if (!window.__fhtaPrint) { window.__fhtaPrint = true; window.print = function(){ A.print(); };
    // A receipt written into window.open('') or a hidden iframe, then that window's print(): a popup or frame
    // window's own print() does nothing in a WebView, so its document is sent to Android and printed (ShellPrint).
    var pcss = '@media print{*{-webkit-print-color-adjust:exact !important;print-color-adjust:exact !important}}';
    var docPrint = function(w){ return function(){ try {
      var d = w.document, st = d.createElement('style'); st.textContent = pcss; (d.head || d.documentElement).appendChild(st);
      A.printDocument((d.doctype ? '<!doctype html>' : '') + d.documentElement.outerHTML, d.title || '');
    } catch (e) {} }; };
    var hook = function(w){ try { if (w && w !== window && w.print !== w.__fhtaPrintHook) w.__fhtaPrintHook = w.print = docPrint(w); } catch (e) {} };
    var po = window.open;
    window.open = function(u){ var w = po.apply(window, arguments); if (!u || String(u) === 'about:blank') hook(w); return w; };
    var frame = function(f){ hook(f.contentWindow); f.addEventListener('load', function(){ hook(f.contentWindow); }); };
    // Receipt code appends the iframe and prints in the same step, before the observer below runs (phone check
    // 2026-11-25): hook the frame's window whenever the page reaches it through contentWindow / contentDocument.
    var IF = window.HTMLIFrameElement && HTMLIFrameElement.prototype;
    var wrap = function(prop, win){ var dsc = IF && Object.getOwnPropertyDescriptor(IF, prop); if (!dsc || !dsc.get || !dsc.configurable) return;
      Object.defineProperty(IF, prop, { configurable: true, enumerable: dsc.enumerable, get: function(){ var v = dsc.get.call(this); try { hook(win(v)); } catch (e) {} return v; } }); };
    wrap('contentWindow', function(v){ return v; });
    wrap('contentDocument', function(v){ return v && v.defaultView; });
    var added = function(n){ if (n.nodeType !== 1) return; if (n.tagName === 'IFRAME') frame(n); else if (n.getElementsByTagName) { var fs = n.getElementsByTagName('iframe'); for (var i = 0; i < fs.length; i++) frame(fs[i]); } };
    new MutationObserver(function(ms){ for (var i = 0; i < ms.length; i++) for (var j = 0; j < ms[i].addedNodes.length; j++) added(ms[i].addedNodes[j]); })
      .observe(document.documentElement, { childList: true, subtree: true });
    added(document.documentElement);
  }
})();
"""
    }
}
