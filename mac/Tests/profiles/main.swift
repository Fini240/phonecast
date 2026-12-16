// Compile with Sources/{PhoneProfiles,Pairing,L10n}.swift as a standalone test executable.
import SwiftUI
final class Hub { static let shared = Hub(); func pairingChanged() {} }
final class NativeNotify { static let shared = NativeNotify(); func removeAll() {} }
final class Store: ObservableObject { @Published var phoneName = "Phone" }

@MainActor func checkProfiles() throws {
    let d = UserDefaults.standard
    precondition(Bundle.main.bundleIdentifier == nil && d.object(forKey: "phoneProfiles") == nil)
    let fp = String(repeating: "A", count: 64)
    d.set(fp, forKey: "phoneKey")
    d.set("first", forKey: "host")
    PhoneProfiles.bootstrap()
    let profiles = PhoneProfiles.shared
    precondition(profiles.profiles.count == 1 && profiles.isPaired(profiles.active!))
    profiles.rename(profiles.activeId, to: "Personal")
    for session in ["first login", "new login"] {
        PhoneProfiles.activateAccountPhone(id: session, name: "Phone", mirrorKey: "dummy", phoneKey: fp.lowercased())
        precondition(profiles.profiles.count == 1 && profiles.active?.accountId == session)
        precondition(profiles.active?.name == "Personal" && d.string(forKey: "phoneKey") == fp)
    }
    let second = PhoneProfiles.Profile(id: "second", name: "Tablet", folder: "Tablet",
        values: try PropertyListSerialization.data(fromPropertyList: ["phoneKey": "second key"], format: .binary, options: 0))
    d.set(try JSONEncoder().encode(profiles.profiles + [second]), forKey: "phoneProfiles")
    d.set(second.id, forKey: "phoneProfilePending")
    PhoneProfiles.bootstrap()
    precondition(d.string(forKey: "phoneKey") == "second key")
    for key in ["host", "pairId", "pairKey", "mirrorKey", "qrPaired", "phoneProfilePending"] {
        precondition(d.object(forKey: key) == nil)
    }
    print("Migration, repeat sign-in, switch isolation passed")
}
try MainActor.assumeIsolated { try checkProfiles() }
