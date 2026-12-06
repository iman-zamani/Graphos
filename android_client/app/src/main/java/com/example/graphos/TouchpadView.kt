package com.example.graphos

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.hypot

/**
 * The phone as a laptop touchpad (relative mouse):
 *   one finger: move           tap: left click
 *   hold, then move: drag      two-finger tap: right click
 *   two fingers: scroll
 */
class TouchpadView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    /** Receives mouse commands (MR / MB / MW). */
    var onCommand: ((String) -> Unit)? = null

    /** Pointer speed multiplier, 0.5..2.5 */
    var sensitivity = 1f

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private enum class Mode { NONE, MOVE, SCROLL }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var lastTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var dragging = false
    private var twoStart = 0L
    private var twoMoved = false
    private var twoTapDone = false
    private var scrollX = 0f
    private var scrollY = 0f

    private val longPress = Runnable {
        if (mode == Mode.MOVE && !moved) {
            dragging = true
            onCommand?.invoke("MB 0 1")
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }
    }

    private val surface = RectF()
    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A1C22.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x33FFFFFF
    }
    private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFF4F7CFF.toInt()
    }
    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        textSize = 14f * density
    }
    private val hint = "Move with one finger · tap to click\nTwo fingers to scroll · two-finger tap for right click\nHold, then move to drag"

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 6f * density
        surface.set(pad, pad, width - pad, height - pad)
        val r = 14f * density
        canvas.drawRoundRect(surface, r, r, surfacePaint)
        canvas.drawRoundRect(surface, r, r, if (dragging) dragPaint else borderPaint)
        val layout = StaticLayout.Builder.obtain(hint, 0, hint.length, hintPaint, (width - 4 * pad).toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(4f * density, 1f)
            .build()
        canvas.save()
        canvas.translate(2 * pad, (height - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = Mode.MOVE
                downX = e.x; downY = e.y; downTime = e.eventTime
                lastX = e.x; lastY = e.y; lastTime = e.eventTime
                moved = false
                dragging = false
                twoTapDone = false
                postDelayed(longPress, 500)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.pointerCount == 2 && !dragging) {
                    removeCallbacks(longPress)
                    mode = Mode.SCROLL
                    twoStart = e.eventTime
                    twoMoved = false
                    scrollX = 0f
                    scrollY = 0f
                    lastX = centroidX(e)
                    lastY = centroidY(e)
                }
            }
            MotionEvent.ACTION_MOVE -> when (mode) {
                Mode.MOVE -> {
                    val dx = e.x - lastX
                    val dy = e.y - lastY
                    val dt = (e.eventTime - lastTime).coerceAtLeast(1)
                    lastX = e.x; lastY = e.y; lastTime = e.eventTime
                    if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
                        moved = true
                        if (!dragging) removeCallbacks(longPress)
                    }
                    if (moved || dragging) {
                        // pointer acceleration: slow moves are precise, fast moves travel far
                        val dxDp = dx / density
                        val dyDp = dy / density
                        val speed = hypot(dxDp, dyDp) / dt  // dp per ms
                        val gain = 1.4f * sensitivity * (1f + ((speed - 0.25f) * 1.6f).coerceIn(0f, 2.5f))
                        onCommand?.invoke(String.format(Locale.US, "MR %.2f %.2f", dxDp * gain, dyDp * gain))
                    }
                }
                Mode.SCROLL -> if (e.pointerCount >= 2) {
                    val cx = centroidX(e)
                    val cy = centroidY(e)
                    val dx = cx - lastX
                    val dy = cy - lastY
                    lastX = cx; lastY = cy
                    scrollX += dx
                    scrollY += dy
                    if (!twoMoved && hypot(scrollX, scrollY) > slop) twoMoved = true
                    if (twoMoved) {
                        // natural scrolling: content follows the fingers
                        onCommand?.invoke(String.format(Locale.US, "MW %.2f %.2f", dx / density * 2f, dy / density * 2f))
                    }
                }
                Mode.NONE -> Unit
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == Mode.SCROLL && !twoMoved && !twoTapDone && e.eventTime - twoStart < 300) {
                    onCommand?.invoke("MB 1 1")
                    onCommand?.invoke("MB 1 0")
                    twoTapDone = true
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when {
                    dragging -> onCommand?.invoke("MB 0 0")
                    mode == Mode.MOVE && !moved && e.eventTime - downTime < 250 -> {
                        onCommand?.invoke("MB 0 1")
                        onCommand?.invoke("MB 0 0")
                    }
                }
                dragging = false
                mode = Mode.NONE
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging) onCommand?.invoke("MB 0 0")
                dragging = false
                mode = Mode.NONE
                invalidate()
            }
        }
        return true
    }

    private fun centroidX(e: MotionEvent): Float {
        var s = 0f
        for (i in 0 until e.pointerCount) s += e.getX(i)
        return s / e.pointerCount
    }

    private fun centroidY(e: MotionEvent): Float {
        var s = 0f
        for (i in 0 until e.pointerCount) s += e.getY(i)
        return s / e.pointerCount
    }
}
