package io.riemer.syncspeaker.net

import io.riemer.syncspeaker.core.ClockEstimator
import io.riemer.syncspeaker.core.PcmSource
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/** Nachrichtentypen. Jede TCP-Nachricht: [Int Länge][Byte Typ][Nutzdaten]. */
object Msg {
    const val HELLO = 1           // Client → Host  {name, model, sdk, have: [ids]}
    const val WELCOME = 2         // Host → Client  {udpPort, name}
    const val TRACK_BEGIN = 3     // Host → Client  {id, title, frames, gen?}
    const val TRACK_DATA = 4      // Host → Client  [Int Startframe LE][PCM 16 Bit LE, Stereo]
    const val TRACK_END = 5       // Host → Client  {id}
    const val READY = 6           // Client → Host  {id}
    const val PLAY = 7            // Host → Client  {id, start}  start = Host-Zeit (ns) von Frame 0
    const val STOP = 8            // Host → Client  {}
    const val STATUS = 9          // beide Richtungen, etwa 1× pro Sekunde
    const val ADJUST_LATENCY = 10 // Host → Client  {deltaNs}

    const val TCP_PORT = 48600
    const val UDP_PORT = 48601
    const val SERVICE_TYPE = "_syncspeaker._tcp"
    const val TIME_MAGIC = 0x53594E43
    const val START_DELAY_NS = 1_500_000_000L
    const val CHUNK_FRAMES = 16384
}

class Message(val type: Int, val payload: ByteArray) {
    fun json(): JSONObject = JSONObject(String(payload, Charsets.UTF_8))
}

/** Eine TCP-Verbindung mit einfacher Rahmung. [send] darf von mehreren Threads aufgerufen werden. */
class Conn(private val socket: Socket) : Closeable {
    private val input: DataInputStream
    private val output: DataOutputStream

    init {
        socket.tcpNoDelay = true
        input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
        output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 1 shl 16))
    }

    val remoteAddress: InetAddress get() = socket.inetAddress

    @Synchronized
    fun send(type: Int, payload: ByteArray, len: Int = payload.size) {
        output.writeInt(len + 1)
        output.writeByte(type)
        output.write(payload, 0, len)
        output.flush()
    }

    fun sendJson(type: Int, json: JSONObject) = send(type, json.toString().toByteArray(Charsets.UTF_8))

    /** Blockiert bis zur nächsten Nachricht. */
    fun receive(): Message {
        val len = input.readInt()
        if (len < 1 || len > MAX_MESSAGE) throw IOException("ungültige Nachrichtenlänge $len")
        val type = input.readUnsignedByte()
        val payload = ByteArray(len - 1)
        input.readFully(payload)
        return Message(type, payload)
    }

    override fun close() {
        try {
            socket.close()
        } catch (e: IOException) {
            // schon geschlossen
        }
    }

    companion object {
        const val MAX_MESSAGE = 1 shl 20
    }
}

fun playJson(id: String, startHostNs: Long): JSONObject = JSONObject().put("id", id).put("start", startHostNs)

/**
 * Überträgt einen Titel. Testsignale ([PcmSource.generator]) erzeugt der Client selbst,
 * dafür genügt der Kopf. Bricht ab, sobald [stillWanted] false liefert.
 */
fun sendTrack(conn: Conn, src: PcmSource, stillWanted: () -> Boolean, progress: (Float) -> Unit) {
    val begin = JSONObject().put("id", src.id).put("title", src.title).put("frames", src.totalFrames)
    if (src.generator != null) begin.put("gen", src.generator)
    conn.sendJson(Msg.TRACK_BEGIN, begin)
    if (src.generator == null) {
        val buf = ByteArray(4 + Msg.CHUNK_FRAMES * 4)
        val pcm = src.pcm
        var offset = 0
        while (offset < src.totalFrames) {
            if (!stillWanted()) return
            val n = minOf(Msg.CHUNK_FRAMES, src.totalFrames - offset)
            putIntLE(buf, 0, offset)
            var p = 4
            for (i in offset * 2 until (offset + n) * 2) {
                val v = pcm[i].toInt()
                buf[p++] = v.toByte()
                buf[p++] = (v shr 8).toByte()
            }
            conn.send(Msg.TRACK_DATA, buf, 4 + n * 4)
            offset += n
            progress(offset.toFloat() / src.totalFrames)
        }
    }
    conn.sendJson(Msg.TRACK_END, JSONObject().put("id", src.id))
    progress(1f)
}

/** Schreibt einen empfangenen TRACK_DATA-Block in [dst]. */
fun receiveTrackData(dst: PcmSource, payload: ByteArray) {
    if (payload.size < 4) return
    val offset = getIntLE(payload, 0)
    val frames = minOf((payload.size - 4) / 4, dst.totalFrames - offset)
    if (offset < 0 || frames <= 0) return
    val pcm = dst.pcm
    var p = 4
    for (i in offset * 2 until (offset + frames) * 2) {
        pcm[i] = ((payload[p].toInt() and 0xFF) or (payload[p + 1].toInt() shl 8)).toShort()
        p += 2
    }
    if (offset + frames > dst.framesAvailable) dst.framesAvailable = offset + frames
}

private fun putIntLE(b: ByteArray, at: Int, v: Int) {
    b[at] = v.toByte()
    b[at + 1] = (v shr 8).toByte()
    b[at + 2] = (v shr 16).toByte()
    b[at + 3] = (v shr 24).toByte()
}

private fun getIntLE(b: ByteArray, at: Int): Int =
    (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
        ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

/**
 * Zeitserver des Hosts (UDP). Anfrage: [magic, seq, t0]; Antwort: [magic, seq, t0, t1, t2]
 * mit t1 = Empfangszeit und t2 = Sendezeit des Hosts (System.nanoTime).
 */
class TimeServer(requestedPort: Int) : Closeable {
    private val socket: DatagramSocket = try {
        DatagramSocket(requestedPort)
    } catch (e: SocketException) {
        DatagramSocket(0)
    }

    @Volatile
    private var running = true

    val port: Int get() = socket.localPort

    init {
        Thread({ loop() }, "time-server").apply { isDaemon = true }.start()
    }

    private fun loop() {
        val buf = ByteArray(64)
        val req = ByteBuffer.wrap(buf)
        val reply = ByteArray(32)
        val out = ByteBuffer.wrap(reply)
        val packet = DatagramPacket(buf, buf.size)
        while (running) {
            try {
                packet.length = buf.size
                socket.receive(packet)
                val t1 = System.nanoTime()
                if (packet.length < 16 || req.getInt(0) != Msg.TIME_MAGIC) continue
                out.putInt(0, Msg.TIME_MAGIC)
                out.putInt(4, req.getInt(4))
                out.putLong(8, req.getLong(8))
                out.putLong(16, t1)
                val answer = DatagramPacket(reply, reply.size, packet.socketAddress)
                out.putLong(24, System.nanoTime())
                socket.send(answer)
            } catch (e: IOException) {
                if (!running) break
            }
        }
    }

    override fun close() {
        running = false
        socket.close()
    }
}

/** Fragt laufend die Host-Uhr ab und füttert den [ClockEstimator]. */
class TimeSyncClient(
    private val host: InetAddress,
    private val port: Int,
    private val estimator: ClockEstimator,
) : Closeable {
    private val socket = DatagramSocket(null as java.net.SocketAddress?).apply {
        soTimeout = 300
        bind(InetSocketAddress(0))
    }

    @Volatile
    private var running = true

    /** Zeitpunkt (System.nanoTime) der letzten gültigen Antwort. */
    @Volatile
    var lastReplyNs = 0L
        private set

    init {
        Thread({ loop() }, "time-sync").apply { isDaemon = true }.start()
    }

    private fun loop() {
        val req = ByteArray(16)
        val reqBuf = ByteBuffer.wrap(req)
        val resp = ByteArray(64)
        val respBuf = ByteBuffer.wrap(resp)
        val target = InetSocketAddress(host, port)
        var seq = 0
        while (running) {
            seq++
            try {
                reqBuf.putInt(0, Msg.TIME_MAGIC)
                reqBuf.putInt(4, seq)
                val t0 = System.nanoTime()
                reqBuf.putLong(8, t0)
                socket.send(DatagramPacket(req, req.size, target))
                val packet = DatagramPacket(resp, resp.size)
                while (true) {
                    packet.length = resp.size
                    socket.receive(packet)
                    val t3 = System.nanoTime()
                    // verspätete Antworten auf frühere Anfragen verwerfen
                    if (packet.length >= 32 && respBuf.getInt(0) == Msg.TIME_MAGIC &&
                        respBuf.getInt(4) == seq && respBuf.getLong(8) == t0
                    ) {
                        estimator.addMeasurement(t0, respBuf.getLong(16), respBuf.getLong(24), t3)
                        lastReplyNs = t3
                        break
                    }
                }
            } catch (e: SocketTimeoutException) {
                // Paket verloren – nächster Versuch
            } catch (e: IOException) {
                if (!running) break
            }
            try {
                Thread.sleep(100L)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    override fun close() {
        running = false
        socket.close()
    }
}
