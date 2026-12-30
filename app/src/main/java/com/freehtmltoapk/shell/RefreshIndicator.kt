package com.freehtmltoapk.shell

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator

/**
 * Pull-to-refresh indicator in the Material style: a round disc with a shadow and a circular
 * arrow that grows and turns while the user pulls, then spins while the page reloads.
 * Drawn by hand so the shell needs no androidx.swiperefreshlayout dependency.
 */
class RefreshIndicator(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.SQUARE; strokeWidth = 2.6f * density
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arcBox = RectF()
    private val head = Path()

    /** 0..1: how far the pull is towards the refresh threshold. */
    private var pull = 0f
    private var spinning = false
    private var spinAngle = 0f
    private var spinner: ValueAnimator? = null

    init {
        elevation = 6f * density
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setOval(0, 0, v.width, v.height)
        }
        setColors(dark = false, accent = null)
    }

    /** Light disc with a dark arrow, or a dark disc with a light arrow; [accent] tints the arrow when given. */
    fun setColors(dark: Boolean, accent: Int?) {
        discPaint.color = if (dark) Color.rgb(0x2B, 0x2C, 0x30) else Color.WHITE
        val arrow = accent ?: if (dark) Color.rgb(0xE8, 0xEA, 0xED) else Color.rgb(0x20, 0x21, 0x24)
        arcPaint.color = arrow; headPaint.color = arrow
        invalidate()
    }

    fun setPull(fraction: Float) {
        pull = fraction.coerceIn(0f, 1f)
        if (!spinning) invalidate()
    }

    val isSpinning: Boolean get() = spinning

    fun startSpinning() {
        if (spinning) return
        spinning = true
        pull = 1f
        spinner = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { spinAngle = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun stopSpinning() {
        spinning = false
        spinner?.cancel(); spinner = null
        spinAngle = 0f; pull = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        spinner?.cancel(); spinner = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2f; val cy = h / 2f
        canvas.drawCircle(cx, cy, minOf(w, h) / 2f, discPaint)

        val r = minOf(w, h) * 0.24f
        arcBox.set(cx - r, cy - r, cx + r, cy + r)
        val sweep: Float
        val start: Float
        if (spinning) {
            // Breathing arc that also travels around the circle.
            val phase = (spinAngle / 360f)
            sweep = 60f + 210f * (0.5f + 0.5f * kotlin.math.sin(phase * 2 * Math.PI).toFloat())
            start = spinAngle * 2f - 90f
        } else {
            sweep = 30f + 250f * pull
            start = -90f + 200f * pull // the arrow turns as the pull grows
        }
        canvas.drawArc(arcBox, start, sweep, false, arcPaint)

        if (!spinning && pull > 0.05f) {
            // Arrow head at the end of the arc, pointing along it (clockwise).
            val end = Math.toRadians((start + sweep).toDouble())
            val ex = cx + r * kotlin.math.cos(end).toFloat()
            val ey = cy + r * kotlin.math.sin(end).toFloat()
            val size = 3.6f * density * (0.6f + 0.4f * pull)
            // Tangent direction for clockwise motion.
            val tx = -kotlin.math.sin(end).toFloat(); val ty = kotlin.math.cos(end).toFloat()
            // Normal (pointing outwards).
            val nx = kotlin.math.cos(end).toFloat(); val ny = kotlin.math.sin(end).toFloat()
            head.reset()
            head.moveTo(ex + tx * size, ey + ty * size)
            head.lineTo(ex - nx * size, ey - ny * size)
            head.lineTo(ex + nx * size, ey + ny * size)
            head.close()
            canvas.drawPath(head, headPaint)
        }
    }
}
