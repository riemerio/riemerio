package io.riemer.syncspeaker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Iterative Radix-2-FFT (in place). */
object Fft {
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        require(n == im.size && n > 0 && n and (n - 1) == 0) { "Länge muss eine Zweierpotenz sein" }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val halfLen = len / 2
            val ang = (if (inverse) 2 else -2) * PI / len
            for (k in 0 until halfLen) {
                val wr = cos(ang * k)
                val wi = sin(ang * k)
                var i = k
                while (i < n) {
                    val b = i + halfLen
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[i] - tr
                    im[b] = im[i] - ti
                    re[i] += tr
                    im[i] += ti
                    i += len
                }
            }
            len = len shl 1
        }
    }
}

/**
 * Wertet eine Kalibrieraufnahme aus: Sie enthält zwei gleiche Chirps, erst vom Host, dann
 * [expectedGapSec] später vom Client. Ist der echte Abstand größer, spielt der Client zu spät.
 * Weil beide Chirps in derselben Aufnahme liegen, spielt die Mikrofonlatenz keine Rolle.
 */
object CalibrationAnalyzer {
    class Result(
        val firstSec: Double,
        val secondSec: Double,
        val gapSec: Double,
        /** > 0: Client klingt um so viel zu spät */
        val residualSec: Double,
        val quality: Double,
    )

    /** Hüllkurve der Kreuzkorrelation von [x] mit dem komplexen Chirp ([tI] + j·[tQ]); per FFT. */
    fun envelope(x: FloatArray, tI: FloatArray, tQ: FloatArray): DoubleArray {
        val m = tI.size
        if (x.size < m) return DoubleArray(0)
        var n = 1
        while (n < x.size + m) n = n shl 1
        val xr = DoubleArray(n)
        val xi = DoubleArray(n)
        for (i in x.indices) xr[i] = x[i].toDouble()
        val zr = DoubleArray(n)
        val zi = DoubleArray(n)
        for (i in 0 until m) {
            zr[i] = tI[i].toDouble()
            zi[i] = tQ[i].toDouble()
        }
        Fft.transform(xr, xi, false)
        Fft.transform(zr, zi, false)
        for (k in 0 until n) { // X · konj(Z)
            val a = xr[k]
            val b = xi[k]
            val c = zr[k]
            val d = -zi[k]
            xr[k] = a * c - b * d
            xi[k] = a * d + b * c
        }
        Fft.transform(xr, xi, true)
        return DoubleArray(x.size - m + 1) { hypot(xr[it], xi[it]) / n }
    }

    fun analyze(
        recording: FloatArray,
        sampleRate: Int,
        tI: FloatArray,
        tQ: FloatArray,
        expectedGapSec: Double,
        minQuality: Double = 8.0,
    ): Result? {
        val env = envelope(recording, tI, tQ)
        if (env.size < 3) return null
        val i1 = argMax(env, -1, 0)
        val i2 = argMax(env, i1, (0.25 * sampleRate).toInt())
        if (i1 < 0 || i2 < 0) return null
        val sorted = env.copyOf()
        java.util.Arrays.sort(sorted)
        val floor = sorted[sorted.size / 2] + 1e-12
        val quality = minOf(env[i1], env[i2]) / floor
        if (quality < minQuality) return null
        val p1 = refine(env, i1)
        val p2 = refine(env, i2)
        val first = minOf(p1, p2) / sampleRate
        val second = maxOf(p1, p2) / sampleRate
        val gap = second - first
        if (abs(gap - expectedGapSec) > 0.15) return null
        return Result(first, second, gap, gap - expectedGapSec, quality)
    }

    private fun argMax(e: DoubleArray, exclude: Int, radius: Int): Int {
        var best = -1
        var bestVal = -1.0
        for (i in e.indices) {
            if (exclude >= 0 && abs(i - exclude) < radius) continue
            if (e[i] > bestVal) {
                bestVal = e[i]
                best = i
            }
        }
        return best
    }

    /** Parabel durch drei Punkte → Spitze mit Sub-Sample-Genauigkeit. */
    private fun refine(e: DoubleArray, i: Int): Double {
        if (i <= 0 || i >= e.size - 1) return i.toDouble()
        val a = e[i - 1]
        val b = e[i]
        val c = e[i + 1]
        val d = a - 2 * b + c
        return if (d == 0.0) i.toDouble() else i + 0.5 * (a - c) / d
    }
}
