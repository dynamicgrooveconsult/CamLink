package com.camlink

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocketFactory

/** A network the stream can use (Wi-Fi or mobile data). id identifies it so a lost network can be detected. */
class NetChoice(val factory: javax.net.SocketFactory, val label: String, val id: Any)

/** One place to publish to. url = full address including the stream key: rtmp(s)://host[:port]/app/streamkey */
data class RtmpTarget(val id: String, val name: String, val url: String)

/**
 * Minimal RTMP / RTMPS publisher (H.264 + AAC). One instance = one destination (YouTube, Facebook, ...).
 * It keeps its own small queue, drops stale video when the link is slow, and reconnects by itself.
 */
class RtmpPublisher(
    val target: RtmpTarget,
    private val maxQueueBytes: Long,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val hasAudio: Boolean,
    private val onNeedKey: () -> Unit,
    private val onSent: (Int) -> Unit,
    private val pickNet: () -> NetChoice? = { null },
    private val netUp: (Any) -> Boolean = { true },
) {
    private class Item(val audio: Boolean, val ptsUs: Long, val key: Boolean, val data: ByteArray)

    private val q = LinkedBlockingQueue<Item>()
    private val queued = AtomicLong(0)
    @Volatile private var stopped = false
    @Volatile var state = "Connecting…"
        private set
    @Volatile var live = false
        private set
    @Volatile private var waitKey = true
    @Volatile private var avcConfig: ByteArray? = null
    private var thread: Thread? = null
    @Volatile private var sock: Socket? = null

    fun pending(): Long = queued.get()
    fun primeConfig(c: ByteArray?) { if (c != null && avcConfig == null) avcConfig = c }

    fun start() {
        thread = Thread({ loop() }, "rtmp-${target.name}").also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        stopped = true
        try { sock?.close() } catch (_: Exception) {}
        thread?.interrupt()
    }

    // ------------------------------------------------------------ input from the encoders

    fun video(annexB: ByteArray, ptsUs: Long, key: Boolean, config: ByteArray?) {
        if (config != null) avcConfig = config
        if (!live) return
        if (waitKey) { if (!key) return; waitKey = false }
        if (queued.get() + annexB.size > maxQueueBytes) {            // link too slow: drop everything stale, resume on a key frame
            q.clear(); queued.set(0)
            waitKey = true
            onNeedKey()
            if (!key) return
            waitKey = false
        }
        val d = annexbToAvcc(annexB)
        q.offer(Item(false, ptsUs, key, d)); queued.addAndGet(d.size.toLong())
    }

    fun audio(aac: ByteArray, ptsUs: Long) {
        if (!hasAudio || !live) return
        if (queued.get() > maxQueueBytes * 2) return
        q.offer(Item(true, ptsUs, false, aac)); queued.addAndGet(aac.size.toLong())
    }

    // ------------------------------------------------------------ connection loop

    private fun loop() {
        while (!stopped) {
            try {
                session()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (stopped) break
                live = false
                state = "Retrying: " + (e.message ?: e.javaClass.simpleName).take(60)
                Diag.log("rtmp ${target.name}: ${e.message}")
            }
            live = false
            try { sock?.close() } catch (_: Exception) {}
            q.clear(); queued.set(0)
            if (stopped) break
            try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
        }
    }

    private class Url(val tls: Boolean, val host: String, val port: Int, val app: String, val key: String, val tcUrl: String)

    private fun parse(u: String): Url {
        val m = Regex("^(rtmps?)://([^/:]+)(?::(\\d+))?/(.+)$", RegexOption.IGNORE_CASE).find(u.trim())
            ?: throw IllegalArgumentException("Address must look like rtmp://server/app/key")
        val tls = m.groupValues[1].equals("rtmps", true)
        val port = m.groupValues[3].toIntOrNull() ?: if (tls) 443 else 1935
        val path = m.groupValues[4].trimEnd('/')
        val cut = path.lastIndexOf('/')
        if (cut <= 0) throw IllegalArgumentException("Stream key is missing")
        val app = path.substring(0, cut)
        val key = path.substring(cut + 1)
        val tc = (if (tls) "rtmps" else "rtmp") + "://" + m.groupValues[2] + ":" + port + "/" + app
        return Url(tls, m.groupValues[2], port, app, key, tc)
    }

    // RTMP state of one session
    private lateinit var inp: InputStream
    private lateinit var out: OutputStream
    private var inChunk = 128
    private var outChunk = 4096
    private var received = 0L
    private var lastAck = 0L
    private var window = 2_500_000L
    @Volatile private var dead: String? = null

    private fun session() {
        val u = parse(target.url)
        state = "Connecting…"
        live = false
        val net = pickNet()
        val plain = { net?.factory?.createSocket() ?: Socket() }
        val s: Socket = if (u.tls) {
            val raw = plain()
            raw.connect(InetSocketAddress(u.host, u.port), 10_000)
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, u.host, u.port, true).also {
                (it as javax.net.ssl.SSLSocket).startHandshake()
            }
        } else plain().also { it.connect(InetSocketAddress(u.host, u.port), 10_000) }
        sock = s
        s.tcpNoDelay = true
        s.soTimeout = 10_000
        try { s.sendBufferSize = 128 * 1024 } catch (_: Exception) {}
        inp = s.getInputStream(); out = s.getOutputStream()
        inChunk = 128; outChunk = 4096; received = 0; lastAck = 0; window = 2_500_000; dead = null
        chunks.clear()

        handshake()
        sendMsg(2, 1, 0, 0, ByteBuffer.allocate(4).putInt(outChunk).array())          // our chunk size
        sendMsg(3, 20, 0, 0, amfCmd("connect", 1.0) { o ->
            o.write(0x03)
            prop(o, "app", u.app); prop(o, "type", "nonprivate")
            prop(o, "flashVer", "FMLE/3.0 (compatible; GrooveCamLink)"); prop(o, "tcUrl", u.tcUrl)
            o.write(byteArrayOf(0, 0, 9))
        })
        waitResult(1.0, "connect")
        sendMsg(3, 20, 0, 0, amfCmd("releaseStream", 2.0) { o -> o.write(5); amfStr(o, u.key) })
        sendMsg(3, 20, 0, 0, amfCmd("FCPublish", 3.0) { o -> o.write(5); amfStr(o, u.key) })
        sendMsg(3, 20, 0, 0, amfCmd("createStream", 4.0) { o -> o.write(5) })
        val sid = waitResult(4.0, "createStream").let { b ->
            if (b.size >= 8) ByteBuffer.wrap(b, b.size - 8, 8).double.toInt().coerceAtLeast(1) else 1
        }
        sendMsg(4, 20, 0, sid, amfCmd("publish", 0.0) { o -> o.write(5); amfStr(o, u.key); amfStr(o, "live") })
        waitPublish()

        sendMsg(4, 18, 0, sid, metadata())
        if (hasAudio) sendMsg(5, 8, 0, sid, byteArrayOf(0xAF.toByte(), 0, 0x11, 0x90.toByte()))
        s.soTimeout = 0

        // reader: keeps acks / pings flowing and notices a dropped connection
        val reader = Thread({
            try { while (!stopped && dead == null) handle(readMsg()) }
            catch (e: Exception) { if (!stopped) dead = e.message ?: "connection closed" }
        }, "rtmp-read-${target.name}")
        reader.isDaemon = true; reader.start()

        q.clear(); queued.set(0)
        waitKey = true; live = true
        val via = net?.label?.let { " via $it" } ?: ""
        state = "Live$via"
        onNeedKey()

        var base = -1L
        var sentHeader = false
        while (!stopped) {
            dead?.let { throw java.io.IOException(it) }
            if (net != null && !netUp(net.id)) throw java.io.IOException("${net.label} lost - switching network")
            val it = q.poll(200, TimeUnit.MILLISECONDS) ?: continue
            queued.addAndGet(-it.data.size.toLong())
            if (base < 0) {
                if (it.audio || !it.key) continue                   // start the stream on a key frame
                base = it.ptsUs
            }
            val ts = (it.ptsUs - base) / 1000
            if (ts < 0) continue
            if (!it.audio) {
                if (!sentHeader) {
                    val hdr = avcHeader(avcConfig) ?: continue
                    sendMsg(6, 9, 0, sid, hdr); sentHeader = true
                }
                val body = ByteArray(5 + it.data.size)
                body[0] = if (it.key) 0x17 else 0x27
                body[1] = 1
                System.arraycopy(it.data, 0, body, 5, it.data.size)
                sendMsg(6, 9, ts, sid, body)
            } else {
                val body = ByteArray(2 + it.data.size)
                body[0] = 0xAF.toByte(); body[1] = 1
                System.arraycopy(it.data, 0, body, 2, it.data.size)
                sendMsg(5, 8, ts, sid, body)
            }
        }
    }

    // ------------------------------------------------------------ handshake + wire format

    private fun readFully(b: ByteArray, n: Int = b.size) {
        var o = 0
        while (o < n) {
            val r = inp.read(b, o, n - o)
            if (r < 0) throw java.io.EOFException("Server closed the connection")
            o += r
        }
        received += n
    }

    private fun handshake() {
        val c1 = ByteArray(1536)
        java.util.Random().nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0
        out.write(byteArrayOf(3)); out.write(c1); out.flush()
        val s0 = ByteArray(1); readFully(s0)
        val s1 = ByteArray(1536); readFully(s1)
        out.write(s1); out.flush()
        val s2 = ByteArray(1536); readFully(s2)
    }

    private val wlock = Any()

    private fun sendMsg(csid: Int, type: Int, ts: Long, sid: Int, body: ByteArray) {
        val bo = ByteArrayOutputStream(body.size + 64)
        val ext = ts >= 0xFFFFFF
        val t24 = if (ext) 0xFFFFFF else ts.toInt()
        bo.write(csid and 0x3F)
        bo.write(t24 shr 16); bo.write(t24 shr 8); bo.write(t24)
        bo.write(body.size shr 16); bo.write(body.size shr 8); bo.write(body.size)
        bo.write(type)
        bo.write(sid and 0xFF); bo.write((sid shr 8) and 0xFF); bo.write((sid shr 16) and 0xFF); bo.write((sid shr 24) and 0xFF)
        if (ext) bo.write(ByteBuffer.allocate(4).putInt(ts.toInt()).array())
        var p = 0
        while (true) {
            val n = minOf(outChunk, body.size - p)
            bo.write(body, p, n); p += n
            if (p >= body.size) break
            bo.write(0xC0 or (csid and 0x3F))
            if (ext) bo.write(ByteBuffer.allocate(4).putInt(ts.toInt()).array())
        }
        synchronized(wlock) { out.write(bo.toByteArray()); out.flush() }
        onSent(bo.size())
    }

    private class Msg(val type: Int, val body: ByteArray)
    private class Part(var type: Int = 0, var len: Int = 0, var ts: Long = 0, var ext: Boolean = false, var buf: ByteArrayOutputStream? = null)
    private val chunks = HashMap<Int, Part>()

    private fun readMsg(): Msg {
        while (true) {
            val b0 = inp.read(); if (b0 < 0) throw java.io.EOFException("Server closed the connection")
            received++
            val fmt = b0 shr 6
            var csid = b0 and 0x3F
            if (csid == 0) { val x = inp.read(); received++; csid = 64 + x }
            else if (csid == 1) { val x = inp.read(); val y = inp.read(); received += 2; csid = 64 + x + y * 256 }
            val st = chunks.getOrPut(csid) { Part() }
            val hdr = ByteArray(when (fmt) { 0 -> 11; 1 -> 7; 2 -> 3; else -> 0 })
            if (hdr.isNotEmpty()) readFully(hdr)
            if (fmt <= 2) {
                st.ts = (((hdr[0].toInt() and 0xFF) shl 16) or ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)).toLong()
                if (fmt <= 1) {
                    st.len = ((hdr[3].toInt() and 0xFF) shl 16) or ((hdr[4].toInt() and 0xFF) shl 8) or (hdr[5].toInt() and 0xFF)
                    st.type = hdr[6].toInt() and 0xFF
                }
                st.ext = st.ts == 0xFFFFFFL
                st.buf = null
            }
            if (st.ext) { val e = ByteArray(4); readFully(e) }
            if (st.buf == null) st.buf = ByteArrayOutputStream(st.len.coerceAtLeast(16))
            val have = st.buf!!.size()
            val n = minOf(inChunk, st.len - have)
            if (n > 0) { val data = ByteArray(n); readFully(data); st.buf!!.write(data) }
            if (st.buf!!.size() >= st.len) {
                val m = Msg(st.type, st.buf!!.toByteArray())
                st.buf = null
                return m
            }
        }
    }

    private fun handle(m: Msg) {
        when (m.type) {
            1 -> if (m.body.size >= 4) inChunk = ByteBuffer.wrap(m.body).int.coerceIn(1, 1 shl 24)
            5 -> if (m.body.size >= 4) window = ByteBuffer.wrap(m.body).int.toLong() and 0xFFFFFFFFL
            4 -> if (m.body.size >= 6 && ((m.body[0].toInt() shl 8) or (m.body[1].toInt() and 0xFF)) == 6) {
                val pong = byteArrayOf(0, 7, m.body[2], m.body[3], m.body[4], m.body[5])
                sendMsg(2, 4, 0, 0, pong)
            }
            20 -> {
                val s = String(m.body, Charsets.ISO_8859_1)
                if (s.contains("onStatus")) {
                    Regex("NetStream\\.[A-Za-z.]+|NetConnection\\.[A-Za-z.]+").find(s)?.value?.let { code ->
                        if (code.contains("Failed") || code.contains("BadName") || code.contains("Rejected") || code.contains("Closed") || code.contains("Unpublish")) {
                            dead = code
                        }
                    }
                }
            }
        }
        if (received - lastAck >= window / 2) {
            lastAck = received
            sendMsg(2, 3, 0, 0, ByteBuffer.allocate(4).putInt((received and 0x7FFFFFFF).toInt()).array())
        }
    }

    /** Reads until the _result / _error for this transaction. Returns the bytes after the command name + transaction. */
    private fun waitResult(txn: Double, what: String): ByteArray {
        val end = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < end) {
            val m = readMsg()
            if (m.type != 20) { handle(m); continue }
            val (name, t, rest) = readCmd(m.body) ?: continue
            if (name == "_error") throw java.io.IOException("$what refused: " + String(rest, Charsets.ISO_8859_1).filter { it.code in 32..126 }.takeLast(80))
            if (name == "_result" && t == txn) return rest
        }
        throw java.io.IOException("$what timed out")
    }

    private fun waitPublish() {
        val end = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < end) {
            val m = readMsg()
            if (m.type != 20) { handle(m); continue }
            val s = String(m.body, Charsets.ISO_8859_1)
            if (s.contains("NetStream.Publish.Start")) return
            if (s.contains("onStatus") || s.contains("_error")) {
                val code = Regex("NetStream\\.[A-Za-z.]+|NetConnection\\.[A-Za-z.]+").find(s)?.value ?: "refused"
                if (!code.contains("Publish.Start")) throw java.io.IOException(
                    if (code.contains("BadName")) "Stream key rejected (check key / event is ready)" else "Publish refused: $code")
            }
        }
        throw java.io.IOException("Publish timed out")
    }

    private fun readCmd(b: ByteArray): Triple<String, Double, ByteArray>? {
        if (b.size < 4 || b[0].toInt() != 2) return null
        val n = ((b[1].toInt() and 0xFF) shl 8) or (b[2].toInt() and 0xFF)
        if (3 + n + 9 > b.size) return null
        val name = String(b, 3, n, Charsets.ISO_8859_1)
        val p = 3 + n
        if (b[p].toInt() != 0) return null
        val t = ByteBuffer.wrap(b, p + 1, 8).double
        return Triple(name, t, b.copyOfRange(p + 9, b.size))
    }

    // ------------------------------------------------------------ AMF0 + FLV helpers

    private fun amfStr(o: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        o.write(2); o.write(b.size shr 8); o.write(b.size); o.write(b)
    }
    private fun amfNum(o: ByteArrayOutputStream, d: Double) { o.write(0); o.write(ByteBuffer.allocate(8).putDouble(d).array()) }
    private fun key(o: ByteArrayOutputStream, k: String) { val b = k.toByteArray(); o.write(b.size shr 8); o.write(b.size); o.write(b) }
    private fun prop(o: ByteArrayOutputStream, k: String, v: String) { key(o, k); amfStr(o, v) }
    private fun prop(o: ByteArrayOutputStream, k: String, v: Double) { key(o, k); amfNum(o, v) }

    private fun amfCmd(name: String, txn: Double, args: (ByteArrayOutputStream) -> Unit): ByteArray {
        val o = ByteArrayOutputStream()
        amfStr(o, name); amfNum(o, txn); args(o)
        return o.toByteArray()
    }

    private fun metadata(): ByteArray {
        val o = ByteArrayOutputStream()
        amfStr(o, "@setDataFrame"); amfStr(o, "onMetaData")
        o.write(8); o.write(ByteBuffer.allocate(4).putInt(if (hasAudio) 9 else 5).array())
        prop(o, "duration", 0.0); prop(o, "width", width.toDouble()); prop(o, "height", height.toDouble())
        prop(o, "framerate", fps.toDouble()); prop(o, "videocodecid", 7.0)
        if (hasAudio) {
            prop(o, "audiocodecid", 10.0); prop(o, "audiosamplerate", 48000.0); prop(o, "audiosamplesize", 16.0)
            key(o, "stereo"); o.write(1); o.write(1)
        }
        o.write(byteArrayOf(0, 0, 9))
        return o.toByteArray()
    }

    companion object {
        /** Split an Annex-B buffer into NAL units (without start codes). */
        fun nals(d: ByteArray): List<IntArray> {
            val res = ArrayList<IntArray>()
            var i = 0
            var start = -1
            while (i + 2 < d.size) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                    if (start >= 0) {
                        var e = i
                        while (e > start && d[e - 1].toInt() == 0) e--
                        res += intArrayOf(start, e)
                    }
                    start = i + 3; i += 3
                } else i++
            }
            if (start in 0 until d.size) res += intArrayOf(start, d.size)
            return res
        }

        fun annexbToAvcc(d: ByteArray): ByteArray {
            val o = ByteArrayOutputStream(d.size + 16)
            for ((s, e) in nals(d).map { it[0] to it[1] }) {
                if (e <= s) continue
                val type = d[s].toInt() and 0x1F
                if (type == 9) continue                              // drop access-unit delimiters
                val n = e - s
                o.write(n ushr 24); o.write(n ushr 16); o.write(n ushr 8); o.write(n)
                o.write(d, s, n)
            }
            return o.toByteArray()
        }

        /** AVCDecoderConfigurationRecord as an RTMP video message body, built from the encoder's SPS + PPS. */
        fun avcHeader(config: ByteArray?): ByteArray? {
            if (config == null) return null
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (r in nals(config)) {
                val type = config[r[0]].toInt() and 0x1F
                if (type == 7 && sps == null) sps = config.copyOfRange(r[0], r[1])
                if (type == 8 && pps == null) pps = config.copyOfRange(r[0], r[1])
            }
            if (sps == null || sps.size < 4 || pps == null) return null
            val o = ByteArrayOutputStream()
            o.write(0x17); o.write(0); o.write(0); o.write(0); o.write(0)
            o.write(1); o.write(sps[1].toInt()); o.write(sps[2].toInt()); o.write(sps[3].toInt())
            o.write(0xFF); o.write(0xE1)
            o.write(sps.size shr 8); o.write(sps.size); o.write(sps)
            o.write(1); o.write(pps.size shr 8); o.write(pps.size); o.write(pps)
            return o.toByteArray()
        }
    }
}

/** Fans one encoded stream out to several destinations at once (one encode, many outputs). */
class RtmpMulti(
    private val targets: List<RtmpTarget>,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateKbps: Int,
    private val hasAudio: Boolean,
    private val pickNet: () -> NetChoice? = { null },
    private val netUp: (Any) -> Boolean = { true },
) : Sink() {
    private val maxQ = maxOf(400_000L, bitrateKbps * 1000L / 8 * 2)   // ~2 seconds of video per destination before stale data is dropped
    private fun make(t: RtmpTarget) = RtmpPublisher(t, maxQ, width, height, fps, hasAudio, { onNeedKeyFrame?.invoke() }, { sent.addAndGet(it.toLong()) }, pickNet, netUp)
    private val pubs = java.util.concurrent.CopyOnWriteArrayList<RtmpPublisher>(targets.map { make(it) })
    @Volatile private var lastConfig: ByteArray? = null
    @Volatile private var started = false

    /** Adds a destination while already live: its own connection starts and joins at the next key frame. The others are not touched. */
    fun addTarget(t: RtmpTarget) {
        if (pubs.any { it.target.id == t.id }) return
        val p = make(t); p.primeConfig(lastConfig); pubs.add(p)
        if (started) { p.start(); onNeedKeyFrame?.invoke() }
    }
    /** Stops one destination without touching the rest. */
    fun removeTarget(id: String) { pubs.filter { it.target.id == id }.forEach { it.stop(); pubs.remove(it) } }
    fun hasTarget(id: String) = pubs.any { it.target.id == id }

    override fun start() { started = true; pubs.forEach { it.start() } }
    override fun stop() { started = false; pubs.forEach { it.stop() } }
    override fun offer(data: ByteArray) {}
    override fun pendingBytes(): Long = pubs.maxOfOrNull { it.pending() } ?: 0L

    fun video(data: ByteArray, ptsUs: Long, key: Boolean, config: ByteArray?) { if (config != null) lastConfig = config; for (p in pubs) p.video(data, ptsUs, key, config) }
    fun audio(aac: ByteArray, ptsUs: Long) { for (p in pubs) p.audio(aac, ptsUs) }

    fun statuses(): Map<String, String> = pubs.associate { it.target.id to it.state }
    override fun status(): String {
        val live = pubs.count { it.live }
        return if (pubs.isEmpty()) "No destinations"
        else if (live == pubs.size) "RTMP live → " + pubs.joinToString { it.target.name }
        else "RTMP $live/${pubs.size} live"
    }
}
