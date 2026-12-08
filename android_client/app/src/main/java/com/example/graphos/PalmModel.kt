package com.example.graphos

import java.io.BufferedReader
import java.io.Writer
import kotlin.math.exp
import kotlin.math.max

/**
 * Palm rejection, part 2: the model that turns [PalmFeatures] into "how likely is this contact a
 * palm" (0 = pen or finger that is drawing, 1 = palm / accidental touch).
 *
 * A small multilayer perceptron: inputs are standardised (minus mean, divided by std), then dense
 * layers with ReLU, and a sigmoid output. A few thousand multiply-adds: well under a millisecond,
 * run on a background thread. Stored as plain text (assets/palm_model.txt) so it needs no ML
 * library on the phone and can be diffed in git. Written by the trainer (see tools/palm/README.md).
 */
class PalmModel(
    val mean: FloatArray,
    val std: FloatArray,
    val layers: List<Dense>,
) {
    class Dense(val inputs: Int, val outputs: Int, val w: Array<FloatArray>, val b: FloatArray, val relu: Boolean)

    fun predict(x: FloatArray): Float {
        var a = FloatArray(x.size) { (x[it] - mean[it]) / std[it] }
        for (l in layers) {
            val out = FloatArray(l.outputs)
            for (o in 0 until l.outputs) {
                var s = l.b[o]
                val row = l.w[o]
                for (i in 0 until l.inputs) s += row[i] * a[i]
                out[o] = if (l.relu) max(0f, s) else s
            }
            a = out
        }
        return sigmoid(a[0])
    }

    fun write(out: Writer) {
        out.write("graphos-palm-model 1\n")
        out.write("features ${mean.size}\n")
        out.write("mean " + mean.joinToString(" ") + "\n")
        out.write("std " + std.joinToString(" ") + "\n")
        for (l in layers) {
            out.write("dense ${l.inputs} ${l.outputs} ${if (l.relu) "relu" else "linear"}\n")
            for (row in l.w) out.write(row.joinToString(" ") { "%.6g".format(java.util.Locale.US, it) } + "\n")
            out.write(l.b.joinToString(" ") { "%.6g".format(java.util.Locale.US, it) } + "\n")
        }
    }

    companion object {
        fun sigmoid(v: Float) = (1.0 / (1.0 + exp(-v.toDouble()))).toFloat()

        fun read(input: BufferedReader): PalmModel {
            val lines = input.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            var i = 0
            fun next() = lines[i++]
            fun floats(s: String) = s.split(' ').filter { it.isNotEmpty() }.map { it.toFloat() }.toFloatArray()
            require(next() == "graphos-palm-model 1") { "not a palm model" }
            val n = next().removePrefix("features ").trim().toInt()
            require(n == PalmFeatures.COUNT) { "model has $n features, the app computes ${PalmFeatures.COUNT}" }
            val mean = floats(next().removePrefix("mean "))
            val std = floats(next().removePrefix("std ")).map { if (it < 1e-6f) 1f else it }.toFloatArray()
            val layers = ArrayList<Dense>()
            while (i < lines.size) {
                val h = next().split(' ')
                require(h[0] == "dense")
                val inN = h[1].toInt()
                val outN = h[2].toInt()
                val w = Array(outN) { floats(next()).also { r -> require(r.size == inN) } }
                val b = floats(next()).also { require(it.size == outN) }
                layers.add(Dense(inN, outN, w, b, h[3] == "relu"))
            }
            require(layers.isNotEmpty() && layers.first().inputs == n && layers.last().outputs == 1)
            return PalmModel(mean, std, layers)
        }

        /**
         * Used only if the model file can't be loaded: big, still, landed-first contacts are palms.
         */
        fun heuristic(f: FloatArray): Float {
            var s = -1.5f
            s += 2.2f * f[5] + 1.6f * f[6]          // bigger than this phone's pen / than the others
            s += 1.2f * (f[0] - 1.6f)               // big in mm (fingertip ~ 8 mm -> 2.2)
            s -= 3.0f * f[12]                       // moving recently -> pen
            s += 1.0f * f[15] - 1.0f * f[14]        // below the others, landed before them
            s += 0.8f * f[20]                       // wobbling size
            return sigmoid(s)
        }
    }
}
