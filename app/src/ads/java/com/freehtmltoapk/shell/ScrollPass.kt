package com.freehtmltoapk.shell

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Holds one in-page ad (native or inline banner) drawn over the page. A tap still goes to the ad; a swipe that
 * starts on it scrolls the page underneath, as if the ad were part of the page (found on the owner's phone,
 * 2026-11-11: a swipe on an ad did nothing).
 */
internal class ScrollPass(context: Context, private val target: () -> View?) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var passing = false

    /** The ad inside (AdView / NativeAdView). */
    val ad: View? get() = if (childCount > 0) getChildAt(0) else null

    /** A touch that starts on the cut-off part (under the app's header or bottom menu) belongs to the page. */
    private var outside = false

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            val c = clipBounds
            outside = c != null && !c.contains(e.x.toInt(), e.y.toInt())
            if (outside) { downTime = e.downTime }
        }
        if (outside) {
            forward(e.actionMasked, e.rawX, e.rawY, e.eventTime)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) outside = false
            return true
        }
        return super.dispatchTouchEvent(e)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; downTime = e.downTime; passing = false }
            MotionEvent.ACTION_MOVE -> {
                val dy = abs(e.rawY - downY)
                if (!passing && dy > slop && dy > abs(e.rawX - downX)) {
                    passing = true
                    forward(MotionEvent.ACTION_DOWN, downX, downY, e.eventTime)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!passing) return super.onTouchEvent(e)
        forward(e.actionMasked, e.rawX, e.rawY, e.eventTime)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) passing = false
        return true
    }

    private fun forward(action: Int, rawX: Float, rawY: Float, time: Long) {
        val t = target() ?: return
        val loc = IntArray(2); t.getLocationOnScreen(loc)
        val ev = MotionEvent.obtain(downTime, time, action, rawX - loc[0], rawY - loc[1], 0)
        try { t.dispatchTouchEvent(ev) } finally { ev.recycle() }
    }
}
