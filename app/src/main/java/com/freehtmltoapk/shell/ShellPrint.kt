package com.freehtmltoapk.shell

import android.content.ActivityNotFoundException
import android.content.Context
import android.print.PrintAttributes
import android.print.PrintManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

/**
 * Printing (window.print / FreeApp.print), from support reports 2026-11 ("it only prints a blank page", three people):
 *
 *  - Paper gets the colours the screen shows. Chromium leaves backgrounds out when printing, so a dark app (light text
 *    on a dark background) printed light text on white paper: a page that looks blank. [COLORS_JS] adds a print
 *    stylesheet with print-color-adjust: exact before every print.
 *  - A document built only for printing — a receipt written into window.open('') or a hidden iframe, then that
 *    window's print() — never reached Android: a popup or frame window's own print() does nothing in a WebView.
 *    The page script (NativeBridge.JS) sends that document here instead, and it is printed from a WebView of its
 *    own that loads the app's files the way the app does.
 */
internal class ShellPrint(private val a: MainActivity) {

    /** Kept until the next print: the print framework still reads from it after print() returns. */
    private var document: WebView? = null

    fun printWebView(view: WebView, name: String) {
        val pm = a.getSystemService(Context.PRINT_SERVICE) as PrintManager
        try {
            pm.print(name, view.createPrintDocumentAdapter(name), PrintAttributes.Builder().build())
        } catch (e: ActivityNotFoundException) { // the phone's print service is missing or turned off: say so, never close the app
            Toast.makeText(a, ShellStrings.get(ShellStrings.K.NO_PRINT), Toast.LENGTH_LONG).show()
        }
    }

    /** Prints the page itself, with its screen colours. */
    fun printPage(view: WebView, name: String) {
        view.evaluateJavascript(COLORS_JS) { if (!a.isFinishing && !a.isDestroyed) printWebView(view, name) }
    }

    /** Prints [html], a document a page built for printing, resolved against [baseUrl] (the page's own address). */
    fun printDocument(html: String, baseUrl: String?, name: String) {
        document?.let { runCatching { it.destroy() } }
        val w = WebView(a)
        // The document arrives already built; its scripts must not run again (a receipt page that prints itself
        // would print once more).
        w.settings.javaScriptEnabled = false
        w.webViewClient = object : WebViewClient() {
            private var printed = false
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = a.shellAssets.serveAsset(request.url)
            override fun onPageFinished(view: WebView, url: String?) {
                if (printed || a.isFinishing || a.isDestroyed) return
                printed = true
                printWebView(view, name)
            }
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                runCatching { view.destroy() }; if (document === view) document = null; return true
            }
        }
        document = w
        w.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
    }

    companion object {
        const val COLORS_CSS = "@media print{*{-webkit-print-color-adjust:exact !important;print-color-adjust:exact !important}}"

        /** Adds [COLORS_CSS] to the page once. */
        const val COLORS_JS = "(function(d){if(d.getElementById('__fhtaPrintColors'))return;var s=d.createElement('style');" +
            "s.id='__fhtaPrintColors';s.textContent='$COLORS_CSS';(d.head||d.documentElement).appendChild(s);})(document)"

        /** Print job names are shown to the user (print queue, saved PDF): never blank. */
        fun jobName(title: String?): String = title?.trim().orEmpty().take(80).ifBlank { "Document" }
    }
}
