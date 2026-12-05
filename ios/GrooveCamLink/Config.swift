import Foundation
import CoreMedia

enum Mode: Int, CaseIterable, Identifiable {
    case tcpServer, srtListener, srtCaller, srtBonded
    var id: Int { rawValue }
    var label: String {
        switch self {
        case .tcpServer: return "Wi-Fi / USB cable (phone is server)"
        case .srtListener: return "SRT listener (PC connects to phone)"
        case .srtCaller: return "SRT caller (phone pushes to PC)"
        case .srtBonded: return "Bonded Wi-Fi + 5G/LTE (SRTLA)"
        }
    }
}

struct StreamConfig {
    var mode: Mode = .tcpServer
    var cameraID: String = ""
    var width: Int = 1920
    var height: Int = 1080
    var fps: Int = 30
    var hevc: Bool = true
    var bitrateKbps: Int = 12000
    var audio: Bool = true
    var audioKbps: Int = 128
    var host: String = ""
    var port: Int = 5000
    var srtLatencyMs: Int = 200
    var passphrase: String = ""
    var streamID: String = ""
    var adaptive: Bool = true
    var name: String = ""
    var hubHost: String = ""
    var hubPort: Int = 8765
    var hubPin: String = ""
    var record: Bool = false
}

enum Clock {
    /// Host-clock seconds – the same timebase AVCapture video and AVAudioEngine buffers use.
    static func nowSec() -> Double { CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock())) }
}
