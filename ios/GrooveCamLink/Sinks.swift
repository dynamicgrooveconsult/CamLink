import Foundation
import Network
import libsrt

/// Bounded send queue: on overflow it drops everything queued (stale video is useless) and reports it.
final class SendQueue {
    private var q: [Data] = []; private var bytes = 0
    private let cond = NSCondition(); private let maxBytes: Int
    init(maxBytes: Int) { self.maxBytes = maxBytes }
    @discardableResult func offer(_ d: Data) -> Bool {
        cond.lock(); defer { cond.unlock() }
        var ok = true
        if bytes + d.count > maxBytes { q.removeAll(); bytes = 0; ok = false }
        q.append(d); bytes += d.count; cond.signal(); return ok
    }
    func poll(timeout: TimeInterval) -> Data? {
        cond.lock(); defer { cond.unlock() }
        if q.isEmpty { _ = cond.wait(until: Date().addingTimeInterval(timeout)) }
        if q.isEmpty { return nil }
        let d = q.removeFirst(); bytes -= d.count; return d
    }
    func clear() { cond.lock(); q.removeAll(); bytes = 0; cond.unlock() }
    var pending: Int { cond.lock(); defer { cond.unlock() }; return bytes }
}

class Sink {
    var onNeedKeyFrame: (() -> Void)?
    func start() {}
    func stop() {}
    func offer(_ d: Data) {}
    var pendingBytes: Int { 0 }
    var status: String { "" }
}

/// Phone listens on a TCP port; PC connects over Wi-Fi or USB (usbmuxd tunnel).
final class TcpServerSink: Sink {
    private let port: UInt16, maxQueue: Int
    private var listener: NWListener?
    private var clients: [Client] = []
    private let lock = NSLock()
    private let q = DispatchQueue(label: "groove.tcp")

    private final class Client {
        let conn: NWConnection; let queue: SendQueue; var alive = true; let peer: String
        init(_ c: NWConnection, _ max: Int) { conn = c; queue = SendQueue(maxBytes: max); peer = "\(c.endpoint)" }
    }
    init(port: Int, maxQueue: Int) { self.port = UInt16(port); self.maxQueue = maxQueue }

    override func start() {
        let params = NWParameters.tcp
        (params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options)?.noDelay = true
        do { listener = try NWListener(using: params, on: NWEndpoint.Port(rawValue: port)!) } catch { return }
        listener?.newConnectionHandler = { [weak self] c in self?.accept(c) }
        listener?.start(queue: q)
    }
    private func accept(_ c: NWConnection) {
        let cl = Client(c, maxQueue)
        lock.lock(); clients.append(cl); lock.unlock()
        c.stateUpdateHandler = { [weak self, weak cl] st in
            if case .failed = st { cl?.alive = false; self?.remove(cl) }
            if case .cancelled = st { cl?.alive = false; self?.remove(cl) }
        }
        c.start(queue: q)
        onNeedKeyFrame?()
        Thread.detachNewThread { [weak self] in
            while cl.alive {
                guard let d = cl.queue.poll(timeout: 0.2) else { continue }
                let sem = DispatchSemaphore(value: 0)
                c.send(content: d, completion: .contentProcessed { err in if err != nil { cl.alive = false }; sem.signal() })
                _ = sem.wait(timeout: .now() + 2)
            }
            c.cancel(); self?.remove(cl)
        }
    }
    private func remove(_ c: Client?) { guard let c = c else { return }; lock.lock(); clients.removeAll { $0 === c }; lock.unlock() }
    override func offer(_ d: Data) {
        lock.lock(); let cs = clients; lock.unlock()
        for c in cs where !c.queue.offer(d) { onNeedKeyFrame?() }
    }
    override var pendingBytes: Int { lock.lock(); defer { lock.unlock() }; return clients.map { $0.queue.pending }.max() ?? 0 }
    override var status: String {
        lock.lock(); defer { lock.unlock() }
        return clients.isEmpty ? "TCP :\(port) waiting for PC…" : "TCP :\(port) → \(clients.map { $0.peer }.joined(separator: ", "))"
    }
    override func stop() {
        listener?.cancel(); lock.lock(); clients.forEach { $0.alive = false; $0.conn.cancel() }; clients.removeAll(); lock.unlock()
    }
}

/// SRT caller or listener using libsrt directly (live mode, 1316-byte payload).
final class SrtSink: Sink {
    private let listener: Bool, host: String, port: Int, latency: Int, pass: String, streamID: String
    private let q: SendQueue
    private var stopped = false, connected = false
    private var info = "starting…"
    private var activeSock: SRTSOCKET = SRT_INVALID_SOCK, serverSock: SRTSOCKET = SRT_INVALID_SOCK
    private let label: String
    private static var started = false

    init(listener: Bool, host: String, port: Int, latencyMs: Int, passphrase: String, streamID: String, maxQueue: Int, label: String = "SRT") {
        self.listener = listener; self.host = host; self.port = port; self.latency = latencyMs
        self.pass = passphrase; self.streamID = streamID; self.q = SendQueue(maxBytes: maxQueue); self.label = label
    }

    private func setInt(_ s: SRTSOCKET, _ opt: SRT_SOCKOPT, _ v: Int32) { var x = v; srt_setsockflag(s, opt, &x, Int32(MemoryLayout<Int32>.size)) }
    private func setStr(_ s: SRTSOCKET, _ opt: SRT_SOCKOPT, _ v: String) { v.withCString { _ = srt_setsockflag(s, opt, $0, Int32(v.utf8.count)) } }
    private func configure(_ s: SRTSOCKET) {
        setInt(s, SRTO_TRANSTYPE, Int32(SRTT_LIVE.rawValue))
        setInt(s, SRTO_PAYLOADSIZE, 1316)
        setInt(s, SRTO_LATENCY, Int32(latency))
        setInt(s, SRTO_CONNTIMEO, 4000)
        if pass.count >= 10 { setStr(s, SRTO_PASSPHRASE, pass) }
        if !streamID.isEmpty { setStr(s, SRTO_STREAMID, streamID) }
    }

    override func start() {
        if !SrtSink.started { srt_startup(); SrtSink.started = true }
        Thread.detachNewThread { [self] in listener ? runListener() : runCaller() }
    }

    private func sockaddr(_ host: String, _ port: Int) -> sockaddr_in? {
        var a = sockaddr_in(); a.sin_family = sa_family_t(AF_INET); a.sin_port = in_port_t(port).bigEndian
        if host == "0.0.0.0" { a.sin_addr.s_addr = 0; return a }
        if inet_pton(AF_INET, host, &a.sin_addr) == 1 { return a }
        var hints = addrinfo(); hints.ai_family = AF_INET; hints.ai_socktype = SOCK_DGRAM
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, nil, &hints, &res) == 0, let r = res else { return nil }
        defer { freeaddrinfo(res) }
        r.pointee.ai_addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { a.sin_addr = $0.pointee.sin_addr }
        return a
    }

    private func pump(_ s: SRTSOCKET) {
        connected = true; activeSock = s; q.clear(); onNeedKeyFrame?()
        while !stopped {
            guard let d = q.poll(timeout: 0.2) else { continue }
            let r = d.withUnsafeBytes { p -> Int32 in
                srt_sendmsg(s, p.baseAddress!.assumingMemoryBound(to: CChar.self), Int32(d.count), -1, 0) }
            if r == SRT_ERROR { break }
        }
        connected = false; activeSock = SRT_INVALID_SOCK; srt_close(s)
    }

    private func runCaller() {
        while !stopped {
            let s = srt_create_socket(); configure(s)
            info = "connecting to \(host):\(port)…"
            guard var a = sockaddr(host, port) else { info = "cannot resolve \(host)"; srt_close(s); Thread.sleep(forTimeInterval: 1); continue }
            let r = withUnsafePointer(to: &a) { $0.withMemoryRebound(to: Foundation.sockaddr.self, capacity: 1) { srt_connect(s, $0, Int32(MemoryLayout<sockaddr_in>.size)) } }
            if r == SRT_ERROR {
                info = "retrying (\(host):\(port)): \(String(cString: srt_getlasterror_str()))"
                srt_close(s); Thread.sleep(forTimeInterval: 1); continue
            }
            info = "connected → \(host):\(port)"; pump(s)
        }
    }

    private func runListener() {
        while !stopped {
            let srv = srt_create_socket(); configure(srv)
            guard var a = sockaddr("0.0.0.0", port) else { return }
            let b = withUnsafePointer(to: &a) { $0.withMemoryRebound(to: Foundation.sockaddr.self, capacity: 1) { srt_bind(srv, $0, Int32(MemoryLayout<sockaddr_in>.size)) } }
            if b == SRT_ERROR || srt_listen(srv, 1) == SRT_ERROR {
                info = "listener error: \(String(cString: srt_getlasterror_str()))"; srt_close(srv); Thread.sleep(forTimeInterval: 1); continue
            }
            serverSock = srv; info = "listening on :\(port)"
            while !stopped {
                let c = srt_accept(srv, nil, nil)
                if c == SRT_INVALID_SOCK { break }
                info = "client connected"; pump(c); info = "listening on :\(port)"
            }
            srt_close(srv)
        }
    }

    override func offer(_ d: Data) { if connected, !q.offer(d) { onNeedKeyFrame?() } }
    override var pendingBytes: Int { q.pending }
    override var status: String { "\(label): \(info)" }
    override func stop() {
        stopped = true
        if activeSock != SRT_INVALID_SOCK { srt_close(activeSock) }
        if serverSock != SRT_INVALID_SOCK { srt_close(serverSock) }
    }
}

/// Bonded mode: SRT caller pointed at a local UDP port; SrtlaSender spreads packets over Wi-Fi + cellular.
final class BondedSink: Sink {
    private let localPort = 45678
    private let bond: SrtlaSender, srt: SrtSink, host: String, port: Int
    init(host: String, port: Int, latencyMs: Int, passphrase: String, streamID: String, maxQueue: Int) {
        self.host = host; self.port = port
        bond = SrtlaSender(host: host, port: port, localPort: localPort)
        srt = SrtSink(listener: false, host: "127.0.0.1", port: localPort, latencyMs: latencyMs, passphrase: passphrase, streamID: streamID, maxQueue: maxQueue)
    }
    override func start() { srt.onNeedKeyFrame = { [weak self] in self?.onNeedKeyFrame?() }; bond.start(); srt.start() }
    override func offer(_ d: Data) { srt.offer(d) }
    override var pendingBytes: Int { srt.pendingBytes }
    override var status: String { "Bonded → \(host):\(port) | \(bond.status) | \(srt.status)" }
    override func stop() { srt.stop(); bond.stop() }
}
