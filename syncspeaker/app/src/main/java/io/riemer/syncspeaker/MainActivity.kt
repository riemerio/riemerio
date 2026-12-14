package io.riemer.syncspeaker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.riemer.syncspeaker.core.SyncEngine
import java.util.Locale

/** Einfache Oberfläche ohne Layout-Dateien: Startauswahl, Host-Ansicht, Lautsprecher-Ansicht. */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var content: LinearLayout
    private var refresher: Runnable? = null
    private var pendingCalibration: Host.RemoteClient? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        App.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_MUSIC
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        val pad = dp(16)
        content.setPadding(pad, pad, pad, pad)
        val scroll = ScrollView(this)
        scroll.addView(content)
        scroll.setOnApplyWindowInsetsListener { v, insets -> applyInsets(v, insets) }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        super.onPause()
        stopRefresh()
    }

    override fun onDestroy() {
        stopRefresh()
        if (isFinishing) App.stopAll()
        super.onDestroy()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (App.host != null || App.client != null) confirmQuit() else super.onBackPressed()
    }

    private fun applyInsets(v: View, insets: WindowInsets): WindowInsets {
        // Ab Android 15 zeichnet die App bis unter die Systemleisten.
        if (Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            v.setPadding(i.left, i.top, i.right, i.bottom)
        } else {
            @Suppress("DEPRECATION")
            v.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
            )
        }
        return insets
    }

    private fun render() {
        val h = App.host
        val c = App.client
        when {
            h != null -> showHost(h)
            c != null -> showClient(c)
            else -> showStart()
        }
    }

    // ---------- Start ----------

    private fun showStart() {
        stopRefresh()
        content.removeAllViews()
        add(label("SyncSpeaker", 26f, bold = true))
        add(label(INTRO))
        add(button("Als Host starten (Musik wählen)") { launchRole { App.startHost() } })
        add(button("Als Lautsprecher beitreten") { launchRole { App.startClient() } })
        add(
            label(
                "Dieses Gerät: ${App.deviceName()} · IP ${App.localIp() ?: "–"}\n" +
                    "Gespeicherte Latenzkorrektur: ${App.formatMs(App.extraLatencyNs)}",
                13f,
            ),
        )
        add(label(SOURCES_HINT, 13f))
    }

    private fun launchRole(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            App.stopAll()
            toast("Start fehlgeschlagen: ${e.message}")
        }
        render()
    }

    // ---------- Host ----------

    private fun showHost(h: Host) {
        content.removeAllViews()
        add(label("Host", 22f, bold = true))
        val address = add(label(size = 13f))
        add(row(button("Audiodatei wählen …") { pickFile() }, button("Klick-Test") { h.loadClickTrack() }))
        add(row(button("▶ Abspielen") { h.playAll() }, button("■ Stopp") { h.stopAll() }))
        val trackInfo = add(label())
        val own = add(label(size = 13f))
        add(label("Lautsprecher", 18f, bold = true))
        val list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        add(list)
        val empty = add(label("Noch keine Lautsprecher verbunden. Auf den anderen Geräten „Als Lautsprecher beitreten“ wählen.", 13f))
        add(label(HOST_HELP, 13f))
        add(button("Host beenden") { confirmQuit() })

        val rows = LinkedHashMap<Host.RemoteClient, ClientRow>()
        startRefresh {
            val current = h.clients.toList()
            address.text = "IP ${App.localIp() ?: "?"} · Port ${h.port} · ${current.size} Lautsprecher verbunden"
            trackInfo.text = trackText(h)
            own.text = "Dieses Gerät: " + statsText(h.player.engine.stats, h.player.engine.extraLatencyNs)
            val gone = rows.keys.filter { it !in current }
            for (rc in gone) rows.remove(rc)?.let { list.removeView(it.root) }
            for (rc in current) {
                val r = rows.getOrPut(rc) { ClientRow(h, rc).also { list.addView(it.root) } }
                r.update()
            }
            empty.visibility = if (current.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun trackText(h: Host): String {
        val sb = StringBuilder()
        val load = h.loadProgress
        if (load >= 0) sb.append(String.format(Locale.GERMANY, "Lese Datei … %d %%\n", (load * 100).toInt()))
        val t = h.track
        if (t == null) {
            sb.append("Kein Titel geladen.\n")
        } else {
            sb.append("Titel: ").append(t.title).append(" (").append(formatDuration(t.durationSec)).append(")")
            sb.append(if (h.playing != null) " – läuft\n" else " – gestoppt\n")
        }
        sb.append(h.info)
        return sb.toString()
    }

    private inner class ClientRow(private val h: Host, private val rc: Host.RemoteClient) {
        val root = LinearLayout(this@MainActivity)
        private val title = label(bold = true)
        private val details = label(size = 13f)

        init {
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(0, dp(10), 0, dp(10))
            root.addView(title)
            root.addView(details)
            root.addView(
                row(
                    button("Kalibrieren") { startCalibration(h, rc) },
                    button("1 ms früher") { h.adjustLatency(rc, 1_000_000L) },
                    button("1 ms später") { h.adjustLatency(rc, -1_000_000L) },
                ),
            )
        }

        fun update() {
            title.text = "${rc.name} (${rc.model})"
            val s = rc.status
            val sb = StringBuilder()
            if (s == null) {
                sb.append("verbunden, warte auf Status …")
            } else {
                sb.append(
                    String.format(
                        Locale.GERMANY, "%s · Abweichung %+.2f ms · Tempo %+.0f ppm\n",
                        s.optString("state"), s.optDouble("err"), s.optDouble("ppm"),
                    ),
                )
                sb.append(
                    if (s.optBoolean("synced")) {
                        String.format(Locale.GERMANY, "Uhr synchron (RTT %.1f ms)", s.optDouble("rtt"))
                    } else {
                        "Uhr wird abgeglichen …"
                    },
                )
                sb.append(
                    String.format(
                        Locale.GERMANY, " · Korrektur %+.1f ms · Sprünge %d · Aussetzer %d",
                        s.optDouble("extra"), s.optInt("jumps"), s.optInt("ur"),
                    ),
                )
                if (s.optBoolean("fallback")) sb.append("\n⚠ Gerät liefert keine Audio-Zeitstempel – ungenauer")
            }
            if (h.track != null && rc.transferProgress < 1f) {
                sb.append(String.format(Locale.GERMANY, "\nÜbertragung %d %%", (rc.transferProgress * 100).toInt()))
            }
            rc.calibrationInfo?.let { sb.append("\nKalibrierung: ").append(it) }
            details.text = sb.toString()
        }
    }

    @Suppress("DEPRECATION")
    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*")
        try {
            startActivityForResult(i, REQ_PICK)
        } catch (e: RuntimeException) {
            toast("Keine Dateiauswahl verfügbar")
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            App.host?.loadUri(uri)
        }
    }

    private fun startCalibration(h: Host, rc: Host.RemoteClient) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingCalibration = rc
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (h.calibrating) {
            toast("Kalibrierung läuft bereits")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Kalibrieren: ${rc.name}")
            .setMessage(
                "Lege „${rc.name}“ direkt neben dieses Gerät (Mikrofon) und stelle beide auf gut hörbare " +
                    "Lautstärke. Es folgen drei kurze Doppel-Pieptöne. Die laufende Wiedergabe wird dafür gestoppt.",
            )
            .setPositiveButton("Start") { _, _ -> h.calibrate(rc) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        val rc = pendingCalibration
        pendingCalibration = null
        val h = App.host
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && rc != null && h != null) {
            startCalibration(h, rc)
        } else {
            toast("Ohne Mikrofon keine Kalibrierung – der Feinabgleich nach Gehör geht trotzdem.")
        }
    }

    // ---------- Lautsprecher ----------

    private fun showClient(c: Client) {
        content.removeAllViews()
        add(label("Lautsprecher", 22f, bold = true))
        val status = add(label())
        val stats = add(label(size = 13f))
        add(label("Feinabgleich nach Gehör (verschiebt nur dieses Gerät):", 15f, bold = true))
        add(row(button("5 ms früher") { c.adjustLatency(5_000_000L) }, button("1 ms früher") { c.adjustLatency(1_000_000L) }))
        add(row(button("1 ms später") { c.adjustLatency(-1_000_000L) }, button("5 ms später") { c.adjustLatency(-5_000_000L) }))
        add(button("Korrektur auf 0 setzen") { c.resetLatency() })
        add(label("Host wird nicht gefunden? IP-Adresse eingeben (steht auf dem Host):", 13f))
        val ip = EditText(this)
        ip.hint = "z. B. 192.168.178.20"
        ip.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ip.setSingleLine()
        add(row(ip, button("Verbinden") { if (!c.connectManual(ip.text.toString())) toast("Ungültige Adresse") }))
        add(label(CLIENT_HELP, 13f))
        add(button("Lautsprecher beenden") { confirmQuit() })

        startRefresh {
            val sb = StringBuilder(c.info)
            val title = c.trackTitle
            if (title != null) {
                sb.append("\nTitel: ").append(title)
                if (c.receiveProgress < 1f) {
                    sb.append(String.format(Locale.GERMANY, " (empfangen %d %%)", (c.receiveProgress * 100).toInt()))
                }
            }
            status.text = sb.toString()
            val m = c.estimator.model
            val clock = if (m == null) {
                "Uhr: noch nicht abgeglichen"
            } else {
                String.format(
                    Locale.GERMANY, "Uhr: synchron · RTT %.1f ms · Drift %+.1f ppm · %d Messungen",
                    m.minRttNs / 1e6, m.drift * 1e6, m.sampleCount,
                )
            }
            val warn = if (c.player.usingFallback) "\n⚠ Keine Audio-Zeitstempel – ungenauer Ersatzmodus" else ""
            stats.text = statsText(c.player.engine.stats, c.player.engine.extraLatencyNs) + "\n" + clock + warn
        }
    }

    // ---------- Hilfsfunktionen ----------

    private fun confirmQuit() {
        AlertDialog.Builder(this)
            .setMessage(if (App.host != null) "Host beenden? Alle Lautsprecher verstummen." else "Lautsprecher beenden?")
            .setPositiveButton("Beenden") { _, _ ->
                App.stopAll()
                render()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun statsText(st: SyncEngine.Stats, extraNs: Long): String = String.format(
        Locale.GERMANY,
        "%s · Abweichung %+.2f ms · Tempo %+.0f ppm\nPosition %s · Sprünge %d · Aussetzer %d · Korrektur %s",
        st.state, st.errorMs, st.ratePpm, formatDuration(st.positionSec), st.jumps, st.underruns, App.formatMs(extraNs),
    )

    private fun formatDuration(sec: Double): String {
        val s = maxOf(0, sec.toInt())
        return String.format(Locale.GERMANY, "%d:%02d", s / 60, s % 60)
    }

    private fun startRefresh(block: () -> Unit) {
        stopRefresh()
        val r = object : Runnable {
            override fun run() {
                block()
                ui.postDelayed(this, 400)
            }
        }
        refresher = r
        r.run()
    }

    private fun stopRefresh() {
        refresher?.let { ui.removeCallbacks(it) }
        refresher = null
    }

    private fun <T : View> add(v: T): T {
        content.addView(v)
        return v
    }

    private fun row(vararg views: View): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (v in views) r.addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return r
    }

    private fun label(text: String = "", size: Float = 15f, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        if (bold) t.setTypeface(null, Typeface.BOLD)
        t.setPadding(0, dp(6), 0, dp(6))
        return t
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val REQ_PICK = 1
        private const val REQ_MIC = 2

        private const val INTRO =
            "Mehrere Android-Geräte spielen denselben Titel zeitgleich ab. Ein Gerät ist der Host: Es wählt " +
                "die Musik, verteilt sie und spielt selbst mit. Alle anderen treten als Lautsprecher bei. " +
                "Alle Geräte müssen im selben WLAN sein."

        private const val SOURCES_HINT =
            "Quellen: lokale Audiodateien (MP3, M4A/AAC, FLAC, OGG, WAV …) und ein Klick-Test. YouTube und " +
                "Spotify lassen sich nicht direkt einbinden: Beide Apps geben ihre Audiodaten nicht heraus " +
                "(Details in der README)."

        private const val HOST_HELP =
            "So geht’s: 1) Lautsprecher verbinden lassen. 2) Klick-Test laden und ▶ drücken – klingt jeder " +
                "Klick einfach, passt alles. 3) Hört man Doppelklicks, den Lautsprecher kalibrieren (neben " +
                "den Host legen) oder mit „früher/später“ nachstellen. 4) Audiodatei wählen und abspielen. " +
                "Die Kalibrierung gilt für diesen Host; nach einem Host-Wechsel neu kalibrieren."

        private const val CLIENT_HELP =
            "Der Lautsprecher folgt automatisch dem Host. App im Vordergrund lassen (der Bildschirm bleibt an) " +
                "und die Lautstärke an jedem Gerät selbst einstellen."
    }
}
