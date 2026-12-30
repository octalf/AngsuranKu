package com.freehtmltoapk.shell

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ExifInterface
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * Native capabilities beyond the core bridge, exposed as `window.AndroidAppExt`.
 * Every async call takes a request id and answers with a `fhta:<kind>` window event.
 */
class ExtraBridge(private val activity: MainActivity) {

    private val ctx: Context get() = activity
    private val main = Handler(Looper.getMainLooper())
    private fun ui(block: () -> Unit) = activity.runOnUiThread {
        if (activity.isFinishing) return@runOnUiThread
        try { block() } catch (e: Exception) {
            activity.dispatchEvent("fhta:error", JSONObject().put("message", e.javaClass.simpleName + ": " + (e.message ?: "")))
        }
    }
    /** Origin gate (see NativeBridge.guard): only the app's own pages may call native code. */
    private fun guard() = activity.bridgeAllowed()
    private fun emit(kind: String, id: String, data: JSONObject) = activity.dispatchEvent("fhta:$kind", data.put("id", id))
    private fun fail(kind: String, id: String, message: String) = emit(kind, id, JSONObject().put("ok", false).put("error", message))

    // ------------------------------------------------------------------ location

    private var updates: LocationListener? = null
    /** The pending one-shot getLocation listener, so shutdown() can unregister it (it holds the Activity). */
    private var oneShot: LocationListener? = null

    private fun withLocationPermission(id: String, kind: String, block: () -> Unit) {
        val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).filter { activity.hasDeclared(it) }
        if (perms.isEmpty()) { fail(kind, id, "Location permission not enabled for this app"); return }
        activity.requestRuntime(perms.toTypedArray(), anyGranted = true) { ok -> if (ok) block() else fail(kind, id, "permission_denied") }
    }

    private fun locJson(l: Location, fromLastKnown: Boolean) = JSONObject().put("ok", true)
        .put("lat", l.latitude).put("lng", l.longitude).put("accuracy", l.accuracy.toDouble())
        .put("altitude", l.altitude).put("speed", l.speed.toDouble()).put("bearing", l.bearing.toDouble())
        .put("provider", l.provider).put("time", l.time).put("fromLastKnown", fromLastKnown)

    private fun providers(lm: LocationManager): List<String> =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            // Approximate-only apps (no ACCESS_FINE_LOCATION) cannot use GPS: requesting it would throw.
            .filter { it != LocationManager.GPS_PROVIDER || ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED }
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }

    /** One fix: a recent (<60 s) last-known location if available, otherwise a fresh one (15 s timeout). */
    @JavascriptInterface
    fun getLocation(id: String, maxAgeMs: Long) = ui { if (!guard()) return@ui;
        withLocationPermission(id, "location") {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val enabled = providers(lm)
            if (enabled.isEmpty()) { fail("location", id, "location_disabled"); return@withLocationPermission }
            @Suppress("MissingPermission")
            val last = enabled.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            val age = if (maxAgeMs > 0) maxAgeMs else 60_000
            if (last != null && System.currentTimeMillis() - last.time < age) { emit("location", id, locJson(last, true)); return@withLocationPermission }
            var done = false
            val listener = object : LocationListener {
                override fun onLocationChanged(l: Location) {
                    if (done) return; done = true
                    runCatching { lm.removeUpdates(this) }; if (oneShot === this) oneShot = null
                    emit("location", id, locJson(l, false))
                }
                @Deprecated("API 29") override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) = Unit
                override fun onProviderEnabled(p: String) = Unit
                override fun onProviderDisabled(p: String) = Unit
            }
            try {
                @Suppress("MissingPermission")
                enabled.forEach { lm.requestLocationUpdates(it, 0L, 0f, listener, Looper.getMainLooper()) }
            } catch (e: SecurityException) { fail("location", id, "permission_denied"); return@withLocationPermission }
            oneShot?.let { runCatching { lm.removeUpdates(it) } }
            oneShot = listener
            main.postAtTime({
                if (!done) {
                    done = true; runCatching { lm.removeUpdates(listener) }; if (oneShot === listener) oneShot = null
                    if (last != null) emit("location", id, locJson(last, true)) else fail("location", id, "timeout")
                }
            }, LOCATION_TIMEOUT_TOKEN, android.os.SystemClock.uptimeMillis() + 15_000)
        }
    }

    private class UpdatesSpec(val id: String, val intervalMs: Long, val minMeters: Float)
    private var updatesSpec: UpdatesSpec? = null

    @JavascriptInterface
    fun startLocationUpdates(id: String, intervalMs: Long, minMeters: Float) { if (!guard()) return; startLocationUpdates(id, intervalMs, minMeters, false) }

    private fun startLocationUpdates(id: String, intervalMs: Long, minMeters: Float, resumed: Boolean) = ui {
        withLocationPermission(id, "locationUpdate") {
            stopLocationUpdatesNow()
            updatesSpec = UpdatesSpec(id, intervalMs, minMeters)
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val enabled = providers(lm)
            if (enabled.isEmpty()) { fail("locationUpdate", id, "location_disabled"); return@withLocationPermission }
            val l = object : LocationListener {
                override fun onLocationChanged(loc: Location) = emit("locationUpdate", id, locJson(loc, false))
                @Deprecated("API 29") override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) = Unit
                override fun onProviderEnabled(p: String) = Unit
                override fun onProviderDisabled(p: String) = Unit
            }
            try {
                @Suppress("MissingPermission")
                enabled.forEach { lm.requestLocationUpdates(it, intervalMs.coerceAtLeast(500), minMeters.coerceAtLeast(0f), l, Looper.getMainLooper()) }
                updates = l
                emit("locationUpdate", id, JSONObject().put("ok", true).put("status", if (resumed) "resumed" else "started").put("providers", JSONArray(enabled)))
            } catch (e: SecurityException) { fail("locationUpdate", id, "permission_denied") }
        }
    }

    @JavascriptInterface fun stopLocationUpdates() = ui { if (!guard()) return@ui; stopLocationUpdatesNow() }

    private fun stopLocationUpdatesNow(keepSpec: Boolean = false) {
        if (!keepSpec) updatesSpec = null
        val l = updates ?: return
        runCatching { (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(l) }
        updates = null
    }

    /** Reverse geocoding with the system Geocoder (needs a network-backed geocoder on the device). */
    @JavascriptInterface
    fun getAddress(id: String, lat: Double, lng: Double) {
        if (!guard()) return
        Thread {
            try {
                if (!Geocoder.isPresent()) { fail("address", id, "geocoder_unavailable"); return@Thread }
                @Suppress("DEPRECATION")
                val a = Geocoder(ctx, Locale.getDefault()).getFromLocation(lat, lng, 1)?.firstOrNull()
                if (a == null) { fail("address", id, "not_found"); return@Thread }
                val lines = (0..a.maxAddressLineIndex).map { a.getAddressLine(it) }
                emit("address", id, JSONObject().put("ok", true).put("address", lines.joinToString(", "))
                    .put("countryCode", a.countryCode ?: "").put("country", a.countryName ?: "").put("city", a.locality ?: "")
                    .put("postalCode", a.postalCode ?: "").put("street", a.thoroughfare ?: ""))
            } catch (e: Exception) { fail("address", id, e.javaClass.simpleName) }
        }.start()
    }

    // ------------------------------------------------------------- camera/images

    /** Takes a photo with the system camera and returns a downscaled JPEG data URL. */
    @JavascriptInterface
    fun capturePhoto(id: String, facing: String, maxSize: Int, quality: Int) = ui { if (!guard()) return@ui;
        // System camera apps routinely ignore the "front" hint, so selfies (or an explicit
        // "native" request) use our own camera screen whenever the app has the CAMERA permission.
        if ((facing == "front" || facing.startsWith("native")) && activity.hasDeclared(Manifest.permission.CAMERA)) {
            withCamera("camera", id) { nativeShot(id, facing == "front" || facing == "native-front", maxSize, quality) }
            return@ui
        }
        val go = {
            val file = File(FilesProvider.sharedDir(ctx), "photo_${System.currentTimeMillis()}.jpg")
            val out = FilesProvider.uriFor(ctx, file)
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, out)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = android.content.ClipData.newRawUri("", out)
            if (facing == "front") {
                // Honoured by most OEM camera apps; there is no standard extra.
                intent.putExtra("android.intent.extras.CAMERA_FACING", 1)
                intent.putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                intent.putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            }
            activity.startForResult(intent) { code, _ ->
                if (code != Activity.RESULT_OK || !file.exists() || file.length() == 0L) { fail("camera", id, "cancelled"); file.delete(); return@startForResult }
                Thread {
                    try { emit("camera", id, encodeImage(file, maxSize, quality)) }
                    catch (e: Throwable) { fail("camera", id, e.javaClass.simpleName) }
                    finally { file.delete() }
                }.start()
            }
        }
        if (activity.hasDeclared(Manifest.permission.CAMERA)) activity.requestRuntime(arrayOf(Manifest.permission.CAMERA)) { ok -> if (ok) go() else fail("camera", id, "permission_denied") }
        else go()
    }

    private fun encodeImage(file: File, maxSize: Int, quality: Int): JSONObject {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val limit = if (maxSize > 0) maxSize else 1600
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= limit) sample *= 2
        var bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: error("decode failed")
        val rotation = when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f }
        if (rotation != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation) }, true)
        return jpegResult(bmp, limit, quality)
    }

    private fun jpegResult(src: Bitmap, maxSize: Int, quality: Int): JSONObject {
        val scale = minOf(1f, maxSize.toFloat() / maxOf(src.width, src.height))
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100).takeIf { quality > 0 } ?: 85, it) }.toByteArray()
        return JSONObject().put("ok", true).put("dataUrl", "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("width", bmp.width).put("height", bmp.height).put("bytes", bytes.size)
    }

    /** Shrinks a base64/data-URL image natively (much faster than canvas on low-end phones). */
    @JavascriptInterface
    fun compressImage(id: String, data: String, maxSize: Int, quality: Int) {
        if (!guard()) return
        Thread {
            try {
                val bytes = NativeBridge.decodeBase64(data)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("Not an image")
                emit("compress", id, jpegResult(bmp, if (maxSize > 0) maxSize else 1280, quality))
            } catch (e: Throwable) { fail("compress", id, e.message ?: e.javaClass.simpleName) }
        }.start()
    }

    /** Saves an image into the Pictures gallery (MediaStore). */
    @JavascriptInterface
    fun saveToGallery(id: String, fileName: String, data: String) {
        if (!guard()) return
        // Android 7-9 need WRITE_EXTERNAL_STORAGE granted for Pictures/; ask first when the app declares it.
        val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT < 29 && ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            if (!activity.hasDeclared(perm)) { fail("gallery", id, "storage_permission_not_enabled_in_app"); return }
            activity.requestRuntime(arrayOf(perm)) { ok -> if (ok) writeGallery(id, fileName, data) else fail("gallery", id, "permission_denied") }
            return
        }
        writeGallery(id, fileName, data)
    }

    private fun writeGallery(id: String, fileName: String, data: String) {
        Thread {
            try {
                val bytes = NativeBridge.decodeBase64(data)
                val mime = if (data.startsWith("data:image/png") || fileName.endsWith(".png", true)) "image/png" else "image/jpeg"
                val name = NativeBridge.cleanName(fileName.ifBlank { "image_${System.currentTimeMillis()}" }, mime)
                val uri: Uri
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, mime)
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + activity.appLabel().replace(Regex("[^A-Za-z0-9 _-]"), ""))
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("cannot create")
                    ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                    values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    ctx.contentResolver.update(uri, values, null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
                    val f = File(dir, name); f.writeBytes(bytes)
                    android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.path), arrayOf(mime), null)
                    uri = Uri.fromFile(f)
                }
                emit("gallery", id, JSONObject().put("ok", true).put("uri", uri.toString()))
            } catch (e: Throwable) { fail("gallery", id, e.message ?: e.javaClass.simpleName) }
        }.start()
    }

    // ---------------------------------------------------------------- audio

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var recordingId: String? = null
    private var keepRecording = false

    @JavascriptInterface
    fun startRecording(id: String) = startRecordingAs(id, "")

    /** Records to cache/[fileName] (kept after stop, so it can be read again or shared); blank = temporary file. */
    @JavascriptInterface
    fun startRecordingAs(id: String, fileName: String) = ui { if (!guard()) return@ui;
        if (!activity.hasDeclared(Manifest.permission.RECORD_AUDIO)) { fail("recording", id, "Microphone permission not enabled for this app"); return@ui }
        activity.requestRuntime(arrayOf(Manifest.permission.RECORD_AUDIO)) { ok ->
            if (!ok) { fail("recording", id, "permission_denied"); return@requestRuntime }
            stopRecorderQuietly()
            val keep = File(fileName).name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeIf { it.isNotBlank() && !it.startsWith(".") }
            val f = File(ctx.cacheDir, keep?.let { if (it.contains('.')) it else "$it.m4a" } ?: "rec_${System.currentTimeMillis()}.m4a")
            keepRecording = keep != null
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
            try {
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(128_000); r.setAudioSamplingRate(44_100)
                r.setOutputFile(f.path)
                r.prepare(); r.start()
                recorder = r; recordFile = f; recordingId = id
                emit("recording", id, JSONObject().put("ok", true).put("status", "recording"))
            } catch (e: Exception) {
                runCatching { r.release() }; f.delete()
                fail("recording", id, e.javaClass.simpleName)
            }
        }
    }

    /** Stops recording and returns the clip as an audio/mp4 data URL (max 48 MB). */
    @JavascriptInterface
    fun stopRecording(id: String) = ui { if (!guard()) return@ui;
        val r = recorder; val f = recordFile
        if (r == null || f == null) { fail("recording", id, "not_recording"); return@ui }
        val interrupted = !activity.isActivityResumed && recordingId == id
        recorder = null; recordFile = null; recordingId = null
        val ok = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        if (!ok || !f.exists()) { f.delete(); fail("recording", id, "too_short"); return@ui }
        val keep = keepRecording
        Thread {
            try {
                if (f.length() > NativeBridge.MAX_BYTES) error("Recording too large")
                val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
                emit("recording", id, JSONObject().put("ok", true).put("status", "stopped").put("mime", "audio/mp4")
                    .put("bytes", f.length()).put("dataUrl", "data:audio/mp4;base64,$b64").put("interrupted", interrupted)
                    .put("fileName", f.name).put("path", if (keep) f.path else ""))
            } catch (e: Throwable) { fail("recording", id, e.message ?: "error") } finally { if (!keep) f.delete() }
        }.start()
    }

    /** Reads a kept recording (see startRecordingAs) back as a data URL. Result "fhta:audioFile". */
    @JavascriptInterface
    fun audioFileBase64(id: String, fileName: String) {
        if (!guard()) return
        Thread {
            try {
                val f = File(ctx.cacheDir, File(fileName).name)
                if (!f.isFile) error("not_found")
                if (f.length() > NativeBridge.MAX_BYTES) error("too_large")
                val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "audio/mp4"
                emit("audioFile", id, JSONObject().put("ok", true).put("fileName", f.name).put("path", f.path).put("mime", mime)
                    .put("bytes", f.length()).put("dataUrl", "data:$mime;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)))
            } catch (e: Throwable) { fail("audioFile", id, e.message ?: "error") }
        }.start()
    }

    private fun stopRecorderQuietly() {
        recorder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        recorder = null; recordFile?.delete(); recordFile = null; recordingId = null
    }

    // ---------------------------------------------------------------- files

    /** System file picker; returns files as data URLs (each max 48 MB). */
    @JavascriptInterface
    fun pickFile(id: String, mimeTypes: String, multiple: Boolean) = ui { if (!guard()) return@ui;
        val types = mimeTypes.split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("*/*") }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (types.size == 1) types[0] else "*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        if (types.size > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        activity.startForResult(i) { code, data ->
            if (code != Activity.RESULT_OK || data == null) { fail("filePicked", id, "cancelled"); return@startForResult }
            val uris = ArrayList<Uri>()
            data.clipData?.let { c -> for (k in 0 until c.itemCount) uris += c.getItemAt(k).uri }
            data.data?.let { if (it !in uris) uris += it }
            Thread {
                try {
                    val files = JSONArray()
                    for (u in uris) {
                        var name = "file"; var size = -1L
                        ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                            if (c.moveToFirst()) { name = c.getString(0) ?: name; size = if (c.isNull(1)) -1 else c.getLong(1) }
                        }
                        if (size > NativeBridge.MAX_BYTES) error("$name is too large")
                        val mime = ctx.contentResolver.getType(u) ?: "application/octet-stream"
                        val bytes = ctx.contentResolver.openInputStream(u)!!.use { it.readBytes() }
                        files.put(JSONObject().put("name", name).put("mime", mime).put("size", bytes.size)
                            .put("dataUrl", "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)))
                    }
                    emit("filePicked", id, JSONObject().put("ok", true).put("files", files))
                } catch (e: Throwable) { fail("filePicked", id, e.message ?: e.javaClass.simpleName) }
            }.start()
        }
    }

    /** "Save as…" dialog: lets the user choose where to store generated content. */
    @JavascriptInterface
    fun writeFile(id: String, fileName: String, mimeType: String, data: String, isBase64: Boolean) = ui { if (!guard()) return@ui;
        val mime = mimeType.ifBlank { "text/plain" }
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
            .putExtra(Intent.EXTRA_TITLE, NativeBridge.cleanName(fileName, mime))
        activity.startForResult(i) { code, result ->
            val uri = result?.data
            if (code != Activity.RESULT_OK || uri == null) { fail("fileWritten", id, "cancelled"); return@startForResult }
            Thread {
                try {
                    val bytes = if (isBase64) NativeBridge.decodeBase64(data) else data.toByteArray()
                    ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                    emit("fileWritten", id, JSONObject().put("ok", true).put("uri", uri.toString()).put("bytes", bytes.size))
                } catch (e: Throwable) { fail("fileWritten", id, e.message ?: e.javaClass.simpleName) }
            }.start()
        }
    }

    // ------------------------------------------------------------ misc parity

    @JavascriptInterface
    fun cancelVibrate() {
        if (!guard()) return
        @Suppress("DEPRECATION")
        val v = if (Build.VERSION.SDK_INT >= 31) (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
        else ctx.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
        v.cancel()
    }

    @JavascriptInterface
    fun cancelAllNotifications() {
        if (!guard()) return
        // Every pending FreeApp.scheduleNotification alarm (one-shot and repeating), then whatever this app shows.
        Notifier.cancelAll(ctx)
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancelAll()
    }

    /** System brightness 0–255, or -1 if unreadable. */
    @JavascriptInterface
    fun getScreenBrightness(): Int = runCatching { if (!guard()) return@runCatching -1; Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(-1)

    /** Requests several permissions at once; result "fhta:permissions" {id, results: {name: granted}}. */
    @JavascriptInterface
    fun requestPermissions(id: String, namesJson: String) = ui { if (!guard()) return@ui;
        val names = runCatching { JSONArray(namesJson) }.getOrNull() ?: JSONArray()
        val map = (0 until names.length()).associate { k -> names.getString(k) to groupFor(names.getString(k)).filter { activity.hasDeclared(it) } }
        val all = map.values.flatten().distinct().toTypedArray()
        val report = {
            val results = JSONObject()
            map.forEach { (n, perms) -> results.put(n, perms.isNotEmpty() && perms.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) }
            emit("permissions", id, JSONObject().put("ok", true).put("results", results))
        }
        if (all.isEmpty()) report() else activity.requestRuntime(all, anyGranted = true) { report() }
    }

    private fun groupFor(name: String): List<String> = when (name.lowercase()) {
        "camera" -> listOf(Manifest.permission.CAMERA)
        "microphone", "audio" -> listOf(Manifest.permission.RECORD_AUDIO)
        "location" -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        "activity", "steps" -> if (Build.VERSION.SDK_INT >= 29) listOf(Manifest.permission.ACTIVITY_RECOGNITION) else emptyList()
        else -> if (name.startsWith("android.permission.")) listOf(name) else emptyList()
    }

    // ------------------------------------------------- native camera layer / scanner

    private var cameraLayer: CameraLayer? = null
    private var cameraBox = IntArray(4)
    val scanner by lazy { CodeScanner(activity) }
    val nfc by lazy { NfcHelper(activity) }

    private fun withCamera(kind: String, id: String, block: () -> Unit) {
        if (!activity.hasDeclared(Manifest.permission.CAMERA)) { fail(kind, id, "camera_not_enabled_in_app"); return }
        activity.requestRuntime(arrayOf(Manifest.permission.CAMERA)) { ok -> if (ok) ui(block) else fail(kind, id, "permission_denied") }
    }

    /**
     * Live camera preview drawn natively over the page at a CSS-pixel rectangle (relative to the
     * WebView's top-left; w/h <= 0 = whole WebView). With [behind] the preview sits under a
     * transparent WebView, so the page's own HTML buttons/overlays draw on top of the camera
     * (the page needs `background: transparent`). Result "fhta:cameraPreview" {ok, facing}.
     */
    @JavascriptInterface
    fun startCameraPreview(id: String, facing: String, x: Int, y: Int, w: Int, h: Int, behind: Boolean) = withCamera("cameraPreview", id) { if (!guard()) return@withCamera;
        cameraBox = intArrayOf(x, y, w, h)
        cameraBehind = behind
        openLayer(id, facing == "front")
    }

    private var cameraBehind = false
    val isCameraBehind get() = cameraBehind && cameraLayer != null

    private fun openLayer(id: String, front: Boolean) {
        val wv = activity.webView
        val host: android.view.ViewGroup = if (cameraBehind) activity.content else activity.window.decorView as android.view.ViewGroup
        val loc = IntArray(2)
        if (!cameraBehind) wv.getLocationInWindow(loc)
        @Suppress("DEPRECATION") val d = wv.scale.takeIf { it > 0f } ?: activity.resources.displayMetrics.density
        val (x, y, w, h) = cameraBox.toList()
        val full = w <= 0 || h <= 0
        val px = { v: Int -> (v * d).toInt() }
        val layer = cameraLayer ?: CameraLayer(activity).also { cameraLayer = it }
        layer.onLost = { reason ->
            closeLayer()
            activity.dispatchEvent("fhta:cameraPreview", JSONObject().put("ok", false).put("error", reason).put("closed", true))
        }
        previewFront = front
        if (cameraBehind) wv.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        layer.open(host, front,
            loc[0] + if (full) 0 else px(x), loc[1] + if (full) 0 else px(y),
            if (full) wv.width else px(w), if (full) wv.height else px(h), null, if (cameraBehind) 0 else -1) { ok, err ->
            if (ok) emit("cameraPreview", id, JSONObject().put("ok", true).put("facing", if (layer.isFront) "front" else "back"))
            else { closeLayer(); fail("cameraPreview", id, err ?: "camera_failed") }
        }
    }

    /** Marks the preview closed at once (isCameraPreviewOpen() is false right after stop), then tears it down on the UI thread. */
    @JavascriptInterface fun stopCameraPreview() { if (!guard()) return; previewClosing = true; ui { closeLayer(); resumePreview = false; previewClosing = false } }

    @Volatile private var previewClosing = false

    private var previewFront = false
    /** Set when the app went to the background with a preview open; it is reopened on return. */
    private var resumePreview = false

    private fun closeLayer(keepBehind: Boolean = false) {
        cameraLayer?.close(); cameraLayer = null
        if (cameraBehind && !keepBehind) { cameraBehind = false; activity.webView.setBackgroundColor(activity.pageBackground) }
    }

    /** True while open or opening (incl. the automatic reopen after returning to the app). */
    @JavascriptInterface fun isCameraPreviewOpen(): Boolean = if (!guard()) false else cameraLayer != null && !previewClosing

    @JavascriptInterface fun hasCamera(facing: String): Boolean = if (!guard()) false else CameraLayer(activity).hasLens(facing == "front")

    /** Moves the running preview to another lens. */
    @JavascriptInterface
    fun switchCamera(id: String) = ui { if (!guard()) return@ui;
        val layer = cameraLayer ?: run { fail("cameraPreview", id, "not_open"); return@ui }
        openLayer(id, !layer.isFront)
    }

    @JavascriptInterface fun cameraTorch(on: Boolean): Boolean = if (!guard()) false else cameraLayer?.setTorch(on) ?: false

    /** Still photo from the running preview. Result "fhta:cameraCapture" {ok, dataUrl}. */
    @JavascriptInterface
    fun cameraCapture(id: String, maxSize: Int, quality: Int, mirror: Boolean) = ui { if (!guard()) return@ui;
        val layer = cameraLayer ?: run { fail("cameraCapture", id, "not_open"); return@ui }
        layer.capture(maxSize, quality, mirror) { shot, err ->
            if (shot != null) emit("cameraCapture", id, JSONObject().put("ok", true).put("dataUrl", shot.dataUrl).put("width", shot.width).put("height", shot.height).put("facing", if (layer.isFront) "front" else "back"))
            else fail("cameraCapture", id, err ?: "capture_failed")
        }
    }

    /**
     * Full-screen photo taker on our own camera layer: guaranteed lens choice (system camera apps
     * often ignore "front"), shutter + switch + cancel. Result "fhta:camera" like capturePhoto.
     */
    private fun nativeShot(id: String, front: Boolean, maxSize: Int, quality: Int) {
        val host = activity.window.decorView as android.view.ViewGroup
        val root = android.widget.FrameLayout(activity).apply { setBackgroundColor(android.graphics.Color.BLACK); isClickable = true }
        host.addView(root, android.view.ViewGroup.LayoutParams(-1, -1))
        val layer = CameraLayer(activity)
        var finished = false
        val end = { result: JSONObject ->
            if (!finished) { finished = true; layer.close(); host.removeView(root); shotCancel = null; emit("camera", id, result) }
        }
        shotCancel = { end(JSONObject().put("ok", false).put("error", "cancelled")) }
        val d = activity.resources.displayMetrics.density
        var busy = false
        layer.onLost = { reason -> end(JSONObject().put("ok", false).put("error", reason)) }
        @Suppress("DEPRECATION") val insets = activity.window.decorView.rootWindowInsets
        @Suppress("DEPRECATION") val insetTop = insets?.systemWindowInsetTop ?: 0
        @Suppress("DEPRECATION") val insetBottom = insets?.systemWindowInsetBottom ?: 0
        fun chrome() {
            fun btn(label: String, size: Int, gravity: Int, onClick: () -> Unit) = android.widget.TextView(activity).apply {
                text = label; setTextColor(android.graphics.Color.WHITE); this.gravity = android.view.Gravity.CENTER
                textSize = if (size > 60) 1f else 18f
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    if (size > 60) { setColor(android.graphics.Color.WHITE); setStroke((5 * d).toInt(), android.graphics.Color.argb(120, 0, 0, 0)) }
                    else setColor(android.graphics.Color.argb(140, 0, 0, 0))
                }
                setOnClickListener { onClick() }
                root.addView(this, android.widget.FrameLayout.LayoutParams((size * d).toInt(), (size * d).toInt(), gravity).apply {
                    val m = (28 * d).toInt(); setMargins(m, insetTop + (16 * d).toInt(), m, insetBottom + (28 * d).toInt())
                })
            }
            btn("✕", 48, android.view.Gravity.TOP or android.view.Gravity.START) { shotCancel?.invoke() }
            btn("", 76, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL) {
                if (busy || !layer.isOpen) return@btn
                busy = true
                layer.capture(maxSize, quality, false) { shot, err ->
                    activity.runOnUiThread {
                        end(if (shot != null) JSONObject().put("ok", true).put("dataUrl", shot.dataUrl).put("width", shot.width).put("height", shot.height).put("facing", if (layer.isFront) "front" else "back")
                        else JSONObject().put("ok", false).put("error", err ?: "capture_failed"))
                    }
                }
            }
            if (layer.hasLens(!front)) btn("⟲", 52, android.view.Gravity.BOTTOM or android.view.Gravity.END) {
                if (busy) return@btn
                val nowFront = !layer.isFront
                layer.open(root, nowFront, 0, 0, 0, 0, null) { _, _ -> }
                layer.container?.let { root.removeView(it); root.addView(it, 0) } // keep the buttons on top
            }
        }
        layer.open(root, front, 0, 0, 0, 0, null) { ok, err ->
            if (ok) chrome() else end(JSONObject().put("ok", false).put("error", err ?: "camera_failed"))
        }
    }

    private var shotCancel: (() -> Unit)? = null

    /** QR / barcode scanner. Result "fhta:scan" {ok, text, format}. */
    @JavascriptInterface
    fun scanCode(id: String, formatsJson: String, front: Boolean) = withCamera("scan", id) { if (!guard()) return@withCamera; scanner.start(id, formatsJson, front) }

    @JavascriptInterface fun cancelScan() = ui { if (!guard()) return@ui; if (scanner.isOpen) scanner.finish(JSONObject().put("ok", false).put("error", "cancelled")) }

    /** Closes full-screen native overlays; true when one was open (used for the back button). */
    fun closeOverlay(): Boolean {
        if (scanner.isOpen) { scanner.finish(JSONObject().put("ok", false).put("error", "cancelled")); return true }
        shotCancel?.let { it(); return true }
        // An over-the-page preview hides the page, so Back closes it first. A preview *behind* the
        // page is part of the page's own UI, so Back goes to the page (history / fhta:back) instead.
        if (cameraLayer != null && !cameraBehind) {
            closeLayer(); resumePreview = false
            activity.dispatchEvent("fhta:cameraPreview", JSONObject().put("ok", false).put("error", "closed_by_back").put("closed", true))
            return true
        }
        return false
    }

    // ------------------------------------------------------------------ NFC / review

    @JavascriptInterface fun nfcStatus(): String = if (!guard()) "" else nfc.status()
    @JavascriptInterface fun nfcRead(id: String) { if (!guard()) return; nfc.read(id) }
    @JavascriptInterface fun nfcWrite(id: String, recordsJson: String) { if (!guard()) return; nfc.write(id, recordsJson) }
    @JavascriptInterface fun nfcStop() = ui { if (!guard()) return@ui; nfc.stop() }

    /** Google Play in-app review sheet. Result "fhta:review" {ok, shown}. */
    @JavascriptInterface fun requestReview(id: String, fallbackToStore: Boolean) = ui { if (!guard()) return@ui; InAppReview.request(activity, id, fallbackToStore) }

    /**
     * onStop: the app is really in the background (our own permission dialogs and the review sheet
     * only pause it). Android takes the camera and silences the mic anyway, so release them and
     * tell the page; the preview and location tracking come back by themselves in [foregrounded].
     */
    fun backgrounded() {
        nfc.stop("interrupted")
        if (scanner.isOpen) scanner.finish(JSONObject().put("ok", false).put("error", "interrupted"))
        shotCancel?.invoke()
        if (cameraLayer != null) {
            resumePreview = true
            closeLayer(keepBehind = true)
            activity.dispatchEvent("fhta:cameraPreview", JSONObject().put("ok", false).put("error", "interrupted").put("closed", true).put("willResume", true))
        }
        recordingId?.let { stopRecording(it) } // delivers what was recorded, flagged as interrupted
        updatesSpec?.let { spec ->
            stopLocationUpdatesNow(keepSpec = true)
            emit("locationUpdate", spec.id, JSONObject().put("ok", true).put("status", "paused"))
        }
    }

    /** onStart: reopen what [backgrounded] released. */
    fun foregrounded() {
        if (resumePreview && activity.hasDeclared(Manifest.permission.CAMERA) &&
            ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            resumePreview = false
            openLayer("resume", previewFront)
        }
        updatesSpec?.let { spec -> if (updates == null) startLocationUpdates(spec.id, spec.intervalMs, spec.minMeters, resumed = true) }
    }

    fun shutdown() {
        stopLocationUpdatesNow(); stopRecorderQuietly(); main.removeCallbacksAndMessages(null)
        oneShot?.let { l -> runCatching { (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(l) }; oneShot = null }
        runCatching { nfc.stop("destroyed") }; runCatching { if (scanner.isOpen) scanner.finish(JSONObject().put("ok", false).put("error", "destroyed")) }
        shotCancel?.invoke(); closeLayer()
    }

    companion object {
        private val LOCATION_TIMEOUT_TOKEN = Any()

        /** Promise-based wrappers added to window.FreeApp. */
        const val SHIM = """
(function(){
  var X = window.AndroidAppExt; if (!X || !window.FreeApp || window.FreeApp.location) return;
  function call(evt, start){ return new Promise(function(res, rej){
    var id = 'x' + Math.random().toString(36).slice(2);
    function h(e){ if (e.detail && e.detail.id === id) { window.removeEventListener('fhta:' + evt, h); e.detail.ok === false ? rej(new Error(e.detail.error)) : res(e.detail); } }
    window.addEventListener('fhta:' + evt, h); start(id);
  }); }
  var F = window.FreeApp;
  F.location = function(opts){ opts = opts || {}; return call('location', function(id){ X.getLocation(id, opts.maxAge || 0); }); };
  F.watchLocation = function(cb, opts){ opts = opts || {}; var id = 'w' + Date.now();
    var h = function(e){ if (e.detail && e.detail.id === id && e.detail.lat !== undefined) cb(e.detail); };
    window.addEventListener('fhta:locationUpdate', h); X.startLocationUpdates(id, opts.interval || 1000, opts.distance || 1);
    return function(){ window.removeEventListener('fhta:locationUpdate', h); X.stopLocationUpdates(); }; };
  F.address = function(lat, lng){ return call('address', function(id){ X.getAddress(id, lat, lng); }); };
  F.takePhoto = function(opts){ opts = opts || {}; return call('camera', function(id){ X.capturePhoto(id, opts.facing || 'back', opts.maxSize || 1600, opts.quality || 85); }); };
  F.compressImage = function(data, opts){ opts = opts || {}; return call('compress', function(id){ X.compressImage(id, data, opts.maxSize || 1280, opts.quality || 80); }); };
  F.saveToGallery = function(data, name){ return call('gallery', function(id){ X.saveToGallery(id, name || '', data); }); };
  F.recordAudio = {
    start: function(opts){ opts = opts || {}; return call('recording', function(id){ X.startRecordingAs(id, opts.fileName || ''); }); },
    read: function(name){ return call('audioFile', function(id){ X.audioFileBase64(id, String(name)); }); },
    stop: function(){ return call('recording', function(id){ X.stopRecording(id); }); }
  };
  F.pickFile = function(opts){ opts = opts || {}; return call('filePicked', function(id){ X.pickFile(id, (opts.accept || ['*/*']).join(','), !!opts.multiple); }).then(function(d){ return opts.multiple ? d.files : d.files[0]; }); };
  F.saveAs = function(name, mime, data){
    if (data instanceof Blob) return new Promise(function(res){ var r = new FileReader(); r.onload = function(){ res(call('fileWritten', function(id){ X.writeFile(id, name, mime || data.type, r.result, true); })); }; r.readAsDataURL(data); });
    return call('fileWritten', function(id){ X.writeFile(id, name, mime || 'text/plain', String(data), false); });
  };
  F.cancelVibrate = function(){ X.cancelVibrate(); };
  F.cancelAllNotifications = function(){ X.cancelAllNotifications(); };
  F.systemBrightness = function(){ return X.getScreenBrightness(); };
  F.requestPermissions = function(names){ return call('permissions', function(id){ X.requestPermissions(id, JSON.stringify(names)); }).then(function(d){ return d.results; }); };
  function box(el){ if (!el) return [0,0,0,0]; if (typeof el === 'string') el = document.querySelector(el);
    if (el && el.getBoundingClientRect) { var r = el.getBoundingClientRect(); return [Math.round(r.left), Math.round(r.top), Math.round(r.width), Math.round(r.height)]; }
    return [el.x || 0, el.y || 0, el.width || 0, el.height || 0]; }
  F.camera = {
    start: function(opts){ opts = opts || {}; var b = box(opts.element || opts.rect);
      return call('cameraPreview', function(id){ X.startCameraPreview(id, opts.facing || 'back', b[0], b[1], b[2], b[3], !!opts.behind); }); },
    stop: function(){ X.stopCameraPreview(); },
    isOpen: function(){ return X.isCameraPreviewOpen(); },
    has: function(facing){ return X.hasCamera(facing || 'back'); },
    switch: function(){ return call('cameraPreview', function(id){ X.switchCamera(id); }); },
    torch: function(on){ return X.cameraTorch(!!on); },
    capture: function(opts){ opts = opts || {}; return call('cameraCapture', function(id){ X.cameraCapture(id, opts.maxSize || 1600, opts.quality || 85, !!opts.mirror); }); }
  };
  F.scanCode = function(opts){ opts = opts || {}; return call('scan', function(id){ X.scanCode(id, JSON.stringify(opts.formats || []), opts.facing === 'front'); }); };
  F.cancelScan = function(){ X.cancelScan(); };
  F.nfc = {
    status: function(){ return X.nfcStatus(); },
    available: function(){ return X.nfcStatus() === 'ready'; },
    read: function(){ return call('nfc', function(id){ X.nfcRead(id); }); },
    write: function(records){ if (!Array.isArray(records)) records = [typeof records === 'string' ? {type: /^[a-z][a-z0-9+.-]*:/i.test(records) ? 'uri' : 'text', value: records} : records];
      return call('nfc', function(id){ X.nfcWrite(id, JSON.stringify(records)); }); },
    stop: function(){ X.nfcStop(); }
  };
  F.review = function(opts){ opts = opts || {}; return call('review', function(id){ X.requestReview(id, opts.fallbackToStore !== false); }); };
})();
"""
    }
}
