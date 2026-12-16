import Foundation

// File transfer pieces that don't need the rest of the app (Foundation only), so Tests/transfer can build them
// on their own. Hub.swift does the wiring: packets, Transfers rows, banners.
//
// Wire (HT in Hub.swift): FILE_BEGIN 20 json {id,name,size,req,kind?,dir?,clip?}, FILE_DATA 21 u32 BE id + bytes,
// FILE_END 22 u32 id, FILE_CANCEL 23 u32 id (sender -> receiver: give up).
// With "fileAck": true on both sides (Mac in HELLO, phone in HELLO_OK):
//   FILE_STOP 24 u32 id      receiver -> sender: stop sending <sender's id>; the sender answers with FILE_CANCEL
//   FILE_RESULT 25 json {"id": <sender's id>, "ok": bool, "got": bytes, "error": "..."?}
//                            receiver -> sender after FILE_END (size checked, file closed) or after any failure

enum FileWire {
    static func idData(_ id: UInt32) -> Data { withUnsafeBytes(of: id.bigEndian) { Data($0) } }

    static func id(_ p: Data) -> UInt32? {
        guard p.count >= 4 else { return nil }
        return Data(p.prefix(4)).withUnsafeBytes { $0.loadUnaligned(as: UInt32.self).bigEndian }
    }

    static func result(id: Int, ok: Bool, got: Int64, error: String? = nil) -> Data {
        var o: [String: Any] = ["id": id, "ok": ok, "got": got]
        if let error { o["error"] = error }
        return (try? JSONSerialization.data(withJSONObject: o)) ?? Data()
    }

    static func parseResult(_ d: Data) -> FileResult? {
        guard let o = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any],
              let id = (o["id"] as? NSNumber)?.intValue, let ok = o["ok"] as? Bool else { return nil }
        return FileResult(id: id, ok: ok, got: (o["got"] as? NSNumber)?.int64Value ?? -1, error: o["error"] as? String)
    }
}

struct FileResult: Equatable {
    let id: Int
    let ok: Bool
    let got: Int64
    let error: String?
}

// MARK: receiving

/// Where incoming bytes go; a FileHandle in the app, a failing stand-in in tests.
protocol FileSink: AnyObject {
    func write(_ d: Data) throws
    func close() throws
}

final class HandleSink: FileSink {
    private let fh: FileHandle
    init(_ url: URL) throws { fh = try FileHandle(forWritingTo: url) }
    func write(_ d: Data) throws { try fh.write(contentsOf: d) }
    func close() throws { try fh.close() }
}

/// A file arriving from the phone: straight into ~/Downloads (like AirDrop), or a temp folder when the Mac asked
/// for it only to look at it (Quick Look / open / the photo cache). Anything but exactly `size` bytes written and
/// closed without an error is a failure, and the partial file is deleted (in Downloads too).
final class IncomingFile {
    enum Failure: Error, Equatable {
        case create(String), write(String), close(String)
        case short(got: Int64, size: Int64), long(got: Int64, size: Int64)
        case idle, cancelled

        var text: String {
            switch self {
            case .create(let e): return "couldn't create the file: \(e)"
            case .write(let e): return "write failed: \(e)"
            case .close(let e): return "close failed: \(e)"
            case .short(let g, let s): return "only \(g) of \(s) bytes arrived"
            case .long(let g, let s): return "more than \(s) bytes arrived (\(g))"
            case .idle: return "no data for \(Int(IncomingFile.idleLimit)) s"
            case .cancelled: return "cancelled"
            }
        }
    }

    /// An incoming file that gets no data for this long is given up (Hub's 1 s tick sweeps).
    static let idleLimit: TimeInterval = 60

    let url: URL
    let size: Int64
    private(set) var got: Int64 = 0
    private(set) var failure: Failure?
    private(set) var lastActivity: Date
    private var sink: FileSink?
    private var lastPct = -1
    private let progress: (Double) -> Void
    /// The temp folder made just for this file (removed with it); nil for Downloads.
    private let ownFolder: URL?

    /// `base`: folder to use instead of ~/Downloads (or, for `temp`, instead of the temp folder).
    /// `sink`: opens the writer (tests inject failing ones).
    init(name: String, size: Int64, temp: Bool, base: URL? = nil, now: Date = Date(),
         sink: ((URL) throws -> FileSink)? = nil, progress: @escaping (Double) -> Void) {
        self.size = size; self.progress = progress; lastActivity = now
        let fm = FileManager.default
        let dir = temp
            ? (base ?? fm.temporaryDirectory).appendingPathComponent("PhoneCast-\(UUID().uuidString.prefix(8))")
            : base ?? fm.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
        ownFolder = temp ? dir : nil
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        let safe = name.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
        var u = dir.appendingPathComponent(safe.isEmpty ? "file" : safe)
        let stem = u.deletingPathExtension().lastPathComponent, ext = u.pathExtension
        var n = 2
        while fm.fileExists(atPath: u.path) {
            u = dir.appendingPathComponent(ext.isEmpty ? "\(stem) \(n)" : "\(stem) \(n).\(ext)"); n += 1
        }
        url = u
        guard fm.createFile(atPath: u.path, contents: nil) else { fail(.create("can't create \(u.path)")); return }
        do { self.sink = try (sink ?? { try HandleSink($0) })(u) } catch { fail(.create(error.localizedDescription)) }
    }

    /// False once the file has failed (write error, more bytes than announced): the caller stops the sender.
    @discardableResult
    func write(_ d: Data, now: Date = Date()) -> Bool {
        guard failure == nil, let sink else { return false }
        lastActivity = now
        if size >= 0, got + Int64(d.count) > size { fail(.long(got: got + Int64(d.count), size: size)); return false }
        do { try sink.write(d) } catch { fail(.write(error.localizedDescription)); return false }
        got += Int64(d.count)
        let pct = size > 0 ? Int(got * 100 / size) : -1
        if pct != lastPct { lastPct = pct; progress(size > 0 ? Double(got) / Double(size) : 0) }
        return true
    }

    /// FILE_END: the file only counts if it closed cleanly and holds exactly the announced size.
    func finish() -> Result<URL, Failure> {
        if let failure { return .failure(failure) }
        do { try sink?.close() } catch { sink = nil; fail(.close(error.localizedDescription)); return .failure(failure!) }
        sink = nil
        if size >= 0, got != size { fail(.short(got: got, size: size)); return .failure(failure!) }
        // bounce the Downloads stack in the Dock, the way AirDrop and Safari do
        if ownFolder == nil {
            DistributedNotificationCenter.default().post(name: .init("com.apple.DownloadFileFinished"), object: url.path)
        }
        return .success(url)
    }

    /// Sender cancelled, link lost, or the Mac doesn't want it any more: partial file gone.
    func abort(_ why: Failure = .cancelled) { if failure == nil { fail(why) } }

    func isIdle(now: Date = Date()) -> Bool { failure == nil && now.timeIntervalSince(lastActivity) >= Self.idleLimit }

    private func fail(_ f: Failure) {
        failure = f
        try? sink?.close(); sink = nil
        let fm = FileManager.default
        if let ownFolder { try? fm.removeItem(at: ownFolder) } else { try? fm.removeItem(at: url) }
    }
}

// MARK: sending

enum SendOutcome: Equatable {
    case complete(sent: Int64)
    case readError(String, sent: Int64)
    case sizeMismatch(sent: Int64, size: Int64)
    case stopped(sent: Int64)

    var ok: Bool { if case .complete = self { return true } else { return false } }
}

enum FileStreamer {
    static let chunk = 256 * 1024

    /// Reads and sends a file in chunks. `read(n)` returns nil/empty at the end and throws on a read error (which
    /// must not look like the end); `send(chunk)` returns false to stop (link changed, FILE_STOP, ...).
    /// `size` < 0 means unknown; otherwise exactly that many bytes must go out (a file that shrank or grew while
    /// being sent is a failure, the receiver would reject it anyway).
    static func stream(size: Int64, chunk: Int = chunk, read: (Int) throws -> Data?, send: (Data) -> Bool) -> SendOutcome {
        var sent: Int64 = 0
        while true {
            let d: Data?
            do { d = try read(chunk) } catch { return .readError(error.localizedDescription, sent: sent) }
            guard let d, !d.isEmpty else { break }
            if size >= 0, sent + Int64(d.count) > size { return .sizeMismatch(sent: sent + Int64(d.count), size: size) }
            guard send(d) else { return .stopped(sent: sent) }
            sent += Int64(d.count)
        }
        if size >= 0, sent != size { return .sizeMismatch(sent: sent, size: size) }
        return .complete(sent: sent)
    }
}

/// Outgoing files waiting for the phone: FILE_STOP flags and FILE_RESULT answers, by sender id.
/// Filled from the link queue, waited on from Hub's send queue.
final class SendAcks {
    enum Wait: Equatable { case result(FileResult), stopped, timedOut }

    private final class Entry {
        var stopped = false
        var result: FileResult?
        let sema = DispatchSemaphore(value: 0)
    }
    private let lock = NSLock()
    private var entries: [UInt32: Entry] = [:]

    func register(_ id: UInt32) { lock.lock(); entries[id] = Entry(); lock.unlock() }
    func remove(_ id: UInt32) { lock.lock(); entries[id] = nil; lock.unlock() }

    /// FILE_STOP from the phone (or the link went away).
    func stop(_ id: UInt32) {
        lock.lock(); let e = entries[id]; e?.stopped = true; lock.unlock()
        e?.sema.signal()
    }

    func stopAll() {
        lock.lock(); let all = Array(entries.values); all.forEach { $0.stopped = true }; lock.unlock()
        all.forEach { $0.sema.signal() }
    }

    /// FILE_RESULT; false if nobody waits for that id.
    @discardableResult
    func deliver(_ r: FileResult) -> Bool {
        guard r.id >= 0, r.id <= Int(UInt32.max) else { return false }
        lock.lock(); let e = entries[UInt32(r.id)]; e?.result = r; lock.unlock()
        e?.sema.signal()
        return e != nil
    }

    /// What's there right now, without waiting (result first).
    func peek(_ id: UInt32) -> Wait {
        lock.lock(); defer { lock.unlock() }
        if let r = entries[id]?.result { return .result(r) }
        return entries[id]?.stopped ?? true ? .stopped : .timedOut
    }

    func isStopped(_ id: UInt32) -> Bool { lock.lock(); defer { lock.unlock() }; return entries[id]?.stopped ?? true }

    /// Waits for FILE_RESULT (or a stop) up to `timeout` seconds.
    func wait(_ id: UInt32, timeout: TimeInterval) -> Wait {
        let deadline = DispatchTime.now() + timeout
        while true {
            lock.lock(); let e = entries[id]; let r = e?.result, s = e?.stopped ?? true; lock.unlock()
            if let r { return .result(r) }
            if s { return .stopped }
            if e!.sema.wait(timeout: deadline) == .timedOut {
                lock.lock(); let r2 = e?.result; lock.unlock()
                return r2.map { .result($0) } ?? .timedOut
            }
        }
    }
}

extension SendAcks {
    /// After a stop: the phone sends FILE_STOP first and FILE_RESULT (with its reason, e.g. storage full) right
    /// behind it. Give the result `grace` seconds to arrive; nil if it doesn't.
    func resultAfterStop(_ id: UInt32, grace: TimeInterval) -> FileResult? {
        let deadline = Date().addingTimeInterval(grace)
        while true {
            if case .result(let r) = peek(id) { return r }
            let left = deadline.timeIntervalSinceNow
            if left <= 0 { return nil }
            Thread.sleep(forTimeInterval: min(0.05, left))
        }
    }
}

// MARK: temp folders for zipped folders

enum TransferTemp {
    static let zipPrefix = "PhoneCast-zip-"

    /// A fresh folder for one transfer's zip, so two sends of folders with the same name never share a file.
    static func zipFolder(base: URL = FileManager.default.temporaryDirectory) throws -> URL {
        let d = base.appendingPathComponent(zipPrefix + UUID().uuidString)
        try FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }

    /// Zips `folder` like Finder's "Compress" into `<dir>/<folder name>.zip` (the name the phone shows); nil if ditto fails.
    static func zip(_ folder: URL, into dir: URL) -> URL? {
        let z = dir.appendingPathComponent(folder.lastPathComponent + ".zip")
        let pr = Process()
        pr.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        pr.arguments = ["-c", "-k", "--sequesterRsrc", "--keepParent", folder.path, z.path]
        pr.standardOutput = FileHandle.nullDevice; pr.standardError = FileHandle.nullDevice
        do { try pr.run() } catch { return nil }
        pr.waitUntilExit()
        guard pr.terminationStatus == 0, FileManager.default.fileExists(atPath: z.path) else { return nil }
        return z
    }

    /// At launch: zip folders left by an earlier run (crash, quit mid-send). Returns how many were removed.
    @discardableResult
    static func cleanStaleZips(base: URL = FileManager.default.temporaryDirectory) -> Int {
        let fm = FileManager.default
        guard let names = try? fm.contentsOfDirectory(atPath: base.path) else { return 0 }
        var n = 0
        for name in names where name.hasPrefix(zipPrefix) {
            if (try? fm.removeItem(at: base.appendingPathComponent(name))) != nil { n += 1 }
        }
        return n
    }
}
