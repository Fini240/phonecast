import SwiftUI
import AppKit
import CryptoKit

/// PhoneCast account (protocol v1): sign in in the browser, find phones via the relay's device list and pair
/// with the existing QR payload sent end-to-end encrypted (P-256 ECDH + AES-GCM) through the worker.
/// Integration: `AccountSection()` in Settings; needs `PhoneProfiles.activateAccountPhone(id:name:mirrorKey:phoneKey:)`.
private let accountBase = "https://phonecast-relay.fini240.workers.dev/account/"

private struct AcctDevice: Decodable, Identifiable {
    let id: String; var name: String; let kind: String; let pub: String; let seen: Double
    var battery: Int?; var charging: Bool?; var network: String?; var group: String?; var joined: Double?
}
private struct AcctMessage: Decodable { let from: String; let box: String }
private struct AcctEvent: Decodable {
    let kind: String; let name: String; let id: String; let at: Double
    var uid: String { "\(kind)-\(id)-\(Int(at))" }
}
private struct AcctList: Decodable { let devices: [AcctDevice]; let messages: [AcctMessage]; let events: [AcctEvent]? }

/// Account timestamps are epoch milliseconds (seconds tolerated).
private func acctDate(_ t: Double) -> Date { Date(timeIntervalSince1970: t > 1e11 ? t / 1000 : t) }
private func acctAgo(_ t: Double) -> String {
    let f = RelativeDateTimeFormatter(); f.unitsStyle = .short
    return f.localizedString(for: acctDate(t), relativeTo: Date())
}
private struct AcctError: Error { let text: String }

private struct Session: Codable { var token: String; var id: String; var email: String; var key: Data }

private enum SessionStore {
    static func query() -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "phonecast.account", kSecAttrAccount as String: "session"]
    }
    static func load() -> Session? {
        var q = query(); q[kSecReturnData as String] = true; q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return try? JSONDecoder().decode(Session.self, from: d)
    }
    static func save(_ s: Session) {
        clear()
        guard let d = try? JSONEncoder().encode(s) else { return }
        var q = query(); q[kSecValueData as String] = d
        q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        SecItemAdd(q as CFDictionary, nil)
    }
    static func clear() { SecItemDelete(query() as CFDictionary) }
}

private func randomHex(_ n: Int) -> String {
    var b = [UInt8](repeating: 0, count: n); _ = SecRandomCopyBytes(kSecRandomDefault, n, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}
private func isHex(_ s: String, _ n: Int) -> Bool {
    s.count == n && s.utf8.allSatisfy { ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) }
}

private struct Incoming: Identifiable { let id = UUID(); let phone: AcctDevice; let phoneKey: String; let mirrorKey: String; let code: String }

@MainActor
private final class AccountModel: ObservableObject {
    @Published var session: Session? = SessionStore.load()
    @Published var devices: [AcctDevice] = []
    @Published var status = ""
    @Published var signInCode: String?
    @Published var signingIn = false
    @Published var busy = false
    @Published var waiting: [String: String] = [:]   // phone id -> verification code (request pending)
    @Published var confirm: Incoming?
    @Published var events: [AcctEvent] = []
    @Published var seenAt: Double = UserDefaults.standard.object(forKey: "accountEventsSeenAt") as? Double ?? -1
    @Published var managing: Set<String> = []        // device ids with a manage call running

    private var pending: [String: String] = [:]      // phone id -> request
    private var gen = 0                              // bumps on sign-in/out so stale results are dropped
    private var rev = 0                              // bumps on every local edit so an older list can't overwrite it
    private var inFlight = false
    private var again = false                        // a refresh was requested while one was running
    private var pollTask: Task<Void, Never>?
    private var loop: Task<Void, Never>?

    // MARK: HTTP
    private func call(_ path: String, _ body: [String: Any], token: String? = nil) async throws -> Data {
        var r = URLRequest(url: URL(string: accountBase + path)!, timeoutInterval: 15)
        r.httpMethod = "POST"
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let token { r.setValue("Bearer " + token, forHTTPHeaderField: "Authorization") }
        r.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (d, resp) = try await URLSession.shared.data(for: r)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        if !(200..<300).contains(code) {
            if code == 401 { throw AcctError(text: "401") }
            let msg = (try? JSONSerialization.jsonObject(with: d) as? [String: Any])?["error"] as? String
            throw AcctError(text: msg ?? "HTTP \(code)")
        }
        return d
    }

    private func errText(_ e: Error) -> String { (e as? AcctError)?.text ?? "network error" }

    // MARK: sign in
    func signIn() {
        guard !signingIn else { return }
        signingIn = true; signInCode = nil; status = ""
        gen += 1
        let g = gen
        let key = P256.KeyAgreement.PrivateKey()
        let secret = randomHex(32)
        let name = String(Pairing.name.prefix(64))
        pollTask = Task { [weak self] in
            guard let self else { return }
            defer { if self.gen == g { self.signingIn = false; self.signInCode = nil } }
            do {
                let d = try await self.call("start", ["secret": secret, "name": name.isEmpty ? "Mac" : name, "kind": "mac",
                                                      "pub": key.publicKey.x963Representation.base64EncodedString()])
                guard self.gen == g else { return }
                guard let o = try JSONSerialization.jsonObject(with: d) as? [String: Any],
                      let url = o["url"] as? String, let code = o["code"] as? String,
                      url.hasPrefix(accountBase), let u = URL(string: url) else { throw AcctError(text: "Unexpected sign-in response") }
                self.signInCode = code
                NSWorkspace.shared.open(u)
                let deadline = Date().addingTimeInterval(300)
                var misses = 0
                while Date() < deadline {
                    try await Task.sleep(nanoseconds: 3_000_000_000)
                    guard self.gen == g else { return }
                    let p: Data
                    do { p = try await self.call("poll", ["secret": secret]); misses = 0 }
                    catch is CancellationError { return }
                    catch { misses += 1; if misses >= 5 { throw error }; continue }   // one dropped request must not abort sign-in
                    guard self.gen == g else { return }
                    guard let po = try JSONSerialization.jsonObject(with: p) as? [String: Any] else { continue }
                    if let t = po["token"] as? String, let id = po["id"] as? String, isHex(id, 32) {
                        let s = Session(token: t, id: id, email: po["email"] as? String ?? "", key: key.rawRepresentation)
                        SessionStore.save(s); self.session = s; self.status = ""
                        self.refresh(); return
                    }
                }
                self.status = "Sign-in timed out."
            } catch is CancellationError {
            } catch { if self.gen == g { self.status = "Sign-in failed: \(self.errText(error))" } }
        }
    }

    func cancelSignIn() { gen += 1; pollTask?.cancel(); signingIn = false; signInCode = nil }

    func signOut() {
        let s = session
        gen += 1; pollTask?.cancel(); signingIn = false
        SessionStore.clear(); session = nil; devices = []; events = []; managing = []; again = false; pending = [:]; waiting = [:]; confirm = nil
        status = "Signed out. Phones already paired stay paired until you remove them."
        if let s { Task { _ = try? await self.call("logout", [:], token: s.token) } }
    }

    private func expired() {
        gen += 1; SessionStore.clear(); session = nil; devices = []; events = []; managing = []; again = false; pending = [:]; waiting = [:]; confirm = nil
        status = "Session expired. Please sign in again."
    }

    // MARK: list / crypto
    private func derive(_ peer: AcctDevice) -> (SymmetricKey, String)? {
        guard let s = session, let priv = try? P256.KeyAgreement.PrivateKey(rawRepresentation: s.key),
              let pd = Data(base64Encoded: peer.pub),
              let pk = try? P256.KeyAgreement.PublicKey(x963Representation: pd),
              let sec = try? priv.sharedSecretFromKeyAgreement(with: pk) else { return nil }
        let raw = sec.withUnsafeBytes { Data($0) }
        let k = Data(SHA256.hash(data: raw + Data("phonecast-v1:\(s.id):\(peer.id)".utf8)))
        let code = SHA256.hash(data: k).prefix(4).map { String(format: "%02X", $0) }.joined()
        return (SymmetricKey(data: k), code)
    }

    func refresh() {
        guard let s = session else { return }
        if inFlight { again = true; return }   // never dropped: runs once more when the current call ends
        inFlight = true; busy = true
        let g = gen, r = rev
        Task {
            defer {
                self.inFlight = false; self.busy = false
                if self.again { self.again = false; self.refresh() }
            }
            do {
                let d = try await self.call("list", [:], token: s.token)
                guard self.gen == g else { return }
                if self.rev != r { self.again = true; return }   // an edit happened meanwhile: this list may predate it
                let l = try JSONDecoder().decode(AcctList.self, from: d)
                self.devices = l.devices
                self.events = l.events ?? []
                if self.seenAt < 0 { self.markSeen() }           // first run: existing history isn't "new"
                if self.status.hasPrefix("Could not") { self.status = "" }
                for m in l.messages { self.handle(m, devices: l.devices) }
                let ids = Set(l.devices.map(\.id))
                for k in Array(self.pending.keys) where !ids.contains(k) { self.pending[k] = nil; self.waiting[k] = nil }
                self.managing = self.managing.intersection(ids)
            } catch {
                guard self.gen == g else { return }
                if (error as? AcctError)?.text == "401" { self.expired() }
                else { self.status = "Could not refresh: \(self.errText(error))" }
            }
        }
    }

    private func handle(_ m: AcctMessage, devices: [AcctDevice]) {
        guard confirm == nil, let phone = devices.first(where: { $0.id == m.from && $0.kind == "android" }),
              let req = pending[phone.id], let (key, code) = derive(phone),
              let raw = Data(base64Encoded: m.box), raw.count > 28,
              let box = try? AES.GCM.SealedBox(combined: raw), let pt = try? AES.GCM.open(box, using: key),
              let o = try? JSONSerialization.jsonObject(with: pt) as? [String: Any],
              (o["request"] as? String) == req,
              let pkey = (o["phoneKey"] as? String)?.lowercased(), isHex(pkey, 64),
              let mkey = o["mirrorKey"] as? String, isHex(mkey, 64) else { return }
        confirm = Incoming(phone: phone, phoneKey: pkey.uppercased(), mirrorKey: mkey, code: code)
    }

    fileprivate func accept(_ i: Incoming) {
        PhoneProfiles.activateAccountPhone(id: i.phone.id, name: i.phone.name, mirrorKey: i.mirrorKey, phoneKey: i.phoneKey)
        finish(i, status: "Paired with \(i.phone.name).")
    }
    fileprivate func reject(_ i: Incoming) { finish(i, status: "Pairing with \(i.phone.name) cancelled.") }

    private func finish(_ i: Incoming, status s: String) {
        pending[i.phone.id] = nil; waiting[i.phone.id] = nil; confirm = nil; status = s
        guard let t = session?.token else { return }
        Task { _ = try? await self.call("dismiss", ["from": i.phone.id], token: t); self.refresh() }
    }

    fileprivate func pair(_ phone: AcctDevice) {
        guard let t = session?.token, let (key, code) = derive(phone) else { status = "Could not derive a key for this phone."; return }
        let req = randomHex(16)
        guard let pt = try? JSONSerialization.data(withJSONObject: ["qr": Pairing.uri, "request": req]),
              let comb = try? AES.GCM.seal(pt, using: key).combined else { return }
        pending[phone.id] = req; waiting[phone.id] = code
        status = "Request sent. Approve it on \(phone.name) and compare the code."
        Task {
            do { _ = try await self.call("send", ["to": phone.id, "box": comb.base64EncodedString()], token: t) }
            catch {
                guard self.session?.token == t, self.pending[phone.id] == req else { return }
                self.pending[phone.id] = nil; self.waiting[phone.id] = nil
                if (error as? AcctError)?.text == "401" { self.expired() } else { self.status = "Could not send: \(self.errText(error))" }
            }
        }
    }

    // MARK: manage / activity
    var newEvents: Int { events.filter { $0.at > seenAt }.count }

    func markSeen() {
        seenAt = max(events.map(\.at).max() ?? 0, 0)
        UserDefaults.standard.set(seenAt, forKey: "accountEventsSeenAt")
    }

    /// Rename / regroup / sign out another session. Never touches this Mac's own session or any pairing.
    func manage(_ dev: AcctDevice, name: String? = nil, group: String? = nil, revoke: Bool = false) {
        guard let t = session?.token, let own = session?.id, dev.id != own || !revoke, !managing.contains(dev.id) else { return }
        var body: [String: Any] = ["id": dev.id]
        let n = name.map { String($0.trimmingCharacters(in: .whitespacesAndNewlines).prefix(64)) }
        let gr = group.map { String($0.trimmingCharacters(in: .whitespacesAndNewlines).prefix(24)) }
        if let n { if n.isEmpty { return }; body["name"] = n }
        if let gr { body["group"] = gr }
        if revoke { body["revoke"] = true }
        let g = gen
        rev += 1; managing.insert(dev.id)
        Task {
            defer { if self.gen == g { self.managing.remove(dev.id); self.refresh() } }
            do {
                _ = try await self.call("manage", body, token: t)
                guard self.gen == g else { return }
                if revoke { self.devices.removeAll { $0.id == dev.id }; self.pending[dev.id] = nil; self.waiting[dev.id] = nil; self.status = "\(dev.name) was signed out of the account." }
                else if let i = self.devices.firstIndex(where: { $0.id == dev.id }) {
                    if let n { self.devices[i].name = n }
                    if let gr { self.devices[i].group = gr.isEmpty ? nil : gr }
                }
            } catch {
                guard self.gen == g else { return }
                if (error as? AcctError)?.text == "401" { self.expired() }
                else { self.status = "Could not update \(dev.name): \(self.errText(error))" }
            }
        }
    }

    // MARK: visibility loop
    func start() {
        loop?.cancel()
        loop = Task { [weak self] in
            while !Task.isCancelled {
                self?.refresh()
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
    }
    func stop() { loop?.cancel(); loop = nil }
}

private func netLabel(_ n: String?) -> String? {
    switch n { case "wifi": return "Wi-Fi"; case "cellular": return tr("Cellular"); case "ethernet": return "Ethernet"; case "other": return tr("Other network"); default: return nil }
}

/// One device row: name, a compact detail line and a menu. Phones show their pairing state; other sessions can be signed out.
private struct DeviceRow: View {
    let dev: AcctDevice
    let paired: Bool
    let code: String?
    let busy: Bool
    let onPair: () -> Void
    let onRename: (String) -> Void
    let onSignOut: () -> Void
    var isPhone: Bool { dev.kind == "android" }
    @State private var renaming = false
    @State private var draft = ""

    private var detail: String {
        var p: [String] = []
        if let b = dev.battery { p.append("\(b)%" + (dev.charging == true ? " " + tr("charging") : "")) }
        if let n = netLabel(dev.network) { p.append(n) }
        if let g = dev.group, !g.isEmpty { p.append(g) }
        if dev.seen > 0 { p.append(tr("Last contact %@", acctAgo(dev.seen))) }   // account contact, not an online state
        return p.joined(separator: " · ")
    }

    private func commit() {
        let t = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        renaming = false
        if !t.isEmpty && t != dev.name { onRename(t) }
    }

    var body: some View {
        HStack(spacing: 6) {
            if renaming {
                TextField(tr("Name"), text: $draft).textFieldStyle(.roundedBorder).onSubmit(commit)
                    .onChange(of: draft) { v in if v.count > 64 { draft = String(v.prefix(64)) } }
                Button(tr("Save"), action: commit)
                Button(tr("Cancel")) { renaming = false }
            } else {
                VStack(alignment: .leading, spacing: 1) {
                    HStack(spacing: 6) {
                        Text(dev.name)
                        if isPhone && paired && code == nil { Text(tr("Paired")).font(.caption).foregroundStyle(.secondary) }
                    }
                    if let c = code { Text(tr("Compare code: %@", c)).font(.system(.caption, design: .monospaced)).foregroundStyle(.orange) }
                    else if !detail.isEmpty { Text(detail).font(.caption).foregroundStyle(.secondary) }
                }
                Spacer()
                if isPhone && (!paired || code != nil) { Button(code == nil ? tr("Pair") : tr("Resend"), action: onPair) }
                Menu {
                    Button(tr("Rename…")) { draft = dev.name; renaming = true }
                    if isPhone && paired && code == nil { Button(tr("Pair again"), action: onPair) }
                    Button(tr("Sign out of account…"), action: onSignOut)
                } label: { Image(systemName: "ellipsis.circle") }
                    .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize().disabled(busy)
            }
        }
    }
}

private struct GroupRow: View {
    let dev: AcctDevice
    let own: Bool
    let busy: Bool
    let onSet: (String) -> Void
    @State private var draft: String
    init(dev: AcctDevice, own: Bool, busy: Bool, onSet: @escaping (String) -> Void) {
        self.dev = dev; self.own = own; self.busy = busy; self.onSet = onSet
        _draft = State(initialValue: dev.group ?? "")
    }
    var body: some View {
        HStack(spacing: 6) {
            Text(own ? tr("%@ (this Mac)", dev.name) : dev.name).lineLimit(1)
            Spacer()
            TextField(tr("No group"), text: $draft).textFieldStyle(.roundedBorder).frame(width: 130)
                .onSubmit { onSet(draft) }
                .onChange(of: draft) { v in if v.count > 24 { draft = String(v.prefix(24)) } }
            Button(tr("Set")) { onSet(draft) }.disabled(busy || draft.trimmingCharacters(in: .whitespaces) == (dev.group ?? ""))
        }
    }
}

struct AccountSection: View {
    @StateObject private var m = AccountModel()
    @ObservedObject private var profiles = PhoneProfiles.shared
    @State private var revoke: AcctDevice?
    @State private var showActivity = false
    @State private var showGroups = false

    private func paired(_ d: AcctDevice) -> Bool {
        profiles.profiles.contains { $0.accountId == d.id && profiles.isPaired($0) }
    }

    private func eventText(_ e: AcctEvent) -> String {
        switch e.kind {
        case "joined": return tr("%@ signed in", e.name)
        case "revoked": return tr("%@ was signed out remotely", e.name)
        case "logout": return tr("%@ signed out", e.name)
        default: return e.name
        }
    }

    private func row(_ d: AcctDevice) -> some View {
        DeviceRow(dev: d, paired: paired(d), code: m.waiting[d.id], busy: m.managing.contains(d.id),
                  onPair: { m.pair(d) }, onRename: { m.manage(d, name: $0) }, onSignOut: { revoke = d })
            .id(d.id + d.name)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(tr("Account")).font(.headline)
            if let s = m.session {
                HStack {
                    Text(s.email.isEmpty ? tr("Signed in") : s.email).foregroundStyle(.secondary)
                    Spacer()
                    Button(tr("Refresh")) { m.refresh() }.disabled(m.busy)
                    Button(tr("Sign out")) { m.signOut() }
                }
                Text(tr("Keep Settings open on the phone to approve a pairing request.")).font(.caption).foregroundStyle(.secondary)
                let phones = m.devices.filter { $0.kind == "android" }
                if phones.isEmpty { Text(tr("No phones on this account yet. Sign in on the phone too.")).font(.caption).foregroundStyle(.secondary) }
                let others = m.devices.filter { $0.kind != "android" && $0.id != s.id }
                ForEach(phones) { p in row(p) }
                if !others.isEmpty {
                    Text(tr("Other sign-ins")).font(.caption).foregroundStyle(.secondary).padding(.top, 2)
                    ForEach(others) { o in row(o) }
                }
                Text(tr("Paired phones stay linked after sign-out. Use Forget to remove a phone.")).font(.caption).foregroundStyle(.secondary)
                if !m.devices.isEmpty {
                    DisclosureGroup(tr("Groups"), isExpanded: $showGroups) {
                        VStack(alignment: .leading, spacing: 6) {
                            ForEach(m.devices) { d in
                                GroupRow(dev: d, own: d.id == s.id, busy: m.managing.contains(d.id)) { m.manage(d, group: $0) }
                                    .id(d.id + (d.group ?? ""))
                            }
                        }.padding(.top, 4)
                    }
                }
                if !m.events.isEmpty {
                    DisclosureGroup(isExpanded: $showActivity) {
                        VStack(alignment: .leading, spacing: 3) {
                            ForEach(m.events, id: \.uid) { e in
                                HStack {
                                    Text(eventText(e)).fontWeight(e.at > m.seenAt ? .semibold : .regular)
                                    Spacer()
                                    Text(acctAgo(e.at)).foregroundStyle(.secondary)
                                }.font(.caption)
                            }
                        }.padding(.top, 4)
                    } label: {
                        Text(m.newEvents > 0 ? tr("Activity · %d new", m.newEvents) : tr("Activity"))
                    }
                    .onChange(of: showActivity) { open in if !open { m.markSeen() } }
                }
            } else if m.signingIn {
                HStack {
                    ProgressView().controlSize(.small)
                    Text(m.signInCode.map { tr("Finish in your browser. Code: %@", $0) } ?? tr("Starting…"))
                    Spacer()
                    Button(tr("Cancel")) { m.cancelSignIn() }
                }
            } else {
                Button(tr("Sign in with Google")) { m.signIn() }
            }
            if !m.status.isEmpty { Text(m.status).font(.caption).foregroundStyle(.secondary) }
        }
        .onAppear { m.start() }
        .onDisappear { m.stop(); if showActivity { m.markSeen() } }
        .alert(item: $m.confirm) { i in
            Alert(title: Text(tr("Pair with %@?", i.phone.name)),
                  message: Text(tr("The phone approved. Confirm this code matches the one on the phone: %@", i.code)),
                  primaryButton: .default(Text(tr("Codes match"))) { m.accept(i) },
                  secondaryButton: .cancel(Text(tr("Cancel"))) { m.reject(i) })
        }
        .background(
            Color.clear.alert(item: $revoke) { d in
                Alert(title: Text(tr("Sign %@ out of the account?", d.name)),
                      message: Text(tr("This only ends its account sign-in. It does not unpair the device or stop links that already exist; they keep working until you forget the phone.")),
                      primaryButton: .destructive(Text(tr("Sign out"))) { m.manage(d, revoke: true) },
                      secondaryButton: .cancel(Text(tr("Cancel"))))
            })
    }
}
