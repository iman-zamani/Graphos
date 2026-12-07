package com.example.graphos

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

/**
 * The phone as a laptop touchpad (relative mouse):
 *   one finger: move           tap: left click          hold, then move: drag
 *   two fingers: scroll        pinch: zoom              two-finger tap: right click
 *   three or four fingers: swipe (the computer does what its own touchpad does:
 *     switch Spaces / desktops / apps, Mission Control / Task View, ...)
 *   three-finger tap: middle click
 */
class TouchpadView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    /** Receives mouse commands (MR / MB / MW / MG / MZ). */
    var onCommand: ((String) -> Unit)? = null

    /** Pointer speed multiplier, 0.5..2.5 */
    var sensitivity = 1f

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private enum class Mode { NONE, MOVE, TWO, SCROLL, PINCH, MULTI }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var lastTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var dragging = false
    private var maxPointers = 0

    // two fingers: undecided until they either move together (scroll) or apart (pinch)
    private var twoStart = 0L
    private var twoTapDone = false
    private var startCx = 0f
    private var startCy = 0f
    private var startSpan = 0f
    private var lastSpan = 0f
    private var zoomAcc = 0f

    // three or four fingers
    private var multiStart = 0L
    private var multiCount = 0
    private var multiTravel = 0f
    private var swipeDx = 0f
    private var swipeDy = 0f
    private var swiped = false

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
        textSize = 14f * this@TouchpadView.density  // (TextPaint has its own "density" field)
    }
    private val flashPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 16f * this@TouchpadView.density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val flashBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC2A2E38.toInt() }
    private val hint = context.getString(R.string.touchpad_hint)

    // short label for a gesture that was just recognised
    private var flash: String? = null
    private var flashUntil = 0L

    private fun flash(text: String) {
        flash = text
        flashUntil = SystemClock.uptimeMillis() + 700
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        invalidate()
        postDelayed({ invalidate() }, 720)
    }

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

        val f = flash
        if (f != null && SystemClock.uptimeMillis() < flashUntil) {
            val w = flashPaint.measureText(f) + 32 * density
            val h = 36 * density
            val top = 24 * density
            canvas.drawRoundRect(width / 2f - w / 2, top, width / 2f + w / 2, top + h, h / 2, h / 2, flashBg)
            canvas.drawText(f, width / 2f, top + h / 2 - (flashPaint.descent() + flashPaint.ascent()) / 2, flashPaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = Mode.MOVE
                maxPointers = 1
                downX = e.x; downY = e.y; downTime = e.eventTime
                lastX = e.x; lastY = e.y; lastTime = e.eventTime
                moved = false
                dragging = false
                twoTapDone = false
                postDelayed(longPress, 500)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, e.pointerCount)
                if (dragging) return true  // holding a drag: extra fingers don't change anything
                if (e.pointerCount == 2 && mode == Mode.MOVE) {
                    removeCallbacks(longPress)
                    mode = Mode.TWO
                    twoStart = e.eventTime
                    startCx = centroidX(e); startCy = centroidY(e)
                    lastX = startCx; lastY = startCy
                    startSpan = span(e); lastSpan = startSpan
                    zoomAcc = 0f
                } else if (e.pointerCount >= 3 && !(mode == Mode.MULTI && swiped)) {
                    removeCallbacks(longPress)
                    if (mode != Mode.MULTI) multiStart = e.eventTime
                    mode = Mode.MULTI
                    swiped = false
                    multiTravel = 0f
                    swipeDx = 0f
                    swipeDy = 0f
                    multiCount = e.pointerCount
                    lastX = centroidX(e); lastY = centroidY(e)
                }
            }
            MotionEvent.ACTION_MOVE -> when (mode) {
                Mode.MOVE -> moveFinger(e)
                Mode.TWO -> if (e.pointerCount == 2) {
                    val travel = hypot(centroidX(e) - startCx, centroidY(e) - startCy)
                    val spread = abs(span(e) - startSpan)
                    if (maxOf(travel, spread) > slop) {
                        // fingers moving apart/together faster than they move along: a pinch
                        mode = if (spread > travel * 1.2f) Mode.PINCH else Mode.SCROLL
                        lastX = centroidX(e); lastY = centroidY(e); lastSpan = span(e)
                    }
                }
                Mode.SCROLL -> if (e.pointerCount >= 2) {
                    val cx = centroidX(e)
                    val cy = centroidY(e)
                    val dx = cx - lastX
                    val dy = cy - lastY
                    lastX = cx; lastY = cy
                    // natural scrolling: content follows the fingers
                    onCommand?.invoke(String.format(Locale.US, "MW %.2f %.2f", dx / density * 2f, dy / density * 2f))
                }
                Mode.PINCH -> if (e.pointerCount >= 2) {
                    val sp = span(e)
                    if (sp > 0f && lastSpan > 0f) zoomAcc += ln(sp / lastSpan)
                    lastSpan = sp
                    var steps = 0
                    while (zoomAcc > ZOOM_STEP) { steps++; zoomAcc -= ZOOM_STEP }
                    while (zoomAcc < -ZOOM_STEP) { steps--; zoomAcc += ZOOM_STEP }
                    if (steps != 0) {
                        onCommand?.invoke("MZ $steps")
                        flash(context.getString(if (steps > 0) R.string.gesture_zoom_in else R.string.gesture_zoom_out))
                    }
                }
                Mode.MULTI -> if (!swiped && e.pointerCount >= 3) {
                    if (e.pointerCount != multiCount) {  // a finger landed or lifted: the centre jumps
                        multiCount = e.pointerCount
                        lastX = centroidX(e); lastY = centroidY(e)
                    } else {
                        val cx = centroidX(e)
                        val cy = centroidY(e)
                        multiTravel += hypot(cx - lastX, cy - lastY)
                        swipeDx += cx - lastX
                        swipeDy += cy - lastY
                        lastX = cx; lastY = cy
                        if (hypot(swipeDx, swipeDy) > SWIPE_DP * density) {
                            val fingers = if (maxPointers >= 4) 4 else 3
                            val dir = if (abs(swipeDx) > abs(swipeDy)) (if (swipeDx < 0) 'L' else 'R')
                                      else (if (swipeDy < 0) 'U' else 'D')
                            onCommand?.invoke("MG $fingers $dir")
                            swiped = true
                            val arrow = when (dir) { 'L' -> "←"; 'R' -> "→"; 'U' -> "↑"; else -> "↓" }
                            flash(context.getString(R.string.gesture_swipe, fingers, arrow))
                        }
                    }
                }
                Mode.NONE -> Unit
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == Mode.TWO && !twoTapDone && e.eventTime - twoStart < 300) {
                    onCommand?.invoke("MB 1 1")
                    onCommand?.invoke("MB 1 0")
                    twoTapDone = true
                }
                if (mode == Mode.TWO) mode = Mode.SCROLL  // stays a two-finger gesture until all fingers lift
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when {
                    dragging -> onCommand?.invoke("MB 0 0")
                    mode == Mode.MOVE && !moved && e.eventTime - downTime < 250 -> {
                        onCommand?.invoke("MB 0 1")
                        onCommand?.invoke("MB 0 0")
                    }
                    mode == Mode.MULTI && !swiped && maxPointers == 3 && e.eventTime - multiStart < 350 &&
                        multiTravel < slop * 2 -> {
                        onCommand?.invoke("MB 2 1")
                        onCommand?.invoke("MB 2 0")
                        flash(context.getString(R.string.gesture_middle_click))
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

    private fun moveFinger(e: MotionEvent) {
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

    /** Average distance of the fingers from their centre. */
    private fun span(e: MotionEvent): Float {
        val cx = centroidX(e)
        val cy = centroidY(e)
        var s = 0f
        for (i in 0 until e.pointerCount) s += hypot(e.getX(i) - cx, e.getY(i) - cy)
        return s / e.pointerCount
    }

    private companion object {
        const val ZOOM_STEP = 0.2f  // ~1.22x of finger spread per zoom step
        const val SWIPE_DP = 48f    // how far three/four fingers travel before it counts as a swipe
    }
}
