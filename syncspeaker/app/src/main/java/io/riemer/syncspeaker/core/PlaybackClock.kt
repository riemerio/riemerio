package io.riemer.syncspeaker.core

import kotlin.math.abs

/**
 * Bildet Frame-Nummern des Ausgabestreams auf lokale Ausgabezeitpunkte ab.
 *
 * Grundlage ist der letzte echte Zeitstempel des Audiosystems ("Frame F war zur Zeit T
 * am Ausgang"). Tempoänderungen, die die App seither eingestellt hat, werden stückweise
 * eingerechnet, damit die Vorhersage auch zwischen zwei Zeitstempeln stimmt. Zusätzlich
 * wird gelernt, wie stark der Audio-Takt des Geräts von der Systemuhr abweicht ([ratio]).
 */
class PlaybackClock(initialRateHz: Double) {
    private val segStart = ArrayList<Long>()   // ab diesem lokalen Zeitpunkt gilt segRate
    private val segRate = ArrayList<Double>()
    private var anchorFrame = 0L
    private var anchorTimeNs = 0L
    private var hasAnchor = false
    private var refFrame = 0L                  // Bezug für die Plausibilitätsprüfung
    private var refTimeNs = 0L
    private var longFrame = 0L                 // Bezug für die Taktabweichung (≥ 2 s)
    private var longTimeNs = 0L
    private var hasRef = false
    private var verified = false
    private var ratioUpdates = 0

    /** tatsächliche Frames pro Sekunde (Systemuhr) geteilt durch eingestellte Rate */
    var ratio = 1.0
        private set

    init {
        segStart.add(Long.MIN_VALUE)
        segRate.add(initialRateHz)
    }

    val currentRateHz: Double get() = segRate[segRate.size - 1]

    /** Gültig, sobald zwei Zeitstempel im Abstand von ≥ 0,1 s ein plausibles Tempo ergeben. */
    val isValid: Boolean get() = hasAnchor && verified

    fun setRate(nowNs: Long, rateHz: Double) {
        if (rateHz == currentRateHz) return
        segStart.add(nowNs)
        segRate.add(rateHz)
    }

    /** Nach Aussetzern (Underruns) stimmt die Zuordnung nicht mehr: neu einlernen. */
    fun invalidate() {
        hasAnchor = false
        hasRef = false
        verified = false
    }

    /** @return true, wenn der Zeitstempel neu war und die Uhr gültig ist */
    fun onTimestamp(frame: Long, timeNs: Long): Boolean {
        if (hasAnchor && (frame <= anchorFrame || timeNs <= anchorTimeNs)) return false // unverändert
        anchorFrame = frame
        anchorTimeNs = timeNs
        hasAnchor = true
        if (!hasRef) {
            refFrame = frame
            refTimeNs = timeNs
            longFrame = frame
            longTimeNs = timeNs
            hasRef = true
        } else {
            if (timeNs - refTimeNs >= 100_000_000L) {
                val expected = framesBetween(refTimeNs, timeNs) * ratio
                verified = expected > 0 && abs((frame - refFrame) / expected - 1.0) < 0.02
                refFrame = frame
                refTimeNs = timeNs
            }
            if (timeNs - longTimeNs >= 2_000_000_000L) {
                val r = (frame - longFrame) / framesBetween(longTimeNs, timeNs)
                if (abs(r - 1.0) < 0.005) {
                    val alpha = maxOf(0.3, 1.0 / (ratioUpdates + 1))
                    ratio += alpha * (r - ratio)
                    ratioUpdates++
                }
                longFrame = frame
                longTimeNs = timeNs
            }
        }
        trim()
        return isValid
    }

    /** Lokale Zeit (ns), zu der [frame] am Ausgang zu hören ist. */
    fun presentTimeNs(frame: Long): Long {
        var i = segmentIndexAt(anchorTimeNs)
        var t = anchorTimeNs.toDouble()
        var f = anchorFrame.toDouble()
        while (true) {
            val rate = segRate[i] * ratio
            if (i + 1 >= segStart.size) return (t + (frame - f) / rate * 1e9).toLong()
            val next = segStart[i + 1].toDouble()
            val framesToNext = (next - t) / 1e9 * rate
            if (frame - f <= framesToNext) return (t + (frame - f) / rate * 1e9).toLong()
            f += framesToNext
            t = next
            i++
        }
    }

    /** Frames, die laut eingestellter Rate zwischen [t1] und [t2] abgespielt wurden. */
    private fun framesBetween(t1: Long, t2: Long): Double {
        var i = segmentIndexAt(t1)
        var t = t1
        var frames = 0.0
        while (true) {
            val end = if (i + 1 < segStart.size) minOf(segStart[i + 1], t2) else t2
            frames += (end - t) / 1e9 * segRate[i]
            if (end >= t2) return frames
            t = end
            i++
        }
    }

    private fun segmentIndexAt(timeNs: Long): Int {
        var i = segStart.size - 1
        while (i > 0 && segStart[i] > timeNs) i--
        return i
    }

    private fun trim() {
        // Segmente vor dem ältesten Bezugspunkt werden nicht mehr gebraucht.
        val keepFrom = segmentIndexAt(minOf(anchorTimeNs, refTimeNs, longTimeNs))
        if (keepFrom > 0) {
            segStart.subList(0, keepFrom).clear()
            segRate.subList(0, keepFrom).clear()
        }
    }
}
