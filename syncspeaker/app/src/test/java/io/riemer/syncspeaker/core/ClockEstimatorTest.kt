package io.riemer.syncspeaker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random

class ClockEstimatorTest {

    /** Lokale Uhr: local = a + host · (1 + d). Host-Zeit = echte Zeit. */
    private class Clocks(val a: Long, val d: Double) {
        fun local(host: Long): Long = a + Math.round(host * (1 + d))
        fun host(local: Long): Double = (local - a) / (1 + d)
    }

    private fun delay(r: Random): Long {
        var ns = 1_500_000.0 - ln(1 - r.nextDouble()) * 3_000_000.0  // 1,5 ms + exponentiell (Mittel 3 ms)
        if (r.nextDouble() < 0.05) ns += 50_000_000.0 + r.nextDouble() * 100_000_000.0  // WLAN-Ausreißer
        return ns.toLong()
    }

    private fun simulate(seed: Int, clocks: Clocks, seconds: Int, est: ClockEstimator) {
        val r = Random(seed)
        var host = 10_000_000_000L
        val end = host + seconds * 1_000_000_000L
        while (host < end) {
            val d1 = delay(r)
            val d2 = delay(r)
            val t0 = clocks.local(host)
            val t1 = host + d1
            val t2 = t1 + 30_000L
            val t3 = clocks.local(t2 + d2)
            est.addMeasurement(t0, t1, t2, t3)
            host += 100_000_000L
        }
    }

    @Test
    fun noModelBeforeEightMeasurements() {
        val est = ClockEstimator()
        assertNull(est.model)
        for (i in 0 until 7) est.addMeasurement(i * 100L, i * 100L + 5, i * 100L + 6, i * 100L + 10)
        assertNull(est.model)
        est.addMeasurement(700, 705, 706, 710)
        assertTrue(est.model != null)
    }

    @Test
    fun offsetAndDriftUnderWifiJitter() {
        for (seed in 1..10) {
            val clocks = Clocks(a = -7_345_678_901L, d = 37e-6)
            val est = ClockEstimator()
            simulate(seed, clocks, 60, est)
            val m = est.model!!
            // Fehler der Abbildung jetzt und 1 s in der Zukunft
            val nowLocal = clocks.local(70_000_000_000L)
            for (ahead in longArrayOf(0L, 1_000_000_000L)) {
                val err = m.toHost(nowLocal + ahead) - clocks.host(nowLocal + ahead)
                assertTrue("Seed $seed: Fehler ${err / 1e6} ms", abs(err) < 300_000)
            }
            assertEquals("Seed $seed: Drift", -37e-6, m.drift, 8e-6)
        }
    }

    @Test
    fun usableAfterTwoSeconds() {
        val clocks = Clocks(a = 123_456_789L, d = -50e-6)
        val est = ClockEstimator()
        simulate(3, clocks, 2, est)
        val m = est.model!!
        val local = clocks.local(12_000_000_000L)
        val err = m.toHost(local) - clocks.host(local)
        assertTrue("Fehler ${err / 1e6} ms", abs(err) < 1_000_000)
    }

    @Test
    fun ignoresImpossibleMeasurements() {
        val est = ClockEstimator()
        est.addMeasurement(100, 50, 40, 90)   // t3 < t0
        est.addMeasurement(100, 50, 400, 120) // negative Laufzeit
        assertNull(est.model)
    }
}
