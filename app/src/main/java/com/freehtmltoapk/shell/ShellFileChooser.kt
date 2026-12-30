package com.freehtmltoapk.shell

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import java.io.File

internal fun MainActivity.launchFileChooser(params: WebChromeClient.FileChooserParams) {
    val accept = params.acceptTypes.filter { it.isNotBlank() }.flatMap { it.split(',') }.map { it.trim() }
    val mimes = accept.map { if (it.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1)) ?: "*/*" else it }
    val wantsImage = mimes.isEmpty() || mimes.any { it.startsWith("image/") || it == "*/*" }
    val wantsVideo = mimes.any { it.startsWith("video/") }
    val pick = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
    pick.type = if (mimes.size == 1) mimes[0] else "*/*"
    if (mimes.size > 1) pick.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
    if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)

    val extras = ArrayList<Intent>()
    cameraOutput = null
    if (hasDeclared(Manifest.permission.CAMERA) && (wantsImage || wantsVideo)) {
        val ext = if (wantsVideo && !wantsImage) "mp4" else "jpg"
        val f = File(FilesProvider.sharedDir(this), "capture_${System.currentTimeMillis()}.$ext")
        val out = FilesProvider.uriFor(this, f)
        val action = if (ext == "mp4") MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE
        val cam = Intent(action).putExtra(MediaStore.EXTRA_OUTPUT, out)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        cam.clipData = android.content.ClipData.newRawUri("", out)
        if (cam.resolveActivity(packageManager) != null) { extras += cam; cameraOutput = out }
    }
    val chooser = Intent.createChooser(pick, "Choose file")
    if (extras.isNotEmpty()) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extras.toTypedArray())

    val go = {
        try { startActivityForResult(if (params.isCaptureEnabled && extras.isNotEmpty()) extras[0] else chooser, MainActivity.REQ_FILE) }
        catch (e: Exception) { fileCallback?.onReceiveValue(null); fileCallback = null }
    }
    if (cameraOutput != null && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
        requestRuntime(arrayOf(Manifest.permission.CAMERA)) { ok ->
            if (!ok) { chooser.removeExtra(Intent.EXTRA_INITIAL_INTENTS); extras.clear(); cameraOutput = null }
            go()
        }
    } else go()
}
