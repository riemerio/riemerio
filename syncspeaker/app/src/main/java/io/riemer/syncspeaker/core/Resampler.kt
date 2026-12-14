package io.riemer.syncspeaker.core

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Abtastratenwandlung (z. B. 44,1 → 48 kHz) mit gefenstertem Sinc-Filter.
 * Alle Geräte bekommen dieselben 48-kHz-Samples, damit überall exakt dasselbe Signal läuft.
 */
object Resampler {
    private const val PHASES = 512

    /** [input]: Stereo interleaved, [frames] gültige Frames. Ergebnis: Stereo interleaved mit [outRate]. */
    fun resampleStereo(
        input: ShortArray,
        frames: Int,
        inRate: Int,
        outRate: Int,
        progress: ((Float) -> Unit)? = null,
    ): ShortArray {
        if (inRate == outRate) return if (input.size == frames * 2) input else input.copyOf(frames * 2)
        val outFrames = (frames.toLong() * outRate / inRate).toInt()
        val scale = min(1.0, outRate.toDouble() / inRate)   // beim Herunterrechnen Grenzfrequenz senken
        val half = ceil(16 / scale).toInt()                  // halbe Filterlänge in Eingangs-Samples
        val fc = 0.45 * scale                                 // Grenzfrequenz in Zyklen pro Eingangs-Sample
        val tableLen = 2 * half * PHASES + 1
        val table = FloatArray(tableLen) { k ->
            val t = (k - half * PHASES).toDouble() / PHASES
            val x = 2 * fc * t
            val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
            val u = (t / half + 1) / 2                        // 0 … 1 über die Fensterlänge
            val blackman = 0.42 - 0.5 * cos(2 * PI * u) + 0.08 * cos(4 * PI * u)
            (2 * fc * sinc * blackman).toFloat()
        }
        val out = ShortArray(outFrames * 2)
        val step = inRate.toDouble() / outRate
        for (j in 0 until outFrames) {
            val x = j * step
            val base = floor(x).toInt()
            var accL = 0.0
            var accR = 0.0
            var wSum = 0.0
            for (i in base - half + 1..base + half) {
                val pos = (i - x + half) * PHASES
                val k = pos.toInt()
                if (k < 0 || k >= tableLen - 1) continue
                val w = table[k] + (table[k + 1] - table[k]) * (pos - k)
                wSum += w
                if (i < 0 || i >= frames) continue
                accL += w * input[2 * i]
                accR += w * input[2 * i + 1]
            }
            val g = if (wSum > 1e-6) 1.0 / wSum else 1.0
            out[2 * j] = clamp16(accL * g)
            out[2 * j + 1] = clamp16(accR * g)
            if (progress != null && j % 96000 == 0) progress(j.toFloat() / outFrames)
        }
        return out
    }

    private fun clamp16(v: Double): Short {
        val r = Math.round(v)
        return (if (r > 32767) 32767 else if (r < -32768) -32768 else r.toInt()).toShort()
    }
}
