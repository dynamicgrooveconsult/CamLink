import SwiftUI
import AVFoundation

struct PreviewView: UIViewRepresentable {
    let session: AVCaptureSession
    func makeUIView(context: Context) -> PreviewUIView { let v = PreviewUIView(); v.previewLayer.session = session; v.previewLayer.videoGravity = .resizeAspect; return v }
    func updateUIView(_ v: PreviewUIView, context: Context) {}
}
final class PreviewUIView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
}

struct ContentView: View {
    @ObservedObject private var engine = StreamEngine.shared
    @ObservedObject private var control = Control.shared
    @State private var cams: [CamInfo] = []
    @State private var scanning = false
    @State private var pairMessage = ""
    @AppStorage("mode") private var modeRaw = 0
    @AppStorage("camIndex") private var camIndex = 0
    @AppStorage("resIndex") private var resIndex = 2
    @AppStorage("fps") private var fps = 30
    @AppStorage("hevc") private var hevc = true
    @AppStorage("host") private var host = ""
    @AppStorage("port") private var port = "5000"
    @AppStorage("latency") private var latency = ""
    @AppStorage("bitrate") private var bitrate = ""
    @AppStorage("pass") private var pass = ""
    @AppStorage("sid") private var sid = ""
    @AppStorage("hubHost") private var hubHost = ""
    @AppStorage("hubPin") private var hubPin = ""
    @AppStorage("ctl") private var ctlPort = 8765
    @AppStorage("record") private var record = false
    @AppStorage("audio") private var audio = true
    @AppStorage("adaptive") private var adaptive = true
    @State private var zoom = 0.0
    @State private var ev = 0.5
    @State private var torch = false
    @State private var lock = false
    @State private var mute = false

    private var mode: Mode { Mode(rawValue: modeRaw) ?? .tcpServer }
    private var cam: CamInfo? { cams.indices.contains(camIndex) ? cams[camIndex] : nil }
    private var sizes: [(Int, Int)] { cam?.sizes ?? [] }
    private var tallyColor: Color? { control.tally == "program" ? .red : control.tally == "preview" ? .green : nil }

    var body: some View {
        ZStack {
            (tallyColor ?? Color.black.opacity(0)).opacity(0.35).ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    Text("Groove CamLink").font(.title2.bold())
                    if control.tally != "off" {
                        Text(control.tally == "program" ? "● ON AIR" : "NEXT (preview)").font(.title3.bold())
                            .frame(maxWidth: .infinity).padding(6).background(tallyColor ?? .clear).cornerRadius(8)
                    }
                    PreviewView(session: engine.camera.session).aspectRatio(16 / 9, contentMode: .fit).background(Color.black).cornerRadius(10)
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(tallyColor ?? .clear, lineWidth: 6))
                    Text(engine.status).font(.footnote.monospaced())
                    Text(control.hubStatus + (control.clockSynced ? " | clock synced" : "")).font(.caption.monospaced()).foregroundColor(.secondary)
                    Button(engine.running ? "STOP STREAMING" : (engine.starting ? "STARTING…" : "START STREAMING")) { engine.running ? engine.stop() : startStreaming() }
                        .frame(maxWidth: .infinity).padding().background(engine.running ? Color.red : Color.green).foregroundColor(.black).cornerRadius(10)
                    Button(scanning ? "CANCEL SCAN" : "SCAN PAIRING QR (from Groove hub)") { toggleScan() }
                        .frame(maxWidth: .infinity).padding(10).background(Color.gray.opacity(0.35)).cornerRadius(10).disabled(engine.running)
                    if !pairMessage.isEmpty { Text(pairMessage).font(.caption) }

                    Group {
                        Text("Connection").font(.headline)
                        Picker("Mode", selection: $modeRaw) { ForEach(Mode.allCases) { Text($0.label).tag($0.rawValue) } }.pickerStyle(.menu)
                        if mode == .srtCaller || mode == .srtBonded { field("PC / server address", $host, .URL) }
                        field("Port", $port, .numberPad)
                        field(mode == .srtBonded ? "SRT latency ms (1200+ for bonded)" : "SRT latency ms (200 LAN)", $latency, .numberPad)
                        SecureField("SRT passphrase (optional, 10+ chars)", text: $pass).textFieldStyle(.roundedBorder)
                        field("Camera name (also SRT stream ID), e.g. Cam1", $sid, .default)
                        field("Hub address for remote control (PC IP, optional)", $hubHost, .URL)
                        SecureField("Control PIN (optional)", text: $hubPin).textFieldStyle(.roundedBorder)
                    }
                    Group {
                        Text("Video").font(.headline)
                        Picker("Camera", selection: $camIndex) { ForEach(cams.indices, id: \.self) { Text(cams[$0].label).tag($0) } }.pickerStyle(.menu)
                        Picker("Resolution", selection: $resIndex) { ForEach(sizes.indices, id: \.self) { Text(sizes[$0].0 == 3840 ? "4K 3840x2160" : "\(sizes[$0].0)x\(sizes[$0].1)").tag($0) } }.pickerStyle(.menu)
                        Picker("FPS", selection: $fps) { ForEach([24, 25, 30, 50, 60], id: \.self) { Text("\($0) fps").tag($0) } }.pickerStyle(.segmented)
                        Picker("Codec", selection: $hevc) { Text("HEVC / H.265").tag(true); Text("H.264").tag(false) }.pickerStyle(.segmented)
                        field("Video bitrate Mbps (4K30 ≈ 25-40)", $bitrate, .decimalPad)
                        Toggle("Send microphone audio", isOn: $audio)
                        Toggle("Record backup copy on this phone (.ts, Files app)", isOn: $record).onChange(of: record) { v in if engine.running { engine.setRecord(v) } }
                        Toggle("Adaptive bitrate (drop quality instead of lagging)", isOn: $adaptive)
                    }
                    Group {
                        Text("Live controls").font(.headline)
                        Text("Zoom \(String(format: "%.1f", zoomValue))x")
                        Slider(value: $zoom).onChange(of: zoom) { _ in engine.camera.setZoom(zoomValue) }
                        Text("Exposure")
                        Slider(value: $ev).onChange(of: ev) { v in engine.camera.setExposureNorm(Float(v)) }
                        Toggle("Light (torch)", isOn: $torch).onChange(of: torch) { engine.camera.setTorch($0) }
                        Toggle("Lock exposure, white balance & focus", isOn: $lock).onChange(of: lock) { engine.camera.setLock($0) }
                        Toggle("Mute microphone", isOn: $mute).onChange(of: mute) { engine.setMuted($0) }
                    }
                    Text("Phone addresses (enter in the PC receiver):\n" + engine.localAddresses().joined(separator: "\n")).font(.caption).textSelection(.enabled)
                    Text("Keep this app open on screen while streaming (iOS pauses the camera in the background).").font(.caption2).foregroundColor(.secondary)
                }.padding()
            }
        }
        .onAppear { requestAccess() }
        .onChange(of: camIndex) { _ in resIndex = min(resIndex, max(0, sizes.count - 1)); applyPreview() }
        .onChange(of: resIndex) { _ in applyPreview() }
        .onChange(of: fps) { _ in applyPreview() }
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in syncRemoteState() }
    }

    private var zoomValue: CGFloat { let m = cam?.maxZoom ?? 1; return 1 + (m - 1) * CGFloat(zoom * zoom) }

    private func field(_ t: String, _ b: Binding<String>, _ k: UIKeyboardType) -> some View {
        TextField(t, text: b).keyboardType(k).autocapitalization(.none).disableAutocorrection(true).textFieldStyle(.roundedBorder)
    }

    /// Keep the on-screen switches in step with changes made remotely from the hub.
    private func syncRemoteState() {
        if torch != engine.camera.torchOn { torch = engine.camera.torchOn }
        if lock != engine.camera.locked { lock = engine.camera.locked }
        if engine.running, record != (engine.recordingName != nil) { record = engine.recordingName != nil }
        startControl()
    }

    private func startControl() {
        let hub = !hubHost.isEmpty ? hubHost : ((mode == .srtCaller || mode == .srtBonded) ? host : "")
        engine.ensureControl(hubHost: hub, hubPort: ctlPort, pin: hubPin, name: sid, mode: mode, videoPort: Int(port) ?? 5000)
    }

    private func requestAccess() {
        AVCaptureDevice.requestAccess(for: .video) { ok in
            AVCaptureDevice.requestAccess(for: .audio) { _ in
                DispatchQueue.main.async {
                    guard ok else { engine.error = "Camera permission denied (Settings > Groove CamLink)"; return }
                    cams = CameraCatalog.list(); engine.setCameras(cams)
                    camIndex = min(camIndex, max(0, cams.count - 1)); applyPreview(); startControl()
                }
            }
        }
    }

    private func applyPreview() {
        guard !engine.running, !engine.starting, let c = cam, sizes.indices.contains(resIndex) else { return }
        let s = sizes[resIndex]
        do { try engine.camera.configure(cameraID: c.id, width: s.0, height: s.1, fps: fps); engine.camera.startRunning() }
        catch { engine.error = error.localizedDescription }
    }

    // MARK: pairing

    private func toggleScan() {
        scanning.toggle()
        engine.camera.onQR = scanning ? { code in applyPairing(code) } : nil
        engine.camera.setQRScanning(scanning)
        pairMessage = scanning ? "Point the camera at the QR code on the hub's /pair page…" : ""
    }

    /// groove://pair?name=..&mode=..&host=..&port=..&ctl=..&latency=..&pass=..&pin=..
    private func applyPairing(_ raw: String) {
        guard let comps = URLComponents(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
              comps.scheme == "groove", comps.host == "pair" else { pairMessage = "⚠ Not a Groove CamLink pairing code"; return }
        func q(_ k: String) -> String { comps.queryItems?.first(where: { $0.name == k })?.value ?? "" }
        let m: Mode
        switch q("mode") { case "srt-listener": m = .srtListener; case "srt-caller": m = .srtCaller; case "bonded": m = .srtBonded; default: m = .tcpServer }
        modeRaw = m.rawValue
        if !q("name").isEmpty { sid = q("name") }
        if m == .srtCaller || m == .srtBonded {
            host = q("host"); hubHost = ""
            if !q("port").isEmpty { port = q("port") }
        } else { hubHost = q("host") }
        if !q("latency").isEmpty { latency = q("latency") }
        pass = q("pass"); hubPin = q("pin")
        ctlPort = Int(q("ctl")) ?? 8765
        scanning = false; engine.camera.onQR = nil; engine.camera.setQRScanning(false)
        pairMessage = "✓ Paired as \(sid)"
        startControl()
    }

    // MARK: start

    private func startStreaming() {
        guard let c = cam, sizes.indices.contains(resIndex) else { return }
        let s = sizes[resIndex]
        if (mode == .srtCaller || mode == .srtBonded) && host.isEmpty { engine.error = "Enter the PC / server address first"; return }
        var cfg = StreamConfig()
        cfg.mode = mode; cfg.cameraID = c.id; cfg.width = s.0; cfg.height = s.1; cfg.fps = fps; cfg.hevc = hevc
        let defMbps = s.0 >= 3840 ? 30.0 : s.0 >= 2560 ? 18.0 : s.0 >= 1920 ? 10.0 : 5.0
        cfg.bitrateKbps = Int((Double(bitrate) ?? defMbps) * 1000)
        cfg.audio = audio; cfg.host = host; cfg.port = Int(port) ?? 5000
        cfg.srtLatencyMs = Int(latency) ?? (mode == .srtBonded ? 1200 : 200)
        cfg.passphrase = pass; cfg.streamID = sid; cfg.adaptive = adaptive
        cfg.name = sid; cfg.hubHost = hubHost; cfg.hubPort = ctlPort; cfg.hubPin = hubPin; cfg.record = record
        startControl()
        engine.start(cfg)
    }
}
