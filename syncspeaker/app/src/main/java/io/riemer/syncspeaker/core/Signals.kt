package io.riemer.syncspeaker.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** Testsignale: Chirp für die Kalibrierung, Klicks zum Prüfen per Gehör. */
object Signals {
    const val CHIRP_SEC = 0.05
    const val CHIRP_F0 = 1500.0
    const val CHIRP_F1 = 6000.0

    /** Linearer Chirp mit Hann-Fenster. [quadrature] liefert die um 90° verschobene Komponente. */
    fun chirp(
        sampleRate: Int,
        quadrature: Boolean = false,
        durationSec: Double = CHIRP_SEC,
        f0: Double = CHIRP_F0,
        f1: Double = CHIRP_F1,
    ): FloatArray {
        val n = (durationSec * sampleRate).toInt()
        val k = (f1 - f0) / durationSec
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val phase = 2 * PI * (f0 * t + 0.5 * k * t * t)
            val window = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            (window * if (quadrature) cos(phase) else sin(phase)).toFloat()
        }
    }

    /** Legt ein Mono-Signal bei [atSec] in einen stillen Stereo-Puffer der Länge [totalSec]. */
    fun placeStereo(signal: FloatArray, sampleRate: Int, totalSec: Double, atSec: Double, gain: Double = 0.7): ShortArray {
        val frames = (totalSec * sampleRate).toInt()
        val out = ShortArray(frames * 2)
        val offset = (atSec * sampleRate).toInt()
        for (i in signal.indices) {
            val f = offset + i
            if (f < 0 || f >= frames) continue
            val v = (signal[i] * gain * 32767).toInt().toShort()
            out[2 * f] = v
            out[2 * f + 1] = v
        }
        return out
    }

    /**
     * Metronom zum Prüfen per Gehör: alle 0,5 s ein kurzer Klick, jeder vierte höher.
     * Laufen Geräte auseinander, hört man Doppelklicks ("Flam") statt eines Klicks.
     */
    fun clickTrack(sampleRate: Int, seconds: Int): ShortArray {
        val frames = sampleRate * seconds
        val out = ShortArray(frames * 2)
        var beat = 0
        var start = 0
        while (start < frames) {
            val accent = beat % 4 == 0
            val freq = if (accent) 3000.0 else 1800.0
            val decay = if (accent) 0.008 else 0.003
            val len = ((if (accent) 0.04 else 0.015) * sampleRate).toInt()
            for (i in 0 until len) {
                val idx = start + i
                if (idx >= frames) break
                val t = i.toDouble() / sampleRate
                val v = (0.8 * exp(-t / decay) * sin(2 * PI * freq * t) * 32767).toInt().toShort()
                out[2 * idx] = v
                out[2 * idx + 1] = v
            }
            beat++
            start += sampleRate / 2
        }
        return out
    }
}
