package io.riemer.syncspeaker.core

/**
 * Ein Titel als 16-Bit-PCM, Stereo, interleaved (L, R, L, R …), immer 48 kHz.
 * [framesAvailable] wächst, während der Titel noch übers Netz übertragen wird.
 * [generator] ist gesetzt, wenn jedes Gerät das Signal selbst erzeugen kann (Testsignale).
 */
class PcmSource(
    val id: String,
    val title: String,
    val pcm: ShortArray,
    val totalFrames: Int,
    val generator: String? = null,
) {
    @Volatile
    var framesAvailable: Int = 0

    val durationSec: Double get() = totalFrames / SAMPLE_RATE.toDouble()

    val isComplete: Boolean get() = framesAvailable >= totalFrames

    companion object {
        const val SAMPLE_RATE = 48000

        fun complete(id: String, title: String, pcm: ShortArray, generator: String? = null): PcmSource =
            PcmSource(id, title, pcm, pcm.size / 2, generator).also { it.framesAvailable = it.totalFrames }
    }
}

/** Testsignale, die Host und Lautsprecher identisch selbst erzeugen (keine Übertragung nötig). */
object Generated {
    const val CLICK = "click"
    const val CAL_HOST = "cal-host"
    const val CAL_CLIENT = "cal-client"

    /** Kalibrierung: Host-Chirp bei 0,3 s, Client-Chirp bei 0,8 s nach dem gemeinsamen Start. */
    const val CAL_HOST_AT_SEC = 0.3
    const val CAL_CLIENT_AT_SEC = 0.8
    const val CAL_GAP_SEC = CAL_CLIENT_AT_SEC - CAL_HOST_AT_SEC
    const val CAL_LENGTH_SEC = 1.5

    fun isCalibration(id: String) = id == CAL_HOST || id == CAL_CLIENT

    fun create(generator: String): PcmSource? {
        val sr = PcmSource.SAMPLE_RATE
        return when (generator) {
            CLICK -> PcmSource.complete(CLICK, "Klick-Test (Metronom)", Signals.clickTrack(sr, 120), CLICK)
            CAL_HOST -> PcmSource.complete(
                CAL_HOST, "Kalibrierung (Host)",
                Signals.placeStereo(Signals.chirp(sr), sr, CAL_LENGTH_SEC, CAL_HOST_AT_SEC), CAL_HOST,
            )
            CAL_CLIENT -> PcmSource.complete(
                CAL_CLIENT, "Kalibrierung",
                Signals.placeStereo(Signals.chirp(sr), sr, CAL_LENGTH_SEC, CAL_CLIENT_AT_SEC), CAL_CLIENT,
            )
            else -> null
        }
    }
}
