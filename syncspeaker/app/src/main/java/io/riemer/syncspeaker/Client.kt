package io.riemer.syncspeaker

import android.content.Context
import android.os.Build
import android.util.Log
import io.riemer.syncspeaker.audio.SyncPlayer
import io.riemer.syncspeaker.core.ClockEstimator
import io.riemer.syncspeaker.core.Generated
import io.riemer.syncspeaker.core.HostClock
import io.riemer.syncspeaker.core.PcmSource
import io.riemer.syncspeaker.net.Conn
import io.riemer.syncspeaker.net.Message
import io.riemer.syncspeaker.net.Msg
import io.riemer.syncspeaker.net.NsdFinder
import io.riemer.syncspeaker.net.TimeSyncClient
import io.riemer.syncspeaker.net.receiveTrackData
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** Ein Lautsprecher: sucht den Host, gleicht die Uhr ab und spielt synchron mit. */
class Client(ctx: Context) {
    private class Pending(val id: String, val startNs: Long)

    val estimator = ClockEstimator()
    val player = SyncPlayer(HostClock { local -> estimator.model?.toHost(local) })

    @Volatile
    var info = "Suche Host im WLAN …"
        private set

    @Volatile
    var hostName: String? = null
        private set

    @Volatile
    var trackTitle: String? = null
        private set

    @Volatile
    var receiveProgress = 0f
        private set

    @Volatile
    private var target: InetSocketAddress? = null

    @Volatile
    private var manualTarget = false

    @Volatile
    private var conn: Conn? = null

    @Volatile
    private var timeSync: TimeSyncClient? = null

    @Volatile
    private var running = true

    // nur im Empfangs-Thread benutzt
    private val tracks = HashMap<String, PcmSource>()
    private var pending: Pending? = null

    private val finder: NsdFinder? = try {
        NsdFinder(ctx) { address, port, _ ->
            if (!manualTarget && conn == null) target = InetSocketAddress(address, port)
        }
    } catch (e: RuntimeException) {
        Log.w(App.TAG, "Suche im WLAN nicht möglich – bitte IP des Hosts eingeben", e)
        info = "Automatische Suche nicht verfügbar – bitte IP des Hosts eingeben."
        null
    }

    init {
        player.engine.extraLatencyNs = App.extraLatencyNs
        Thread({ connectLoop() }, "client-connect").start()
        Thread({ statusLoop() }, "client-status").start()
    }

    /** "192.168.1.20" oder "192.168.1.20:48600" */
    fun connectManual(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return false
        val colon = s.lastIndexOf(':')
        val hostPart = if (colon > 0) s.substring(0, colon) else s
        val port = if (colon > 0) s.substring(colon + 1).toIntOrNull() ?: return false else Msg.TCP_PORT
        manualTarget = true
        target = InetSocketAddress.createUnresolved(hostPart, port)
        conn?.close() // bestehende Verbindung trennen, die Schleife verbindet neu
        return true
    }

    fun adjustLatency(deltaNs: Long) {
        val v = player.engine.extraLatencyNs + deltaNs
        player.engine.extraLatencyNs = v
        App.extraLatencyNs = v
    }

    fun resetLatency() = adjustLatency(-player.engine.extraLatencyNs)

    private fun connectLoop() {
        while (running) {
            val t = target
            if (t != null) {
                try {
                    session(t)
                } catch (e: Exception) {
                    if (running) info = "Verbindung getrennt (${e.message}) – versuche erneut …"
                }
                endSession()
            }
            try {
                Thread.sleep(1000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun session(t: InetSocketAddress) {
        info = "Verbinde mit ${t.hostString} …"
        val address = if (t.isUnresolved) InetSocketAddress(t.hostString, t.port) else t
        val socket = Socket()
        try {
            socket.connect(address, 3000)
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        socket.soTimeout = 15_000 // der Host meldet sich alle 2 s
        val c = Conn(socket)
        conn = c
        val have = JSONArray()
        for (src in tracks.values) if (src.isComplete) have.put(src.id)
        c.sendJson(
            Msg.HELLO,
            JSONObject().put("name", App.deviceName()).put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("have", have),
        )
        while (running) handle(c, c.receive())
    }

    private fun endSession() {
        conn?.close()
        conn = null
        timeSync?.close()
        timeSync = null
        estimator.reset()
        player.stop()
        pending = null
        hostName = null
    }

    private fun handle(c: Conn, m: Message) {
        when (m.type) {
            Msg.WELCOME -> {
                val j = m.json()
                hostName = j.optString("name", "Host")
                estimator.reset()
                timeSync?.close()
                timeSync = TimeSyncClient(c.remoteAddress, j.getInt("udpPort"), estimator)
                info = "Verbunden mit $hostName"
            }
            Msg.TRACK_BEGIN -> {
                val j = m.json()
                val id = j.getString("id")
                val gen = j.optString("gen", "")
                val src = if (gen.isNotEmpty()) {
                    Generated.create(gen) ?: return
                } else {
                    val frames = j.getInt("frames")
                    // Speicher sparen: nur den aktuellen Titel (und Testsignale) behalten
                    tracks.values.removeAll { it.generator == null }
                    PcmSource(id, j.optString("title", "?"), ShortArray(frames * 2), frames)
                }
                tracks[id] = src
                if (!Generated.isCalibration(id)) {
                    trackTitle = src.title
                    receiveProgress = if (src.isComplete) 1f else 0f
                }
                val p = pending
                if (p != null && p.id == id) {
                    pending = null
                    player.play(src, p.startNs)
                }
            }
            Msg.TRACK_DATA -> {
                val src = tracks.values.firstOrNull { !it.isComplete && it.generator == null } ?: return
                receiveTrackData(src, m.payload)
                receiveProgress = src.framesAvailable.toFloat() / src.totalFrames
            }
            Msg.TRACK_END -> {
                val id = m.json().optString("id")
                c.sendJson(Msg.READY, JSONObject().put("id", id))
            }
            Msg.PLAY -> {
                val j = m.json()
                val id = j.getString("id")
                val start = j.getLong("start")
                val src = tracks[id]
                if (src != null) {
                    pending = null
                    player.play(src, start)
                } else {
                    // Titel kommt gleich: Start merken (es spielt dann ab der richtigen Stelle)
                    player.stop()
                    pending = Pending(id, start)
                }
            }
            Msg.STOP -> {
                pending = null
                player.stop()
            }
            Msg.ADJUST_LATENCY -> adjustLatency(m.json().getLong("deltaNs"))
            Msg.STATUS -> Unit // Lebenszeichen des Hosts
        }
    }

    private fun statusLoop() {
        while (running) {
            val c = conn
            if (c != null) {
                val st = player.engine.stats
                val model = estimator.model
                val j = JSONObject()
                    .put("state", st.state)
                    .put("err", st.errorMs)
                    .put("ppm", st.ratePpm)
                    .put("ur", st.underruns)
                    .put("jumps", st.jumps)
                    .put("extra", player.engine.extraLatencyNs / 1e6)
                    .put("rtt", if (model != null) model.minRttNs / 1e6 else -1.0)
                    .put("synced", model != null)
                    .put("fallback", player.usingFallback)
                try {
                    c.sendJson(Msg.STATUS, j)
                } catch (e: IOException) {
                    Log.i(App.TAG, "Status nicht gesendet: ${e.message}")
                }
            }
            try {
                Thread.sleep(1000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    fun shutdown() {
        running = false
        finder?.close()
        conn?.close()
        timeSync?.close()
        player.release()
    }
}
