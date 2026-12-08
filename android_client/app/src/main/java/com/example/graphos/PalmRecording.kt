package com.example.graphos

import java.io.BufferedReader
import java.io.Writer
import java.util.Locale

/**
 * A recording of raw touches, for training the palm model (see tools/palm/README.md).
 *
 * Text, one line per item:
 *   graphos-touches 1
 *   screen <widthPx> <heightPx> <mmPerPx>
 *   device <free text>                         (optional, e.g. the phone model)
 *   target <x,y> <x,y> ...                     (optional: the line the pen was asked to trace, px)
 *   e <t ms> <D|M|U|C> <pointer> <f|s> <x> <y> <major> <minor> <pressure> <size>
 * D = down, M = move, U = up, C = up that Android cancelled as unintentional; f = finger-like
 * (finger, cheap capacitive pen, palm), s = real stylus.
 */
class TouchEvent(val kind: Char, val pointer: Int, val stylus: Boolean, val s: TouchSample)

class TouchSession(
    val widthPx: Float,
    val heightPx: Float,
    val mmPerPx: Float,
    val events: List<TouchEvent>,
    val target: List<Pair<Float, Float>> = emptyList(),
    val device: String = "",
) {
    /** Training labels, one per touch-down in order: 1 = palm / accidental, 0 = the pen. */
    var labels: List<Int> = emptyList()

    fun write(out: Writer) {
        out.write("graphos-touches 1\n")
        out.write(String.format(Locale.US, "screen %.0f %.0f %.6f\n", widthPx, heightPx, mmPerPx))
        if (device.isNotBlank()) out.write("device ${device.replace('\n', ' ')}\n")
        if (target.isNotEmpty()) {
            out.write("target " + target.joinToString(" ") { String.format(Locale.US, "%.1f,%.1f", it.first, it.second) } + "\n")
        }
        for (e in events) {
            val s = e.s
            out.write(
                String.format(
                    Locale.US, "e %d %c %d %c %.1f %.1f %.2f %.2f %.4f %.4f\n",
                    s.t, e.kind, e.pointer, if (e.stylus) 's' else 'f', s.x, s.y, s.major, s.minor, s.pressure, s.size,
                ),
            )
        }
    }

    companion object {
        /** A file may hold several recordings, each starting with its "graphos-touches" line. */
        fun readAll(input: BufferedReader): List<TouchSession> {
            val chunks = ArrayList<StringBuilder>()
            for (line in input.lineSequence()) {
                if (line.startsWith("graphos-touches")) chunks.add(StringBuilder())
                chunks.lastOrNull()?.append(line)?.append('\n')
            }
            return chunks.map { read(it.toString().reader().buffered()) }
        }

        fun read(input: BufferedReader): TouchSession {
            var w = 0f
            var h = 0f
            var mm = 0f
            var device = ""
            val target = ArrayList<Pair<Float, Float>>()
            val events = ArrayList<TouchEvent>()
            for (raw in input.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val p = line.split(' ')
                when (p[0]) {
                    "graphos-touches" -> require(p.getOrNull(1) == "1") { "unknown recording version" }
                    "screen" -> {
                        w = p[1].toFloat(); h = p[2].toFloat(); mm = p[3].toFloat()
                    }
                    "device" -> device = line.removePrefix("device").trim()
                    "target" -> for (xy in p.drop(1)) {
                        val (x, y) = xy.split(',')
                        target.add(x.toFloat() to y.toFloat())
                    }
                    "e" -> events.add(
                        TouchEvent(
                            p[2][0], p[3].toInt(), p[4] == "s",
                            TouchSample(p[1].toLong(), p[5].toFloat(), p[6].toFloat(), p[7].toFloat(), p[8].toFloat(), p[9].toFloat(), p[10].toFloat()),
                        ),
                    )
                }
            }
            require(w > 0f && h > 0f && mm > 0f) { "recording has no screen line" }
            return TouchSession(w, h, mm, events, target, device)
        }
    }
}
