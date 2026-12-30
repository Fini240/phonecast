import AppKit

/// Notices when a game (or a game stream such as GeForce NOW) is open on this Mac, for AwdlGuard.
/// Whether a game is played online can't be seen from outside, so every game counts; launchers don't, they sit in the
/// background all day. Games in a browser tab aren't seen: that's what the button and "Add app…" are for.
final class GameWatch: ObservableObject {
    static let shared = GameWatch()

    struct App { var id: String?; var name: String; var path: String; var category: String?; var args: String = "" }

    /// Names of the games that are open, oldest first.
    @Published private(set) var open: [String] = []
    /// Apps added by hand: bundle id (or path) -> name.
    @Published private(set) var extras: [String: String] = UserDefaults.standard.dictionary(forKey: "gameExtras") as? [String: String] ?? [:]
    var onChange: ([String]) -> Void = { _ in }

    private var observers: [NSObjectProtocol] = []
    private var timer: Timer?
    private var known: [pid_t: App] = [:]

    var running: Bool {
        get { timer != nil }
        set {
            guard newValue != running else { return }
            let nc = NSWorkspace.shared.notificationCenter
            if newValue {
                for n in [NSWorkspace.didLaunchApplicationNotification, NSWorkspace.didTerminateApplicationNotification] {
                    observers.append(nc.addObserver(forName: n, object: nil, queue: .main) { [weak self] _ in self?.scan() })
                }
                // Java games start as a background process and become an app later, without a launch notification
                timer = Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in self?.scan() }
                timer?.tolerance = 2
                scan()
            } else {
                observers.forEach(nc.removeObserver); observers = []
                timer?.invalidate(); timer = nil
                known = [:]; publish([])
            }
        }
    }

    func add(_ url: URL) {
        let b = Bundle(url: url)
        extras[b?.bundleIdentifier ?? url.path] = FileManager.default.displayName(atPath: url.path)
        saveExtras()
    }
    func remove(_ key: String) { extras[key] = nil; saveExtras() }
    private func saveExtras() { UserDefaults.standard.set(extras, forKey: "gameExtras"); if running { scan() } }

    private func scan() {
        let apps = NSWorkspace.shared.runningApplications.filter { !$0.isTerminated }
        var now: [pid_t: App] = [:]
        for a in apps { now[a.processIdentifier] = known[a.processIdentifier] ?? Self.describe(a) }
        known = now
        var names: [String] = []
        for a in apps {
            guard let d = now[a.processIdentifier], a.activationPolicy == .regular,
                  Self.isGame(d, extras: Set(extras.keys)), !names.contains(d.name) else { continue }
            names.append(d.name)
        }
        publish(names)
    }

    private func publish(_ names: [String]) {
        guard names != open else { return }
        open = names; onChange(names)
    }

    private static func describe(_ a: NSRunningApplication) -> App {
        let bundle = a.bundleURL
        let info = bundle.flatMap { NSDictionary(contentsOf: $0.appendingPathComponent("Contents/Info.plist")) }
        let exe = a.executableURL?.path ?? ""
        let java = (exe as NSString).lastPathComponent == "java"
        return App(id: a.bundleIdentifier, name: java ? "Minecraft" : a.localizedName ?? bundle?.lastPathComponent ?? "?",
                   path: bundle?.path ?? exe, category: info?["LSApplicationCategoryType"] as? String,
                   args: java ? arguments(a.processIdentifier) : "")
    }

    // MARK: the rules

    private static let games: Set<String> = ["com.nvidia.gfnpc.mall", "com.roblox.robloxplayer", "com.moonlight-stream.moonlight"]
    private static let launchers: Set<String> = [
        "com.valvesoftware.steam", "com.valvesoftware.steam.helper", "com.epicgames.epicgameslauncher", "com.moonsworth.client",
        "org.prismlauncher.prismlauncher", "dev.horizon.launcher", "com.mojang.minecraftlauncher", "com.heroicgameslauncher.hgl",
        "net.battle.app", "com.roblox.robloxstudio", "com.roblox.robloxstudioinstaller", "dev.lizardbyte.app.sunshine"]

    static func isGame(_ a: App, extras: Set<String>) -> Bool {
        if extras.contains(a.id ?? a.path) || extras.contains(a.path) { return true }
        let id = a.id?.lowercased() ?? ""
        if launchers.contains(id) || id.hasPrefix("com.apple.") { return false }
        if games.contains(id) || a.path.contains("/steamapps/common/") { return true }
        if a.category?.hasSuffix("games") == true { return true }   // public.app-category.games, .arcade-games, …
        let args = a.args.lowercased()
        return ["net.minecraft", ".minecraft", "/minecraft/", "prismlauncher", "lunarclient"].contains { args.contains($0) }
    }

    /// The command line of one of the user's own processes (Minecraft is just "java" from outside).
    private static func arguments(_ pid: pid_t) -> String {
        var mib: [Int32] = [CTL_KERN, KERN_PROCARGS2, pid], size = 0
        guard sysctl(&mib, 3, nil, &size, nil, 0) == 0, size > 4 else { return "" }
        var buf = [UInt8](repeating: 0, count: size)
        guard sysctl(&mib, 3, &buf, &size, nil, 0) == 0, size > 4 else { return "" }
        let argc = buf.withUnsafeBytes { $0.load(as: Int32.self) }
        let parts = buf[4..<size].split(separator: 0).prefix(Int(argc) + 1)   // the path, then the arguments; not the environment
        return parts.map { String(decoding: $0, as: UTF8.self) }.joined(separator: " ")
    }
}
