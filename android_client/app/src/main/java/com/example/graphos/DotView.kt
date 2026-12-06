package com.example.graphos

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/** A filled circle with a thin ring: colour swatches and brush-size previews. */
class DotView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var color: Int = Color.WHITE
        set(v) { field = v; invalidate() }

    /** 0..1 of the available radius. */
    var fraction: Float = 1f
        set(v) { field = v.coerceIn(0.05f, 1f); invalidate() }

    var selected2: Boolean = false
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val max = min(cx, cy) - 2f * density
        fill.color = color
        canvas.drawCircle(cx, cy, max * fraction, fill)
        if (fraction >= 0.99f || selected2) {
            ring.color = if (selected2) Color.WHITE else 0x55FFFFFF
            canvas.drawCircle(cx, cy, max, ring)
        }
    }
}
