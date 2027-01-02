import Foundation
import Network

/// SRTLA (SRT Link Aggregation) sender – same wire protocol as Belabox. SRT "calls" 127.0.0.1:localPort,
/// each datagram is relayed over Wi-Fi *and* cellular (interfaces pinned via NWParameters.requiredInterfaceType).
final class SrtlaSender {
    private static let kKeepalive: UInt16 = 0x9000, kAck: UInt16 = 0x9100, kReg1: UInt16 = 0x9200,
        kReg2: UInt16 = 0x9201, kReg3: UInt16 = 0x9202, kRegErr: UInt16 = 0x9210, kRegNgp: UInt16 = 0x9211, kRegNak: UInt16 = 0x9212
    private static let idLen = 256, winInit = 20_000, winMin = 1_000, winMax = 60_000

    private final class Link {
        let name: String; let conn: NWConnection
        var connected = false, lastRx = Date(), lastKeepalive = Date.distantPast, lastReg = Date.distantPast
        var inFlight = 0, window = SrtlaSender.winInit, txBytes = 0, rateMark = 0, rateTime = Date(); var mbps = 0.0
        init(_ n: String, _ c: NWConnection) { name = n; conn = c }
        var score: Double { Double(window) / Double(inFlight + 1) }
    }

    private let host: String, port: Int, localPort: Int
    private var links: [Link] = []
    private let lock = NSLock()
    private var id = [UInt8](repeating: 0, count: SrtlaSender.idLen)
    private var groupReady = false, stopped = false
    private var reg1Link: Link?, reg1At = Date.distantPast
    private var seqLink = [Int8](repeating: -1, count: 1 << 16)
    private var localFD: Int32 = -1
    private var peer = sockaddr_in(); private var havePeer = false
    private let q = DispatchQueue(label: "groove.srtla")

    init(host: String, port: Int, localPort: Int) {
        self.host = host; self.port = port; self.localPort = localPort
        for i in 0..<id.count { id[i] = UInt8.random(in: 0...255) }
    }

    func start() {
        localFD = socket(AF_INET, SOCK_DGRAM, 0)
        var one: Int32 = 1; setsockopt(localFD, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(4))
        var tv = timeval(tv_sec: 0, tv_usec: 300_000); setsockopt(localFD, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        var a = sockaddr_in(); a.sin_family = sa_family_t(AF_INET); a.sin_port = in_port_t(localPort).bigEndian
        inet_pton(AF_INET, "127.0.0.1", &a.sin_addr)
        _ = withUnsafePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(localFD, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }

        addLink("Wi-Fi", .wifi); addLink("Mobile", .cellular)
        Thread.detachNewThread { [self] in localLoop() }
        Thread.detachNewThread { [self] in managerLoop() }
    }

    private func addLink(_ name: String, _ type: NWInterface.InterfaceType) {
        let p = NWParameters.udp; p.requiredInterfaceType = type; p.prohibitExpensivePaths = false
        let c = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: UInt16(port))!, using: p)
        let l = Link(name, c)
        lock.lock(); links.append(l); lock.unlock()
        c.stateUpdateHandler = { [weak self, weak l] st in
            guard let self = self, let l = l else { return }
            if case .failed = st { l.connected = false; c.restart() }
            if case .ready = st { l.lastRx = Date(); self.receive(l) }
        }
        c.start(queue: q)
    }

    private func raw(_ l: Link, _ d: Data) { l.txBytes += d.count; l.conn.send(content: d, completion: .idempotent) }
    private func ctl(_ l: Link, _ t: UInt16, withID: Bool) {
        var d = Data([UInt8(t >> 8), UInt8(t & 0xFF)])
        if withID { d.append(contentsOf: id) }
        raw(l, d)
    }

    private func receive(_ l: Link) {
        l.conn.receiveMessage { [weak self, weak l] data, _, _, err in
            guard let self = self, let l = l, !self.stopped else { return }
            if let d = data, d.count >= 2 { self.onPacket(l, [UInt8](d)) }
            if err == nil { self.receive(l) }
        }
    }

    private func onPacket(_ l: Link, _ b: [UInt8]) {
        lock.lock(); defer { lock.unlock() }
        l.lastRx = Date()
        let t = UInt16(b[0]) << 8 | UInt16(b[1])
        switch t {
        case SrtlaSender.kReg2:
            if b.count == 2 + SrtlaSender.idLen, reg1Link === l { id = Array(b[2...]); groupReady = true; reg1Link = nil }
        case SrtlaSender.kReg3: l.connected = true
        case SrtlaSender.kRegNgp, SrtlaSender.kRegErr: groupReady = false; l.connected = false; reg1Link = nil
        case SrtlaSender.kRegNak: l.connected = false
        case SrtlaSender.kKeepalive: break
        case SrtlaSender.kAck:
            var o = 4
            while o + 4 <= b.count {
                let seq = (Int(b[o] & 0x7F) << 24) | (Int(b[o + 1]) << 16) | (Int(b[o + 2]) << 8) | Int(b[o + 3])
                let li = Int(seqLink[seq & 0xFFFF])
                if li >= 0, li < links.count { let k = links[li]; if k.inFlight > 0 { k.inFlight -= 1 }; k.window = min(SrtlaSender.winMax, k.window + 30) }
                o += 4
            }
        default:
            if b.count >= 16, b[0] & 0x80 != 0 { onSrtControl(b) }
            sendLocal(b)
        }
    }

    /// SRT NAK (control type 3): penalise links that carried the lost packets.
    private func onSrtControl(_ b: [UInt8]) {
        guard (Int(b[0] & 0x7F) << 8 | Int(b[1])) == 3 else { return }
        var o = 16
        while o + 4 <= b.count {
            let w = (UInt32(b[o]) << 24) | (UInt32(b[o + 1]) << 16) | (UInt32(b[o + 2]) << 8) | UInt32(b[o + 3])
            let li = Int(seqLink[Int(w & 0x7FFFFFFF) & 0xFFFF])
            if li >= 0, li < links.count { links[li].window = max(SrtlaSender.winMin, links[li].window - 200) }
            o += (w & 0x8000_0000) != 0 ? 8 : 4
        }
    }

    private func sendLocal(_ b: [UInt8]) {
        guard havePeer, localFD >= 0 else { return }
        var p = peer
        _ = b.withUnsafeBytes { buf in withUnsafePointer(to: &p) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
            sendto(localFD, buf.baseAddress, b.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } } }
    }

    private func localLoop() {
        var buf = [UInt8](repeating: 0, count: 2048)
        while !stopped {
            var from = sockaddr_in(); var len = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &from) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                recvfrom(localFD, &buf, buf.count, 0, $0, &len) } }
            if n <= 0 { continue }
            lock.lock()
            peer = from; havePeer = true
            if groupReady, let best = links.filter({ $0.connected }).max(by: { $0.score < $1.score }) {
                if n >= 4, buf[0] & 0x80 == 0 {
                    let seq = (Int(buf[0] & 0x7F) << 24) | (Int(buf[1]) << 16) | (Int(buf[2]) << 8) | Int(buf[3])
                    seqLink[seq & 0xFFFF] = Int8(links.firstIndex { $0 === best } ?? 0)
                    best.inFlight += 1
                }
                raw(best, Data(buf[0..<n]))
            }
            lock.unlock()
        }
    }

    private func managerLoop() {
        while !stopped {
            let now = Date()
            lock.lock()
            for l in links {
                if l.connected && now.timeIntervalSince(l.lastRx) > 4 { l.connected = false }
                if !l.connected {
                    if now.timeIntervalSince(l.lastReg) > 1 {
                        l.lastReg = now
                        if groupReady { ctl(l, SrtlaSender.kReg2, withID: true) }
                        else if reg1Link == nil || now.timeIntervalSince(reg1At) > 2.5 { reg1Link = l; reg1At = now; ctl(l, SrtlaSender.kReg1, withID: true) }
                    }
                } else if now.timeIntervalSince(l.lastKeepalive) > 1 { l.lastKeepalive = now; ctl(l, SrtlaSender.kKeepalive, withID: false) }
                let dt = now.timeIntervalSince(l.rateTime)
                if dt >= 1 { l.mbps = Double(l.txBytes - l.rateMark) * 8 / dt / 1e6; l.rateMark = l.txBytes; l.rateTime = now; l.inFlight /= 2 }
            }
            lock.unlock()
            Thread.sleep(forTimeInterval: 0.1)
        }
    }

    var status: String {
        lock.lock(); defer { lock.unlock() }
        return links.map { "\($0.name):" + ($0.connected ? String(format: "%.1f Mbps", $0.mbps) : "connecting") }.joined(separator: "  ")
    }

    func stop() {
        stopped = true
        lock.lock(); links.forEach { $0.conn.cancel() }; lock.unlock()
        if localFD >= 0 { close(localFD); localFD = -1 }
    }
}
