import Foundation

/// AI agents on this Mac operating the phone (PhoneAgent.kt): a unix socket only this user can open,
/// ~/.phonecast/phone-agent.sock, for tools/phone-agent/phonecast_mcp.py. Never a TCP port. One JSON object per line:
///   {"id": 1, "op": "tap", "p": {"ref": "s3-12"}}  ->  {"id": 1, "ok": true, "data": {...}} or {"id": 1, "ok": false, "message": "..."}
/// Exactly eight operations pass, with their known fields only; the phone's other requests (messages, files) don't.
/// What is allowed, and every yes, is decided on the phone. Nothing that goes through here is logged.
final class PhoneAgentBridge {
    typealias Reply = (Result<Any, Failure>) -> Void
    struct Failure: Error { let message: String }
    /// Asks the phone: request name, parameters, time limit.
    typealias Forward = (_ m: String, _ p: [String: Any], _ timeout: Double, _ done: @escaping Reply) -> Void

    static let maxLine = 64 << 10
    static let maxConnections = 4
    /// Requests all connections together may make at once, and how many come back per second.
    static let burst = 20.0, perSecond = 5.0
    /// The phone waits 30 s for a yes; this has to be longer, or a yes would act after we said it failed.
    static let timeout = 45.0

    /// Answers waiting for a client that doesn't read them, and requests over the limit in a row, before it is hung up on.
    static let maxQueued = 32, maxOver = 50

    private final class Conn {
        let fd: Int32
        let write = NSLock()
        var open = true
        // on q
        var pending = false, stopping = false
        var queued = 0, over = 0, seen = Date()
        init(_ fd: Int32) { self.fd = fd }
    }

    private let path: String
    private let forward: Forward
    private let q = DispatchQueue(label: "phonecast.phone-agent")
    private var listenFd: Int32 = -1
    private var source: DispatchSourceRead?
    // on q
    private var conns: [ObjectIdentifier: Conn] = [:]
    /// The connection that has the phone session or is asking for one; nobody else can start until it is over (at the
    /// latest at `until`, which counts from the yes). `gen` counts the starts and goes to the phone with start and stop: a Stop
    /// ends what that start or an earlier one began, never a newer session of somebody else.
    private var owner: Conn?
    private var until = Date.distantPast
    private var gen = 0
    private var tokens = PhoneAgentBridge.burst, refilled = Date()
    /// A client without a session is hung up on after this many seconds of silence, one with a session after the longest session.
    private let idle: Double
    private var idleTimer: DispatchSourceTimer?

    /// The switch in Settings ("AI agents on the phone"), off by default: without it there is no socket at all.
    static weak var app: PhoneAgentBridge?
    static var enabled: Bool {
        get { UserDefaults.standard.bool(forKey: "phoneAgent") }
        set { UserDefaults.standard.set(newValue, forKey: "phoneAgent"); if newValue { app?.start() } else { app?.close() } }
    }

    /// Hangs up on every agent (which ends its session on the phone) and takes the socket away.
    func close() {
        q.sync {
            guard source != nil else { return }
            idleTimer?.cancel(); idleTimer = nil
            source?.cancel(); source = nil
            Darwin.close(listenFd); listenFd = -1
            unlink(path)
            conns.values.forEach { shutdown($0.fd, SHUT_RDWR) }
        }
    }

    init(path: String, idle: Double = 30, forward: @escaping Forward) { self.path = path; self.idle = idle; self.forward = forward }

    /// False (with a line in the log) when the socket can't be made safely.
    @discardableResult
    func start() -> Bool {
        if q.sync(execute: { source != nil }) { return true }
        let dir = (path as NSString).deletingLastPathComponent
        mkdir(dir, 0o700)
        var st = stat()
        // the folder must really be ours: no link somewhere else, nobody else's
        guard lstat(dir, &st) == 0, st.st_mode & S_IFMT == S_IFDIR, st.st_uid == getuid(), chmod(dir, 0o700) == 0 else {
            NSLog("phone agent: \(dir) isn't a folder of this user"); return false
        }
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else { NSLog("phone agent: path too long"); return false }
        withUnsafeMutableBytes(of: &addr.sun_path) { $0.copyBytes(from: bytes) }
        addr.sun_len = UInt8(MemoryLayout<sockaddr_un>.size)
        func with(_ f: (UnsafePointer<sockaddr>, socklen_t) -> Int32) -> Int32 {
            withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { f($0, socklen_t(MemoryLayout<sockaddr_un>.size)) } }
        }
        if lstat(path, &st) == 0 {
            // only the dead socket of an earlier run is replaced
            guard st.st_mode & S_IFMT == S_IFSOCK, st.st_uid == getuid() else { NSLog("phone agent: something else is at the socket's path"); return false }
            let probe = socket(AF_UNIX, SOCK_STREAM, 0)
            let alive = with { connect(probe, $0, $1) } == 0
            Darwin.close(probe)
            if alive { NSLog("phone agent: another PhoneCast already serves the socket"); return false }
            unlink(path)
        }
        let fd = socket(AF_UNIX, SOCK_STREAM, 0)
        guard fd >= 0 else { return false }
        _ = fcntl(fd, F_SETFD, FD_CLOEXEC)
        // between bind and chmod the 0700 folder keeps everybody else out
        guard with({ bind(fd, $0, $1) }) == 0, chmod(path, 0o600) == 0, listen(fd, 4) == 0 else {
            NSLog("phone agent: socket failed (\(errno))"); Darwin.close(fd); return false
        }
        _ = fcntl(fd, F_SETFL, O_NONBLOCK)
        listenFd = fd
        let s = DispatchSource.makeReadSource(fileDescriptor: fd, queue: q)
        s.setEventHandler { [weak self] in self?.accept() }
        s.resume()
        source = s
        let t = DispatchSource.makeTimerSource(queue: q)
        t.schedule(deadline: .now() + idle / 3, repeating: idle / 3)
        t.setEventHandler { [weak self] in
            guard let self else { return }
            for c in self.conns.values where !c.pending && Date().timeIntervalSince(c.seen) > (self.owner === c ? 660 : self.idle) { shutdown(c.fd, SHUT_RDWR) }
        }
        t.resume()
        idleTimer = t
        return true
    }

    private func accept() {
        let fd = Darwin.accept(listenFd, nil, nil)
        guard fd >= 0 else { return }
        var uid = uid_t.max, gid = gid_t.max
        guard getpeereid(fd, &uid, &gid) == 0, uid == getuid(), conns.count < Self.maxConnections else { Darwin.close(fd); return }
        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))   // a client that went away must not end the app
        var wait = timeval(tv_sec: 5, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
        _ = fcntl(fd, F_SETFD, FD_CLOEXEC)
        _ = fcntl(fd, F_SETFL, 0)
        let c = Conn(fd)
        conns[ObjectIdentifier(c)] = c
        Thread.detachNewThread { [weak self] in self?.read(c) }
    }

    /// Reads until the client goes; requests are answered from [q], so a Stop or a hang-up gets through while a question is open.
    private func read(_ c: Conn) {
        var buf = Data(), chunk = [UInt8](repeating: 0, count: 16 << 10)
        reading: while true {
            let n = Darwin.read(c.fd, &chunk, chunk.count)
            if n < 0 && errno == EINTR { continue }
            if n <= 0 { break }
            buf.append(contentsOf: chunk[0..<n])
            while let nl = buf.firstIndex(of: 10) {
                let line = Data(buf[buf.startIndex..<nl])
                buf = Data(buf[buf.index(after: nl)...])
                if line.count > Self.maxLine { break reading }
                q.sync { handle(c, line) }
            }
            if buf.count > Self.maxLine { break }
        }
        q.sync {
            conns.removeValue(forKey: ObjectIdentifier(c))
            // the agent is gone: so is its session, and any open question on the phone
            if owner === c { owner = nil; end(gen) }
            c.write.lock(); c.open = false; Darwin.close(c.fd); c.write.unlock()
        }
    }

    private func end(_ g: Int) { forward("agent.stop", ["gen": g], 10) { _ in } }

    /// On q.
    private func send(_ c: Conn, _ o: [String: Any]) {
        guard c.queued < Self.maxQueued else { shutdown(c.fd, SHUT_RDWR); return }
        guard var d = try? JSONSerialization.data(withJSONObject: o) else { return }
        c.queued += 1
        d.append(10)
        DispatchQueue.global().async {
            c.write.lock(); defer { c.write.unlock(); self.q.async { c.queued -= 1 } }
            guard c.open else { return }
            d.withUnsafeBytes { b in
                var off = 0
                while off < b.count {
                    let n = Darwin.write(c.fd, b.baseAddress! + off, b.count - off)
                    if n < 0 && errno == EINTR { continue }
                    if n <= 0 { shutdown(c.fd, SHUT_RDWR); return }
                    off += n
                }
            }
        }
    }

    /// The parameters of each operation, copied field by field. Nil: unknown operation or wrong fields.
    static func params(_ op: String, _ p: [String: Any]) -> [String: Any]? {
        func s(_ k: String, _ max: Int) -> String? { (p[k] as? String).flatMap { $0.utf16.count <= max ? $0 : nil } }
        func b(_ k: String) -> Bool { p[k] as? Bool ?? false }
        switch op {
        case "start":
            guard let r = s("reason", 1000), let a = s("agent", 100) else { return nil }
            return ["reason": r, "agent": a]
        case "screen", "stop": return [:]
        case "tap": return s("ref", 24).map { ["ref": $0] }
        case "type":
            guard let r = s("ref", 24), let t = s("text", 4000) else { return nil }
            return ["ref": r, "text": t, "append": b("append"), "enter": b("enter")]
        case "scroll":
            guard let r = s("ref", 24), let d = s("dir", 5), ["up", "down", "left", "right"].contains(d) else { return nil }
            return ["ref": r, "dir": d]
        case "key": return s("key", 7).flatMap { ["back", "home", "recents"].contains($0) ? ["key": $0] : nil }
        case "open": return s("pkg", 200).map { ["pkg": $0] }
        default: return nil
        }
    }

    /// On q. One token per request, whoever sends it and whether or not it makes sense.
    private func spend() -> Bool {
        let now = Date()
        tokens = min(Self.burst, tokens + now.timeIntervalSince(refilled) * Self.perSecond); refilled = now
        guard tokens >= 1 else { return false }
        tokens -= 1
        return true
    }

    /// On q.
    private func handle(_ c: Conn, _ line: Data) {
        c.seen = Date()
        let o = (try? JSONSerialization.jsonObject(with: line)) as? [String: Any]
        let id = o?["id"] as? Int ?? 0, op = o?["op"] as? String ?? ""
        func no(_ m: String) { send(c, ["id": id, "ok": false, "message": m]) }
        // stopping one's own session always gets through, once at a time
        if op == "stop", owner === c {
            guard !c.stopping else { no("Already stopping."); return }
            c.stopping = true
            let g = gen
            forward("agent.stop", ["gen": g], Self.timeout) { [weak self] r in
                self?.q.async {
                    guard let self else { return }
                    c.stopping = false
                    switch r {
                    case .success(let d):
                        if self.owner === c, self.gen == g { self.owner = nil }
                        self.send(c, ["id": id, "ok": true, "data": d])
                    case .failure(let e): self.send(c, ["id": id, "ok": false, "message": e.message])
                    }
                }
            }
            return
        }
        guard spend() else {
            c.over += 1
            if c.over > Self.maxOver { shutdown(c.fd, SHUT_RDWR) } else { no("Too many requests. Slow down.") }
            return
        }
        c.over = 0
        guard o != nil, var p = Self.params(op, o?["p"] as? [String: Any] ?? [:]) else { no("Unknown operation or wrong parameters."); return }
        if op == "stop" { send(c, ["id": id, "ok": true, "data": ["stopped": false]]); return }
        guard !c.pending, !c.stopping else { no("One action at a time. Wait for the last one."); return }
        let had = owner === c
        if op == "start" {
            guard owner == nil || had || (Date() > until && owner?.pending != true) else { no("Another agent has a phone session. Try again later."); return }
            owner = c; gen += 1; p["gen"] = gen
            if !had { until = .distantFuture }                   // a start always gets an answer, if only that the phone gave none
        } else if !had { no("No active phone session. Start one first; it needs a yes on the phone."); return }
        let g = gen
        c.pending = true
        forward("agent." + op, p, Self.timeout) { [weak self] r in
            self?.q.async {
                guard let self else { return }
                c.pending = false; c.seen = Date()
                let mine = self.owner === c && self.gen == g
                switch r {
                case .success(let d):
                    if op == "start" {
                        if mine { self.until = Date().addingTimeInterval((d as? [String: Any])?["seconds"] as? Double ?? 600) }
                        // allowed after its client had stopped or gone: nobody would ever end that session
                        else { self.end(g) }
                    }
                    self.send(c, ["id": id, "ok": true, "data": d])
                case .failure(let e):
                    // the phone may still be about to ask or have its yes: nobody waits for that any more
                    if op == "start", !had { self.end(g) }
                    // no session came of it, or the phone has ended it: the next agent may ask
                    if mine, (op == "start" && !had) || e.message.hasPrefix("No active phone session") || e.message.contains("session ended") || e.message.hasPrefix("The phone disconnected") { self.owner = nil }
                    // an older PhoneCast on the phone doesn't know these requests
                    self.send(c, ["id": id, "ok": false, "message": e.message.hasPrefix("unknown request") ? "Pockdoor on the phone is too old for this. Update it first." : e.message])
                }
            }
        }
    }
}
