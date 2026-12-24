import Foundation

/// Local backup copy: appends the exact MPEG-TS bytes that go to the network into a playable .ts file
/// in the app's Documents folder (visible in the Files app because file sharing is enabled).
final class Recorder {
    let url: URL
    private let handle: FileHandle
    private let q = DispatchQueue(label: "groove.recorder", qos: .utility)
    private let lock = NSLock()
    private var written = 0
    private var closed = false

    var bytes: Int { lock.lock(); defer { lock.unlock() }; return written }

    static func open(name: String) -> Recorder? {
        guard let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return nil }
        let safe = (name.isEmpty ? "cam" : name).map { $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" ? String($0) : "_" }.joined()
        let f = DateFormatter(); f.dateFormat = "yyyyMMdd_HHmmss"; f.locale = Locale(identifier: "en_US_POSIX")
        let url = dir.appendingPathComponent("\(safe)_\(f.string(from: Date())).ts")
        guard FileManager.default.createFile(atPath: url.path, contents: nil), let h = try? FileHandle(forWritingTo: url) else { return nil }
        return Recorder(url: url, handle: h)
    }

    private init(url: URL, handle: FileHandle) { self.url = url; self.handle = handle }

    func write(_ d: Data) {
        lock.lock(); let isClosed = closed; lock.unlock()
        if isClosed { return }
        q.async { [self] in
            lock.lock(); let c = closed; lock.unlock()
            if c { return }
            handle.write(d)
            lock.lock(); written += d.count; lock.unlock()
        }
    }

    func close() {
        lock.lock(); closed = true; lock.unlock()
        q.async { [self] in try? handle.close() }
    }
}
