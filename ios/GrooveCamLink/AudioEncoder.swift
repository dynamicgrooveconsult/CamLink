import Foundation
import AVFoundation

/// Microphone -> AAC-LC using AVAudioEngine + AVAudioConverter. Timestamps are sample-count based (regular).
final class AudioEncoder {
    private let engine = AVAudioEngine()
    private var converter: AVAudioConverter?
    private let onFrame: (Data, Int64) -> Void
    private let startSec: Double
    private let kbps: Int
    private var samples: Int64 = 0
    private var anchorSec: Double = -1
    var muted = false
    let sampleRate = 48000
    private(set) var channels = 2

    init(kbps: Int, startSec: Double, onFrame: @escaping (Data, Int64) -> Void) {
        self.kbps = kbps; self.startSec = startSec; self.onFrame = onFrame
    }

    func start() throws {
        let s = AVAudioSession.sharedInstance()
        try s.setCategory(.playAndRecord, mode: .videoRecording, options: [.allowBluetooth, .defaultToSpeaker])
        try s.setPreferredSampleRate(48000)
        try s.setActive(true)
        let input = engine.inputNode
        let inFmt = input.outputFormat(forBus: 0)
        channels = min(2, max(1, Int(inFmt.channelCount)))
        var desc = AudioStreamBasicDescription(mSampleRate: Double(sampleRate), mFormatID: kAudioFormatMPEG4AAC,
            mFormatFlags: UInt32(MPEG4ObjectID.AAC_LC.rawValue), mBytesPerPacket: 0, mFramesPerPacket: 1024,
            mBytesPerFrame: 0, mChannelsPerFrame: UInt32(channels), mBitsPerChannel: 0, mReserved: 0)
        guard let outFmt = AVAudioFormat(streamDescription: &desc), let conv = AVAudioConverter(from: inFmt, to: outFmt) else {
            throw NSError(domain: "GrooveCamLink", code: 1, userInfo: [NSLocalizedDescriptionKey: "AAC encoder unavailable"])
        }
        conv.bitRate = kbps * 1000
        converter = conv
        input.installTap(onBus: 0, bufferSize: 2048, format: inFmt) { [weak self] buf, when in
            self?.process(buf, when)
        }
        try engine.start()
    }

    private func process(_ buf: AVAudioPCMBuffer, _ when: AVAudioTime) {
        guard let conv = converter else { return }
        if anchorSec < 0 {
            let host = AVAudioTime.seconds(forHostTime: when.hostTime)
            anchorSec = host
        }
        if muted, let ch = buf.floatChannelData {
            for c in 0..<Int(buf.format.channelCount) { memset(ch[c], 0, Int(buf.frameLength) * MemoryLayout<Float>.size) }
        }
        var consumed = false
        while true {
            let out = AVAudioCompressedBuffer(format: conv.outputFormat, packetCapacity: 8, maximumPacketSize: 1024)
            var err: NSError?
            let status = conv.convert(to: out, error: &err) { _, inStatus in
                if consumed { inStatus.pointee = .noDataNow; return nil }
                consumed = true; inStatus.pointee = .haveData; return buf
            }
            if status == .error || out.packetCount == 0 { break }
            guard let descs = out.packetDescriptions else { break }
            for i in 0..<Int(out.packetCount) {
                let d = descs[i]
                let data = Data(bytes: out.data.advanced(by: Int(d.mStartOffset)), count: Int(d.mDataByteSize))
                let pts = Int64((anchorSec - startSec) * 1_000_000) + samples * 1_000_000 / Int64(sampleRate)
                samples += 1024
                onFrame(data, pts)
            }
            if status == .endOfStream || status == .inputRanDry { break }
        }
    }

    func stop() {
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        converter = nil
    }
}
