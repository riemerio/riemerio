package io.riemer.syncspeaker.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import io.riemer.syncspeaker.core.AudioOutput
import io.riemer.syncspeaker.core.FrameTime
import io.riemer.syncspeaker.core.HostClock
import io.riemer.syncspeaker.core.PcmSource
import io.riemer.syncspeaker.core.SyncEngine

/**
 * Durchgehend laufender AudioTrack (48 kHz, Stereo, 16 Bit). Es wird ununterbrochen geschrieben,
 * notfalls Stille: So geht das Audiosystem nie in den Standby, und die Latenz bleibt konstant.
 */
class AudioTrackOutput : AudioOutput {
    override val sampleRate = PcmSource.SAMPLE_RATE

    private val track: AudioTrack
    private val ts = AudioTimestamp()
    private val createdNs = System.nanoTime()
    private var lastRealNs = 0L
    private var rateHz = sampleRate.toDouble()

    // Ersatzlösung für Geräte ohne Zeitstempel (siehe fallbackTimestamp)
    private var fbHead = -1L
    private var fbVirtualSec = 0.0
    private val fbPhases = java.util.ArrayDeque<DoubleArray>()

    /** true, wenn das Gerät keine Zeitstempel liefert und die ungenauere Ersatzlösung läuft */
    @Volatile
    var usingFallback = false
        private set

    init {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val bytes = maxOf(minBuf * 4, sampleRate * 4 / 5) // mindestens 200 ms
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bytes)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("AudioTrack konnte nicht geöffnet werden")
        }
        track.play()
    }

    override fun write(buf: ShortArray, frames: Int): Int {
        val r = track.write(buf, 0, frames * 2)
        if (r < 0) {
            Log.w("SyncSpeaker", "AudioTrack.write: $r")
            try {
                Thread.sleep(10)
            } catch (e: InterruptedException) {
                // weiter
            }
            return 0
        }
        return r / 2
    }

    override fun getTimestamp(out: FrameTime): Boolean {
        val now = System.nanoTime()
        if (track.getTimestamp(ts)) {
            lastRealNs = now
            usingFallback = false
            out.frame = ts.framePosition
            out.timeNs = ts.nanoTime
            return true
        }
        val since = now - if (lastRealNs != 0L) lastRealNs else createdNs
        if (since < 3_000_000_000L) return false
        usingFallback = true
        return fallbackTimestamp(now, out)
    }

    /**
     * Ersatz für Geräte ohne AudioTrack.getTimestamp: Die Abspielposition springt nur in
     * Blöcken weiter. Gemerkt wird je Beobachtung "Uhrzeit minus abgespielte Zeit"; das Minimum
     * der letzten 5 s liegt nahe am echten Sprungzeitpunkt. Die Verzögerung danach (bis zum
     * Lautsprecher) ist unbekannt und wird über die Kalibrierung ausgeglichen.
     */
    private fun fallbackTimestamp(now: Long, out: FrameTime): Boolean {
        val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (fbHead < 0 || head < fbHead) {
            fbHead = head
            fbVirtualSec = 0.0
            fbPhases.clear()
            return false
        }
        if (head == fbHead) return false
        fbVirtualSec += (head - fbHead) / rateHz
        fbHead = head
        val nowSec = now / 1e9
        fbPhases.addLast(doubleArrayOf(nowSec, nowSec - fbVirtualSec))
        while (nowSec - fbPhases.peekFirst()[0] > 5.0) fbPhases.removeFirst()
        var minPhase = Double.MAX_VALUE
        for (p in fbPhases) if (p[1] < minPhase) minPhase = p[1]
        out.frame = head
        out.timeNs = ((minPhase + fbVirtualSec) * 1e9).toLong()
        return true
    }

    override fun setPlaybackRate(hz: Int) {
        track.setPlaybackRate(hz)
        rateHz = hz.toDouble()
    }

    override fun underrunCount(): Int = track.getUnderrunCount()

    fun release() {
        try {
            track.pause()
            track.flush()
        } catch (e: IllegalStateException) {
            // egal
        }
        track.release()
    }
}

/** Startet die [SyncEngine] in einem eigenen Audio-Thread. */
class SyncPlayer(hostClock: HostClock) {
    private val output = AudioTrackOutput()
    val engine = SyncEngine(output, { System.nanoTime() }, hostClock)

    @Volatile
    private var running = true
    private val thread = Thread({ loop() }, "sync-audio")

    init {
        thread.start()
    }

    val usingFallback: Boolean get() = output.usingFallback

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        while (running) {
            try {
                engine.step()
            } catch (e: RuntimeException) {
                Log.e("SyncSpeaker", "Fehler im Audio-Thread", e)
                try {
                    Thread.sleep(10)
                } catch (ie: InterruptedException) {
                    break
                }
            }
        }
    }

    fun play(source: PcmSource, startHostNs: Long) = engine.play(source, startHostNs)

    fun stop() = engine.stop()

    fun release() {
        running = false
        try {
            thread.join(1000)
        } catch (e: InterruptedException) {
            // weiter
        }
        output.release()
    }
}
