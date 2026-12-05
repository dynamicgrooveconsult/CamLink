import Foundation
import VideoToolbox
import CoreMedia

/// Hardware HEVC / H.264 encoder (VideoToolbox) producing Annex-B access units.
final class VideoEncoder {
    typealias FrameHandler = (_ data: Data, _ ptsUs: Int64, _ key: Bool, _ config: Data?) -> Void
    private var session: VTCompressionSession?
    private let cfg: StreamConfig
    private let startSec: Double
    private let onFrame: FrameHandler
    private var forceKey = false
    private(set) var currentBitrate: Int
    private(set) var framesOut = 0
    private let lock = NSLock()

    init(cfg: StreamConfig, startSec: Double, onFrame: @escaping FrameHandler) {
        self.cfg = cfg; self.startSec = startSec; self.onFrame = onFrame
        self.currentBitrate = cfg.bitrateKbps * 1000
    }

    func start() throws {
        var s: VTCompressionSession?
        var spec: [CFString: Any] = [:]
        if #available(iOS 17.4, *) {
            spec[kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder] = true
        }
        let st = VTCompressionSessionCreate(
            allocator: nil, width: Int32(cfg.width), height: Int32(cfg.height),
            codecType: cfg.hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
            encoderSpecification: spec as CFDictionary, imageBufferAttributes: nil,
            compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &s)
        guard st == noErr, let session = s else {
            throw NSError(domain: "GrooveCamLink", code: Int(st),
                          userInfo: [NSLocalizedDescriptionKey: "Encoder unavailable for \(cfg.width)x\(cfg.height) \(cfg.hevc ? "HEVC" : "H.264") (\(st))"])
        }
        func set(_ k: CFString, _ v: CFTypeRef) { VTSessionSetProperty(session, key: k, value: v) }
        set(kVTCompressionPropertyKey_RealTime, kCFBooleanTrue)
        set(kVTCompressionPropertyKey_ProfileLevel, cfg.hevc ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_High_AutoLevel)
        set(kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse)
        set(kVTCompressionPropertyKey_ExpectedFrameRate, cfg.fps as CFNumber)
        set(kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, 1 as CFNumber)
        set(kVTCompressionPropertyKey_AverageBitRate, currentBitrate as CFNumber)
        let cap = [Double(currentBitrate) * 1.5 / 8.0, 1.0] as CFArray
        set(kVTCompressionPropertyKey_DataRateLimits, cap)
        set(kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality, kCFBooleanTrue)
        VTCompressionSessionPrepareToEncodeFrames(session)
        self.session = session
    }

    func encode(_ pixelBuffer: CVPixelBuffer, pts: CMTime) {
        guard let session = session else { return }
        var props: CFDictionary?
        lock.lock()
        if forceKey { props = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary; forceKey = false }
        lock.unlock()
        VTCompressionSessionEncodeFrame(
            session, imageBuffer: pixelBuffer, presentationTimeStamp: pts, duration: .invalid,
            frameProperties: props, infoFlagsOut: nil
        ) { [weak self] status, _, sample in
            guard let self = self, status == noErr, let sample = sample else { return }
            self.handle(sample)
        }
    }

    private func handle(_ sample: CMSampleBuffer) {
        guard CMSampleBufferDataIsReady(sample), let block = CMSampleBufferGetDataBuffer(sample) else { return }
        var key = true
        if let arr = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]],
           let first = arr.first, let notSync = first[kCMSampleAttachmentKey_NotSync] as? Bool { key = !notSync }

        var length = 0; var ptr: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(block, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &length, dataPointerOut: &ptr) == kCMBlockBufferNoErr,
              let base = ptr else { return }
        // AVCC (4-byte length prefix) -> Annex-B start codes
        var out = Data(capacity: length + 16)
        var off = 0
        let raw = UnsafeRawPointer(base)
        while off + 4 <= length {
            let n = Int(UInt32(bigEndian: raw.loadUnaligned(fromByteOffset: off, as: UInt32.self)))
            off += 4
            if n <= 0 || off + n > length { break }
            out.append(contentsOf: [0, 0, 0, 1])
            out.append(Data(bytes: raw + off, count: n))
            off += n
        }
        var config: Data?
        if key, let fd = CMSampleBufferGetFormatDescription(sample) { config = paramSets(fd) }
        let pts = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sample))
        framesOut += 1
        onFrame(out, max(0, Int64((pts - startSec) * 1_000_000)), key, config)
    }

    private func paramSets(_ fd: CMFormatDescription) -> Data {
        var d = Data()
        var count = 0
        var nalLen: Int32 = 0
        if cfg.hevc { CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fd, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: &nalLen) }
        else { CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fd, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: &nalLen) }
        for i in 0..<count {
            var p: UnsafePointer<UInt8>?; var sz = 0
            let r: OSStatus = cfg.hevc
                ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(fd, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &sz, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
                : CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fd, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &sz, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
            if r == noErr, let p = p { d.append(contentsOf: [0, 0, 0, 1]); d.append(p, count: sz) }
        }
        return d
    }

    func requestKeyFrame() { lock.lock(); forceKey = true; lock.unlock() }

    func setBitrate(_ bps: Int) {
        currentBitrate = bps
        guard let s = session else { return }
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: bps as CFNumber)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_DataRateLimits, value: [Double(bps) * 1.5 / 8.0, 1.0] as CFArray)
    }

    func stop() {
        if let s = session { VTCompressionSessionCompleteFrames(s, untilPresentationTimeStamp: .invalid); VTCompressionSessionInvalidate(s) }
        session = nil
    }
}
