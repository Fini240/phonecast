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
    /// Requests a connection may make at once, and how many come back per second.
    static let burst = 20.0, perSecond = 5.0
    /// The phone waits 30 s for a yes; this has to be longer, or a yes would act after we said it failed.
    static let timeout = 45.0

    private final class Conn {
        let fd: Int32
        let write = NSLock()
        var open = true
        var tokens = PhoneAgentBridge.burst, at = Date()
        var pending = false
        init(_ fd: Int32) { self.fd = fd }
    }

    private let path: String
    private let forward: Forward
    private let q = DispatchQueue(label: "phonecast.phone-agent")
    private var listenFd: Int32 = -1
    private var source: DispatchSourceRead?
    // on q
    private var conns: [ObjectIdentifier: Conn] = [:]
    /// The connection whose session runs on the phone (as far as we know: the phone may have ended it), and the one
    /// whose question for a session is open. The phone refuses a second session while one runs.
    private var owner: Conn?
    private var starting: Conn?

    init(path: String, forward: @escaping Forward) { self.path = path; self.forward = forward }

    /// False (with a line in the log) when the socket can't be made safely.
    @discardableResult
    func start() -> Bool {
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
            close(probe)
            if alive { NSLog("phone agent: another PhoneCast already serves the socket"); return false }
            unlink(path)
        }
        let fd = socket(AF_UNIX, SOCK_STREAM, 0)
        guard fd >= 0 else { return false }
        _ = fcntl(fd, F_SETFD, FD_CLOEXEC)
        // between bind and chmod the 0700 folder keeps everybody else out
        guard with({ bind(fd, $0, $1) }) == 0, chmod(path, 0o600) == 0, listen(fd, 4) == 0 else {
            NSLog("phone agent: socket failed (\(errno))"); close(fd); return false
        }
        _ = fcntl(fd, F_SETFL, O_NONBLOCK)
        listenFd = fd
        let s = DispatchSource.makeReadSource(fileDescriptor: fd, queue: q)
        s.setEventHandler { [weak self] in self?.accept() }
        s.resume()
        source = s
        return true
    }

    private func accept() {
        let fd = Darwin.accept(listenFd, nil, nil)
        guard fd >= 0 else { return }
        var uid = uid_t.max, gid = gid_t.max
        guard getpeereid(fd, &uid, &gid) == 0, uid == getuid(), conns.count < Self.maxConnections else { close(fd); return }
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
            if starting === c || (owner === c && starting == nil) { forward("agent.stop", [:], 10) { _ in } }
            if starting === c { starting = nil }
            if owner === c { owner = nil }
            c.write.lock(); c.open = false; close(c.fd); c.write.unlock()
        }
    }

    private func send(_ c: Conn, _ o: [String: Any]) {
        guard var d = try? JSONSerialization.data(withJSONObject: o) else { return }
        d.append(10)
        DispatchQueue.global().async {
            c.write.lock(); defer { c.write.unlock() }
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

    /// On q.
    private func handle(_ c: Conn, _ line: Data) {
        guard let o = (try? JSONSerialization.jsonObject(with: line)) as? [String: Any], let id = o["id"] as? Int, let op = o["op"] as? String else {
            send(c, ["id": 0, "ok": false, "message": "Bad request."]); return
        }
        func no(_ m: String) { send(c, ["id": id, "ok": false, "message": m]) }
        let now = Date()
        if op != "stop" {   // stopping always gets through
            c.tokens = min(Self.burst, c.tokens + now.timeIntervalSince(c.at) * Self.perSecond); c.at = now
            guard c.tokens >= 1 else { no("Too many requests. Slow down."); return }
            c.tokens -= 1
        }
        guard let p = Self.params(op, o["p"] as? [String: Any] ?? [:]) else { no("Unknown operation or wrong parameters."); return }
        if op == "stop" {
            guard starting === c || (owner === c && starting == nil) else { send(c, ["id": id, "ok": true, "data": ["stopped": false]]); return }
        } else {
            guard !c.pending else { no("One action at a time. Wait for the last one."); return }
            guard starting == nil else { no("Another agent is asking to use the phone. Try again later."); return }
            if op == "start" { starting = c } else if owner !== c { no("No active phone session. Start one first; it needs a yes on the phone."); return }
            c.pending = true
        }
        forward("agent." + op, p, Self.timeout) { [weak self] r in
            guard let self else { return }
            self.q.async {
                if op != "stop" { c.pending = false }
                let mine = op == "start" && self.starting === c   // not hung up or stopped meanwhile
                if mine { self.starting = nil }
                switch r {
                case .success(let d):
                    if mine { self.owner = c }
                    if op == "stop", self.owner === c { self.owner = nil }
                    self.send(c, ["id": id, "ok": true, "data": d])
                case .failure(let e):
                    // an older PhoneCast on the phone doesn't know these requests
                    self.send(c, ["id": id, "ok": false, "message": e.message.hasPrefix("unknown request") ? "PhoneCast on the phone is too old for this. Update it first." : e.message])
                }
            }
        }
    }
}
