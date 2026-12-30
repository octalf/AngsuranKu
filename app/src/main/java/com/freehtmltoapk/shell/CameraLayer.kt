package com.freehtmltoapk.shell

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.max

/**
 * Native camera on Camera2 (framework only — no CameraX, so generated apps stay small).
 * Drives a TextureView placed over (or under) the WebView, takes JPEG stills with the right
 * orientation for either lens, and can stream luminance frames to a decoder (QR/barcode).
 *
 * Every open() starts a new "generation"; callbacks from an older generation (a quick lens
 * switch, Back, pause) are ignored and close whatever they opened, so a late onOpened can never
 * leave the camera busy or touch a closed device.
 */
class CameraLayer(private val activity: MainActivity) {

    interface FrameListener { fun onFrame(y: ByteArray, width: Int, height: Int, rowStride: Int) }

    /** A captured photo as a JPEG data URL plus its final pixel size. */
    class Shot(val dataUrl: String, val width: Int, val height: Int)

    private val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val lock = Any()
    @Volatile private var generation = 0
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var texture: TextureView? = null
    private var stillReader: ImageReader? = null
    private var frameReader: ImageReader? = null
    private var previewSize = Size(1280, 720)
    private var stillSize = Size(2048, 1536)
    private var sensorOrientation = 90
    private var hasFlash = false
    private var front = false
    private var cameraId: String? = null
    @Volatile private var frameListener: FrameListener? = null
    @Volatile private var frameIntervalMs = 0L
    @Volatile private var lastFrameAt = 0L
    private var frameBuffer: ByteArray? = null
    @Volatile private var torchOn = false
    @Volatile private var capturing = false
    private var captureTimeout: Runnable? = null
    private var deviceRotation = 0
    private var orientationListener: OrientationEventListener? = null
    /** Called on the UI thread when the camera is lost after opening (another app took it, error). */
    var onLost: ((String) -> Unit)? = null
    var container: ViewGroup? = null
        private set
    val isOpen get() = device != null
    val isFront get() = front

    fun hasLens(facingFront: Boolean): Boolean = findCamera(facingFront) != null

    private fun findCamera(facingFront: Boolean): String? = runCatching {
        manager.cameraIdList.firstOrNull {
            val f = manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)
            f == if (facingFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        }
    }.getOrNull()

    /**
     * Opens the camera into [host] at the given frame (pixels relative to host; full size when
     * w/h <= 0). [scan] receives Y planes at most every [scanIntervalMs]. [capture] adds the JPEG
     * still output (off by default for a scanner, so its session stays lean). UI thread only.
     */
    @SuppressLint("MissingPermission")
    fun open(host: ViewGroup, facingFront: Boolean, x: Int, y: Int, w: Int, h: Int, scan: FrameListener?, index: Int = -1,
             scanIntervalMs: Long = 0, capture: Boolean = scan == null, onReady: (Boolean, String?) -> Unit) {
        close()
        val gen = ++generation
        val done = onceOnUi(gen, onReady)
        val id = findCamera(facingFront) ?: findCamera(!facingFront) ?: run { done(false, "no_camera"); return }
        val chars = try { manager.getCameraCharacteristics(id) } catch (e: Exception) { done(false, e.javaClass.simpleName); return }
        cameraId = id
        front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: run { done(false, "no_config"); return }
        previewSize = choose(map.getOutputSizes(SurfaceTexture::class.java), 1280, 720)
        stillSize = choose(map.getOutputSizes(ImageFormat.JPEG), 2048, 1536)

        val t = HandlerThread("fhta-camera").also { it.start() }
        thread = t
        val hd = Handler(t.looper)
        handler = hd
        if (capture) stillReader = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2)
        frameListener = scan
        frameIntervalMs = scanIntervalMs
        if (scan != null) {
            val scanSize = choose(map.getOutputSizes(ImageFormat.YUV_420_888), 1280, 720)
            frameReader = ImageReader.newInstance(scanSize.width, scanSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    try {
                        val now = SystemClock.elapsedRealtime()
                        val l = frameListener
                        // Throttle before copying: a 1 MB copy per frame at 30 fps is wasted work.
                        if (l != null && now - lastFrameAt >= frameIntervalMs) {
                            lastFrameAt = now
                            val plane = img.planes[0]
                            val buf = plane.buffer
                            val need = buf.remaining()
                            val bytes = frameBuffer?.takeIf { it.size == need } ?: ByteArray(need).also { frameBuffer = it }
                            buf.get(bytes)
                            l.onFrame(bytes, img.width, img.height, plane.rowStride)
                        }
                    } catch (_: Exception) {
                    } finally { img.close() }
                }, hd)
            }
        }

        val frame = FrameLayout(activity).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val tv = TextureView(activity)
        frame.addView(tv, FrameLayout.LayoutParams(-1, -1))
        val lp = if (w > 0 && h > 0) FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y } else FrameLayout.LayoutParams(-1, -1)
        host.addView(frame, index, lp)
        container = frame
        texture = tv
        startOrientation()

        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) = start(gen, st, width, height, done)
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = transform(width, height)
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        // A 180° flip keeps the view size, so no size-changed callback: re-apply the transform on layout.
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (tv.isAvailable) transform(tv.width, tv.height) }
    }

    /** Wraps the callback so it runs at most once, on the UI thread, and only for the live generation. */
    private fun onceOnUi(gen: Int, cb: (Boolean, String?) -> Unit): (Boolean, String?) -> Unit {
        var fired = false
        return { ok, err ->
            activity.runOnUiThread {
                if (!fired && gen == generation) { fired = true; cb(ok, err) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun start(gen: Int, st: SurfaceTexture, viewW: Int, viewH: Int, done: (Boolean, String?) -> Unit) {
        if (gen != generation) return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        transform(viewW, viewH)
        val id = cameraId ?: return
        val hd = handler ?: return
        val preview = Surface(st)
        previewSurface = preview
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    synchronized(lock) {
                        if (gen != generation) { runCatching { cam.close() }; return }
                        device = cam
                    }
                    try {
                        val targets = listOfNotNull(preview, stillReader?.surface, frameReader?.surface)
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                synchronized(lock) {
                                    if (gen != generation) { runCatching { s.close() }; return }
                                    session = s
                                }
                                if (repeat(cam, s)) done(true, null) else done(false, "preview_failed")
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) = done(false, "configure_failed")
                        }, hd)
                    } catch (e: Exception) { done(false, e.javaClass.simpleName) }
                }
                override fun onDisconnected(cam: CameraDevice) = lost(gen, cam, "camera_disconnected", done)
                override fun onError(cam: CameraDevice, error: Int) = lost(gen, cam, "camera_error_$error", done)
            }, hd)
        } catch (e: Exception) {
            done(false, e.javaClass.simpleName)
        }
    }

    private fun lost(gen: Int, cam: CameraDevice, reason: String, done: (Boolean, String?) -> Unit) {
        runCatching { cam.close() }
        val wasOpen: Boolean
        synchronized(lock) {
            if (gen != generation) return
            wasOpen = session != null
            if (device === cam) device = null
        }
        // Before the preview started this is an open failure; afterwards the page must be told.
        if (!wasOpen) done(false, reason)
        else activity.runOnUiThread { if (gen == generation) { close(); onLost?.invoke(reason) } }
    }

    /** (Re)starts the repeating preview request with the current torch state. */
    private fun repeat(cam: CameraDevice, s: CameraCaptureSession): Boolean = runCatching {
        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            previewSurface?.let { addTarget(it) }
            frameReader?.let { addTarget(it.surface) }
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.FLASH_MODE, if (torchOn && !front) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        }
        s.setRepeatingRequest(req.build(), null, handler); true
    }.getOrDefault(false)

    /** Rotates/scales the preview so it fills the view without distortion ("center crop"). */
    private fun transform(viewW: Int, viewH: Int) {
        val tv = texture ?: return
        if (viewW == 0 || viewH == 0) return
        val rotation = displayRotation()
        val matrix = Matrix()
        val view = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
        // Size of the preview as it appears in the device's natural orientation: a 90°/270° sensor
        // (most phones) delivers a buffer rotated relative to the display, a 0°/180° one does not.
        val swapped = sensorOrientation == 90 || sensorOrientation == 270
        val bufW = (if (swapped) previewSize.height else previewSize.width).toFloat()
        val bufH = (if (swapped) previewSize.width else previewSize.height).toFloat()
        val buffer = RectF(0f, 0f, bufW, bufH)
        val cx = view.centerX(); val cy = view.centerY()
        if (rotation == 90 || rotation == 270) {
            buffer.offset(cx - buffer.centerX(), cy - buffer.centerY())
            matrix.setRectToRect(view, buffer, Matrix.ScaleToFit.FILL)
            val scale = max(viewH.toFloat() / bufW, viewW.toFloat() / bufH)
            matrix.postScale(scale, scale, cx, cy)
            matrix.postRotate((rotation - 180).toFloat(), cx, cy)
        } else {
            val scale = max(viewW.toFloat() / bufW, viewH.toFloat() / bufH)
            val sx = bufW * scale / viewW
            val sy = bufH * scale / viewH
            matrix.setScale(sx, sy, cx, cy)
            if (rotation == 180) matrix.postRotate(180f, cx, cy)
        }
        tv.setTransform(matrix)
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = when (activity.windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
    }

    /** Tracks how the phone is physically held, so photos are upright even when the app is locked to portrait. */
    private fun startOrientation() {
        orientationListener?.disable()
        orientationListener = object : OrientationEventListener(activity) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) deviceRotation = ((o + 45) / 90 * 90) % 360
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
    }

    /** Captures a JPEG still; returns a data URL downscaled to [maxSize]. One capture at a time. */
    fun capture(maxSize: Int, quality: Int, mirror: Boolean, done: (Shot?, String?) -> Unit) {
        val cam = device; val s = session; val hd = handler
        if (cam == null || s == null || hd == null) { done(null, "not_open"); return }
        val reader = stillReader ?: run { done(null, "capture_unavailable"); return } // opened with capture = false
        if (capturing) { done(null, "busy"); return }
        capturing = true
        val gen = generation
        // Drop any image left from an earlier shot so it is not handed back as this one.
        while (true) { val stale = runCatching { reader.acquireLatestImage() }.getOrNull() ?: break; stale.close() }
        // The HAL can silently never deliver (lost device, failed AF); the page must not wait forever.
        val timeout = Runnable {
            if (gen == generation && capturing) { capturing = false; done(null, "capture_timeout") }
        }
        captureTimeout = timeout
        hd.postDelayed(timeout, CAPTURE_TIMEOUT_MS)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            if (gen != generation || !capturing) { img.close(); return@setOnImageAvailableListener } // timed out or closed
            hd.removeCallbacks(timeout)
            val bytes = try { val b = img.planes[0].buffer; ByteArray(b.remaining()).also { b.get(it) } } finally { img.close() }
            Thread {
                try { done(encode(bytes, maxSize, quality, mirror), null) } catch (e: Throwable) { done(null, e.javaClass.simpleName) }
                finally { capturing = false }
            }.start()
        }, hd)
        try {
            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                set(CaptureRequest.JPEG_QUALITY, quality.coerceIn(40, 100).toByte())
                // Keep the torch lit through the still, otherwise it blinks off for the photo.
                if (torchOn && !front) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }
            s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    if (gen == generation && capturing) { hd.removeCallbacks(timeout); capturing = false; done(null, "capture_failed") }
                }
            }, hd)
        } catch (e: Exception) { hd.removeCallbacks(timeout); capturing = false; done(null, e.javaClass.simpleName) }
    }

    private fun jpegOrientation(): Int {
        // Physical device orientation (not the display's), so a portrait-locked app still gets upright landscape shots.
        val d = deviceRotation
        return if (front) (sensorOrientation - d + 360) % 360 else (sensorOrientation + d) % 360
    }

    private fun encode(jpeg: ByteArray, maxSize: Int, quality: Int, mirror: Boolean): Shot {
        val src = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: error("decode_failed")
        val limit = if (maxSize > 0) maxSize else 1600
        val scale = minOf(1f, limit.toFloat() / maxOf(src.width, src.height))
        // Some HALs honour JPEG_ORIENTATION only as an EXIF tag, which BitmapFactory ignores.
        val exif = runCatching {
            android.media.ExifInterface(java.io.ByteArrayInputStream(jpeg)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
        }.getOrDefault(1)
        val m = Matrix().apply {
            postScale(scale, scale)
            when (exif) { 6 -> postRotate(90f); 3 -> postRotate(180f); 8 -> postRotate(270f) }
            if (front && mirror) postScale(-1f, 1f) // match the mirrored selfie preview when asked
        }
        val bmp = if (m.isIdentity) src else android.graphics.Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 100), out)
        return Shot("data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP), bmp.width, bmp.height)
    }

    /** Torch on/off for the running back camera; false when unavailable. Safe from any thread. */
    fun setTorch(on: Boolean): Boolean {
        if (front || !hasFlash) return false
        torchOn = on
        val cam = device ?: return false
        val s = session ?: return false
        val hd = handler ?: return false
        hd.post { repeat(cam, s) }
        return true
    }

    /** UI thread. Idempotent; invalidates callbacks still in flight from this generation. */
    fun close() {
        generation++
        orientationListener?.disable(); orientationListener = null
        frameListener = null
        capturing = false
        torchOn = false // never carried over to the next lens
        val s: CameraCaptureSession?; val d: CameraDevice?
        synchronized(lock) { s = session; d = device; session = null; device = null }
        val still = stillReader; val frames = frameReader; val surface = previewSurface; val t = thread
        captureTimeout?.let { handler?.removeCallbacks(it) }; captureTimeout = null
        stillReader = null; frameReader = null; previewSurface = null; thread = null; handler = null; frameBuffer = null
        // Close in order: stop the session, close the device, release its outputs, and only then
        // detach the TextureView the preview surface came from. The thread stops after the camera's own teardown.
        runCatching { s?.stopRepeating() }; runCatching { s?.close() }; runCatching { d?.close() }
        runCatching { still?.close() }; runCatching { frames?.close() }; runCatching { surface?.release() }
        container?.let { c -> (c.parent as? ViewGroup)?.removeView(c) }
        container = null; texture = null
        t?.let { th -> Handler(th.looper).postDelayed({ th.quitSafely() }, 500) }
    }

    private fun choose(sizes: Array<Size>?, w: Int, h: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(w, h)
        val target = w.toDouble() / h
        return sizes.filter { it.width <= w * 1.5 && it.height <= h * 1.5 }
            .minByOrNull { abs(it.width.toDouble() / it.height - target) * 10 + abs(it.width - w) / w.toDouble() }
            ?: sizes.minBy { abs(it.width - w) }
    }

    private companion object {
        const val CAPTURE_TIMEOUT_MS = 4000L
    }
}
