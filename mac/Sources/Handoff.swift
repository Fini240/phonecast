import AppKit
import Combine
import os

// MARK: pure logic (no app state; tested standalone in Tests/handoff)
// PURE-BEGIN
enum HandoffRules {
    /// A browser that hasn't been in front for this long isn't what you were just doing.
    /// Long, because a page often stays open on a second screen while you work in another app.
    static let recent: TimeInterval = 2 * 3600
    /// How long an offer waits for the phone when it isn't connected at the moment of locking.
    static let hold: TimeInterval = 10 * 60

    struct Page: Equatable { let url: String; let title: String }

    /// The script answers three lines: address, mode, title. Anything unexpected means "don't offer".
    static func page(fromScript out: String) -> Page? {
        let l = out.split(separator: "\n", maxSplits: 2, omittingEmptySubsequences: false).map(String.init)
        guard l.count == 3, l[1].lowercased() == "normal", offerable(l[0]) else { return nil }
        let title = l[2].replacingOccurrences(of: "\n", with: " ").trimmingCharacters(in: .whitespaces)
        return Page(url: l[0], title: String(title.prefix(200)))
    }

    /// Web pages another device can open: no addresses with a password in them, none that mean "this Mac".
    static func offerable(_ s: String) -> Bool {
        guard s.count <= 4000, let u = URLComponents(string: s), ["http", "https"].contains(u.scheme?.lowercased() ?? ""),
              u.user == nil, u.password == nil, let h = u.host?.lowercased(), !h.isEmpty else { return false }
        return !(h == "localhost" || h.hasSuffix(".localhost") || h.hasPrefix("127.") || h == "::1" || h == "[::1]" || h == "0.0.0.0")
    }

    static func fresh(lastUsed: Date?, now: Date) -> Bool { lastUsed.map { now.timeIntervalSince($0) <= recent } ?? false }
}
// PURE-END

/// Opt-in: lock the Mac and the page you were just reading waits on the phone as a notification.
/// Unlocking the Mac takes it away again. Only the page's address and title go to the paired phone.
final class Handoff: ObservableObject {
    static let shared = Handoff()
    @Published var on: Bool {
        didSet { UserDefaults.standard.set(on, forKey: "handoffOnLock"); if on { askPermission() } else { withdraw() } }
    }
    private let log = Logger(subsystem: "de.finn.phonecast.mac", category: "handoff")   // reasons only, never the page
    private var browser: String?
    private var lastUsed: Date?
    private var away = false
    private var offered = false
    private var waiting: (page: HandoffRules.Page, until: Date)?
    private var bag = Set<AnyCancellable>()

    // By bundle id, not by name: "Google Chrome" can also mean another copy, like the one browser tests use.
    // Chromium browsers tell a private window apart ("mode"); Arc has its own property. Safari doesn't, so it is left out: a private page must never reach the phone.
    private static let scripts: [String: String] = {
        func chromium(_ id: String) -> String { """
            tell application id "\(id)" to return (URL of active tab of front window) & linefeed & (mode of front window) & linefeed & (title of active tab of front window)
            """ }
        return [
            "com.google.Chrome": chromium("com.google.Chrome"),
            "com.brave.Browser": chromium("com.brave.Browser"),
            "com.microsoft.edgemac": chromium("com.microsoft.edgemac"),
            "company.thebrowser.Browser": """
                tell application id "company.thebrowser.Browser"
                    set m to "normal"
                    if incognito of front window then set m to "incognito"
                    return (URL of active tab of front window) & linefeed & m & linefeed & (title of active tab of front window)
                end tell
                """,
        ]
    }()

    private init() { on = UserDefaults.standard.bool(forKey: "handoffOnLock") }

    func start() {
        // Once the screen is locked, "the app in front" is the login window: remember the browser before that.
        note(NSWorkspace.shared.frontmostApplication)
        let ws = NSWorkspace.shared.notificationCenter
        ws.publisher(for: NSWorkspace.didActivateApplicationNotification).sink { [weak self] n in
            self?.note(n.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication)
        }.store(in: &bag)
        // PhoneCast started after the browser: count it as used now, or nothing is offered until it's clicked again
        if browser == nil { note(NSWorkspace.shared.runningApplications.first { Self.scripts[$0.bundleIdentifier ?? ""] != nil }) }
        ws.publisher(for: NSWorkspace.didDeactivateApplicationNotification).sink { [weak self] n in
            self?.note(n.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication)   // used until now
        }.store(in: &bag)
        ws.publisher(for: NSWorkspace.willSleepNotification).receive(on: DispatchQueue.main).sink { [weak self] _ in self?.leave() }.store(in: &bag)
        let dn = DistributedNotificationCenter.default()
        dn.publisher(for: .init("com.apple.screenIsLocked")).receive(on: DispatchQueue.main).sink { [weak self] _ in self?.leave() }.store(in: &bag)
        dn.publisher(for: .init("com.apple.screenIsUnlocked")).receive(on: DispatchQueue.main).sink { [weak self] _ in self?.back() }.store(in: &bag)
        ws.publisher(for: NSWorkspace.didWakeNotification).receive(on: DispatchQueue.main).sink { [weak self] _ in
            // a Mac that wakes without asking for a password never says "unlocked"
            DispatchQueue.main.asyncAfter(deadline: .now() + 2) { if !AutoLock.screenLocked { self?.back() } }
        }.store(in: &bag)
        Store.shared.$connected.removeDuplicates().receive(on: DispatchQueue.main).sink { [weak self] c in if c { self?.flush() } }.store(in: &bag)
    }

    private func note(_ app: NSRunningApplication?) {
        guard let id = app?.bundleIdentifier, Self.scripts[id] != nil else { return }
        browser = id; lastUsed = Date()
    }

    /// The Mac was locked or goes to sleep (often both, one after the other).
    private func leave() {
        guard on, !away else { return }
        away = true
        if let front = NSWorkspace.shared.frontmostApplication { note(front) }   // still in front right up to the lock
        guard HandoffRules.fresh(lastUsed: lastUsed, now: Date()) else { log.notice("no browser used lately"); return }
        guard let page = readPage() else { log.notice("nothing to offer (private or local page, no window, or not allowed to read the tab)"); return }
        waiting = (page, Date().addingTimeInterval(HandoffRules.hold))
        flush()
    }

    private func back() {
        away = false
        withdraw()
    }

    private func withdraw() {
        waiting = nil
        guard offered else { return }
        guard Hub.shared.connected else { return }   // flush() takes it away as soon as the phone is back
        Hub.shared.request("handoff.clear") { [weak self] r in
            // connection lost on the way: stays "offered", so flush() clears it when the phone is back
            if case .failure = r, !Hub.shared.connected { return }
            if self?.away == false { self?.offered = false }
        }
    }

    private func flush() {
        guard Hub.shared.connected else { return }
        guard away, let w = waiting else { if !away { withdraw() }; return }
        waiting = nil
        guard Date() < w.until else { return }
        offered = true
        log.notice("offered")
        Hub.shared.request("handoff.offer", ["url": w.page.url, "title": w.page.title]) { [weak self] r in
            // An older phone app doesn't know the request; nothing to bother anyone with. It stays "offered": the phone
            // may have shown it and only the answer got lost, and clearing nothing does no harm.
            if case .failure(let e) = r { self?.log.notice("the phone refused: \(e.message, privacy: .public)") }
        }
    }

    private func readPage() -> HandoffRules.Page? {
        guard let id = browser, let script = Self.scripts[id],
              NSWorkspace.shared.runningApplications.contains(where: { $0.bundleIdentifier == id }),
              Self.permission(id, ask: false) else { return nil }   // never a permission prompt on a locked screen
        var err: NSDictionary?
        let out = NSAppleScript(source: "with timeout of 2 seconds\n\(script)\nend timeout")?.executeAndReturnError(&err).stringValue
        return out.flatMap(HandoffRules.page(fromScript:))
    }

    /// Switched on: let macOS ask now, while someone is there to answer.
    private func askPermission() {
        let running = Set(NSWorkspace.shared.runningApplications.compactMap(\.bundleIdentifier)).intersection(Self.scripts.keys)
        DispatchQueue.global(qos: .userInitiated).async { for id in running { _ = Self.permission(id, ask: true) } }
    }

    private static func permission(_ id: String, ask: Bool) -> Bool {
        let target = NSAppleEventDescriptor(bundleIdentifier: id)
        return withExtendedLifetime(target) {   // aeDesc points into it
            target.aeDesc.map { AEDeterminePermissionToAutomateTarget($0, typeWildCard, typeWildCard, ask) == noErr } ?? false
        }
    }
}
