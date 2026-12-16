import Foundation
// File transfer checks (offline): swiftc -swift-version 5 ../Sources/Transfer.swift transfer/main.swift -o transfertest
// Usage: transfertest <scratch folder>
setvbuf(stdout, nil, _IONBF, 0)
let scratch = URL(fileURLWithPath: CommandLine.arguments[1]).appendingPathComponent("transfer-\(getpid())")
let fm = FileManager.default
try? fm.removeItem(at: scratch)
try! fm.createDirectory(at: scratch, withIntermediateDirectories: true)
defer { try? fm.removeItem(at: scratch) }
var fails = 0
func check(_ ok: Bool, _ what: String) { print((ok ? "ok    " : "FAIL  ") + what); if !ok { fails += 1 } }
func folder(_ name: String) -> URL { let u = scratch.appendingPathComponent(name); try! fm.createDirectory(at: u, withIntermediateDirectories: true); return u }
func files(_ u: URL) -> [String] { ((try? fm.contentsOfDirectory(atPath: u.path)) ?? []).sorted() }

struct Boom: Error, LocalizedError { var errorDescription: String? { "disk full" } }
final class FailingSink: FileSink {
    var writes = 0; let failAt: Int; let failClose: Bool
    init(failAt: Int, failClose: Bool = false) { self.failAt = failAt; self.failClose = failClose }
    func write(_ d: Data) throws { writes += 1; if writes >= failAt { throw Boom() } }
    func close() throws { if failClose { throw Boom() } }
}

// --- receiving ---
do {   // the review's case: 3 of 100 bytes must not count as a received file (Downloads-style folder)
    let d = folder("short")
    let f = IncomingFile(name: "short.bin", size: 100, temp: false, base: d) { _ in }
    f.write(Data([1, 2, 3]))
    let r = f.finish()
    check(r == .failure(.short(got: 3, size: 100)), "3 of 100 bytes -> failure \(r)")
    check(files(d).isEmpty, "partial file deleted from the Downloads folder")
}
do {
    let d = folder("exact")
    let f = IncomingFile(name: "a.bin", size: 6, temp: false, base: d) { _ in }
    check(f.write(Data([1, 2, 3])) && f.write(Data([4, 5, 6])), "writes accepted")
    if case .success(let u) = f.finish() { check((try? Data(contentsOf: u)) == Data([1, 2, 3, 4, 5, 6]), "exact size -> file with the right bytes") }
    else { check(false, "exact size -> success") }
}
do {
    let d = folder("long")
    let f = IncomingFile(name: "a.bin", size: 4, temp: false, base: d) { _ in }
    f.write(Data([1, 2, 3]))
    check(!f.write(Data([4, 5])), "bytes beyond the size are refused")
    check(f.finish() == .failure(.long(got: 5, size: 4)), "... and the file fails")
    check(files(d).isEmpty, "... and is deleted")
}
do {
    let d = folder("writeerr")
    let f = IncomingFile(name: "a.bin", size: 10, temp: false, base: d, sink: { _ in FailingSink(failAt: 2) }) { _ in }
    check(f.write(Data([1, 2])), "first write ok")
    check(!f.write(Data([3, 4])), "write error is reported (not try?)")
    check(!f.write(Data([5, 6])), "later writes refused")
    check(f.finish() == .failure(.write("disk full")), "write error -> failure")
    check(files(d).isEmpty, "partial file deleted")
}
do {
    let d = folder("closeerr")
    let f = IncomingFile(name: "a.bin", size: 2, temp: false, base: d, sink: { _ in FailingSink(failAt: 99, failClose: true) }) { _ in }
    f.write(Data([1, 2]))
    check(f.finish() == .failure(.close("disk full")), "close error -> failure")
    check(files(d).isEmpty, "file deleted after a close error")
}
do {
    let d = folder("temp")
    let f = IncomingFile(name: "p.jpg", size: 10, temp: true, base: d) { _ in }
    f.write(Data([1]))
    check(files(d).count == 1, "temp file gets its own folder")
    f.abort()
    check(files(d).isEmpty, "abort removes the temp folder")
    check(f.finish() == .failure(.cancelled), "finish after abort fails")
}
do {
    let t0 = Date()
    let f = IncomingFile(name: "i.bin", size: 10, temp: true, base: folder("idle"), now: t0) { _ in }
    check(!f.isIdle(now: t0.addingTimeInterval(59)), "not idle after 59 s")
    f.write(Data([1]), now: t0.addingTimeInterval(50))
    check(!f.isIdle(now: t0.addingTimeInterval(100)), "data resets the idle clock")
    check(f.isIdle(now: t0.addingTimeInterval(111)), "idle 61 s after the last data")
    f.abort(.idle)
    check(f.finish() == .failure(.idle), "idle abort -> failure")
}
do {
    let d = folder("unknown")
    let f = IncomingFile(name: "u.bin", size: -1, temp: false, base: d) { _ in }
    f.write(Data(repeating: 7, count: 5))
    if case .success = f.finish() { check(true, "unknown size (-1) still accepted") } else { check(false, "unknown size accepted") }
}
do {
    let d = folder("dup")
    try! Data([0]).write(to: d.appendingPathComponent("x.txt"))
    let f = IncomingFile(name: "x.txt", size: 1, temp: false, base: d) { _ in }
    check(f.url.lastPathComponent == "x 2.txt", "existing name gets ' 2'")
    f.abort()
    check(files(d) == ["x.txt"], "abort only removes its own file, not the existing one")
}

// --- sending ---
func reader(_ data: Data, failAfter: Int? = nil) -> (Int) throws -> Data? {
    var pos = 0, calls = 0
    return { n in
        calls += 1
        if let f = failAfter, calls > f { throw Boom() }
        let end = min(pos + n, data.count); defer { pos = end }
        return pos < data.count ? data.subdata(in: pos..<end) : Data()
    }
}
let ten = Data(repeating: 1, count: 10)
var out = Data()
check(FileStreamer.stream(size: 10, chunk: 4, read: reader(ten), send: { out.append($0); return true }) == .complete(sent: 10) && out == ten,
      "whole file sent")
check(FileStreamer.stream(size: 10, chunk: 4, read: reader(ten, failAfter: 1), send: { _ in true }) == .readError("disk full", sent: 4),
      "read error is not EOF")
check(FileStreamer.stream(size: 20, chunk: 4, read: reader(ten), send: { _ in true }) == .sizeMismatch(sent: 10, size: 20),
      "file shorter than announced -> mismatch")
check(FileStreamer.stream(size: 6, chunk: 4, read: reader(ten), send: { _ in true }) == .sizeMismatch(sent: 8, size: 6),
      "file longer than announced -> mismatch before sending extra bytes")
var n = 0
check(FileStreamer.stream(size: 10, chunk: 4, read: reader(ten), send: { _ in n += 1; return n < 2 }) == .stopped(sent: 4),
      "send returning false stops")
check(FileStreamer.stream(size: -1, chunk: 4, read: reader(ten), send: { _ in true }) == .complete(sent: 10), "unknown size")

// --- acks ---
let acks = SendAcks()
acks.register(7)
DispatchQueue.global().asyncAfter(deadline: .now() + 0.1) { acks.deliver(FileWire.parseResult(FileWire.result(id: 7, ok: true, got: 10))!) }
check(acks.wait(7, timeout: 2) == .result(FileResult(id: 7, ok: true, got: 10, error: nil)), "FILE_RESULT wakes the sender")
acks.remove(7)
acks.register(8)
DispatchQueue.global().asyncAfter(deadline: .now() + 0.1) { acks.stop(8) }
check(acks.wait(8, timeout: 2) == .stopped && acks.isStopped(8), "FILE_STOP wakes the sender")
acks.register(10)
acks.stop(10)
DispatchQueue.global().asyncAfter(deadline: .now() + 0.2) { acks.deliver(FileResult(id: 10, ok: false, got: 4, error: "storage full")) }
check(acks.resultAfterStop(10, grace: 2)?.error == "storage full", "STOP then RESULT: the phone's reason is kept")
acks.register(11); acks.stop(11)
check(acks.resultAfterStop(11, grace: 0.2) == nil, "STOP without RESULT: grace runs out")
acks.remove(11)
acks.stop(10); acks.remove(10); acks.stop(10)
check(!acks.deliver(FileResult(id: 10, ok: true, got: 0, error: nil)), "STOP/RESULT for a finished id are ignored")
acks.register(9)
check(acks.wait(9, timeout: 0.2) == .timedOut, "no answer -> timeout")
acks.stopAll()
check(acks.isStopped(9), "link gone stops everyone")
check(!acks.deliver(FileResult(id: 1234, ok: true, got: 0, error: nil)), "result for an unknown id is ignored")
check(FileWire.id(FileWire.idData(0xA1B2C3D4)) == 0xA1B2C3D4, "id round trip")
check(FileWire.id(Data([0, 0, 0, 5, 9, 9]).dropFirst(0)) == 5 && FileWire.id(Data([1, 0, 0, 0, 5]).dropFirst()) == 5, "id from a slice")
let r = FileWire.parseResult(FileWire.result(id: 3, ok: false, got: 2, error: "x"))
check(r == FileResult(id: 3, ok: false, got: 2, error: "x"), "result json round trip")

// --- zip temp ---
let tmpBase = folder("tmpbase")
let src = folder("Project")
try! Data("hi".utf8).write(to: src.appendingPathComponent("a.txt"))
let z1 = try! TransferTemp.zipFolder(base: tmpBase), z2 = try! TransferTemp.zipFolder(base: tmpBase)
check(z1 != z2, "one folder per transfer")
let zip1 = TransferTemp.zip(src, into: z1), zip2 = TransferTemp.zip(src, into: z2)
check(zip1?.lastPathComponent == "Project.zip" && zip2?.lastPathComponent == "Project.zip" && zip1 != zip2, "same folder name, separate zips")
check(TransferTemp.zip(scratch.appendingPathComponent("missing"), into: z1) == nil, "ditto failure -> nil")
try! fm.createDirectory(at: tmpBase.appendingPathComponent("PhoneCast-AB12CD34"), withIntermediateDirectories: true)
check(TransferTemp.cleanStaleZips(base: tmpBase) == 2, "launch cleanup removes zip folders")
check(files(tmpBase) == ["PhoneCast-AB12CD34"], "... and nothing else")

print(fails == 0 ? "ALL PASSED" : "\(fails) FAILED")
exit(fails == 0 ? 0 : 1)
