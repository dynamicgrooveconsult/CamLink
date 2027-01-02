package com.camlink

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** What the control channel needs from the app (keeps this file free of android.* imports). */
interface ControlHost {
    fun clockUs(): Long                 // same clock the encoders timestamp with
    fun hello(): JSONObject             // phone description (name, cams, res…)  – "t"/"pin" are added by Control
    fun telemetry(): JSONObject         // battery, torch, zoom…                   – "t"/"tally"/"clock_synced" are added by Control
    fun applySet(msg: JSONObject)       // hub "set" command (tally is handled by Control itself)
}

/**
 * Groove CamLink control channel (see PROTOCOL.md): newline-delimited JSON over TCP.
 *  - server on [SERVER_PORT]: the hub dials the phone
 *  - optional client: the phone dials hubHost:hubPort and retries every 2 s
 * One session per direction, a newer one replaces the older. Safe to start/stop once per stream.
 */
object Control {
    const val SERVER_PORT = 5001
    const val DEFAULT_HUB_PORT = 8765

    @Volatile var tally = "off"; private set
    @Volatile var clockSynced = false; private set
    @Volatile var offsetUs = 0L; private set
    @Volatile var epochUs = 0L; private set
    /** true while at least one authenticated hub session is open */
    val connected: Boolean get() = all.any { !it.closed && it.authed }

    @Volatile var running = false; private set
    @Volatile private var gen = 0
    @Volatile private var host: ControlHost? = null
    @Volatile private var pin = ""
    @Volatile private var hubHost = ""
    @Volatile private var hubPort = DEFAULT_HUB_PORT
    @Volatile private var clientStatus = "off"
    @Volatile private var serverStatus = "off"
    @Volatile private var server: ServerSocket? = null
    @Volatile private var serverSession: Session? = null
    @Volatile private var clientSession: Session? = null
    private val all = CopyOnWriteArrayList<Session>()

    private class Session(val sock: Socket, val kind: String, needAuth: Boolean) {
        private val out = sock.getOutputStream()
        @Volatile var authed = !needAuth
        @Volatile var closed = false
        val peer: String = sock.remoteSocketAddress?.toString()?.trimStart('/') ?: "?"
        fun send(o: JSONObject) {
            if (closed) return
            try {
                synchronized(out) {
                    out.write((o.toString() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (_: Exception) { close() }
        }
        fun close() {
            closed = true
            try { sock.close() } catch (_: Exception) {}
        }
    }

    fun start(h: ControlHost, hubHost: String, hubPort: Int, pin: String) {
        if (running) stop()
        host = h
        this.pin = pin
        this.hubHost = hubHost.trim()
        this.hubPort = if (hubPort in 1..65535) hubPort else DEFAULT_HUB_PORT
        clientStatus = if (this.hubHost.isEmpty()) "off" else "connecting…"
        serverStatus = "starting…"
        gen++
        running = true
        val g = gen
        Thread({ serverLoop(g) }, "ctl-server").start()
        if (this.hubHost.isNotEmpty()) Thread({ clientLoop(g) }, "ctl-client").start()
        Thread({ telemetryLoop(g) }, "ctl-tel").start()
    }

    fun stop() {
        running = false
        gen++
        try { server?.close() } catch (_: Exception) {}
        server = null
        all.forEach { it.close() }
        all.clear()
        serverSession = null; clientSession = null
        tally = "off"
        serverStatus = "off"; clientStatus = "off"
    }

    fun sendErr(msg: String) = broadcast(JSONObject().put("t", "err").put("msg", msg))

    /** One line for the UI. */
    fun statusText(): String {
        if (!running) return ""
        val sv = serverSession?.takeIf { !it.closed }
        val parts = ArrayList<String>()
        parts += if (sv != null) "Hub ${sv.peer} connected" else "Control :$SERVER_PORT ($serverStatus)"
        if (hubHost.isNotEmpty()) parts += "Hub $hubHost:$hubPort ${clientStatus}"
        if (clockSynced) parts += "clock synced"
        return parts.joinToString(" | ")
    }

    // ------------------------------------------------------------------ loops

    private fun alive(g: Int) = running && gen == g

    private fun serverLoop(g: Int) {
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(SERVER_PORT)) }
        } catch (e: Exception) { serverStatus = "port busy: ${e.message}"; return }
        server = ss
        serverStatus = "waiting for hub"
        while (alive(g)) {
            val c = try { ss.accept() } catch (_: Exception) { break }
            try { c.tcpNoDelay = true; c.keepAlive = true } catch (_: Exception) {}
            val s = Session(c, "server", pin.isNotEmpty())
            serverSession?.close()
            serverSession = s
            all += s
            Thread({ serve(s, g) }, "ctl-session").start()
        }
        try { ss.close() } catch (_: Exception) {}
    }

    private fun clientLoop(g: Int) {
        while (alive(g)) {
            try {
                clientStatus = "connecting…"
                val c = Socket()
                c.connect(InetSocketAddress(hubHost, hubPort), 3000)
                c.tcpNoDelay = true; c.keepAlive = true
                val s = Session(c, "client", false)
                clientSession?.close()
                clientSession = s
                all += s
                clientStatus = "connected"
                serve(s, g)
                clientStatus = "disconnected"
            } catch (e: Exception) {
                clientStatus = "retrying (${e.message ?: e.javaClass.simpleName})"
            }
            var waited = 0
            while (alive(g) && waited < 2000) { try { Thread.sleep(100) } catch (_: InterruptedException) {}; waited += 100 }
        }
    }

    private fun telemetryLoop(g: Int) {
        while (alive(g)) {
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            val h = host ?: continue
            try {
                val t = h.telemetry()
                t.put("t", "tel")
                t.put("tally", tally)
                t.put("clock_synced", clockSynced)
                broadcast(t)
            } catch (_: Exception) {}
        }
    }

    private fun broadcast(o: JSONObject) {
        for (s in all) if (!s.closed && s.authed) s.send(o)
    }

    // ------------------------------------------------------------------ session

    private fun serve(s: Session, g: Int) {
        val h = host ?: return
        try {
            s.send(helloMsg(h))
            val r = BufferedReader(InputStreamReader(s.sock.getInputStream(), Charsets.UTF_8))
            while (!s.closed && alive(g)) {
                val line = r.readLine() ?: break
                if (line.isBlank()) continue
                val m = try { JSONObject(line) } catch (_: Exception) { continue }
                handle(s, h, m)
            }
        } catch (_: Exception) {
        } finally {
            s.close()
            all.remove(s)
            if (serverSession === s) serverSession = null
            if (clientSession === s) clientSession = null
        }
    }

    private fun helloMsg(h: ControlHost): JSONObject {
        val o = h.hello()
        o.put("t", "hello")
        o.put("pin", pin)
        return o
    }

    private fun handle(s: Session, h: ControlHost, m: JSONObject) {
        val t = m.optString("t")
        if (t == "hello") {
            if (s.kind == "server") {
                if (pin.isNotEmpty() && m.optString("pin") != pin) {
                    s.send(JSONObject().put("t", "err").put("msg", "bad pin")); s.close(); return
                }
                s.authed = true
            }
            return
        }
        if (!s.authed) { s.send(JSONObject().put("t", "err").put("msg", "bad pin")); s.close(); return }
        when (t) {
            "ping" -> s.send(JSONObject().put("t", "pong").put("id", m.optLong("id")).put("phone_us", h.clockUs()))
            "clock" -> {
                if (m.has("offset_us") && m.has("epoch_us")) {
                    offsetUs = m.optLong("offset_us"); epochUs = m.optLong("epoch_us"); clockSynced = true
                }
            }
            "set" -> {
                if (m.has("tally")) {
                    val v = m.optString("tally")
                    if (v == "off" || v == "preview" || v == "program") tally = v
                }
                try { h.applySet(m) } catch (_: Exception) {}
            }
            "err" -> if (s.kind == "client") clientStatus = "hub: ${m.optString("msg")}"
        }
    }
}
