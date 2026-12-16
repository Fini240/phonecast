import Foundation
// LidAwake with a fake pmset and fake watchdog: never touches this Mac's sleep setting.
// swiftc -swift-version 5 -framework AppKit -framework IOKit ../Sources/LidAwake.swift ../Sources/L10n.swift lidawake/main.swift -o lidawaketest
// Usage: lidawaketest <scratch folder>   (the scratch folder runs the watchdog shell script against a fake sudo/pmset)
setvbuf(stdout, nil, _IONBF, 0)
var fails = 0
func check(_ ok: Bool, _ what: String) { print((ok ? "ok    " : "FAIL  ") + what); if !ok { fails += 1 } }

final class FakeDog: LidWatchdog {
    var isRunning = true
    func terminate() { isRunning = false }
}

/// The pretend Mac: `disabled` is what `pmset -g` reads; `failRestore` makes `disablesleep 0` not stick.
final class FakeMac {
    var disabled = false
    var unreadable = false
    var failRestore = false
    var calls: [Bool] = []
    var dogs: [FakeDog] = []
    var alerts: [String] = []
    var sleeps = 0
    var system: LidAwakeSystem {
        LidAwakeSystem(
            setSleepDisabled: { [unowned self] v in
                calls.append(v)
                if v { disabled = true; return (0, "") }
                if failRestore { return (1, "sudo: a password is required") }
                disabled = false; return (0, "")
            },
            readSleepDisabled: { [unowned self] in unreadable ? nil : disabled },
            sudoOK: { true },
            ruleInstalled: { true },
            mayInstallRule: false,
            startWatchdog: { [unowned self] _ in let d = FakeDog(); dogs.append(d); return d },
            battery: { (90, true) },
            thermal: { .nominal },
            sleep: { [unowned self] _ in sleeps += 1 })
    }
    var running: Int { dogs.filter(\.isRunning).count }
}

func fresh() -> (LidAwake, FakeMac, UserDefaults) {
    let suite = "phonecast.lidawake.test.\(UUID().uuidString)"
    let d = UserDefaults(suiteName: suite)!
    d.removePersistentDomain(forName: suite)
    let mac = FakeMac()
    let la = LidAwake(system: mac.system, defaults: d)
    la.alert = { t, _ in mac.alerts.append(t) }
    return (la, mac, d)
}

// 0. hermetic: the rule state comes from the fake, and installing it is refused (no admin prompt, no /etc write)
do {
    let (la, mac, _) = fresh()
    check(la.ready, "rule state from the fake system, not /etc/sudoers.d")
    var sys = mac.system; sys.ruleInstalled = { false }; sys.sudoOK = { false }
    let la2 = LidAwake(system: sys, defaults: UserDefaults(suiteName: "phonecast.lidawake.test.norule")!)
    var installed: Bool?
    la2.installRule { installed = $0 }
    la2.enable(minutes: 0)
    check(installed == false && !la2.on && mac.calls.isEmpty, "no rule: install refused in tests, nothing switched")
    UserDefaults().removePersistentDomain(forName: "phonecast.lidawake.test.norule")
}
// 1. normal on/off
do {
    let (la, mac, d) = fresh()
    la.enable(minutes: 0)
    check(la.on && d.bool(forKey: "lidAwakeOwned") && mac.running == 1, "enable: on, owned, watchdog running")
    la.disable()
    check(!la.on && !d.bool(forKey: "lidAwakeOwned") && mac.running == 0 && !la.restorePending, "disable: off, not owned, watchdog stopped")
}
// 2. failing restore keeps ownership + watchdog, later success lets go
do {
    let (la, mac, d) = fresh()
    la.enable(minutes: 0)
    mac.failRestore = true
    la.disable()
    check(mac.disabled && la.on, "restore failed: sleep still disabled")
    check(d.bool(forKey: "lidAwakeOwned"), "... still owned")
    check(mac.running == 1, "... watchdog kept running")
    check(la.restorePending && !la.lastNote.isEmpty, "... restore pending, note set: \(la.lastNote)")
    check(mac.alerts.count == 1, "... surfaced once (banner)")
    la.check()
    check(la.restorePending && mac.alerts.count == 1 && mac.calls.filter { !$0 }.count == 2, "check() retries, no second banner")
    mac.dogs.forEach { $0.isRunning = false }   // the watchdog died meanwhile
    la.check()
    check(mac.running == 1, "check() restarts a dead watchdog while the restore is pending")
    mac.failRestore = false
    la.check()
    check(!mac.disabled && !la.on && !la.restorePending, "later success: sleep back on")
    check(!d.bool(forKey: "lidAwakeOwned") && mac.running == 0, "... ownership cleared, watchdog stopped")
}
// 3. watchdog died during a normal owned session
do {
    let (la, mac, _) = fresh()
    la.enable(minutes: 0)
    mac.dogs[0].isRunning = false
    la.check()
    check(mac.running == 1 && mac.dogs.count == 2, "check() restarts the watchdog while PhoneCast owns the setting")
    la.disable()
}
// 4. startup leftovers
do {
    let (la, mac, d) = fresh()
    d.set(true, forKey: "lidAwakeOwned"); mac.disabled = true
    la.start()
    check(!mac.disabled && !d.bool(forKey: "lidAwakeOwned") && mac.running == 0, "startup: leftover restored and released")
}
do {
    let (la, mac, d) = fresh()
    d.set(true, forKey: "lidAwakeOwned"); mac.disabled = true; mac.failRestore = true
    la.start()
    check(mac.disabled && d.bool(forKey: "lidAwakeOwned") && la.restorePending, "startup: failed restore stays owned + pending")
    check(mac.running == 1 && mac.alerts.count == 1, "... watchdog started, surfaced")
    mac.failRestore = false
    la.check()
    check(!mac.disabled && !d.bool(forKey: "lidAwakeOwned") && mac.running == 0, "... next check() restores it")
}
do {
    let (la, mac, d) = fresh()
    d.set(true, forKey: "lidAwakeOwned"); mac.disabled = false
    la.start()
    check(!d.bool(forKey: "lidAwakeOwned") && mac.calls.isEmpty, "startup: already restored (watchdog did it) -> just released")
}
do {
    let (la, mac, _) = fresh()
    mac.disabled = true   // someone else (Terminal) disabled sleep: not ours
    la.start(); la.check()
    check(mac.disabled && mac.calls.isEmpty && mac.running == 0, "not owned: left alone")
}
// 5. quit
do {
    let (la, mac, d) = fresh()
    la.enable(minutes: 0)
    la.stopOnQuit()
    check(!mac.disabled && !d.bool(forKey: "lidAwakeOwned") && mac.running == 0, "quit: restored, released")
}
do {
    let (la, mac, d) = fresh()
    la.enable(minutes: 0)
    mac.failRestore = true
    la.stopOnQuit()
    check(mac.calls.filter { !$0 }.count == 3 && mac.sleeps == 2, "quit failure: retried 3 times synchronously")
    check(mac.running == 1 && d.bool(forKey: "lidAwakeOwned"), "... watchdog left running, still owned (next launch retries)")
    check(mac.alerts.count == 1 && la.restorePending, "... surfaced")
}
// 6. enable that half-works: pmset says error but sleep is disabled -> undone the safe way
do {
    let (la, mac, d) = fresh()
    var sys = mac.system
    sys.setSleepDisabled = { v in mac.calls.append(v); mac.disabled = v; return v ? (1, "weird") : (0, "") }
    let la2 = LidAwake(system: sys, defaults: d)
    la2.enable(minutes: 0)
    check(!mac.disabled && !d.bool(forKey: "lidAwakeOwned") && mac.running == 0, "half-failed enable is undone and released")
    _ = la
}
check(LidAwake.parseSleepDisabled(" SleepDisabled 1") == true && LidAwake.parseSleepDisabled(" SleepDisabled 0") == false
      && LidAwake.parseSleepDisabled("no such line") == nil && LidAwake.parseSleepDisabled("SleepDisabled ?") == nil, "pmset -g parsing")
do {
    let (la, mac, d) = fresh()
    la.enable(minutes: 5)
    mac.unreadable = true
    la.disable()
    check(la.restorePending && d.bool(forKey: "lidAwakeOwned") && mac.running == 1, "unknown state retains recovery")
    mac.unreadable = false
    la.check()
    check(!la.restorePending && mac.running == 0, "confirmed restore releases watchdog")
}
let broken = LidAwake.watchdogScript(pid: 99999999, sudo: "/usr/bin/false", pmset: "/usr/bin/false", tries: 2, step: 0)
check(LidAwake.run("/bin/sh", ["-c", broken]).status == 1, "failed status read is not success")


// 7. the watchdog shell script, against a fake sudo + pmset (state in files), with a pid that's already gone
let dir = URL(fileURLWithPath: CommandLine.arguments[1]).appendingPathComponent("lidawake-\(getpid())")
let fm = FileManager.default
try? fm.removeItem(at: dir); try! fm.createDirectory(at: dir, withIntermediateDirectories: true)
defer { try? fm.removeItem(at: dir) }
func script(_ name: String, _ body: String) -> String {
    let p = dir.appendingPathComponent(name).path
    try! body.write(toFile: p, atomically: true, encoding: .utf8)
    chmod(p, 0o755); return p
}
let fakeSudo = script("sudo", "#!/bin/sh\n[ \"$1\" = \"-n\" ] && shift\nexec \"$@\"\n")
let fakePmset = script("pmset", """
#!/bin/sh
d=$(dirname "$0")
if [ "$1" = "-g" ]; then printf ' SleepDisabled\\t\\t%s\\n hibernatemode 3\\n' "$(cat "$d/state")"; exit 0; fi
n=$(( $(cat "$d/calls") + 1 )); echo $n > "$d/calls"
[ $n -ge "$(cat "$d/okafter")" ] && echo 0 > "$d/state"
exit 0

""")
func runDog(okAfter: Int, tries: Int) -> (status: Int32, calls: Int, state: String) {
    try! "1".write(to: dir.appendingPathComponent("state"), atomically: true, encoding: .utf8)
    try! "0".write(to: dir.appendingPathComponent("calls"), atomically: true, encoding: .utf8)
    try! "\(okAfter)".write(to: dir.appendingPathComponent("okafter"), atomically: true, encoding: .utf8)
    let dead = Process(); dead.executableURL = URL(fileURLWithPath: "/usr/bin/true"); try! dead.run(); dead.waitUntilExit()
    let sh = LidAwake.watchdogScript(pid: dead.processIdentifier, sudo: fakeSudo, pmset: fakePmset, tries: tries, step: 0)
    check(!sh.contains("/usr/bin/sudo") && !sh.contains("/usr/bin/pmset"), "test script uses only the fakes")
    let r = LidAwake.run("/bin/sh", ["-c", sh])
    func read(_ n: String) -> String { (try? String(contentsOf: dir.appendingPathComponent(n), encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "" }
    return (r.status, Int(read("calls")) ?? -1, read("state"))
}
let a = runDog(okAfter: 3, tries: 20)
check(a.status == 0 && a.calls == 3 && a.state == "0", "watchdog retries until pmset -g reads 0 (3 tries): \(a)")
let b = runDog(okAfter: 99, tries: 4)
check(b.status == 1 && b.calls == 4 && b.state == "1", "watchdog gives up after the bounded tries: \(b)")
check(LidAwake.watchdogScript(pid: 1).contains("/usr/bin/sudo -n /usr/bin/pmset -a disablesleep 0"), "real script runs the sudoers-allowed command")

print(fails == 0 ? "ALL PASSED" : "\(fails) FAILED")
exit(fails == 0 ? 0 : 1)
