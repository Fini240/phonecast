import AppKit
import SwiftUI

/// The first-open walkthrough: the window dims, one part at a time is cut out of the dimming with a white frame,
/// and a blue bubble with an arrow says what it does (Next / Back / Skip; → ← Return Esc). Each step also opens
/// the page it talks about. Shown once (per tour version); Help → Show the tour replays it.
final class Tour: ObservableObject {
    static let shared = Tour()
    static let version = 1

    struct Step { let target: String?; let pane: Pane; let title: String; let text: String }

    let steps: [Step] = [
        Step(target: nil, pane: .overview, title: "Welcome to Pockdoor",
             text: "Your phone, right on this Mac: its screen, notifications, messages, calls, photos and files. Here's a quick look at the important parts."),
        Step(target: "phone", pane: .overview, title: "Your phone",
             text: "Shows whether the phone is linked, with its battery, temperature and connection. Everything works over Wi-Fi, no cable needed."),
        Step(target: "quick", pane: .overview, title: "Quick controls",
             text: "One click for Do Not Disturb, ringing the phone, mirroring and the clipboard, and, with a Windows PC linked, which computer your keyboard and mouse drive."),
        Step(target: Pane.overview.rawValue, pane: .overview, title: "Overview",
             text: "Phone and Mac at a glance, with quick actions: send files or the clipboard, find the phone, or continue the phone's web page here."),
        Step(target: "actions", pane: .overview, title: "Phone camera",
             text: "The phone's camera in a window here, front or back. It can also be your webcam in video calls: Settings → Webcam says how."),
        Step(target: "awake", pane: .overview, title: "Stay awake with lid closed",
             text: "Close the MacBook and still reach it from the phone. It turns itself off when the battery gets low or the Mac too hot."),
        Step(target: "smoothWifi", pane: .overview, title: "Smooth Wi-Fi for games",
             text: "Short lag spikes in GeForce NOW, Roblox or other games? They often come from AirDrop's radio. Pockdoor can switch it off while you play, by itself if you tick the box."),
        Step(target: Pane.mirror.rawValue, pane: .mirror, title: "Mirror",
             text: "See the phone's screen in a window and use it with your mouse and keyboard, games included."),
        Step(target: Pane.photos.rawValue, pane: .photos, title: "Photos",
             text: "All the phone's photos and videos. New ones show up by themselves, and you can drag any photo into a folder or a chat."),
        Step(target: Pane.files.rawValue, pane: .files, title: "Files",
             text: "Browse the phone's storage, download anything, and drop files here to put them on the phone."),
        Step(target: Pane.transfers.rawValue, pane: .transfers, title: "Transfers",
             text: "Everything sent between the phone and the Mac. On the phone: Share → Pockdoor to Mac."),
        Step(target: Pane.notifications.rawValue, pane: .notifications, title: "Notifications",
             text: "The phone's notifications arrive as normal Mac notifications. Reply or clear them right there. Login codes sent by text show up too: click one to copy it."),
        Step(target: Pane.messages.rawValue, pane: .messages, title: "Messages and calls",
             text: "Read and write the phone's text messages here. Under Calls you see who's calling and answer or decline; you talk on the phone or its headset."),
        Step(target: Pane.agents.rawValue, pane: .agents, title: "Agents",
             text: "The AI agent sessions on this Mac: follow and answer them from the phone or any browser."),
        Step(target: "topic.away", pane: .settings, title: "Away from home",
             text: "Phone and Mac also find each other over the internet, encrypted end to end. It's already on; you can turn it off here."),
        Step(target: Pane.settings.rawValue, pane: .settings, title: "Settings",
             text: "Notifications, the clipboard, keeping the Mac awake, one keyboard and mouse for this Mac and a Windows PC, and more. The list on the left takes you to each topic."),
        Step(target: nil, pane: .overview, title: "You're all set",
             text: "Replay this tour any time: Help → Show the tour."),
    ]

    @Published private(set) var step: Int?
    /// Where each target sits in the window (global coordinates), reported by `.tourTarget`.
    private(set) var frames: [String: CGRect] = [:]
    /// A page that just opened or scrolled moves its targets: draw the frame again if it's the one being shown.
    func report(_ id: String, _ f: CGRect) {
        guard frames[id] != f else { return }
        frames[id] = f
        if let s = step, steps[s].target == id { DispatchQueue.main.async { self.objectWillChange.send() } }
    }
    private var keys: Any?

    var seen: Bool { UserDefaults.standard.integer(forKey: "tourSeen") >= Self.version }

    /// At launch: the first time (and after a new tour version) the window opens with the tour.
    func startIfNew() {
        guard !seen else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { self.start() }
    }

    func start() {
        MainWindowController.shared.show(steps[0].pane)
        go(0)
        if keys == nil {
            keys = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] e in
                guard let self, self.step != nil else { return e }
                switch e.keyCode {
                case 124, 36, 76, 49: self.next(); return nil       // → Return Enter Space
                case 123: self.back(); return nil                   // ←
                case 53: self.finish(); return nil                  // Esc
                default: return e
                }
            }
        }
    }

    func next() { guard let s = step else { return }; s + 1 < steps.count ? go(s + 1) : finish() }
    func back() { guard let s = step, s > 0 else { return }; go(s - 1) }

    func finish() {
        UserDefaults.standard.set(Self.version, forKey: "tourSeen")
        withAnimation(.easeOut(duration: 0.2)) { step = nil }
        // a Mac that isn't paired yet goes on to pairing (Settings), the others to the Overview
        let unpaired = UserDefaults.standard.string(forKey: "pin") == nil && UserDefaults.standard.string(forKey: "phoneKey") == nil
        MainWindowController.shared.nav.section = unpaired ? .settings : .overview
        if let k = keys { NSEvent.removeMonitor(k); keys = nil }
    }

    private func go(_ i: Int) {
        MainWindowController.shared.nav.section = steps[i].pane
        withAnimation(.easeInOut(duration: 0.25)) { step = i }
    }
}

extension View {
    /// Something the tour can point at.
    func tourTarget(_ id: String) -> some View {
        background(GeometryReader { g in
            Color.clear
                .onAppear { Tour.shared.report(id, g.frame(in: .global)) }
                .onChange(of: g.frame(in: .global)) { _, f in Tour.shared.report(id, f) }
        })
    }
}

/// Drawn over the whole main window while the tour runs.
struct TourOverlay: View {
    @ObservedObject private var tour = Tour.shared
    @State private var bubbleH: CGFloat = 160
    private let bubbleW: CGFloat = 340

    var body: some View {
        if let i = tour.step {
            GeometryReader { geo in
                let s = tour.steps[i]
                let o = geo.frame(in: .global).origin
                let hole = s.target.flatMap { tour.frames[$0] }
                    .map { $0.offsetBy(dx: -o.x, dy: -o.y).insetBy(dx: -6, dy: -4) }
                    .flatMap { $0.width > 0 && geo.size.width > 0 ? $0 : nil }
                ZStack(alignment: .topLeading) {
                    // the dimming, with the target cut out
                    Path { p in
                        p.addRect(CGRect(origin: .zero, size: geo.size))
                        if let h = hole { p.addRoundedRect(in: h, cornerSize: CGSize(width: 7, height: 7)) }
                    }
                    .fill(Color.black.opacity(0.58), style: FillStyle(eoFill: true))
                    .contentShape(Rectangle())
                    .onTapGesture {}                                   // the app underneath waits until the tour ends

                    if let h = hole {
                        RoundedRectangle(cornerRadius: 7).stroke(Color.white.opacity(0.9), lineWidth: 2)
                            .frame(width: h.width, height: h.height).offset(x: h.minX, y: h.minY)
                        // clicking what's highlighted moves on, like "Click here"
                        Color.white.opacity(0.001).frame(width: h.width, height: h.height).offset(x: h.minX, y: h.minY)
                            .onTapGesture { tour.next() }
                    }

                    bubble(s, i, hole: hole, in: geo.size)
                }
            }
            .ignoresSafeArea()
            .transition(.opacity)
        }
    }

    @ViewBuilder
    private func bubble(_ s: Tour.Step, _ i: Int, hole: CGRect?, in size: CGSize) -> some View {
        let arrow: CGFloat = 12
        // next to the highlighted part (right of it; left if there's no room), else in the middle
        let right = hole.map { $0.maxX + arrow + 8 + bubbleW < size.width } ?? true
        let x: CGFloat = hole.map { right ? $0.maxX + arrow + 8 : max(12, $0.minX - arrow - 8 - bubbleW) } ?? (size.width - bubbleW) / 2
        let top: CGFloat = 60   // the window's title bar draws above this overlay
        let cy = hole.map { min(max($0.midY, bubbleH / 2 + top), size.height - bubbleH / 2 - 14) } ?? size.height / 2
        let tipY = hole.map { min(max($0.midY - (cy - bubbleH / 2), 18), bubbleH - 18) }

        // the same look as PhoneCast's cards and banners: frosted material, faint light border, system buttons
        let shape = BubbleShape(arrowSide: hole == nil ? nil : (right ? .leading : .trailing), tipY: tipY ?? 0, arrow: arrow)
        VStack(alignment: .leading, spacing: 8) {
            Text(tr(s.title)).font(.system(size: 16, weight: .semibold)).foregroundStyle(.primary)
            Text(tr(s.text)).font(.system(size: 13)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 8) {
                Text(verbatim: "\(i + 1) / \(tour.steps.count)").font(.caption.monospacedDigit()).foregroundStyle(.tertiary)
                Spacer()
                if i < tour.steps.count - 1 {
                    Button(tr("Skip")) { tour.finish() }.buttonStyle(.plain).foregroundStyle(.secondary)
                }
                if i > 0 { Button(tr("Back")) { tour.back() }.controlSize(.regular) }
                Button(i == tour.steps.count - 1 ? tr("Done") : i == 0 ? tr("Show me") : tr("Next")) { tour.next() }
                    .buttonStyle(.borderedProminent).controlSize(.regular)
            }
            .padding(.top, 6)
        }
        .padding(.horizontal, 18).padding(.vertical, 16)
        .frame(width: bubbleW, alignment: .leading)
        .background(.regularMaterial, in: shape)
        .overlay(shape.stroke(Color.white.opacity(0.1), lineWidth: 1))
        .shadow(color: .black.opacity(0.4), radius: 18, y: 8)
        .background(GeometryReader { g in Color.clear.onAppear { bubbleH = g.size.height }.onChange(of: g.size.height) { _, h in bubbleH = h } })
        .offset(x: x, y: cy - bubbleH / 2)
        .id(i)
        .transition(.opacity)
    }
}

/// A rounded box with a small triangle pointing at the highlighted part.
private struct BubbleShape: Shape {
    enum Side { case leading, trailing }
    let arrowSide: Side?
    let tipY: CGFloat
    let arrow: CGFloat
    func path(in r: CGRect) -> Path {
        var p = Path(roundedRect: r, cornerRadius: 14, style: .continuous)
        guard let side = arrowSide else { return p }
        let y = min(max(tipY, 22), r.height - 22)
        var t = Path()
        if side == .leading {
            t.move(to: CGPoint(x: r.minX + 1, y: y - arrow)); t.addLine(to: CGPoint(x: r.minX - arrow, y: y)); t.addLine(to: CGPoint(x: r.minX + 1, y: y + arrow))
        } else {
            t.move(to: CGPoint(x: r.maxX - 1, y: y - arrow)); t.addLine(to: CGPoint(x: r.maxX + arrow, y: y)); t.addLine(to: CGPoint(x: r.maxX - 1, y: y + arrow))
        }
        t.closeSubpath()
        p.addPath(t)
        return p
    }
}
