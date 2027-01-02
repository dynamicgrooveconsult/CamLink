import Foundation

/// Minimal MPEG-TS muxer (H.264/HEVC Annex-B + AAC ADTS). Port of the Android TsMuxer.
/// Output chunks are multiples of 188 bytes, max 1316 (7 packets) – ideal SRT/UDP payload.
final class TsMuxer {
    static let pidPMT = 0x1000, pidVideo = 0x100, pidAudio = 0x101
    private static let ts = 188, chunkPackets = 7
    private static let ptsDelay: Int64 = 9000          // PCR leads PTS by 100 ms
    private static let psiIntervalUs: Int64 = 100_000
    private static let aacRates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000]

    private static let crcTable: [UInt32] = (0..<256).map { i in
        var c = UInt32(i) << 24
        for _ in 0..<8 { c = (c & 0x8000_0000) != 0 ? (c << 1) ^ 0x04C1_1DB7 : c << 1 }
        return c
    }
    static func crc32(_ d: [UInt8]) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for b in d { crc = (crc << 8) ^ crcTable[Int(((crc >> 24) ^ UInt32(b)) & 0xFF)] }
        return crc
    }

    private let hevc: Bool, hasAudio: Bool, channels: Int, freqIdx: Int
    private let sink: (Data) -> Void
    private var chunk = [UInt8](); private var cc = [Int](repeating: 0, count: 0x2000)
    private var lastPsiUs = Int64.min
    private let lock = NSLock()
    private static let audH264: [UInt8] = [0, 0, 0, 1, 0x09, 0xF0]
    private static let audHevc: [UInt8] = [0, 0, 0, 1, 0x46, 0x01, 0x50]

    init(hevc: Bool, hasAudio: Bool, sampleRate: Int = 48000, channels: Int = 2, sink: @escaping (Data) -> Void) {
        self.hevc = hevc; self.hasAudio = hasAudio; self.channels = channels; self.sink = sink
        self.freqIdx = max(0, TsMuxer.aacRates.firstIndex(of: sampleRate) ?? 3)
        chunk.reserveCapacity(TsMuxer.ts * TsMuxer.chunkPackets)
    }

    func writeVideo(_ frame: Data, ptsUs: Int64, key: Bool, config: Data?) {
        lock.lock(); defer { lock.unlock() }
        if key || ptsUs - lastPsiUs >= TsMuxer.psiIntervalUs { writePsi(ptsUs) }
        let aud = hevc ? TsMuxer.audHevc : TsMuxer.audH264
        let cfg: [UInt8] = (key && config != nil) ? [UInt8](config!) : []
        var pes = [UInt8](repeating: 0, count: 14)
        pes[2] = 1; pes[3] = 0xE0; pes[6] = 0x84; pes[7] = 0x80; pes[8] = 5
        let ts90 = ptsUs * 9 / 100
        putTimestamp(&pes, 9, 2, ts90 + TsMuxer.ptsDelay)
        pes.reserveCapacity(14 + aud.count + cfg.count + frame.count)
        pes += aud; pes += cfg; pes += frame
        writePes(TsMuxer.pidVideo, pes, pcr: ts90, randomAccess: key)
        flush()
    }

    func writeAudio(_ aac: Data, ptsUs: Int64) {
        guard hasAudio else { return }
        lock.lock(); defer { lock.unlock() }
        let adtsLen = aac.count + 7
        var pes = [UInt8](repeating: 0, count: 21)
        let ts90 = ptsUs * 9 / 100
        pes[2] = 1; pes[3] = 0xC0
        let pesLen = 8 + adtsLen
        pes[4] = UInt8((pesLen >> 8) & 0xFF); pes[5] = UInt8(pesLen & 0xFF)
        pes[6] = 0x84; pes[7] = 0x80; pes[8] = 5
        putTimestamp(&pes, 9, 2, ts90 + TsMuxer.ptsDelay)
        pes[14] = 0xFF; pes[15] = 0xF1
        pes[16] = UInt8((1 << 6) | (freqIdx << 2) | (channels >> 2))
        pes[17] = UInt8(((channels & 3) << 6) | (adtsLen >> 11))
        pes[18] = UInt8((adtsLen >> 3) & 0xFF)
        pes[19] = UInt8(((adtsLen & 7) << 5) | 0x1F)
        pes[20] = 0xFC
        pes += aac
        writePes(TsMuxer.pidAudio, pes, pcr: nil, randomAccess: false)
        flush()
    }

    // MARK: internals
    private func putTimestamp(_ b: inout [UInt8], _ pos: Int, _ marker: Int, _ ts: Int64) {
        b[pos] = UInt8((marker << 4) | (Int((ts >> 30) & 7) << 1) | 1)
        b[pos + 1] = UInt8((ts >> 22) & 0xFF)
        b[pos + 2] = UInt8((Int((ts >> 15) & 0x7F) << 1) | 1)
        b[pos + 3] = UInt8((ts >> 7) & 0xFF)
        b[pos + 4] = UInt8((Int(ts & 0x7F) << 1) | 1)
    }

    private func writePsi(_ ptsUs: Int64) {
        lastPsiUs = ptsUs
        var pat: [UInt8] = [0x00, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1,
                            UInt8(0xE0 | (TsMuxer.pidPMT >> 8)), UInt8(TsMuxer.pidPMT & 0xFF)]
        appendCrc(&pat)
        writePsiPacket(0, pat)

        let vDesc: [UInt8] = hevc ? [0x05, 0x04, 0x48, 0x45, 0x56, 0x43] : []   // "HEVC" registration
        let streams = 5 + vDesc.count + (hasAudio ? 5 : 0)
        let secLen = 9 + streams + 4
        var pmt: [UInt8] = [0x02, UInt8(0xB0 | (secLen >> 8)), UInt8(secLen & 0xFF), 0, 1, 0xC1, 0, 0,
                            UInt8(0xE0 | (TsMuxer.pidVideo >> 8)), UInt8(TsMuxer.pidVideo & 0xFF), 0xF0, 0]
        pmt.append(hevc ? 0x24 : 0x1B)
        pmt += [UInt8(0xE0 | (TsMuxer.pidVideo >> 8)), UInt8(TsMuxer.pidVideo & 0xFF),
                UInt8(0xF0 | (vDesc.count >> 8)), UInt8(vDesc.count & 0xFF)]
        pmt += vDesc
        if hasAudio {
            pmt += [0x0F, UInt8(0xE0 | (TsMuxer.pidAudio >> 8)), UInt8(TsMuxer.pidAudio & 0xFF), 0xF0, 0]
        }
        appendCrc(&pmt)
        writePsiPacket(TsMuxer.pidPMT, pmt)
    }

    private func appendCrc(_ b: inout [UInt8]) {
        let c = TsMuxer.crc32(b)
        b += [UInt8(c >> 24), UInt8((c >> 16) & 0xFF), UInt8((c >> 8) & 0xFF), UInt8(c & 0xFF)]
    }

    private func writePsiPacket(_ pid: Int, _ section: [UInt8]) {
        var pkt = [UInt8](repeating: 0xFF, count: TsMuxer.ts)
        pkt[0] = 0x47; pkt[1] = UInt8(0x40 | (pid >> 8)); pkt[2] = UInt8(pid & 0xFF)
        pkt[3] = UInt8(0x10 | (cc[pid] & 0x0F)); cc[pid] += 1
        pkt[4] = 0
        for (i, v) in section.enumerated() { pkt[5 + i] = v }
        emit(pkt)
    }

    private func writePes(_ pid: Int, _ pes: [UInt8], pcr: Int64?, randomAccess: Bool) {
        var off = 0, first = true
        while off < pes.count {
            var pkt = [UInt8](repeating: 0, count: TsMuxer.ts)
            pkt[0] = 0x47; pkt[1] = UInt8((first ? 0x40 : 0) | (pid >> 8)); pkt[2] = UInt8(pid & 0xFF)
            let withPcr = first && pcr != nil
            let capacity = withPcr ? TsMuxer.ts - 4 - 8 : TsMuxer.ts - 4
            let n = min(capacity, pes.count - off)
            let stuff = capacity - n
            var afc = 1, pos = 4
            if withPcr {
                afc = 3
                pkt[pos] = UInt8(7 + stuff); pos += 1
                pkt[pos] = UInt8(0x10 | (randomAccess ? 0x40 : 0)); pos += 1
                let base = pcr!
                pkt[pos] = UInt8((base >> 25) & 0xFF); pkt[pos + 1] = UInt8((base >> 17) & 0xFF)
                pkt[pos + 2] = UInt8((base >> 9) & 0xFF); pkt[pos + 3] = UInt8((base >> 1) & 0xFF)
                pkt[pos + 4] = UInt8(((base & 1) << 7) | 0x7E); pkt[pos + 5] = 0
                pos += 6
                for _ in 0..<stuff { pkt[pos] = 0xFF; pos += 1 }
            } else if stuff > 0 {
                afc = 3
                pkt[pos] = UInt8(stuff - 1); pos += 1
                if stuff > 1 { pkt[pos] = 0; pos += 1; for _ in 0..<(stuff - 2) { pkt[pos] = 0xFF; pos += 1 } }
            }
            pkt[3] = UInt8((afc << 4) | (cc[pid] & 0x0F)); cc[pid] += 1
            for i in 0..<n { pkt[pos + i] = pes[off + i] }
            off += n; first = false
            emit(pkt)
        }
    }

    private func emit(_ pkt: [UInt8]) {
        chunk += pkt
        if chunk.count == TsMuxer.ts * TsMuxer.chunkPackets { flush() }
    }
    private func flush() {
        if !chunk.isEmpty { sink(Data(chunk)); chunk.removeAll(keepingCapacity: true) }
    }
}
