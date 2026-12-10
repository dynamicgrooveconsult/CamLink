import Foundation
import AVFoundation
import CoreMedia
import Combine
import UIKit

/// camera -> VideoToolbox -> TS muxer -> (recorder + sink: TCP / SRT / SRTLA), microphone -> AAC,
/// plus the hub control channel (remote light/zoom/lens/record, tally, telemetry, clock sync).
final class StreamEngine: ObservableObject {
    static let shared = StreamEngine()
    let camera = CameraEngine()
    @Published var running = false
    @Published var starting = false
    @Published var status = "Stopped"
    @Published var error: String?
    @Published var recordingName: String?

    private var video: VideoEncoder?, audio: AudioEncoder?, muxer: TsMuxer?, sink: Sink?
    private var recorder: Recorder?
    private let recLock = NSLock()
    private var cfg = StreamConfig()
    private var startedAt = Date()
    private var abr: Timer?
    private var cams: [CamInfo] = []
    private var muted = false
    private var lensError: String?
    private var fpsMarkFrames = 0, fpsMarkTime = Date(), fpsValue = 0.0

    // what the control channel announces in `hello`
    private var helloName = "", helloMode = Mode.tcpServer, helloPort = 5000

    init() {
        UIDevice.current.isBatteryMonitoringEnabled = true
        let c = Control.shared
        c.onSet = { [weak self] msg in self?.applySet(msg) }
        c.telemetryProvider = { [weak self] in self?.telemetry() ?? [:] }
    }

    // MARK: control channel

    func setCameras(_ list: [CamInfo]) { cams = list; publishHello() }

    /// Start (or keep) the control channel. Safe to call repeatedly; restarts only when the hub target changes.
    func ensureControl(hubHost: String, hubPort: Int, pin: String, name: String, mode: Mode, videoPort: Int) {
        helloName = name; helloMode = mode; helloPort = videoPort
        publishHello()
        Control.shared.configure(hubHost: hubHost, hubPort: hubPort, pin: pin)
    }

    private func modeString(_ m: Mode) -> String {
        switch m { case .tcpServer: return "tcp"; case .srtListener: return "srt-listener"; case .srtCaller: return "srt-caller"; case .srtBonded: return "bonded" }
    }

    private func publishHello() {
        Control.shared.setHello([
            "name": helloName.isEmpty ? "iPhone" : helloName, "platform": "ios", "app": "0.2.0",
            "video_port": helloPort, "mode": modeString(helloMode),
            "cams": cams.map { ["id": $0.id, "label": $0.label] },
            "res": "\(cfg.width)x\(cfg.height)", "fps": cfg.fps, "streaming": running,
        ])
    }

    private func thermalName() -> String {
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: return "nominal"; case .fair: return "fair"; case .serious: return "serious"; default: return "critical"
        }
    }

    func telemetry() -> [String: Any] {
        var t: [String: Any] = [:]
        let lvl = UIDevice.current.batteryLevel
        t["battery"] = lvl >= 0 ? Int((lvl * 100).rounded()) : NSNull()
        let bs = UIDevice.current.batteryState
        t["charging"] = (bs == .charging || bs == .full)
        t["temp_c"] = NSNull()                                   // iOS does not expose battery temperature
        t["thermal"] = thermalName()
        t["torch"] = camera.torchOn
        t["zoom"] = Double(camera.zoomFactor)
        t["ev"] = Double(camera.evNorm)
        t["lock"] = camera.locked
        t["mute"] = muted
        recLock.lock(); let rec = recorder; recLock.unlock()
        t["rec"] = rec != nil
        t["rec_mb"] = rec != nil ? Double(rec!.bytes) / 1_048_576.0 : 0.0
        t["lens"] = camera.currentCameraID
        t["bitrate_kbps"] = (video?.currentBitrate ?? 0) / 1000
        t["fps"] = fpsValue
        t["streaming"] = running
        if let e = lensError { t["lens_error"] = e }
        return t
    }

    /// Hub `set` command (already on the main queue).
    func applySet(_ m: [String: Any]) {
        if let v = m["mute"] as? Bool { setMuted(v) }
        if let v = m["record"] as? Bool { setRecord(v) }
        if let v = m["torch"] as? Bool { camera.setTorch(v) }
        if let v = (m["zoom"] as? NSNumber)?.doubleValue { camera.setZoom(CGFloat(v)) }
        if let v = (m["ev"] as? NSNumber)?.floatValue { camera.setExposureNorm(v) }
        if let v = m["lock"] as? Bool { camera.setLock(v) }
        if let id = m["lens"] as? String { switchLens(id) }
    }

    private func switchLens(_ id: String) {
        guard !id.isEmpty, id != camera.currentCameraID else { return }
        guard let info = cams.first(where: { $0.id == id }), info.sizes.contains(where: { $0.0 == cfg.width && $0.1 == cfg.height }) else {
            lensError = "Lens does not support \(cfg.width)x\(cfg.height)"; Control.shared.sendErr(lensError!); return
        }
        do { try camera.switchTo(id); lensError = nil }
        catch { lensError = error.localizedDescription; Control.shared.sendErr(lensError!) }
    }

    // MARK: recording

    func setRecord(_ on: Bool) {
        recLock.lock(); defer { recLock.unlock() }
        if on, recorder == nil, running {
            recorder = Recorder.open(name: cfg.name.isEmpty ? cfg.streamID : cfg.name)
            video?.requestKeyFrame()
            DispatchQueue.main.async { self.recordingName = self.recorder?.url.lastPathComponent }
        } else if !on {
            recorder?.close(); recorder = nil
            DispatchQueue.main.async { self.recordingName = nil }
        }
    }

    func setMuted(_ m: Bool) { muted = m; audio?.muted = m }

    // MARK: network info

    func localAddresses() -> [String] {
        var out: [String] = []; var ifa: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifa) == 0, let first = ifa else { return out }
        defer { freeifaddrs(ifa) }
        for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
            guard let a = p.pointee.ifa_addr, a.pointee.sa_family == UInt8(AF_INET) else { continue }
            let name = String(cString: p.pointee.ifa_name)
            if name == "lo0" { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            getnameinfo(a, socklen_t(a.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST)
            out.append("\(String(cString: host))  (\(name))")
        }
        return out
    }

    // MARK: start / stop

    /// Waits (off the main thread) for the hub's clock message so every camera shares one timestamp origin, then starts.
    func start(_ c: StreamConfig) {
        guard !running, !starting else { return }
        starting = true; error = nil
        cfg = c
        let hub = !c.hubHost.isEmpty || c.mode == .srtCaller || c.mode == .srtBonded
        DispatchQueue.global(qos: .userInitiated).async {
            var waited = 0
            while hub, Control.shared.hubConnected(), Control.shared.ptsOriginSec() == nil, waited < 3000 {
                Thread.sleep(forTimeInterval: 0.1); waited += 100
            }
            let origin = Control.shared.ptsOriginSec() ?? Clock.nowSec()
            DispatchQueue.main.async { self.begin(c, startSec: origin) }
        }
    }

    private func begin(_ c: StreamConfig, startSec t0: Double) {
        defer { starting = false }
        do {
            let maxQueue = max(4_000_000, c.bitrateKbps * 1000 / 8 * 2)
            let s: Sink
            switch c.mode {
            case .tcpServer: s = TcpServerSink(port: c.port, maxQueue: maxQueue)
            case .srtListener: s = SrtSink(listener: true, host: "0.0.0.0", port: c.port, latencyMs: c.srtLatencyMs, passphrase: c.passphrase, streamID: c.streamID, maxQueue: maxQueue)
            case .srtCaller: s = SrtSink(listener: false, host: c.host, port: c.port, latencyMs: c.srtLatencyMs, passphrase: c.passphrase, streamID: c.streamID, maxQueue: maxQueue)
            case .srtBonded: s = BondedSink(host: c.host, port: c.port, latencyMs: c.srtLatencyMs, passphrase: c.passphrase, streamID: c.streamID, maxQueue: maxQueue)
            }
            sink = s

            var channels = 2
            if c.audio {
                let a = AudioEncoder(kbps: c.audioKbps, startSec: t0) { [weak self] data, pts in self?.muxer?.writeAudio(data, ptsUs: max(0, pts)) }
                a.muted = muted
                try a.start(); audio = a; channels = a.channels
            }
            let mux = TsMuxer(hevc: c.hevc, hasAudio: c.audio, sampleRate: 48000, channels: channels) { [weak self] d in
                guard let self = self else { return }
                self.recLock.lock(); let r = self.recorder; self.recLock.unlock()
                r?.write(d)
                s.offer(d)
            }
            muxer = mux

            try camera.configure(cameraID: c.cameraID, width: c.width, height: c.height, fps: c.fps)
            let v = VideoEncoder(cfg: c, startSec: t0) { data, pts, key, config in mux.writeVideo(data, ptsUs: pts, key: key, config: config) }
            try v.start(); video = v
            s.onNeedKeyFrame = { [weak v] in v?.requestKeyFrame() }
            s.start()
            camera.onVideo = { [weak v] pb, pts in v?.encode(pb, pts: pts) }
            camera.startRunning()

            UIApplication.shared.isIdleTimerDisabled = true
            startedAt = Date(); running = true
            fpsMarkFrames = 0; fpsMarkTime = Date(); fpsValue = 0
            publishHello()
            if c.record { setRecord(true) }
            startTimer(v)
            tick()
        } catch {
            self.error = error.localizedDescription
            stop()
        }
    }

    /// 1 Hz: fps measurement, adaptive bitrate (network backlog + thermal cap).
    private func startTimer(_ v: VideoEncoder) {
        let target = cfg.bitrateKbps * 1000, minBps = target / 5
        var healthy = 0
        abr = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self, weak v] _ in
            guard let self = self, let v = v, let s = self.sink else { return }
            let now = Date(); let dt = now.timeIntervalSince(self.fpsMarkTime)
            if dt > 0 { self.fpsValue = Double(v.framesOut - self.fpsMarkFrames) / dt }
            self.fpsMarkFrames = v.framesOut; self.fpsMarkTime = now
            guard self.cfg.adaptive else { return }
            let hot = ProcessInfo.processInfo.thermalState.rawValue >= ProcessInfo.ThermalState.serious.rawValue
            let ceiling = hot ? Int(Double(target) * 0.6) : target
            let pendMs = s.pendingBytes * 8000 / max(v.currentBitrate, 1)
            if pendMs > 400 || v.currentBitrate > ceiling {
                healthy = 0; v.setBitrate(max(minBps, min(ceiling, Int(Double(v.currentBitrate) * 0.75)))); v.requestKeyFrame()
            } else if pendMs < 60 {
                healthy += 1
                if healthy >= 5 && v.currentBitrate < ceiling { v.setBitrate(min(ceiling, Int(Double(v.currentBitrate) * 1.1))); healthy = 0 }
            } else { healthy = 0 }
        }
    }

    private func tick() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self = self else { return }
            if let e = self.error { self.status = "⚠ \(e)" }
            else if self.running {
                let sec = Int(Date().timeIntervalSince(self.startedAt))
                var t = String(format: "● LIVE %d:%02d   %dx%d@%d %@ %d kbps\n", sec / 60, sec % 60, self.cfg.width, self.cfg.height, self.cfg.fps,
                               self.cfg.hevc ? "HEVC" : "H.264", (self.video?.currentBitrate ?? 0) / 1000) + (self.sink?.status ?? "")
                if let r = self.recordingName { t += "\n● REC \(r)" }
                if let e = self.lensError { t += "\n⚠ \(e)" }
                self.status = t
                self.tick()
            } else { self.status = "Stopped" }
        }
    }

    func stop() {
        running = false; starting = false
        abr?.invalidate(); abr = nil
        camera.onVideo = nil
        recLock.lock(); recorder?.close(); recorder = nil; recLock.unlock()
        recordingName = nil
        video?.stop(); audio?.stop(); sink?.stop()
        video = nil; audio = nil; sink = nil; muxer = nil
        UIApplication.shared.isIdleTimerDisabled = false
        publishHello()
    }
}
