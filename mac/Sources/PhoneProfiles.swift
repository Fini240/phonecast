import AppKit
import Combine
import SwiftUI

/// Several remembered phones, one active at a time (macOS).
///
/// Everything that belongs to ONE phone (PIN, addresses, pinned TLS key, mirror key, QR-paired flag, muted apps,
/// app names, keyboard-and-mouse placement of the phone, adb target) is kept per profile. The live values stay where
/// the rest of the app already reads them (`UserDefaults.standard`), so Hub/Link/Relay/Store need no changes.
/// Switching = save the live values into the old profile, mark the new one as pending, restart PhoneCast. At the next
/// launch `bootstrap()` (called first thing in main.swift) copies the pending profile's values in before anything reads
/// them, so no singleton ever mixes two phones (links, relay state, photo/notification caches, transfers start empty).
/// Mac preferences stay shared. A new manual pairing gets its own QR identity.
@MainActor
final class PhoneProfiles: ObservableObject {
    static let shared = PhoneProfiles()

    struct Profile: Codable, Identifiable, Equatable {
        var id: String
        var name: String
        var autoName = true            // follows the phone's own name until renamed
        var accountId: String?         // set for phones added through the account UI
        var folder: String?            // sub-folder of ~/Downloads for files from this phone (nil = ~/Downloads itself)
        var values: Data = Data()      // plist of the per-phone defaults while this profile is NOT the live one
    }

    /// Defaults that belong to one phone.
    nonisolated static let phoneKeys = ["pin", "host", "tailnetHost", "phoneKey", "mirrorKey", "qrPaired", "lastHubHost",
                                        "mutedApps", "appNames", "advancedSerial", "advancedConnect",
                                        "deskPhoneDX", "deskPhoneDY", "deskPhoneW", "deskPhoneH",
                                        "pairId", "pairKey"]   // the Mac's QR identity is per phone: an empty new slot can't be claimed by an old QR-paired phone

    @Published private(set) var profiles: [Profile] = []
    @Published private(set) var activeId = ""
    private var switching = false

    nonisolated private static let listKey = "phoneProfiles"
    nonisolated private static let activeKey = "phoneProfileActive"
    nonisolated private static let pendingKey = "phoneProfilePending"
    private var d: UserDefaults { .standard }

    private init() {
        if let data = d.data(forKey: Self.listKey), let l = try? JSONDecoder().decode([Profile].self, from: data) { profiles = l }
        activeId = d.string(forKey: Self.activeKey) ?? ""
        if profiles.isEmpty || !profiles.contains(where: { $0.id == activeId }) { Self.migrate() ; reload() }
    }

    private func reload() {
        if let data = d.data(forKey: Self.listKey), let l = try? JSONDecoder().decode([Profile].self, from: data) { profiles = l }
        activeId = d.string(forKey: Self.activeKey) ?? ""
    }

    // MARK: launch

    /// FIRST thing at launch (main.swift, before `NSApplication.shared`): migrate the old single pairing into a profile and
    /// apply a pending switch. Runs on the main thread before any singleton exists.
    nonisolated static func bootstrap() {
        let d = UserDefaults.standard
        migrate()
        guard let pending = d.string(forKey: pendingKey) else { return }
        d.removeObject(forKey: pendingKey)
        var list = load()
        guard let p = list.first(where: { $0.id == pending }) else { return }
        apply(p.values, to: d)
        cleanCaches()   // photo/icon caches of the previous phone
        d.set(p.id, forKey: activeKey)
        if let i = list.firstIndex(where: { $0.id == pending }) { list[i].values = Data() }
        save(list)
    }

    nonisolated private static func load() -> [Profile] {
        UserDefaults.standard.data(forKey: listKey).flatMap { try? JSONDecoder().decode([Profile].self, from: $0) } ?? []
    }
    nonisolated private static func save(_ l: [Profile]) {
        UserDefaults.standard.set(try? JSONEncoder().encode(l), forKey: listKey)
    }

    /// An existing install has one pairing in the plain defaults: that becomes the first profile (files keep going to ~/Downloads).
    nonisolated private static func migrate() {
        let d = UserDefaults.standard
        var list = load()
        if list.isEmpty {
            list = [Profile(id: UUID().uuidString, name: "My phone", folder: nil)]
            d.set(list[0].id, forKey: activeKey)
            save(list)
        } else if !list.contains(where: { $0.id == d.string(forKey: activeKey) }) {
            d.set(list[0].id, forKey: activeKey)
        }
    }

    nonisolated private static func capture(from d: UserDefaults) -> Data {
        var o: [String: Any] = [:]
        for k in phoneKeys { if let v = d.object(forKey: k) { o[k] = v } }
        return (try? PropertyListSerialization.data(fromPropertyList: o, format: .binary, options: 0)) ?? Data()
    }

    nonisolated private static func apply(_ data: Data, to d: UserDefaults) {
        let o = (try? PropertyListSerialization.propertyList(from: data, options: [], format: nil)) as? [String: Any] ?? [:]
        for k in phoneKeys { if let v = o[k] { d.set(v, forKey: k) } else { d.removeObject(forKey: k) } }
    }

    // MARK: queries

    var active: Profile? { profiles.first { $0.id == activeId } }

    /// Where files from the active phone land: ~/Downloads for the first phone, ~/Downloads/PhoneCast/<name> for the others.
    nonisolated static var downloadsDir: URL {
        let base = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
        guard let id = UserDefaults.standard.string(forKey: activeKey),
              let sub = load().first(where: { $0.id == id })?.folder, !sub.isEmpty else { return base }
        return base.appendingPathComponent("PhoneCast", isDirectory: true).appendingPathComponent(sub, isDirectory: true)
    }

    func isPaired(_ p: Profile) -> Bool {
        if p.id == activeId { return d.object(forKey: "phoneKey") != nil || !(d.string(forKey: "pin") ?? "").isEmpty }
        let o = (try? PropertyListSerialization.propertyList(from: p.values, options: [], format: nil)) as? [String: Any] ?? [:]
        return o["phoneKey"] != nil || !((o["pin"] as? String) ?? "").isEmpty
    }

    // MARK: changes

    private func persist() {
        Self.save(profiles)
        d.set(activeId, forKey: Self.activeKey)
    }

    /// Save the live values into the active profile's record.
    private func captureActive() {
        guard let i = profiles.firstIndex(where: { $0.id == activeId }) else { return }
        profiles[i].values = Self.capture(from: d)
    }

    private func uniqueFolder(_ name: String) -> String {
        let clean = String(name.prefix(64)).replacingOccurrences(of: "/", with: "-").replacingOccurrences(of: ":", with: "-")
            .trimmingCharacters(in: .whitespaces)
        let stem = ["", ".", ".."].contains(clean) ? "Phone" : clean
        var f = stem
        let taken = Set(profiles.compactMap { $0.folder?.lowercased() })
        var n = 2
        while taken.contains(f.lowercased()) { f = "\(stem) \(n)"; n += 1 }
        return f
    }

    /// Adds an empty (unpaired) profile and restarts into it: the Settings pair section (QR / PIN) is then open.
    func addPhone() {
        captureActive()
        let name = "Phone \(profiles.count + 1)"
        let p = Profile(id: UUID().uuidString, name: name, folder: uniqueFolder(name))
        profiles.append(p)
        if !beginSwitch(to: p.id) { profiles.removeAll { $0.id == p.id }; Self.save(profiles) }
    }

    func switchTo(_ id: String) {
        guard id != activeId, profiles.contains(where: { $0.id == id }) else { return }
        captureActive()
        beginSwitch(to: id)
    }

    func rename(_ id: String, to name: String) {
        let n = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !n.isEmpty, let i = profiles.firstIndex(where: { $0.id == id }) else { return }
        profiles[i].name = n; profiles[i].autoName = false
        Self.save(profiles)
    }

    /// The connected phone's own name becomes the profile name until the user renames it.
    func adoptName(_ phoneName: String) {
        guard !phoneName.isEmpty, phoneName != "Phone", let i = profiles.firstIndex(where: { $0.id == activeId }),
              profiles[i].autoName, profiles[i].name != phoneName else { return }
        profiles[i].name = phoneName
        Self.save(profiles)
    }

    /// Forget one phone: its pairing is deleted (files already received stay where they are).
    func forget(_ id: String) {
        guard let i = profiles.firstIndex(where: { $0.id == id }) else { return }
        if id != activeId { profiles.remove(at: i); Self.save(profiles); return }
        // A live profile must never be replaced underneath a running link.
        let removed = profiles.remove(at: i)
        if profiles.isEmpty { profiles.append(Profile(id: UUID().uuidString, name: "My phone", folder: nil)) }
        if !beginSwitch(to: profiles[0].id) { profiles.insert(removed, at: i) }
    }

    /// Account hook (account UI): make the account device `id` the active phone with these keys. An existing profile of that
    /// account device is updated, an empty unpaired active profile is reused, otherwise a new one is added.
    /// `phoneKey` = the phone's TLS certificate fingerprint exactly as the hub stores it ("phoneKey" default);
    /// `mirrorKey` = the mirror key the phone hands out. Pairing with this Mac's own QR identity (`Pairing.id/key`) is reused.
    static func activateAccountPhone(id: String, name: String, mirrorKey: String, phoneKey: String) {
        shared.activateAccount(id: id, name: name, mirrorKey: mirrorKey, phoneKey: phoneKey)
    }

    /// The hub stores the certificate fingerprint UPPERCASE; compare and store it that way.
    private func storedPhoneKey(_ p: Profile) -> String? {
        if p.id == activeId { return d.string(forKey: "phoneKey")?.uppercased() }
        let o = (try? PropertyListSerialization.propertyList(from: p.values, options: [], format: nil)) as? [String: Any] ?? [:]
        return (o["phoneKey"] as? String)?.uppercased()
    }

    private func activateAccount(id: String, name: String, mirrorKey: String, phoneKey rawKey: String) {
        guard !switching else { return }
        let phoneKey = rawKey.uppercased()
        // the phone was just handed the live QR identity: this phone's profile must carry exactly that one
        let o: [String: Any] = ["phoneKey": phoneKey, "mirrorKey": mirrorKey, "qrPaired": true,
                                "pairId": Pairing.id, "pairKey": Pairing.key]
        // an existing pairing of the same phone (same certificate) is reused instead of duplicated
        if !profiles.contains(where: { $0.accountId == id }),
           let m = profiles.firstIndex(where: { storedPhoneKey($0) == phoneKey }) {
            profiles[m].accountId = id
        }
        let existing = profiles.firstIndex { $0.accountId == id }
        let live = profiles.firstIndex { $0.id == activeId }
        if let i = existing, profiles[i].id == activeId {
            // already the live phone: update in place, no restart
            profiles[i].name = profiles[i].autoName ? name : profiles[i].name
            for (k, v) in o { d.set(v, forKey: k) }
            persist(); Hub.shared.pairingChanged(); return
        }
        captureActive()
        if let i = existing {
            profiles[i].values = Self.merged(profiles[i].values, o)
            beginSwitch(to: profiles[i].id)
        } else if let l = live, profiles[l].accountId == nil, !isPaired(profiles[l]) {
            // the empty profile of a fresh install/“add phone”: use it
            profiles[l].accountId = id; profiles[l].name = name
            for (k, v) in o { d.set(v, forKey: k) }
            persist(); Hub.shared.pairingChanged()
        } else {
            var p = Profile(id: UUID().uuidString, name: name, folder: uniqueFolder(name))
            p.accountId = id
            p.values = Self.merged(Data(), o)
            profiles.append(p)
            if !beginSwitch(to: p.id) { profiles.removeAll { $0.id == p.id }; Self.save(profiles) }
        }
    }

    nonisolated private static func merged(_ data: Data, _ add: [String: Any]) -> Data {
        var o = (try? PropertyListSerialization.propertyList(from: data, options: [], format: nil)) as? [String: Any] ?? [:]
        for (k, v) in add { o[k] = v }
        return (try? PropertyListSerialization.data(fromPropertyList: o, format: .binary, options: 0)) ?? Data()
    }

    /// Photos in the temp folder and notification pictures belong to the phone that sent them.
    nonisolated static func cleanCaches() {
        let tmp = FileManager.default.temporaryDirectory
        for n in ["PhoneCast-PhotoCache", "PhoneCast-icons"] { try? FileManager.default.removeItem(at: tmp.appendingPathComponent(n)) }
    }

    /// Save the list, clear the old phone's traces, then restart; `bootstrap()` applies the pending profile.
    /// Returns false (active phone untouched, nothing pending) when the relauncher can't be started.
    @discardableResult
    private func beginSwitch(to id: String) -> Bool {
        guard !switching else { return false }
        let path = Bundle.main.bundlePath
        let t = Process()
        t.executableURL = URL(fileURLWithPath: "/bin/sh")
        t.arguments = ["-c", "while kill -0 \"$2\" 2>/dev/null; do sleep 0.2; done; /usr/bin/open \"$1\"", "sh", path, String(ProcessInfo.processInfo.processIdentifier)]
        do { try t.run() } catch {
            d.removeObject(forKey: Self.pendingKey)
            let a = NSAlert(); a.alertStyle = .warning
            a.messageText = tr("Couldn't restart PhoneCast")
            a.informativeText = tr("The phone was not switched. Quit and reopen PhoneCast, then try again.")
            a.runModal()
            return false
        }
        switching = true
        d.set(id, forKey: Self.pendingKey)
        Self.save(profiles)
        d.synchronize()
        NativeNotify.shared.removeAll()
        Self.cleanCaches()
        NSApp.terminate(nil)
        return true
    }

    /// Ask, then switch (the app restarts).
    func confirmSwitch(_ id: String) {
        guard let p = profiles.first(where: { $0.id == id }), id != activeId else { return }
        let a = NSAlert()
        a.messageText = tr("Switch to %@?", p.name)
        a.informativeText = tr("PhoneCast restarts and connects to that phone. Photos, notifications and file transfers of the current phone are closed.")
        a.addButton(withTitle: tr("Switch")); a.addButton(withTitle: tr("Cancel"))
        if a.runModal() == .alertFirstButtonReturn { switchTo(id) }
    }

    func confirmAdd() {
        let a = NSAlert()
        a.messageText = tr("Add another phone?")
        a.informativeText = tr("PhoneCast restarts with an empty pairing: scan the QR code or enter the PIN in Settings. The current phone stays remembered.")
        a.addButton(withTitle: tr("Add")); a.addButton(withTitle: tr("Cancel"))
        if a.runModal() == .alertFirstButtonReturn { addPhone() }
    }

    func promptRename(_ id: String) {
        guard let p = profiles.first(where: { $0.id == id }) else { return }
        let a = NSAlert()
        a.messageText = tr("Rename phone")
        let f = NSTextField(frame: NSRect(x: 0, y: 0, width: 240, height: 24)); f.stringValue = p.name
        a.accessoryView = f
        a.addButton(withTitle: tr("Rename")); a.addButton(withTitle: tr("Cancel"))
        if a.runModal() == .alertFirstButtonReturn { rename(id, to: f.stringValue) }
    }

    func confirmForget(_ id: String) {
        guard let p = profiles.first(where: { $0.id == id }) else { return }
        let a = NSAlert()
        a.alertStyle = .warning
        a.messageText = tr("Forget %@?", p.name)
        a.informativeText = tr("Its pairing is deleted. Files already received stay in your Downloads folder.")
        a.addButton(withTitle: tr("Forget")); a.addButton(withTitle: tr("Cancel"))
        if a.runModal() == .alertFirstButtonReturn { forget(id) }
    }
}

/// Compact picker for the phone header: current phone, the others to switch to, "Add another phone…".
struct PhonePickerMenu: View {
    @ObservedObject private var profiles = PhoneProfiles.shared
    @EnvironmentObject var store: Store
    var body: some View {
        Menu {
            ForEach(profiles.profiles) { p in
                Button { profiles.confirmSwitch(p.id) } label: {
                    if p.id == profiles.activeId { Label(p.name, systemImage: "checkmark") } else { Text(p.name) }
                }
            }
            Divider()
            Button("Add another phone…") { profiles.confirmAdd() }
        } label: {
            Image(systemName: "chevron.up.chevron.down").font(.caption)
        }
        .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
        .help(tr("Switch phone"))
        .onReceive(store.$phoneName) { profiles.adoptName($0) }
    }
}

/// Settings: all remembered phones with switch / rename / forget, and "Add another phone".
struct PhonesSection: View {
    @ObservedObject private var profiles = PhoneProfiles.shared
    @EnvironmentObject var store: Store
    var body: some View {
        Section("Phones") {
            ForEach(profiles.profiles) { p in
                HStack {
                    Image(systemName: p.id == profiles.activeId ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(p.id == profiles.activeId ? Color.accentColor : .secondary)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(p.name)
                        Text(p.id == profiles.activeId ? tr("Active") : (profiles.isPaired(p) ? tr("Paired") : tr("Not paired yet")))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    if p.id != profiles.activeId { Button("Switch") { profiles.confirmSwitch(p.id) }.controlSize(.small) }
                    Button("Rename") { profiles.promptRename(p.id) }.controlSize(.small)
                    Button("Forget", role: .destructive) { profiles.confirmForget(p.id) }.controlSize(.small)
                }
            }
            HStack {
                Button("Add another phone…") { profiles.confirmAdd() }
                Spacer()
            }
            Text("One phone is active at a time. Each keeps its own pairing, notifications and photos, and files from other phones go to Downloads/PhoneCast/<name>. Switching restarts PhoneCast.")
                .font(.caption).foregroundStyle(.secondary)
        }
        .onReceive(store.$phoneName) { profiles.adoptName($0) }
    }
}
