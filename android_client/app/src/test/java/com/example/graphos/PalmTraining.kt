package com.example.graphos

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * Palm model training: everything here runs on the computer (JVM unit tests), never on the phone.
 * See tools/palm/README.md for how to use it.
 */

/** Turns touch recordings into (features, label) rows, exactly as the phone computes them. */
object PalmData {
    class Row(val x: FloatArray, val y: Int)

    /** Features of every contact every [stepMs] (the phone scores about once per frame). */
    fun rows(session: TouchSession, stepMs: Long = 16): List<Row> {
        val labels = session.labels
        val feats = PalmFeatures(session.mmPerPx, session.widthPx, session.heightPx)
        val ref = SessionRef()
        val tracks = ArrayList<PalmTrack>()
        val live = HashMap<Int, PalmTrack>()
        val lastRow = HashMap<PalmTrack, Long>()
        val out = ArrayList<Row>()
        var downs = 0
        for (e in session.events) {
            when (e.kind) {
                'D' -> {
                    val t = PalmTrack(downs, e.s.t, e.stylus)
                    t.label = labels.getOrElse(downs) { -1 }
                    downs++
                    t.samples.add(e.s)
                    tracks.add(t)
                    live[e.pointer] = t
                    ref.addAny(feats.mm(e.s.major))
                }
                'M' -> live[e.pointer]?.samples?.add(e.s)
                'U', 'C' -> live.remove(e.pointer)?.let { t ->
                    if (e.s.x != t.last.x || e.s.y != t.last.y) t.samples.add(e.s)
                    t.up = true
                    t.upTime = e.s.t
                    if (t.label >= 0 && !t.stylus) out.add(Row(feats.of(t, tracks, e.s.t, ref), t.label))
                    if (t.label == 0) {
                        val path = t.samples.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.sum()
                        val majors = t.samples.map { it.major }.filter { it > 0f }.sorted()
                        if (feats.mm(path) >= 3f && majors.isNotEmpty()) ref.addPen(feats.mm(majors[majors.size / 2]))
                    }
                }
            }
            val now = e.s.t
            for (t in live.values) {
                if (t.label < 0 || t.stylus) continue
                val prev = lastRow[t]
                if (prev != null && now - prev < stepMs) continue
                lastRow[t] = now
                out.add(Row(feats.of(t, tracks, now, ref), t.label))
            }
            tracks.removeAll { it.up && e.s.t - it.upTime > 1000 }
        }
        return out
    }

    /**
     * Labels a guided recording: the user traced [TouchSession.target] with the pen, so the
     * contact that followed the target line is the pen (0), still or short contacts elsewhere
     * are palms / stray touches (1), and real strokes drawn off the line are left out (-1).
     */
    fun labelByTarget(session: TouchSession): List<Int> {
        val target = session.target
        require(target.size >= 2) { "no target line in this recording" }
        val tolPx = 6f / session.mmPerPx  // within 6 mm of the line
        val labels = ArrayList<Int>()
        val pts = HashMap<Int, MutableList<TouchSample>>()
        val order = ArrayList<MutableList<TouchSample>>()
        for (e in session.events) {
            when (e.kind) {
                'D' -> ArrayList<TouchSample>().also { pts[e.pointer] = it; order.add(it); it.add(e.s) }
                'M' -> pts[e.pointer]?.add(e.s)
                'U', 'C' -> pts.remove(e.pointer)?.add(e.s)
            }
        }
        val lineLen = target.zipWithNext { a, b -> hypot(b.first - a.first, b.second - a.second) }.sum()
        for (track in order) {
            val near = track.count { distToPolyline(it.x, it.y, target) < tolPx }.toFloat() / track.size
            val path = track.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.sum()
            val pathMm = path * session.mmPerPx
            labels.add(
                when {
                    // the pen: mostly on the line, and actually drawing along it
                    near > 0.8f && (path > 0.05f * lineLen || pathMm > 3f) -> 0
                    // off the line but clearly drawing: someone drew elsewhere; unclear, not used
                    pathMm > 10f -> -1
                    else -> 1  // palm, knuckle, grip, stray tap
                },
            )
        }
        return labels
    }

    private fun distToPolyline(x: Float, y: Float, line: List<Pair<Float, Float>>): Float {
        var best = Float.MAX_VALUE
        for (i in 0 until line.size - 1) {
            val (ax, ay) = line[i]
            val (bx, by) = line[i + 1]
            val dx = bx - ax
            val dy = by - ay
            val l2 = dx * dx + dy * dy
            val t = if (l2 > 0f) (((x - ax) * dx + (y - ay) * dy) / l2).coerceIn(0f, 1f) else 0f
            best = min(best, hypot(x - (ax + t * dx), y - (ay + t * dy)))
        }
        return best
    }
}

/** A small MLP trained with Adam on binary cross-entropy. */
class PalmTrainer(private val sizes: IntArray = intArrayOf(PalmFeatures.COUNT, 32, 16, 1), seed: Int = 7) {
    private val rnd = Random(seed)
    private val w = Array(sizes.size - 1) { l -> Array(sizes[l + 1]) { FloatArray(sizes[l]) { (rnd.nextFloat() * 2 - 1) * sqrt(6f / (sizes[l] + sizes[l + 1])) } } }
    private val b = Array(sizes.size - 1) { l -> FloatArray(sizes[l + 1]) }
    private val mw = Array(w.size) { l -> Array(w[l].size) { FloatArray(w[l][0].size) } }
    private val vw = Array(w.size) { l -> Array(w[l].size) { FloatArray(w[l][0].size) } }
    private val mb = Array(b.size) { l -> FloatArray(b[l].size) }
    private val vb = Array(b.size) { l -> FloatArray(b[l].size) }
    private var step = 0
    private lateinit var mean: FloatArray
    private lateinit var std: FloatArray

    fun train(rows: List<PalmData.Row>, epochs: Int = 30, batch: Int = 256, lr: Float = 2e-3f, log: (String) -> Unit = {}) {
        val n = sizes[0]
        mean = FloatArray(n) { i -> rows.map { it.x[i] }.average().toFloat() }
        std = FloatArray(n) { i ->
            val m = mean[i]
            sqrt(rows.map { (it.x[i] - m) * (it.x[i] - m) }.average().toFloat()).let { if (it < 1e-4f) 1f else it }
        }
        val pos = rows.count { it.y == 1 }.coerceAtLeast(1)
        val neg = rows.count { it.y == 0 }.coerceAtLeast(1)
        val wPos = rows.size / (2f * pos)
        val wNeg = rows.size / (2f * neg)
        val data = rows.map { r -> FloatArray(n) { (r.x[it] - mean[it]) / std[it] } to r.y }.toMutableList()
        for (ep in 0 until epochs) {
            data.shuffle(rnd)
            val rate = lr * (0.5f * (1 + cos(PI.toFloat() * ep / epochs)))  // cosine decay
            var loss = 0.0
            var i = 0
            while (i < data.size) {
                val end = min(i + batch, data.size)
                loss += batchStep(data.subList(i, end), rate, wPos, wNeg)
                i = end
            }
            if (ep % 5 == 4 || ep == epochs - 1) log("epoch ${ep + 1}/$epochs loss %.4f".format(loss / data.size))
        }
    }

    private fun batchStep(batch: List<Pair<FloatArray, Int>>, lr: Float, wPos: Float, wNeg: Float): Double {
        val gw = Array(w.size) { l -> Array(w[l].size) { FloatArray(w[l][0].size) } }
        val gb = Array(b.size) { l -> FloatArray(b[l].size) }
        var loss = 0.0
        for ((x, y) in batch) {
            val acts = ArrayList<FloatArray>()
            acts.add(x)
            var a = x
            for (l in w.indices) {
                val out = FloatArray(w[l].size)
                for (o in out.indices) {
                    var s = b[l][o]
                    val row = w[l][o]
                    for (k in a.indices) s += row[k] * a[k]
                    out[o] = if (l < w.size - 1) max(0f, s) else s
                }
                acts.add(out)
                a = out
            }
            val p = PalmModel.sigmoid(a[0]).coerceIn(1e-6f, 1 - 1e-6f)
            val cw = if (y == 1) wPos else wNeg
            loss += -cw * (if (y == 1) ln(p.toDouble()) else ln(1.0 - p))
            var delta = floatArrayOf(cw * (p - y))
            for (l in w.indices.reversed()) {
                val input = acts[l]
                val next = FloatArray(input.size)
                for (o in delta.indices) {
                    val d = delta[o]
                    if (d == 0f) continue
                    gb[l][o] += d
                    val row = w[l][o]
                    val grow = gw[l][o]
                    for (k in input.indices) {
                        grow[k] += d * input[k]
                        next[k] += d * row[k]
                    }
                }
                if (l > 0) for (k in next.indices) if (input[k] <= 0f) next[k] = 0f  // ReLU
                delta = next
            }
        }
        step++
        val b1 = 0.9f
        val b2 = 0.999f
        val c1 = 1 - Math.pow(b1.toDouble(), step.toDouble()).toFloat()
        val c2 = 1 - Math.pow(b2.toDouble(), step.toDouble()).toFloat()
        val inv = 1f / batch.size
        for (l in w.indices) {
            for (o in w[l].indices) {
                for (k in w[l][o].indices) {
                    val g = gw[l][o][k] * inv + 1e-4f * w[l][o][k]  // small weight decay
                    mw[l][o][k] = b1 * mw[l][o][k] + (1 - b1) * g
                    vw[l][o][k] = b2 * vw[l][o][k] + (1 - b2) * g * g
                    w[l][o][k] -= lr * (mw[l][o][k] / c1) / (sqrt(vw[l][o][k] / c2) + 1e-8f)
                }
                val g = gb[l][o] * inv
                mb[l][o] = b1 * mb[l][o] + (1 - b1) * g
                vb[l][o] = b2 * vb[l][o] + (1 - b2) * g * g
                b[l][o] -= lr * (mb[l][o] / c1) / (sqrt(vb[l][o] / c2) + 1e-8f)
            }
        }
        return loss
    }

    fun model(): PalmModel = PalmModel(
        mean.copyOf(), std.copyOf(),
        w.indices.map { l ->
            PalmModel.Dense(sizes[l], sizes[l + 1], Array(w[l].size) { w[l][it].copyOf() }, b[l].copyOf(), l < w.size - 1)
        },
    )
}

/**
 * Made-up but physically plausible touch sessions: a pen (cheap rubber stylus or a fingertip)
 * drawing strokes, a hand resting below/beside it (one or two palm blobs, landing before or
 * during strokes), stray knuckle/grip touches, and touchscreens that report contact sizes in
 * very different ways (scaled, coarse, constant, zero). Used to train a starting model before
 * real recordings exist, and to test the arbiter.
 */
object SyntheticTouches {
    private class Contact(
        val label: Int,
        val down: Double,
        val up: Double,
        val pos: (Double) -> Pair<Double, Double>,  // mm
        val major: (Double) -> Double,                // true contact size, mm
        val elong: Double,
    )

    fun session(rnd: Random): TouchSession {
        val dpi = 300.0 + rnd.nextDouble() * 220.0
        val mmPerPx = 25.4 / dpi
        val wMm = 130.0 + rnd.nextDouble() * 70.0
        val hMm = 60.0 + rnd.nextDouble() * 20.0
        val hz = listOf(60.0, 90.0, 120.0, 120.0, 240.0)[rnd.nextInt(5)]
        val frame = 1000.0 / hz
        val rightHanded = rnd.nextDouble() < 0.85
        val fingerPen = rnd.nextDouble() < 0.25  // drawing with a fingertip instead of a rubber pen
        val penMm = if (fingerPen) 7.0 + rnd.nextDouble() * 4.0 else 4.5 + rnd.nextDouble() * 3.5

        // how this touchscreen reports sizes and pressure
        val sizeStyle = rnd.nextDouble()
        val scale = 0.5 + rnd.nextDouble() * 1.5
        val quant = 1.5 + rnd.nextDouble() * 3.0
        val constMm = 3.0 + rnd.nextDouble() * 6.0
        val pStyle = rnd.nextDouble()
        val pScale = 0.6 + rnd.nextDouble() * 0.8

        val contacts = ArrayList<Contact>()
        var t = 50.0 + rnd.nextDouble() * 200
        val strokes = 3 + rnd.nextInt(6)
        var palmUntil = -1.0
        repeat(strokes) {
            val scenario = rnd.nextDouble()
            val dur = if (rnd.nextDouble() < 0.12) 40.0 + rnd.nextDouble() * 90 else 150.0 + rnd.nextDouble() * 1300
            val speed = if (dur < 140) 3.0 else 30.0 + rnd.nextDouble() * 220
            val start = Pair(15.0 + rnd.nextDouble() * (wMm - 30), 10.0 + rnd.nextDouble() * (hMm * 0.65))
            val path = penPath(rnd, start, speed, dur, wMm, hMm)
            val penDown = t
            val penUp = t + dur
            if (scenario < 0.85) {
                contacts.add(Contact(0, penDown, penUp, { s -> path(s - penDown) },
                    { s -> penMm * (0.75 + 0.25 * min(1.0, (s - penDown) / 25.0)) * (1 + 0.03 * sin(s / 37.0)) }, 0.75 + rnd.nextDouble() * 0.25))
            }
            // the resting hand
            val hand = scenario < 0.3 || (scenario in 0.3..0.55 && rnd.nextDouble() < 0.8) || scenario >= 0.85
            if (hand && penDown > palmUntil) {
                val dx = (if (rightHanded) 1 else -1) * (15.0 + rnd.nextDouble() * 55)
                val dy = 20.0 + rnd.nextDouble() * 45
                val pd = if (scenario < 0.3) penDown - (60 + rnd.nextDouble() * 900) else penDown + rnd.nextDouble() * 350
                val pu = if (rnd.nextDouble() < 0.4) penUp + 1500 + rnd.nextDouble() * 3000 else penUp + rnd.nextDouble() * 500
                val size = 14.0 + rnd.nextDouble() * 22
                val settle = 50.0 + rnd.nextDouble() * 120
                val follow = 0.05 + rnd.nextDouble() * 0.25
                val wob = 0.03 + rnd.nextDouble() * 0.08
                val base = Pair(start.first + dx, start.second + dy)
                contacts.add(Contact(1, pd, pu, { s ->
                    val p = path((s - penDown).coerceIn(0.0, dur))
                    Pair(base.first + follow * (p.first - start.first) + 0.3 * sin(s / 53.0), base.second + follow * (p.second - start.second) + 0.3 * cos(s / 61.0))
                }, { s -> size * (0.5 + 0.5 * min(1.0, (s - pd) / settle)) * (1 + wob * sin(s / 29.0)) }, 0.35 + rnd.nextDouble() * 0.4))
                if (rnd.nextDouble() < 0.35) {  // a second blob (side of the hand / pinky)
                    val off = Pair((if (rightHanded) -1 else 1) * (8.0 + rnd.nextDouble() * 15), -(5.0 + rnd.nextDouble() * 15))
                    val size2 = 8.0 + rnd.nextDouble() * 12
                    val d2 = pd + rnd.nextDouble() * 200
                    contacts.add(Contact(1, d2, pu - rnd.nextDouble() * 200, { s ->
                        Pair(base.first + off.first + 0.2 * sin(s / 41.0), base.second + off.second + 0.2 * cos(s / 47.0))
                    }, { s -> size2 * (0.6 + 0.4 * min(1.0, (s - d2) / 80.0)) }, 0.4 + rnd.nextDouble() * 0.5))
                }
                palmUntil = pu
            }
            // stray touches: a knuckle near the hand, or the other hand gripping the edge
            if (rnd.nextDouble() < 0.12) {
                val edge = rnd.nextDouble() < 0.5
                val p = if (edge) Pair(if (rnd.nextBoolean()) 2.0 + rnd.nextDouble() * 5 else wMm - 2 - rnd.nextDouble() * 5, 10 + rnd.nextDouble() * (hMm - 20))
                        else Pair(start.first + rnd.nextDouble() * 60 - 30, start.second + 25 + rnd.nextDouble() * 25)
                val d = penDown + rnd.nextDouble() * dur
                val sz = 6.0 + rnd.nextDouble() * 6
                contacts.add(Contact(1, d, d + 100 + rnd.nextDouble() * 1500, { s -> Pair(p.first + 0.15 * sin(s / 31.0), p.second) }, { sz }, 0.6 + rnd.nextDouble() * 0.4))
            }
            t = max(penUp, 0.0) + 120 + rnd.nextDouble() * 700
        }

        // reported (major, minor) in px for a true contact size and elongation
        fun report(trueMm: Double, elong: Double): Pair<Float, Float> {
            val major = when {
                sizeStyle < 0.55 -> trueMm * scale * (1 + rnd.nextDouble() * 0.12 - 0.06)
                sizeStyle < 0.75 -> max(quant, round(trueMm * scale / quant) * quant)
                sizeStyle < 0.95 -> constMm
                else -> 0.0
            }
            val minor = if (sizeStyle < 0.75) major * elong else major
            return Pair((major / mmPerPx).toFloat(), (minor / mmPerPx).toFloat())
        }
        fun pressure(trueMm: Double): Float = when {
            pStyle < 0.5 -> (0.15 + 0.03 * trueMm * pScale + rnd.nextDouble() * 0.06 - 0.03).coerceIn(0.0, 1.2)
            pStyle < 0.8 -> 1.0
            else -> (0.5 + rnd.nextDouble() * 0.2 - 0.1)
        }.toFloat()
        fun sizeAxis(trueMm: Double): Float = if (sizeStyle < 0.95) (trueMm / 45.0 * scale).coerceIn(0.0, 1.0).toFloat() else 0f

        // sample every frame; pointer ids like Android (lowest free)
        val events = ArrayList<TouchEvent>()
        val labels = ArrayList<Int>()
        val ids = HashMap<Contact, Int>()
        val end = contacts.maxOf { it.up } + frame
        var ft = 0.0
        val sorted = contacts.sortedBy { it.down }
        while (ft <= end) {
            for (c in sorted) {
                val started = ids.containsKey(c)
                if (!started && ft >= c.down && ft < c.up) {
                    var id = 0
                    while (ids.containsValue(id)) id++
                    ids[c] = id
                    labels.add(c.label)
                    events.add(TouchEvent('D', id, false, sample(c, ft, mmPerPx, ::report, ::pressure, ::sizeAxis)))
                } else if (started && ft >= c.up) {
                    events.add(TouchEvent('U', ids.remove(c)!!, false, sample(c, ft, mmPerPx, ::report, ::pressure, ::sizeAxis)))
                } else if (started) {
                    events.add(TouchEvent('M', ids[c]!!, false, sample(c, ft, mmPerPx, ::report, ::pressure, ::sizeAxis)))
                }
            }
            ft += frame
        }
        return TouchSession((wMm / mmPerPx).toFloat(), (hMm / mmPerPx).toFloat(), mmPerPx.toFloat(), events).also { it.labels = labels }
    }

    private fun sample(
        c: Contact, t: Double, mmPerPx: Double,
        report: (Double, Double) -> Pair<Float, Float>, pressure: (Double) -> Float, size: (Double) -> Float,
    ): TouchSample {
        val (x, y) = c.pos(t)
        val m = c.major(t)
        val (major, minor) = report(m, c.elong)
        return TouchSample(t.toLong(), (x / mmPerPx).toFloat(), (y / mmPerPx).toFloat(), major, minor, pressure(m), size(m))
    }

    private fun penPath(rnd: Random, start: Pair<Double, Double>, speed: Double, dur: Double, wMm: Double, hMm: Double): (Double) -> Pair<Double, Double> {
        // a smooth wandering curve, precomputed every 2 ms
        val pts = ArrayList<Pair<Double, Double>>()
        var x = start.first
        var y = start.second
        var heading = rnd.nextDouble() * 2 * PI
        var turn = 0.0
        var s = 0.0
        while (s <= dur + 2) {
            pts.add(Pair(x, y))
            turn = 0.9 * turn + (rnd.nextDouble() - 0.5) * 0.02
            heading += turn
            x += cos(heading) * speed * 0.002
            y += sin(heading) * speed * 0.002
            if (x < 5 || x > wMm - 5) { heading = PI - heading; x = x.coerceIn(5.0, wMm - 5) }
            if (y < 5 || y > hMm - 5) { heading = -heading; y = y.coerceIn(5.0, hMm - 5) }
            s += 2
        }
        return { tt -> pts[(tt / 2).toInt().coerceIn(0, pts.size - 1)] }
    }
}
