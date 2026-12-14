package io.riemer.syncspeaker.core

import kotlin.math.roundToLong

/**
 * Schätzt aus NTP-artigen Messungen den Versatz und die Drift zwischen der lokalen
 * Uhr (System.nanoTime) und der Uhr des Hosts.
 *
 * Pro Messung: t0 = lokal gesendet, t1 = Host empfangen, t2 = Host gesendet,
 * t3 = lokal empfangen. Der Fehler einer Messung ist höchstens die halbe Differenz
 * zwischen ihrer Paketlaufzeit (RTT) und der kürzesten möglichen. Deshalb zählen nur die
 * Messungen mit den kürzesten Laufzeiten, und je näher am Minimum, desto stärker.
 * Durch diese Punkte wird eine gewichtete Gerade gelegt (Versatz + Drift). Die Drift wird
 * zu 0 hin gedämpft, solange die Messungen nur einen kurzen Zeitraum überspannen.
 */
class ClockEstimator(
    private val windowNs: Long = 60_000_000_000L,
    private val maxSamples: Int = 600,
    private val maxDrift: Double = 500e-6,
) {
    private class Sample(val localNs: Long, val offsetNs: Double, val rttNs: Long)

    /** Abbildung lokale Zeit → Host-Zeit: host = local + offset + drift · (local − ref). */
    class Model(
        val refLocalNs: Long,
        val offsetNs: Double,
        val drift: Double,
        val minRttNs: Long,
        val sampleCount: Int,
    ) {
        fun toHost(localNs: Long): Long =
            localNs + (offsetNs + drift * (localNs - refLocalNs)).roundToLong()
    }

    private val samples = java.util.ArrayDeque<Sample>()

    @Volatile
    var model: Model? = null
        private set

    @Synchronized
    fun addMeasurement(t0: Long, t1: Long, t2: Long, t3: Long) {
        val rtt = (t3 - t0) - (t2 - t1)
        if (t3 < t0 || rtt < 0) return
        val sample = Sample(t0 + (t3 - t0) / 2, ((t1 - t0) + (t2 - t3)) / 2.0, rtt)
        samples.addLast(sample)
        while (samples.size > maxSamples || sample.localNs - samples.peekFirst()!!.localNs > windowNs) {
            samples.removeFirst()
        }
        estimate(sample.localNs)?.let { model = it }
    }

    @Synchronized
    fun reset() {
        samples.clear()
        model = null
    }

    private fun estimate(refNs: Long): Model? {
        if (samples.size < MIN_SAMPLES) return null
        val byRtt = samples.sortedBy { it.rttNs }
        val best = byRtt.subList(0, maxOf(MIN_SAMPLES / 2, samples.size * 15 / 100))
        val rttMin = byRtt[0].rttNs
        var sw = 0.0
        var sx = 0.0
        var sy = 0.0
        for (b in best) {
            val w = weight(b.rttNs - rttMin)
            sw += w
            sx += w * (b.localNs - refNs) / 1e9
            sy += w * b.offsetNs
        }
        val mx = sx / sw
        val my = sy / sw
        var sxx = 0.0
        var sxy = 0.0
        for (b in best) {
            val w = weight(b.rttNs - rttMin)
            val dx = (b.localNs - refNs) / 1e9 - mx
            sxx += w * dx * dx
            sxy += w * dx * (b.offsetNs - my)
        }
        // Gedämpfte Regression: Bei kurzer Messdauer ist sxx klein und die Drift bleibt nahe 0.
        val slopeNsPerSec = sxy / (sxx + DRIFT_DAMPING)
        val drift = (slopeNsPerSec / 1e9).coerceIn(-maxDrift, maxDrift)
        val offsetAtRef = my - drift * 1e9 * mx
        return Model(refNs, offsetAtRef, drift, rttMin, samples.size)
    }

    /** Gewicht nach Laufzeit-Überschuss: 0 ms → 4, 0,5 ms → 2, 1 ms → 0,8, 3 ms → 0,1 */
    private fun weight(excessNs: Long): Double {
        val ms = excessNs / 1e6
        return 1.0 / (0.25 + ms * ms)
    }

    private companion object {
        const val MIN_SAMPLES = 8

        /** entspricht etwa Messrauschen 0,5 ms bei angenommener Drift von ±50 ppm */
        const val DRIFT_DAMPING = 200.0
    }
}
