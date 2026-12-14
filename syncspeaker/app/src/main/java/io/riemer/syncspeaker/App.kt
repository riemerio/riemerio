package io.riemer.syncspeaker

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

/** Hält die aktive Rolle (Host oder Lautsprecher) unabhängig vom Lebenszyklus der Activity. */
object App {
    const val TAG = "SyncSpeaker"
    private const val PREFS = "syncspeaker"
    private const val KEY_EXTRA = "extraLatencyNs"

    private lateinit var context: Context
    private var wifiLock: WifiManager.WifiLock? = null

    var host: Host? = null
        private set
    var client: Client? = null
        private set

    fun init(ctx: Context) {
        if (!::context.isInitialized) context = ctx.applicationContext
    }

    private fun prefs(): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Gerätespezifische Latenzkorrektur (aus Kalibrierung oder Feinabgleich), bleibt gespeichert. */
    var extraLatencyNs: Long
        get() = prefs().getLong(KEY_EXTRA, 0L)
        set(value) {
            prefs().edit().putLong(KEY_EXTRA, value).apply()
        }

    fun startHost(): Host {
        stopAll()
        acquireWifi()
        return Host(context).also { host = it }
    }

    fun startClient(): Client {
        stopAll()
        acquireWifi()
        return Client(context).also { client = it }
    }

    fun stopAll() {
        host?.shutdown()
        host = null
        client?.shutdown()
        client = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    /** WLAN-Energiesparen verzögert Pakete um bis zu ~100 ms; das stört den Uhrenabgleich. */
    @Suppress("DEPRECATION")
    private fun acquireWifi() {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifi.createWifiLock(mode, "syncspeaker").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    fun deviceName(): String {
        val name = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: RuntimeException) {
            null
        }
        return if (name.isNullOrBlank()) Build.MODEL else name
    }

    fun localIp(): String? {
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (nif in all) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        if (nif.name.startsWith("wlan")) return addr.hostAddress
                        if (fallback == null) fallback = addr.hostAddress
                    }
                }
            }
            return fallback
        } catch (e: Exception) {
            return null
        }
    }

    fun formatMs(ns: Long): String = String.format(Locale.GERMANY, "%+.1f ms", ns / 1e6)
}
