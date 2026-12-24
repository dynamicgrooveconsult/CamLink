import Foundation
import Network

/// Groove CamLink control channel (see PROTOCOL.md): newline-delimited JSON over TCP.
/// * Always listens on TCP 5001 while streaming (the hub dials the phone).
/// * Optionally dials hubHost:hubPort (retry every 2 s) while streaming.
/// All socket work happens on `q`; @Published values are only mutated on the main queue.
final class Control: ObservableObject {
    static let shared = Control()
    static let serverPort: UInt16 = 5001
    private static let clockValiditySec: TimeInterval = 30 * 60

    @Published var tally = "off"                 // off | preview | program
    @Published var clockSynced = false
    @Published var hubStatus = "Control: idle"

    // Configuration – set before start()
    var pin = ""
    var hubHost = ""
    var hubPort = 8765

    /// Called on the main queue with every `set` message.
    var onSet: (([String: Any]) -> Void)?
    /// Called on the main queue once a second; result is sent as `tel`.
    var telemetryProvider: (() -> [String: Any])?

    private final class Session {
        let conn: NWConnection
        let dialled: Bool
        var authed: Bool
        var ready = false
        var ended = false
        var helloSent = false
        var buffer = Data()
        init(conn: NWConnection, dialled: Bool, authed: Bool) { self.conn = conn; self.dialled = dialled; self.authed = authed }
    }

    private let q = DispatchQueue(label: "groove.control")
    private var running = false
    private var generation = 0
    private var listener: NWListener?
    private var serverSession: Session?
    private var clientSession: Session?
    private var cachedHello: [String: Any] = [:]
    private var telemetryTimer: Timer?        // main queue only

    // Clock sync (written on q, read from main) – guarded by clockLock
    private let clockLock = NSLock()
    private var offsetUs: Int64 = 0
    private var epochUs: Int64 = 0
    private var clockAt: Date?

    // MARK: Public API

    func setHello(_ d: [String: Any]) { q.async { self.cachedHello = d } }

    /// true while at least one authenticated hub session is open. Never call from `q` itself.
    func hubConnected() -> Bool {
        q.sync { [serverSession, clientSession].contains { $0?.ready == true && $0?.authed == true && $0?.ended == false } }
    }

    var isRunning: Bool { q.sync { running } }

    /// Restart only when the destination changed; keeps live sessions otherwise.
    func configure(hubHost: String, hubPort: Int, pin: String) {
        let changed = q.sync { self.hubHost != hubHost || self.hubPort != hubPort || self.pin != pin || !self.running }
        if !changed { return }
        stop()
        q.async {
            self.hubHost = hubHost; self.hubPort = hubPort; self.pin = pin
            self.running = false        // make start() accept the restart even if stop() raced
        }
        start()
    }

    /// Timestamp origin in phone-clock seconds, or nil if no (recent) `clock` message was received.
    func ptsOriginSec() -> Double? {
        clockLock.lock(); defer { clockLock.unlock() }
        guard let at = clockAt, Date().timeIntervalSince(at) < Control.clockValiditySec else { return nil }
        let origin = Double(epochUs - offsetUs) / 1_000_000.0
        return origin <= Clock.nowSec() ? origin : nil
    }

    func start() {
        q.async {
            guard !self.running else { return }
            self.running = true
            self.generation += 1
            let gen = self.generation
            self.startListener(gen: gen)
            if !self.hubHost.isEmpty { self.dial(gen: gen) }
        }
        DispatchQueue.main.async {
            self.telemetryTimer?.invalidate()
            self.setStatus("Control: listening on :\(Control.serverPort)" + (self.hubHost.isEmpty ? "" : ", dialling \(self.hubHost)"))
            self.telemetryTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
                guard let self = self, let provider = self.telemetryProvider else { return }
                let d = provider()
                self.q.async { self.sendAll(d) }
            }
        }
    }

    func stop() {
        q.async {
            self.running = false
            self.generation += 1
            self.listener?.cancel(); self.listener = nil
            if let s = self.serverSession { self.retire(s) }
            if let s = self.clientSession { self.retire(s) }
            self.serverSession = nil; self.clientSession = nil
        }
        DispatchQueue.main.async {
            self.telemetryTimer?.invalidate(); self.telemetryTimer = nil
            self.tally = "off"
            self.setStatus("Control: idle")
        }
    }

    /// Report a problem to the hub (e.g. unsupported lens).
    func sendErr(_ msg: String) { q.async { self.sendAll(["t": "err", "msg": msg]) } }

    // MARK: Listener (hub dials phone)

    private func startListener(gen: Int) {
        guard running, gen == generation else { return }
        guard let port = NWEndpoint.Port(rawValue: Control.serverPort) else { return }
        do {
            let l = try NWListener(using: .tcp, on: port)
            l.newConnectionHandler = { [weak self] c in
                self?.q.async { self?.accept(c, gen: gen) }
            }
            l.stateUpdateHandler = { [weak self, weak l] st in
                guard let self = self else { return }
                if case .failed = st {
                    l?.cancel()
                    self.q.asyncAfter(deadline: .now() + 2) { self.startListener(gen: gen) }
                }
            }
            l.start(queue: q)
            listener?.cancel()
            listener = l
        } catch {
            q.asyncAfter(deadline: .now() + 2) { [weak self] in self?.startListener(gen: gen) }
        }
    }

    private func accept(_ c: NWConnection, gen: Int) {
        guard running, gen == generation else { c.cancel(); return }
        if let old = serverSession { retire(old) }            // newer session replaces older
        let s = Session(conn: c, dialled: false, authed: pin.isEmpty)
        serverSession = s
        attach(s, gen: gen)
        c.start(queue: q)
    }

    // MARK: Client (phone dials hub)

    private func dial(gen: Int) {
        guard running, gen == generation, !hubHost.isEmpty else { return }
        guard let port = NWEndpoint.Port(rawValue: UInt16(clamping: hubPort)), port.rawValue != 0 else { return }
        if let old = clientSession { retire(old) }
        let c = NWConnection(host: NWEndpoint.Host(hubHost), port: port, using: .tcp)
        let s = Session(conn: c, dialled: true, authed: true)   // we chose the hub, so it is trusted
        clientSession = s
        attach(s, gen: gen)
        setStatusAsync("Hub: connecting to \(hubHost):\(hubPort)…")
        c.start(queue: q)
    }

    // MARK: Session plumbing

    private func attach(_ s: Session, gen: Int) {
        s.conn.stateUpdateHandler = { [weak self, weak s] st in
            guard let self = self, let s = s, !s.ended else { return }
            switch st {
            case .ready:
                s.ready = true
                if s.dialled {
                    self.setStatusAsync("Hub: connected (\(self.hubHost))")
                    self.sendHello(s)
                } else {
                    self.setStatusAsync("Hub: connected (incoming)")
                    if s.authed { self.sendHello(s) }
                }
                self.receive(s)
            case .waiting:
                // Unreachable for now – give up after 5 s so the 2 s retry loop can run.
                self.q.asyncAfter(deadline: .now() + 5) { [weak s] in
                    if let s = s, !s.ready, !s.ended { s.conn.cancel() }
                }
            case .failed, .cancelled:
                self.ended(s, gen: gen)
            default:
                break
            }
        }
    }

    private func retire(_ s: Session) {
        s.ended = true
        s.conn.stateUpdateHandler = nil
        s.conn.cancel()
    }

    private func ended(_ s: Session, gen: Int) {
        guard !s.ended else { return }
        retire(s)
        let wasClient = (clientSession === s)
        if serverSession === s { serverSession = nil }
        if clientSession === s { clientSession = nil }
        if wasClient {
            setStatusAsync("Hub: disconnected" + (running ? " – retrying" : ""))
            if running && gen == generation {
                q.asyncAfter(deadline: .now() + 2) { [weak self] in self?.dial(gen: gen) }
            }
        } else if running {
            setStatusAsync("Control: listening on :\(Control.serverPort)")
        }
    }

    private func receive(_ s: Session) {
        s.conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self, weak s] data, _, isComplete, error in
            guard let self = self, let s = s, !s.ended else { return }
            if let d = data, !d.isEmpty {
                s.buffer.append(d)
                if s.buffer.count > (1 << 20) { self.ended(s, gen: self.generation); return }
                self.drain(s)
            }
            if error != nil || isComplete { self.ended(s, gen: self.generation); return }
            if !s.ended { self.receive(s) }
        }
    }

    private func drain(_ s: Session) {
        while let nl = s.buffer.firstIndex(of: 10) {
            let line = s.buffer.subdata(in: s.buffer.startIndex..<nl)
            s.buffer.removeSubrange(s.buffer.startIndex...nl)
            if !line.isEmpty { handle(line, s) }
            if s.ended { return }
        }
    }

    // MARK: Messages

    private func handle(_ line: Data, _ s: Session) {
        guard let obj = (try? JSONSerialization.jsonObject(with: line)) as? [String: Any],
              let t = obj["t"] as? String else { return }

        if t == "hello" {
            let p = obj["pin"] as? String ?? ""
            if !pin.isEmpty && p != pin {
                send(["t": "err", "msg": "bad pin"], to: s, thenClose: true)
                return
            }
            s.authed = true
            if !s.helloSent { sendHello(s) }
            return
        }
        guard s.authed else {
            send(["t": "err", "msg": "bad pin"], to: s, thenClose: true)
            return
        }

        switch t {
        case "set":
            if let tl = obj["tally"] as? String, ["off", "preview", "program"].contains(tl) {
                DispatchQueue.main.async { self.tally = tl }
            }
            DispatchQueue.main.async { self.onSet?(obj) }
        case "ping":
            let id = (obj["id"] as? NSNumber)?.intValue ?? 0
            let us = Int64(Clock.nowSec() * 1_000_000)
            send(["t": "pong", "id": id, "phone_us": NSNumber(value: us)], to: s)
        case "clock":
            guard let off = (obj["offset_us"] as? NSNumber)?.int64Value,
                  let epoch = (obj["epoch_us"] as? NSNumber)?.int64Value else { return }
            clockLock.lock()
            offsetUs = off; epochUs = epoch; clockAt = Date()
            clockLock.unlock()
            DispatchQueue.main.async { self.clockSynced = true }
        default:
            break
        }
    }

    private func sendHello(_ s: Session) {
        s.helloSent = true
        var h = cachedHello
        h["t"] = "hello"
        h["pin"] = pin
        send(h, to: s)
    }

    private func sendAll(_ obj: [String: Any]) {
        for s in [serverSession, clientSession] {
            if let s = s, s.ready, s.authed, !s.ended { send(obj, to: s) }
        }
    }

    private func send(_ obj: [String: Any], to s: Session, thenClose: Bool = false) {
        guard JSONSerialization.isValidJSONObject(obj),
              var d = try? JSONSerialization.data(withJSONObject: obj) else { return }
        d.append(10)
        s.conn.send(content: d, completion: .contentProcessed { [weak self, weak s] _ in
            if thenClose, let s = s, let self = self { self.ended(s, gen: self.generation) }
        })
    }

    // MARK: Status helpers

    private func setStatus(_ t: String) { hubStatus = t }                       // main queue only
    private func setStatusAsync(_ t: String) { DispatchQueue.main.async { self.hubStatus = t } }
}
