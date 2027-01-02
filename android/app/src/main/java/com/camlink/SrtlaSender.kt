package com.camlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SRTLA (SRT Link Aggregation) sender – the same wire protocol used by Belabox / IRL streaming apps.
 *
 * An SRT socket in this app "calls" 127.0.0.1:[localPort]; every UDP datagram it produces is relayed
 * to the remote SRTLA receiver over *every* available network (Wi-Fi and cellular are pinned with
 * ConnectivityManager so Android does not silently route everything over one of them).
 * The receiver re-assembles the flow and hands it to an ordinary SRT listener.
 */
class SrtlaSender(
    ctx: Context,
    private val host: String,
    private val port: Int,
    private val localPort: Int,
) {
    companion object {
        const val T_KEEPALIVE = 0x9000
        const val T_ACK = 0x9100
        const val T_REG1 = 0x9200
        const val T_REG2 = 0x9201
        const val T_REG3 = 0x9202
        const val T_REG_ERR = 0x9210
        const val T_REG_NGP = 0x9211
        const val T_REG_NAK = 0x9212
        const val ID_LEN = 256
        const val WIN_INIT = 20_000
        const val WIN_MIN = 1_000
        const val WIN_MAX = 60_000
        const val LINK_TIMEOUT_MS = 4_000L
    }

    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val local = DatagramSocket(null as SocketAddress?).apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort))
        soTimeout = 500
    }
    @Volatile private var localPeer: SocketAddress? = null
    @Volatile private var stopped = false
    private val id = ByteArray(ID_LEN).also { SecureRandom().nextBytes(it) }
    @Volatile private var groupReady = false
    @Volatile private var reg1Link: Link? = null
    @Volatile private var reg1SentAt = 0L
    private val links = CopyOnWriteArrayList<Link>()
    private val callbacks = ArrayList<ConnectivityManager.NetworkCallback>()
    private val seqLink = ByteArray(1 shl 16)   // seq & 0xFFFF -> link index + 1

    inner class Link(val name: String, val network: Network, val remote: InetAddress) {
        val sock = DatagramSocket().also { network.bindSocket(it); it.soTimeout = 500 }
        @Volatile var connected = false
        @Volatile var lastRx = SystemClock.elapsedRealtime()
        @Volatile var lastKeepalive = 0L
        @Volatile var lastReg = 0L
        @Volatile var inFlight = 0
        @Volatile var window = WIN_INIT
        @Volatile var txBytes = 0L
        var rateMark = 0L; var rateTime = SystemClock.elapsedRealtime(); @Volatile var mbps = 0.0
        val index: Int get() = links.indexOf(this)

        fun send(b: ByteArray, len: Int = b.size) {
            try { sock.send(DatagramPacket(b, len, remote, port)); txBytes += len } catch (_: Exception) {}
        }
        fun sendType(t: Int, withId: Boolean) {
            val b = ByteArray(if (withId) 2 + ID_LEN else 2)
            b[0] = (t shr 8).toByte(); b[1] = t.toByte()
            if (withId) System.arraycopy(id, 0, b, 2, ID_LEN)
            send(b)
        }
        fun score() = window.toDouble() / (inFlight + 1)
    }

    fun start() {
        watch(NetworkCapabilities.TRANSPORT_WIFI, "Wi-Fi")
        watch(NetworkCapabilities.TRANSPORT_CELLULAR, "Mobile")
        Thread({ localLoop() }, "srtla-local").start()
        Thread({ managerLoop() }, "srtla-mgr").start()
    }

    private fun watch(transport: Int, name: String) {
        val req = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Thread({
                    try {
                        val addr = network.getByName(host)
                        val l = Link(name, network, addr)
                        links.removeAll { it.name == name }
                        links += l
                        Thread({ linkLoop(l) }, "srtla-$name").start()
                    } catch (e: Exception) { Log.w("CamLink", "link $name: ${e.message}") }
                }, "srtla-bind-$name").start()
            }
            override fun onLost(network: Network) {
                links.filter { it.network == network }.forEach { dropLink(it) }
            }
        }
        callbacks += cb
        try { cm.requestNetwork(req, cb) } catch (e: Exception) { Log.w("CamLink", "requestNetwork $name: ${e.message}") }
    }

    private fun dropLink(l: Link) {
        links.remove(l)
        try { l.sock.close() } catch (_: Exception) {}
        if (reg1Link == l) reg1Link = null
    }

    // SRT socket -> links
    private fun localLoop() {
        val buf = ByteArray(2048)
        while (!stopped) {
            val p = DatagramPacket(buf, buf.size)
            try { local.receive(p) } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
            localPeer = p.socketAddress
            if (!groupReady) continue
            val best = links.filter { it.connected }.maxByOrNull { it.score() } ?: continue
            val len = p.length
            if (len >= 4 && (buf[0].toInt() and 0x80) == 0) {
                val seq = ((buf[0].toInt() and 0x7F) shl 24) or ((buf[1].toInt() and 0xFF) shl 16) or
                    ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
                seqLink[seq and 0xFFFF] = (best.index + 1).toByte()
                best.inFlight++
            }
            best.send(buf, len)
        }
    }

    // remote -> SRT socket
    private fun linkLoop(l: Link) {
        val buf = ByteArray(2048)
        while (!stopped && links.contains(l)) {
            val p = DatagramPacket(buf, buf.size)
            try { l.sock.receive(p) } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
            l.lastRx = SystemClock.elapsedRealtime()
            val len = p.length
            if (len < 2) continue
            val type = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
            when (type) {
                T_REG2 -> if (len == 2 + ID_LEN && reg1Link == l) {
                    System.arraycopy(buf, 2, id, 0, ID_LEN)
                    groupReady = true
                    reg1Link = null
                }
                T_REG3 -> l.connected = true
                T_REG_NGP, T_REG_ERR -> { groupReady = false; l.connected = false; reg1Link = null }
                T_REG_NAK -> l.connected = false
                T_KEEPALIVE -> {}
                T_ACK -> onAck(buf, len)
                else -> {
                    if (len >= 16 && (buf[0].toInt() and 0x80) != 0) onSrtControl(buf, len)
                    val peer = localPeer ?: continue
                    try { local.send(DatagramPacket(buf, len, peer)) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun onAck(b: ByteArray, len: Int) {
        var o = 4
        while (o + 4 <= len) {
            val seq = ((b[o].toInt() and 0x7F) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
            val li = (seqLink[seq and 0xFFFF].toInt() and 0xFF) - 1
            links.getOrNull(li)?.let {
                if (it.inFlight > 0) it.inFlight--
                it.window = minOf(WIN_MAX, it.window + 30)
            }
            o += 4
        }
    }

    /** SRT NAK (control type 3): penalise the links that carried the lost packets. */
    private fun onSrtControl(b: ByteArray, len: Int) {
        val ctl = ((b[0].toInt() and 0x7F) shl 8) or (b[1].toInt() and 0xFF)
        if (ctl != 3) return
        var o = 16
        while (o + 4 <= len) {
            val w = ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
            val seq = w and 0x7FFFFFFF
            val li = (seqLink[seq and 0xFFFF].toInt() and 0xFF) - 1
            links.getOrNull(li)?.let { it.window = maxOf(WIN_MIN, it.window - 200) }
            o += if (w < 0) 8 else 4     // range: skip the end value too
        }
    }

    private fun managerLoop() {
        while (!stopped) {
            val now = SystemClock.elapsedRealtime()
            for (l in links) {
                if (l.connected && now - l.lastRx > LINK_TIMEOUT_MS) l.connected = false
                if (!l.connected) {
                    if (now - l.lastReg > 1000) {
                        l.lastReg = now
                        if (groupReady) l.sendType(T_REG2, true)
                        else if (reg1Link == null || now - reg1SentAt > 2500) {
                            reg1Link = l; reg1SentAt = now
                            l.sendType(T_REG1, true)
                        }
                    }
                } else if (now - l.lastKeepalive > 1000) {
                    l.lastKeepalive = now
                    l.sendType(T_KEEPALIVE, false)
                }
                if (now - l.rateTime >= 1000) {
                    l.mbps = (l.txBytes - l.rateMark) * 8.0 / ((now - l.rateTime) / 1000.0) / 1e6
                    l.rateMark = l.txBytes; l.rateTime = now
                    l.inFlight = l.inFlight / 2   // age out un-acked (lost) packets so a lossy link is not starved forever
                }
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
    }

    fun status(): String {
        if (links.isEmpty()) return "no network links yet"
        return links.joinToString("  ") {
            "${it.name}:${if (it.connected) "%.1f Mbps".format(it.mbps) else "connecting"}"
        }
    }

    fun stop() {
        stopped = true
        callbacks.forEach { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        links.forEach { try { it.sock.close() } catch (_: Exception) {} }
        try { local.close() } catch (_: Exception) {}
    }
}
