package com.freehtmltoapk.shell

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import org.json.JSONObject
import java.io.File

/**
 * The video splash (owner, 2026-11-13: "AppMint supports video splash and fade, ours smarter, with a duration
 * limit"). Plays `assets/fhta/splash.mp4` muted on the splash, fit or fill, at most [maxMs]; a tap skips it when
 * allowed; it can play on every start, the first start of the day or only the very first start (other starts show
 * the normal splash). Any problem (no file, a phone that can't play it) just shows the normal splash instead.
 * The splash ends when BOTH the video is done and the first page is ready, then fades: no white flash.
 */
class SplashVideo(private val context: Context, private val cfg: JSONObject, private val onDone: () -> Unit) {
    private var player: MediaPlayer? = null
    @Volatile var done = false
        private set
    val maxMs: Long = cfg.optLong("maxMs", 6000).coerceIn(1000, 8000)
    val skip: Boolean = cfg.optBoolean("skip", true)

    companion object {
        const val ASSET = "fhta/splash.mp4"

        /** Plays this start? "every", "daily" (first start of each day) or "first" (the very first start only). */
        fun shouldPlay(c: Context, cfg: JSONObject?): Boolean {
            if (cfg == null) return false
            if (runCatching { c.assets.open(ASSET).close() }.isFailure) return false
            val p = c.getSharedPreferences("fhta_splash", Context.MODE_PRIVATE)
            val today = (System.currentTimeMillis() / 86_400_000L).toInt()
            val ok = when (cfg.optString("when", "every")) {
                "first" -> !p.getBoolean("played", false)
                "daily" -> p.getInt("day", -1) != today
                else -> true
            }
            if (ok) p.edit().putBoolean("played", true).putInt("day", today).apply()
            return ok
        }
    }

    /** The view that shows the video (add it full screen on the splash). */
    fun view(): TextureView = TextureView(context).apply {
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = start(this@apply, st)
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { release(); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    private fun start(tv: TextureView, st: SurfaceTexture) {
        try {
            // Copied out once: works whether or not the APK stored the video uncompressed.
            // Named after the install time, so an app update with a new video never plays the old copy.
            val stamp = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
            val f = File(context.cacheDir, "fhta_splash_$stamp.mp4")
            if (!f.isFile || f.length() == 0L) context.assets.open(ASSET).use { i -> f.outputStream().use { i.copyTo(it) } }
            val mp = MediaPlayer()
            player = mp
            mp.setDataSource(f.path)
            mp.setSurface(Surface(st))
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener { _, vw, vh -> scale(tv, vw, vh) }
            mp.setOnCompletionListener { finish() }
            mp.setOnErrorListener { _, _, _ -> finish(); true }
            mp.setOnPreparedListener { it.start() }
            mp.prepareAsync()
            tv.postDelayed({ finish() }, maxMs)
        } catch (e: Throwable) { finish() }
    }

    /** Fill crops the video to cover the screen; fit shows all of it. */
    private fun scale(tv: TextureView, vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0 || tv.width <= 0 || tv.height <= 0) return
        val sx = tv.width.toFloat() / vw; val sy = tv.height.toFloat() / vh
        val s = if (cfg.optString("fit", "fill") == "fit") minOf(sx, sy) else maxOf(sx, sy)
        val m = Matrix()
        m.setScale(vw * s / tv.width, vh * s / tv.height, tv.width / 2f, tv.height / 2f)
        tv.setTransform(m)
    }

    /** The video ended, failed, ran out of time or was skipped. */
    fun finish() {
        if (done) return
        done = true
        runCatching { player?.pause() }
        onDone()
    }

    fun release() { runCatching { player?.release() }; player = null }
}
