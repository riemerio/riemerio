package io.riemer.syncspeaker

import android.content.Context
import android.net.Uri
import android.util.Log
import io.riemer.syncspeaker.audio.AudioDecoder
import io.riemer.syncspeaker.audio.Recorder
import io.riemer.syncspeaker.audio.SyncPlayer
import io.riemer.syncspeaker.core.CalibrationAnalyzer
import io.riemer.syncspeaker.core.Generated
import io.riemer.syncspeaker.core.HostClock
import io.riemer.syncspeaker.core.PcmSource
import io.riemer.syncspeaker.core.Signals
import io.riemer.syncspeaker.net.Conn
import io.riemer.syncspeaker.net.Msg
import io.riemer.syncspeaker.net.NsdAdvertiser
import io.riemer.syncspeaker.net.TimeServer
import io.riemer.syncspeaker.net.playJson
import io.riemer.syncspeaker.net.sendTrack
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Der Host gibt die gemeinsame Uhr vor (seine System.nanoTime), dekodiert die Musik,
 * verteilt sie und spielt selbst mit.
 */
class Host(private val ctx: Context) {
    class Playing(val id: String, val startNs: Long)

    /** Ein verbundener Lautsprecher. */
    inner class RemoteClient(val conn: Conn, val name: String, val model: String) {
        /** kleine Steuernachrichten (Play/Stop …) – unabhängig von laufenden Übertragungen */
        private val control: ExecutorService = Executors.newSingleThreadExecutor()

        /** Titelübertragungen nacheinander */
        val transfer: ExecutorService = Executors.newSingleThreadExecutor()

        @Volatile
        var status: JSONObject? = null

        @Volatile
        var transferProgress = 0f

        @Volatile
        var calibrationInfo: String? = null

        val readyIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun send(type: Int, json: JSONObject) {
            try {
                control.execute {
                    try {
                        conn.sendJson(type, json)
                    } catch (e: IOException) {
                        conn.close()
                    }
                }
            } catch (e: RuntimeException) {
                // bereits beendet
            }
        }

        fun close() {
            conn.close()
            control.shutdownNow()
            transfer.shutdownNow()
        }
    }

    val player = SyncPlayer(HostClock { it }) // Die Host-Uhr ist die gemeinsame Uhr.
    private val timeServer = TimeServer(Msg.UDP_PORT)
    private val server = bindServer()
    private val advertiser: NsdAdvertiser? = try {
        NsdAdvertiser(ctx, "SyncSpeaker " + App.deviceName(), server.localPort)
    } catch (e: RuntimeException) {
        Log.w(App.TAG, "Bekanntmachen im WLAN nicht möglich – Lautsprecher müssen die IP eingeben", e)
        null
    }
    private val ops = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = true

    val port: Int get() = server.localPort
    val clients = CopyOnWriteArrayList<RemoteClient>()

    @Volatile
    var track: PcmSource? = null
        private set

    @Volatile
    var playing: Playing? = null
        private set

    @Volatile
    var info = "Bereit. Wähle eine Audiodatei oder den Klick-Test."
        private set

    /** Fortschritt beim Dekodieren (0…1) oder -1 */
    @Volatile
    var loadProgress = -1f
        private set

    @Volatile
    var calibrating = false
        private set

    init {
        player.engine.extraLatencyNs = App.extraLatencyNs
        Thread({ acceptLoop() }, "host-accept").start()
        Thread({ keepAliveLoop() }, "host-keepalive").start()
    }

    /** Lebenszeichen, damit Lautsprecher eine tote Verbindung erkennen (sie warten höchstens 15 s). */
    private fun keepAliveLoop() {
        while (running) {
            val json = JSONObject().put("clients", clients.size)
            for (rc in clients) rc.send(Msg.STATUS, json)
            try {
                Thread.sleep(2000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun bindServer(): ServerSocket {
        val s = ServerSocket()
        s.reuseAddress = true
        try {
            s.bind(InetSocketAddress(Msg.TCP_PORT))
        } catch (e: IOException) {
            s.bind(InetSocketAddress(0))
        }
        return s
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                break
            }
            Thread({ serveClient(socket) }, "host-client").start()
        }
    }

    private fun serveClient(socket: Socket) {
        var client: RemoteClient? = null
        try {
            socket.soTimeout = 15_000
            val conn = Conn(socket)
            val hello = conn.receive()
            if (hello.type != Msg.HELLO) {
                conn.close()
                return
            }
            val j = hello.json()
            val rc = RemoteClient(conn, j.optString("name", "?"), j.optString("model", "?"))
            client = rc
            val have = HashSet<String>()
            j.optJSONArray("have")?.let { arr -> for (i in 0 until arr.length()) have.add(arr.optString(i)) }
            conn.sendJson(Msg.WELCOME, JSONObject().put("udpPort", timeServer.port).put("name", App.deviceName()))
            clients.add(rc)
            val t = track
            if (t != null) {
                if (t.id in have) rc.transferProgress = 1f else transferTo(rc, t)
            }
            playing?.let { rc.send(Msg.PLAY, playJson(it.id, it.startNs)) }
            while (running) {
                val m = conn.receive()
                when (m.type) {
                    Msg.STATUS -> rc.status = m.json()
                    Msg.READY -> rc.readyIds.add(m.json().optString("id"))
                }
            }
        } catch (e: Exception) {
            Log.i(App.TAG, "Lautsprecher getrennt: ${e.message}")
        } finally {
            if (client != null) {
                clients.remove(client)
                client.close()
            } else {
                try {
                    socket.close()
                } catch (e: IOException) {
                    // egal
                }
            }
        }
    }

    private fun transferTo(rc: RemoteClient, src: PcmSource) {
        if (!Generated.isCalibration(src.id)) rc.transferProgress = 0f
        try {
            rc.transfer.execute {
                try {
                    sendTrack(rc.conn, src, { Generated.isCalibration(src.id) || track === src }) {
                        if (!Generated.isCalibration(src.id)) rc.transferProgress = it
                    }
                } catch (e: IOException) {
                    rc.conn.close()
                }
            }
        } catch (e: RuntimeException) {
            // Client wurde gerade beendet
        }
    }

    fun loadUri(uri: Uri) {
        if (loadProgress >= 0) return
        loadProgress = 0f
        info = "Lese Datei …"
        Thread({
            try {
                val src = AudioDecoder.decode(ctx, uri) { loadProgress = it }
                setTrack(src)
                info = "Geladen. Mit ▶ starten alle Geräte gemeinsam."
            } catch (e: Exception) {
                Log.w(App.TAG, "Dekodieren fehlgeschlagen", e)
                info = "Datei konnte nicht gelesen werden: ${e.message}"
            } finally {
                loadProgress = -1f
            }
        }, "decoder").start()
    }

    fun loadClickTrack() = ops.execute {
        setTrack(Generated.create(Generated.CLICK)!!)
        info = "Klick-Test geladen. Bei perfektem Gleichlauf hört man einen einzigen Klick, sonst ein „Flam“."
    }

    private fun setTrack(src: PcmSource) {
        stopNow()
        track = src
        for (rc in clients) transferTo(rc, src)
    }

    fun playAll() = ops.execute {
        val t = track
        if (t == null) {
            info = "Erst eine Audiodatei oder den Klick-Test laden."
        } else if (calibrating) {
            info = "Bitte warten, bis die Kalibrierung fertig ist."
        } else {
            val p = Playing(t.id, System.nanoTime() + Msg.START_DELAY_NS)
            playing = p
            val json = playJson(p.id, p.startNs)
            for (rc in clients) rc.send(Msg.PLAY, json)
            player.play(t, p.startNs)
        }
    }

    fun stopAll() = ops.execute { stopNow() }

    private fun stopNow() {
        playing = null
        player.stop()
        for (rc in clients) rc.send(Msg.STOP, JSONObject())
    }

    fun adjustLatency(rc: RemoteClient, deltaNs: Long) = rc.send(Msg.ADJUST_LATENCY, JSONObject().put("deltaNs", deltaNs))

    /**
     * Akustische Kalibrierung: Host und Lautsprecher spielen zum selben gemeinsamen Zeitpunkt je
     * einen Chirp, der Lautsprecher 0,5 s später. Das Host-Mikrofon nimmt beide auf; weicht der
     * Abstand von 0,5 s ab, wird die Latenzkorrektur des Lautsprechers um die Differenz verschoben.
     */
    fun calibrate(rc: RemoteClient) {
        if (calibrating) return
        calibrating = true
        Thread({
            try {
                runCalibration(rc)
            } catch (e: Exception) {
                Log.w(App.TAG, "Kalibrierung fehlgeschlagen", e)
                rc.calibrationInfo = "Fehler: ${e.message}"
            } finally {
                calibrating = false
            }
        }, "calibration").start()
    }

    private fun runCalibration(rc: RemoteClient) {
        ops.submit(Runnable { stopNow() }).get()
        if (rc.status?.optBoolean("synced") != true) {
            rc.calibrationInfo = "noch nicht synchron – kurz warten und erneut versuchen"
            return
        }
        rc.calibrationInfo = "bereite vor …"
        val calClient = Generated.create(Generated.CAL_CLIENT)!!
        val calHost = Generated.create(Generated.CAL_HOST)!!
        if (calClient.id !in rc.readyIds) {
            transferTo(rc, calClient)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (calClient.id !in rc.readyIds) {
                if (System.nanoTime() > deadline) {
                    rc.calibrationInfo = "keine Antwort vom Lautsprecher"
                    return
                }
                Thread.sleep(50)
            }
        }
        val residuals = ArrayList<Double>()
        for (run in 1..3) {
            rc.calibrationInfo = "Messung $run von 3 …"
            val start = System.nanoTime() + 900_000_000L
            rc.send(Msg.PLAY, playJson(calClient.id, start))
            player.play(calHost, start)
            val rec = try {
                Recorder.record(ctx, 2.8)
            } finally {
                player.stop()
                rc.send(Msg.STOP, JSONObject())
            }
            val result = CalibrationAnalyzer.analyze(
                rec.samples, rec.sampleRate,
                Signals.chirp(rec.sampleRate), Signals.chirp(rec.sampleRate, quadrature = true),
                Generated.CAL_GAP_SEC,
            )
            if (result != null) residuals.add(result.residualSec)
            Log.i(App.TAG, "Kalibrierung $run: ${result?.residualSec}")
            Thread.sleep(300)
        }
        if (residuals.isEmpty()) {
            rc.calibrationInfo = "fehlgeschlagen – Lautsprecher näher ans Mikrofon halten und lauter stellen"
            return
        }
        residuals.sort()
        val n = residuals.size
        val median = if (n % 2 == 1) residuals[n / 2] else (residuals[n / 2 - 1] + residuals[n / 2]) / 2
        val spread = (residuals[n - 1] - residuals[0]) * 1000
        rc.send(Msg.ADJUST_LATENCY, JSONObject().put("deltaNs", (median * 1e9).toLong()))
        rc.calibrationInfo = String.format(
            Locale.GERMANY, "korrigiert um %+.1f ms (%d von 3 Messungen, Streuung %.1f ms)", median * 1000, n, spread,
        )
    }

    fun shutdown() {
        running = false
        try {
            server.close()
        } catch (e: IOException) {
            // egal
        }
        for (rc in clients) rc.close()
        clients.clear()
        advertiser?.close()
        timeServer.close()
        ops.shutdownNow()
        player.release()
    }
}
