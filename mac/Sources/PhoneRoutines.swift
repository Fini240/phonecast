import AppKit
import SwiftUI
import Combine

// MARK: pure logic (no UI; tested standalone)
// PURE-BEGIN

/// Edge-triggered battery alerts with hysteresis. An alert fires once when the level *crosses* the threshold,
/// then stays disarmed until the level has moved a few points back the other way, so jitter around the
/// threshold, a reconnect or a re-sent status never repeats it.
struct ChargeAlerts: Equatable {
    enum Kind: Equatable { case low, charged }
    var lowArmed = true
    var chargedArmed = true
    static let margin = 3

    /// Feed one status sample. Returns at most one alert (low wins).
    mutating func feed(level: Int, charging: Bool, lowAt: Int?, chargedAt: Int?) -> Kind? {
        var out: Kind?
        if let lowAt {
            if level >= lowAt + Self.margin { lowArmed = true }
            else if lowArmed, level <= lowAt, !charging { lowArmed = false; out = .low }
        } else { lowArmed = true }
        if let chargedAt {
            if level <= chargedAt - Self.margin { chargedArmed = true }
            else if chargedArmed, level >= chargedAt, charging { chargedArmed = false; if out == nil { out = .charged } }
        } else { chargedArmed = true }
        return out
    }
}

/// Whether a connect should run the routine: only on a real offline -> online edge, and not again within `gap` seconds
/// (a flapping link reconnects several times in a minute).
struct ConnectGate {
    var wasConnected = false
    var lastFired: Date?
    mutating func shouldFire(connected: Bool, now: Date, gap: TimeInterval = 120) -> Bool {
        defer { wasConnected = connected }
        guard connected, !wasConnected else { return false }
        if let l = lastFired, now.timeIntervalSince(l) < gap { return false }
        lastFired = now
        return true
    }
}
// PURE-END

/// Opt-in extras for the linked phone: battery alerts and one simple routine (open a section on connect).
/// Nothing here runs commands, asks for permissions or sends anything off this Mac; alerts are local banners.
/// Call `PhoneRoutines.shared.start()` once at launch (MainView also calls it; it is idempotent).
final class PhoneRoutines: ObservableObject {
    static let shared = PhoneRoutines()
    private let d = UserDefaults.standard
    private var bag = Set<AnyCancellable>()
    private var started = false
    private var alerts = ChargeAlerts()
    private var gate = ConnectGate()
    private var profileId = ""

    @Published var lowOn: Bool { didSet { d.set(lowOn, forKey: "chargeLowOn") } }
    @Published var lowAt: Int { didSet { d.set(lowAt, forKey: "chargeLowAt") } }
    @Published var chargedOn: Bool { didSet { d.set(chargedOn, forKey: "chargeFullOn") } }
    @Published var chargedAt: Int { didSet { d.set(chargedAt, forKey: "chargeFullAt") } }
    @Published var openOnConnect: Bool { didSet { d.set(openOnConnect, forKey: "routineOpenOn") } }
    @Published var openPane: String { didSet { d.set(openPane, forKey: "routineOpenPane") } }

    private init() {
        lowOn = d.bool(forKey: "chargeLowOn")
        lowAt = d.object(forKey: "chargeLowAt") as? Int ?? 20
        chargedOn = d.bool(forKey: "chargeFullOn")
        chargedAt = d.object(forKey: "chargeFullAt") as? Int ?? 90
        openOnConnect = d.bool(forKey: "routineOpenOn")
        openPane = d.string(forKey: "routineOpenPane") ?? Pane.overview.rawValue
    }

    @MainActor func start() {
        guard !started else { return }
        started = true
        let store = Store.shared
        profileId = PhoneProfiles.shared.activeId
        // A phone that is already linked when the app starts didn't just connect: only a later offline -> online edge counts.
        gate.wasConnected = store.connected
        // after the change has landed (the publishers fire before the value is set)
        store.$phoneStatus.receive(on: DispatchQueue.main).sink { [weak self] _ in self?.statusChanged() }.store(in: &bag)
        store.$connected.receive(on: DispatchQueue.main).sink { [weak self] c in self?.connectionChanged(c) }.store(in: &bag)
        PhoneProfiles.shared.$activeId.receive(on: DispatchQueue.main).sink { [weak self] id in
            guard let self, id != self.profileId else { return }
            self.profileId = id
            self.alerts = ChargeAlerts()     // another phone: its own alerts
            self.gate = ConnectGate(wasConnected: Store.shared.connected)
        }.store(in: &bag)
    }

    /// One line for the overview.
    var summary: String? {
        var p: [String] = []
        if lowOn { p.append(tr("low at %d %%", lowAt)) }
        if chargedOn { p.append(tr("charged at %d %%", chargedAt)) }
        return p.isEmpty ? nil : p.joined(separator: " · ")
    }

    private func statusChanged() {
        let s = Store.shared
        guard s.connected, lowOn || chargedOn, let level = s.phoneStatus["battery"] as? Int, (0...100).contains(level) else { return }
        let charging = s.phoneStatus["charging"] as? Bool ?? false
        let hit = alerts.feed(level: level, charging: charging, lowAt: lowOn ? lowAt : nil, chargedAt: chargedOn ? chargedAt : nil)
        let name = s.phoneName
        switch hit {
        case .low: Banners.shared.info(tr("%@ battery low", name), tr("%d %% left. Plug it in soon.", level))
        case .charged: Banners.shared.info(tr("%@ is charged", name), tr("%d %%. You can unplug it.", level))
        case nil: break
        }
    }

    private func connectionChanged(_ connected: Bool) {
        guard gate.shouldFire(connected: connected, now: Date()), openOnConnect, let pane = Pane(rawValue: openPane) else { return }
        MainWindowController.shared.show(pane)
    }
}

// MARK: views

/// Settings: compact, opt-in controls.
struct PhoneRoutinesSection: View {
    @ObservedObject private var r = PhoneRoutines.shared
    @ObservedObject private var handoff = Handoff.shared
    @AppStorage("loginCodes") private var loginCodes = true
    var body: some View {
        Section("Battery alerts & routines") {
            Toggle("Continue on the phone when I lock the Mac", isOn: $handoff.on)
            Text("The web page you had open in Chrome, Brave, Edge or Arc waits on the phone as a notification and goes away when you unlock. Private windows are left out. Safari isn't supported, because it doesn't tell Pockdoor which windows are private.")
                .font(.caption).foregroundStyle(.tertiary)
            Toggle("Show login codes from texts", isOn: $loginCodes)
            Toggle("Alert when the phone battery gets low", isOn: $r.lowOn)
            if r.lowOn {
                Picker("Low at", selection: $r.lowAt) { ForEach([10, 15, 20, 25, 30], id: \.self) { Text("\($0) %").tag($0) } }
            }
            Toggle("Alert when the phone is charged", isOn: $r.chargedOn)
            if r.chargedOn {
                Picker("Charged at", selection: $r.chargedAt) { ForEach([80, 85, 90, 95, 100], id: \.self) { Text("\($0) %").tag($0) } }
            }
            Toggle("Open a section when the phone connects", isOn: $r.openOnConnect)
            if r.openOnConnect {
                Picker("Section", selection: $r.openPane) {
                    ForEach(Pane.allCases.filter { $0 != .settings }) { Text(tr($0.rawValue)).tag($0.rawValue) }
                }
            }
            Text("Each alert shows once per crossing, not again after a reconnect. Nothing is run or sent anywhere.")
                .font(.caption).foregroundStyle(.tertiary)
        }
    }
}

/// Overview: one row under the battery bar, only when alerts are on.
struct ChargeAlertRow: View {
    @ObservedObject private var r = PhoneRoutines.shared
    var body: some View {
        if let s = r.summary { Row("Battery alerts", s) }
    }
}
