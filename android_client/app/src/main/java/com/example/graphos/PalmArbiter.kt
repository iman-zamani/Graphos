package com.example.graphos

/**
 * Palm rejection, part 3: decides which contact draws.
 *
 * Only one contact draws at a time. With [optimistic] on (the computer can retract strokes), a
 * contact starts drawing the moment it lands, with no delay; the palm model scores every contact
 * on a background thread, and when the drawing one turns out to be a palm its stroke is
 * retracted and a better contact (one that the model thinks is the pen) takes over, replaying
 * everything it did since it landed, so no ink is lost. Finished strokes stay on probation for a
 * moment and are still retracted if the final score says palm (a quick palm tap).
 * With [optimistic] off (older computers, pen tablet mode), nothing draws until the model has
 * judged a contact to be the pen (a few tens of milliseconds), then its samples are replayed.
 *
 * Hard rules on top of the model: a real stylus always wins (fingers are ignored while it is
 * near), and touches that Android itself cancels as palms are retracted.
 *
 * Plain Kotlin; [Sink] does the drawing. All methods are called on one thread (the UI thread).
 */
class PalmArbiter(private val sink: Sink, private val features: PalmFeatures) {

    interface Sink {
        /** Start a stroke with these samples (the first is the touch-down). Returns its handle. */
        fun begin(samples: List<TouchSample>): Any
        /** More samples for the stroke being drawn. */
        fun extend(samples: List<TouchSample>)
        /** The stroke being drawn ends. */
        fun finish()
        /** Take back a stroke (being drawn or finished). */
        fun retract(stroke: Any)
    }

    var optimistic = true
    val ref = SessionRef()

    private val tracks = ArrayList<PalmTrack>()
    private val live = HashMap<Int, PalmTrack>()  // pointer id -> track, while touching
    private var serial = 0
    private var active: PalmTrack? = null
    private var stylusUpTime = Long.MIN_VALUE / 2  // when a real pen last lifted

    /** For drawing the debug overlay. */
    fun tracks(): List<PalmTrack> = tracks

    fun down(pointer: Int, stylus: Boolean, s: TouchSample) {
        live[pointer]?.let { up(pointer, null, false) }  // a lost UP: close the old one
        val t = PalmTrack(++serial, s.t, stylus)
        t.samples.add(s)
        tracks.add(t)
        live[pointer] = t
        ref.addAny(features.mm(s.major))
        if (stylus) {
            // a real pen landed: whatever fingers/palms drew just before was not meant
            active?.let { if (!it.stylus) retract(it) }
            for (o in tracks) {
                if (o === t || o.stylus) continue
                if (o.state == PalmTrack.State.DONE && o.stroke != null && s.t - o.upTime < 500) retract(o)
                if (o.state == PalmTrack.State.CANDIDATE || o.state == PalmTrack.State.DRAWING) o.state = PalmTrack.State.REJECTED
            }
            if (active == null) startDrawing(t) else t.state = PalmTrack.State.REJECTED
            return
        }
        if (live.values.any { it.stylus } || s.t - stylusUpTime < STYLUS_GRACE_MS) {
            t.state = PalmTrack.State.REJECTED  // resting hand while using a real pen
            return
        }
        if (active == null && optimistic) startDrawing(t)
    }

    fun move(pointer: Int, samples: List<TouchSample>) {
        val t = live[pointer] ?: return
        if (samples.isEmpty()) return
        t.samples.addAll(samples)
        if (t === active && t.state == PalmTrack.State.DRAWING) {
            sink.extend(samples)
            t.sent = t.samples.size
        }
    }

    /** [canceled]: Android flagged the touch as unintentional (FLAG_CANCELED, a palm). */
    fun up(pointer: Int, s: TouchSample?, canceled: Boolean) {
        val t = live.remove(pointer) ?: return
        if (s != null && (s.x != t.last.x || s.y != t.last.y)) move2(t, s)
        t.up = true
        t.upTime = s?.t ?: t.last.t
        if (t.stylus) stylusUpTime = t.upTime
        if (canceled && !t.stylus) {
            retract(t)
            promote()
            return
        }
        if (t.state == PalmTrack.State.DRAWING) {
            sink.finish()
            if (active === t) active = null
            t.state = PalmTrack.State.DONE
            if (t.stylus) t.stroke = null  // a real pen's stroke is never retracted
            promote()
        }
        // an undecided contact that lifted waits a moment for its final score (see tick)
    }

    private fun move2(t: PalmTrack, s: TouchSample) {
        t.samples.add(s)
        if (t === active && t.state == PalmTrack.State.DRAWING) {
            sink.extend(listOf(s))
            t.sent = t.samples.size
        }
    }

    /** The whole gesture was cancelled by the system (not a palm verdict): keep what was drawn. */
    fun cancelAll() {
        for (p in live.keys.toList()) up(p, null, false)
    }

    /** Contacts that are part of a two-finger gesture (zoom/pan): they stop drawing. */
    fun claimForGesture(pointers: Collection<Int>) {
        for (p in pointers) {
            val t = live[p] ?: continue
            if (t.state == PalmTrack.State.DRAWING || t.stroke != null) retract(t)
            t.state = PalmTrack.State.GESTURE
        }
    }

    /** Feature rows of the contacts still in question. Call on the UI thread, score elsewhere. */
    fun snapshot(now: Long): Map<Int, FloatArray> {
        val out = HashMap<Int, FloatArray>()
        for (t in tracks) if (inQuestion(t, now)) out[t.id] = features.of(t, tracks, now, ref)
        return out
    }

    /** Scores from the model (palm probability per track id). */
    fun apply(scores: Map<Int, Float>, now: Long) {
        for (t in tracks) {
            val p = scores[t.id] ?: continue
            t.score = if (t.score < 0f) p else 0.4f * t.score + 0.6f * p
        }
        for (t in tracks.toList()) {
            if (t.stylus || t.score < 0f) continue
            val settled = now - t.downTime >= MIN_AGE_MS
            when (t.state) {
                PalmTrack.State.DRAWING -> if (settled && t.score >= REJECT) retract(t)
                PalmTrack.State.DONE -> if (t.stroke != null && t.score >= LATE_REJECT) retract(t)
                PalmTrack.State.CANDIDATE -> if (settled && t.score >= REJECT) t.state = PalmTrack.State.REJECTED
                else -> Unit
            }
        }
        // the drawing contact looks doubtful and another one clearly looks like the pen: swap
        val a = active
        if (a != null && !a.stylus && a.score >= SWAP_ACTIVE) {
            val best = bestCandidate(SWAP_CANDIDATE)
            if (best != null) {
                retract(a)
                startDrawing(best)
                if (best.up) finishReplayed(best)
            }
        }
        promote()
    }

    /** Expires probation and lifted candidates. Returns true while something still needs scoring. */
    fun tick(now: Long): Boolean {
        for (t in tracks) {
            if (t.state == PalmTrack.State.DONE && t.stroke != null && now - t.upTime >= PROBATION_MS) {
                t.stroke = null  // final
                learnPen(t)
            }
            if (t.state == PalmTrack.State.DONE && t.stylus) learnPen(t)
            if (t.state == PalmTrack.State.CANDIDATE && t.up && now - t.upTime > WAIT_LIFTED_MS) t.state = PalmTrack.State.REJECTED
        }
        tracks.removeAll { it.up && it.stroke == null && it.state != PalmTrack.State.CANDIDATE && now - it.upTime > 300 }
        return tracks.any { inQuestion(it, now) }
    }

    private val learned = HashSet<Int>()
    private fun learnPen(t: PalmTrack) {
        if (!learned.add(t.id)) return
        val path = t.samples.zipWithNext { a, b -> kotlin.math.hypot(b.x - a.x, b.y - a.y) }.sum()
        if (features.mm(path) < 3f) return  // only real strokes teach us this phone's pen size
        val majors = t.samples.map { it.major }.filter { it > 0f }.sorted()
        if (majors.isNotEmpty()) ref.addPen(features.mm(majors[majors.size / 2]))
    }

    private fun inQuestion(t: PalmTrack, now: Long) = !t.stylus && when (t.state) {
        PalmTrack.State.CANDIDATE, PalmTrack.State.DRAWING -> true
        PalmTrack.State.DONE -> t.stroke != null && now - t.upTime < PROBATION_MS
        else -> false
    }

    private fun startDrawing(t: PalmTrack) {
        t.state = PalmTrack.State.DRAWING
        t.stroke = sink.begin(ArrayList(t.samples))
        t.sent = t.samples.size
        active = t
    }

    private fun finishReplayed(t: PalmTrack) {
        sink.finish()
        t.state = PalmTrack.State.DONE
        if (active === t) active = null
    }

    private fun retract(t: PalmTrack) {
        if (active === t) active = null
        t.stroke?.let { sink.retract(it) }
        t.stroke = null
        t.state = PalmTrack.State.REJECTED
    }

    private fun bestCandidate(maxScore: Float): PalmTrack? = tracks
        .filter { it.state == PalmTrack.State.CANDIDATE && !it.stylus && it.score in 0f..maxScore }
        .minByOrNull { it.score }

    private fun promote() {
        while (active == null) {
            val best = bestCandidate(ACCEPT) ?: return
            startDrawing(best)
            if (best.up) finishReplayed(best) else return
        }
    }

    companion object {
        const val REJECT = 0.7f          // a drawing/undecided contact with this palm score is dropped
        const val LATE_REJECT = 0.8f     // a finished stroke is retracted only if this sure
        const val ACCEPT = 0.4f          // an undecided contact below this may draw
        const val SWAP_ACTIVE = 0.55f    // swap when the drawing contact is at least this doubtful...
        const val SWAP_CANDIDATE = 0.25f // ...and another one looks this much like the pen
        const val MIN_AGE_MS = 20L       // don't judge a contact on its very first instant
        const val PROBATION_MS = 450L    // how long a finished stroke can still be retracted
        const val WAIT_LIFTED_MS = 250L  // how long a lifted, undecided contact waits for a verdict
        const val STYLUS_GRACE_MS = 600L // fingers are ignored this long after a real pen lifts
    }
}
