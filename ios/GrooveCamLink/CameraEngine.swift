import Foundation
import AVFoundation

struct CamInfo: Identifiable, Hashable {
    let id: String
    let label: String
    let sizes: [(Int, Int)]
    let maxZoom: CGFloat
    static func == (a: CamInfo, b: CamInfo) -> Bool { a.id == b.id }
    func hash(into h: inout Hasher) { h.combine(id) }
}

enum CameraCatalog {
    static let wanted = [(3840, 2160), (2560, 1440), (1920, 1080), (1280, 720)]

    static func list() -> [CamInfo] {
        let types: [AVCaptureDevice.DeviceType] = [.builtInTripleCamera, .builtInDualWideCamera, .builtInDualCamera,
            .builtInWideAngleCamera, .builtInUltraWideCamera, .builtInTelephotoCamera]
        let found = AVCaptureDevice.DiscoverySession(deviceTypes: types, mediaType: .video, position: .unspecified).devices
        return found.compactMap { d in
            var sizes: [(Int, Int)] = []
            for (w, h) in wanted where d.formats.contains(where: {
                let dim = CMVideoFormatDescriptionGetDimensions($0.formatDescription)
                return Int(dim.width) == w && Int(dim.height) == h }) { sizes.append((w, h)) }
            if sizes.isEmpty { return nil }
            let pos = d.position == .front ? "Front" : "Back"
            return CamInfo(id: d.uniqueID, label: "\(pos) – \(d.localizedName)", sizes: sizes, maxZoom: min(d.maxAvailableVideoZoomFactor, 30))
        }.sorted { $0.label.hasPrefix("Back") && !$1.label.hasPrefix("Back") }
    }
}

/// Owns the capture session: preview is always live, encoder/audio get frames only while streaming.
final class CameraEngine: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureMetadataOutputObjectsDelegate {
    let session = AVCaptureSession()
    private let output = AVCaptureVideoDataOutput()
    private let queue = DispatchQueue(label: "groove.camera", qos: .userInteractive)
    private var device: AVCaptureDevice?
    var onVideo: ((CVPixelBuffer, CMTime) -> Void)?
    var onQR: ((String) -> Void)?
    private let metaOutput = AVCaptureMetadataOutput()
    private(set) var currentCameraID = ""
    private var lastW = 1920, lastH = 1080, lastFPS = 30
    private(set) var evNorm: Float = 0.5
    private(set) var locked = false
    private(set) var torchOn = false
    var zoomFactor: CGFloat { device?.videoZoomFactor ?? 1 }

    func configure(cameraID: String, width: Int, height: Int, fps: Int) throws {
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        session.inputs.forEach { session.removeInput($0) }
        session.sessionPreset = .inputPriority
        guard let dev = AVCaptureDevice(uniqueID: cameraID) ?? AVCaptureDevice.default(for: .video) else {
            throw NSError(domain: "GrooveCamLink", code: 2, userInfo: [NSLocalizedDescriptionKey: "Camera not found"])
        }
        let input = try AVCaptureDeviceInput(device: dev)
        guard session.canAddInput(input) else { throw NSError(domain: "GrooveCamLink", code: 3, userInfo: [NSLocalizedDescriptionKey: "Cannot use camera"]) }
        session.addInput(input)
        device = dev
        currentCameraID = dev.uniqueID
        lastW = width; lastH = height; lastFPS = fps

        let candidates = dev.formats.filter {
            let d = CMVideoFormatDescriptionGetDimensions($0.formatDescription)
            return Int(d.width) == width && Int(d.height) == height
                && $0.videoSupportedFrameRateRanges.contains { $0.maxFrameRate >= Double(fps) }
        }
        // prefer the largest field of view (non-binned / not upscaled) then 420v
        guard let fmt = candidates.sorted(by: { $0.videoFieldOfView > $1.videoFieldOfView }).first else {
            throw NSError(domain: "GrooveCamLink", code: 4, userInfo: [NSLocalizedDescriptionKey: "\(width)x\(height)@\(fps) not supported by this camera"])
        }
        try dev.lockForConfiguration()
        dev.activeFormat = fmt
        let dur = CMTime(value: 1, timescale: CMTimeScale(fps))
        dev.activeVideoMinFrameDuration = dur
        dev.activeVideoMaxFrameDuration = dur
        if dev.isFocusModeSupported(.continuousAutoFocus) { dev.focusMode = .continuousAutoFocus }
        if dev.isExposureModeSupported(.continuousAutoExposure) { dev.exposureMode = .continuousAutoExposure }
        dev.unlockForConfiguration()

        if !session.outputs.contains(output) {
            output.alwaysDiscardsLateVideoFrames = true
            output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange]
            output.setSampleBufferDelegate(self, queue: queue)
            if session.canAddOutput(output) { session.addOutput(output) }
        }
        if let c = output.connection(with: .video) {
            if c.isVideoStabilizationSupported { c.preferredVideoStabilizationMode = .standard }
            if c.isVideoOrientationSupported { c.videoOrientation = .landscapeRight }
        }
    }

    func startRunning() { queue.async { if !self.session.isRunning { self.session.startRunning() } } }
    func stopRunning() { queue.async { if self.session.isRunning { self.session.stopRunning() } } }

    func captureOutput(_ o: AVCaptureOutput, didOutput sb: CMSampleBuffer, from c: AVCaptureConnection) {
        guard let cb = onVideo, let pb = CMSampleBufferGetImageBuffer(sb) else { return }
        cb(pb, CMSampleBufferGetPresentationTimeStamp(sb))
    }

    /// Hot-swap the lens while the encoder keeps running (same resolution / fps). Throws if unsupported.
    func switchTo(_ cameraID: String) throws {
        guard cameraID != currentCameraID else { return }
        let keepEv = evNorm, keepTorch = torchOn, keepLock = locked
        try configure(cameraID: cameraID, width: lastW, height: lastH, fps: lastFPS)
        setExposureBias(biasFor(keepEv))
        if keepTorch { setTorch(true) }
        if keepLock { setLock(true) }
    }

    private func biasFor(_ n: Float) -> Float { let r = exposureRange; return r.0 + (r.1 - r.0) * n }

    /// QR scanning for pairing: a metadata output on the same session (only while not streaming).
    func setQRScanning(_ on: Bool) {
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if on {
            if !session.outputs.contains(metaOutput), session.canAddOutput(metaOutput) {
                session.addOutput(metaOutput)
                metaOutput.setMetadataObjectsDelegate(self, queue: DispatchQueue.main)
                if metaOutput.availableMetadataObjectTypes.contains(.qr) { metaOutput.metadataObjectTypes = [.qr] }
            }
        } else if session.outputs.contains(metaOutput) {
            session.removeOutput(metaOutput)
        }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard let m = objects.compactMap({ $0 as? AVMetadataMachineReadableCodeObject }).first, let v = m.stringValue else { return }
        onQR?(v)
    }

    // Live controls
    private func with(_ f: (AVCaptureDevice) -> Void) {
        guard let d = device else { return }
        do { try d.lockForConfiguration(); f(d); d.unlockForConfiguration() } catch {}
    }
    func setZoom(_ z: CGFloat) { with { $0.videoZoomFactor = max(1, min(z, $0.activeFormat.videoMaxZoomFactor)) } }
    func setExposureBias(_ ev: Float) {
        with { $0.setExposureTargetBias(max($0.minExposureTargetBias, min(ev, $0.maxExposureTargetBias))) }
        let r = exposureRange
        if r.1 > r.0 { evNorm = max(0, min(1, (ev - r.0) / (r.1 - r.0))) }
    }
    func setExposureNorm(_ n: Float) { evNorm = max(0, min(1, n)); setExposureBias(biasFor(evNorm)) }
    func setTorch(_ on: Bool) { torchOn = on; with { if $0.hasTorch { $0.torchMode = on ? .on : .off } } }
    func setLock(_ on: Bool) {
        locked = on
        with {
            if on {
                if $0.isExposureModeSupported(.locked) { $0.exposureMode = .locked }
                if $0.isWhiteBalanceModeSupported(.locked) { $0.whiteBalanceMode = .locked }
                if $0.isFocusModeSupported(.locked) { $0.focusMode = .locked }
            } else {
                if $0.isExposureModeSupported(.continuousAutoExposure) { $0.exposureMode = .continuousAutoExposure }
                if $0.isWhiteBalanceModeSupported(.continuousAutoWhiteBalance) { $0.whiteBalanceMode = .continuousAutoWhiteBalance }
                if $0.isFocusModeSupported(.continuousAutoFocus) { $0.focusMode = .continuousAutoFocus }
            }
        }
    }
    var exposureRange: (Float, Float) { (device?.minExposureTargetBias ?? 0, device?.maxExposureTargetBias ?? 0) }
}
