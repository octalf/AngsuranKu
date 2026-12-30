package com.freehtmltoapk.shell

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.json.JSONArray
import org.json.JSONObject
import java.util.EnumMap
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen native QR / barcode scanner: live Camera2 preview, viewfinder, torch and lens
 * switch, ZXing decoding off the UI thread. Result: window event "fhta:scan" {id, ok, text, format}.
 */
class CodeScanner(private val activity: MainActivity) {

    private var overlay: FrameLayout? = null
    private var camera: CameraLayer? = null
    @Volatile private var requestId: String? = null
    @Volatile private var done = false
    @Volatile private var decoding = false
    private var reader = MultiFormatReader()
    /** ZXing (TRY_HARDER + rotated retry) runs here, never on the camera thread. One per scan; shut down in finish(). */
    @Volatile private var worker: java.util.concurrent.ExecutorService? = null
    /** Size of the view the preview is centre-cropped into, so decoding can be limited to the viewfinder. */
    @Volatile private var viewW = 0
    @Volatile private var viewH = 0
    private var frames = 0

    val isOpen get() = overlay != null

    fun start(id: String, formatsJson: String, preferFront: Boolean) {
        if (overlay != null) finish(JSONObject().put("ok", false).put("error", "replaced"))
        done = false
        requestId = id
        done = false
        decoding = false
        frames = 0
        reader = MultiFormatReader().apply { setHints(hints(formatsJson)) } // fresh: an old decode may still be running
        worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "fhta-zxing").apply { isDaemon = true } }

        val host = activity.window.decorView as ViewGroup
        viewW = host.width; viewH = host.height
        val root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK); isClickable = true }
        host.addView(root, ViewGroup.LayoutParams(-1, -1))
        overlay = root

        val cam = CameraLayer(activity)
        camera = cam
        cam.onLost = { reason -> if (requestId == id) finish(JSONObject().put("ok", false).put("error", reason)) }
        cam.open(root, preferFront, 0, 0, 0, 0, object : CameraLayer.FrameListener {
            override fun onFrame(y: ByteArray, width: Int, height: Int, rowStride: Int) = decode(id, y, width, height, rowStride)
        }, scanIntervalMs = 120) { ok, err ->
            if (!ok) finish(JSONObject().put("ok", false).put("error", err ?: "camera_failed"))
            else addChrome(root)
        }
    }

    private fun addChrome(root: FrameLayout) {
        root.addView(Viewfinder(), FrameLayout.LayoutParams(-1, -1))
        root.post { if (root.width > 0 && root.height > 0) { viewW = root.width; viewH = root.height } }
        // Keep the buttons clear of the notch / status bar and the navigation bar.
        @Suppress("DEPRECATION") val insets = activity.window.decorView.rootWindowInsets
        @Suppress("DEPRECATION") val top = insets?.systemWindowInsetTop ?: 0
        @Suppress("DEPRECATION") val bottom = insets?.systemWindowInsetBottom ?: 0
        fun button(text: String, gravity: Int, onClick: () -> Unit) = TextView(activity).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Color.argb(140, 0, 0, 0)) }
            setOnClickListener { onClick() }
            root.addView(this, FrameLayout.LayoutParams(-2, -2, gravity).apply { setMargins(dp(20), top + dp(16), dp(20), bottom + dp(16)) })
        }
        button("✕", Gravity.TOP or Gravity.START) { finish(JSONObject().put("ok", false).put("error", "cancelled")) }
        var torch = false
        button("🔦", Gravity.TOP or Gravity.END) { torch = !torch; camera?.setTorch(torch) }
        TextView(activity).apply {
            text = ScannerText.hint()
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            root.addView(this, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = bottom + dp(96) })
        }
    }

    /** Camera thread: hands a copy of the frame to the worker unless it is still busy with the last one. */
    private fun decode(id: String, y: ByteArray, width: Int, height: Int, rowStride: Int) {
        if (done || decoding) return
        val w = worker ?: return
        decoding = true
        val frame = y.copyOf() // the camera layer reuses its buffer
        val r = reader
        val tryRotated = frames++ % 2 == 0 // the rotated retry doubles the work: only every other frame
        val vw = viewW; val vh = viewH
        try {
            w.execute {
                try {
                    val result = if (done || requestId != id) null else LumaDecoder.decode(r, frame, width, height, rowStride, vw, vh, tryRotated)
                    if (result != null && !done && requestId == id) {
                        done = true
                        activity.runOnUiThread {
                            if (requestId != id) return@runOnUiThread // a newer scan replaced this one
                            activity.webView.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM.takeIf { android.os.Build.VERSION.SDK_INT >= 30 } ?: android.view.HapticFeedbackConstants.LONG_PRESS)
                            finish(JSONObject().put("ok", true).put("text", result.text).put("format", result.barcodeFormat.name))
                        }
                    }
                } finally { decoding = false }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) { decoding = false }
    }

    fun finish(detail: JSONObject) {
        val id = requestId
        done = true
        camera?.close(); camera = null
        worker?.shutdownNow(); worker = null; decoding = false
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }; overlay = null
        requestId = null
        if (id != null) activity.dispatchEvent("fhta:scan", detail.put("id", id))
    }

    private fun hints(formatsJson: String): Map<DecodeHintType, Any> {
        val formats = runCatching { JSONArray(formatsJson) }.getOrNull()?.let { a ->
            (0 until a.length()).mapNotNull { runCatching { BarcodeFormat.valueOf(a.getString(it).uppercase()) }.getOrNull() }
        }.orEmpty()
        return EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
            put(DecodeHintType.TRY_HARDER, true)
            if (formats.isNotEmpty()) put(DecodeHintType.POSSIBLE_FORMATS, formats)
        }
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    /** Dimmed screen with a clear rounded square and corner marks. */
    private inner class Viewfinder : View(activity) {
        private val dim = Paint().apply { color = Color.argb(150, 0, 0, 0) }
        private val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(4).toFloat(); strokeCap = Paint.Cap.ROUND }
        init { setLayerType(LAYER_TYPE_HARDWARE, null) }
        override fun onDraw(c: Canvas) {
            val side = minOf(width, height) * 0.68f
            val r = RectF((width - side) / 2, (height - side) / 2.4f, (width + side) / 2, (height - side) / 2.4f + side)
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
            val radius = dp(20).toFloat()
            c.drawRoundRect(r, radius, radius, clear)
            // Rounded L-shaped corner brackets that follow the cut-out's radius.
            val l = dp(26).toFloat()
            val d = radius * 2
            val path = android.graphics.Path().apply {
                moveTo(r.left, r.top + radius + l); lineTo(r.left, r.top + radius)
                arcTo(RectF(r.left, r.top, r.left + d, r.top + d), 180f, 90f); lineTo(r.left + radius + l, r.top)
                moveTo(r.right - radius - l, r.top); lineTo(r.right - radius, r.top)
                arcTo(RectF(r.right - d, r.top, r.right, r.top + d), 270f, 90f); lineTo(r.right, r.top + radius + l)
                moveTo(r.right, r.bottom - radius - l); lineTo(r.right, r.bottom - radius)
                arcTo(RectF(r.right - d, r.bottom - d, r.right, r.bottom), 0f, 90f); lineTo(r.right - radius - l, r.bottom)
                moveTo(r.left + radius + l, r.bottom); lineTo(r.left + radius, r.bottom)
                arcTo(RectF(r.left, r.bottom - d, r.left + d, r.bottom), 90f, 90f); lineTo(r.left, r.bottom - radius - l)
            }
            c.drawPath(path, corner)
        }
    }
}

/** Decodes a camera Y (luminance) plane; pure JVM so it is unit-tested on the desktop. */
object LumaDecoder {
    /** Geometry of CodeScanner.Viewfinder: side as a fraction of the view's short side, and top = (viewH - side) / FINDER_TOP_DIV. */
    private const val FINDER_SIDE = 0.68f
    private const val FINDER_TOP_DIV = 2.4f
    private const val MARGIN = 0.08f

    /** Whole frame, with the rotated retry. */
    fun decode(reader: MultiFormatReader, y: ByteArray, width: Int, height: Int, rowStride: Int): com.google.zxing.Result? =
        decode(reader, y, width, height, rowStride, 0, 0, true)

    /**
     * [viewW]/[viewH] (0 = unknown) is the size of the view the frame is centre-cropped into; decoding is then
     * limited to the viewfinder area. [tryRotated] enables the slower rotated retry for 1D codes.
     */
    fun decode(reader: MultiFormatReader, y: ByteArray, width: Int, height: Int, rowStride: Int, viewW: Int, viewH: Int, tryRotated: Boolean): com.google.zxing.Result? {
        val c = cropRect(width, height, viewW, viewH)
        val left = c[0]; val top = c[1]; val cw = c[2]; val ch = c[3]
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(y, rowStride, height, left, top, cw, ch, false))))
        } catch (e: Exception) {
            // 1D barcodes held upright in a portrait UI arrive rotated in the sensor frame: retry rotated.
            if (!tryRotated) null else try {
                val rotated = ByteArray(cw * ch)
                for (row in 0 until ch) for (col in 0 until cw) rotated[col * ch + (ch - 1 - row)] = y[(top + row) * rowStride + left + col]
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(rotated, ch, cw, 0, 0, ch, cw, false))))
            } catch (e2: Exception) { null }
        } finally { reader.reset() }
    }

    /**
     * Viewfinder area in frame pixels as [left, top, width, height]; the whole frame when the view size is unknown.
     * The frame may be shown rotated either way or flipped, so the mirrored position is covered as well.
     */
    fun cropRect(width: Int, height: Int, viewW: Int, viewH: Int): IntArray {
        if (viewW <= 0 || viewH <= 0 || width <= 0 || height <= 0) return intArrayOf(0, 0, width, height)
        val rotated = (width > height) != (viewW > viewH) // landscape sensor frame in a portrait view
        val cw = (if (rotated) height else width).toFloat(); val ch = (if (rotated) width else height).toFloat() // as shown in the view
        val scale = max(viewW / cw, viewH / ch) // centre crop, as CameraLayer.transform
        val side = min(viewW, viewH) * FINDER_SIDE
        val m = side * MARGIN
        val l = (viewW - side) / 2f; val t = (viewH - side) / FINDER_TOP_DIV
        // View -> shown-content coordinates (both centred).
        val cl = (l - m - viewW / 2f) / scale + cw / 2f; val cr = (l + side + m - viewW / 2f) / scale + cw / 2f
        val ct = (t - m - viewH / 2f) / scale + ch / 2f; val cb = (t + side + m - viewH / 2f) / scale + ch / 2f
        val x0 = min(cl, cw - cr); val x1 = max(cr, cw - cl)
        val y0 = min(ct, ch - cb); val y1 = max(cb, ch - ct)
        val fx0 = if (rotated) y0 else x0; val fx1 = if (rotated) y1 else x1
        val fy0 = if (rotated) x0 else y0; val fy1 = if (rotated) x1 else y1
        val left = fx0.toInt().coerceIn(0, width - 1); val top = fy0.toInt().coerceIn(0, height - 1)
        val right = ceil(fx1).toInt().coerceIn(left + 1, width); val bottom = ceil(fy1).toInt().coerceIn(top + 1, height)
        return intArrayOf(left, top, right - left, bottom - top)
    }
}

/** Scanner hint in the device language. */
object ScannerText {
    fun hint(): String = when (java.util.Locale.getDefault().language) {
        "hi" -> "कोड को फ्रेम के अंदर रखें"
        "ta" -> "குறியீட்டை சட்டத்துக்குள் வைக்கவும்"
        "es" -> "Coloca el código dentro del marco"
        "pt" -> "Posicione o código dentro da moldura"
        "in", "id" -> "Arahkan kode ke dalam bingkai"
        "ar" -> "ضع الرمز داخل الإطار"
        "fr" -> "Placez le code dans le cadre"
        "de" -> "Code in den Rahmen halten"
        "tr" -> "Kodu çerçevenin içine getirin"
        "ru" -> "Поместите код в рамку"
        "zh" -> "将码放入框内"
        "ja" -> "コードを枠内に合わせてください"
        "bn" -> "কোডটি ফ্রেমের ভিতরে রাখুন"
        else -> "Point the camera at a QR code or barcode"
    }
}
