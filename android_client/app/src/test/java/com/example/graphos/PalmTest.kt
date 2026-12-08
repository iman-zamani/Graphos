package com.example.graphos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.util.IdentityHashMap
import kotlin.random.Random

/** Runs the real arbiter + model over a touch session, the way DrawingView does. */
object ArbiterRun {
    class Result(val keptPen: Int, val pens: Int, val keptPalm: Int, val palms: Int, val retracts: Int, val drawnByIndex: Map<Int, Boolean>)

    fun run(session: TouchSession, score: (FloatArray) -> Float, optimistic: Boolean = true): Result {
        val owner = IdentityHashMap<TouchSample, Int>()
        var downs = 0
        for (e in session.events) if (e.kind == 'D') owner[e.s] = downs++
        class Stroke(val who: Int) { var gone = false }
        val strokes = ArrayList<Stroke>()
        var current: Stroke? = null
        var retracts = 0
        val sink = object : PalmArbiter.Sink {
            override fun begin(samples: List<TouchSample>): Any = Stroke(owner[samples.first()] ?: -1).also { strokes.add(it); current = it }
            override fun extend(samples: List<TouchSample>) {}
            override fun finish() { current = null }
            override fun retract(stroke: Any) { (stroke as Stroke).gone = true; retracts++; if (current === stroke) current = null }
        }
        val arb = PalmArbiter(sink, PalmFeatures(session.mmPerPx, session.widthPx, session.heightPx))
        arb.optimistic = optimistic
        var pending: Map<Int, Float>? = null  // scores computed one frame ago (background thread)
        var lastScore = -1_000_000L
        fun step(now: Long) {
            pending?.let { arb.apply(it, now); pending = null }
            if (now - lastScore >= 16) {
                lastScore = now
                pending = arb.snapshot(now).mapValues { score(it.value) }
            }
            arb.tick(now)
        }
        var i = 0
        val evs = session.events
        var now = evs.first().s.t
        val end = evs.last().s.t + 1000
        while (now <= end) {
            while (i < evs.size && evs[i].s.t <= now) {
                val e = evs[i++]
                when (e.kind) {
                    'D' -> arb.down(e.pointer, e.stylus, e.s)
                    'M' -> arb.move(e.pointer, listOf(e.s))
                    'U' -> arb.up(e.pointer, e.s, false)
                    'C' -> arb.up(e.pointer, e.s, true)
                }
            }
            step(now)
            now += 8
        }
        val labels = session.labels
        val drawn = HashMap<Int, Boolean>()
        for (s in strokes) if (!s.gone) drawn[s.who] = true
        var pens = 0; var keptPen = 0; var palms = 0; var keptPalm = 0
        for ((k, l) in labels.withIndex()) {
            if (l == 0) { pens++; if (drawn[k] == true) keptPen++ } else if (l == 1) { palms++; if (drawn[k] == true) keptPalm++ }
        }
        return Result(keptPen, pens, keptPalm, palms, retracts, drawn)
    }
}

class PalmTest {
    private val assetPath = File("src/main/assets/palm_model.txt")

    private fun shippedModel(): PalmModel = assetPath.bufferedReader().use { PalmModel.read(it) }

    /**
     * Writes the starting model trained on synthetic sessions. Run on purpose only:
     *   PALM_BOOTSTRAP=1 ./gradlew :app:testDebugUnitTest --tests '*PalmTest.bootstrapModel'
     */
    @Test
    fun bootstrapModel() {
        assumeTrue(System.getenv("PALM_BOOTSTRAP") == "1")
        val rnd = Random(2026)
        val rows = ArrayList<PalmData.Row>()
        repeat(1500) { rows.addAll(PalmData.rows(SyntheticTouches.session(rnd))) }
        println("training rows: ${rows.size} (palm ${rows.count { it.y == 1 }})")
        val trainer = PalmTrainer()
        trainer.train(rows, epochs = 30) { println(it) }
        assetPath.parentFile.mkdirs()
        assetPath.bufferedWriter().use { trainer.model().write(it) }
        println("wrote ${assetPath.absolutePath}")
    }

    private fun recordings(dir: String): List<TouchSession> {
        val files = File(dir).walkTopDown().filter { it.isFile && it.name.endsWith(".txt") }.sorted().toList()
        val out = ArrayList<TouchSession>()
        for (f in files) {
            val list = runCatching { f.bufferedReader().use { TouchSession.readAll(it) } }.getOrElse {
                println("skipping ${f.name}: ${it.message}"); emptyList()
            }
            var pens = 0; var palms = 0
            for (s in list) {
                if (s.target.size < 2) continue
                s.labels = PalmData.labelByTarget(s)
                pens += s.labels.count { it == 0 }; palms += s.labels.count { it == 1 }
                out.add(s)
            }
            println("${f.name}: ${list.size} lines, ${list.firstOrNull()?.device ?: ""}, $pens pen strokes, $palms other touches")
        }
        return out
    }

    private fun report(name: String, sessions: List<TouchSession>, score: (FloatArray) -> Float) {
        var pens = 0; var kept = 0; var palms = 0; var left = 0
        for (s in sessions) {
            val r = ArbiterRun.run(s, score)
            pens += r.pens; kept += r.keptPen; palms += r.palms; left += r.keptPalm
        }
        println("%-22s pen strokes kept %5.1f%% (%d)   palm/stray touches left on screen %5.1f%% (%d)".format(
            name, 100f * kept / maxOf(1, pens), pens, 100f * left / maxOf(1, palms), palms))
    }

    /**
     * Trains on your recordings (plus simulated sessions, so rare cases stay covered) and writes
     * src/main/assets/palm_model.txt. See tools/palm/README.md.
     *   PALM_RECORDINGS=/path/to/folder ./gradlew :app:testDebugUnitTest --tests '*PalmTest.trainFromRecordings'
     */
    @Test
    fun trainFromRecordings() {
        val dir = System.getenv("PALM_RECORDINGS")
        assumeTrue(dir != null)
        val all = recordings(dir!!)
        require(all.isNotEmpty()) { "no recordings with a target line in $dir" }
        val test = all.filterIndexed { i, _ -> i % 5 == 4 }
        val train = all.filterIndexed { i, _ -> i % 5 != 4 }
        val synthetic = ArrayList<PalmData.Row>()
        val rnd = Random(2026)
        repeat(600) { synthetic.addAll(PalmData.rows(SyntheticTouches.session(rnd))) }
        fun fit(sessions: List<TouchSession>): PalmModel {
            val real = sessions.flatMap { PalmData.rows(it) }
            val copies = maxOf(1, synthetic.size / maxOf(1, real.size))  // real data counts as much as all the simulated
            val rows = ArrayList<PalmData.Row>(synthetic)
            repeat(copies) { rows.addAll(real) }
            println("training on ${real.size} real rows (x$copies) + ${synthetic.size} simulated")
            return PalmTrainer().also { it.train(rows, epochs = 30) { m -> println(m) } }.model()
        }
        if (test.isNotEmpty()) {
            println("--- held-out recordings (${test.size} lines the new model never saw) ---")
            report("current shipped model", test, shippedModel()::predict)
            report("hand-written rules", test, PalmModel::heuristic)
            report("new model", test, fit(train)::predict)
        }
        val model = fit(all)
        assetPath.bufferedWriter().use { model.write(it) }
        println("wrote ${assetPath.absolutePath} (trained on all ${all.size} lines)")
    }

    /** Scores the shipped model on recordings without training: PALM_EVAL=/path/to/folder */
    @Test
    fun evaluateOnRecordings() {
        val dir = System.getenv("PALM_EVAL")
        assumeTrue(dir != null)
        val all = recordings(dir!!)
        report("shipped model", all, shippedModel()::predict)
        report("hand-written rules", all, PalmModel::heuristic)
    }

    @Test
    fun shippedModelLoads() {
        val m = shippedModel()
        assertEquals(PalmFeatures.COUNT, m.mean.size)
        val p = m.predict(FloatArray(PalmFeatures.COUNT))
        assertTrue(p in 0f..1f)
    }

    @Test
    fun modelAndArbiterOnUnseenSessions() {
        val m = shippedModel()
        val rnd = Random(99)  // different seed from training
        var pens = 0; var keptPen = 0; var palms = 0; var keptPalm = 0
        var hPens = 0; var hKeptPen = 0; var hPalms = 0; var hKeptPalm = 0
        repeat(300) {
            val s = SyntheticTouches.session(rnd)
            val r = ArbiterRun.run(s, m::predict)
            pens += r.pens; keptPen += r.keptPen; palms += r.palms; keptPalm += r.keptPalm
            val h = ArbiterRun.run(s, PalmModel::heuristic)
            hPens += h.pens; hKeptPen += h.keptPen; hPalms += h.palms; hKeptPalm += h.keptPalm
        }
        val penRate = keptPen.toFloat() / pens
        val palmRate = keptPalm.toFloat() / palms
        println("model:     pen strokes kept %.1f%%, palm touches left on screen %.1f%%".format(100 * penRate, 100 * palmRate))
        println("heuristic: pen strokes kept %.1f%%, palm touches left on screen %.1f%%".format(100f * hKeptPen / hPens, 100f * hKeptPalm / hPalms))
        assertTrue("pen strokes kept: $penRate", penRate > 0.9f)
        assertTrue("palm touches left: $palmRate", palmRate < 0.08f)
    }

    /** The case that broke drawing before: the hand lands first, then the pen. */
    @Test
    fun palmLandsFirstThenPen() {
        val mm = 25.4f / 400f
        fun px(v: Float) = v / mm
        val ev = ArrayList<TouchEvent>()
        // palm: 25 mm, resting at (100, 55) mm from t=0
        ev.add(TouchEvent('D', 0, false, TouchSample(0, px(100f), px(55f), px(14f), px(8f), 0.9f, 0.4f)))
        var t = 8L
        while (t < 200) {
            ev.add(TouchEvent('M', 0, false, TouchSample(t, px(100f), px(55f), px(25f), px(12f), 1f, 0.5f)))
            t += 8
        }
        // pen: 6 mm, lands at 200 ms at (60, 20) mm and draws 40 mm to the right; the palm stays
        ev.add(TouchEvent('D', 1, false, TouchSample(200, px(60f), px(20f), px(6f), px(5f), 0.3f, 0.1f)))
        var x = 60f
        while (t < 700) {
            t += 8
            x += 0.6f
            ev.add(TouchEvent('M', 0, false, TouchSample(t, px(100f + (x - 60f) * 0.1f), px(55f), px(25f), px(12f), 1f, 0.5f)))
            ev.add(TouchEvent('M', 1, false, TouchSample(t, px(x), px(20f + (x - 60f) * 0.2f), px(6f), px(5f), 0.3f, 0.1f)))
        }
        ev.add(TouchEvent('U', 1, false, TouchSample(t + 8, px(x), px(20f + (x - 60f) * 0.2f), px(6f), px(5f), 0.3f, 0.1f)))
        ev.add(TouchEvent('U', 0, false, TouchSample(t + 300, px(105f), px(55f), px(25f), px(12f), 1f, 0.5f)))
        val s = TouchSession(px(150f), px(70f), mm, ev).also { it.labels = listOf(1, 0) }
        val r = ArbiterRun.run(s, shippedModel()::predict)
        assertEquals("pen stroke drawn", true, r.drawnByIndex[1])
        assertEquals("palm not left on screen", null, r.drawnByIndex[0])
        val careful = ArbiterRun.run(s, shippedModel()::predict, optimistic = false)
        assertEquals(true, careful.drawnByIndex[1])
        assertEquals(null, careful.drawnByIndex[0])
    }

    /** A real stylus always wins; fingers touching meanwhile never draw. */
    @Test
    fun stylusWins() {
        val ev = listOf(
            TouchEvent('D', 0, false, TouchSample(0, 500f, 500f, 40f, 30f, 1f, 0.3f)),
            TouchEvent('D', 1, true, TouchSample(50, 100f, 100f, 0f, 0f, 0.5f, 0f)),
            TouchEvent('M', 1, true, TouchSample(60, 150f, 110f, 0f, 0f, 0.6f, 0f)),
            TouchEvent('D', 2, false, TouchSample(70, 600f, 520f, 30f, 20f, 1f, 0.3f)),
            TouchEvent('U', 1, true, TouchSample(300, 400f, 150f, 0f, 0f, 0.5f, 0f)),
            TouchEvent('U', 0, false, TouchSample(400, 500f, 500f, 40f, 30f, 1f, 0.3f)),
            TouchEvent('U', 2, false, TouchSample(400, 600f, 520f, 30f, 20f, 1f, 0.3f)),
        )
        val s = TouchSession(2400f, 1080f, 0.06f, ev).also { it.labels = listOf(1, 0, 1) }
        val r = ArbiterRun.run(s, { 0f })  // even a model that calls everything "pen"
        assertEquals(mapOf(1 to true), r.drawnByIndex)
    }

    @Test
    fun recordingRoundTripAndTargetLabels() {
        val target = listOf(100f to 100f, 900f to 100f)
        val ev = ArrayList<TouchEvent>()
        ev.add(TouchEvent('D', 0, false, TouchSample(0, 1000f, 600f, 60f, 40f, 1f, 0.5f)))  // palm far away
        ev.add(TouchEvent('D', 1, false, TouchSample(10, 100f, 102f, 15f, 12f, 0.3f, 0.1f)))
        for (i in 1..40) ev.add(TouchEvent('M', 1, false, TouchSample(10L + i * 8, 100f + i * 20f, 101f, 15f, 12f, 0.3f, 0.1f)))
        ev.add(TouchEvent('U', 1, false, TouchSample(340, 900f, 100f, 15f, 12f, 0.3f, 0.1f)))
        ev.add(TouchEvent('C', 0, false, TouchSample(400, 1000f, 600f, 60f, 40f, 1f, 0.5f)))
        val s = TouchSession(2400f, 1080f, 0.06f, ev, target, "Test phone")
        val text = StringWriter().also { s.write(it) }.toString()
        val back = TouchSession.read(StringReader(text).buffered())
        assertEquals(ev.size, back.events.size)
        assertEquals('C', back.events.last().kind)
        assertEquals("Test phone", back.device)
        assertEquals(listOf(1, 0), PalmData.labelByTarget(back))
    }
}
