package io.riemer.syncspeaker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class CalibrationAnalyzerTest {

    /** Aufnahme mit Rauschen, Host-Chirp, Client-Chirp (leiser, mit Echo) bei beliebigen Zeiten. */
    private fun recording(sr: Int, hostAt: Double, clientAt: Double, seed: Int = 7): FloatArray {
        val r = Random(seed)
        val x = FloatArray((2.8 * sr).toInt()) { (r.nextDouble() * 2 - 1).toFloat() * 0.03f }
        val chirp = Signals.chirp(sr)
        fun addAt(sec: Double, gain: Float) {
            // Sub-Sample-genaue Platzierung per linearer Interpolation
            val pos = sec * sr
            val i0 = pos.toInt()
            val frac = (pos - i0).toFloat()
            for (k in chirp.indices) {
                val v = chirp[k] * gain
                if (i0 + k + 1 < x.size) {
                    x[i0 + k] += v * (1 - frac)
                    x[i0 + k + 1] += v * frac
                }
            }
        }
        addAt(hostAt, 0.6f)
        addAt(hostAt + 0.004, 0.15f)   // Reflexion
        addAt(clientAt, 0.25f)
        addAt(clientAt + 0.006, 0.08f) // Reflexion
        return x
    }

    @Test
    fun measuresResidualAt48k() {
        val sr = 48000
        val rec = recording(sr, 1.2345, 1.2345 + 0.5 + 0.0073)
        val res = CalibrationAnalyzer.analyze(rec, sr, Signals.chirp(sr), Signals.chirp(sr, quadrature = true), 0.5)
        assertNotNull(res)
        assertEquals(7.3, res!!.residualSec * 1000, 0.05)
        assertEquals(1.2345, res.firstSec, 0.0001)
    }

    @Test
    fun measuresNegativeResidualAt44k() {
        val sr = 44100
        val rec = recording(sr, 0.9, 0.9 + 0.5 - 0.0121, seed = 9)
        val res = CalibrationAnalyzer.analyze(rec, sr, Signals.chirp(sr), Signals.chirp(sr, quadrature = true), 0.5)
        assertNotNull(res)
        assertEquals(-12.1, res!!.residualSec * 1000, 0.05)
    }

    @Test
    fun rejectsNoise() {
        val r = Random(1)
        val sr = 48000
        val rec = FloatArray(2 * sr) { (r.nextDouble() * 2 - 1).toFloat() }
        assertNull(CalibrationAnalyzer.analyze(rec, sr, Signals.chirp(sr), Signals.chirp(sr, quadrature = true), 0.5))
    }

    @Test
    fun rejectsSingleChirp() {
        val sr = 48000
        val rec = FloatArray(2 * sr)
        val c = Signals.chirp(sr)
        for (i in c.indices) rec[sr / 2 + i] = c[i]
        assertNull(CalibrationAnalyzer.analyze(rec, sr, c, Signals.chirp(sr, quadrature = true), 0.5))
    }

    @Test
    fun fftMatchesNaiveDft() {
        val r = Random(5)
        val n = 64
        val re = DoubleArray(n) { r.nextDouble() - 0.5 }
        val im = DoubleArray(n) { r.nextDouble() - 0.5 }
        val expRe = DoubleArray(n)
        val expIm = DoubleArray(n)
        for (k in 0 until n) for (t in 0 until n) {
            val a = -2 * PI * k * t / n
            expRe[k] += re[t] * cos(a) - im[t] * sin(a)
            expIm[k] += re[t] * sin(a) + im[t] * cos(a)
        }
        val fr = re.copyOf()
        val fi = im.copyOf()
        Fft.transform(fr, fi, false)
        for (k in 0 until n) {
            assertEquals(expRe[k], fr[k], 1e-9)
            assertEquals(expIm[k], fi[k], 1e-9)
        }
        Fft.transform(fr, fi, true)
        for (k in 0 until n) assertEquals(re[k], fr[k] / n, 1e-12)
    }
}
