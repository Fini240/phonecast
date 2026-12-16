import Foundation
// Photo cache disk limit (offline): swiftc -swift-version 5 ../Sources/DiskLRU.swift ../Sources/Transfer.swift photocache/main.swift -o photocachetest
// Usage: photocachetest <scratch folder>
setvbuf(stdout, nil, _IONBF, 0)
let root = URL(fileURLWithPath: CommandLine.arguments[1]).appendingPathComponent("photocache-\(getpid())")
let fm = FileManager.default
try? fm.removeItem(at: root)
defer { try? fm.removeItem(at: root) }
var fails = 0
func check(_ ok: Bool, _ what: String) { print((ok ? "ok    " : "FAIL  ") + what); if !ok { fails += 1 } }
func names(_ u: URL) -> [String] { ((try? fm.contentsOfDirectory(atPath: u.path)) ?? []).sorted() }

// leftovers from an earlier run: a finished file and a half-written one
let dir = root.appendingPathComponent("PhoneCast-PhotoCache")
try! fm.createDirectory(at: dir.appendingPathComponent("PhoneCast-OLD00001"), withIntermediateDirectories: true)
try! Data(count: 50).write(to: dir.appendingPathComponent("PhoneCast-OLD00001/old.jpg"))
try! Data(count: 7).write(to: dir.appendingPathComponent("partial.heic"))
let c = DiskLRU(dir: dir, limit: 100)
c.reset()
check(names(dir).isEmpty && fm.fileExists(atPath: dir.path), "launch: orphaned and partial files removed")

/// A download the way Hub stores it: IncomingFile in a temp subfolder of the cache folder.
func download(_ name: String, _ bytes: Int) -> URL {
    let f = IncomingFile(name: name, size: Int64(bytes), temp: true, base: dir) { _ in }
    f.write(Data(count: bytes))
    guard case .success(let u) = f.finish() else { fatalError("download failed") }
    return u
}
let t0 = Date()
let a = download("a.jpg", 40), b = download("b.jpg", 40)
c.add("A", a, now: t0); c.add("B", b, now: t0.addingTimeInterval(1))
check(c.totalBytes == 80 && names(dir).count == 2, "two files, 80 bytes")
_ = c.url("A", now: t0.addingTimeInterval(2))           // A used again: B is now the oldest
let evicted = c.add("C", download("c.jpg", 40), now: t0.addingTimeInterval(3))
check(evicted == ["B"], "over the limit: least recently used (B) evicted, got \(evicted)")
check(!fm.fileExists(atPath: b.path) && !fm.fileExists(atPath: b.deletingLastPathComponent().path), "... file and its folder deleted")
check(c.totalBytes == 80 && c.url("A") != nil && c.url("B") == nil, "A kept, B gone")

c.pin("A", now: t0.addingTimeInterval(10))
_ = c.url("C", now: t0.addingTimeInterval(11))
let e2 = c.add("D", download("d.jpg", 40), now: t0.addingTimeInterval(12))
check(e2 == ["C"], "a pinned file (just dragged out) is skipped, got \(e2)")
let e3 = c.add("E", download("e.jpg", 40), now: t0.addingTimeInterval(80))
check(e3 == ["A"], "pin expires after 60 s, got \(e3)")
let big = c.add("BIG", download("big.jpg", 150), now: t0.addingTimeInterval(90))
check(c.url("BIG") == nil && big == ["BIG"] && c.totalBytes == 80, "oversized background file leaves cache intact")
c.add("DRAG", download("drag.jpg", 150), pinFor: 0.05, now: Date().addingTimeInterval(3600))
check(c.url("DRAG") != nil, "oversized drag kept until handoff")
RunLoop.main.run(until: Date().addingTimeInterval(0.2))
check(c.totalBytes == 0 && c.url("DRAG") == nil, "expiry evicts without a new download")

let gone = download("x.jpg", 5)
try! fm.removeItem(at: gone)
c.add("X", gone)
check(c.url("X") == nil, "a file deleted behind the cache's back is forgotten")
let late = download("late.jpg", 5)
c.discard(late)
check(!fm.fileExists(atPath: late.path), "late arrival discarded")
let outside = root.appendingPathComponent("outside.txt")
try! Data(count: 1).write(to: outside)
c.discard(outside)
check(fm.fileExists(atPath: outside.path), "never deletes outside its folder")
c.remove("BIG")
check(names(dir).isEmpty && c.totalBytes == 0, "remove deletes")

print(fails == 0 ? "ALL PASSED" : "\(fails) FAILED")
exit(fails == 0 ? 0 : 1)
