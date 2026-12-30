package com.freehtmltoapk.shell

import android.content.Context
import android.Manifest
import android.app.DownloadManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.Toast
import org.json.JSONObject
import java.io.FileNotFoundException
import com.freehtmltoapk.shell.ShellStrings as S

internal fun MainActivity.handleDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
    // Not URLUtil.guessFileName: it turns "app.apk" served as octet-stream into "app.bin".
    val name = DownloadNames.fileName(url, contentDisposition, mimeType, ::extForMime, ::mimeForExt)
    when {
        url.startsWith("blob:") -> {
            val js = """(async function(){try{const r=await fetch(${JSONObject.quote(url)});const b=await r.blob();
const fr=new FileReader();fr.onload=function(){AndroidApp.saveBase64File(${JSONObject.quote(name)}, b.type||${JSONObject.quote(mimeType ?: "")}, fr.result)};fr.readAsDataURL(b);}catch(e){AndroidApp.toast('Download failed: '+e)}})();"""
            if (config.jsBridge) webView.evaluateJavascript(js, null)
            else Toast.makeText(this, "Enable the JavaScript bridge to save generated files", Toast.LENGTH_LONG).show()
        }
        url.startsWith("data:") -> {
            val mime = url.substringAfter("data:").substringBefore(';').substringBefore(',').ifBlank { "application/octet-stream" }
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            val fileName = if (ext != null && !name.endsWith(".$ext")) name.substringBeforeLast('.') + ".$ext" else name
            // Decoding up to 48 MB of base64 and writing it froze the screen on the UI thread (ANR): a worker
            // thread does it, and the toast and event come back on the UI thread.
            Thread {
                val where = try {
                    val bytes = if (url.substringBefore(',').endsWith(";base64")) NativeBridge.decodeBase64(url)
                    else Uri.decode(url.substringAfter(',')).toByteArray()
                    NativeBridge.saveToDownloads(this, fileName, mime, bytes)
                } catch (e: Throwable) { null } // OutOfMemoryError included
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, if (where != null) S.get(S.K.SAVED) + ": $where" else S.get(S.K.SAVE_FAILED), Toast.LENGTH_SHORT).show()
                    dispatchEvent("fhta:saved", JSONObject().put("name", fileName).put("ok", where != null).put("location", where ?: ""))
                }
            }.start()
        }
        else -> downloadUrl(url, name, userAgent, mimeType)
    }
}

internal fun MainActivity.extForMime(mime: String): String? = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
internal fun MainActivity.mimeForExt(ext: String): String? = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)

internal fun MainActivity.downloadUrl(url: String, fileName: String, userAgent: String? = null, mimeType: String? = null) {
    val name = DownloadNames.sanitize(fileName.ifBlank { DownloadNames.fileName(url, null, mimeType, ::extForMime, ::mimeForExt) }).take(120)
    // The asset origin is virtual: DownloadManager cannot fetch it, so bundled files are copied straight to Downloads.
    if (url.startsWith(ShellConfig.ASSET_ORIGIN + "/")) { saveBundledAsset(url, name, mimeType); return }
    // Android 7-9: the public Downloads folder needs WRITE_EXTERNAL_STORAGE at runtime. Ask when the
    // app declares it; otherwise (or if refused) save into the app's own download folder instead of
    // bouncing to the browser, which would lose the login cookies.
    if (Build.VERSION.SDK_INT < 29) {
        val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (hasDeclared(perm) && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestRuntime(arrayOf(perm)) { ok -> enqueueDownload(url, name, userAgent, mimeType, publicDir = ok) }
            return
        }
        enqueueDownload(url, name, userAgent, mimeType, publicDir = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED)
        return
    }
    enqueueDownload(url, name, userAgent, mimeType, publicDir = true)
}

/** See [LanDownload]: streamed straight into Downloads, so a film never has to fit in memory. */
internal fun MainActivity.downloadFromLan(url: String, name: String, userAgent: String?, mimeType: String?, publicDir: Boolean) {
    val agent = userAgent ?: webView.settings.userAgentString
    Toast.makeText(this, S.get(S.K.DOWNLOADING) + " $name…", Toast.LENGTH_SHORT).show()
    val app = applicationContext
    Thread {
        val where = try {
            val c = LanDownload.open(url, agent) { CookieManager.getInstance().getCookie(it) }
            try {
                NativeBridge.saveStream(app, name, DownloadNames.mimeFor(name, mimeType, ::mimeForExt), publicDir) { out -> c.inputStream.use { it.copyTo(out, 64 * 1024) } }
            } finally { c.disconnect() }
        } catch (e: Exception) { android.util.Log.w("FHTA", "local download failed: ${e.message}"); null }
        runOnUiThread {
            Toast.makeText(app, if (where != null) S.get(S.K.SAVED) + ": $where" else S.get(S.K.SAVE_FAILED) + ": $name", Toast.LENGTH_LONG).show()
            if (!isFinishing && !isDestroyed) dispatchEvent("fhta:saved", JSONObject().put("name", name).put("ok", where != null).put("location", where ?: ""))
        }
    }.start()
}

internal fun MainActivity.enqueueDownload(url: String, name: String, userAgent: String?, mimeType: String?, publicDir: Boolean) {
    if (LanDownload.isLocalUrl(url) && hasDeclared(Manifest.permission.ACCESS_NETWORK_STATE) && LanDownload.withoutInternet(this)) {
        downloadFromLan(url, name, userAgent, mimeType, publicDir)
        return
    }
    run {
        try {
            val req = DownloadManager.Request(Uri.parse(url))
                .setMimeType(DownloadNames.mimeFor(name, mimeType, ::mimeForExt))
                .addRequestHeader("User-Agent", userAgent ?: webView.settings.userAgentString)
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .apply {
                    if (publicDir) setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                    else setDestinationInExternalFilesDir(this@enqueueDownload, Environment.DIRECTORY_DOWNLOADS, name)
                }
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            Toast.makeText(this, S.get(S.K.DOWNLOADING) + " $name…", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            openExternal(url)
        }
    }
}

internal fun MainActivity.saveBundledAsset(url: String, name: String, mimeType: String?) = Thread {
    val path = Uri.decode(Uri.parse(url).path ?: "").trimStart('/')
    val mime = mimeType?.takeIf { it.isNotBlank() } ?: shellAssets.mimeFor(path)
    val where = runCatching {
        if (path.contains("..")) throw FileNotFoundException(path)
        (shellAssets.openAsset("www/$path") ?: throw FileNotFoundException(path)).use { NativeBridge.saveToDownloads(this, name, mime, it.readBytes()) }
    }.getOrNull()
    runOnUiThread {
        if (!isFinishing) Toast.makeText(this, if (where != null) S.get(S.K.SAVED) + ": $where" else S.get(S.K.SAVE_FAILED), Toast.LENGTH_SHORT).show()
        dispatchEvent("fhta:saved", JSONObject().put("name", name).put("ok", where != null).put("location", where ?: ""))
    }
}.start()
