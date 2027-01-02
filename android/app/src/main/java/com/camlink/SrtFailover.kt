package com.camlink

import android.net.Network
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException

/**
 * SRT caller with a mobile-data safety net. The SRT socket calls a small relay on this phone; the relay forwards the
 * packets to your OBS / PC over Wi-Fi and, when Wi-Fi goes weak or drops, over mobile data instead.
 * The picture reconnects on the new path within a couple of seconds instead of freezing.
 * (Only possible when the PC address can be reached from the internet: a home/LAN address such as 192.168.x.x
 * can only be reached over Wi-Fi, so there the relay just stays on the normal route.)
 */
class PathRelay(
    private val host: String,
    private val port: Int,
    private val localPort: Int,
    private val drops: () -> Int,
    private val onSwitched: () -> Unit,
) {
    private val local = DatagramSocket(null as SocketAddress?).apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort))
        soTimeout = 300
    }
    @Volatile private var peer: SocketAddress? = null
    @Volatile private var remote: InetAddress? = null
    @Volatile private var canSwitch = false
    @Volatile private var stopped = false
    @Volatile private var rsock: DatagramSocket? = null
    @Volatile private var curName = ""
    @Volatile private var curId: Any? = null
    @Volatile private var lastRx = SystemClock.elapsedRealtime()
    @Volatile private var lastTx = 0L
    @Volatile private var switches = 0
    @Volatile private var note = "starting…"
    private val penalty = HashMap<String, Long>()
    private val dropLog = ArrayDeque<Pair<Long, Int>>()
    private var cooldownUntil = 0L

    fun start() {
        Thread({ localLoop() }, "relay-local").start()
        Thread({ remoteLoop() }, "relay-remote").start()
        Thread({ manage() }, "relay-mgr").start()
    }

    fun stop() {
        stopped = true
        try { local.close() } catch (_: Exception) {}
        try { rsock?.close() } catch (_: Exception) {}
    }

    fun status(): String = if (curName.isEmpty()) note else "$note"

    private fun localLoop() {
        val buf = ByteArray(2048)
        while (!stopped) {
            try {
                val p = DatagramPacket(buf, buf.size)
                local.receive(p)
                peer = p.socketAddress
                val rs = rsock; val ra = remote
                if (rs != null && ra != null) {
                    try { rs.send(DatagramPacket(buf, p.length, ra, port)); lastTx = SystemClock.elapsedRealtime() } catch (_: Exception) {}
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) { if (!stopped) Thread.sleep(50) }
        }
    }

    private fun remoteLoop() {
        val buf = ByteArray(2048)
        while (!stopped) {
            val rs = rsock
            if (rs == null) { Thread.sleep(50); continue }
            try {
                val p = DatagramPacket(buf, buf.size)
                rs.receive(p)
                lastRx = SystemClock.elapsedRealtime()
                val pe = peer
                if (pe != null) try { local.send(DatagramPacket(buf, p.length, pe)) } catch (_: Exception) {}
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) { if (!stopped) Thread.sleep(30) }
        }
    }

    private fun fixedAddress(a: InetAddress): Boolean {
        if (a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress) return true
        val b = a.address
        if (b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 0x40) return true   // 100.64/10: VPN (Tailscale etc.)
        if (b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC) return true                                      // IPv6 private
        return false
    }

    private fun open(choice: NetChoice?) {
        val s = DatagramSocket()
        try { (choice?.id as? Network)?.bindSocket(s) } catch (_: Exception) {}
        s.soTimeout = 200
        val old = rsock
        rsock = s
        curId = choice?.id
        curName = choice?.label ?: "default network"
        lastRx = SystemClock.elapsedRealtime()
        try { old?.close() } catch (_: Exception) {}
    }

    private fun manage() {
        while (!stopped && remote == null) {
            try {
                val a = InetAddress.getByName(host)
                canSwitch = !fixedAddress(a) && !host.endsWith(".local")
                remote = a
            } catch (_: Exception) { note = "looking up $host…"; Thread.sleep(1000) }
        }
        if (stopped) return
        if (!canSwitch) {
            open(null)
            note = "Path: normal (this address works over Wi-Fi only, no mobile backup)"
            return
        }
        open(Nets.choose())
        note = "Path: $curName (mobile backup ready)"
        while (!stopped) {
            try { Thread.sleep(400) } catch (_: InterruptedException) { return }
            val now = SystemClock.elapsedRealtime()
            // 1) the network itself is gone  2) we send but nothing comes back  3) the queue keeps overflowing (weak signal)
            val d = drops()
            dropLog.addLast(now to d)
            while (dropLog.isNotEmpty() && now - dropLog.first().first > 4000) dropLog.removeFirst()
            val recentDrops = d - (dropLog.firstOrNull()?.second ?: d)
            val gone = curId != null && !Nets.up(curId!!)
            val silent = now - lastTx < 1500 && now - lastRx > 2500
            val weak = recentDrops >= 4
            if (!(gone || silent || weak) || now < cooldownUntil) continue
            val other = if (curName == "Wi-Fi") Nets.cellChoice() else Nets.wifiChoice()
            val otherOk = other != null && (penalty[other.label] ?: 0L) < now
            if (!otherOk) continue
            penalty[curName] = now + 45_000L
            val from = curName
            open(other)
            switches++
            cooldownUntil = now + 8_000L
            dropLog.clear()
            note = "Path: $curName (switched from $from: ${if (gone) "it dropped" else "it was weak"}; switches: $switches)"
            onSwitched()
        }
    }
}

class FailoverSrtSink(
    private val host: String,
    private val port: Int,
    latencyMs: Int,
    passphrase: String,
    streamId: String,
    maxQueue: Long,
) : Sink() {
    private val localPort = 45679
    private val srt = SrtSink(false, "127.0.0.1", localPort, latencyMs, passphrase, streamId, maxQueue, "SRT")
    private val relay = PathRelay(host, port, localPort, { srt.drops }, { srt.reconnect() })

    override fun start() {
        srt.onNeedKeyFrame = { onNeedKeyFrame?.invoke() }
        relay.start()
        srt.start()
    }
    override fun offer(data: ByteArray) = srt.offer(data)
    override fun pendingBytes() = srt.pendingBytes()
    override fun status() = "SRT → $host:$port | ${relay.status()} | ${srt.status()}"
    override fun stop() { srt.stop(); relay.stop() }
}
