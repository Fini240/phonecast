import AppKit
import SwiftUI

/// A PC through a Hermes dashboard (its JSON API): live stats, wake, sleep,
/// shut down, boot into Linux or Windows, monitors, RGB, AI engine, loaded models, tokens.
/// Control needs a Tailscale address (the dashboard only accepts it from the tailnet).
final class PcDashboard: ObservableObject {
    static let shared = PcDashboard()

    @Published var stats: [String: Any] = [:]
    @Published var reachable = false
    @Published var lastError: String?
    @Published var message: String?
    @Published var busy: String?
    private var timer: Timer?
    private var watchers = 0

    var base: String {
        get { (UserDefaults.standard.string(forKey: "dashboardURL") ?? "").trimmingCharacters(in: CharacterSet(charactersIn: "/ ")) }
        set { UserDefaults.standard.set(newValue, forKey: "dashboardURL") }
    }

    /// Poll every 2 s while a view shows it.
    func watch(_ on: Bool) {
        watchers += on ? 1 : -1
        if watchers > 0, timer == nil {
            refresh()
            timer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in self?.refresh() }
        } else if watchers <= 0 { timer?.invalidate(); timer = nil; watchers = 0 }
    }

    func refresh() {
        guard !base.isEmpty, let u = URL(string: base + "/api/stats") else { return }
        var r = URLRequest(url: u); r.timeoutInterval = 4
        URLSession.shared.dataTask(with: r) { d, _, e in
            let o = d.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            DispatchQueue.main.async {
                self.reachable = o != nil
                self.lastError = o == nil ? (e?.localizedDescription ?? "no answer") : nil
                if let o { self.stats = o }
            }
        }.resume()
    }

    func post(_ path: String, _ body: [String: Any], label: String) {
        guard let u = URL(string: base + "/api/" + path) else { return }
        var r = URLRequest(url: u)
        r.httpMethod = "POST"; r.timeoutInterval = 30
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = try? JSONSerialization.data(withJSONObject: body)
        busy = label
        URLSession.shared.dataTask(with: r) { d, resp, e in
            let o = d.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            DispatchQueue.main.async {
                self.busy = nil
                if let m = o?["message"] as? String { self.message = m }
                else if let m = o?["error"] as? String { self.message = m }
                else { self.message = e?.localizedDescription ?? "HTTP \(code)" }
                self.refresh()
            }
        }.resume()
    }

    // convenience
    var pc: [String: Any] { stats["pc"] as? [String: Any] ?? [:] }
    /// Installed Strata models (the dashboard probes the PC for them).
    var strataModels: [(id: String, label: String)] {
        (stats["strata_models"] as? [[String: Any]] ?? []).compactMap { m in
            (m["id"] as? String).map { ($0, m["label"] as? String ?? $0) }
        }
    }
    /// "engine" is {active, model, state} while the PC runs Linux, null on Windows.
    var engineText: String {
        guard let e = stats["engine"] as? [String: Any], let active = e["active"] as? String else {
            return os == "windows" ? tr("Windows (no switch)") : "—"
        }
        switch active {
        case "strata":
            let label = strataModels.first { $0.id == e["model"] as? String }?.label ?? "Strata"
            let st = e["state"] as? String
            return label + (st != nil && st != "ready" ? " · \(st!)" : "")
        case "h3": return tr("Making a video")
        default: return active.capitalized
        }
    }
    var online: Bool { stats["online"] as? Bool ?? false }
    var os: String { pc["os"] as? String ?? "" }
}

private func num(_ v: Any?) -> Double? { (v as? NSNumber)?.doubleValue }
private func gb(_ v: Any?) -> String { num(v).map { String(format: "%.1f GB", $0 / 1e9) } ?? "—" }
private func pct(_ v: Any?) -> String { num(v).map { String(format: "%.0f %%", $0) } ?? "—" }
private func temp(_ v: Any?) -> String { num(v).map { String(format: "%.0f °C", $0) } ?? "—" }

/// The PC page: native controls, plus the dashboard's own Chat, Builder and Studio pages.
struct PcView: View {
    @ObservedObject var d = PcDashboard.shared
    @AppStorage("pcSub") private var sub = "control"

    var body: some View {
        Group {
            if sub == "control" || d.base.isEmpty { PcControlView() }
            else { PcWebView(kind: sub, base: d.base) }
        }
        .toolbar {
            // the four PC pages switch in the toolbar, next to the page title
            ToolbarItem(placement: .principal) {
                Picker("", selection: $sub) {
                    Text("Control").tag("control")
                    Text("Chat").tag("chat")
                    Text("Builder").tag("builder")
                    Text("Studio").tag("studio")
                }
                .pickerStyle(.segmented).labelsHidden().fixedSize()
            }
            ToolbarItem {
                if sub != "control" {
                    Button { PcWeb.shared.reload(sub) } label: { Label("Reload", systemImage: "arrow.clockwise") }
                        .help("Reload this page")
                } else if !d.base.isEmpty {
                    Button { NSWorkspace.shared.open(URL(string: d.base)!) } label: { Label("Full dashboard", systemImage: "safari") }
                        .labelStyle(.titleAndIcon).help("The whole dashboard in the browser")
                }
            }
        }
    }
}

struct PcControlView: View {
    @ObservedObject var d = PcDashboard.shared
    @State private var confirm: (title: String, path: String, body: [String: Any])?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                if !d.reachable {
                    Text("Dashboard not reachable at \(d.base) (\(d.lastError ?? "…")). Is the dashboard running, and Tailscale on?")
                        .foregroundStyle(.orange)
                }
                statusPanel
                HStack(alignment: .top, spacing: 14) { gpuPanel; cpuPanel }
                controls
                aiPanel
                if let m = d.message {
                    HStack { Image(systemName: "info.circle"); Text(m) }.font(.callout).foregroundStyle(.secondary)
                }
            }
            .padding(20)
        }
        .onAppear { d.watch(true) }
        .onDisappear { d.watch(false) }
        .alert(confirm?.title ?? "", isPresented: Binding(get: { confirm != nil }, set: { if !$0 { confirm = nil } })) {
            Button("Cancel", role: .cancel) { confirm = nil }
            Button("Do it", role: .destructive) { if let c = confirm { d.post(c.path, c.body, label: c.title) }; confirm = nil }
        } message: { Text("Anything unsaved on the PC may be lost.") }
    }

    private var statusPanel: some View {
        Panel(title: d.online ? "Running \(d.os.capitalized)" : "Asleep or off", symbol: d.online ? "desktopcomputer" : "moon.zzz") {
            if let b = d.stats["boot"] as? [String: Any] {
                if let to = b["target"] as? String, let ph = b["phase"] as? String, !["idle", "done"].contains(ph) {
                    HStack { ProgressView().controlSize(.small); Text("Switching to \(to.capitalized): \(ph)") }
                }
                if let m = b["message"] as? String { Row("Last boot", m) }
            }
            if let up = num(d.pc["uptime"]) { Row("Up for", Duration.seconds(up).formatted(.units(allowed: [.days, .hours, .minutes], width: .abbreviated))) }
            if let m = d.pc["cpu_model"] as? String { Row("CPU", m) }
            Row("AI engine", d.engineText)
            if let busy = d.busy { HStack { ProgressView().controlSize(.small); Text(busy + "…") } }
        }
    }

    private var gpuPanel: some View {
        Panel(title: "Graphics", symbol: "cpu") {
            Row("Busy", pct(d.pc["busy"]))
            Row("Video memory", "\(gb(d.pc["vram_used"])) of \(gb(d.pc["vram_total"]))")
            Row("Temperature", temp(d.pc["temp"]) + (num(d.pc["temp_edge"]).map { String(format: " (edge %.0f)", $0) } ?? ""))
            Row("Power", num(d.pc["power"]).map { String(format: "%.0f W", $0) } ?? "—")
            Row("Fan", num(d.pc["fan"]).map { String(format: "%.0f rpm", $0) } ?? "—")
        }
    }

    private var cpuPanel: some View {
        Panel(title: "Processor & memory", symbol: "memorychip") {
            Row("CPU", pct(d.pc["cpu_pct"]))
            Row("CPU temperature", temp(d.pc["cpu_temp"]))
            Row("Clock", num(d.pc["cpu_freq"]).map { String(format: "%.2f GHz", $0) } ?? "—")
            Row("RAM", "\(gb(d.pc["mem_used"])) of \(gb(d.pc["mem_total"]))")
            Row("Whole PC", num(d.pc["total_watts"]).map { String(format: "%.0f W", $0) } ?? "—")
        }
    }

    private var controls: some View {
        Panel(title: "Control", symbol: "power") {
            HStack {
                Button { d.post("wake", [:], label: "Waking the PC") } label: { Label("Wake", systemImage: "sunrise") }.disabled(d.online)
                Button { confirm = ("Put the PC to sleep?", "power", ["action": "suspend"]) } label: { Label("Sleep", systemImage: "moon") }.disabled(!d.online)
                Button { confirm = ("Shut the PC down?", "power", ["action": "poweroff"]) } label: { Label("Shut down", systemImage: "power") }.disabled(!d.online)
            }
            HStack {
                Text("Start into").foregroundStyle(.secondary)
                Button("Linux") { confirm = ("Restart into Linux?", "boot", ["os": "linux"]) }.disabled(d.os == "linux")
                Button("Windows") { confirm = ("Restart into Windows?", "boot", ["os": "windows"]) }.disabled(d.os == "windows")
            }
            HStack {
                Text("Monitors").foregroundStyle(.secondary)
                Button("On") { d.post("display", ["action": "on"], label: "Monitors on") }
                Button("Off") { d.post("display", ["action": "off"], label: "Monitors off") }
                Spacer()
                Text("Lights").foregroundStyle(.secondary)
                ForEach(["red", "purple", "blue", "green"], id: \.self) { c in
                    Button { d.post("rgb", ["color": c], label: "Lights \(c)") } label: {
                        Circle().fill(Color(c == "red" ? NSColor.systemRed : c == "purple" ? .systemPurple : c == "blue" ? .systemBlue : .systemGreen)).frame(width: 14, height: 14)
                    }.help(c)
                }
                Button("Off") { d.post("rgb", ["color": "off"], label: "Lights off") }
                Toggle("Follow load", isOn: Binding(get: { d.stats["rgb_auto"] as? Bool ?? false },
                                                    set: { d.post("rgbauto", ["on": $0], label: "Lights") })).toggleStyle(.switch).controlSize(.small)
            }
            if PcStream.name != nil { HStack {
                Text("Stream").foregroundStyle(.secondary)
                Button { PcStream.stream(Array(PcStream.targets(d.os == "linux" ? PcStream.linux : PcStream.windows).prefix(1))) } label: { Label("Monitor 1", systemImage: "play.display") }
                Button { PcStream.stream(Array(PcStream.targets(d.os == "linux" ? PcStream.linux : PcStream.windows).suffix(1))) } label: { Label("Monitor 2", systemImage: "play.display") }
                Button { PcStream.stream(PcStream.targets(d.os == "linux" ? PcStream.linux : PcStream.windows)) } label: { Label("Both", systemImage: "rectangle.split.2x1") }
            }
            .disabled(!d.online) }
            Text("Controls work from Tailscale devices only (the dashboard refuses everything else).").font(.caption).foregroundStyle(.tertiary)
        }
    }

    private var aiPanel: some View {
        Panel(title: "AI", symbol: "sparkles") {
            let eng = d.stats["engine"] as? [String: Any]
            Row("Running", (eng?["active"] as? String) == "strata" ? "Strata · \(eng?["state"] as? String ?? "")"
                : (eng?["active"] as? String) == "h3" ? "Video (H3)" : "nothing (GPU free)")
            HStack {
                Text("Engine").foregroundStyle(.secondary)
                Button("Off") { d.post("engine", ["engine": "off"], label: "Stopping Strata") }
                    .help("Stops Strata and frees the GPU; the PC can sleep again")
                if d.strataModels.isEmpty {
                    Button("Strata") { d.post("engine", ["engine": "strata"], label: "Switching to Strata") }
                }
                ForEach(d.strataModels, id: \.id) { m in
                    Button(m.label) { d.post("engine", ["engine": "strata", "model": m.id], label: "Switching to \(m.label)") }
                        .help("Strata takes about 80 s to load")
                }
            }
            .disabled(!d.online || d.os != "linux")
            if let t = d.stats["tokens"] as? [String: Any] {
                Row("Hermes tokens", "\(num(t["in"]).map { String(format: "%.1f M in", $0 / 1e6) } ?? "—") · \(num(t["out"]).map { String(format: "%.2f M out", $0 / 1e6) } ?? "—") · \(t["calls"] ?? "-") calls")
            }
        }
    }
}
