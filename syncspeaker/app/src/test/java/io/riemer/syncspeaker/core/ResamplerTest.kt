package io.riemer.syncspeaker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

class ResamplerTest {

    private fun sine(sr: Int, freq: Double, seconds: Double, amp: Double, phase: Double = 0.0): ShortArray {
        val n = (sr * seconds).toInt()
        val out = ShortArray(n * 2)
        for (i in 0 until n) {
            val v = (amp * sin(2 * PI * freq * i / sr + phase)).toInt().toShort()
            out[2 * i] = v
            out[2 * i + 1] = (-v).toShort()
        }
        return out
    }

    private fun snrDb(inRate: Int, freq: Double) {
        val input = sine(inRate, freq, 2.0, 20000.0)
        val frames = input.size / 2
        val out = Resampler.resampleStereo(input, frames, inRate, 48000)
        assertEquals(frames.toLong() * 48000 / inRate, (out.size / 2).toLong())
        var signal = 0.0
        var noise = 0.0
        // Ränder auslassen (dort fehlt dem Filter die Hälfte der Werte)
        for (j in 2000 until out.size / 2 - 2000) {
            val ideal = 20000.0 * sin(2 * PI * freq * j / 48000)
            signal += ideal * ideal
            val e = out[2 * j] - ideal
            noise += e * e
            assertEquals(-out[2 * j].toDouble(), out[2 * j + 1].toDouble(), 1.0)
        }
        val snr = 10 * log10(signal / noise)
        assertTrue("SNR $snr dB bei $freq Hz ($inRate → 48000)", snr > 60)
    }

    @Test
    fun upsample44k() {
        snrDb(44100, 1000.0)
        snrDb(44100, 9000.0)
    }

    @Test
    fun downsample96k() = snrDb(96000, 3000.0)

    @Test
    fun upsample22k() = snrDb(22050, 440.0)

    @Test
    fun sameRateIsUnchanged() {
        val input = sine(48000, 1000.0, 0.1, 1000.0)
        assertSame(input, Resampler.resampleStereo(input, input.size / 2, 48000, 48000))
    }
}
