package com.camlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/**
 * Keeps Wi-Fi and mobile data both available and lets the stream use whichever works.
 * The stream starts on Wi-Fi when it has internet, otherwise on mobile data, and moves to the
 * other one by itself if the current one drops.
 */
object Nets {
    private var cm: ConnectivityManager? = null
    private val wifi = HashMap<Network, Boolean>()      // network -> has working internet
    private val cell = HashMap<Network, Boolean>()
    private var wifiCb: ConnectivityManager.NetworkCallback? = null
    private var cellCb: ConnectivityManager.NetworkCallback? = null
    @Volatile var running = false
        private set

    private fun cb(map: HashMap<Network, Boolean>) = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { synchronized(this@Nets) { map[n] = map[n] ?: false } }
        override fun onLost(n: Network) { synchronized(this@Nets) { map.remove(n) } }
        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
            synchronized(this@Nets) { map[n] = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        }
    }

    @Synchronized
    fun start(ctx: Context) {
        if (running) return
        val m = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm = m
        try {
            val w = cb(wifi); val c = cb(cell)
            m.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), w)
            // requestNetwork keeps mobile data connected while Wi-Fi is the default, so it is ready as a standby.
            m.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), c)
            wifiCb = w; cellCb = c; running = true
        } catch (e: Exception) { Diag.log("networks: ${e.message}") }
    }

    @Synchronized
    fun stop() {
        try { wifiCb?.let { cm?.unregisterNetworkCallback(it) } } catch (_: Exception) {}
        try { cellCb?.let { cm?.unregisterNetworkCallback(it) } } catch (_: Exception) {}
        wifiCb = null; cellCb = null; running = false
        synchronized(this) { wifi.clear(); cell.clear() }
    }

    @Synchronized fun wifiOk() = wifi.values.any { it }
    @Synchronized fun cellOk() = cell.values.any { it }

    /** Best network right now: Wi-Fi with internet, else mobile data with internet. null = let Android decide. */
    @Synchronized
    fun choose(): NetChoice? {
        wifi.entries.firstOrNull { it.value }?.key?.let { return NetChoice(it.socketFactory, "Wi-Fi", it) }
        cell.entries.firstOrNull { it.value }?.key?.let { return NetChoice(it.socketFactory, "mobile data", it) }
        return null
    }

    @Synchronized fun wifiChoice(): NetChoice? = wifi.entries.firstOrNull { it.value }?.key?.let { NetChoice(it.socketFactory, "Wi-Fi", it) }
    @Synchronized fun cellChoice(): NetChoice? = cell.entries.firstOrNull { it.value }?.key?.let { NetChoice(it.socketFactory, "mobile data", it) }

    @Synchronized
    fun up(id: Any): Boolean = (wifi[id as Network] ?: cell[id]) == true

    fun summary(): String {
        if (!running) return "Checking networks…"
        val w = if (wifiOk()) "Wi-Fi ● ready" else "Wi-Fi ○ not available"
        val c = if (cellOk()) "Mobile data ● ready" else "Mobile data ○ not available"
        return "$w     $c"
    }
}
