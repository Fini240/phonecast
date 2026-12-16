import AppKit
import IOKit.ps

/// "Stay awake with lid closed": a MacBook always sleeps when its lid shuts (without an external display),
/// whatever sleep assertion an app holds. Only `pmset -a disablesleep 1` (root) stops that, so PhoneCast
/// installs a one-line sudoers rule once that allows exactly `pmset -a disablesleep 0|1`, nothing else.
///
/// Safety, because a fanless Air in a closed bag gets hot:
///  - turns itself off on battery below `minBattery` %, after the chosen time, and when the Mac gets too hot
///  - a small watchdog process turns it off if PhoneCast quits or crashes
///  - the menu bar shows ☕︎ while it's on
///  - PhoneCast only lets go of the setting (`lidAwakeOwned`, the watchdog) once `pmset -g` reads SleepDisabled 0
///    again; a failed restore is retried every 15 s and shown, at launch and quit too
final class LidAwake: ObservableObject {
    static let shared = LidAwake(system: .live)

    static let rulePath = "/etc/sudoers.d/phonecast-lidawake"
    static let pmset = "/usr/bin/pmset"
    private static let ownedKey = "lidAwakeOwned"

    /// Sleep is really disabled right now (read back from `pmset -g`).
    @Published private(set) var on = false
    /// When it switches itself off; nil = until turned off.
    @Published private(set) var until: Date?
    @Published private(set) var ready: Bool
    @Published var lastNote = ""
    /// PhoneCast switched sleep off and couldn't switch it back on yet: check() keeps trying.
    @Published private(set) var restorePending = false
    @Published var minBattery: Int {
        didSet { defaults.set(minBattery, forKey: "lidAwakeMinBattery"); check() }
    }

    /// Menu bar + phone status refresh, and a visible notice (Banners); set by the app at launch.
    var onChange: () -> Void = {}
    var alert: (_ title: String, _ text: String) -> Void = { _, _ in }

    private let sys: LidAwakeSystem
    private let defaults: UserDefaults
    private var watchdog: LidWatchdog?
    private var timer: Timer?
    private var hotSince: Date?

    init(system: LidAwakeSystem, defaults: UserDefaults = .standard) {
        sys = system; self.defaults = defaults
        ready = system.ruleInstalled()
        minBattery = defaults.object(forKey: "lidAwakeMinBattery") as? Int ?? 20
    }

    private var owned: Bool {
        get { defaults.bool(forKey: Self.ownedKey) }
        set { defaults.set(newValue, forKey: Self.ownedKey) }
    }

    /// At launch: if an earlier PhoneCast run left sleep disabled (crash before the watchdog fired, or a forced quit
    /// of both), switch it back on — a new session starts with normal sleep. If that fails, ownership and a
    /// watchdog stay, and check() retries.
    func start() {
        let state = sys.readSleepDisabled()
        on = state ?? owned
        if owned {
            if state == false { owned = false } else { restoreSleep() }
        }
        timer = Timer.scheduledTimer(withTimeInterval: 15, repeats: true) { [weak self] _ in self?.check() }
    }

    // MARK: turning it on and off

    /// minutes: 0 = until turned off.
    func enable(minutes: Int, from: String = "Mac") {
        guard ready || ruleWorks() else {
            // first time: macOS asks for the password (off the main thread, so the phone link keeps running)
            installRule { [weak self] ok in if ok { self?.enable(minutes: minutes, from: from) } }
            return
        }
        if let b = sys.battery(), !b.charging, b.percent <= minBattery {
            note(tr("Not turned on: the battery is at %d %% (limit %d %%).", b.percent, minBattery)); return
        }
        until = minutes > 0 ? Date().addingTimeInterval(TimeInterval(minutes * 60)) : nil
        // owned before the switch: if pmset half-works (switched, exit code bad), the restore path still owns it
        owned = true
        startWatchdog()
        guard setPmset(true) else {
            until = nil
            // half switched (disabled but pmset complained): undo it the safe way; otherwise nothing to hold
            if sys.readSleepDisabled() != false { restoreSleep() } else { owned = false; stopWatchdog() }
            changed(); return
        }
        restorePending = false
        hotSince = nil
        note(minutes > 0 ? tr("On until %@.", Self.time(until!)) : tr("On until you turn it off."))
        NSLog("lid awake on (\(minutes) min, from \(from))")
        changed()
    }

    func disable(reason: String? = nil) {
        let was = on
        until = nil; hotSince = nil
        if restoreSleep() {
            if let reason {
                note(reason)
                if was { alert(tr("The Mac sleeps normally again"), reason) }
            } else { note("") }
        }
        changed()
    }

    /// Switches sleep back on and lets go of the setting only once `pmset -g` confirms it. On failure the setting
    /// stays owned, the watchdog stays (or is started), the note says so, and check() retries.
    @discardableResult
    private func restoreSleep() -> Bool {
        let r = sys.setSleepDisabled(false)
        let still = sys.readSleepDisabled()
        on = still ?? true
        if still == false {
            stopWatchdog()
            owned = false
            restorePending = false
            return true
        }
        owned = true
        if watchdog?.isRunning != true { startWatchdog() }
        let detail = r.out.trimmingCharacters(in: .whitespacesAndNewlines)
        let reason = still == nil && r.status == 0 ? tr("Could not read the sleep setting.") :
            (detail.isEmpty ? "pmset exit \(r.status)" : detail)
        let msg = tr("Couldn't switch sleep back on yet (%@). PhoneCast keeps trying.", reason)
        note(msg)
        if !restorePending {
            restorePending = true
            NSLog("lid awake: restore failed: \(detail) (status \(r.status))")
            alert(tr("The Mac may not sleep with the lid closed"), msg)
        }
        return false
    }

    /// The phone's Mac tab: "lidawake:off", "lidawake:<minutes>" (0 = until off).
    func action(_ arg: String) {
        if arg == "off" { disable(); return }
        enable(minutes: Int(arg) ?? 0, from: "phone")
    }

    /// Text for menus and the phone.
    var summary: String {
        guard on else { return tr("Off: the Mac sleeps when the lid closes") }
        if let until { return tr("On until %@", Self.time(until)) }
        return tr("On until you turn it off")
    }

    var statusForPhone: [String: Any] {
        var o: [String: Any] = ["on": on, "ready": ready, "min": minBattery]
        if let until { o["until"] = Int(until.timeIntervalSince1970) }
        if !lastNote.isEmpty { o["note"] = lastNote }
        return o
    }

    // MARK: safety checks (every 15 s)

    func check() {
        if restorePending {
            // an earlier switch-back failed: try again (and let go once it worked)
            if restoreSleep() { note(tr("Sleep is switched back on.")); alert(tr("The Mac sleeps normally again"), "") }
            changed(); return
        }
        let really = sys.readSleepDisabled() ?? (owned || on)
        if really != on { on = really; changed() }
        guard on else { hotSince = nil; return }
        // someone else (Terminal) turned it on: we don't own it, leave it alone apart from showing it
        guard owned else { return }
        // the watchdog died (killed, crashed) while PhoneCast still holds the setting: a crash now would leave it on
        if watchdog?.isRunning != true { startWatchdog() }
        if let until, Date() >= until { disable(reason: tr("The time you set is up.")); return }
        if let b = sys.battery(), !b.charging, b.percent <= minBattery {
            disable(reason: tr("The battery is down to %d %%.", b.percent)); return
        }
        switch sys.thermal() {
        case .critical: disable(reason: tr("The Mac got too hot.")); return
        case .serious:
            if hotSince == nil { hotSince = Date() }
            if let h = hotSince, Date().timeIntervalSince(h) > 300 { disable(reason: tr("The Mac stayed too hot for 5 minutes.")); return }
        default: hotSince = nil
        }
    }

    /// App quits normally: a few quick tries. If sleep still can't be switched back on, the watchdog stays running
    /// (it keeps retrying once PhoneCast is gone) and the setting stays owned, so the next launch retries too.
    func stopOnQuit() {
        guard owned else { return }
        for i in 0..<3 {
            if restoreSleep() { return }
            if i < 2 { sys.sleep(0.5) }
        }
        NSLog("lid awake: sleep still disabled at quit; the watchdog keeps trying")
    }

    // MARK: the sudoers rule

    private var installing = false

    private func ruleWorks() -> Bool {
        ready = sys.ruleInstalled() && sudoOK()
        return ready
    }

    /// Installs the rule once (macOS asks for the password), then calls done on the main thread.
    func installRule(done: @escaping (Bool) -> Void = { _ in }) {
        guard !installing else { return }
        guard sys.mayInstallRule else { note("rule install not allowed here"); done(false); return }   // tests
        let user = NSUserName()
        guard user.range(of: #"^[A-Za-z0-9._-]+$"#, options: .regularExpression) != nil else {
            note(tr("Can't set it up for this user name.")); done(false); return
        }
        let rule = "\(user) ALL=(root) NOPASSWD: \(Self.pmset) -a disablesleep 0, \(Self.pmset) -a disablesleep 1\n"
        let tmp = NSTemporaryDirectory() + "phonecast-lidawake.\(getpid())"
        do { try rule.write(toFile: tmp, atomically: true, encoding: .utf8) } catch { note(error.localizedDescription); done(false); return }
        let sh = "/usr/sbin/visudo -cf '\(tmp)' && /usr/bin/install -m 0440 -o root -g wheel '\(tmp)' '\(Self.rulePath)'"
        installing = true
        NSApp.activate(ignoringOtherApps: true)
        admin(sh, prompt: "PhoneCast wants to keep the Mac awake with the lid closed. This allows it to switch sleep off and on (pmset disablesleep), nothing else.") { [weak self] cancelled in
            try? FileManager.default.removeItem(atPath: tmp)
            guard let self else { return }
            self.installing = false
            let ok = self.ruleWorks()
            if !ok { self.note(cancelled ? tr("Setup was cancelled.") : tr("Setup failed.")) }
            self.changed()
            done(ok)
        }
    }

    /// Runs a shell command as root through osascript's password prompt, on a background thread.
    private func admin(_ sh: String, prompt: String, done: @escaping (_ cancelled: Bool) -> Void) {
        DispatchQueue.global().async {
            let script = "do shell script \"\(sh)\" with prompt \"\(prompt)\" with administrator privileges"
            let r = Self.run("/usr/bin/osascript", ["-e", script])
            DispatchQueue.main.async { done(r.out.contains("-128")) }   // -128 = user cancelled
        }
    }

    func removeRule() {
        disable()
        admin("/bin/rm -f '\(Self.rulePath)'", prompt: "PhoneCast removes its keep-awake permission.") { [weak self] _ in
            self?.ready = self?.sys.ruleInstalled() ?? false
            self?.changed()
        }
    }

    private func sudoOK() -> Bool { sys.sudoOK() }

    // MARK: helpers

    @discardableResult
    private func setPmset(_ disabled: Bool) -> Bool {
        let r = sys.setSleepDisabled(disabled)
        if r.status != 0 { note(tr("pmset failed: %@", r.out.trimmingCharacters(in: .whitespacesAndNewlines))); return false }
        guard let state = sys.readSleepDisabled() else { note(tr("Could not read the sleep setting.")); return false }
        on = state
        return on == disabled
    }

    /// A detached shell that turns sleep back on once PhoneCast's process is gone (crash, force quit, update).
    private func startWatchdog() {
        stopWatchdog()
        watchdog = sys.startWatchdog(getpid())
    }

    private func stopWatchdog() {
        if let w = watchdog, w.isRunning { w.terminate() }
        watchdog = nil
    }

    private func note(_ s: String) { lastNote = s }

    private func changed() {
        let f = onChange
        DispatchQueue.main.async { f() }
    }

    /// The watchdog: waits for PhoneCast (`pid`) to be gone, then switches sleep back on, retrying with a growing
    /// pause (step, 2·step, … at most 30 s) until `pmset -g` no longer shows SleepDisabled 1, at most `tries` times.
    static func watchdogScript(pid: Int32, sudo: String = "/usr/bin/sudo", pmset: String = pmset, tries: Int = 20, step: Int = 2) -> String {
        """
        while /bin/kill -0 \(pid) 2>/dev/null; do /bin/sleep 5; done
        i=0
        while [ $i -lt \(tries) ]; do
          \(sudo) -n \(pmset) -a disablesleep 0 >/dev/null 2>&1
          if state=$(\(pmset) -g) && echo "$state" | /usr/bin/grep -Eq '^[[:space:]]*SleepDisabled[[:space:]]+0[[:space:]]*$'; then exit 0; fi
          i=$((i+1)); s=$((i*\(step))); [ $s -gt 30 ] && s=30
          /bin/sleep $s
        done
        exit 1
        """
    }

    // A failed read is not confirmation that sleep has been restored.
    static func readSleepDisabled() -> Bool? {
        let r = run(pmset, ["-g"])
        return r.status == 0 ? parseSleepDisabled(r.out) : nil
    }

    static func parseSleepDisabled(_ out: String) -> Bool? {
        for line in out.split(separator: "\n") {
            let fields = line.split(whereSeparator: { $0.isWhitespace })
            guard fields.count == 2, fields[0] == "SleepDisabled" else { continue }
            if fields[1] == "1" { return true }
            if fields[1] == "0" { return false }
        }
        return nil
    }

    static func battery() -> (percent: Int, charging: Bool)? {
        guard let info = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
              let list = IOPSCopyPowerSourcesList(info)?.takeRetainedValue() as? [CFTypeRef] else { return nil }
        for src in list {
            guard let d = IOPSGetPowerSourceDescription(info, src)?.takeUnretainedValue() as? [String: Any],
                  let cur = d[kIOPSCurrentCapacityKey] as? Int, let max = d[kIOPSMaxCapacityKey] as? Int, max > 0 else { continue }
            return (cur * 100 / max, (d[kIOPSPowerSourceStateKey] as? String) == kIOPSACPowerValue)
        }
        return nil
    }

    static func time(_ d: Date) -> String {
        let f = DateFormatter(); f.dateStyle = .none; f.timeStyle = .short
        return f.string(from: d)
    }

    static func run(_ exe: String, _ args: [String]) -> (status: Int32, out: String) {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: exe); p.arguments = args
        let pipe = Pipe(); p.standardOutput = pipe; p.standardError = pipe
        do { try p.run() } catch { return (-1, error.localizedDescription) }
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        return (p.terminationStatus, String(decoding: data, as: UTF8.self))
    }
}

/// A running watchdog (a Process in the app, a stand-in in tests).
protocol LidWatchdog: AnyObject {
    var isRunning: Bool { get }
    func terminate()
}
extension Process: LidWatchdog {}

/// Everything LidAwake does to the system, so tests can fake it: they must never run the real pmset or a real
/// watchdog (that one would switch this Mac's sleep setting when the test exits).
struct LidAwakeSystem {
    var setSleepDisabled: (Bool) -> (status: Int32, out: String)
    var readSleepDisabled: () -> Bool?
    var sudoOK: () -> Bool
    /// The sudoers rule file is there.
    var ruleInstalled: () -> Bool
    /// False in tests: installRule() would show a real admin prompt and write /etc/sudoers.d.
    var mayInstallRule = true
    var startWatchdog: (_ pid: Int32) -> LidWatchdog?
    var battery: () -> (percent: Int, charging: Bool)?
    var thermal: () -> ProcessInfo.ThermalState
    var sleep: (TimeInterval) -> Void

    static let live = LidAwakeSystem(
        setSleepDisabled: { LidAwake.run("/usr/bin/sudo", ["-n", LidAwake.pmset, "-a", "disablesleep", $0 ? "1" : "0"]) },
        readSleepDisabled: { LidAwake.readSleepDisabled() },
        sudoOK: { LidAwake.run("/usr/bin/sudo", ["-n", "-l", LidAwake.pmset, "-a", "disablesleep", "1"]).status == 0 },
        ruleInstalled: { FileManager.default.fileExists(atPath: LidAwake.rulePath) },
        mayInstallRule: true,
        startWatchdog: { pid in
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/bin/sh")
            p.arguments = ["-c", LidAwake.watchdogScript(pid: pid)]
            p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice
            do { try p.run() } catch { NSLog("lid awake: watchdog didn't start: \(error)"); return nil }
            return p
        },
        battery: { LidAwake.battery() },
        thermal: { ProcessInfo.processInfo.thermalState },
        sleep: { Thread.sleep(forTimeInterval: $0) })
}
