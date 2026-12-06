package com.example.graphos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Local drawing surface. Instead of producing screenshots, it reports every pen movement
 * as normalised (0..1) desktop coordinates to a [StrokeListener].
 *
 * Ink is drawn incrementally into an off-screen bitmap, so redrawing costs the same no matter
 * how much has been drawn (the old version re-rendered one ever-growing Path every frame).
 */
class DrawingView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    interface StrokeListener {
        fun onPenDown(x: Float, y: Float)
        fun onPenMove(x: Float, y: Float)
        fun onPenUp()
        fun onClear()
    }

    var strokeListener: StrokeListener? = null

    private val paint = Paint().apply {
        color = Color.WHITE
        isAntiAlias = true
        strokeWidth = 10f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private var bitmap: Bitmap? = null
    private var bitmapCanvas: Canvas? = null
    private var lastX = 0f
    private var lastY = 0f
    private var penDown = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val newBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap?.let { Canvas(newBitmap).drawBitmap(it, 0f, 0f, null) }
        bitmap = newBitmap
        bitmapCanvas = Canvas(newBitmap)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        bitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                penDown = true
                lastX = event.x
                lastY = event.y
                bitmapCanvas?.drawPoint(lastX, lastY, paint)
                toDesktop(lastX, lastY) { x, y -> strokeListener?.onPenDown(x, y) }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (penDown) {
                // Android batches several touch samples into one MOVE event; use them all
                // so fast strokes stay smooth instead of turning into straight polygons.
                for (i in 0 until event.historySize) {
                    lineTo(event.getHistoricalX(i), event.getHistoricalY(i))
                }
                lineTo(event.x, event.y)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (penDown) {
                penDown = false
                strokeListener?.onPenUp()
            }
        }
        return true
    }

    private fun lineTo(x: Float, y: Float) {
        if (x == lastX && y == lastY) return
        bitmapCanvas?.drawLine(lastX, lastY, x, y, paint)
        lastX = x
        lastY = y
        toDesktop(x, y) { dx, dy -> strokeListener?.onPenMove(dx, dy) }
    }

    /**
     * The phone is held sideways. The old code rotated the whole bitmap 90° clockwise before
     * sending it; this applies the same rotation to a single point:
     * (x, y) in a w×h view  ->  (1 - y/h, x/w) on the desktop.
     */
    private inline fun toDesktop(x: Float, y: Float, block: (Float, Float) -> Unit) {
        if (width == 0 || height == 0) return
        val nx = 1f - (y / height).coerceIn(0f, 1f)
        val ny = (x / width).coerceIn(0f, 1f)
        block(nx, ny)
    }

    fun clear() {
        bitmap?.eraseColor(Color.TRANSPARENT)
        penDown = false
        invalidate()
        strokeListener?.onClear()
    }
}
