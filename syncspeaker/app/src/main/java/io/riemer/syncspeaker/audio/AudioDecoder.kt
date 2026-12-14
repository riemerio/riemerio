package io.riemer.syncspeaker.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import io.riemer.syncspeaker.core.PcmSource
import io.riemer.syncspeaker.core.Resampler
import java.io.IOException
import java.nio.ByteOrder
import java.util.UUID

/**
 * Dekodiert eine Audiodatei (MP3, AAC/M4A, FLAC, OGG, WAV … – was das Gerät kann) komplett
 * in 48-kHz-Stereo-PCM. Der Host verteilt danach genau diese Samples an alle Geräte.
 */
object AudioDecoder {
    private const val MAX_SECONDS = 8 * 60

    fun decode(ctx: Context, uri: Uri, progress: (Float) -> Unit): PcmSource {
        val title = title(ctx, uri)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val pcm: PcmBuilder
        var inRate: Int
        try {
            extractor.setDataSource(ctx, uri, null)
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    extractor.selectTrack(i)
                    format = f
                    break
                }
            }
            if (format == null) throw IOException("keine Audiospur gefunden")
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            inRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            pcm = PcmBuilder((minOf(durationUs, MAX_SECONDS * 1_000_000L) * inRate / 1_000_000L).toInt() + inRate)

            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            var isFloat = false
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val idx = c.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val n = extractor.readSampleData(c.getInputBuffer(idx)!!, 0)
                        if (n < 0) {
                            c.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    inRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (o >= 0) {
                    if (info.size > 0) {
                        val buf = c.getOutputBuffer(o)!!
                        // Über Buffer aufrufen: die ByteBuffer-Varianten gibt es erst ab Android 14.
                        (buf as java.nio.Buffer).limit(info.offset + info.size)
                        (buf as java.nio.Buffer).position(info.offset)
                        buf.order(ByteOrder.nativeOrder())
                        if (isFloat) {
                            val fb = buf.asFloatBuffer()
                            val tmp = FloatArray(fb.remaining())
                            fb.get(tmp)
                            pcm.addFloat(tmp, channels)
                        } else {
                            val sb = buf.asShortBuffer()
                            val tmp = ShortArray(sb.remaining())
                            sb.get(tmp)
                            pcm.addShort(tmp, channels)
                        }
                    }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (pcm.frames >= MAX_SECONDS * inRate) outputDone = true // längere Titel werden gekürzt
                    if (durationUs > 0) progress(0.7f * minOf(1f, info.presentationTimeUs.toFloat() / durationUs))
                }
            }
        } finally {
            try {
                codec?.stop()
            } catch (e: IllegalStateException) {
                // egal
            }
            codec?.release()
            extractor.release()
        }
        if (pcm.frames == 0) throw IOException("keine Audiodaten")
        val out = Resampler.resampleStereo(pcm.data, pcm.frames, inRate, PcmSource.SAMPLE_RATE) {
            progress(0.7f + 0.3f * it)
        }
        progress(1f)
        return PcmSource.complete(UUID.randomUUID().toString().substring(0, 8), title, out)
    }

    private fun title(ctx: Context, uri: Uri): String {
        var name: String? = null
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        } catch (e: RuntimeException) {
            // kein Name verfügbar
        }
        try {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(ctx, uri)
                val t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                val a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                if (!t.isNullOrBlank()) return if (!a.isNullOrBlank()) "$a – $t" else t
            } finally {
                r.release()
            }
        } catch (e: Exception) {
            // keine Metadaten
        }
        return name ?: "Unbenannt"
    }

    /** Wachsender Stereo-Puffer; Mono wird verdoppelt, bei mehr als zwei Kanälen zählen die ersten beiden. */
    private class PcmBuilder(initialFrames: Int) {
        var data = ShortArray(maxOf(initialFrames, 48000) * 2)
        var frames = 0

        private fun ensure(extra: Int) {
            val need = (frames + extra) * 2
            if (need > data.size) data = data.copyOf(maxOf(need, data.size + data.size / 2))
        }

        fun addShort(s: ShortArray, channels: Int) {
            val n = s.size / channels
            ensure(n)
            var w = frames * 2
            for (i in 0 until n) {
                val l = s[i * channels]
                data[w++] = l
                data[w++] = if (channels > 1) s[i * channels + 1] else l
            }
            frames += n
        }

        fun addFloat(f: FloatArray, channels: Int) {
            val n = f.size / channels
            ensure(n)
            var w = frames * 2
            for (i in 0 until n) {
                val l = toShort(f[i * channels])
                data[w++] = l
                data[w++] = if (channels > 1) toShort(f[i * channels + 1]) else l
            }
            frames += n
        }

        private fun toShort(v: Float): Short = (v.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }
}
