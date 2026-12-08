package com.example.graphos

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Records real touches for training the palm model (tools/palm/README.md).
 *
 * Shows a line; the user traces it with their pen while resting their hand the way they normally
 * would. Every touch is saved raw. The contact that followed the line is the pen and everything
 * else is a palm or stray touch, so the recordings label themselves. "Share" sends the file
 * (e.g. to the computer, by email or a chat app).
 */
class RecordTouchesActivity : AppCompatActivity() {
    private lateinit var recorder: RecorderView
    private lateinit var counter: TextView
    private val sessions = ArrayList<TouchSession>()
    private val file by lazy {
        val dir = File(getExternalFilesDir(null) ?: filesDir, "palm").apply { mkdirs() }
        File(dir, "touches-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt")
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val dp = resources.displayMetrics.density
        recorder = RecorderView(this)
        counter = TextView(this).apply { setTextColor(ContextCompat.getColor(context, R.color.text_secondary)) }
        val hint = TextView(this).apply {
            setText(R.string.record_hint)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun button(text: Int, click: () -> Unit) = MaterialButton(this).apply {
            setText(text)
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = (8 * dp).toInt() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * dp).toInt(), (6 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
            setBackgroundColor(0xCC15171C.toInt())
            addView(hint)
            addView(counter)
            addView(button(R.string.record_retry) { recorder.newTarget(keep = true) })
            addView(button(R.string.record_next) { saveCurrent(); recorder.newTarget(keep = false) })
            addView(button(R.string.record_share) { saveCurrent(); share() })
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.background))
            addView(recorder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        })
        WindowInsetsControllerCompat(window, recorder).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        updateCounter()
    }

    private fun saveCurrent() {
        val s = recorder.take() ?: return
        sessions.add(s)
        file.bufferedWriter().use { w -> for (x in sessions) x.write(w) }
        updateCounter()
    }

    private fun updateCounter() {
        counter.text = resources.getQuantityString(R.plurals.record_count, sessions.size, sessions.size)
    }

    private fun share() {
        if (sessions.isEmpty()) return
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, getString(R.string.record_share)))
    }

    /** The drawing surface: shows the target line and every contact's trail, records all of it. */
    class RecorderView(context: Context) : View(context) {
        private val events = ArrayList<TouchEvent>()
        private var target: List<Pair<Float, Float>> = emptyList()
        private val targetPath = Path()
        private val trails = HashMap<Int, Path>()
        private val done = ArrayList<Path>()
        private val rnd = Random(System.nanoTime())
        private val density = resources.displayMetrics.density
        private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 10f * density; color = 0x664F7CFF; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2f * density; color = Color.WHITE; strokeCap = Paint.Cap.ROUND
        }
        private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF34C759.toInt() }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (target.isEmpty()) newTarget(keep = false)
        }

        /** A new line to trace (or the same one again with [keep], after a bad try). */
        fun newTarget(keep: Boolean) {
            events.clear()
            trails.clear()
            done.clear()
            if (!keep || target.isEmpty()) target = makeTarget()
            targetPath.reset()
            if (target.isNotEmpty()) {
                targetPath.moveTo(target[0].first, target[0].second)
                for (q in target.drop(1)) targetPath.lineTo(q.first, q.second)
            }
            invalidate()
        }

        /** The recording of the current line, if anything was touched. */
        fun take(): TouchSession? {
            if (events.none { it.kind == 'D' }) return null
            val dm = resources.displayMetrics
            var dpi = (dm.xdpi + dm.ydpi) / 2f
            if (dpi < 100f || dpi > 900f) dpi = dm.densityDpi.toFloat()
            return TouchSession(width.toFloat(), height.toFloat(), 25.4f / dpi, ArrayList(events), target, "${Build.MANUFACTURER} ${Build.MODEL}")
        }

        private fun makeTarget(): List<Pair<Float, Float>> {
            val w = width.toFloat()
            val h = height.toFloat()
            val top = 70f * density
            val pts = ArrayList<Pair<Float, Float>>()
            when (rnd.nextInt(4)) {
                0 -> {  // a wave
                    val y0 = top + rnd.nextFloat() * (h - top) * 0.8f + 20f * density
                    val amp = (20f + rnd.nextFloat() * 50f) * density
                    val x0 = w * (0.1f + rnd.nextFloat() * 0.2f)
                    val x1 = w * (0.6f + rnd.nextFloat() * 0.3f)
                    val waves = 1f + rnd.nextFloat() * 3f
                    for (i in 0..80) {
                        val t = i / 80f
                        pts.add(x0 + (x1 - x0) * t to (y0 + amp * sin(t * waves * 2 * PI).toFloat()).coerceIn(top, h - 10f))
                    }
                }
                1 -> {  // a loop
                    val cx = w * (0.25f + rnd.nextFloat() * 0.5f)
                    val cy = top + (h - top) * (0.3f + rnd.nextFloat() * 0.4f)
                    val r = (25f + rnd.nextFloat() * 60f) * density
                    for (i in 0..80) {
                        val a = i / 80f * 2 * PI * 1.1
                        pts.add(cx + r * cos(a).toFloat() to (cy + r * 0.7f * sin(a).toFloat()).coerceIn(top, h - 10f))
                    }
                }
                2 -> {  // a zigzag, like handwriting
                    var x = w * (0.1f + rnd.nextFloat() * 0.3f)
                    val y = top + (h - top) * (0.2f + rnd.nextFloat() * 0.6f)
                    val step = (12f + rnd.nextFloat() * 18f) * density
                    val hh = (12f + rnd.nextFloat() * 25f) * density
                    for (i in 0..16) {
                        pts.add(x to (if (i % 2 == 0) y else y - hh).coerceIn(top, h - 10f))
                        x += step
                    }
                }
                else -> {  // a short dash (quick strokes, like accents or dots)
                    val x = w * (0.1f + rnd.nextFloat() * 0.75f)
                    val y = top + (h - top) * (0.1f + rnd.nextFloat() * 0.8f)
                    val len = (10f + rnd.nextFloat() * 15f) * density
                    pts.add(x to y)
                    pts.add(x + len to y + len * 0.3f)
                }
            }
            return pts
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (target.size >= 2) {
                canvas.drawPath(targetPath, targetPaint)
                canvas.drawCircle(target[0].first, target[0].second, 7f * density, startPaint)
            }
            for (p in done) canvas.drawPath(p, trailPaint)
            for (p in trails.values) canvas.drawPath(p, trailPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            fun sample(i: Int) = TouchSample(e.eventTime, e.getX(i), e.getY(i), e.getTouchMajor(i), e.getTouchMinor(i), e.getPressure(i), e.getSize(i))
            fun stylus(i: Int) = e.getToolType(i).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }
            val canceled = Build.VERSION.SDK_INT >= 33 && (e.flags and MotionEvent.FLAG_CANCELED) != 0
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val i = e.actionIndex
                    val id = e.getPointerId(i)
                    events.add(TouchEvent('D', id, stylus(i), sample(i)))
                    trails[id] = Path().apply { moveTo(e.getX(i), e.getY(i)) }
                }
                MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                    val id = e.getPointerId(i)
                    for (h in 0 until e.historySize) {
                        val s = TouchSample(
                            e.getHistoricalEventTime(h), e.getHistoricalX(i, h), e.getHistoricalY(i, h), e.getHistoricalTouchMajor(i, h),
                            e.getHistoricalTouchMinor(i, h), e.getHistoricalPressure(i, h), e.getHistoricalSize(i, h),
                        )
                        events.add(TouchEvent('M', id, stylus(i), s))
                        trails[id]?.lineTo(s.x, s.y)
                    }
                    events.add(TouchEvent('M', id, stylus(i), sample(i)))
                    trails[id]?.lineTo(e.getX(i), e.getY(i))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val i = e.actionIndex
                    val id = e.getPointerId(i)
                    events.add(TouchEvent(if (canceled) 'C' else 'U', id, stylus(i), sample(i)))
                    trails.remove(id)?.let { done.add(it) }
                }
                MotionEvent.ACTION_CANCEL -> for (i in 0 until e.pointerCount) {
                    events.add(TouchEvent(if (canceled) 'C' else 'U', e.getPointerId(i), stylus(i), sample(i)))
                    trails.remove(e.getPointerId(i))?.let { done.add(it) }
                }
            }
            invalidate()
            return true
        }
    }
}
