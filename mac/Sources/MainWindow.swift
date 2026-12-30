import AppKit
import SwiftUI
import Quartz
import UniformTypeIdentifiers

enum Pane: String, CaseIterable, Identifiable {
    case overview = "Overview", mirror = "Mirror", pc = "PC", agents = "Agents", notifications = "Notifications", messages = "Messages", calls = "Calls"
    case contacts = "Contacts", photos = "Photos", files = "Files", apps = "Apps", transfers = "Transfers", settings = "Settings"
    var id: String { rawValue }
    var symbol: String {
        switch self {
        case .overview: "gauge.with.dots.needle.33percent"
        case .mirror: "rectangle.on.rectangle"
        case .pc: "desktopcomputer"
        case .agents: "sparkles.rectangle.stack"
        case .notifications: "bell"
        case .messages: "message"
        case .calls: "phone"
        case .contacts: "person.crop.circle"
        case .photos: "photo.on.rectangle"
        case .files: "folder"
        case .apps: "square.grid.2x2"
        case .transfers: "arrow.up.arrow.down"
        case .settings: "gearshape"
        }
    }
}

/// The main PhoneCast window (the phone mirror is a separate window).
final class MainWindowController {
    static let shared = MainWindowController()
    private var window: NSWindow?
    let nav = Nav()

    final class Nav: ObservableObject { @Published var section: Pane = .overview }

    func show(_ section: Pane? = nil) {
        if let section { nav.section = section }
        if window == nil {
            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 980, height: 660),
                             styleMask: [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView], backing: .buffered, defer: false)
            w.title = "Pockdoor"
            w.isReleasedWhenClosed = false
            // The page title and its actions live in the window's unified toolbar (like Mail or Music),
            // not as a big heading inside each page.
            w.toolbarStyle = .unified
            let host = NSHostingController(rootView: MainView().environmentObject(Store.shared).environmentObject(nav))
            host.sceneBridgingOptions = [.title, .toolbars]
            w.contentViewController = host
            w.setContentSize(NSSize(width: 980, height: 660))
            w.setFrameAutosaveName("PhoneCastMain")
            if !w.setFrameUsingName("PhoneCastMain") { w.center() }
            w.minSize = NSSize(width: 760, height: 480)
            window = w
        }
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }
}

struct MainView: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var nav: MainWindowController.Nav
    @ObservedObject var dash = PcDashboard.shared
    /// The PC page only for people with a Hermes dashboard (address in Settings).
    private var hasPc: Bool { !dash.base.isEmpty }

    var body: some View {
        NavigationSplitView {
            ScrollViewReader { scroller in
            List(selection: Binding(get: { nav.section }, set: { if let s = $0 { nav.section = s } })) {
                // like LinkMyMac: the app, a card for the phone, quick controls, then the pages
                SidebarBrand()
                SidebarPhoneCard().tourTarget("phone").id("phone")
                SidebarQuickControls().tourTarget("quick").id("quick")
                // grouped by what you do: the phone itself, its files, talking, your computers; Settings last
                Section(tr("Navigation")) { rows([.overview, .mirror]) }
                Section(tr("Files & media")) { rows([.photos, .files, .apps, .transfers]) }
                Section(tr("Communication")) { rows([.notifications, .messages, .calls, .contacts]) }
                Section(tr("Computers")) { rows(hasPc ? [.agents, .pc] : [.agents]) }
                if store.connected, let np = store.nowPlaying {
                    Section(tr("Now playing")) { SidebarNowPlaying(np: np).selectionDisabled() }
                }
            }
            // Settings is pinned to the bottom-left corner of the sidebar, like in most Mac apps
            .safeAreaInset(edge: .bottom, spacing: 0) {
                Button { nav.section = .settings } label: {
                    Label(tr(Pane.settings.rawValue), systemImage: Pane.settings.symbol)
                        .font(.system(size: 15)).imageScale(.large)   // same size as the list rows above
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 8).padding(.vertical, 6)
                        .background(nav.section == .settings ? Color.primary.opacity(0.1) : .clear, in: RoundedRectangle(cornerRadius: 6))
                        .contentShape(Rectangle())
                        .tourTarget(Pane.settings.rawValue)
                }
                .buttonStyle(.plain)
                .keyboardShortcut(",", modifiers: .command)
                .help(tr("Settings") + " (⌘,)")
                .padding(.horizontal, 10).padding(.vertical, 10)
                // the list scrolls underneath: a frosted backing with a hairline keeps the button readable
                .background(.ultraThinMaterial)
                .overlay(alignment: .top) { Divider() }
            }
            // the tour's pages further down the list are out of sight in a normal window
            .onReceive(Tour.shared.$step) { i in
                guard let i, let t = Tour.shared.steps[i].target, t == "phone" || t == "quick" || Pane(rawValue: t).map({ $0 != .settings }) == true else { return }
                DispatchQueue.main.async { scroller.scrollTo(t, anchor: t == "phone" || t == "quick" ? .top : .center) }
            }
            }
            .navigationSplitViewColumnWidth(min: 220, ideal: 240)
        } detail: {
            Group {
                switch nav.section {
                case .overview: OverviewView()
                case .mirror: MirrorView()
                case .pc: PcView()
                case .agents: AgentsView()
                case .notifications: NotificationsView()
                case .messages: MessagesView()
                case .calls: CallsView()
                case .contacts: ContactsView()
                case .photos: PhotosView()
                case .files: FilesView()
                case .apps: AppsView()
                case .transfers: TransfersView()
                case .settings: SettingsView()
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .disclosureGroupStyle(WideDisclosureStyle())     // every "How it works" etc. opens from its whole row
            .navigationTitle(tr(nav.section.rawValue))
        }
        .overlay { TourOverlay() }   // the first-open walkthrough (Tour.swift)
        .onAppear { PhoneRoutines.shared.start() }   // opt-in battery alerts and connect routine (PhoneRoutines.swift)
    }

    private func rows(_ panes: [Pane]) -> some View {
        ForEach(panes) { s in
            Label(tr(s.rawValue), systemImage: s.symbol)
                .frame(maxWidth: .infinity, alignment: .leading)   // the tour highlights the whole row
                .tourTarget(s.rawValue)
                .badge(badge(s))
                .tag(s)
        }
    }

    private func badge(_ s: Pane) -> Int {
        switch s {
        case .notifications: store.notifications.count
        case .messages: store.threads.reduce(0) { $0 + $1.unread }
        case .transfers: store.transfers.filter { $0.state == .running }.count
        case .agents: AgentHub.shared.sessions.filter { !$0.isSubagent && $0.status == "needs_input" }.count
        default: 0
        }
    }
}

struct PhoneHeader: View {
    @EnvironmentObject var store: Store
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: "smartphone").font(.title2).foregroundStyle(store.connected ? Color.accentColor : .secondary)
            VStack(alignment: .leading, spacing: 1) {
                Text(store.phoneName).font(.headline).lineLimit(1)
                HStack(spacing: 4) {
                    Circle().fill(store.connected ? Color.green : Color.orange).frame(width: 7, height: 7)
                    Text(store.connected ? (store.rttMs >= 0 ? "Connected · \(Int(store.rttMs.rounded())) ms" : "Connected") : "Not connected")
                        .font(.caption).foregroundStyle(.secondary)
                }
                if store.connected, !store.phoneSummary.isEmpty { Text(store.phoneSummary).font(.caption2).foregroundStyle(.tertiary) }
            }
            PhonePickerMenu()
        }
        .padding(.vertical, 6)
        .selectionDisabled()
    }
}

// MARK: shared bits

struct Placeholder: View {
    let symbol: String
    let title: String
    let text: String
    var action: (String, () -> Void)? = nil
    var body: some View {
        VStack(spacing: 10) {
            Image(systemName: symbol).font(.system(size: 34)).foregroundStyle(.tertiary)
            Text(tr(title)).font(.title3.weight(.semibold))
            Text(tr(text)).foregroundStyle(.secondary).multilineTextAlignment(.center).frame(maxWidth: 380)
            if let action { Button(tr(action.0), action: action.1).padding(.top, 4) }
        }
        .padding()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// Shows "not connected" / "allow on the phone" / errors instead of an empty list.
struct Gate<Content: View>: View {
    @EnvironmentObject var store: Store
    let section: String
    let what: String
    var perm: String? = nil
    @ViewBuilder var content: Content
    var body: some View {
        if !store.connected {
            Placeholder(symbol: "antenna.radiowaves.left.and.right.slash", title: "Phone not connected",
                        text: tr("Open Pockdoor on the phone. It connects by itself on the same Wi-Fi or over the internet.") + "\n" + tr(store.linkState))
        } else if let perm, store.perms[perm] == false || store.errors[section] == "permission" {
            Placeholder(symbol: "lock", title: "Allow \(what) on the phone",
                        text: "In the Pockdoor app on the phone, tap “\(perm == "files" ? "Allow browsing phone files from the Mac" : "Allow messages, calls, contacts & photos")”.")
        } else if let e = store.errors[section] {
            Placeholder(symbol: "exclamationmark.triangle", title: "Couldn't load \(what)", text: e)
        } else {
            content
        }
    }
}

let relative: RelativeDateTimeFormatter = { let f = RelativeDateTimeFormatter(); f.unitsStyle = .short; return f }()
func when(_ d: Date) -> String {
    if Calendar.current.isDateInToday(d) { return d.formatted(date: .omitted, time: .shortened) }
    if Calendar.current.isDateInYesterday(d) { return "Yesterday" }
    return d.formatted(.dateTime.day().month(.abbreviated))
}
func bytes(_ n: Int64) -> String { ByteCountFormatter.string(fromByteCount: n, countStyle: .file) }

// MARK: overview

struct OverviewView: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var nav: MainWindowController.Nav

    var body: some View {
        ScrollViewReader { scroller in
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                UpdateBanner()
                HStack(alignment: .top, spacing: 16) {
                    // the phone, and everything you can do with it
                    VStack(alignment: .leading, spacing: 16) {
                        Panel(title: store.phoneName, symbol: "smartphone") {
                            if store.connected {
                                let s = store.phoneStatus
                                Row("Link", store.rttMs >= 0 ? "\(Int(store.rttMs.rounded())) ms round trip" : "—")
                                if let b = s["battery"] as? Int {
                                    BarRow("Battery", Double(b) / 100, "\(b) %" + ((s["charging"] as? Bool ?? false) ? tr(" · charging") : ""),
                                           tint: b <= 15 ? .red : b <= 30 ? .orange : .green)
                                } else { Row("Battery", "—") }
                                if let c = phoneChargeText(s) { Row("Charging", c) }
                                ChargeAlertRow()
                                Row("Temperature", (s["batteryTemp"] as? Double).map { String(format: "%.1f °C", $0) } ?? "—")
                                let heat = min(6, max(0, s["thermal"] as? Int ?? 0))
                                BarRow("Heat", Double(heat + 1) / 7, ["normal", "warm", "hot", "throttling", "very hot", "emergency", "shutdown"][heat],
                                       tint: heat == 0 ? .green : heat <= 2 ? .orange : .red)
                                Row("Network", (s["net"] as? String ?? "—") + ((s["rssi"] as? Int).map { " · \($0) dBm" } ?? ""))
                                Row("Free storage", (s["freeGB"] as? Double).map { String(format: "%.0f GB", $0) } ?? "—")
                                Row("Screen", store.phoneCasting ? "shared with this Mac" : "not shared")
                            } else {
                                Text(tr(store.linkState)).foregroundStyle(.secondary)
                            }
                            Divider().padding(.vertical, 4)
                            PhoneActions().tourTarget("actions").id("actions")
                        }
                        if store.connected, let np = store.nowPlaying { NowPlayingCard(np: np) }
                    }
                    // this Mac and the other machines
                    VStack(alignment: .leading, spacing: 16) {
                        Panel(title: Host.current().localizedName ?? "This Mac", symbol: "laptopcomputer") {
                            let m = store.macStats
                            if let b = m["battery"] as? Int {
                                BarRow("Battery", Double(b) / 100, "\(b) %" + ((m["charging"] as? Bool ?? false) ? tr(" · on power") : ""),
                                       tint: b <= 15 ? .red : b <= 30 ? .orange : .green)
                            } else { Row("Battery", "—") }
                            if let c = m["cpu"] as? Int { BarRow("CPU", Double(c) / 100, "\(c) %", tint: c > 85 ? .orange : .accentColor) } else { Row("CPU", "—") }
                            if let c = m["mem"] as? Int { BarRow("Memory", Double(c) / 100, "\(c) %", tint: c > 90 ? .orange : .accentColor) } else { Row("Memory", "—") }
                            Row("Heat", m["thermal"] as? String ?? "—")
                            Row("Mac screen on the phone", store.phoneControlsMac ? "in use" : "not in use")
                        }
                        LidAwakeCard().tourTarget("awake").id("awake")
                        SmoothWifiCard().tourTarget("smoothWifi").id("smoothWifi")
                        Panel(title: "Devices", symbol: "point.3.connected.trianglepath.dotted") {
                            ForEach(store.devices) { d in
                                HStack {
                                    Circle().fill(d.ms == nil ? Color.secondary.opacity(0.4) : .green).frame(width: 8, height: 8)
                                    Text(d.name)
                                    Spacer()
                                    Text(d.ms.map { "\(Int($0.rounded())) ms" } ?? "offline").monospacedDigit().foregroundStyle(.secondary)
                                }
                            }
                            Text("Time to open a connection, every 5 s. Edit the list in Settings.").font(.caption).foregroundStyle(.tertiary)
                        }
                    }
                }
            }
            .padding(20)
        }
        // the tour points at cards that may sit below the fold
        .onReceive(Tour.shared.$step) { i in
            guard let i, let t = Tour.shared.steps[i].target, ["actions", "awake", "smoothWifi"].contains(t) else { return }
            DispatchQueue.main.async { scroller.scrollTo(t, anchor: .center) }
        }
        }
    }
}

/// The phone's quick actions, inside the phone's own panel: mirror first, then sending, then finding it.
struct PhoneActions: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var nav: MainWindowController.Nav
    @State private var asking = ProcessInfo.processInfo.environment["PHONECAST_TEST_ASKING"] != nil  // UI test: show the waiting state
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            // The one bit of delight: after the click the button says what happens next (tap Start on the phone)
            // until the picture arrives, then turns into "Show mirror". Feedback, not decoration.
            Button {
                if !store.phoneCasting { asking = true; DispatchQueue.main.asyncAfter(deadline: .now() + 20) { asking = false } }
                Hub.shared.mirror()
            } label: {
                Group {
                    if asking && !store.phoneCasting {
                        Label { Text(tr("Tap “Start now” on the phone")) } icon: { ProgressView().controlSize(.small) }
                    } else {
                        Label(store.phoneCasting ? "Show mirror" : "Mirror phone", systemImage: "rectangle.on.rectangle")
                    }
                }
                .frame(maxWidth: .infinity)
                .contentTransition(.opacity)
                .animation(.easeOut(duration: 0.2), value: asking)
            }
            .onChange(of: store.phoneCasting) { _, on in if on { asking = false } }
            .buttonStyle(.borderedProminent).controlSize(.large)
            .keyboardShortcut("m", modifiers: [.command, .shift])
            .help(store.phoneCasting ? "Show mirror (⇧⌘M)" : "Mirror phone (⇧⌘M)")
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 8), GridItem(.flexible(), spacing: 8)], spacing: 8) {
                action("Send files…", "square.and.arrow.up") { Hub.shared.chooseFiles(nil) }
                action("Send clipboard", "doc.on.clipboard") { Hub.shared.sendClipboard(nil) }
                action("Tab to phone", "safari") { Continuity.sendTabToPhone() }
                action("New message", "square.and.pencil") { nav.section = .messages }
                action(store.ringing ? "Stop ringing" : "Find phone", store.ringing ? "bell.slash" : "bell.and.waves.left.and.right") { Hub.shared.ring(!store.ringing) }
                action("Show on map", "map") { Continuity.locatePhone() }
                action("Phone in Finder", "externaldrive.connected.to.line.below") { Continuity.openInFinder() }
                action("Phone camera", "video") { CameraWindow.open() }
            }
            PhoneWebRow()
        }
        .disabled(!store.connected)
    }
    private func action(_ title: String, _ symbol: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) { Label(tr(title), systemImage: symbol).frame(maxWidth: .infinity, alignment: .leading) }
            .help(tr(title))
    }
}

/// "Continue on the Mac": the website the phone's browser has open, with a button to open it here.
struct PhoneWebRow: View {
    @EnvironmentObject var store: Store
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: "globe").foregroundStyle(store.phoneWeb?.front == true ? Color.accentColor : .secondary)
            if let w = store.phoneWeb {
                VStack(alignment: .leading, spacing: 1) {
                    Text(w.short).lineLimit(1).truncationMode(.middle).help(w.url.absoluteString)
                    Text(w.front ? tr("Open on the phone now · %@", w.app)
                                 : tr("%@ · %@", w.app, RelativeDateTimeFormatter().localizedString(for: w.at, relativeTo: Date())))
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button("Open on Mac") { Hub.shared.openPhoneWebNow() }.keyboardShortcut("o", modifiers: [.command, .shift])
            } else {
                Text(store.phoneControl ? "No website open on the phone right now" : "Allow “Mouse & keyboard” on the phone to see its open website")
                    .foregroundStyle(.secondary)
                Spacer()
            }
        }
        .padding(.top, 4)
    }
}

/// What the phone is playing, with play/pause and skip (v0.3).
struct NowPlayingCard: View {
    let np: Store.NowPlaying
    var body: some View {
        HStack(spacing: 14) {
            Group {
                if let art = np.art { Image(nsImage: art).resizable().aspectRatio(contentMode: .fill) }
                else { Image(systemName: "music.note").font(.title2).foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity).background(.quaternary) }
            }
            .frame(width: 56, height: 56).clipShape(RoundedRectangle(cornerRadius: 8))
            VStack(alignment: .leading, spacing: 2) {
                Text(np.title).font(.headline).lineLimit(1)
                Text([np.artist, np.app].filter { !$0.isEmpty }.joined(separator: " · ")).font(.callout).foregroundStyle(.secondary).lineLimit(1)
            }
            Spacer()
            HStack(spacing: 18) {
                Button { Hub.shared.mediaCommand("prev") } label: { Image(systemName: "backward.fill") }
                Button { Hub.shared.mediaCommand("toggle") } label: { Image(systemName: np.playing ? "pause.fill" : "play.fill").font(.title2) }
                Button { Hub.shared.mediaCommand("next") } label: { Image(systemName: "forward.fill") }
            }
            .buttonStyle(.plain).font(.title3)
        }
        .padding(12)
        .background(.background.secondary, in: RoundedRectangle(cornerRadius: 12))
    }
}

struct Panel<Content: View>: View {
    let title: String
    let symbol: String
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Label(tr(title), systemImage: symbol).font(.headline)
            content
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.background.secondary, in: RoundedRectangle(cornerRadius: 12))
    }
}

/// A row with a small capacity bar (battery, CPU, memory, heat).
struct BarRow: View {
    let k: String, frac: Double, v: String, tint: Color
    init(_ k: String, _ frac: Double, _ v: String, tint: Color) { self.k = k; self.frac = frac; self.v = v; self.tint = tint }
    var body: some View {
        HStack(spacing: 10) {
            Text(tr(k)).foregroundStyle(.secondary)
            Spacer(minLength: 12)
            Capsule().fill(.quaternary).frame(width: 70, height: 6)
                .overlay(alignment: .leading) { Capsule().fill(tint).frame(width: 70 * max(0.04, min(1, frac)), height: 6) }
            Text(v).monospacedDigit().frame(minWidth: 70, alignment: .trailing)
        }.font(.callout)
    }
}

/// "18.4 W · full in 1 h 12 min (22:58)" from the phone's STATUS (watts/fullMin/fullBy, PhoneCast 0.18.0+);
/// nil when the phone isn't plugged in or doesn't send them.
func phoneChargeText(_ s: [String: Any]) -> String? {
    guard s["charging"] as? Bool ?? false else { return nil }
    var parts: [String] = []
    if let w = (s["watts"] as? NSNumber)?.doubleValue {
        if w >= 0.1 { parts.append(String(format: "%.1f W", w)) }
        else if w <= -0.1 { parts.append(tr("using %@ more than the charger gives", String(format: "%.1f W", -w))) }
    }
    if s["fullBy"] as? String == "full" { parts.append(tr("full")) }
    else if let m = (s["fullMin"] as? NSNumber)?.intValue, m > 0 {
        let d = m >= 60 ? "\(m / 60) h \(m % 60) min" : "\(m) min"
        let at = DateFormatter.localizedString(from: Date().addingTimeInterval(Double(m) * 60), dateStyle: .none, timeStyle: .short)
        parts.append(tr("full in %@ (%@)", (s["fullBy"] as? String == "android" ? "" : "~") + d, at))
    }
    return parts.isEmpty ? nil : parts.joined(separator: " · ")
}

struct Row: View {
    let k: String, v: String
    init(_ k: String, _ v: String) { self.k = k; self.v = v }
    var body: some View {
        HStack { Text(tr(k)).foregroundStyle(.secondary); Spacer(); Text(tr(v)).monospacedDigit() }.font(.callout)
    }
}

// MARK: mirror

struct MirrorView: View {
    @EnvironmentObject var store: Store
    var body: some View {
        Placeholder(symbol: "rectangle.on.rectangle", title: store.phoneCasting ? "The phone is sharing its screen" : "Mirror the phone",
                    text: store.phoneCasting
                        ? "Open the mirror window to see and control it with mouse and keyboard."
                        : "Pockdoor asks the phone to share its screen. Tap “Start now” on the phone once. Faster on the phone: the “Cast to Mac” Quick Settings tile.",
                    action: (store.phoneCasting ? "Open mirror window" : "Mirror phone", { Hub.shared.mirror() }))
    }
}

// MARK: notifications

struct NotificationsView: View {
    @EnvironmentObject var store: Store
    @State private var replyTo: String?
    @State private var text = ""
    var body: some View {
        VStack(spacing: 0) {
            if store.notifications.isEmpty {
                Placeholder(symbol: "bell.slash", title: "No notifications",
                            text: store.perms["notifications"] == false
                                ? "Allow notification access in the Pockdoor app on the phone."
                                : "Notifications from the phone show up here and as banners.")
            } else {
                List(store.notifications) { n in
                    HStack(alignment: .top, spacing: 10) {
                        AppIcon(image: store.icons[n.pkg], size: 30)
                        VStack(alignment: .leading, spacing: 3) {
                            HStack {
                                Text(n.app).font(.caption).foregroundStyle(.secondary)
                                Spacer()
                                Text(when(n.date)).font(.caption2).foregroundStyle(.tertiary)
                            }
                            if !n.title.isEmpty { Text(n.title).font(.headline) }
                            if !n.text.isEmpty { Text(n.text).textSelection(.enabled) }
                            if replyTo == n.key {
                                HStack {
                                    TextField("Reply…", text: $text).textFieldStyle(.roundedBorder).onSubmit { send(n) }
                                    Button("Send") { send(n) }.disabled(text.isEmpty)
                                    Button("Cancel") { replyTo = nil }
                                }
                            } else {
                                HStack(spacing: 8) {
                                    if n.canReply { Button("Reply") { replyTo = n.key; text = "" } }
                                    Button("Open on phone") { store.open(n) }
                                    Button("Clear") { store.dismiss(n) }
                                }
                                .controlSize(.small).buttonStyle(.borderless)
                            }
                        }
                    }
                    .padding(.vertical, 4)
                    .contextMenu {
                        Button(store.mutedApps.contains(n.pkg) ? "Show banners from \(n.app)" : "No banners from \(n.app)") {
                            if store.mutedApps.contains(n.pkg) { store.mutedApps.remove(n.pkg) } else { store.mutedApps.insert(n.pkg) }
                        }
                        Button("Copy text") { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(n.title + "\n" + n.text, forType: .string) }
                    }
                }
            }
        }
        .toolbar {
            ToolbarItemGroup {
                if store.quietNow { Text("Quiet hours").font(.caption).foregroundStyle(.secondary) }
                HStack(spacing: 6) {   // the toolbar hides a toggle's own label, so the words sit beside it
                    Text(tr("Mute all")).foregroundStyle(.secondary)
                    Toggle("Mute all", isOn: $store.muteAll).toggleStyle(.switch).controlSize(.small).labelsHidden()
                }
                Button("Clear all") { store.clearAll() }.disabled(store.notifications.isEmpty)
            }
        }
    }
    private func send(_ n: PhoneNotif) { guard !text.isEmpty else { return }; store.reply(n, text); replyTo = nil; text = "" }
}

// MARK: messages

struct MessagesView: View {
    @EnvironmentObject var store: Store
    @State private var selected: Int64?
    @State private var composing = false
    @State private var search = ""

    var body: some View {
        Gate(section: "sms", what: "messages", perm: "sms") {
            HSplitView {
                VStack(spacing: 0) {
                    HStack {
                        TextField("Search", text: $search).textFieldStyle(.roundedBorder)
                    }
                    .padding(8)
                    List(filtered, selection: $selected) { t in
                        VStack(alignment: .leading, spacing: 2) {
                            HStack {
                                Text(t.title).font(.headline).lineLimit(1)
                                Spacer()
                                Text(when(t.date)).font(.caption2).foregroundStyle(.secondary)
                            }
                            HStack {
                                Text((t.mine ? "You: " : "") + t.snippet).font(.callout).foregroundStyle(.secondary).lineLimit(2)
                                if t.unread > 0 { Spacer(); Text("\(t.unread)").font(.caption2.bold()).padding(.horizontal, 6).padding(.vertical, 1).background(Color.accentColor, in: Capsule()).foregroundStyle(.white) }
                            }
                        }
                        .padding(.vertical, 3)
                        .tag(t.id)
                    }
                }
                .frame(minWidth: 240, idealWidth: 290, maxWidth: 380)

                Group {
                    if composing {
                        NewMessageView(to: prefill) { composing = false; prefill = "" }.id(prefill)
                    } else if let id = selected, let t = store.threads.first(where: { $0.id == id }) {
                        ThreadView(thread: t)
                    } else {
                        Placeholder(symbol: "message", title: "Messages", text: "SMS from the phone. Pick a conversation or start a new one.\nChats in WhatsApp, Signal or RCS are answered from Notifications.")
                    }
                }
                .frame(minWidth: 340, maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .onAppear { if store.threads.isEmpty { store.loadThreads() } }
        .toolbar {
            ToolbarItemGroup {
                Button { store.loadThreads() } label: { Label("Refresh", systemImage: "arrow.clockwise") }.help("Refresh")
                Button { composing = true; selected = nil } label: { Label("New message", systemImage: "square.and.pencil") }.help("New message")
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .openThread)) { n in
            if let id = n.object as? Int64 { selected = id; composing = false }
            else if let num = n.object as? String { prefill = num; composing = true; selected = nil }
        }
    }
    @State private var prefill = ""

    private var filtered: [SmsThread] {
        search.isEmpty ? store.threads : store.threads.filter { $0.title.localizedCaseInsensitiveContains(search) || $0.snippet.localizedCaseInsensitiveContains(search) }
    }
}

struct ThreadView: View {
    @EnvironmentObject var store: Store
    let thread: SmsThread
    @State private var text = ""
    var body: some View {
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading) {
                    Text(thread.title).font(.headline)
                    if !thread.name.isEmpty { Text(thread.address).font(.caption).foregroundStyle(.secondary) }
                }
                Spacer()
                Button { store.dial(thread.address) } label: { Image(systemName: "phone") }.help("Call from the phone")
            }
            .padding(12)
            Divider()
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 6) {
                        ForEach(store.messages[thread.id] ?? []) { m in
                            HStack {
                                if m.mine { Spacer(minLength: 60) }
                                VStack(alignment: m.mine ? .trailing : .leading, spacing: 2) {
                                    if let t = m.thumb {
                                        // MMS picture: click for the full one
                                        Image(nsImage: t).resizable().aspectRatio(contentMode: .fit)
                                            .frame(maxWidth: 240, maxHeight: 320)
                                            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                                            .onTapGesture { if let u = m.image { Hub.shared.fetchFile("photo.get", ["uri": u], keep: false) { QuickLook.shared.show($0) } } }
                                            .help("Click to open")
                                    }
                                    if !m.text.isEmpty {
                                    Text(m.text).textSelection(.enabled)
                                        .padding(.horizontal, 12).padding(.vertical, 7)
                                        .background(m.mine ? Color.accentColor : Color.secondary.opacity(0.18), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                                        .foregroundStyle(m.mine ? .white : .primary)
                                    }
                                    Text(when(m.date)).font(.caption2).foregroundStyle(.tertiary)
                                }
                                if !m.mine { Spacer(minLength: 60) }
                            }
                            .id(m.id)
                        }
                    }
                    .padding(12)
                }
                .onChange(of: store.messages[thread.id]?.last?.id) { _, last in if let last { proxy.scrollTo(last, anchor: .bottom) } }
                .onAppear { if let last = store.messages[thread.id]?.last?.id { proxy.scrollTo(last, anchor: .bottom) } }
            }
            Divider()
            HStack {
                TextField("Text message", text: $text, axis: .vertical).textFieldStyle(.roundedBorder).lineLimit(1...5)
                    .onSubmit(send)
                Button("Send", action: send).keyboardShortcut(.return, modifiers: .command).disabled(text.trimmingCharacters(in: .whitespaces).isEmpty)
            }
            .padding(10)
        }
        .onAppear { store.loadThread(thread.id) }
        .onChange(of: thread.id) { _, id in store.loadThread(id) }
        .onChange(of: thread.date) { _, _ in store.loadThread(thread.id) }
    }
    private func send() {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        store.sendSms(to: thread.address, text: t, thread: thread.id)
        text = ""
    }
}

struct NewMessageView: View {
    @EnvironmentObject var store: Store
    @State var to: String
    let done: () -> Void
    @State private var text = ""
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("New message").font(.title2.bold())
            TextField("To: name or number", text: $to).textFieldStyle(.roundedBorder)
            if !to.isEmpty, number == nil || !matches.isEmpty {
                List(matches.prefix(8), id: \.1) { m in
                    Button { to = m.1 } label: { HStack { Text(m.0); Spacer(); Text(m.1).foregroundStyle(.secondary) } }.buttonStyle(.plain)
                }
                .frame(height: min(200, CGFloat(matches.prefix(8).count) * 28 + 10))
            }
            TextField("Message", text: $text, axis: .vertical).textFieldStyle(.roundedBorder).lineLimit(3...8)
            HStack {
                Spacer()
                Button("Cancel", action: done)
                Button("Send") {
                    guard let n = number else { return }
                    store.sendSms(to: n, text: text, thread: nil); done()
                }
                .keyboardShortcut(.defaultAction).disabled(number == nil || text.isEmpty)
            }
            Spacer()
        }
        .padding(20)
        .onAppear { if store.contacts.isEmpty { store.loadContacts() } }
    }
    private var number: String? {
        let digits = to.filter { $0.isNumber || $0 == "+" }
        return digits.count >= 3 && digits.count >= to.filter { !$0.isWhitespace && $0 != "-" && $0 != "/" }.count ? digits : nil
    }
    private var matches: [(String, String)] {
        store.contacts.filter { $0.name.localizedCaseInsensitiveContains(to) || $0.numbers.contains { $0.n.contains(to) } }
            .flatMap { c in c.numbers.map { (c.name, $0.n) } }
    }
}

// MARK: calls

struct CallsView: View {
    @EnvironmentObject var store: Store
    @State private var dialNumber = ""
    var body: some View {
        Gate(section: "calls", what: "calls", perm: "calls") {
            VStack(spacing: 0) {
                if let c = store.call {
                    HStack {
                        Image(systemName: "phone.fill").foregroundStyle(.green)
                        Text((c["state"] == "ringing" ? "Incoming: " : "On a call: ") + (c["name"].flatMap { $0.isEmpty ? nil : $0 } ?? c["number"] ?? ""))
                        Spacer()
                        if c["state"] == "ringing" { Button("Answer") { store.answer() } }
                        Button(c["state"] == "ringing" ? "Decline" : "End") { store.hangUp() }
                    }
                    .padding(12).background(.green.opacity(0.1))
                }
                HStack {
                    TextField("Number to call", text: $dialNumber).textFieldStyle(.roundedBorder).onSubmit(dial)
                    Button { dial() } label: { Label("Call", systemImage: "phone.fill") }.disabled(dialNumber.isEmpty)
                }
                .padding(12)
                Text("Calls are placed and answered on the phone; talk with the phone or its headset.").font(.caption).foregroundStyle(.secondary).padding(.bottom, 6)
                Divider()
                List(store.calls) { c in
                    HStack {
                        Image(systemName: c.type == "in" ? "phone.arrow.down.left" : c.type == "out" ? "phone.arrow.up.right" : "phone.down")
                            .foregroundStyle(c.type == "missed" || c.type == "rejected" ? .red : .secondary).frame(width: 22)
                        VStack(alignment: .leading) {
                            Text(c.name.isEmpty ? c.number : c.name).foregroundStyle(c.type == "missed" ? .red : .primary)
                            if !c.name.isEmpty { Text(c.number).font(.caption).foregroundStyle(.secondary) }
                        }
                        Spacer()
                        if c.duration > 0 { Text(Duration.seconds(c.duration).formatted(.time(pattern: .minuteSecond))).font(.caption).foregroundStyle(.secondary).monospacedDigit() }
                        Text(when(c.date)).font(.caption).foregroundStyle(.secondary).frame(width: 80, alignment: .trailing)
                        Button { store.dial(c.number) } label: { Image(systemName: "phone") }.buttonStyle(.borderless).help("Call back")
                    }
                }
            }
        }
        .onAppear { if store.calls.isEmpty { store.loadCalls() } }
        .toolbar {
            ToolbarItemGroup {
                Button { store.loadCalls() } label: { Label("Refresh", systemImage: "arrow.clockwise") }.help("Refresh")
            }
        }
    }
    private func dial() { guard !dialNumber.isEmpty else { return }; store.dial(dialNumber); dialNumber = "" }
}

// MARK: contacts

struct ContactsView: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var nav: MainWindowController.Nav
    @State private var search = ""
    var body: some View {
        Gate(section: "contacts", what: "contacts", perm: "contacts") {
            VStack(spacing: 0) {
                TextField("Search \(store.contacts.count) contacts", text: $search).textFieldStyle(.roundedBorder).padding(12)
                List(filtered) { c in
                    HStack(alignment: .top) {
                        Text(String(c.name.prefix(1)).uppercased()).font(.headline).frame(width: 32, height: 32)
                            .background(Color.accentColor.opacity(0.18), in: Circle())
                        VStack(alignment: .leading, spacing: 3) {
                            Text(c.name).font(.headline)
                            ForEach(c.numbers, id: \.n) { num in
                                HStack {
                                    Text(num.n).textSelection(.enabled).monospacedDigit()
                                    if !num.label.isEmpty { Text(num.label).font(.caption).foregroundStyle(.secondary) }
                                    Spacer()
                                    Button { store.dial(num.n) } label: { Image(systemName: "phone") }.help("Call")
                                    Button { compose(num.n) } label: { Image(systemName: "message") }.help("Text")
                                }
                                .buttonStyle(.borderless)
                            }
                        }
                    }
                    .padding(.vertical, 2)
                }
            }
        }
        .onAppear { if store.contacts.isEmpty { store.loadContacts() } }
    }
    private var filtered: [Contact] {
        search.isEmpty ? store.contacts : store.contacts.filter { $0.name.localizedCaseInsensitiveContains(search) || $0.numbers.contains { $0.n.contains(search) } }
    }
    private func compose(_ n: String) {
        let digits = n.filter { $0.isNumber }
        if let t = store.threads.first(where: { $0.address.filter(\.isNumber).hasSuffix(String(digits.suffix(9))) }) {
            nav.section = .messages
            DispatchQueue.main.async { NotificationCenter.default.post(name: .openThread, object: t.id) }
        } else {
            nav.section = .messages
            DispatchQueue.main.async { NotificationCenter.default.post(name: .openThread, object: n) }
        }
    }
}

extension Notification.Name { static let openThread = Notification.Name("pc.openThread") }

// MARK: photos

struct PhotosView: View {
    @EnvironmentObject var store: Store
    @State private var selection = Set<String>()
    @State private var hoverTask: Task<Void, Never>?
    var body: some View {
        Gate(section: "photos", what: "photos", perm: "photos") {
            VStack(spacing: 0) {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 130), spacing: 4)], spacing: 4) {
                        ForEach(store.photos) { p in
                            ZStack(alignment: .bottomTrailing) {
                                Group {
                                    if let t = p.thumb { Image(nsImage: t).resizable().scaledToFill() }
                                    else { Rectangle().fill(.quaternary) }
                                }
                                .frame(minWidth: 0, maxWidth: .infinity).frame(height: 130).clipped()
                                if p.video { Image(systemName: "play.circle.fill").font(.title3).foregroundStyle(.white).shadow(radius: 2).padding(6) }
                                if selection.contains(p.uri) {
                                    Image(systemName: "checkmark.circle.fill").font(.title3).foregroundStyle(.white, Color.accentColor).padding(6)
                                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                                }
                            }
                            .overlay(selection.contains(p.uri) ? RoundedRectangle(cornerRadius: 0).stroke(Color.accentColor, lineWidth: 3) : nil)
                            .contentShape(Rectangle())
                            .onTapGesture(count: 2) { preview(p) }
                            .onTapGesture {
                                if NSEvent.modifierFlags.contains(.command) || !selection.isEmpty {
                                    if selection.contains(p.uri) { selection.remove(p.uri) } else { selection.insert(p.uri) }
                                } else { preview(p) }
                            }
                            .contextMenu {
                                Button("Open") { preview(p) }
                                Button("Save to Downloads") { save([p.uri]) }
                                Button(selection.contains(p.uri) ? "Deselect" : "Select") {
                                    if selection.contains(p.uri) { selection.remove(p.uri) } else { selection.insert(p.uri) }
                                }
                            }
                            .help("\(p.name) · \(bytes(p.size)) · \(when(p.date)) · drag into a folder or chat")
                            .onHover { inside in
                                // fetch the full file while the pointer rests on it, so a drag hands over a real file
                                hoverTask?.cancel(); hoverTask = nil
                                if inside { hoverTask = Task { try? await Task.sleep(for: .milliseconds(120)); if !Task.isCancelled { PhotoCache.shared.prefetch(p) } } }
                                else { PhotoCache.shared.unhover(p) }
                            }
                            .onDrag { PhotoCache.shared.dragItem(p) } preview: {
                                Group {
                                    if let t = p.thumb { Image(nsImage: t).resizable().scaledToFill() } else { Rectangle().fill(.quaternary) }
                                }
                                .frame(width: 96, height: 96).clipShape(RoundedRectangle(cornerRadius: 6))
                            }
                            .onAppear {
                                // pull visible photos in the background: chats only accept a real file, not a promise
                                PhotoCache.shared.want(p)
                                if p.id == store.photos.last?.id { store.loadPhotos(more: true) }
                            }
                            .onDisappear { PhotoCache.shared.unwant(p) }
                        }
                    }
                    .padding(4)
                    if store.loading.contains("photos") { ProgressView().padding() }
                }
            }
        }
        .onAppear { if store.photos.isEmpty { store.loadPhotos() } }
        // new photos on the phone show up by themselves while this pane is open
        .task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(4))
                if !Task.isCancelled { store.checkNewPhotos() }
            }
        }
        .toolbar {
            ToolbarItemGroup {
                if !selection.isEmpty {
                    Button("Save \(selection.count) to Downloads") { save(Array(selection)) }
                }
                Button { store.loadPhotos() } label: {
                    HStack(spacing: 6) {
                        Text(tr("%@ photos and videos", "\(store.photos.count)\(store.photosDone ? "" : "+")"))
                            .lineLimit(1).fixedSize()
                        Image(systemName: "arrow.clockwise")
                    }
                    .padding(.horizontal, 6)
                    .contentShape(Rectangle())
                }
                .help("Reload all photos (new ones also appear by themselves)")
            }
        }
    }

    private func preview(_ p: PhonePhoto) {
        Hub.shared.fetchFile("photo.get", ["uri": p.uri], keep: false) { url in QuickLook.shared.show(url) }
    }

    private func save(_ uris: [String]) {
        for u in uris { Hub.shared.fetchFile("photo.get", ["uri": u], keep: true) { url in if uris.count == 1 { NSWorkspace.shared.activateFileViewerSelecting([url]) } } }
        selection.removeAll()
    }
}

/// Full-size copies of phone photos in a temp folder, so they can be dragged out of the Photos grid
/// into Finder, Mail, a chat or a browser. Hovering prefetches; a drag before the file is here
/// hands over a file promise that receivers like Finder wait for.
/// The folder holds at most `diskLimit` (least recently used out, DiskLRU.swift) and is emptied at launch.
/// A download nobody needs any more (tile scrolled away, pointer left, no drag waiting) is stopped on the phone.
final class PhotoCache {
    static let shared = PhotoCache()
    private static let diskLimit: Int64 = 500 << 20
    private let disk = DiskLRU(dir: FileManager.default.temporaryDirectory.appendingPathComponent("PhoneCast-PhotoCache"),
                               limit: PhotoCache.diskLimit)
    private var waiting: [String: [(URL?) -> Void]] = [:]
    private var tokens: [String: UUID] = [:]
    /// The phone request carrying each download (to stop it).
    private var reqs: [String: Int] = [:]
    /// Waiters that really need the file (a drag); background and hover waiters don't keep a download alive.
    private var hard: [String: Int] = [:]
    /// On-screen tiles the background queue would fetch, and the tile under the pointer.
    private var visible = Set<String>()
    private var hovered = Set<String>()
    private static let prefetchLimit: Int64 = 60 << 20     // don't pull big videos just because the pointer passed over them

    /// First use is at launch (main.swift): whatever is in the folder is from an earlier run.
    private init() { disk.reset() }

    func cached(_ uri: String) -> URL? { disk.url(uri) }

    func prefetch(_ p: PhonePhoto) {
        guard p.size <= Self.prefetchLimit || p.size <= 0 else { return }
        hovered.insert(p.uri)
        queue.removeAll { $0.uri == p.uri }
        get(p.uri) { _ in }
    }

    // Background queue for photos on screen: one download at a time, so the link isn't flooded and a hovered
    // photo (prefetch above) still comes first. Tiles that scroll away drop out of the queue.
    private var queue: [PhonePhoto] = []
    private var queueBusy = false
    private static let backgroundLimit: Int64 = 25 << 20

    func want(_ p: PhonePhoto) {
        if !p.video, p.size <= Self.backgroundLimit { visible.insert(p.uri) }
        guard !p.video, p.size <= Self.backgroundLimit, cached(p.uri) == nil, waiting[p.uri] == nil,
              !queue.contains(where: { $0.uri == p.uri }) else { return }
        queue.append(p)
        pump()
    }

    func unwant(_ p: PhonePhoto) {
        queue.removeAll { $0.uri == p.uri }
        visible.remove(p.uri); dropIfUnwanted(p.uri)
    }

    /// The pointer left the tile.
    func unhover(_ p: PhonePhoto) { hovered.remove(p.uri); dropIfUnwanted(p.uri) }

    /// A download in flight that no tile, hover or drag wants any more: the phone stops sending (FILE_STOP, if it
    /// understands it), the partial file goes, and every waiter gets nil.
    private func dropIfUnwanted(_ uri: String) {
        guard let token = tokens[uri], hard[uri, default: 0] == 0, !visible.contains(uri), !hovered.contains(uri) else { return }
        if let req = reqs[uri] { Hub.shared.cancelFetch(req) }   // its `failed` completes with nil
        complete(uri, token, nil)
    }

    private func pump() {
        guard !queueBusy, !queue.isEmpty else { return }
        let p = queue.removeFirst()
        if cached(p.uri) != nil { pump(); return }
        queueBusy = true
        get(p.uri) { [weak self] _ in self?.queueBusy = false; self?.pump() }
    }

    /// `hard`: the caller really needs it (a drag); otherwise it's a background/hover fetch that may be dropped.
    /// `done` always runs once: with the file, or nil when it failed, was dropped or timed out.
    func get(_ uri: String, hard needed: Bool = false, _ done: @escaping (URL?) -> Void) {
        if let u = cached(uri) { if needed { disk.pin(uri) }; done(u); return }
        if needed { hard[uri, default: 0] += 1 }
        if waiting[uri] != nil { waiting[uri]!.append(done); return }
        waiting[uri] = [done]
        let token = UUID(); tokens[uri] = token
        let finish: (URL?) -> Void = { [weak self] u in self?.complete(uri, token, u) }
        reqs[uri] = Hub.shared.fetchFile("photo.get", ["uri": uri], keep: false, quiet: true, into: disk.dir,
                                         failed: { finish(nil) }) { u in
            // HEIC opens fine on the Mac, but most chats and websites refuse it: hand over a JPEG instead
            guard ["heic", "heif"].contains(u.pathExtension.lowercased()) else { finish(u); return }
            DispatchQueue.global(qos: .userInitiated).async {
                let jpg = Self.jpeg(u)
                DispatchQueue.main.async { finish(jpg ?? u) }
            }
        }
        watchdog(uri, token)
    }

    /// A phone that never answers must not leave a drag hanging forever: after 120 s without the transfer running,
    /// give up (and stop it). A transfer that's still moving is left alone (a stall is caught by Hub's 60 s idle check).
    private func watchdog(_ uri: String, _ token: UUID) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 120) { [weak self] in
            guard let self, self.tokens[uri] == token else { return }
            if let req = self.reqs[uri] {
                if Hub.shared.fetchInFlight(req) { self.watchdog(uri, token); return }
                Hub.shared.cancelFetch(req)
            }
            self.complete(uri, token, nil)
        }
    }

    private func complete(_ uri: String, _ token: UUID, _ u: URL?) {
        guard tokens[uri] == token, let list = waiting.removeValue(forKey: uri) else {
            if let u { disk.discard(u) }   // arrived after it was given up: don't leave it lying around
            return
        }
        tokens[uri] = nil; reqs[uri] = nil
        let pinned = hard.removeValue(forKey: uri) != nil
        if let u { disk.add(uri, u, pinFor: pinned ? 60 : 0) }
        let retained = u == nil ? nil : disk.url(uri)
        list.forEach { $0(retained) }
    }

    private static func jpeg(_ src: URL) -> URL? {
        guard let s = CGImageSourceCreateWithURL(src as CFURL, nil) else { return nil }
        let dst = src.deletingPathExtension().appendingPathExtension("jpg")
        guard let d = CGImageDestinationCreateWithURL(dst as CFURL, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImageFromSource(d, s, 0, [kCGImageDestinationLossyCompressionQuality: 0.92] as CFDictionary)
        guard CGImageDestinationFinalize(d) else { return nil }
        try? FileManager.default.removeItem(at: src)
        return dst
    }

    func dragItem(_ p: PhonePhoto) -> NSItemProvider {
        if let u = cached(p.uri), let item = NSItemProvider(contentsOf: u) {
            disk.pin(p.uri)   // the receiver reads it after the drop: not evicted meanwhile
            item.suggestedName = u.deletingPathExtension().lastPathComponent
            return item
        }
        get(p.uri, hard: true) { _ in }   // the drag needs it: start now, and no scroll/hover-out may stop it
        let ext = (p.name as NSString).pathExtension
        let heic = ["heic", "heif"].contains(ext.lowercased())       // arrives converted to JPEG, see get()
        let type = heic ? .jpeg : UTType(filenameExtension: ext) ?? (p.video ? .movie : .image)
        let item = NSItemProvider()
        item.suggestedName = (p.name as NSString).deletingPathExtension
        item.registerFileRepresentation(forTypeIdentifier: type.identifier, fileOptions: [], visibility: .all) { [weak self] done in
            DispatchQueue.main.async {
                guard let self else { done(nil, false, nil); return }
                self.get(p.uri, hard: true) { u in
                    done(u, false, u == nil ? NSError(domain: "PhoneCast", code: 1,
                        userInfo: [NSLocalizedDescriptionKey: "Couldn't get the photo from the phone"]) : nil)
                }
            }
            return nil
        }
        return item
    }
}

/// Expandable sections where the whole title row toggles, not just the tiny arrow; the arrow only shows that it opens.
struct WideDisclosureStyle: DisclosureGroupStyle {
    func makeBody(configuration: Configuration) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Button {
                withAnimation(.easeInOut(duration: 0.18)) { configuration.isExpanded.toggle() }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "chevron.right")
                        .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                        .rotationEffect(.degrees(configuration.isExpanded ? 90 : 0))
                        .frame(width: 12)
                    configuration.label
                    Spacer(minLength: 0)
                }
                .padding(.vertical, 4)
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if configuration.isExpanded {
                configuration.content.padding(.leading, 18)
            }
        }
    }
}

/// Quick Look preview of downloaded files.
final class QuickLook: NSObject, QLPreviewPanelDataSource {
    static let shared = QuickLook()
    private var url: URL?
    func show(_ u: URL) {
        url = u
        guard let p = QLPreviewPanel.shared() else { NSWorkspace.shared.open(u); return }
        p.dataSource = self
        p.reloadData()
        p.makeKeyAndOrderFront(nil)
    }
    func numberOfPreviewItems(in panel: QLPreviewPanel!) -> Int { url == nil ? 0 : 1 }
    func previewPanel(_ panel: QLPreviewPanel!, previewItemAt index: Int) -> QLPreviewItem! { url as NSURL? }
}

// MARK: files

struct FilesView: View {
    @EnvironmentObject var store: Store
    @State private var selected: String?
    @State private var dropping = false
    var body: some View {
        Gate(section: "files", what: "file browsing", perm: "files") {
            VStack(spacing: 0) {
                HStack(spacing: 6) {
                    Button { up() } label: { Image(systemName: "chevron.left") }.disabled(store.filePath.isEmpty)
                    Button { store.loadFiles("") } label: { Image(systemName: "house") }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 2) {
                            Text("Phone").foregroundStyle(.secondary)
                            ForEach(Array(crumbs.enumerated()), id: \.offset) { i, c in
                                Image(systemName: "chevron.right").font(.caption2).foregroundStyle(.tertiary)
                                Button(c) { store.loadFiles(crumbs.prefix(i + 1).joined(separator: "/")) }.buttonStyle(.plain)
                            }
                        }
                    }
                    Spacer()
                }
                .padding(12)
                Divider()
                Table(store.files, selection: $selected) {
                    TableColumn("Name") { f in
                        Label(f.name, systemImage: f.dir ? "folder.fill" : icon(f.name)).foregroundStyle(f.dir ? Color.accentColor : .primary)
                    }
                    TableColumn("Size") { f in Text(f.dir ? "\(f.size) items" : bytes(f.size)).foregroundStyle(.secondary).monospacedDigit() }.width(100)
                    TableColumn("Modified") { f in Text(f.date.formatted(date: .abbreviated, time: .shortened)).foregroundStyle(.secondary) }.width(160)
                }
                .contextMenu(forSelectionType: String.self) { ids in
                    if let id = ids.first, let f = store.files.first(where: { $0.name == id }) {
                        if f.dir { Button("Open") { store.loadFiles(join(f.name)) } }
                        else { Button("Quick Look") { fetch(f, keep: false) } }
                        Button(f.dir ? "Download as .zip" : "Download") { fetch(f, keep: true) }
                        Divider()
                        Button("Delete on phone…", role: .destructive) { delete(f) }
                    }
                } primaryAction: { ids in
                    guard let id = ids.first, let f = store.files.first(where: { $0.name == id }) else { return }
                    if f.dir { store.loadFiles(join(f.name)) } else { fetch(f, keep: false) }
                }
                .overlay(dropping ? RoundedRectangle(cornerRadius: 8).stroke(Color.accentColor, lineWidth: 3).padding(4) : nil)
                .onDrop(of: [.fileURL], isTargeted: $dropping) { providers in
                    var urls: [URL] = []
                    let g = DispatchGroup()
                    for p in providers {
                        g.enter()
                        _ = p.loadObject(ofClass: URL.self) { u, _ in if let u { urls.append(u) }; g.leave() }
                    }
                    g.notify(queue: .main) { Hub.shared.sendFiles(urls, dir: store.filePath) { refresh() } }
                    return true
                }
                Text("Double-click to open · drop files here to upload into this folder").font(.caption).foregroundStyle(.secondary).padding(6)
            }
        }
        .onAppear { if store.files.isEmpty { store.loadFiles(store.filePath) } }
        .toolbar {
            ToolbarItemGroup {
                Button { refresh() } label: { Label("Refresh", systemImage: "arrow.clockwise") }.help("Refresh")
                Button { Continuity.openInFinder() } label: { Label("Open in Finder", systemImage: "externaldrive.connected.to.line.below") }
                    .help("Mount the phone's storage as a drive in Finder")
                Button { Hub.shared.choose(dir: store.filePath) { refresh() } } label: { Label("Upload here…", systemImage: "square.and.arrow.up") }
                    .labelStyle(.titleAndIcon).disabled(!store.connected)
            }
        }
    }
    private var crumbs: [String] { store.filePath.split(separator: "/").map(String.init) }
    private func join(_ n: String) -> String { store.filePath.isEmpty ? n : store.filePath + "/" + n }
    private func up() { store.loadFiles(crumbs.dropLast().joined(separator: "/")) }
    private func refresh() { store.loadFiles(store.filePath) }
    private func fetch(_ f: PhoneFile, keep: Bool) {
        Hub.shared.fetchFile("file.get", ["path": join(f.name)], keep: keep) { url in
            if keep { NSWorkspace.shared.activateFileViewerSelecting([url]) } else { QuickLook.shared.show(url) }
        }
    }
    private func delete(_ f: PhoneFile) {
        let a = NSAlert()
        a.messageText = tr("Delete “%@” on the phone?", f.name)
        a.informativeText = tr(f.dir ? "The folder and everything in it is deleted. This can't be undone." : "This can't be undone.")
        a.addButton(withTitle: tr("Delete")); a.addButton(withTitle: tr("Cancel"))
        a.buttons[0].hasDestructiveAction = true
        if a.runModal() == .alertFirstButtonReturn { Hub.shared.request("file.delete", ["path": join(f.name)]) { _ in refresh() } }
    }
    private func icon(_ name: String) -> String {
        let t = UTType(filenameExtension: (name as NSString).pathExtension)
        if t?.conforms(to: .image) == true { return "photo" }
        if t?.conforms(to: .movie) == true { return "film" }
        if t?.conforms(to: .audio) == true { return "music.note" }
        if t?.conforms(to: .archive) == true { return "doc.zipper" }
        if t?.conforms(to: .pdf) == true { return "doc.richtext" }
        return "doc"
    }
}

// MARK: apps

struct AppsView: View {
    @EnvironmentObject var store: Store
    @State private var search = ""
    var body: some View {
        Gate(section: "apps", what: "apps") {
            VStack(spacing: 0) {
                HStack {
                    TextField("Search apps", text: $search).textFieldStyle(.roundedBorder)
                }
                .padding(12)
                Text("Click an app to open it on the phone and show it here. Right-click: open it in its own window (needs USB debugging, see Settings → Advanced).").font(.caption).foregroundStyle(.secondary)
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 96), spacing: 12)], spacing: 16) {
                        ForEach(filtered) { a in
                            Button { store.openApp(a) } label: {
                                VStack(spacing: 6) {
                                    AppIcon(image: a.icon, size: 48)
                                    Text(a.name).font(.caption).lineLimit(2).multilineTextAlignment(.center)
                                }
                                .frame(width: 92)
                            }
                            .buttonStyle(.plain)
                            .contextMenu {
                                Button("Open on the phone") { store.openApp(a) }
                                Button("Open in its own window (USB debugging)") { Advanced.openAppWindow(pkg: a.pkg, name: a.name) }
                            }
                        }
                    }
                    .padding(16)
                    if store.loading.contains("apps") { ProgressView() }
                }
            }
        }
        .onAppear { if store.apps.isEmpty { store.loadApps() } }
        .toolbar {
            ToolbarItemGroup {
                Button { store.loadApps() } label: { Label("Refresh", systemImage: "arrow.clockwise") }.help("Refresh")
            }
        }
    }
    private var filtered: [PhoneApp] { search.isEmpty ? store.apps : store.apps.filter { $0.name.localizedCaseInsensitiveContains(search) } }
}

// MARK: transfers

struct TransfersView: View {
    @EnvironmentObject var store: Store
    @State private var dropping = false
    var body: some View {
        VStack(spacing: 0) {
            if store.transfers.isEmpty {
                Placeholder(symbol: "arrow.up.arrow.down", title: "Drop files here",
                            text: "They go to the phone's Downloads/PhoneCast folder. From the phone: Share → “Pockdoor to Mac”; files land in ~/Downloads.")
            } else {
                List(store.transfers) { t in
                    HStack {
                        Image(systemName: t.outgoing ? "arrow.up.circle" : "arrow.down.circle").foregroundStyle(.secondary)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(t.name).lineLimit(1)
                            if t.state == .running { ProgressView(value: t.progress).controlSize(.small) }
                            else { Text((t.state == .failed ? "Failed" : t.outgoing ? "Sent to phone" : "Received") + (t.size > 0 ? " · \(bytes(t.size))" : "") + " · \(when(t.started))")
                                .font(.caption).foregroundStyle(t.state == .failed ? .red : .secondary) }
                        }
                        Spacer()
                        if let u = t.url, t.state == .done, FileManager.default.fileExists(atPath: u.path) {
                            Button { NSWorkspace.shared.activateFileViewerSelecting([u]) } label: { Image(systemName: "magnifyingglass") }.buttonStyle(.borderless).help("Show in Finder")
                        }
                    }
                }
            }
        }
        .overlay(dropping ? RoundedRectangle(cornerRadius: 8).stroke(Color.accentColor, lineWidth: 3).padding(4) : nil)
        .onDrop(of: [.fileURL], isTargeted: $dropping) { providers in
            var urls: [URL] = []
            let g = DispatchGroup()
            for p in providers { g.enter(); _ = p.loadObject(ofClass: URL.self) { u, _ in if let u { urls.append(u) }; g.leave() } }
            g.notify(queue: .main) { Hub.shared.sendFiles(urls) }
            return true
        }
        .toolbar {
            ToolbarItemGroup {
                Button("Open Downloads") {
                    let dl = PhoneProfiles.downloadsDir
                    try? FileManager.default.createDirectory(at: dl, withIntermediateDirectories: true)
                    NSWorkspace.shared.open(dl)
                }
                Button { Hub.shared.chooseFiles(nil) } label: { Label("Send files or folders…", systemImage: "square.and.arrow.up") }
                    .labelStyle(.titleAndIcon).disabled(!store.connected)
            }
        }
    }
}

// MARK: settings

struct SettingsView: View {
    @EnvironmentObject var store: Store
    @State private var pin = UserDefaults.standard.string(forKey: "pin") ?? ""
    @State private var host = UserDefaults.standard.string(forKey: "host") ?? ""
    @State private var tailnet = UserDefaults.standard.string(forKey: "tailnetHost") ?? ""
    @State private var relayOn = Relay.enabled
    @State private var devices = Hub.shared.probes.config
    @State private var dashURL = PcDashboard.shared.base
    @State private var qr = Pairing.qrImage(size: 360)
    @State private var login = Hub.loginEnabled
    @State private var axOK = AXIsProcessTrusted()
    @State private var screenOK = CGPreflightScreenCaptureAccess()
    @State private var pairOpen = (UserDefaults.standard.string(forKey: "pin") == nil && UserDefaults.standard.string(forKey: "phoneKey") == nil) || ProcessInfo.processInfo.environment["PHONECAST_TEST_UNPAIRED"] != nil  // = unpaired
    private let unpaired = (UserDefaults.standard.string(forKey: "pin") == nil && UserDefaults.standard.string(forKey: "phoneKey") == nil) || ProcessInfo.processInfo.environment["PHONECAST_TEST_UNPAIRED"] != nil

    private var pairSection: some View {
        Section("Pair a phone") {
            // Paired already? Pairing is a one-time job, so it starts folded away.
            DisclosureGroup(isExpanded: $pairOpen) {
                HStack(alignment: .top, spacing: 18) {
                    Image(nsImage: qr).interpolation(.none).resizable().frame(width: 180, height: 180)
                        .padding(8).background(Color.white, in: RoundedRectangle(cornerRadius: 8))
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Scan this with Pockdoor on the phone").font(.headline)
                        Text("Phone app → Settings → “Scan computer's QR code”. Both sides then prove a shared key to each other on every connection: no PIN to type, and nothing secret crosses the network.")
                            .font(.callout).foregroundStyle(.secondary)
                        Text(tr(store.linkState)).font(.caption).foregroundStyle(store.connected ? .green : .secondary)
                        Button("New QR code (phones paired by QR must scan again)") {
                            Pairing.reset(); qr = Pairing.qrImage(size: 360); Hub.shared.pairingChanged()
                        }
                        .controlSize(.small)
                    }
                }
                Text("Or pair with the PIN").font(.headline).padding(.top, 8).frame(maxWidth: .infinity, alignment: .leading)
                TextField("PIN (shown in the phone app)", text: $pin)
                TextField("Phone IP address (optional, found automatically on the same Wi-Fi)", text: $host)
                TextField("Phone Tailscale address (optional, for other networks)", text: $tailnet)
                HStack {
                    Text(tr(store.linkState)).foregroundStyle(.secondary).font(.caption)
                    Spacer()
                    Button("Save and connect") {
                        let d = UserDefaults.standard
                        d.set(pin.trimmingCharacters(in: .whitespaces), forKey: "pin")
                        d.set(host.trimmingCharacters(in: .whitespaces), forKey: "host")
                        d.set(tailnet.trimmingCharacters(in: .whitespaces), forKey: "tailnetHost")
                        Hub.shared.pairingChanged()
                    }
                }
            } label: {
                if unpaired { Text(tr("Scan the QR code, or enter the PIN")) }
                else { LabeledContent(tr("Paired phone"), value: store.phoneName) }
            }
        }
    }

    private var phoneKeyShort: String {
        guard let k = UserDefaults.standard.string(forKey: "phoneKey") else { return "not paired yet" }
        return stride(from: 0, to: min(32, k.count), by: 4).map { i -> String in
            let a = k.index(k.startIndex, offsetBy: i); return String(k[a..<k.index(a, offsetBy: 4)])
        }.joined(separator: " ")
    }

    @State private var tops: [SettingsTopic: CGFloat] = [:]
    @State private var picked: (SettingsTopic, Date)?

    var body: some View {
        HStack(spacing: 0) {
            SettingsIndex(topics: SettingsTopic.allCases.filter { $0 != .pair || unpaired }, current: current) { t in
                picked = (t, Date())
                SettingsScroll.shared.jump(to: t, order: SettingsTopic.allCases, tops: { tops })
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.3) { picked = nil }
            }
            Divider()
            form
        }
    }

    /// The topic at the top of the page (or the one just clicked, which may sit too low to reach the top).
    private var current: SettingsTopic {
        if let (t, at) = picked, Date().timeIntervalSince(at) < 1.2 { return t }
        let order = SettingsTopic.allCases.filter { tops[$0] != nil }
        // scrolled to the very end: the last topics can't reach the top, so the last one in view wins
        if let sv = SettingsScroll.shared.view, let doc = sv.documentView {
            let clip = sv.contentView.bounds
            let y = doc.isFlipped ? clip.minY : doc.frame.height - clip.maxY
            if y >= doc.frame.height - clip.height - 4, let last = order.last(where: { tops[$0]! < clip.height - 40 }) { return last }
        }
        return order.last(where: { tops[$0]! <= 60 }) ?? order.first ?? .notifications
    }

    private var form: some View {
        Form {
            if unpaired { pairSection.topic(.pair) }   // a new Mac starts here
            PhonesSection()
            AccountSection()
            Button("Send to another device…") { GuestShare.open() }
            PhoneRoutinesSection().topic(.routines)
            WebcamSection().topic(.webcam)
            Section("Notifications") {
                Toggle("Show banners", isOn: Binding(get: { !store.muteAll }, set: { store.muteAll = !$0 }))
                Toggle("Show them as macOS notifications (Notification Centre, Focus)", isOn: Binding(get: { NativeNotify.shared.wanted }, set: { NativeNotify.shared.wanted = $0 }))
                Toggle("Play a sound", isOn: $store.notifSound)
                Toggle("Quiet while the phone is on Do Not Disturb", isOn: $store.followPhoneDnd)
                Toggle("Quiet hours", isOn: $store.quietHours)
                if store.quietHours {
                    HStack {
                        Picker("From", selection: $store.quietFrom) { ForEach(0..<24, id: \.self) { Text(String(format: "%02d:00", $0)).tag($0) } }
                        Picker("to", selection: $store.quietTo) { ForEach(0..<24, id: \.self) { Text(String(format: "%02d:00", $0)).tag($0) } }
                    }
                }
                let known = store.appNames.sorted { $0.value.localizedCaseInsensitiveCompare($1.value) == .orderedAscending }
                if !known.isEmpty {
                    DisclosureGroup("Apps (\(known.count))") {
                        ForEach(known, id: \.key) { pkg, name in
                            Toggle(name, isOn: Binding(get: { !store.mutedApps.contains(pkg) },
                                                       set: { if $0 { store.mutedApps.remove(pkg) } else { store.mutedApps.insert(pkg) } }))
                        }
                    }
                }
            }.topic(.notifications)
            Section("Clipboard") {
                Toggle("Copy to the phone automatically when I copy on the Mac", isOn: $store.autoClipboard)
                Text("From the phone: Share → “Pockdoor to Mac”, or the “Clipboard to Mac” Quick Settings tile. Android doesn't let apps read the clipboard in the background.")
                    .font(.caption).foregroundStyle(.secondary)
            }.topic(.clipboard)
            Section("This Mac") {
                Toggle("Open Pockdoor at login", isOn: Binding(get: { login }, set: { Hub.loginEnabled = $0; login = Hub.loginEnabled }))
                Perm(ok: screenOK, title: "Screen Recording", why: "lets the phone see this Mac") {
                    CGRequestScreenCaptureAccess()
                    NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture")!)
                }
                Perm(ok: axOK, title: "Accessibility", why: "lets the phone click and type on this Mac") {
                    _ = AXIsProcessTrustedWithOptions([kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary)
                    NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")!)
                }
            }.topic(.thisMac)
            LidAwakeSection().topic(.awake)
            SmoothWifiSection().topic(.smoothWifi)
            DeskSection().topic(.desk)
            Section("Phone") {
                ForEach([("notifications", "Notifications"), ("sms", "Messages"), ("calls", "Calls"), ("callControl", "Answer & dial"),
                         ("contacts", "Contacts"), ("photos", "Photos"), ("files", "Files"), ("control", "Mouse & keyboard (mirror)")], id: \.0) { k, name in
                    HStack {
                        Image(systemName: store.perms[k] == true ? "checkmark.circle.fill" : "circle").foregroundStyle(store.perms[k] == true ? .green : .secondary)
                        Text(name)
                    }
                }
                Text("Missing ones are allowed in the Pockdoor app on the phone.").font(.caption).foregroundStyle(.secondary)
            }.topic(.phone)
            Section("Away from home") {
                Toggle("Connect over the internet when the phone isn't on this Wi-Fi", isOn: $relayOn)
                    .onChange(of: relayOn) { _, on in UserDefaults.standard.set(on, forKey: "relayOn"); Hub.shared.pairingChanged() }
                if relayOn { Text(tr(Relay.shared.status)).font(.caption).foregroundStyle(Relay.shared.status.hasPrefix("The phone is online") ? .green : .secondary) }
                DisclosureGroup("How it works") {
                Text("No Tailscale needed: phone and Mac both connect to the Pockdoor relay (a small Cloudflare server), which passes the data through. Works on school Wi-Fi and mobile data. Pair once at home first. Everything is encrypted end to end, so the relay can't see the picture or the link, and it can't log in. Where both have public IPv6, the Mac connects directly instead. Over the internet the mirror uses a lighter quality (8 Mbit/s, 1600 px); the cable stays the fastest.")
                    .font(.caption).foregroundStyle(.secondary)
                }
            }.topic(.away)
            if !unpaired { pairSection }
            Section("Security") {
                LabeledContent("Phone's link key") {
                    Text(phoneKeyShort).font(.system(.callout, design: .monospaced)).textSelection(.enabled)
                }
                DisclosureGroup("How it works") {
                Text("The link (notifications, messages, files, clipboard) is encrypted with TLS 1.3. Compare this key with the one in the phone app once. The mirror proves itself with a key it got over that link, so the PIN isn't sent in the clear. Mirror video isn't encrypted on the home Wi-Fi to keep it as fast as possible; through the relay or Tailscale, each hop is encrypted.")
                    .font(.caption).foregroundStyle(.secondary)
                }
                Button("Forget phone key (after reinstalling Pockdoor on the phone)") {
                    UserDefaults.standard.removeObject(forKey: "phoneKey"); UserDefaults.standard.removeObject(forKey: "mirrorKey")
                    Hub.shared.reconnect()
                }
            }.topic(.security)
            Section("Lock this Mac when the phone leaves") {
                Toggle("Lock the Mac when the phone is gone and nobody is using the Mac", isOn: $store.autoLock)
                Picker("After", selection: $store.autoLockMinutes) {
                    ForEach([1, 2, 5, 10], id: \.self) { Text("\($0) min").tag($0) }
                }
                .disabled(!store.autoLock)
                Text("Locks only when the phone's link has been gone that long AND the Mac's keyboard and mouse haven't been touched for that long, so it never locks while you work. Needs Accessibility (below).")
                    .font(.caption).foregroundStyle(.secondary)
            }.topic(.autolock)
            Section("PC (Hermes dashboard)") {
                TextField("Dashboard address, e.g. http://100.x.y.z:8765 (empty = no PC page)", text: $dashURL)
                HStack {
                    Text("Use its Tailscale address: the dashboard only accepts controls from Tailscale devices. The phone gets it too.").font(.caption).foregroundStyle(.secondary)
                    Spacer()
                    Button("Save") { PcDashboard.shared.base = dashURL.trimmingCharacters(in: .whitespaces); PcDashboard.shared.objectWillChange.send() }
                }
            }.topic(.pc)
            Section("Devices to watch") {
                TextEditor(text: $devices).font(.system(.body, design: .monospaced)).frame(height: 90)
                HStack { Text("One per line: name, then host:port").font(.caption).foregroundStyle(.secondary); Spacer(); Button("Save") { Hub.shared.probes.config = devices } }
            }.topic(.devices)
            PhoneAgentSection().topic(.phoneAgent)
            AdvancedSection().topic(.advanced)
        }
        .formStyle(.grouped)
        .coordinateSpace(name: "settings")
        .onPreferenceChange(TopicTops.self) { tops = $0 }
        .onReceive(Timer.publish(every: 2, on: .main, in: .common).autoconnect()) { _ in
            axOK = AXIsProcessTrusted(); screenOK = CGPreflightScreenCaptureAccess()
        }
    }
}

/// The topics of the Settings page, listed in its sidebar (click to jump; follows the scrolling).
enum SettingsTopic: String, CaseIterable, Hashable {
    case pair, routines, webcam, notifications, clipboard, thisMac, awake, smoothWifi, desk, phone, away, security, autolock, pc, devices, phoneAgent, advanced
    var title: String {
        switch self {
        case .pair: "Pair a phone"; case .routines: "Battery alerts"; case .webcam: "Webcam"; case .notifications: "Notifications"; case .clipboard: "Clipboard"; case .thisMac: "This Mac"
        case .awake: "Stay awake"; case .smoothWifi: "Smooth Wi-Fi"; case .desk: "Keyboard & mouse"; case .phone: "Phone"; case .away: "Away from home"
        case .security: "Security"; case .autolock: "Auto-lock"; case .pc: "PC dashboard"; case .devices: "Devices"; case .phoneAgent: "AI agents"; case .advanced: "Advanced"
        }
    }
    var symbol: String {
        switch self {
        case .pair: "qrcode"; case .routines: "battery.75percent"; case .webcam: "web.camera"; case .notifications: "bell"; case .clipboard: "doc.on.clipboard"; case .thisMac: "laptopcomputer"
        case .awake: "cup.and.saucer"; case .smoothWifi: "wifi"; case .desk: "keyboard"; case .phone: "iphone"; case .away: "globe"
        case .security: "lock.shield"; case .autolock: "lock"; case .pc: "pc"; case .devices: "dot.radiowaves.left.and.right"; case .phoneAgent: "sparkles"; case .advanced: "wrench.and.screwdriver"
        }
    }
}

/// Where each topic's rows sit in the Settings page (smallest y per topic).
struct TopicTops: PreferenceKey {
    static var defaultValue: [SettingsTopic: CGFloat] = [:]
    static func reduce(value: inout [SettingsTopic: CGFloat], nextValue: () -> [SettingsTopic: CGFloat]) { value.merge(nextValue()) { min($0, $1) } }
}

extension View {
    /// Marks a Settings section: a scroll target for the sidebar, and it reports where it is.
    func topic(_ t: SettingsTopic) -> some View {
        background(GeometryReader { g in Color.clear.preference(key: TopicTops.self, value: [t: g.frame(in: .named("settings")).minY]) })
            .background(ScrollFinder())
    }
}

/// The grouped Form's own NSScrollView (SwiftUI's scrollTo does nothing inside a macOS Form), scrolled by hand.
final class SettingsScroll {
    static let shared = SettingsScroll()
    weak var view: NSScrollView?

    /// Brings [t] to the top. Sections far away aren't laid out yet (no position): page towards them until they are.
    func jump(to t: SettingsTopic, order: [SettingsTopic], tops: @escaping () -> [SettingsTopic: CGFloat], tries: Int = 12) {
        guard let sv = view, let doc = sv.documentView else { return }
        let clip = sv.contentView
        let maxY = max(0, doc.frame.height - clip.bounds.height)
        func go(_ y: CGFloat, animated: Bool) {
            let p = NSPoint(x: clip.bounds.origin.x, y: min(max(0, y), maxY))
            if animated {
                NSAnimationContext.runAnimationGroup { $0.duration = 0.25; clip.animator().setBoundsOrigin(p) } completionHandler: { sv.reflectScrolledClipView(clip) }
            } else { clip.setBoundsOrigin(p); sv.reflectScrolledClipView(clip) }
        }
        let dir: CGFloat = doc.isFlipped ? 1 : -1
        if let y = tops()[t] {
            go(clip.bounds.origin.y + dir * (y - 8), animated: true)
            return
        }
        guard tries > 0 else { return }
        // which way: compare with the topics we can see
        let known = tops().keys.compactMap { order.firstIndex(of: $0) }
        let down = (order.firstIndex(of: t) ?? 0) > (known.max() ?? 0)
        go(clip.bounds.origin.y + dir * (down ? 1 : -1) * clip.bounds.height * 0.9, animated: false)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { self.jump(to: t, order: order, tops: tops, tries: tries - 1) }
    }
}

private struct ScrollFinder: NSViewRepresentable {
    /// Looks once it's really in the window: coming from another page, that's later than makeNSView, and asking
    /// too early found nothing, so clicks in the sidebar did nothing (until 0.27.0).
    final class Probe: NSView {
        override func viewDidMoveToWindow() { super.viewDidMoveToWindow(); find() }
        func find() { if window != nil, let s = enclosingScrollView { SettingsScroll.shared.view = s } }
    }
    func makeNSView(context: Context) -> Probe { Probe() }
    func updateNSView(_ v: Probe, context: Context) { v.find() }
}

struct SettingsIndex: View {
    let topics: [SettingsTopic]
    let current: SettingsTopic
    let pick: (SettingsTopic) -> Void
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 2) {
                ForEach(topics, id: \.self) { t in
                    Button { pick(t) } label: {
                        Label(tr(t.title), systemImage: t.symbol)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal, 10).padding(.vertical, 6)
                            .background(RoundedRectangle(cornerRadius: 6).fill(t == current ? Color.accentColor.opacity(0.22) : .clear))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .foregroundStyle(t == current ? Color.primary : Color.secondary)
                    .tourTarget("topic." + t.rawValue)
                }
            }
            .padding(10)
        }
        .frame(width: 190)
    }
}

/// Overview card: stay awake with lid closed, right on the main page (same buttons as the phone's Mac tab).
struct LidAwakeCard: View {
    @ObservedObject private var la = LidAwake.shared
    var body: some View {
        Panel(title: "Stay awake with lid closed", symbol: la.on ? "cup.and.saucer.fill" : "moon.zzz") {
            Text(la.summary).font(.callout).foregroundStyle(la.on ? Color.orange : Color.secondary)
            HStack {
                Button("1 hour") { la.enable(minutes: 60) }
                Button("2 hours") { la.enable(minutes: 120) }
                Button("8 hours") { la.enable(minutes: 480) }
                Button("Until I turn it off") { la.enable(minutes: 0) }
                if la.on { Button("Turn off") { la.disable() } }
            }.controlSize(.small)
            if !la.lastNote.isEmpty { Text(la.lastNote).font(.caption).foregroundStyle(.secondary) }
            if !la.ready { Text("The first time, macOS asks for your password once.").font(.caption).foregroundStyle(.tertiary) }
        }
    }
}

/// Settings → Stay awake with lid closed (LidAwake.swift).
struct LidAwakeSection: View {
    @ObservedObject private var la = LidAwake.shared

    var body: some View {
        Section("Stay awake with lid closed") {
            HStack {
                Image(systemName: la.on ? "cup.and.saucer.fill" : "moon.zzz").foregroundStyle(la.on ? .orange : .secondary)
                Text(la.summary)
                Spacer()
                if la.on { Button("Turn off") { la.disable() } }
            }
            HStack {
                Button("1 hour") { la.enable(minutes: 60) }
                Button("2 hours") { la.enable(minutes: 120) }
                Button("8 hours") { la.enable(minutes: 480) }
                Button("Until I turn it off") { la.enable(minutes: 0) }
            }
            Picker("Turn off on battery below", selection: $la.minBattery) {
                ForEach([10, 20, 30, 50], id: \.self) { Text("\($0) %").tag($0) }
            }
            if !la.lastNote.isEmpty { Text(la.lastNote).font(.caption).foregroundStyle(.secondary) }
            DisclosureGroup("How it works") {
                Text("A MacBook always sleeps when you close the lid, so the phone can't reach it. This switches that off (pmset disablesleep) so Pockdoor, Tailscale and the agents stay reachable from the phone. The first time, macOS asks for your password once to allow exactly that one command. It turns itself off on battery below the limit, when the time is up, when the Mac gets too hot, and when Pockdoor quits or crashes. ☕︎ in the menu bar means it's on. Don't leave it on in a closed bag for long: the Mac can't cool down well there. You can also switch it from the phone's Mac tab.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            if la.ready { Button("Remove the permission") { la.removeRule() } }
        }
    }
}

/// Overview card: no Wi-Fi lag spikes while gaming (AwdlGuard.swift), by button or by itself.
struct SmoothWifiCard: View {
    @ObservedObject private var g = AwdlGuard.shared
    var body: some View {
        Panel(title: "Smooth Wi-Fi for games", symbol: g.active ? "wifi" : "wifi.exclamationmark") {
            Text(g.summary).font(.callout).foregroundStyle(g.active ? Color.green : Color.secondary)
            HStack {
                if g.active { Button("Turn off") { g.turnOff() } } else { Button("Turn on") { g.turnOn() } }
                Toggle("By itself when a game opens", isOn: Binding(get: { g.forGames }, set: { g.forGames = $0 })).toggleStyle(.checkbox)
            }.controlSize(.small)
            if g.active { Text("AirDrop, AirPlay to this Mac, Sidecar and Universal Control are paused.").font(.caption).foregroundStyle(.secondary) }
            if !g.lastNote.isEmpty { Text(g.lastNote).font(.caption).foregroundStyle(.orange) }
            if !g.ready { Text("The first time, macOS asks for your password once.").font(.caption).foregroundStyle(.tertiary) }
        }
    }
}

/// Settings → Smooth Wi-Fi for games (AwdlGuard.swift, GameWatch.swift).
struct SmoothWifiSection: View {
    @ObservedObject private var g = AwdlGuard.shared
    @ObservedObject private var watch = GameWatch.shared
    var body: some View {
        Section("Smooth Wi-Fi for games") {
            HStack {
                Image(systemName: g.active ? "wifi" : "wifi.exclamationmark").foregroundStyle(g.active ? .green : .secondary)
                Text(g.summary)
                Spacer()
                if g.active { Button("Turn off") { g.turnOff() } } else { Button("Turn on") { g.turnOn() } }
            }
            if !g.lastNote.isEmpty { Text(g.lastNote).font(.caption).foregroundStyle(.orange) }
            Toggle(isOn: Binding(get: { g.forGames }, set: { g.forGames = $0 })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Turn on by itself when a game opens")
                    Text("GeForce NOW, Roblox, Moonlight, Steam games, Minecraft and other apps macOS lists as games. Off again when you close the game. For games in the browser use the button.")
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            ForEach(watch.extras.sorted { $0.value < $1.value }, id: \.key) { key, name in
                HStack { Text(verbatim: name); Spacer(); Button("Remove") { watch.remove(key) } }
            }
            Button("Add another app…") {
                let p = NSOpenPanel()
                p.directoryURL = URL(fileURLWithPath: "/Applications"); p.allowedContentTypes = [.application]
                if p.runModal() == .OK, let u = p.url { watch.add(u) }
            }
            DisclosureGroup("How it works") {
                Text("AirDrop's radio (AWDL) makes the Mac leave your Wi-Fi's channel for a moment every few seconds, and a game or game stream stutters each time. This switches that radio off while you play. AirDrop, AirPlay to this Mac, Sidecar and Universal Control are paused meanwhile. It comes back when the game or Pockdoor closes. The first time, macOS asks for your password once to allow exactly that command.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            if g.ready { Button("Remove the permission") { g.removeRule() } }
        }
    }
}

/// Settings → Shared keyboard & mouse with the linked Windows PC (Desk.swift).
struct DeskSection: View {
    @ObservedObject private var desk = Desk.shared
    var body: some View {
        Section("Shared keyboard & mouse") {
            Toggle("Use this Mac's keyboard and mouse on the PC, and the PC's on this Mac", isOn: Binding(get: { desk.enabled }, set: { desk.enabled = $0; desk.objectWillChange.send() }))
            HStack {
                Image(systemName: desk.state == .sending || desk.state == .receiving ? "keyboard.fill" : "keyboard")
                    .foregroundStyle(desk.state == .off || desk.state == .waiting ? Color.secondary : Color.accentColor)
                Text(desk.summary)
            }
            DeskLayoutEditor()
            Text("Drag the Mac next to any edge of a PC monitor. The pointer crosses over exactly where they touch, both ways.")
                .font(.caption).foregroundStyle(.secondary)
            Toggle(isOn: Binding(get: { desk.phoneEnabled }, set: { desk.phoneEnabled = $0; desk.objectWillChange.send() })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("The pointer can go onto the phone too")
                    Text("Push it into the green phone (drag it where your phone lies) and an arrow appears on the phone: click to tap, drag to swipe, scroll to scroll, right click = back, and type into the selected field. Works from the PC's mouse too, through this Mac. Needs Pockdoor's accessibility switch on the phone.")
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            Toggle("Swap ⌘ and Ctrl (⌘C copies on the PC)", isOn: Binding(get: { desk.swapCmdCtrl }, set: { desk.swapCmdCtrl = $0; desk.objectWillChange.send() }))
            DisclosureGroup("Switching and speed") {
                Picker("Switch after pushing against the edge for", selection: $desk.options.delay) {
                    Text("No wait").tag(0); Text("150 ms").tag(150); Text("300 ms").tag(300); Text("500 ms").tag(500); Text("1 s").tag(1000)
                }
                Toggle("Or tap the edge twice quickly", isOn: $desk.options.doubleTap)
                Picker("Don't switch in the screen corners", selection: $desk.options.corner) {
                    Text("Off").tag(0); Text("Small corners").tag(40); Text("Large corners").tag(120)
                }
                Toggle("Only switch while holding Ctrl (⌃)", isOn: $desk.options.needCtrl)
                Toggle(isOn: $desk.options.followClick) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("The keyboards type where you clicked last")
                        Text("Click a text field on the PC with the PC's mouse and this Mac's keyboard types there too (and the other way round), like two monitors of one computer. A click on this Mac brings its keyboard back.")
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }
                Toggle("Dim the screens of the computer you're not using", isOn: $desk.options.dim)
                DeskAwdlToggle()
                DeskSpeed(title: "This Mac's mouse on the PC", value: $desk.options.pcSpeed)
                DeskSpeed(title: "The PC's mouse on this Mac", value: $desk.options.macSpeed)
                DeskSpeed(title: "Scrolling on the PC", value: $desk.options.pcScroll)
                DeskSpeed(title: "Scrolling on this Mac", value: $desk.options.macScroll)
                Toggle("Turn the PC's scroll wheel round on this Mac", isOn: $desk.options.invertMac)
                Toggle("Turn this Mac's scrolling round on the PC", isOn: $desk.options.invertPc)
                Text("These apply both ways and the PC uses them too. Shortcuts on either computer: ⌃⌥J (Ctrl+Alt+J) jumps to the other one and back, ⌃⌥L (Ctrl+Alt+L) keeps the pointer on the screen it's on until you press it again.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            DisclosureGroup("How it works") {
                Text("Push the pointer over the screen edge that faces the PC, and this Mac's keyboard and mouse work the PC; push it back to come home. The PC's keyboard and mouse cross over to the Mac the same way. The clipboard is shared too. The Mac and the PC talk to each other directly on your network (both need Pockdoor and the phone linked once); everything is encrypted with a key only your phone hands out. Needs Accessibility for Pockdoor.")
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
    }
}

struct DeskAwdlToggle: View {
    @ObservedObject private var g = AwdlGuard.shared
    var body: some View {
        Toggle(isOn: Binding(get: { g.enabled }, set: { g.enabled = $0 })) {
            VStack(alignment: .leading, spacing: 2) {
                Text("Stop Wi-Fi lag spikes while the PC is connected")
                Text("Turns off AWDL, the radio behind AirDrop, Universal Control, Sidecar and AirPlay to this Mac, until the PC disconnects. On this Mac's Wi-Fi it caused a 40–115 ms stall every half second. macOS asks for your password once.")
                    .font(.caption).foregroundStyle(.secondary)
                if !g.lastNote.isEmpty { Text(g.lastNote).font(.caption).foregroundStyle(.orange) }
            }
        }
    }
}

struct DeskSpeed: View {
    let title: LocalizedStringKey
    @Binding var value: Double
    var body: some View {
        LabeledContent(title) {   // value column lines up with the toggles and pickers
            HStack {
                Slider(value: $value, in: 0.25...3, step: 0.25).frame(width: 200)
                Text(verbatim: "\(Int((value * 100).rounded())) %").monospacedDigit().foregroundStyle(.secondary).frame(width: 48, alignment: .trailing)
            }
        }
    }
}

/// The PC's monitors and this Mac on one canvas: drag the Mac against any monitor edge (Desk.snap).
struct DeskLayoutEditor: View {
    @ObservedObject private var desk = Desk.shared
    @State private var drag: CGSize = .zero
    @State private var phoneDrag: CGSize = .zero

    var body: some View {
        GeometryReader { geo in
            let pcs = desk.pcScreens
            let mac = desk.macPlaneRects
            let macU = mac.reduce(CGRect.null) { $0.union($1) }
            let phone = desk.phonePlaneRect
            // room for the Mac on every side of the PC's monitors
            let base = pcs.reduce(phone.isNull ? macU : macU.union(phone)) { $0.union($1) }
            let bounds = base.insetBy(dx: -max(macU.width, 1) * 0.45, dy: -max(macU.height, 1) * 0.45)
            let sc = min(geo.size.width / max(bounds.width, 1), geo.size.height / max(bounds.height, 1))
            let ox = (geo.size.width - bounds.width * sc) / 2, oy = (geo.size.height - bounds.height * sc) / 2
            let view = { (r: CGRect) -> CGRect in
                CGRect(x: ox + (r.minX - bounds.minX) * sc, y: oy + (r.minY - bounds.minY) * sc, width: r.width * sc, height: r.height * sc)
            }
            ZStack(alignment: .topLeading) {
                if pcs.isEmpty {
                    Text("The PC's monitors show up once the PC is connected.").font(.caption).foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom).padding(.bottom, 6)
                }
                if !phone.isNull {
                    let v = view(phone)
                    RoundedRectangle(cornerRadius: max(3, v.width * 0.12)).fill(Color.green.opacity(desk.phoneLive ? 0.5 : 0.22))
                        .overlay(RoundedRectangle(cornerRadius: max(3, v.width * 0.12)).stroke(Color.green, lineWidth: 1.5))
                        .overlay(Image(systemName: "iphone").font(.caption).foregroundStyle(.white))
                        .help(desk.phoneLive ? tr("The phone: drag it next to the Mac or a PC monitor") : tr("The phone (not reachable right now)"))
                        .frame(width: v.width, height: v.height).offset(x: v.minX + phoneDrag.width, y: v.minY + phoneDrag.height)
                        .gesture(DragGesture()
                            .onChanged { phoneDrag = $0.translation }
                            .onEnded { g in
                                phoneDrag = .zero
                                desk.placePhone(phone.offsetBy(dx: g.translation.width / sc, dy: g.translation.height / sc))
                            })
                }
                ForEach(Array(pcs.enumerated()), id: \.offset) { i, r in
                    let v = view(r)
                    RoundedRectangle(cornerRadius: 4).fill(Color.gray.opacity(0.35))
                        .overlay(RoundedRectangle(cornerRadius: 4).stroke(Color.gray, lineWidth: 1))
                        .overlay(Text(verbatim: "PC \(i + 1)\n" + String(Int(r.width)) + "×" + String(Int(r.height))).font(.caption2).multilineTextAlignment(.center))
                        .frame(width: v.width, height: v.height).offset(x: v.minX, y: v.minY)
                }
                ForEach(Array(mac.enumerated()), id: \.offset) { _, r in
                    let v = view(r)
                    RoundedRectangle(cornerRadius: 4).fill(Color.accentColor.opacity(0.55))
                        .overlay(RoundedRectangle(cornerRadius: 4).stroke(Color.accentColor, lineWidth: 1.5))
                        .overlay(Text("Mac").font(.caption.bold()).foregroundStyle(.white))
                        .frame(width: v.width, height: v.height).offset(x: v.minX + drag.width, y: v.minY + drag.height)
                        .gesture(DragGesture()
                            .onChanged { drag = $0.translation }
                            .onEnded { g in
                                let moved = macU.offsetBy(dx: g.translation.width / sc, dy: g.translation.height / sc)
                                drag = .zero
                                if !pcs.isEmpty { desk.macOrigin = desk.snap(moved) }
                            })
                }
            }
        }
        .frame(height: 220)
        .background(RoundedRectangle(cornerRadius: 8).fill(Color.secondary.opacity(0.08)))
    }
}

/// Settings → Advanced (USB debugging): scrcpy-powered extras (Advanced.swift).
struct AdvancedSection: View {
    @State private var status = "…"
    @State private var shape = Advanced.appShape
    @State private var pairAddr = ""
    @State private var pairCode = ""
    @State private var connectAddr = UserDefaults.standard.string(forKey: "advancedConnect") ?? ""
    @State private var result = ""
    @State private var mic = false
    @State private var screenOff = UserDefaults.standard.bool(forKey: "advancedScreenOff")

    var body: some View {
        Section("Advanced (USB debugging)") {
            Text("With USB debugging (or Wireless debugging) on, Pockdoor can do what Android only lets a computer's debugger do: open phone apps in their own Mac windows, show the phone's camera in a window, play the phone's microphone on the Mac, and turn the phone's screen really off while it's mirrored. Uses scrcpy (brew install scrcpy).")
                .font(.callout).foregroundStyle(.secondary)
            HStack {
                Image(systemName: status.hasPrefix(tr("Ready")) ? "checkmark.circle.fill" : "exclamationmark.circle").foregroundStyle(status.hasPrefix(tr("Ready")) ? .green : .orange)
                Text(status)
                Spacer()
                Button("Check again") { refresh() }
            }
            Picker("App windows", selection: $shape) {
                Text("Phone shape (tall)").tag("tall")
                Text("Tablet shape (wide)").tag("wide")
                Text("Same as the phone's screen").tag("phone")
            }
            .onChange(of: shape) { _, v in Advanced.appShape = v }
            Text("Apps: right-click an app → “Open in its own window”. Closing the window puts the app back on the phone.").font(.caption).foregroundStyle(.secondary)
            HStack {
                Button("Phone camera (back)") { Advanced.camera(facing: "back") }
                Button("Phone camera (front)") { Advanced.camera(facing: "front") }
            }
            Toggle("Play the phone's microphone on the Mac", isOn: Binding(get: { mic }, set: { mic = $0; Advanced.microphone($0) }))
            Toggle("Turn the phone's screen off while it's mirrored", isOn: Binding(get: { screenOff }, set: { screenOff = $0; Advanced.screenOff($0) }))
            DisclosureGroup("Wireless debugging (no cable)") {
                Text("On the phone: Developer options → Wireless debugging → Pair device with pairing code. Enter the address and code shown there.")
                    .font(.caption).foregroundStyle(.secondary)
                HStack {
                    TextField("192.168.1.20:37099", text: $pairAddr)
                    TextField("Pairing code", text: $pairCode).frame(width: 110)
                    Button("Pair") { Advanced.pair(pairAddr, code: pairCode) { result = $0; refresh() } }
                }
                HStack {
                    TextField("Address under Wireless debugging (IP:port)", text: $connectAddr)
                    Button("Connect") {
                        UserDefaults.standard.set(connectAddr, forKey: "advancedConnect")
                        Advanced.connect(connectAddr) { result = $0; refresh() }
                    }
                }
                if !result.isEmpty { Text(result).font(.caption.monospaced()).foregroundStyle(.secondary) }
            }
        }
        .onAppear { refresh(); mic = Advanced.running("mic") }
    }

    private func refresh() {
        DispatchQueue.global().async {
            let s = Advanced.status()
            DispatchQueue.main.async { status = s }
        }
    }
}

struct Perm: View {
    let ok: Bool, title: String, why: String
    let fix: () -> Void
    var body: some View {
        HStack {
            Image(systemName: ok ? "checkmark.circle.fill" : "exclamationmark.circle").foregroundStyle(ok ? .green : .orange)
            VStack(alignment: .leading) { Text(title); Text(why).font(.caption).foregroundStyle(.secondary) }
            Spacer()
            if !ok { Button("Allow…", action: fix) }
        }
    }
}
