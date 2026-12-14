package io.riemer.syncspeaker.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.IOException

/** Kurze Mikrofonaufnahme für die akustische Kalibrierung. */
object Recorder {
    class Recording(val samples: FloatArray, val sampleRate: Int)

    /** Erfordert die Berechtigung RECORD_AUDIO (fragt die Oberfläche vorher ab). */
    @SuppressLint("MissingPermission")
    fun record(ctx: Context, seconds: Double): Recording {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // Möglichst ohne Rauschunterdrückung/Pegelautomatik aufnehmen.
        val unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
        for (rate in intArrayOf(48000, 44100)) {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            val rec = try {
                AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, rate))
            } catch (e: RuntimeException) {
                continue
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                continue
            }
            try {
                val total = (seconds * rate).toInt()
                val data = ShortArray(total)
                rec.startRecording()
                var n = 0
                while (n < total) {
                    val r = rec.read(data, n, minOf(2048, total - n))
                    if (r <= 0) break
                    n += r
                }
                rec.stop()
                return Recording(FloatArray(n) { data[it] / 32768f }, rate)
            } finally {
                rec.release()
            }
        }
        throw IOException("Mikrofon konnte nicht geöffnet werden")
    }
}
