import Foundation
// AwdlGuard with a pretend radio and the game rules: never touches this Mac's AWDL or its games.
// swiftc -swift-version 5 -framework AppKit -framework IOKit Sources/{AwdlGuard,GameWatch,LidAwake,L10n}.swift Tests/awdl/main.swift -o /tmp/awdltest && /tmp/awdltest
setvbuf(stdout, nil, _IONBF, 0)
var fails = 0
func check(_ ok: Bool, _ what: String) { print((ok ? "ok    " : "FAIL  ") + what); if !ok { fails += 1 } }
func dlog(_ s: String) {}

final class Dog: LidWatchdog { var isRunning = true; func terminate() { isRunning = false } }
final class Radio {
    var up = true, fail = false, rule = true, grant = true, delay = 0.0, dogs: [Dog] = [], noDog = false, calls = 0, open: [String] = []
    var system: AwdlSystem {
        AwdlSystem(set: { [unowned self] v in calls += 1; Thread.sleep(forTimeInterval: delay); if fail { return (1, "no") }; up = v; return (0, "") },
                   isUp: { [unowned self] in up }, ruleInstalled: { [unowned self] in rule },
                   installRule: { [unowned self] done in rule = grant; DispatchQueue.main.async { done("cancelled") } },
                   removeRule: { [unowned self] in rule = false },
                   startWatchdog: { [unowned self] in if noDog { return nil }; let d = Dog(); dogs.append(d); return d },
                   watchGames: { [unowned self] on, f in if let f, on { f(open) } }, interval: 0.1)
    }
    var dogsRunning: Int { dogs.filter(\.isRunning).count }
}
func wait(_ s: Double = 0.05) { RunLoop.main.run(until: Date() + s) }
func fresh(_ keys: [String] = [], _ setup: (Radio) -> Void = { _ in }) -> (AwdlGuard, Radio, UserDefaults) {
    let suite = "phonecast.awdl.test.\(UUID().uuidString)", d = UserDefaults(suiteName: suite)!
    keys.forEach { d.set(true, forKey: $0) }
    let r = Radio(); setup(r)
    let g = AwdlGuard(system: r.system, defaults: d); g.start(); wait()
    return (g, r, d)
}

do { let (g, r, _) = fresh(); g.gamesChanged(["A"]); g.peer(connected: true); wait()
    check(r.up && r.calls == 0, "options off: nothing is touched") }
do { let (g, r, d) = fresh(["awdlGames"]) { $0.open = ["A"] }
    check(!r.up && g.active && r.dogsRunning == 1 && d.bool(forKey: "awdlOwned"), "game already open at launch: off, watchdog running")
    g.gamesChanged(["A", "B"]); wait(); g.gamesChanged(["B"]); wait(); check(!r.up, "two games, one closes: stays off")
    g.gamesChanged([]); wait(); check(r.up && r.dogsRunning == 0 && !d.bool(forKey: "awdlOwned"), "last game closes: back on, watchdog gone") }
do { let (g, r, _) = fresh(["awdlGames"]) { $0.delay = 0.05 }
    g.gamesChanged(["A"]); wait(0.01); g.gamesChanged([]); wait(0.3); check(r.up && r.dogsRunning == 0, "game closes during the switch-off: ends on")
    for i in 0..<9 { g.gamesChanged(i % 2 == 0 ? ["A"] : []); wait(0.01) }; wait(0.4); check(!r.up, "quick on/off/on: ends off") }
do { let (g, r, _) = fresh(["awdlGames"]); g.gamesChanged(["A"]); wait(); g.turnOff(); wait(0.3)
    check(r.up && g.paused, "Turn off during a game: on, and stays on")
    g.gamesChanged([]); wait(); g.gamesChanged(["A"]); wait(); check(!r.up && !g.paused, "next game: off by itself again")
    g.turnOff(); wait(); g.turnOn(); wait(); check(!r.up, "Turn on after pausing works") 
    g.gamesChanged([]); wait(); check(!r.up, "button outlives the game"); g.turnOff(); wait(); check(r.up && !g.paused, "button off: on again") }
do { let (g, r, _) = fresh(["awdlGames", "awdlGuard"]); g.gamesChanged(["A"]); g.peer(connected: true); wait()
    g.gamesChanged([]); wait(); check(!r.up, "game closes, PC still connected: stays off"); g.peer(connected: false); wait(); check(r.up, "PC gone too: back on") }
do { let (g, r, _) = fresh(["awdlGames"]); g.gamesChanged(["A"]); wait(); r.up = true; wait(0.35); check(!r.up, "macOS switched it on again: off within a check") ; _ = g }
do { let (_, r, d) = fresh(["awdlOwned"]) { $0.up = false }; check(r.up && !d.bool(forKey: "awdlOwned"), "left off by a crash: back on at launch") }
do { let (g, r, _) = fresh(["awdlOwned", "awdlGames"]) { $0.up = false; $0.open = ["A"] }; check(!r.up && r.dogsRunning == 1, "left off by a crash with a game open: stays off, with a watchdog"); _ = g }
do { let (g, r, _) = fresh(["awdlGames"]); g.gamesChanged(["A"]); wait(); r.fail = true; g.gamesChanged([]); wait(); check(!r.up && !g.lastNote.isEmpty, "switching on fails: shown")
    r.fail = false; wait(0.3); check(r.up && g.lastNote.isEmpty, "... and tried again") }
do { let (g, r, _) = fresh { $0.noDog = true }; g.turnOn(); wait(0.05); check(!r.up && r.calls == 1, "no watchdog: no endless loop") }
do { let (g, r, d) = fresh { $0.rule = false; $0.grant = false }; g.forGames = true; wait(); check(!g.forGames && !g.ready && r.calls == 0, "password cancelled: setting off again")
    g.turnOn(); wait(); check(!g.manual && r.up, "... button too"); r.grant = true; g.turnOn(); wait(); check(g.active && !r.up, "password given: off")
    g.removeRule(); wait(0.2); check(r.up && !g.ready && !d.bool(forKey: "awdlGames"), "permission removed: on first, then gone") }
do { let (g, r, d) = fresh { $0.delay = 0.05 }; g.turnOn(); g.stopOnQuit(); check(r.up && !d.bool(forKey: "awdlOwned") && r.dogsRunning == 0, "quit during the switch-off: on before the app ends") }

func app(_ id: String?, _ path: String = "/Applications/X.app", _ cat: String? = nil, _ args: String = "") -> GameWatch.App { .init(id: id, name: "X", path: path, category: cat, args: args) }
func game(_ a: GameWatch.App, _ e: Set<String> = []) -> Bool { GameWatch.isGame(a, extras: e) }
check(game(app("com.nvidia.gfnpc.mall")) && game(app("com.roblox.RobloxPlayer")) && game(app("com.moonlight-stream.Moonlight")), "GeForce NOW, Roblox, Moonlight")
check(game(app("x.y", "/Users/a/Library/Application Support/Steam/steamapps/common/G/G.app")), "Steam game")
check(game(app("x.y", "/a", "public.app-category.arcade-games")) && game(app("x.y", "/a", "public.app-category.games")), "games category")
check(!game(app("com.valvesoftware.steam")) && !game(app("com.Roblox.RobloxStudio")) && !game(app("com.moonsworth.client", "/a", "public.app-category.games")), "launchers and Studio don't count")
check(game(app(nil, "/usr/bin/java", nil, "java -cp x net.minecraft.client.main.Main")) && !game(app(nil, "/usr/bin/java", nil, "java -jar tool.jar")), "Minecraft yes, other Java no")
check(!game(app("com.apple.Safari")) && game(app("com.foo"), ["com.foo"]), "added by hand")
print(fails == 0 ? "ALL OK" : "\(fails) FAILED"); exit(fails == 0 ? 0 : 1)
