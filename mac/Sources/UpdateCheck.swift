import AppKit
import SwiftUI

/// At launch and every 6 hours: is there a newer PhoneCast release on GitHub? If so, a pop-up (UpdateWindow) says
/// so with the release notes and "Install and restart" (download the Mac zip, swap the app in place, restart),
/// "Later" or "Skip this version"; Overview keeps a banner too. Optional: install updates automatically.
final class UpdateCheck: ObservableObject {
    static let shared = UpdateCheck()
    @Published var latest: String?          // e.g. "0.3.1" when newer than this app
    @Published var url: URL?                // release page
    @Published var installing: String?      // progress text while updating
    @Published var progress: Double?        // 0…1 while downloading
    @Published var notes = ""               // the release's notes (best effort)
    private var zipURL: URL?
    private var shownThisLaunch = Set<String>()
    private var observation: NSKeyValueObservation?

    /// Install new versions by themselves (not while the phone is mirrored or the keyboard is on the PC).
    var auto: Bool {
        get { UserDefaults.standard.bool(forKey: "updateAuto") }
        set { UserDefaults.standard.set(newValue, forKey: "updateAuto"); objectWillChange.send() }
    }
    func skip(_ v: String) { UserDefaults.standard.set(v, forKey: "updateSkipped") }

    static let current = ProcessInfo.processInfo.environment["PHONECAST_FAKE_VERSION"]   // update tests: pretend to be older
        ?? Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"

    func start() {
        check()
        Timer.scheduledTimer(withTimeInterval: 6 * 3600, repeats: true) { [weak self] _ in self?.check() }
    }

    private static let repo = "https://github.com/Fini240/phonecast"

    /// GitHub's own "latest release" link redirects to /releases/tag/vX: no API, so no 60-an-hour limit per
    /// internet address (shared at schools and on mobile data). The notes come from the API, best effort.
    func check() {
        guard let u = URL(string: Self.repo + "/releases/latest") else { return }
        let session = URLSession(configuration: .ephemeral, delegate: NoRedirect.shared, delegateQueue: nil)
        session.dataTask(with: URLRequest(url: u, timeoutInterval: 15)) { _, resp, _ in
            guard let loc = (resp as? HTTPURLResponse)?.value(forHTTPHeaderField: "Location"), loc.contains("/releases/tag/") else { return }
            let tag = String(loc.split(separator: "/").last ?? "")
            let v = tag.trimmingCharacters(in: CharacterSet(charactersIn: "vV"))
            DispatchQueue.main.async {
                self.zipURL = URL(string: "\(Self.repo)/releases/download/\(tag)/PhoneCast-mac-arm64.zip")
                guard Self.newer(v, than: Self.current) else { self.latest = nil; return }
                self.latest = v; self.url = URL(string: "\(Self.repo)/releases/tag/\(tag)")
                if ProcessInfo.processInfo.environment["PHONECAST_TEST_UPDATE"] != nil { self.install(); return }   // updater test
                self.fetchNotes(tag) { self.announce(v) }
            }
        }.resume()
    }

    private func fetchNotes(_ tag: String, then: @escaping () -> Void) {
        guard let api = URL(string: "https://api.github.com/repos/Fini240/phonecast/releases/tags/\(tag)") else { then(); return }
        var req = URLRequest(url: api, timeoutInterval: 10)
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        URLSession.shared.dataTask(with: req) { data, _, _ in
            let body = data.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }?["body"] as? String
            DispatchQueue.main.async { self.notes = body ?? ""; then() }
        }.resume()
    }

    /// The pop-up (once per launch and version, unless skipped), or a quiet install when that's switched on.
    private func announce(_ v: String) {
        guard UserDefaults.standard.string(forKey: "updateSkipped") != v, !shownThisLaunch.contains(v) else { return }
        shownThisLaunch.insert(v)
        let busy = Store.shared.phoneCasting || Desk.shared.state == .sending || Desk.shared.state == .receiving
        if auto && !busy { dlog("update: installing \(v) by itself"); install(); return }
        UpdateWindow.shared.show()
    }

    static func newer(_ a: String, than b: String) -> Bool {
        let x = a.split(separator: ".").map { Int($0) ?? 0 }, y = b.split(separator: ".").map { Int($0) ?? 0 }
        for i in 0..<max(x.count, y.count) {
            let p = i < x.count ? x[i] : 0, q = i < y.count ? y[i] : 0
            if p != q { return p > q }
        }
        return false
    }

    // MARK: install

    /// Download -> unzip -> check it is PhoneCast and the new version -> keep the current signing identity
    /// (so macOS keeps PhoneCast's permissions where it can) -> swap the app -> restart.
    func install() {
        guard installing == nil, let zip = zipURL, let v = latest else { if let url { NSWorkspace.shared.open(url) }; return }
        installing = tr("Downloading %@…", v)
        progress = 0
        let task = URLSession.shared.downloadTask(with: zip) { tmp, resp, err in
            DispatchQueue.main.async { self.observation = nil; self.progress = nil }
            guard let tmp, (resp as? HTTPURLResponse)?.statusCode ?? 200 < 400 else { return self.fail(err?.localizedDescription ?? "Download failed") }
            let work = FileManager.default.temporaryDirectory.appendingPathComponent("phonecast-update-\(UUID().uuidString)")
            try? FileManager.default.createDirectory(at: work, withIntermediateDirectories: true)
            let z = work.appendingPathComponent("update.zip")
            try? FileManager.default.moveItem(at: tmp, to: z)
            DispatchQueue.main.async { self.installing = tr("Installing %@…", v) }
            guard Self.run("/usr/bin/ditto", ["-x", "-k", z.path, work.path]) == 0 else { return self.fail("Couldn't unpack the update") }
            let newApp = work.appendingPathComponent("PhoneCast.app")
            guard let b = Bundle(url: newApp), b.bundleIdentifier == Bundle.main.bundleIdentifier,
                  (b.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) == v else { return self.fail("The download isn't PhoneCast \(v)") }
            if let id = Self.signingIdentity(Bundle.main.bundleURL) {
                _ = Self.run("/usr/bin/codesign", ["--force", "--deep", "-s", id, newApp.path])
            }
            _ = Self.run("/usr/bin/xattr", ["-dr", "com.apple.quarantine", newApp.path])
            let current = Bundle.main.bundleURL
            let old = work.appendingPathComponent("old.app")
            do {
                try FileManager.default.moveItem(at: current, to: old)
                try FileManager.default.moveItem(at: newApp, to: current)
            } catch {
                try? FileManager.default.moveItem(at: old, to: current)   // put the old one back
                return self.fail("Couldn't replace the app: \(error.localizedDescription)")
            }
            NSLog("update: installed \(v), restarting")
            // restart once this process has quit
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/bin/sh")
            p.arguments = ["-c", "sleep 1; /usr/bin/open \"\(current.path)\"; rm -rf \"\(work.path)\""]
            try? p.run()
            DispatchQueue.main.async { NSApp.terminate(nil) }
        }
        observation = task.progress.observe(\.fractionCompleted) { p, _ in DispatchQueue.main.async { self.progress = p.fractionCompleted } }
        task.resume()
    }

    private func fail(_ why: String) {
        DispatchQueue.main.async {
            self.installing = nil; self.progress = nil
            Banners.shared.info("Update failed", why)
        }
    }

    /// "Authority=…" of a non-ad-hoc signature, e.g. a local development certificate.
    private static func signingIdentity(_ app: URL) -> String? {
        let p = Process(), pipe = Pipe()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/codesign")
        p.arguments = ["-dvv", app.path]; p.standardError = pipe; p.standardOutput = pipe
        guard (try? p.run()) != nil else { return nil }
        p.waitUntilExit()
        let out = String(decoding: pipe.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
        return out.split(separator: "\n").first { $0.hasPrefix("Authority=") }.map { String($0.dropFirst("Authority=".count)) }
    }

    @discardableResult
    private static func run(_ exe: String, _ args: [String]) -> Int32 {
        let p = Process(); p.executableURL = URL(fileURLWithPath: exe); p.arguments = args
        guard (try? p.run()) != nil else { return -1 }
        p.waitUntilExit(); return p.terminationStatus
    }
}

struct UpdateBanner: View {
    @ObservedObject var up = UpdateCheck.shared
    var body: some View {
        if let v = up.latest {
            HStack(spacing: 10) {
                Image(systemName: "arrow.down.circle.fill").font(.title3).foregroundStyle(Color.accentColor)
                VStack(alignment: .leading, spacing: 1) {
                    Text("PhoneCast \(v) is available").font(.headline)
                    Text(up.installing ?? tr("You have %@. The phone app shows its own update button.", UpdateCheck.current))
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                if up.installing != nil { ProgressView().controlSize(.small) }
                else {
                    if let url = up.url { Button("What's new") { NSWorkspace.shared.open(url) } }
                    Button("Install update") { up.install() }.buttonStyle(.borderedProminent)
                }
            }
            .padding(12)
            .background(Color.accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
        }
    }
}

/// Doesn't follow redirects: the "latest release" link's Location header is the answer.
final class NoRedirect: NSObject, URLSessionTaskDelegate {
    static let shared = NoRedirect()
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
}

/// The "update available" pop-up: PhoneCast's icon, the versions, what's new, and one click to install.
final class UpdateWindow {
    static let shared = UpdateWindow()
    private var window: NSWindow?

    func show() {
        if window == nil {
            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 520, height: 400), styleMask: [.titled, .closable, .fullSizeContentView],
                             backing: .buffered, defer: false)
            w.titlebarAppearsTransparent = true; w.titleVisibility = .hidden
            w.isReleasedWhenClosed = false
            w.level = .floating
            w.contentViewController = NSHostingController(rootView: UpdateView { [weak self] in self?.close() })
            window = w
        }
        window?.center()
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }
    func close() { window?.orderOut(nil) }
}

private struct UpdateView: View {
    @ObservedObject var up = UpdateCheck.shared
    let close: () -> Void
    var body: some View {
        HStack(alignment: .top, spacing: 18) {
            Image(nsImage: NSApp.applicationIconImage).resizable().frame(width: 64, height: 64)
            VStack(alignment: .leading, spacing: 10) {
                Text("A new version of PhoneCast is available").font(.system(size: 17, weight: .semibold))
                Text(tr("PhoneCast %@ is out — you have %@.", up.latest ?? "", UpdateCheck.current)).foregroundStyle(.secondary)
                if !up.notes.isEmpty {
                    Text("What's new").font(.system(size: 12, weight: .semibold)).padding(.top, 2)
                    ScrollView {
                        Text((try? AttributedString(markdown: up.notes, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))) ?? AttributedString(up.notes))
                            .font(.callout).frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled).padding(10)
                    }
                    .frame(height: 140)
                    .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
                }
                if let text = up.installing {
                    VStack(alignment: .leading, spacing: 4) {
                        if let p = up.progress { ProgressView(value: p) } else { ProgressView().progressViewStyle(.linear) }
                        Text(text).font(.caption).foregroundStyle(.secondary)
                    }
                    .padding(.top, 4)
                } else {
                    Toggle("Install updates automatically from now on", isOn: Binding(get: { up.auto }, set: { up.auto = $0 }))
                        .font(.callout).padding(.top, 2)
                    HStack {
                        Button("Skip this version") { if let v = up.latest { up.skip(v) }; close() }
                        Spacer()
                        Button("Later") { close() }.keyboardShortcut(.cancelAction)
                        Button("Install and restart") { up.install() }.keyboardShortcut(.defaultAction).buttonStyle(.borderedProminent)
                    }
                    .padding(.top, 4)
                    Text("Takes a few seconds. PhoneCast keeps its pairing and permissions, and the phone and the PC get their own update.")
                        .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(.horizontal, 24).padding(.top, 30).padding(.bottom, 20)
        .frame(width: 540)
    }
}
