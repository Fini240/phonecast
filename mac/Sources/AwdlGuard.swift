import AppKit

/// Wi-Fi lag spikes on the Mac: AWDL (the radio behind AirDrop, Universal Control, Sidecar and AirPlay to the Mac)
/// keeps leaving the home network's channel for a moment, and every packet waits for it. Measured 29.11.2026:
/// round trip 3 ms, but a 40–115 ms spike every half second, and ~5 % of the PC's mouse moves arrived ~80 ms late.
///
/// Opt-in: while the PC is connected for shared keyboard & mouse, awdl0 is switched off (macOS switches it back on
/// whenever something asks for it, so it is checked every few seconds) and back on when the PC goes, the option is
/// turned off or PhoneCast quits. Like LidAwake, a one-line sudoers rule allows exactly `ifconfig awdl0 down|up`.
final class AwdlGuard: ObservableObject {
    static let shared = AwdlGuard()
    static let rulePath = "/etc/sudoers.d/phonecast-awdl"
    private static let ifconfig = "/sbin/ifconfig"

    var enabled: Bool {
        get { UserDefaults.standard.bool(forKey: "awdlGuard") }
        set {
            UserDefaults.standard.set(newValue, forKey: "awdlGuard")
            if newValue && !ready { installRule() }
            update()
            objectWillChange.send()
        }
    }
    @Published private(set) var ready = FileManager.default.fileExists(atPath: AwdlGuard.rulePath)
    @Published private(set) var lastNote = ""
    private var wanted = false          // the PC is connected
    private var timer: Timer?
    private var owned: Bool {           // we switched it off (survives a crash: switched back on at the next launch)
        get { UserDefaults.standard.bool(forKey: "awdlOwned") }
        set { UserDefaults.standard.set(newValue, forKey: "awdlOwned") }
    }

    /// At launch: a previous run that crashed may have left AWDL off.
    func start() { if owned { set(up: true) } }

    /// Desk: the PC connected or went away (main thread).
    func peer(connected: Bool) { wanted = connected; update() }

    private func update() {
        let active = enabled && ready && wanted
        if active {
            set(up: false)
            if timer == nil {
                timer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in
                    guard let self else { return }
                    if Self.isUp() { self.set(up: false) }
                }
            }
        } else {
            timer?.invalidate(); timer = nil
            if owned { set(up: true) }
        }
    }

    func stopOnQuit() { timer?.invalidate(); timer = nil; if owned { set(up: true) } }

    static func isUp() -> Bool { LidAwake.run(ifconfig, ["awdl0"]).out.contains("status: active") }

    private func set(up: Bool) {
        DispatchQueue.global(qos: .utility).async {
            let r = LidAwake.run("/usr/bin/sudo", ["-n", Self.ifconfig, "awdl0", up ? "up" : "down"])
            DispatchQueue.main.async {
                if r.status == 0 {
                    if !up && !self.owned { dlog("desk: AWDL off while the PC is connected"); self.startWatchdog() }
                    if up && self.owned { dlog("desk: AWDL back on"); self.watchdog?.terminate(); self.watchdog = nil }
                    self.owned = !up
                }
                else { self.lastNote = r.out.trimmingCharacters(in: .whitespacesAndNewlines) }
            }
        }
    }

    /// A detached shell that switches AWDL back on once PhoneCast's process is gone (crash, force quit, update).
    private var watchdog: Process?
    private func startWatchdog() {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/sh")
        p.arguments = ["-c", "while /bin/kill -0 \(getpid()) 2>/dev/null; do /bin/sleep 5; done; /usr/bin/sudo -n \(Self.ifconfig) awdl0 up"]
        p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice
        try? p.run()
        watchdog = p
    }

    // MARK: the sudoers rule (same way as LidAwake)

    private var installing = false
    private func installRule() {
        guard !installing else { return }
        let user = NSUserName()
        guard user.range(of: #"^[A-Za-z0-9._-]+$"#, options: .regularExpression) != nil else { return }
        let rule = "\(user) ALL=(root) NOPASSWD: \(Self.ifconfig) awdl0 down, \(Self.ifconfig) awdl0 up\n"
        let tmp = NSTemporaryDirectory() + "phonecast-awdl.\(getpid())"
        do { try rule.write(toFile: tmp, atomically: true, encoding: .utf8) } catch { lastNote = error.localizedDescription; return }
        let sh = "/usr/sbin/visudo -cf '\(tmp)' && /usr/bin/install -m 0440 -o root -g wheel '\(tmp)' '\(Self.rulePath)'"
        installing = true
        NSApp.activate(ignoringOtherApps: true)
        DispatchQueue.global().async {
            let prompt = "PhoneCast wants to stop Wi-Fi lag spikes while the PC shares its keyboard and mouse. This allows it to switch AWDL (AirDrop's radio) off and on, nothing else."
            let r = LidAwake.run("/usr/bin/osascript", ["-e", "do shell script \"\(sh)\" with prompt \"\(prompt)\" with administrator privileges"])
            DispatchQueue.main.async {
                try? FileManager.default.removeItem(atPath: tmp)
                self.installing = false
                self.ready = FileManager.default.fileExists(atPath: Self.rulePath)
                if !self.ready {
                    self.lastNote = r.out.contains("-128") ? tr("Setup was cancelled.") : tr("Setup failed.")
                    UserDefaults.standard.set(false, forKey: "awdlGuard")
                }
                self.update(); self.objectWillChange.send()
            }
        }
    }

    func removeRule() {
        UserDefaults.standard.set(false, forKey: "awdlGuard"); update()
        DispatchQueue.global().async {
            _ = LidAwake.run("/usr/bin/osascript", ["-e", "do shell script \"/bin/rm -f '\(Self.rulePath)'\" with prompt \"PhoneCast removes its AWDL permission.\" with administrator privileges"])
            DispatchQueue.main.async { self.ready = FileManager.default.fileExists(atPath: Self.rulePath); self.objectWillChange.send() }
        }
    }
}
