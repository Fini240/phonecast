// swiftc Sources/Outbox.swift Tests/outbox/main.swift -o /tmp/outbox-test && /tmp/outbox-test
import Foundation
func check(_ c: Bool, _ m: String) { if !c { print("FAIL: " + m); exit(1) } }
let d = FileManager.default.temporaryDirectory.appendingPathComponent("outbox-" + UUID().uuidString)
try! FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
defer { try? FileManager.default.removeItem(at: d) }
let a = d.appendingPathComponent("a.txt"), b = d.appendingPathComponent("b.txt")
try! "hi".write(to: a, atomically: true, encoding: .utf8); try! "yo".write(to: b, atomically: true, encoding: .utf8)
let link = d.appendingPathComponent("l"); try! FileManager.default.createSymbolicLink(at: link, withDestinationURL: a)
let o = Outbox()
check(o.add([a, b, a, d, link], for: "P1") == 2, "regular files only, no dupes")
check(o.take(for: "P2").isEmpty && o.count == 2, "other phone gets nothing and doesn't clear")
try! "changed!".write(to: b, atomically: true, encoding: .utf8)
check(o.take(for: "P1").map { $0.lastPathComponent } == ["a.txt"], "changed file dropped")
check(o.count == 0 && o.owner == nil, "emptied")
o.add([a], for: "P1"); o.add([b], for: "P2")
check(o.owner == "P2" && o.count == 1 && o.take(for: "P1").isEmpty, "never mixes phones")
o.add([a], for: "P2"); o.cancel(); check(o.count == 0, "cancel")
print("ok")
