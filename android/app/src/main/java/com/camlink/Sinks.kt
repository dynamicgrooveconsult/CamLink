package com.camlink

import android.util.Log
import io.github.thibaultbee.srtdroid.core.enums.SockOpt
import io.github.thibaultbee.srtdroid.core.enums.Transtype
import io.github.thibaultbee.srtdroid.core.models.SrtSocket
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Bounded send queue. On overflow it drops everything queued (stale video is useless) and reports it. */
class SendQueue(private val maxBytes: Long) {
    private val q = LinkedBlockingQueue<ByteArray>()
    private val bytes = AtomicLong(0)
    fun offer(d: ByteArray): Boolean {
        var ok = true
        if (bytes.get() + d.size > maxBytes) { clear(); ok = false }
        q.offer(d); bytes.addAndGet(d.size.toLong())
        return ok
    }
    fun poll(ms: Long): ByteArray? = q.poll(ms, TimeUnit.MILLISECONDS)?.also { bytes.addAndGet(-it.size.toLong()) }
    fun clear() { q.clear(); bytes.set(0) }
    fun pending(): Long = bytes.get()
}

abstract class Sink {
    var onNeedKeyFrame: (() -> Unit)? = null
    val sent = AtomicLong(0)
    abstract fun start()
    abstract fun stop()
    abstract fun offer(data: ByteArray)
    abstract fun pendingBytes(): Long
    abstract fun status(): String
}

/** Phone listens on a TCP port; PC connects over Wi-Fi, USB tethering, or `adb forward` (USB cable). */
class TcpServerSink(private val port: Int, private val maxQueue: Long) : Sink() {
    private var server: ServerSocket? = null
    @Volatile private var stopped = false
    private val clients = CopyOnWriteArrayList<Client>()

    private inner class Client(val sock: Socket) {
        val q = SendQueue(maxQueue)
        val peer = sock.remoteSocketAddress.toString()
        @Volatile var alive = true
        init {
            Thread({
                try {
                    val out: OutputStream = sock.getOutputStream()
                    while (alive && !stopped) {
                        val d = q.poll(200) ?: continue
                        out.write(d); sent.addAndGet(d.size.toLong())
                    }
                } catch (_: Exception) {
                } finally {
                    alive = false
                    try { sock.close() } catch (_: Exception) {}
                    clients.remove(this)
                }
            }, "tcp-client").start()
        }
    }

    override fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        Thread({
            while (!stopped) {
                try {
                    val c = s.accept()
                    c.tcpNoDelay = true
                    c.sendBufferSize = 48 * 1024       // small kernel buffer = no hidden delay
                    clients += Client(c)
                    onNeedKeyFrame?.invoke()
                } catch (_: Exception) { if (!stopped) Thread.sleep(100) }
            }
        }, "tcp-accept").start()
    }

    override fun offer(data: ByteArray) {
        for (c in clients) if (!c.q.offer(data)) onNeedKeyFrame?.invoke()
    }

    override fun pendingBytes() = clients.maxOfOrNull { it.q.pending() } ?: 0L
    override fun status() =
        if (clients.isEmpty()) "TCP :$port waiting for PC…" else "TCP :$port → ${clients.joinToString { it.peer }}"

    override fun stop() {
        stopped = true
        try { server?.close() } catch (_: Exception) {}
        clients.forEach { it.alive = false; try { it.sock.close() } catch (_: Exception) {} }
    }
}

/** SRT in caller mode (phone connects out) or listener mode (PC connects in). */
class SrtSink(
    private val listener: Boolean,
    private val host: String,
    private val port: Int,
    private val latencyMs: Int,
    private val passphrase: String,
    private val streamId: String,
    private val maxQueue: Long,
    private val label: String = "SRT",
) : Sink() {
    private val q = SendQueue(maxQueue)
    @Volatile private var stopped = false
    @Volatile private var connected = false
    @Volatile private var info = "starting…"
    private var thread: Thread? = null
    private var server: SrtSocket? = null
    @Volatile private var active: SrtSocket? = null

    private fun configure(s: SrtSocket) {
        s.setSockFlag(SockOpt.TRANSTYPE, Transtype.LIVE)
        s.setSockFlag(SockOpt.PAYLOADSIZE, 1316)
        s.setSockFlag(SockOpt.LATENCY, latencyMs)
        s.setSockFlag(SockOpt.CONNTIMEO, 4000)
        if (passphrase.length >= 10) s.setSockFlag(SockOpt.PASSPHRASE, passphrase)
        if (streamId.isNotEmpty()) s.setSockFlag(SockOpt.STREAMID, streamId)
    }

    override fun start() {
        thread = Thread({ if (listener) runListener() else runCaller() }, "srt-sink").also { it.start() }
    }

    private fun pump(s: SrtSocket) {
        connected = true
        active = s
        q.clear()
        onNeedKeyFrame?.invoke()
        try {
            while (!stopped) {
                val d = q.poll(200) ?: continue
                s.send(d, 0, d.size)
                sent.addAndGet(d.size.toLong())
            }
        } finally {
            connected = false
            active = null
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun runCaller() {
        while (!stopped) {
            val s = SrtSocket()
            try {
                configure(s)
                info = "connecting to $host:$port…"
                s.connect(host, port)
                info = "connected → $host:$port"
                pump(s)
            } catch (e: Exception) {
                info = "retrying ($host:$port): ${e.message}"
                try { s.close() } catch (_: Exception) {}
                Thread.sleep(1000)
            }
        }
    }

    private fun runListener() {
        while (!stopped) {
            val srv = SrtSocket()
            try {
                configure(srv)
                srv.bind("0.0.0.0", port)
                srv.listen(1)
                server = srv
                info = "listening on :$port"
                while (!stopped) {
                    val accepted = srv.accept()
                    val client = accepted.first
                    val addr = accepted.second
                    info = "client $addr"
                    pump(client)
                    info = "listening on :$port"
                }
            } catch (e: Exception) {
                info = "listener error: ${e.message}"
                try { srv.close() } catch (_: Exception) {}
                if (!stopped) Thread.sleep(1000)
            }
        }
    }

    /** How many times the queue overflowed (the link could not keep up). */
    @Volatile var drops = 0

    /** Drop the current connection so the caller loop dials again at once (used after a network switch). */
    fun reconnect() { try { active?.close() } catch (_: Exception) {} }

    override fun offer(data: ByteArray) {
        if (!connected) return
        if (!q.offer(data)) { drops++; onNeedKeyFrame?.invoke() }
    }

    override fun pendingBytes() = q.pending()
    override fun status() = "$label: $info"

    override fun stop() {
        stopped = true
        try { active?.close() } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        try { thread?.join(1500) } catch (_: Exception) {}
    }
}

/**
 * Bonded mode: an SRT caller aimed at a local UDP port; [SrtlaSender] spreads those SRT packets
 * over Wi-Fi and mobile data towards an SRTLA receiver (the CamLink PC receiver or any Belabox srtla_rec).
 */
class BondedSink(
    ctx: android.content.Context,
    private val host: String,
    private val port: Int,
    private val latencyMs: Int,
    private val passphrase: String,
    private val streamId: String,
    maxQueue: Long,
) : Sink() {
    private val localPort = 45678
    private val bond = SrtlaSender(ctx, host, port, localPort)
    private val srt = SrtSink(false, "127.0.0.1", localPort, latencyMs, passphrase, streamId, maxQueue, "SRT")

    override fun start() {
        srt.onNeedKeyFrame = { onNeedKeyFrame?.invoke() }
        bond.start()
        srt.start()
    }
    override fun offer(data: ByteArray) = srt.offer(data)
    override fun pendingBytes() = srt.pendingBytes()
    override fun status() = "Bonded → $host:$port | ${bond.status()} | ${srt.status()}"
    override fun stop() { srt.stop(); bond.stop() }
}
