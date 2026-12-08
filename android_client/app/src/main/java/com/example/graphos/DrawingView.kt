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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.TextPaint
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The drawing surface. It is letterboxed to the computer's screen shape, so a point here maps
 * exactly to the same point on the computer, and the (faint) screen preview lines up with it.
 *
 * Strokes are smoothed with quadratic curves through the midpoints of the touch samples,
 * the same way the desktop app smooths them, so both show the same shape.
 *
 * Zoom ([zoomEnabled], off by default): pinch with two fingers to zoom in up to 8x and drag
 * with two fingers to move; one finger keeps drawing, at the exact spot on the computer. While
 * zoomed, strokes are drawn as vectors (sharp at any zoom) and a mini-map shows where you are.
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

    private class Stroke(val style: Style, val points: ArrayList<PointF> = ArrayList()) {
        // vector form for zoomed-in drawing, rebuilt when the canvas size changes
        val path = Path()
        var paint: Paint? = null
        var builtW = -1f
        var builtH = -1f
    }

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

    /** 0.05 (faint) .. 1 (a full mirror of the computer screen). */
    var previewOpacity = 0.35f
        set(value) {
            field = value.coerceIn(0f, 1f)
            previewPaint.alpha = (field * 255).toInt()
            // muted colours while faint, true colours as it becomes a mirror
            val saturation = 0.55f + 0.45f * ((field - 0.35f) / 0.55f).coerceIn(0f, 1f)
            previewPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation) })
            invalidate()
        }

    /** Pinch-to-zoom on/off. Turning it off returns to the full view. */
    var zoomEnabled = false
        set(value) {
            if (field == value) return
            field = value
            gesture = Gesture.NONE
            pending.clear()
            if (value) showHint(context.getString(R.string.zoom_hint)) else resetZoom()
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

    // pointer (mouse) tool state; position in 0..1 so it follows zooming
    private var pointerNorm: PointF? = null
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

    // zoom state: view = content.topLeft + pan + local * zoom   (local = unzoomed content pixels)
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private val local = RectF()
    private val clipPath = Path()
    private val minimapRect = RectF()
    private val resetRect = RectF()
    private var hintText: String? = null
    private var hintUntil = 0L

    private val minimapBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9101114.toInt() }
    private val minimapFrame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
        color = 0x40FFFFFF
    }
    private val viewportPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        color = 0xFF4F7CFF.toInt()
    }
    private val minimapPreviewPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 120 }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61B1D23.toInt() }
    private val chipText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.scaledDensity
    }

    private enum class Gesture { NONE, PENDING, SINGLE, PINCH, DONE, MINIMAP }
    private var gesture = Gesture.NONE
    private val pending = ArrayList<PointF>()      // first touch samples, held back briefly
    private var pendingDownTime = 0L
    private val commitPending = Runnable { if (gesture == Gesture.PENDING) commit(SystemClock.uptimeMillis()) }
    private var pinchSpan = 0f
    private var pinchCx = 0f
    private var pinchCy = 0f
    private var pinchStart = 0L
    private var pinchTravel = 0f

    // ------------------------------------------------------------------
    // layout
    // ------------------------------------------------------------------
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        arbiter = null  // its measurements depend on the view size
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
            resetZoom()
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
        val cw = content.width()
        val ch = content.height()

        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(content, r, r, Path.Direction.CW)
        canvas.clipPath(clipPath)
        canvas.translate(content.left + panX, content.top + panY)
        canvas.scale(zoom, zoom)
        local.set(0f, 0f, cw, ch)
        preview?.let { canvas.drawBitmap(it, null, local, previewPaint) }

        val bmp = ink
        val cur = current
        if (tabletMode) {
            // pen tablet: only a short trail of what was just drawn (the real strokes are in the app)
            drawFading(canvas)
            if (cur != null) canvas.drawPath(livePath, paintFor(cur.style))
        } else if (zoom <= 1.001f && bmp != null) {
            if (cur != null && cur.style.tool == Tool.ERASER) {
                // show erasing live: ink minus the eraser path, in a separate layer
                val save = canvas.saveLayer(local, null)
                canvas.drawBitmap(bmp, 0f, 0f, null)
                canvas.drawPath(livePath, paintFor(cur.style))
                canvas.restoreToCount(save)
            } else {
                canvas.drawBitmap(bmp, 0f, 0f, null)
                if (cur != null) canvas.drawPath(livePath, paintFor(cur.style))
            }
        } else {
            // zoomed in: strokes as vectors, so they stay sharp at any zoom
            val save = canvas.saveLayer(local, null)
            for (st in strokes) {
                vectorize(st)
                canvas.drawPath(st.path, st.paint!!)
            }
            if (cur != null) canvas.drawPath(livePath, paintFor(cur.style))
            canvas.restoreToCount(save)
        }
        canvas.restore()
        canvas.drawRoundRect(content, r, r, borderPaint)

        val pn = pointerNorm
        if (tool == Tool.POINTER && pn != null) {
            val px = content.left + panX + pn.x * cw * zoom
            val py = content.top + panY + pn.y * ch * zoom
            canvas.drawCircle(px, py, 14f * density, cursorPaint)
            canvas.drawCircle(px, py, 2.5f * density, cursorPaint)
        }

        if (zoom > 1.001f) drawMinimap(canvas) else {
            minimapRect.setEmpty()
            resetRect.setEmpty()
        }
        drawHint(canvas)
        if (showTouches) drawTouches(canvas)
    }

    /** Small map of the whole screen with the zoomed-in area outlined; tap/drag it to move. */
    private fun drawMinimap(canvas: Canvas) {
        val cw = content.width()
        val ch = content.height()
        val mw = (cw * 0.24f).coerceIn(96f * density, 180f * density)
        val mh = mw * ch / cw
        val m = 10f * density
        minimapRect.set(content.right - m - mw, content.bottom - m - mh, content.right - m, content.bottom - m)
        val r = 6f * density
        canvas.drawRoundRect(minimapRect, r, r, minimapBg)
        preview?.let { canvas.drawBitmap(it, null, minimapRect, minimapPreviewPaint) }
        ink?.let { canvas.drawBitmap(it, null, minimapRect, null) }
        canvas.drawRoundRect(minimapRect, r, r, minimapFrame)
        val k = mw / cw
        val vx = -panX / zoom
        val vy = -panY / zoom
        canvas.drawRect(minimapRect.left + vx * k, minimapRect.top + vy * k,
            minimapRect.left + (vx + cw / zoom) * k, minimapRect.top + (vy + ch / zoom) * k, viewportPaint)

        // "2.5x  Reset" chip above the map
        val label = String.format(Locale.US, "%.1f\u00D7   %s", zoom, context.getString(R.string.zoom_reset))
        val tw = chipText.measureText(label)
        val pad = 10f * density
        val chH = 26f * density
        resetRect.set(minimapRect.right - tw - 2 * pad, minimapRect.top - 6f * density - chH,
            minimapRect.right, minimapRect.top - 6f * density)
        canvas.drawRoundRect(resetRect, chH / 2, chH / 2, chipPaint)
        canvas.drawText(label, resetRect.left + pad,
            resetRect.centerY() - (chipText.descent() + chipText.ascent()) / 2, chipText)
    }

    private fun showHint(text: String) {
        hintText = text
        hintUntil = SystemClock.uptimeMillis() + 2500
        invalidate()
        postInvalidateDelayed(2600)
    }

    private fun drawHint(canvas: Canvas) {
        val text = hintText ?: return
        if (SystemClock.uptimeMillis() > hintUntil) {
            hintText = null
            return
        }
        val tw = chipText.measureText(text)
        val pad = 14f * density
        val h = 32f * density
        val rect = RectF(content.centerX() - tw / 2 - pad, content.top + 12f * density,
            content.centerX() + tw / 2 + pad, content.top + 12f * density + h)
        canvas.drawRoundRect(rect, h / 2, h / 2, chipPaint)
        canvas.drawText(text, rect.left + pad, rect.centerY() - (chipText.descent() + chipText.ascent()) / 2, chipText)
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

    private fun vectorize(st: Stroke) {
        val cw = content.width()
        val ch = content.height()
        if (st.builtW != cw || st.builtH != ch || st.paint == null) {
            buildPath(st.path, st.points)
            st.paint = paintFor(st.style)
            st.builtW = cw
            st.builtH = ch
        }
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
        if (tabletMode) return tabletTouch(event)
        if (palmRejection && tool != Tool.POINTER) return palmTouch(event)
        if (zoomEnabled) return zoomTouch(event)
        return singleTouch(event)
    }

    // ------------------------------------------------------------------
    // palm rejection (see PalmFeatures / PalmModel / PalmArbiter)
    // ------------------------------------------------------------------
    /** Tell apart the pen (or drawing finger) from a resting hand and stray touches. */
    var palmRejection = true
        set(value) {
            field = value
            invalidate()
        }

    /** The computer can take strokes back (X): draw at once and retract palms. Otherwise wait. */
    var canRetract = false
        set(value) {
            field = value
            arbiter?.optimistic = value && !tabletMode
        }

    /** Testing aid: circle every touch, green = drawing, red = rejected, grey = undecided. */
    var showTouches = false
        set(value) {
            field = value
            invalidate()
        }

    /** Tests: score on the UI thread right away instead of on the background thread. */
    internal var palmSynchronous = false

    private var arbiter: PalmArbiter? = null
    private var palmThread: HandlerThread? = null
    private var palmHandler: Handler? = null
    @Volatile private var palmModel: PalmModel? = null
    @Volatile private var palmModelLoaded = false
    private var palmBusy = false
    private var palmAgain = false
    private var palmDelegate = false     // this gesture went to the zoom controls (minimap / reset)
    private val pinchIds = IntArray(2) { -1 }
    private val rescore = Runnable { schedulePalm() }

    private val sink = object : PalmArbiter.Sink {
        override fun begin(samples: List<TouchSample>): Any {
            val first = samples.first()
            startStroke(first.x, first.y, first.t)
            val st = current ?: return Any()
            for (i in 1 until samples.size) addPoint(samples[i].x, samples[i].y, samples[i].t)
            buildPath(livePath, st.points)
            invalidate()
            return st
        }

        override fun extend(samples: List<TouchSample>) {
            val st = current ?: return
            for (sm in samples) addPoint(sm.x, sm.y, sm.t)
            buildPath(livePath, st.points)
            invalidate()
        }

        override fun finish() = endStroke()

        override fun retract(stroke: Any) {
            if (stroke === current) endStroke()
            if (tabletMode) {
                // already drawn in the app: undo it there (palm rejection only lets this happen
                // when it is very sure, and only within a moment of the stroke)
                listener?.onMouseCommand("K mod+z")
                return
            }
            val i = strokes.indexOf(stroke)
            if (i < 0) return
            val fromEnd = strokes.size - 1 - i
            // Z = take back the last stroke, understood by every desktop version
            if (fromEnd > 0 && !canRetract) return  // an old desktop can't: keep both sides the same
            strokes.removeAt(i)
            redrawAll()
            listener?.onDrawCommand(if (fromEnd == 0) "Z" else "X $fromEnd")
        }
    }

    private fun ensureArbiter(): PalmArbiter {
        arbiter?.let { return it }
        val dm = resources.displayMetrics
        var dpi = (dm.xdpi + dm.ydpi) / 2f
        if (dpi < 100f || dpi > 900f) dpi = dm.densityDpi.toFloat()  // some phones report nonsense
        mmPerPx = 25.4f / dpi
        val a = PalmArbiter(sink, PalmFeatures(mmPerPx, width.toFloat(), height.toFloat()))
        a.optimistic = canRetract && !tabletMode
        arbiter = a
        return a
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        palmThread = HandlerThread("palm").also {
            it.start()
            palmHandler = Handler(it.looper)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        palmThread?.quitSafely()
        palmThread = null
        palmHandler = null
    }

    private fun model(): PalmModel? {
        if (!palmModelLoaded) {
            palmModel = runCatching { context.assets.open("palm_model.txt").bufferedReader().use { PalmModel.read(it) } }.getOrNull()
            palmModelLoaded = true
        }
        return palmModel
    }

    private fun sampleOf(e: MotionEvent, i: Int, t: Long) = TouchSample(
        t, e.getX(i), e.getY(i), e.getTouchMajor(i), e.getTouchMinor(i), e.getPressure(i), e.getSize(i),
    )

    private fun historical(e: MotionEvent, i: Int, h: Int) = TouchSample(
        e.getHistoricalEventTime(h), e.getHistoricalX(i, h), e.getHistoricalY(i, h),
        e.getHistoricalTouchMajor(i, h), e.getHistoricalTouchMinor(i, h), e.getHistoricalPressure(i, h), e.getHistoricalSize(i, h),
    )

    private fun isStylus(e: MotionEvent, i: Int): Boolean {
        val t = e.getToolType(i)
        return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER
    }

    private fun canceledByAndroid(e: MotionEvent) =
        Build.VERSION.SDK_INT >= 33 && (e.flags and MotionEvent.FLAG_CANCELED) != 0

    private fun palmTouch(e: MotionEvent): Boolean {
        val arb = ensureArbiter()
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            palmDelegate = zoomEnabled &&
                ((!resetRect.isEmpty && resetRect.contains(e.x, e.y)) || (!minimapRect.isEmpty && minimapRect.contains(e.x, e.y)))
            pinchIds[0] = -1
        }
        if (palmDelegate) {  // the minimap / reset chip: the zoom controls handle this gesture
            zoomTouch(e)
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val id = e.getPointerId(i)
                arb.down(id, isStylus(e, i), sampleOf(e, i, e.eventTime))
                // zoom: two fingers landing together (not a resting hand + pen) zoom and pan
                if (zoomEnabled && pinchIds[0] < 0 && e.pointerCount == 2 && !isStylus(e, 0) && !isStylus(e, 1) &&
                    e.eventTime - e.downTime < 120
                ) {
                    pinchIds[0] = e.getPointerId(0)
                    pinchIds[1] = e.getPointerId(1)
                    arb.claimForGesture(pinchIds.toList())
                    startPinchAt(e)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pinchIds[0] >= 0) {
                    pinchMoveAt(e)
                } else {
                    for (i in 0 until e.pointerCount) {
                        val list = ArrayList<TouchSample>(e.historySize + 1)
                        for (h in 0 until e.historySize) list.add(historical(e, i, h))
                        list.add(sampleOf(e, i, e.eventTime))
                        arb.move(e.getPointerId(i), list)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val i = e.actionIndex
                arb.up(e.getPointerId(i), sampleOf(e, i, e.eventTime), canceledByAndroid(e))
                if (e.actionMasked == MotionEvent.ACTION_UP) pinchIds[0] = -1
            }
            MotionEvent.ACTION_CANCEL -> {
                if (canceledByAndroid(e)) {
                    for (i in 0 until e.pointerCount) arb.up(e.getPointerId(i), null, true)
                } else {
                    arb.cancelAll()
                }
                pinchIds[0] = -1
            }
        }
        schedulePalm()
        if (showTouches) invalidate()
        return true
    }

    /** Scores the contacts in question on the background thread, then applies the verdicts here. */
    private fun schedulePalm() {
        val arb = arbiter ?: return
        if (palmBusy) {
            palmAgain = true
            return
        }
        val now = SystemClock.uptimeMillis()
        val snap = arb.snapshot(now)
        if (snap.isEmpty()) {
            arb.tick(now)
            return
        }
        val handler = palmHandler
        if (palmSynchronous || handler == null) {
            arb.apply(snap.mapValues { score(it.value) }, now)
            if (arb.tick(now)) postDelayed(rescore, 16)
            return
        }
        palmBusy = true
        handler.post {
            val scores = snap.mapValues { score(it.value) }
            post {
                palmBusy = false
                val t = SystemClock.uptimeMillis()
                arb.apply(scores, t)
                val more = arb.tick(t)
                removeCallbacks(rescore)
                if (palmAgain || more) {
                    palmAgain = false
                    postDelayed(rescore, 16)  // keep judging still contacts about once a frame
                }
                if (showTouches) invalidate()
            }
        }
    }

    private fun score(f: FloatArray): Float = model()?.predict(f) ?: PalmModel.heuristic(f)

    private fun startPinchAt(e: MotionEvent) {
        val a = e.findPointerIndex(pinchIds[0])
        val b = e.findPointerIndex(pinchIds[1])
        if (a < 0 || b < 0) return
        pinchCx = (e.getX(a) + e.getX(b)) / 2
        pinchCy = (e.getY(a) + e.getY(b)) / 2
        pinchSpan = hypot(e.getX(a) - e.getX(b), e.getY(a) - e.getY(b))
    }

    private fun pinchMoveAt(e: MotionEvent) {
        val a = e.findPointerIndex(pinchIds[0])
        val b = e.findPointerIndex(pinchIds[1])
        if (a < 0 || b < 0) return
        val cx = (e.getX(a) + e.getX(b)) / 2
        val cy = (e.getY(a) + e.getY(b)) / 2
        val span = hypot(e.getX(a) - e.getX(b), e.getY(a) - e.getY(b))
        panX += cx - pinchCx
        panY += cy - pinchCy
        if (pinchSpan > 10f && span > 10f) zoomAround(cx, cy, span / pinchSpan)
        pinchCx = cx
        pinchCy = cy
        pinchSpan = span
        clampPan()
        invalidate()
    }

    private val touchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val touchText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private fun drawTouches(canvas: Canvas) {
        val arb = arbiter ?: return
        touchPaint.strokeWidth = 2f * density
        touchText.textSize = 11f * density
        for (t in arb.tracks()) {
            if (t.up) continue
            val sm = t.last
            touchPaint.color = when (t.state) {
                PalmTrack.State.DRAWING -> 0xFF34C759.toInt()
                PalmTrack.State.REJECTED -> 0xFFFF3B30.toInt()
                PalmTrack.State.GESTURE -> 0xFF0A84FF.toInt()
                else -> 0xFFAAAAAA.toInt()
            }
            val r = max(sm.major / 2f, 12f * density)
            canvas.drawCircle(sm.x, sm.y, r, touchPaint)
            val label = if (t.stylus) "pen" else if (t.score < 0f) "?" else String.format(Locale.US, "%.2f", t.score)
            canvas.drawText(label, sm.x + r + 4f * density, sm.y, touchText)
        }
    }

    private fun singleTouch(event: MotionEvent): Boolean =
        if (tool == Tool.POINTER) pointerTouch(event) else drawTouch(event)

    private fun drawTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startStroke(event.x, event.y, event.eventTime, penInfo(event, 0, -1))
            MotionEvent.ACTION_MOVE -> {
                val stroke = current ?: return true
                if (stroke.style.tool != Tool.LINE) {
                    for (i in 0 until event.historySize) {
                        addPoint(event.getHistoricalX(i), event.getHistoricalY(i), event.getHistoricalEventTime(i), penInfo(event, 0, i))
                    }
                }
                addPoint(event.x, event.y, event.eventTime, penInfo(event, 0, -1))
                buildPath(livePath, current!!.points)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endStroke()
        }
        return true
    }

    /** View coordinates -> 0..1 on the computer screen (zoom aware). */
    private fun norm(x: Float, y: Float) = PointF(
        ((x - content.left - panX) / zoom / content.width()).coerceIn(0f, 1f),
        ((y - content.top - panY) / zoom / content.height()).coerceIn(0f, 1f),
    )

    private fun fmt(cmd: Char, p: PointF) = String.format(Locale.US, "%c %.5f %.5f", cmd, p.x, p.y)

    private fun startStroke(x: Float, y: Float, t: Long = SystemClock.uptimeMillis(), pen: PenInfo? = null) {
        if (content.width() <= 0f) return
        if (tabletMode) {
            tabletStart(x, y, t, pen)
            return
        }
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

    private fun addPoint(x: Float, y: Float, t: Long = SystemClock.uptimeMillis(), pen: PenInfo? = null) {
        val stroke = current ?: return
        val p = norm(x, y)
        if (tabletMode) {
            tabletMove(stroke, p, t, pen)
            return
        }
        if (stroke.style.tool == Tool.LINE) {  // keep just the start and the latest end point
            val end = stroke.points.last()
            if (hypot((p.x - end.x) * content.width(), (p.y - end.y) * content.height()) * zoom < 0.75f) return
            if (stroke.points.size > 1) stroke.points[1] = p else stroke.points.add(p)
            listener?.onDrawCommand(fmt('M', p))
            return
        }
        val last = stroke.points.last()
        // ignore sub-pixel jitter (in content pixels)
        if (hypot((p.x - last.x) * content.width(), (p.y - last.y) * content.height()) * zoom < 0.75f) return
        stroke.points.add(p)
        listener?.onDrawCommand(fmt('M', p))
    }

    private fun endStroke() {
        val stroke = current ?: return
        current = null
        if (tabletMode) {
            tabletEnd(stroke)
            return
        }
        listener?.onDrawCommand("U")
        buildPath(tmpPath, stroke.points)
        inkCanvas?.drawPath(tmpPath, paintFor(stroke.style))
        strokes.add(stroke)
        livePath.reset()
        invalidate()
    }

    // ------------------------------------------------------------------
    // pen tablet mode: the phone is a drawing tablet for Krita, Photoshop, GIMP...
    // ------------------------------------------------------------------
    /** What a stylus reports besides the position. */
    class PenInfo(val pressure: Float, val tiltX: Float, val tiltY: Float, val eraser: Boolean, val barrel: Boolean)

    /** Strokes go to the app under the pen (T commands) instead of being drawn on the screen. */
    var tabletMode = false
        set(value) {
            if (field == value) return
            endStroke()
            field = value
            arbiter = null  // waits for a verdict in tablet mode (strokes can't be taken back there)
            fading.clear()
            invalidate()
        }

    /** Finger / rubber pen pressure: a fixed level, optionally lighter when moving fast. */
    var fingerPressure = 0.6f
    var pressureFromSpeed = false

    private var mmPerPx = 25.4f / 400f
    private var stylusHovering = false
    private var lastStylusTime = -10_000L
    private var tabletStylus = false        // the current tablet stroke comes from a real stylus
    private var lastPenT = 0L
    private var lastPenP: PointF? = null
    private var speedP = 1f
    private class Fading(val stroke: Stroke, val end: Long)
    private val fading = ArrayList<Fading>()
    private val trailStyle get() = Style(0xFFFFFFFF.toInt(), 2.5f / 1080f, Tool.PEN)

    private fun penInfo(e: MotionEvent, i: Int, h: Int): PenInfo? {
        val type = e.getToolType(i)
        if (type != MotionEvent.TOOL_TYPE_STYLUS && type != MotionEvent.TOOL_TYPE_ERASER) return null
        val pressure = if (h < 0) e.getPressure(i) else e.getHistoricalPressure(i, h)
        val tilt = if (h < 0) e.getAxisValue(MotionEvent.AXIS_TILT, i) else e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, h)
        val orient = if (h < 0) e.getOrientation(i) else e.getHistoricalOrientation(i, h)
        val deg = Math.toDegrees(tilt.toDouble())
        return PenInfo(
            pressure.coerceIn(0f, 1f),
            (deg * kotlin.math.sin(orient.toDouble())).toFloat(),
            (-deg * kotlin.math.cos(orient.toDouble())).toFloat(),
            type == MotionEvent.TOOL_TYPE_ERASER,
            (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0,
        )
    }

    private fun tabletTouch(e: MotionEvent): Boolean {
        val stylusIndex = (0 until e.pointerCount).firstOrNull {
            e.getToolType(it) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(it) == MotionEvent.TOOL_TYPE_ERASER
        }
        if (stylusIndex != null) {  // a real stylus: it alone draws, with its pressure and tilt
            lastStylusTime = e.eventTime
            stylusTouch(e, stylusIndex)
            return true
        }
        if (e.eventTime - lastStylusTime < 600) return true  // the hand resting after the stylus lifted
        if (palmRejection) return palmTouch(e)
        if (zoomEnabled) return zoomTouch(e)
        return drawTouch(e)
    }

    private fun stylusTouch(e: MotionEvent, i: Int) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                if (e.actionIndex == i) startStroke(e.getX(i), e.getY(i), e.eventTime, penInfo(e, i, -1))
            MotionEvent.ACTION_MOVE -> {
                for (h in 0 until e.historySize) addPoint(e.getHistoricalX(i, h), e.getHistoricalY(i, h), e.getHistoricalEventTime(h), penInfo(e, i, h))
                addPoint(e.getX(i), e.getY(i), e.eventTime, penInfo(e, i, -1))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL ->
                if (e.actionMasked == MotionEvent.ACTION_CANCEL || e.actionIndex == i) endStroke()
        }
    }

    /** A stylus near the screen (not touching) moves the pen in the app, like a real tablet. */
    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (!tabletMode || current != null) return super.onHoverEvent(e)
        val info = penInfo(e, 0, -1) ?: return super.onHoverEvent(e)
        val p = norm(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                stylusHovering = true
                sendPen('H', p, 0f, info)
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                stylusHovering = false
                sendPen('L', p, 0f, info)
            }
        }
        return true
    }

    private fun sendPen(state: Char, p: PointF, pressure: Float, pen: PenInfo?) {
        val eraser = pen?.eraser ?: (tool == Tool.ERASER)
        val flags = (if (eraser) 1 else 0) or (if (pen?.barrel == true) 2 else 0)
        listener?.onMouseCommand(
            String.format(Locale.US, "T %c %.5f %.5f %.3f %.0f %.0f %d", state, p.x, p.y, pressure, pen?.tiltX ?: 0f, pen?.tiltY ?: 0f, flags),
        )
    }

    /** Pressure for a finger or rubber pen (no pressure sensor): fixed, or lighter when fast. */
    private fun fingerPressureAt(p: PointF, t: Long): Float {
        if (!pressureFromSpeed) return fingerPressure
        val last = lastPenP
        if (last != null && t > lastPenT) {
            val mm = hypot((p.x - last.x) * content.width(), (p.y - last.y) * content.height()) / zoom * mmPerPx
            val speed = mm * 1000f / (t - lastPenT)  // mm/s
            val target = (1.1f - speed / 250f).coerceIn(0.35f, 1f)
            speedP += (target - speedP) * 0.3f
        }
        return (fingerPressure * speedP).coerceIn(0.05f, 1f)
    }

    private fun tabletStart(x: Float, y: Float, t: Long, pen: PenInfo?) {
        val p = norm(x, y)
        tabletStylus = pen != null
        speedP = 1f
        lastPenP = p
        lastPenT = t
        val pressure = pen?.pressure ?: fingerPressureAt(p, t)
        if (!stylusHovering) sendPen('H', p, 0f, pen)  // a finger has no hover: come near first
        sendPen('D', p, pressure, pen)
        val st = Stroke(trailStyle)
        st.points.add(p)
        current = st
        buildPath(livePath, st.points)
        invalidate()
    }

    private fun tabletMove(st: Stroke, p: PointF, t: Long, pen: PenInfo?) {
        val last = st.points.last()
        if (hypot((p.x - last.x) * content.width(), (p.y - last.y) * content.height()) * zoom < 0.75f) return
        val pressure = pen?.pressure ?: fingerPressureAt(p, t)
        lastPenP = p
        lastPenT = t
        st.points.add(p)
        sendPen('M', p, pressure, pen)
    }

    private fun tabletEnd(st: Stroke) {
        val p = st.points.last()
        val info = if (tabletStylus) PenInfo(0f, 0f, 0f, tool == Tool.ERASER, false) else null
        sendPen('U', p, 0f, info)
        if (!tabletStylus || !stylusHovering) sendPen('L', p, 0f, info)  // a finger leaves at once
        fading.add(Fading(st, SystemClock.uptimeMillis()))
        livePath.reset()
        invalidate()
    }

    /** The last tablet strokes on the phone, fading out: the real ones are in the app. */
    private fun drawFading(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        fading.removeAll { now - it.end > FADE_MS }
        if (fading.isEmpty()) return
        for (f in fading) {
            val alpha = 1f - (now - f.end).toFloat() / FADE_MS
            buildPath(tmpPath, f.stroke.points)
            val paint = paintFor(f.stroke.style)
            paint.alpha = (alpha * 200).toInt()
            canvas.drawPath(tmpPath, paint)
        }
        postInvalidateOnAnimation()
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
        pointerNorm = p
        listener?.onMouseCommand(String.format(Locale.US, "MA %.5f %.5f", p.x, p.y))
        invalidate()
    }

    // ------------------------------------------------------------------
    // zoom gestures
    // ------------------------------------------------------------------
    /**
     * With zoom on, one finger draws (or points) and two fingers zoom/pan. The first ~70 ms of a
     * touch are held back: if a second finger arrives in that time it was a pinch, and nothing
     * is drawn or sent.
     */
    private fun zoomTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                when {
                    !resetRect.isEmpty && resetRect.contains(e.x, e.y) -> {
                        resetZoom()
                        gesture = Gesture.DONE
                    }
                    !minimapRect.isEmpty && minimapRect.contains(e.x, e.y) -> {
                        gesture = Gesture.MINIMAP
                        minimapJump(e.x, e.y)
                    }
                    else -> {
                        gesture = Gesture.PENDING
                        pending.clear()
                        pending.add(PointF(e.x, e.y))
                        pendingDownTime = e.downTime
                        postDelayed(commitPending, 70)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture == Gesture.PENDING || gesture == Gesture.NONE) {
                    removeCallbacks(commitPending)
                    pending.clear()
                    startPinch(e)
                } // while drawing, extra fingers are ignored: the stroke follows the first one
            }
            MotionEvent.ACTION_MOVE -> when (gesture) {
                Gesture.PENDING -> {
                    for (i in 0 until e.historySize) pending.add(PointF(e.getHistoricalX(i), e.getHistoricalY(i)))
                    pending.add(PointF(e.x, e.y))
                    val first = pending.first()
                    if (hypot(e.x - first.x, e.y - first.y) > touchSlop / 2) commit(e.eventTime)
                }
                Gesture.SINGLE -> singleTouch(e)
                Gesture.PINCH -> if (e.pointerCount >= 2) pinchMove(e)
                Gesture.MINIMAP -> minimapJump(e.x, e.y)
                else -> Unit
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (gesture == Gesture.PINCH && e.pointerCount - 1 < 2) {
                    endPinch(e)
                    gesture = Gesture.DONE  // ignore the finger left on the screen
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(commitPending)
                when (gesture) {
                    Gesture.PENDING -> {  // a quick tap: a dot, or a click with the pointer tool
                        commit(e.eventTime)
                        singleTouch(e)
                    }
                    Gesture.SINGLE -> singleTouch(e)
                    else -> Unit
                }
                gesture = Gesture.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(commitPending)
                if (gesture == Gesture.SINGLE) singleTouch(e)
                pending.clear()
                gesture = Gesture.NONE
            }
        }
        return true
    }

    /** Replays the held-back samples as a normal one-finger touch. */
    private fun commit(time: Long) {
        removeCallbacks(commitPending)
        if (pending.isEmpty()) return
        gesture = Gesture.SINGLE
        val first = pending.first()
        val down = MotionEvent.obtain(pendingDownTime, pendingDownTime, MotionEvent.ACTION_DOWN, first.x, first.y, 0)
        singleTouch(down)
        down.recycle()
        for (i in 1 until pending.size) {
            val mv = MotionEvent.obtain(pendingDownTime, time, MotionEvent.ACTION_MOVE, pending[i].x, pending[i].y, 0)
            singleTouch(mv)
            mv.recycle()
        }
        pending.clear()
    }

    private fun startPinch(e: MotionEvent) {
        gesture = Gesture.PINCH
        pinchCx = (e.getX(0) + e.getX(1)) / 2
        pinchCy = (e.getY(0) + e.getY(1)) / 2
        pinchSpan = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        pinchStart = e.eventTime
        pinchTravel = 0f
    }

    private fun pinchMove(e: MotionEvent) {
        val cx = (e.getX(0) + e.getX(1)) / 2
        val cy = (e.getY(0) + e.getY(1)) / 2
        val span = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        panX += cx - pinchCx  // two-finger drag moves
        panY += cy - pinchCy
        if (pinchSpan > 10f && span > 10f) zoomAround(cx, cy, span / pinchSpan)  // pinch zooms
        pinchTravel += hypot(cx - pinchCx, cy - pinchCy) + abs(span - pinchSpan)
        pinchCx = cx
        pinchCy = cy
        pinchSpan = span
        clampPan()
        invalidate()
    }

    private fun endPinch(e: MotionEvent) {
        // the pointer tool keeps its quick two-finger tap = right click
        if (tool == Tool.POINTER && e.eventTime - pinchStart < 300 && pinchTravel < touchSlop) {
            listener?.onMouseCommand("MB 1 1")
            listener?.onMouseCommand("MB 1 0")
        }
    }

    /** Zooms by [factor] keeping the point under (fx, fy) in place. */
    private fun zoomAround(fx: Float, fy: Float, factor: Float) {
        val lx = (fx - content.left - panX) / zoom
        val ly = (fy - content.top - panY) / zoom
        var z = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        if (z < 1.02f) z = 1f
        panX = fx - content.left - lx * z
        panY = fy - content.top - ly * z
        zoom = z
    }

    private fun clampPan() {
        val cw = content.width()
        val ch = content.height()
        panX = panX.coerceIn(min(0f, cw - cw * zoom), 0f)
        panY = panY.coerceIn(min(0f, ch - ch * zoom), 0f)
    }

    private fun minimapJump(x: Float, y: Float) {
        if (minimapRect.isEmpty) return
        val cw = content.width()
        val ch = content.height()
        val lx = (x - minimapRect.left) / minimapRect.width() * cw
        val ly = (y - minimapRect.top) / minimapRect.height() * ch
        panX = cw / 2 - lx * zoom  // centre the view on that spot
        panY = ch / 2 - ly * zoom
        clampPan()
        invalidate()
    }

    private fun resetZoom() {
        zoom = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    /** Width preview helper for the size picker (in view pixels). */
    fun pixelsFor(widthFraction: Float): Float = max(1f, widthFraction * max(1f, content.height()) * zoom)

    private companion object {
        const val MAX_ZOOM = 8f
        const val FADE_MS = 1200L
    }
}
