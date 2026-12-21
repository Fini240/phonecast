// From mac/: sed -n '/PURE-BEGIN/,/PURE-END/p' Sources/Handoff.swift | cat <(echo 'import Foundation') - > /tmp/HandoffRules.swift
//            swiftc /tmp/HandoffRules.swift Tests/handoff/main.swift -o /tmp/handofftest && /tmp/handofftest
import Foundation
var bad = 0
func check(_ c: Bool, _ m: String) { print((c ? "ok    " : "FAIL  ") + m); if !c { bad += 1 } }
typealias R = HandoffRules
check(R.page(fromScript: "https://a.de/x?y=1\nnormal\nTitel")! == R.Page(url: "https://a.de/x?y=1", title: "Titel"), "a normal tab")
check(R.page(fromScript: "https://a.de\nincognito\nx") == nil, "a private window is never offered")
check(R.page(fromScript: "https://a.de\nx") == nil, "a missing mode is never offered")
check(R.page(fromScript: "https://a.de\nnormal\n")!.title == "", "an empty title is fine")
check(R.page(fromScript: "https://a.de\nnormal\nnormal\nincognito")!.title == "normal incognito", "a line break in the title can't change the mode")
for u in ["file:///etc/passwd", "chrome://settings", "javascript:alert(1)", "about:blank", "", "https://user:pw@a.de", "http://localhost:3000",
          "http://127.0.0.1:8790/", "http://[::1]/", "http://app.localhost", "intent://x"] { check(!R.offerable(u), "refused: \(u)") }
for u in ["https://a.de", "http://192.168.178.42/ui", "https://de.wikipedia.org/wiki/M%C3%B6hnesee#Lage"] { check(R.offerable(u), "offered: \(u)") }
let now = Date()
check(R.fresh(lastUsed: now.addingTimeInterval(-60), now: now), "browser used a minute ago")
check(R.fresh(lastUsed: now.addingTimeInterval(-16 * 60), now: now), "page left open while working in another app for 16 minutes")
check(!R.fresh(lastUsed: now.addingTimeInterval(-3 * 3600), now: now), "browser used three hours ago")
check(!R.fresh(lastUsed: nil, now: now), "no browser used")
print(bad == 0 ? "ALL PASSED" : "\(bad) FAILED"); exit(bad == 0 ? 0 : 1)
