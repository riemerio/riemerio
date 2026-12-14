package io.riemer.syncspeaker.core

import kotlin.math.abs

/**
 * Entscheidet, welches Song-Frame als nächstes geschrieben wird und wie schnell der
 * Ausgabestream laufen soll, damit das Gerät genau zur gemeinsamen Zeit spielt.
 *
 * - Große Abweichung (> [hardJumpSec]): sofort an die richtige Stelle springen.
 * - Kleine Abweichung: Tempo minimal ändern (PI-Regler, max. ±[maxDeviation]).
 *   Der I-Anteil lernt dabei die dauerhafte Taktabweichung des Geräts.
 */
class SyncController(
    private val sampleRate: Int,
    private val hardJumpSec: Double = 0.010,
    private val gain: Double = 0.5,             // 1/s → Fehler klingt mit ~2 s Zeitkonstante ab
    private val integralGain: Double = 0.05,    // 1/s²
    private val maxDeviation: Double = 0.0025,  // ±0,25 % ≈ ±4 Cent, praktisch unhörbar
    private val smoothing: Double = 0.3,        // Glättung der verrauschten Zeitstempel
) {
    var songPos = UNALIGNED
        private set
    var filteredErrorSec = 0.0
        private set
    var rateFactor = 1.0
        private set
    var jumps = 0
        private set
    private var integral = 0.0

    /** Neu einrasten (z. B. neuer Titel). Die gelernte Taktkorrektur bleibt erhalten. */
    fun reset() {
        songPos = UNALIGNED
    }

    /**
     * @param targetPos Song-Frame, das zum Ausgabezeitpunkt des nächsten geschriebenen Frames laufen soll
     * @param freshDtSec > 0, wenn seit dem letzten Aufruf ein neuer Zeitstempel kam (Abstand in s)
     * @return Song-Frame, ab dem der nächste Block geschrieben wird
     */
    fun beforeWrite(targetPos: Double, freshDtSec: Double): Long {
        if (songPos == UNALIGNED) {
            align(targetPos)
            return songPos
        }
        val err = (songPos - targetPos) / sampleRate  // > 0: Gerät ist zu früh dran
        if (abs(err) > hardJumpSec) {
            align(targetPos)
            jumps++
            return songPos
        }
        if (freshDtSec > 0) {
            filteredErrorSec += smoothing * (err - filteredErrorSec)
            val p = gain * filteredErrorSec
            val candidate = integral + integralGain * filteredErrorSec * freshDtSec
            if (abs(p + candidate) < maxDeviation) integral = candidate // Anti-Windup
            rateFactor = 1.0 - (p + integral).coerceIn(-maxDeviation, maxDeviation)
        }
        return songPos
    }

    fun afterWrite(frames: Int) {
        if (songPos != UNALIGNED) songPos += frames
    }

    private fun align(targetPos: Double) {
        songPos = Math.round(targetPos)
        filteredErrorSec = 0.0
        rateFactor = 1.0 - integral.coerceIn(-maxDeviation, maxDeviation)
    }

    companion object {
        const val UNALIGNED = Long.MIN_VALUE
    }
}
