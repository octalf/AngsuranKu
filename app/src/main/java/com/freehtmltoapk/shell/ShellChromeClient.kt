package com.freehtmltoapk.shell

import android.Manifest
import android.app.AlertDialog
import android.graphics.Color
import android.net.Uri
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

internal class ShellChromeClient(private val a: MainActivity) : WebChromeClient() {
    override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean = a.run {
        val level = if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) android.util.Log.ERROR else android.util.Log.DEBUG
        android.util.Log.println(level, "FHTA-Web", "${m.message()} (${m.sourceId()}:${m.lineNumber()})")
        return@run true
    }

    override fun onProgressChanged(view: WebView, newProgress: Int) {
        a.run {
            if (config.progressBar) {
                progress.progress = newProgress
                if (newProgress >= 100) progress.visibility = View.GONE
            }
        }
    }

    override fun onReceivedTitle(view: WebView, title: String?) {
        a.run {
            if (!title.isNullOrBlank()) setTitle(title)
            chrome.onPageChanged(view.url, title, view.canGoBack())
        }
    }

    override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean = a.run {
        fileCallback?.onReceiveValue(null)
        fileCallback = callback
        launchFileChooser(params)
        return@run true
    }

    override fun onPermissionRequest(request: PermissionRequest) {
        a.run {
            // Camera/microphone only for the app's own pages, never for third-party frames or off-site pages.
            if (!originAllowed(request.origin?.toString())) { runOnUiThread { request.deny() }; return@run }
            val needed = ArrayList<String>()
            val grantable = ArrayList<String>()
            for (r in request.resources) when (r) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> if (hasDeclared(Manifest.permission.CAMERA)) { needed += Manifest.permission.CAMERA; grantable += r }
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> if (hasDeclared(Manifest.permission.RECORD_AUDIO)) { needed += Manifest.permission.RECORD_AUDIO; grantable += r }
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> grantable += r
            }
            if (grantable.isEmpty()) { runOnUiThread { request.deny() }; return@run }
            runOnUiThread {
                requestRuntime(needed.toTypedArray()) { ok -> if (ok) request.grant(grantable.toTypedArray()) else request.deny() }
            }
        }
    }

    override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
        a.run {
            val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).filter { hasDeclared(it) }
            if (perms.isEmpty() || !originAllowed(origin)) { callback.invoke(origin, false, false); return@run }
            requestRuntime(perms.toTypedArray(), anyGranted = true) { ok -> callback.invoke(origin, ok, false) }
        }
    }

    override fun onShowCustomView(view: View, cb: CustomViewCallback) {
        a.run {
            if (customView != null) { cb.onCustomViewHidden(); return@run }
            customView = view; customViewCallback = cb
            (window.decorView as ViewGroup).addView(view, ViewGroup.LayoutParams(-1, -1))
            view.setBackgroundColor(Color.BLACK)
            applySystemBars() // customView is set: both bars hidden while the video plays
        }
    }

    override fun onHideCustomView() {
        a.run {
            val v = customView ?: return@run
            (window.decorView as ViewGroup).removeView(v)
            customView = null
            customViewCallback?.onCustomViewHidden(); customViewCallback = null
            applySystemBars() // back to the app's own mode (also one the page set with FreeApp.fullscreen)
        }
    }

    override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean = a.run {
        // window.open / target=_blank: load internal links in place, open others externally.
        if (!isUserGesture) return@run false // popups on a timer (ads) are dropped
        val popup = runCatching { WebView(this) }.getOrNull() ?: return@run false
        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (!webViewDead && (uri.scheme == "http" || uri.scheme == "https") && isInternal(uri)) webView.loadUrl(uri.toString())
                else if (request.isForMainFrame && request.hasGesture()) openExternal(uri.toString())
                v.destroy(); return true
            }
            // A popup's renderer dying must not take the app down either.
            override fun onRenderProcessGone(v: WebView, detail: android.webkit.RenderProcessGoneDetail?): Boolean { runCatching { v.destroy() }; return true }
        }
        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView) { runCatching { window.destroy() } }
        }
        (resultMsg.obj as WebView.WebViewTransport).webView = popup
        resultMsg.sendToTarget()
        return@run true
    }

    override fun onJsAlert(view: WebView, url: String?, message: String?, result: android.webkit.JsResult): Boolean = a.run {
        if (isFinishing || isDestroyed) { result.cancel(); return@run true }
        AlertDialog.Builder(this).setMessage(message).setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }.show()
        return@run true
    }

    override fun onJsConfirm(view: WebView, url: String?, message: String?, result: android.webkit.JsResult): Boolean = a.run {
        if (isFinishing || isDestroyed) { result.cancel(); return@run true }
        AlertDialog.Builder(this).setMessage(message).setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }.show()
        return@run true
    }

    override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: android.webkit.JsPromptResult): Boolean = a.run {
        if (isFinishing || isDestroyed) { result.cancel(); return@run true }
        val input = android.widget.EditText(this).apply { setText(defaultValue) }
        AlertDialog.Builder(this).setMessage(message).setView(input).setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }.show()
        return@run true
    }
}
