package io.riemer.syncspeaker.core

/** Ausgabestream (AudioTrack in der App, Simulation in den Tests). Stereo, 16 Bit. */
interface AudioOutput {
    val sampleRate: Int

    /** Schreibt [frames] Frames aus [buf]; blockiert, bis Platz im Puffer ist. */
    fun write(buf: ShortArray, frames: Int): Int

    /** Letzter Zeitstempel des Audiosystems: Frame-Nummer und lokale Zeit (ns), zu der es am Ausgang war. */
    fun getTimestamp(out: FrameTime): Boolean

    fun setPlaybackRate(hz: Int)

    fun underrunCount(): Int
}

class FrameTime {
    var frame = 0L
    var timeNs = 0L
}

/** Rechnet lokale Zeit (System.nanoTime) in Host-Zeit um; null, solange die Uhren nicht abgeglichen sind. */
fun interface HostClock {
    fun toHost(localNs: Long): Long?
}

/**
 * Kern der Synchronisation. Jeder Aufruf von [step] schreibt einen Block von 10 ms.
 *
 * Vor jedem Block wird berechnet, wann der nächste Frame tatsächlich aus dem Lautsprecher
 * kommt (Zeitstempel des Audiosystems + [PlaybackClock]), welche Stelle des Titels dann laufen
 * soll (gemeinsame Uhr) und wie weit das Gerät davon abweicht. [SyncController] gleicht kleine
 * Abweichungen über das Abspieltempo aus und springt bei großen.
 */
class SyncEngine(
    private val out: AudioOutput,
    private val nowNs: () -> Long,
    private val hostClock: HostClock,
    private val fadeFrames: Int = 240,
) {
    class Stats(
        val state: String,
        val errorMs: Double,
        val ratePpm: Double,
        val underruns: Int,
        val jumps: Int,
        val positionSec: Double,
    )

    private class Request(val source: PcmSource, val startHostNs: Long)

    private val sr = out.sampleRate
    private var currentHz = sr + 1
    private val clock = PlaybackClock(currentHz.toDouble())
    private val ctrl = SyncController(sr)
    private val stamp = FrameTime()
    private val buf = ShortArray(CHUNK * 2)
    private var framesWritten = 0L
    private var nextPollNs = 0L
    private var lastFreshNs = 0L
    private var lastUnderruns = -1
    private var active: Request? = null
    private var fadeLeft = 0

    @Volatile
    private var request: Request? = null

    /** Ausgabeverzögerung, die das Audiosystem nicht meldet (aus Kalibrierung/Feinabgleich). */
    @Volatile
    var extraLatencyNs = 0L

    @Volatile
    var stats = Stats("startet", 0.0, 0.0, 0, 0, 0.0)
        private set

    init {
        // Absichtlich 1 Hz neben der Nennrate: Der Resampler des Systems ist so von Anfang
        // an aktiv, und die Latenz ändert sich nicht, sobald später nachgeregelt wird.
        out.setPlaybackRate(currentHz)
    }

    /** Spielt [source] so, dass Frame 0 zur Host-Zeit [startHostNs] erklingt (darf in der Vergangenheit liegen). */
    fun play(source: PcmSource, startHostNs: Long) {
        request = Request(source, startHostNs)
    }

    fun stop() {
        request = null
    }

    fun step() {
        val now = nowNs()

        // 1) Zeitstempel des Audiosystems
        var freshDt = 0.0
        val underruns = out.underrunCount()
        if (lastUnderruns >= 0 && underruns != lastUnderruns) clock.invalidate()
        lastUnderruns = underruns
        if (now >= nextPollNs) {
            if (out.getTimestamp(stamp) && clock.onTimestamp(stamp.frame, stamp.timeNs)) {
                freshDt = if (lastFreshNs == 0L) POLL_NS / 1e9 else ((now - lastFreshNs) / 1e9).coerceAtMost(1.0)
                lastFreshNs = now
            }
            nextPollNs = now + if (clock.isValid) POLL_NS else FAST_POLL_NS
        }

        // 2) Welche Stelle des Titels muss beim nächsten Frame erklingen?
        val req = request
        if (req !== active) {
            active = req
            ctrl.reset()
        }
        var pos = SyncController.UNALIGNED
        val state: String
        if (req == null) {
            state = "bereit"
        } else if (!clock.isValid) {
            state = "warte auf Audio-Zeitstempel"
        } else {
            val presentHost = hostClock.toHost(clock.presentTimeNs(framesWritten))
            if (presentHost == null) {
                state = "warte auf Uhrenabgleich"
            } else {
                val target = (presentHost + extraLatencyNs - req.startHostNs) / 1e9 * sr
                val jumpsBefore = ctrl.jumps
                val wasAligned = ctrl.songPos != SyncController.UNALIGNED
                pos = ctrl.beforeWrite(target, freshDt)
                if (ctrl.jumps != jumpsBefore || !wasAligned) fadeLeft = fadeFrames
                // Vorsteuerung: bekannte Taktabweichungen (Audio-Takt ↔ Systemuhr ↔ Host-Uhr) direkt
                // ausgleichen, der Regler muss dann nur noch den Rest korrigieren.
                val h0 = hostClock.toHost(now)
                val h1 = hostClock.toHost(now + 1_000_000_000L)
                val hostRate = if (h0 != null && h1 != null) (h1 - h0) / 1e9 else 1.0
                val feedForward = (hostRate / clock.ratio).coerceIn(0.995, 1.005)
                var hz = Math.round(sr * feedForward * ctrl.rateFactor).toInt()
                if (hz == sr) hz = sr + 1
                if (hz != currentHz) {
                    out.setPlaybackRate(hz)
                    clock.setRate(now, hz.toDouble())
                    currentHz = hz
                }
                state = when {
                    pos < 0 -> "wartet auf Start"
                    pos >= req.source.totalFrames -> "Titel zu Ende"
                    pos >= req.source.framesAvailable -> "wartet auf Daten"
                    else -> "spielt"
                }
            }
        }
        if (pos == SyncController.UNALIGNED) ctrl.reset()

        // 3) Block füllen und schreiben
        fill(req?.source, pos)
        val written = out.write(buf, CHUNK)
        framesWritten += written
        ctrl.afterWrite(written)
        if (freshDt > 0 || state != stats.state) publish(state, pos, underruns)
    }

    private fun fill(src: PcmSource?, pos: Long) {
        if (src == null || pos == SyncController.UNALIGNED) {
            java.util.Arrays.fill(buf, 0.toShort())
            return
        }
        val avail = src.framesAvailable.toLong()
        val pcm = src.pcm
        for (i in 0 until CHUNK) {
            val f = pos + i
            if (f < 0 || f >= avail) {
                buf[2 * i] = 0
                buf[2 * i + 1] = 0
                continue
            }
            val k = (f * 2).toInt()
            if (fadeLeft > 0) {
                // kurzes Einblenden nach einem Sprung, damit es nicht knackt
                val g = 1.0f - fadeLeft.toFloat() / fadeFrames
                buf[2 * i] = (pcm[k] * g).toInt().toShort()
                buf[2 * i + 1] = (pcm[k + 1] * g).toInt().toShort()
                fadeLeft--
            } else {
                buf[2 * i] = pcm[k]
                buf[2 * i + 1] = pcm[k + 1]
            }
        }
    }

    private fun publish(state: String, pos: Long, underruns: Int) {
        stats = Stats(
            state = state,
            errorMs = ctrl.filteredErrorSec * 1000,
            ratePpm = (currentHz - sr) * 1e6 / sr,
            underruns = underruns,
            jumps = ctrl.jumps,
            positionSec = if (pos == SyncController.UNALIGNED) 0.0 else pos / sr.toDouble(),
        )
    }

    companion object {
        const val CHUNK = 480                 // 10 ms bei 48 kHz
        const val POLL_NS = 250_000_000L      // Zeitstempel alle 250 ms abfragen …
        const val FAST_POLL_NS = 50_000_000L  // … beim Anlaufen öfter
    }
}
