package io.riemer.syncspeaker.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SyncSpeaker"

/** Macht den Host im WLAN per mDNS/DNS-SD bekannt. */
class NsdAdvertiser(ctx: Context, serviceName: String, tcpPort: Int) : Closeable {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager

    private val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {
            Log.i(TAG, "NSD angemeldet: ${info.serviceName}")
        }

        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "NSD-Anmeldung fehlgeschlagen: $errorCode")
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
    }

    init {
        val info = NsdServiceInfo()
        info.serviceName = serviceName
        info.serviceType = Msg.SERVICE_TYPE
        info.port = tcpPort
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    override fun close() {
        try {
            nsd.unregisterService(listener)
        } catch (e: RuntimeException) {
            // war nicht angemeldet
        }
    }
}

/** Sucht Hosts im WLAN. [onFound] wird für jeden aufgelösten Host aufgerufen (Binder-Thread). */
class NsdFinder(ctx: Context, private val onFound: (InetAddress, Int, String) -> Unit) : Closeable {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val multicastLock: WifiManager.MulticastLock
    private val resolving = AtomicBoolean(false)

    private val discovery = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "NSD-Suche fehlgeschlagen: $errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
        override fun onServiceLost(info: NsdServiceInfo) {}
    }

    init {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("syncspeaker-mdns")
        multicastLock.setReferenceCounted(false)
        multicastLock.acquire()
        nsd.discoverServices(Msg.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
    }

    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo) {
        // Ältere Android-Versionen können nur eine Auflösung gleichzeitig.
        if (!resolving.compareAndSet(false, true)) return
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) {
                resolving.set(false)
            }

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                resolving.set(false)
                val address = resolved.host ?: return
                onFound(address, resolved.port, resolved.serviceName)
            }
        })
    }

    override fun close() {
        try {
            nsd.stopServiceDiscovery(discovery)
        } catch (e: RuntimeException) {
            // Suche lief nicht
        }
        if (multicastLock.isHeld) multicastLock.release()
    }
}
