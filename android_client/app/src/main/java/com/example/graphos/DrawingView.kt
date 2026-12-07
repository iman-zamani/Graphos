package com.example.graphos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max

/**
 * The drawing surface. It is letterboxed to the computer's screen shape, so a point here maps
 * exactly to the same point on the computer, and the (faint) screen preview lines up with it.
 *
 * Strokes are smoothed with quadratic curves through the midpoints of the touch samples,
 * the same way the desktop app smooths them, so both show the same shape.
 */
class DrawingView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    /** LINE draws one straight line from where the finger went down to where it lifts. */
    enum class Tool(val code: Char) { PEN('P'), LINE('L'), HIGHLIGHTER('H'), ERASER('E'), POINTER('-') }

    /** [width] is a fraction of the computer screen's height. */
    data class Style(val color: Int, val width: Float, val tool: Tool)

    interface Listener {
        fun onDrawCommand(cmd: String)
        fun onMouseCommand(cmd: String)
    }

    private class Stroke(val style: Style, val points: ArrayList<PointF> = ArrayList())

    var listener: Listener? = null

    var tool: Tool = Tool.PEN
        set(value) {
            field = value
            invalidate()
        }

    /** Style for the next stroke. */
    var style = Style(Color.RED, 5f / 1080f, Tool.PEN)

    /** Computer screen width / height. */
    var screenAspect = 16f / 9f
        set(value) {
            if (value > 0f && value != field) {
                field = value
                layoutContent()
            }
        }

    var preview: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var previewOpacity = 0.35f
        set(value) {
            field = value
            previewPaint.alpha = (value * 255).toInt()
            invalidate()
        }

    val hasStrokes: Boolean get() = strokes.isNotEmpty()

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val content = RectF()
    private var ink: Bitmap? = null
    private var inkCanvas: Canvas? = null
    private val strokes = ArrayList<Stroke>()
    private var current: Stroke? = null
    private val livePath = Path()
    private val tmpPath = Path()
    private var lastSentStyle: Style? = null

    private val areaPaint = Paint().apply { color = 0xFF1A1C22.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
        color = 0x33FFFFFF
    }
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        alpha = (0.35f * 255).toInt()
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0.55f) })  // mellow
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        color = Color.WHITE
    }

    // pointer (mouse) tool state
    private var pointerX = -1f
    private var pointerY = -1f
    private var pDownTime = 0L
    private var pDownX = 0f
    private var pDownY = 0f
    private var pMoved = false
    private var pDragging = false
    private var pTwoFinger = false
    private val longPress = Runnable {
        if (!pMoved && tool == Tool.POINTER) {
            pDragging = true
            listener?.onMouseCommand("MB 0 1")
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    // ------------------------------------------------------------------
    // layout
    // ------------------------------------------------------------------
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutContent()
    }

    private fun layoutContent() {
        if (width == 0 || height == 0) return
        val pad = 6f * density
        val aw = width - 2 * pad
        val ah = height - 2 * pad
        var cw = aw
        var ch = cw / screenAspect
        if (ch > ah) {
            ch = ah
            cw = ch * screenAspect
        }
        content.set((width - cw) / 2f, (height - ch) / 2f, (width + cw) / 2f, (height + ch) / 2f)
        val bw = max(1, cw.toInt())
        val bh = max(1, ch.toInt())
        if (ink?.width != bw || ink?.height != bh) {
            ink = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            inkCanvas = Canvas(ink!!)
            redrawAll()
        }
        invalidate()
    }

    // ------------------------------------------------------------------
    // drawing
    // ------------------------------------------------------------------
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = 10f * density
        canvas.drawRoundRect(content, r, r, areaPaint)
        preview?.let { canvas.drawBitmap(it, null, content, previewPaint) }

        val bmp = ink ?: return
        val cur = current
        if (cur != null && cur.style.tool == Tool.ERASER) {
            // show erasing live: ink minus the eraser path, in a separate layer
            val save = canvas.saveLayer(content, null)
            canvas.drawBitmap(bmp, content.left, content.top, null)
            canvas.translate(content.left, content.top)
            canvas.drawPath(livePath, paintFor(cur.style))
            canvas.restoreToCount(save)
        } else {
            canvas.drawBitmap(bmp, content.left, content.top, null)
            if (cur != null) {
                canvas.save()
                canvas.translate(content.left, content.top)
                canvas.drawPath(livePath, paintFor(cur.style))
                canvas.restore()
            }
        }
        canvas.drawRoundRect(content, r, r, borderPaint)

        if (tool == Tool.POINTER && pointerX >= 0) {
            canvas.drawCircle(pointerX, pointerY, 14f * density, cursorPaint)
            canvas.drawCircle(pointerX, pointerY, 2.5f * density, cursorPaint)
        }
    }

    private fun paintFor(s: Style): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = max(1f, s.width * content.height())
        if (s.tool == Tool.ERASER) {
            color = Color.BLACK
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        } else {
            color = s.color
        }
    }

    /** Midpoint quadratic smoothing; points are normalised 0..1. */
    private fun buildPath(path: Path, pts: List<PointF>) {
        path.reset()
        if (pts.isEmpty()) return
        val w = content.width()
        val h = content.height()
        path.moveTo(pts[0].x * w, pts[0].y * h)
        if (pts.size == 1) {
            path.lineTo(pts[0].x * w + 0.01f, pts[0].y * h)  // a dot, thanks to the round cap
            return
        }
        path.lineTo((pts[0].x + pts[1].x) / 2 * w, (pts[0].y + pts[1].y) / 2 * h)
        for (i in 1 until pts.size - 1) {
            val p = pts[i]
            val n = pts[i + 1]
            path.quadTo(p.x * w, p.y * h, (p.x + n.x) / 2 * w, (p.y + n.y) / 2 * h)
        }
        val last = pts[pts.size - 1]
        path.lineTo(last.x * w, last.y * h)
    }

    private fun redrawAll() {
        val c = inkCanvas ?: return
        ink?.eraseColor(Color.TRANSPARENT)
        for (s in strokes) {
            buildPath(tmpPath, s.points)
            c.drawPath(tmpPath, paintFor(s.style))
        }
        invalidate()
    }

    // ------------------------------------------------------------------
    // public actions
    // ------------------------------------------------------------------
    fun undo() {
        if (current != null || strokes.isEmpty()) return
        strokes.removeAt(strokes.size - 1)
        redrawAll()
        listener?.onDrawCommand("Z")
    }

    fun clear() {
        clearLocal()
        listener?.onDrawCommand("C")
    }

    /** Cleared from the computer: forget our strokes without echoing a clear. */
    fun clearLocal() {
        current = null
        strokes.clear()
        redrawAll()
    }

    // ------------------------------------------------------------------
    // touch
    // ------------------------------------------------------------------
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (tool == Tool.POINTER) return pointerTouch(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startStroke(event.x, event.y)
            MotionEvent.ACTION_MOVE -> {
                val stroke = current ?: return true
                if (stroke.style.tool != Tool.LINE) {
                    for (i in 0 until event.historySize) addPoint(event.getHistoricalX(i), event.getHistoricalY(i))
                }
                addPoint(event.x, event.y)
                buildPath(livePath, current!!.points)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endStroke()
        }
        return true
    }

    private fun norm(x: Float, y: Float) = PointF(
        ((x - content.left) / content.width()).coerceIn(0f, 1f),
        ((y - content.top) / content.height()).coerceIn(0f, 1f),
    )

    private fun fmt(cmd: Char, p: PointF) = String.format(Locale.US, "%c %.5f %.5f", cmd, p.x, p.y)

    private fun startStroke(x: Float, y: Float) {
        if (content.width() <= 0f) return
        val s = style.copy(tool = tool)
        if (s != lastSentStyle) {
            val rgba = ((s.color and 0x00FFFFFF) shl 8) or ((s.color ushr 24) and 0xFF)
            listener?.onDrawCommand(String.format(Locale.US, "S %08x %.5f %c", rgba, s.width, s.tool.code))
            lastSentStyle = s
        }
        val stroke = Stroke(s)
        val p = norm(x, y)
        stroke.points.add(p)
        current = stroke
        listener?.onDrawCommand(fmt('D', p))
        buildPath(livePath, stroke.points)
        invalidate()
    }

    private fun addPoint(x: Float, y: Float) {
        val stroke = current ?: return
        val p = norm(x, y)
        if (stroke.style.tool == Tool.LINE) {  // keep just the start and the latest end point
            val end = stroke.points.last()
            if (hypot((p.x - end.x) * content.width(), (p.y - end.y) * content.height()) < 0.75f) return
            if (stroke.points.size > 1) stroke.points[1] = p else stroke.points.add(p)
            listener?.onDrawCommand(fmt('M', p))
            return
        }
        val last = stroke.points.last()
        // ignore sub-pixel jitter (in content pixels)
        if (hypot((p.x - last.x) * content.width(), (p.y - last.y) * content.height()) < 0.75f) return
        stroke.points.add(p)
        listener?.onDrawCommand(fmt('M', p))
    }

    private fun endStroke() {
        val stroke = current ?: return
        current = null
        listener?.onDrawCommand("U")
        buildPath(tmpPath, stroke.points)
        inkCanvas?.drawPath(tmpPath, paintFor(stroke.style))
        strokes.add(stroke)
        livePath.reset()
        invalidate()
    }

    /**
     * Pointer tool: the finger *is* the mouse, at the same place on the screen.
     * Move = move the cursor, tap = click, hold then drag = drag, two-finger tap = right click.
     */
    private fun pointerTouch(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pDownTime = event.eventTime
                pDownX = x
                pDownY = y
                pMoved = false
                pDragging = false
                pTwoFinger = false
                movePointer(x, y)
                postDelayed(longPress, 450)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                pTwoFinger = true
                removeCallbacks(longPress)
            }
            MotionEvent.ACTION_MOVE -> {
                if (pTwoFinger) return true
                if (!pMoved && hypot(x - pDownX, y - pDownY) > touchSlop) {
                    pMoved = true
                    if (!pDragging) removeCallbacks(longPress)
                }
                movePointer(x, y)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val quick = event.eventTime - pDownTime < 350
                when {
                    pDragging -> listener?.onMouseCommand("MB 0 0")
                    pTwoFinger && quick -> {
                        listener?.onMouseCommand("MB 1 1")
                        listener?.onMouseCommand("MB 1 0")
                    }
                    !pMoved && quick -> {
                        listener?.onMouseCommand("MB 0 1")
                        listener?.onMouseCommand("MB 0 0")
                    }
                }
                pDragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (pDragging) listener?.onMouseCommand("MB 0 0")
                pDragging = false
            }
        }
        return true
    }

    private fun movePointer(x: Float, y: Float) {
        val p = norm(x, y)
        pointerX = content.left + p.x * content.width()
        pointerY = content.top + p.y * content.height()
        listener?.onMouseCommand(String.format(Locale.US, "MA %.5f %.5f", p.x, p.y))
        invalidate()
    }

    /** Width preview helper for the size picker (in view pixels). */
    fun pixelsFor(widthFraction: Float): Float = max(1f, widthFraction * max(1f, content.height()))
}
