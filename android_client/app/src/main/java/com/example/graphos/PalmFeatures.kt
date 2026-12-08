package com.example.graphos

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Palm rejection, part 1: what we know about each finger/pen/palm contact, and the numbers
 * ("features") the palm model looks at.
 *
 * Everything is measured in millimetres (from the screen's dpi) or relative to the other
 * contacts and to earlier contacts, never in pixels or screen positions, so the same model works
 * on any screen size or resolution. Contact sizes are reported very differently by different
 * touchscreens, so they are also compared with what this phone reported for earlier pen strokes
 * ([SessionRef]): the model adapts to the phone while it is used, with no calibration step.
 *
 * Plain Kotlin (no Android types): the same code runs in the app, in unit tests and in training.
 */

/** One sample of one contact. x/y in pixels, major/minor in pixels (touchMajor/touchMinor). */
class TouchSample(
    val t: Long,
    val x: Float,
    val y: Float,
    val major: Float,
    val minor: Float,
    val pressure: Float,
    val size: Float,
)

/** One contact, from touch-down to lift. */
class PalmTrack(val id: Int, val downTime: Long, val stylus: Boolean) {
    enum class State { CANDIDATE, DRAWING, REJECTED, DONE, GESTURE }

    val samples = ArrayList<TouchSample>()
    var state = State.CANDIDATE
    var score = -1f          // smoothed palm probability, -1 = not scored yet
    var up = false
    var upTime = 0L
    var stroke: Any? = null  // the stroke it drew, while it may still be retracted
    var sent = 0             // samples already given to the stroke
    var label = -1           // training only: 1 = palm, 0 = pen

    val first get() = samples.first()
    val last get() = samples.last()
}

/** What this phone reported for earlier contacts: lets sizes be judged relative to this screen. */
class SessionRef {
    private var penLogMajor = 0.0
    private var penCount = 0
    private var allLogMajor = 0.0
    private var allCount = 0

    /** Typical size of an accepted pen stroke on this phone (mm), or 0 if none yet. */
    val penMajor: Float get() = if (penCount == 0) 0f else kotlin.math.exp(penLogMajor).toFloat()
    val anyMajor: Float get() = if (allCount == 0) 0f else kotlin.math.exp(allLogMajor).toFloat()

    fun addPen(majorMm: Float) {
        if (majorMm <= 0f) return
        val w = 1.0 / min(penCount + 1, 20)  // running mean of the last ~20 strokes, in log space
        penLogMajor = if (penCount == 0) ln(majorMm.toDouble()) else penLogMajor * (1 - w) + ln(majorMm.toDouble()) * w
        penCount++
    }

    fun addAny(majorMm: Float) {
        if (majorMm <= 0f) return
        val w = 1.0 / min(allCount + 1, 50)
        allLogMajor = if (allCount == 0) ln(majorMm.toDouble()) else allLogMajor * (1 - w) + ln(majorMm.toDouble()) * w
        allCount++
    }
}

class PalmFeatures(
    /** millimetres per pixel (25.4 / dpi). */
    private val mmPerPx: Float,
    private val widthPx: Float,
    private val heightPx: Float,
) {
    fun mm(px: Float) = px * mmPerPx

    /**
     * Features of [t] at time [now], given the other contacts on the screen. Keep in sync with
     * [NAMES]: the trained model depends on the order.
     */
    fun of(t: PalmTrack, all: Collection<PalmTrack>, now: Long, ref: SessionRef): FloatArray {
        val f = FloatArray(COUNT)
        val s = t.last
        val majorMm = mm(s.major)
        val minorMm = mm(s.minor)
        f[0] = ln1p(majorMm)
        f[1] = ln1p(minorMm)
        f[2] = if (s.minor > 0f && s.major > 0f) clamp(ln(s.major / s.minor), 0f, 3f) else 0f
        f[3] = clamp(s.size, 0f, 1f)
        f[4] = clamp(s.pressure, 0f, 2f)
        val refMm = if (ref.penMajor > 0f) ref.penMajor else ref.anyMajor
        f[5] = if (refMm > 0f && majorMm > 0f) clamp(ln(majorMm / refMm), -3f, 3f) else 0f

        val others = all.filter { it !== t && it.samples.isNotEmpty() && (!it.up || now - it.upTime < 150) }
        if (others.isNotEmpty()) {
            val om = others.map { mm(it.last.major) }.filter { it > 0f }.sorted()
            if (om.isNotEmpty() && majorMm > 0f) f[6] = clamp(ln(majorMm / om[om.size / 2]), -3f, 3f)
            val op = others.map { it.last.pressure }.sorted()
            f[7] = clamp(s.pressure - op[op.size / 2], -1f, 1f)
            val earliest = others.minOf { it.downTime }
            f[14] = tanh((t.downTime - earliest) / 300f)
            val topY = others.minOf { it.last.y }
            f[15] = tanh(mm(s.y - topY) / 30f)
            var nearest = Float.MAX_VALUE
            var nearestDx = 0f
            for (o in others) {
                val d = hypot(o.last.x - s.x, o.last.y - s.y)
                if (d < nearest) {
                    nearest = d
                    nearestDx = abs(o.last.x - s.x)
                }
            }
            f[16] = tanh(mm(nearest) / 40f)
            f[17] = tanh(mm(nearestDx) / 40f)
        } else {
            f[16] = 1f
            f[17] = 1f
        }
        f[13] = min(others.size, 4) / 4f

        val age = (if (t.up) t.upTime else now) - t.downTime
        f[8] = ln1p(max(0L, age).toFloat()) / 8f
        var path = 0f
        for (i in 1 until t.samples.size) path += hypot(t.samples[i].x - t.samples[i - 1].x, t.samples[i].y - t.samples[i - 1].y)
        f[9] = ln1p(mm(path)) / 5f
        f[10] = ln1p(mm(hypot(s.x - t.first.x, s.y - t.first.y))) / 5f

        // recent speed (last 80 ms) and how far it moved in the last 150 ms
        val end = s.t
        var i = t.samples.size - 1
        while (i > 0 && end - t.samples[i - 1].t <= 80) i--
        val a = t.samples[i]
        val dt = (end - a.t).coerceAtLeast(1)
        f[11] = ln1p(mm(hypot(s.x - a.x, s.y - a.y)) * 1000f / dt) / 7f
        var maxD = 0f
        for (j in t.samples.indices.reversed()) {
            val q = t.samples[j]
            if (end - q.t > 150) break
            maxD = max(maxD, hypot(q.x - s.x, q.y - s.y))
        }
        f[12] = ln1p(mm(maxD)) / 4f

        val edge = minOf(s.x, s.y, widthPx - s.x, heightPx - s.y).coerceAtLeast(0f)
        f[18] = tanh(mm(edge) / 15f)
        f[19] = if (t.first.major > 0f && s.major > 0f) clamp(ln(s.major / t.first.major), -2f, 2f) else 0f
        var sum = 0f
        var sq = 0f
        for (q in t.samples) {
            sum += q.major
            sq += q.major * q.major
        }
        val mean = sum / t.samples.size
        f[20] = if (mean > 0f) clamp(sqrt(max(0f, sq / t.samples.size - mean * mean)) / mean, 0f, 2f) else 0f
        f[21] = if (t.up) 1f else 0f
        f[22] = ln1p(t.samples.size.toFloat()) / 5f
        return f
    }

    companion object {
        const val COUNT = 23
        val NAMES = listOf(
            "log_major_mm", "log_minor_mm", "elongation", "size", "pressure", "major_vs_this_phone",
            "major_vs_others", "pressure_vs_others", "age", "path", "displacement", "speed",
            "recent_motion", "others", "landed_after_others", "below_others", "nearest_other",
            "nearest_other_dx", "edge_distance", "growth", "size_wobble", "lifted", "samples",
        )

        private fun ln1p(v: Float) = ln(1f + max(0f, v))
        private fun clamp(v: Float, lo: Float, hi: Float) = if (v.isNaN()) 0f else min(hi, max(lo, v))
    }
}
