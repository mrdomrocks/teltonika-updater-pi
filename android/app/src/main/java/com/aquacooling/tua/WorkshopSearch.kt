package com.aquacooling.tua

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class WorkshopSearch(
    context: Context,
    private val onHost: (FoundPi) -> Unit,
    private val onStatus: (Int) -> Unit,
    private val onSubnetFinished: () -> Unit,
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(48)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var stopped = false

    fun start() {
        startSubnet()
        startNsd()
    }

    fun startSubnet() {
        Thread {
            when (val lan = lanHosts()) {
                Lan.OffWifi -> postStatus(R.string.need_wifi)
                Lan.TooWide -> postStatus(R.string.network_too_wide)
                is Lan.Hosts -> scan(lan.addresses)
            }
        }.start()
    }

    fun startNsd() {
        if (stopped || listener != null) return
        try {
            val lock = wifi.createMulticastLock("tua")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicast = lock
        } catch (_: Exception) {
            // The address sweep still runs without multicast.
        }
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (stopped) return
                pending.add(serviceInfo)
                main.post { pump() }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }
        listener = discovery
        try {
            nsd.discoverServices("_tua._tcp.", NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (_: Exception) {
            listener = null
        }
    }

    fun stop() {
        stopped = true
        stopDiscovery()
        pool.shutdownNow()
        try {
            multicast?.release()
        } catch (_: Exception) {
            // Already released.
        }
        multicast = null
    }

    private fun scan(addresses: List<String>) {
        if (addresses.isEmpty()) {
            main.post {
                if (!stopped) onSubnetFinished()
            }
            return
        }
        val left = AtomicInteger(addresses.size)
        for (address in addresses) {
            if (stopped) return
            try {
                pool.execute {
                    try {
                        if (!stopped && portOpen(address)) {
                            val origin = "https://$address:${Origins.DEFAULT_PORT}"
                            val identity = Identity.fetch(origin, 2000, 2000)
                            if (identity != null) deliver(FoundPi(identity.origin, identity.name))
                        }
                    } finally {
                        if (left.decrementAndGet() == 0) {
                            main.post {
                                if (!stopped) onSubnetFinished()
                            }
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                return
            }
        }
    }

    private fun lanHosts(): Lan {
        val network = connectivity.activeNetwork ?: return Lan.OffWifi
        val caps = connectivity.getNetworkCapabilities(network) ?: return Lan.OffWifi
        val onLan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!onLan) return Lan.OffWifi
        val link = connectivity.getLinkProperties(network) ?: return Lan.OffWifi
        val chosen = link.linkAddresses.firstOrNull { address ->
            val ip = address.address
            ip is Inet4Address && ip.isSiteLocalAddress
        } ?: return Lan.TooWide
        val ipv4 = chosen.address as Inet4Address
        val text = ipv4.hostAddress ?: return Lan.TooWide
        return Lan.Hosts(LanMath.hosts(text, LanMath.scanPrefix(chosen.prefixLength)))
    }

    private fun portOpen(host: String): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, Origins.DEFAULT_PORT), 500)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun pump() {
        if (resolving || stopped) return
        val next = pending.poll() ?: return
        resolving = true
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                resolving = false
                main.post { pump() }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                resolving = false
                val host = hostLiteral(serviceInfo)
                val port = serviceInfo.port
                if (host != null && port in 1..65535) {
                    try {
                        pool.execute {
                            val origin = Origins.normalize("https://$host:$port") ?: return@execute
                            val identity = Identity.fetch(origin, 2000, 2000)
                            if (identity != null) deliver(FoundPi(identity.origin, identity.name))
                        }
                    } catch (_: RejectedExecutionException) {
                        // Search was cancelled.
                    }
                }
                main.post { pump() }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                @Suppress("DEPRECATION")
                nsd.resolveService(next, pool, resolveListener)
            } else {
                @Suppress("DEPRECATION")
                nsd.resolveService(next, resolveListener)
            }
        } catch (_: Exception) {
            resolving = false
        }
    }

    private fun hostLiteral(info: NsdServiceInfo): String? {
        val address = if (Build.VERSION.SDK_INT >= 34) {
            val addresses = info.hostAddresses
            addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
        } else {
            @Suppress("DEPRECATION")
            info.host
        }
        return address?.let(::literal)
    }

    private fun literal(address: InetAddress): String {
        val bare = address.hostAddress?.substringBefore('%') ?: return ""
        return if (bare.contains(':')) "[$bare]" else bare
    }

    private fun deliver(pi: FoundPi) {
        if (stopped) return
        main.post {
            if (!stopped) onHost(pi)
        }
    }

    private fun postStatus(message: Int) {
        main.post {
            if (!stopped) onStatus(message)
        }
    }

    private fun stopDiscovery() {
        val current = listener ?: return
        listener = null
        try {
            nsd.stopServiceDiscovery(current)
        } catch (_: Exception) {
            // Discovery had already stopped.
        }
    }

    private sealed interface Lan {
        data object OffWifi : Lan
        data object TooWide : Lan
        data class Hosts(val addresses: List<String>) : Lan
    }
}
