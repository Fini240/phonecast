import AppKit

/// Wi-Fi lag spikes on the Mac: AWDL (the radio behind AirDrop, Universal Control, Sidecar and AirPlay to the Mac)
/// keeps leaving the home network's channel for a moment, and every packet waits for it. Measured 29.11.2026:
/// round trip 3 ms, but a 40–115 ms spike every half second, and ~5 % of the PC's mouse moves arrived ~80 ms late.
/// 30.12.2026 in GeForce NOW: ~55 ms every 5.2 s and lost frames; with AWDL off 0 of 125 pings above 20 ms.
///
/// Opt-in. awdl0 is off while there is a reason: the PC is connected for shared keyboard & mouse, a game is open
/// (GameWatch), or the button was pressed. macOS switches it back on whenever something asks for it, so it is checked
/// every few seconds. It goes back on when the last reason ends or PhoneCast quits. Like LidAwake, a one-line sudoers
/// rule allows exactly `ifconfig awdl0 down|up`.
///
/// Everything here runs on the main thread except the commands, which run one at a time: when one is done, step()
/// compares again with what is wanted, so a quick on/off can't end the wrong way round.
final class AwdlGuard: ObservableObject {
    static let shared = AwdlGuard(system: .live, defaults: .standard)
    static let rulePath = "/etc/sudoers.d/phonecast-awdl"
    fileprivate static let ifconfig = "/sbin/ifconfig"

    @Published private(set) var ready: Bool
    @Published private(set) var lastNote = ""
    /// The button: off until switched on again (not remembered across launches).
    @Published private(set) var manual = false
    /// "Turn off" while the PC or a game asks for it: leave AWDL alone until they are gone.
    @Published private(set) var paused = false
    @Published private(set) var games: [String] = []
    private var pcConnected = false

    private let sys: AwdlSystem
    private let defaults: UserDefaults
    private let queue = DispatchQueue(label: "phonecast.awdl", qos: .utility)
    private var busy = false
    private var installing = false
    private var timer: Timer?
    private var watchdog: LidWatchdog?
    private var held = false            // switched off by this run of the app (`owned` may be left over from a crash)
    private var owned: Bool {           // we switched it off (survives a crash: put right at the next launch)
        get { defaults.bool(forKey: "awdlOwned") }
        set { defaults.set(newValue, forKey: "awdlOwned") }
    }

    init(system: AwdlSystem, defaults: UserDefaults) {
        sys = system; self.defaults = defaults
        ready = system.ruleInstalled()
    }

    /// Setting: while the PC is connected.
    var enabled: Bool {
        get { defaults.bool(forKey: "awdlGuard") }
        set { setOption("awdlGuard", newValue) }
    }
    /// Setting: while a game is open.
    var forGames: Bool {
        get { defaults.bool(forKey: "awdlGames") }
        set { setOption("awdlGames", newValue) }
    }
    private func setOption(_ key: String, _ on: Bool) {
        objectWillChange.send()
        defaults.set(on, forKey: key)
        if on { paused = false; needRule { [weak self] in self?.defaults.set(false, forKey: key) } }
        changed()
    }

    // MARK: what is wanted

    private var pcReason: Bool { enabled && pcConnected }
    private var gameReason: Bool { forGames && !games.isEmpty }
    /// AWDL is (being) kept off.
    var active: Bool { ready && (manual || (!paused && (pcReason || gameReason))) }

    var summary: String {
        if !active { return paused ? tr("Paused until the game is closed or the PC is gone") : tr("Off: AirDrop's radio can cause short lag spikes") }
        if manual { return tr("On until you turn it off") }
        if gameReason { return tr("On while %@ is open", games.joined(separator: ", ")) }
        return tr("On while the PC is connected")
    }

    /// At launch (after GameWatch is hooked up). A previous run that crashed may have left AWDL off.
    func start() {
        sys.watchGames(forGames) { [weak self] g in self?.gamesChanged(g) }
        changed()
    }
    /// Desk: the PC connected or went away.
    func peer(connected: Bool) { pcConnected = connected; changed() }
    func gamesChanged(_ g: [String]) { games = g; changed() }

    func turnOn() {
        lastNote = ""; manual = true; paused = false
        needRule { [weak self] in self?.manual = false }
        changed()
    }
    func turnOff() { manual = false; paused = pcReason || gameReason; changed() }

    private func changed() {
        sys.watchGames(forGames, nil)
        if paused && !pcReason && !gameReason { paused = false }
        step()
        if active || owned {
            if timer == nil { timer = Timer.scheduledTimer(withTimeInterval: sys.interval, repeats: true) { [weak self] _ in self?.tick() } }
        } else { timer?.invalidate(); timer = nil }
    }

    // MARK: doing it

    private func step() {
        guard !busy else { return }
        if active && !held { run(up: false) } else if !active && owned { run(up: true) }
    }

    /// macOS may have switched it back on; a failed restore is tried again.
    private func tick() {
        guard !busy else { return }
        guard active else { changed(); return }
        busy = true
        queue.async {
            let up = self.sys.isUp()
            DispatchQueue.main.async {
                self.busy = false
                if up && self.active { self.run(up: false) } else { self.changed() }
            }
        }
    }

    private func run(up: Bool) {
        busy = true
        let had = owned
        if !up {   // before the command, so a crash in between is put right as well
            owned = true
            if watchdog?.isRunning != true { watchdog = sys.startWatchdog() }
        }
        queue.async {
            let r = self.sys.set(up)
            DispatchQueue.main.async {
                self.busy = false
                if r.status == 0 {
                    self.lastNote = ""
                    if up { self.release() } else { self.held = true }
                    if up || !had { dlog("awdl: " + (up ? "back on" : "off, " + self.summary)) }
                    self.changed()
                } else {   // no step() here: the timer tries again
                    self.lastNote = r.out.trimmingCharacters(in: .whitespacesAndNewlines)
                    if !up && !had { self.release() }
                }
            }
        }
    }
    private func release() { owned = false; held = false; watchdog?.terminate(); watchdog = nil }

    /// The app is quitting: wait for a running command, then switch AWDL back on. If that fails the watchdog does it.
    func stopOnQuit() {
        timer?.invalidate(); timer = nil
        manual = false; paused = true; busy = true
        queue.sync { }
        if owned, sys.set(true).status == 0 { release() }
    }

    // MARK: the sudoers rule (same way as LidAwake)

    private func needRule(orElse undo: @escaping () -> Void) {
        guard !ready, !installing else { return }
        installing = true
        sys.installRule { [weak self] note in
            guard let self else { return }
            self.installing = false
            self.objectWillChange.send()
            self.ready = self.sys.ruleInstalled()
            if !self.ready { self.lastNote = note; undo() }
            self.changed()
        }
    }

    func removeRule() {
        objectWillChange.send()
        defaults.set(false, forKey: "awdlGuard"); defaults.set(false, forKey: "awdlGames")
        manual = false; changed()
        queue.async {   // after AWDL is back on
            self.sys.removeRule()
            DispatchQueue.main.async { self.ready = self.sys.ruleInstalled(); self.changed() }
        }
    }
}

/// What AwdlGuard does to this Mac; the tests put a pretend one in.
struct AwdlSystem {
    var set: (_ up: Bool) -> (status: Int32, out: String)
    var isUp: () -> Bool
    var ruleInstalled: () -> Bool
    var installRule: (_ done: @escaping (_ note: String) -> Void) -> Void
    var removeRule: () -> Void
    var startWatchdog: () -> LidWatchdog?
    var watchGames: (_ on: Bool, _ onChange: (([String]) -> Void)?) -> Void
    var interval: TimeInterval = 5

    static let live = AwdlSystem(
        set: { up in
            let r = LidAwake.run("/usr/bin/sudo", ["-n", AwdlGuard.ifconfig, "awdl0", up ? "up" : "down"])
            return (r.status, r.out)
        },
        isUp: { LidAwake.run(AwdlGuard.ifconfig, ["awdl0"]).out.contains("status: active") },
        ruleInstalled: { FileManager.default.fileExists(atPath: AwdlGuard.rulePath) },
        installRule: { done in
            let user = NSUserName()
            guard user.range(of: #"^[A-Za-z0-9._-]+$"#, options: .regularExpression) != nil else { DispatchQueue.main.async { done(tr("Setup failed.")) }; return }
            let rule = "\(user) ALL=(root) NOPASSWD: \(AwdlGuard.ifconfig) awdl0 down, \(AwdlGuard.ifconfig) awdl0 up\n"
            let tmp = NSTemporaryDirectory() + "phonecast-awdl.\(getpid())"
            do { try rule.write(toFile: tmp, atomically: true, encoding: .utf8) } catch { let e = error.localizedDescription; DispatchQueue.main.async { done(e) }; return }
            let sh = "/usr/sbin/visudo -cf '\(tmp)' && /usr/bin/install -m 0440 -o root -g wheel '\(tmp)' '\(AwdlGuard.rulePath)'"
            NSApp.activate(ignoringOtherApps: true)
            DispatchQueue.global().async {
                let prompt = "Pockdoor wants to stop Wi-Fi lag spikes. This allows it to switch AWDL (AirDrop's radio) off and on, nothing else."
                let r = LidAwake.run("/usr/bin/osascript", ["-e", "do shell script \"\(sh)\" with prompt \"\(prompt)\" with administrator privileges"])
                try? FileManager.default.removeItem(atPath: tmp)
                DispatchQueue.main.async { done(r.out.contains("-128") ? tr("Setup was cancelled.") : tr("Setup failed.")) }
            }
        },
        removeRule: {
            _ = LidAwake.run("/usr/bin/osascript", ["-e", "do shell script \"/bin/rm -f '\(AwdlGuard.rulePath)'\" with prompt \"Pockdoor removes its AWDL permission.\" with administrator privileges"])
        },
        startWatchdog: {
            // a detached shell that switches AWDL back on once PhoneCast's process is gone (crash, force quit, update)
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/bin/sh")
            p.arguments = ["-c", "while /bin/kill -0 \(getpid()) 2>/dev/null; do /bin/sleep 5; done; /usr/bin/sudo -n \(AwdlGuard.ifconfig) awdl0 up"]
            p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice
            try? p.run()
            return p
        },
        watchGames: { on, f in
            if let f { GameWatch.shared.onChange = f }
            GameWatch.shared.running = on
        })
}
