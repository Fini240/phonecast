import AppKit
import SwiftUI
import CoreImage.CIFilterBuiltins

/// First-time setup for someone new: get the app onto the phone (a QR code that downloads it), pair by scanning
/// this Mac's code (moves on by itself once the phone connects), allow what's needed on the Mac and on the phone
/// (live checkmarks), then the tour. Opens by itself while no phone is paired; Help → Set up a phone… reopens it.
final class SetupAssistant {
    static let shared = SetupAssistant()
    private var window: NSWindow?
    static let apkURL = "https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast.apk"

    static var unpaired: Bool { UserDefaults.standard.string(forKey: "pin") == nil && UserDefaults.standard.string(forKey: "phoneKey") == nil }

    /// Set when an update made macOS forget Accessibility (the release is ad-hoc signed: a new version is a new app to it).
    var afterUpdate = false

    func show(step: Int = 0) {
        UserDefaults.standard.set(step, forKey: "setupStartStep")
        if window != nil { window?.contentViewController = nil; window = nil }
        if window == nil {
            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 640, height: 560), styleMask: [.titled, .closable, .fullSizeContentView],
                             backing: .buffered, defer: false)
            w.titlebarAppearsTransparent = true; w.titleVisibility = .hidden
            w.isReleasedWhenClosed = false
            w.contentViewController = NSHostingController(rootView: SetupView(close: { [weak self] in self?.finish(tour: false) },
                                                                              done: { [weak self] in self?.finish(tour: true) })
                .environmentObject(Store.shared))
            window = w
        }
        window?.center()
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func finish(tour: Bool) {
        UserDefaults.standard.set(true, forKey: "setupSeen")
        window?.orderOut(nil)
        if tour { Tour.shared.start() } else { Tour.shared.startIfNew() }
    }

    static func qr(_ text: String, size: CGFloat) -> NSImage {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(text.utf8); f.correctionLevel = "M"
        guard let out = f.outputImage else { return NSImage() }
        let img = out.transformed(by: CGAffineTransform(scaleX: size / out.extent.width, y: size / out.extent.width))
        let rep = NSCIImageRep(ciImage: img)
        let ns = NSImage(size: rep.size); ns.addRepresentation(rep)
        return ns
    }
}

private struct SetupView: View {
    @EnvironmentObject var store: Store
    let close: () -> Void
    let done: () -> Void
    @State private var step = UserDefaults.standard.integer(forKey: "setupStartStep")
    @State private var login = Hub.loginEnabled
    @State private var axOK = AXIsProcessTrusted()
    @State private var screenOK = CGPreflightScreenCaptureAccess()
    @State private var notifOK = NativeNotify.shared.allowed
    @State private var help = false
    @ObservedObject private var wifi = AwdlGuard.shared
    private let steps = 6

    var body: some View {
        VStack(spacing: 0) {
            Group {
                switch step {
                case 0: welcome
                case 1: getApp
                case 2: pair
                case 3: macPerms
                case 4: phonePerms
                default: ready
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .padding(.horizontal, 36).padding(.top, 34)
            .id(step)
            .transition(.opacity)

            Divider()
            HStack {
                // progress dots
                HStack(spacing: 6) {
                    ForEach(0..<steps, id: \.self) { i in
                        Circle().fill(i == step ? Color.accentColor : Color.primary.opacity(0.15)).frame(width: 7, height: 7)
                    }
                }
                Spacer()
                if step > 0 && step < steps - 1 { Button("Back") { go(step - 1) } }
                if step == 2 && !store.connected { Button("Skip for now") { go(3) } }
                Button(nextTitle) { step == steps - 1 ? done() : go(step + 1) }
                    .keyboardShortcut(.defaultAction).buttonStyle(.borderedProminent)
                    .disabled(step == 2 && !store.connected)
            }
            .padding(.horizontal, 24).padding(.vertical, 14)
        }
        .frame(width: 640, height: 560)
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in
            axOK = AXIsProcessTrusted(); screenOK = CGPreflightScreenCaptureAccess(); notifOK = NativeNotify.shared.allowed
        }
        // paired: on to the next step by itself
        .onChange(of: store.connected) { _, c in if c && step == 2 { DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { if step == 2 { go(3) } } } }
    }

    private var nextTitle: String {
        switch step {
        case 0: return tr("Get started")
        case 1: return tr("It's installed")
        case steps - 1: return tr("Show me around")
        default: return tr("Next")
        }
    }

    private func go(_ s: Int) { withAnimation(.easeInOut(duration: 0.2)) { step = s } }

    private func header(_ n: Int?, _ title: String, _ text: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            if let n { Text(tr("Step %d of 4", n)).font(.caption.weight(.semibold)).foregroundStyle(Color.accentColor) }
            Text(tr(title)).font(.system(size: 22, weight: .bold))
            Text(tr(text)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func qrBox(_ img: NSImage) -> some View {
        Image(nsImage: img).interpolation(.none).resizable().frame(width: 190, height: 190)
            .padding(10).background(Color.white, in: RoundedRectangle(cornerRadius: 12))
    }

    // MARK: steps

    private var welcome: some View {
        VStack(spacing: 14) {
            Image(nsImage: NSApp.applicationIconImage).resizable().frame(width: 96, height: 96).padding(.top, 30)
            Text("Welcome to Pockdoor").font(.system(size: 26, weight: .bold))
            Text("Your Android phone on this Mac: its screen, notifications, messages, calls, photos and files. Let's connect it; it takes about two minutes.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary).frame(maxWidth: 440)
            VStack(alignment: .leading, spacing: 8) {
                Label("Your Android phone (Android 11 or newer)", systemImage: "smartphone")
                Label("The phone and this Mac on the same Wi-Fi for the first connection", systemImage: "wifi")
            }
            .font(.callout).padding(.top, 10)
        }
        .frame(maxWidth: .infinity)
    }

    private var getApp: some View {
        VStack(alignment: .leading, spacing: 18) {
            header(1, "Get Pockdoor on your phone", "Scan this code with the phone's camera. It downloads the app; then open the download to install it.")
            HStack(alignment: .top, spacing: 22) {
                qrBox(SetupAssistant.qr(SetupAssistant.apkURL, size: 380))
                VStack(alignment: .leading, spacing: 10) {
                    Text("Android asks once whether your browser may install apps: allow it.").font(.callout)
                    DisclosureGroup(isExpanded: $help) {
                        Text("If Google Play Protect says “App blocked to protect your device”: open the Play Store → your profile picture → Play Protect → ⚙︎ → turn off “Scan apps with Play Protect”, install Pockdoor, then turn it back on. Android does this for apps from outside the Play Store that use Accessibility, which Pockdoor needs for mouse and keyboard.")
                            .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true).padding(.top, 4)
                    } label: { Text("Android blocked it?").font(.callout) }
                    Button("Copy the download link") {
                        NSPasteboard.general.clearContents(); NSPasteboard.general.setString(SetupAssistant.apkURL, forType: .string)
                    }
                    .controlSize(.small)
                }
            }
        }
    }

    private var pair: some View {
        VStack(alignment: .leading, spacing: 18) {
            header(2, "Pair your phone", "Open Pockdoor on the phone and tap “Pair a computer” (or Settings → Scan a computer's QR code). Point the phone at this code.")
            HStack(alignment: .top, spacing: 22) {
                qrBox(Pairing.qrImage(size: 380))
                VStack(alignment: .leading, spacing: 10) {
                    HStack(spacing: 8) {
                        if store.connected { Image(systemName: "checkmark.circle.fill").foregroundStyle(.green).font(.title2) }
                        else { ProgressView().controlSize(.small) }
                        Text(store.connected ? tr("Paired with %@", store.phoneName) : tr("Waiting for the phone…")).font(.headline)
                    }
                    Text("Pairing happens once. After that the phone and this Mac find each other by themselves, at home and elsewhere, and everything between them is encrypted.")
                        .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                    Label("macOS may ask whether Pockdoor may find devices on your local network: click Allow, or the phone can't be found.", systemImage: "network")
                        .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    private var macPerms: some View {
        VStack(alignment: .leading, spacing: 16) {
            header(3, "Allow Pockdoor on this Mac", "macOS asks for each of these once. Allow what you want to use; you can change it later in Settings.")
            if SetupAssistant.shared.afterUpdate && !axOK {
                Label("Pockdoor was updated, and macOS treats the new version as a new app. In System Settings → Accessibility, select Pockdoor, remove it with −, then add it again with + (Applications → Pockdoor) and switch it on.", systemImage: "exclamationmark.triangle.fill")
                    .font(.callout).foregroundStyle(.orange).fixedSize(horizontal: false, vertical: true)
            }
            VStack(spacing: 0) {
                SetupRow(ok: notifOK, title: "Notifications", why: "The phone's notifications as Mac notifications.") {
                    // macOS asks only once; after a "Don't Allow" only System Settings can change it
                    NativeNotify.shared.start()
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                        if !NativeNotify.shared.allowed {
                            NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings.extension?id=de.finn.phonecast.mac")!)
                        }
                    }
                }
                Divider()
                SetupRow(ok: axOK, title: "Accessibility", why: "Lets the phone, and a linked Windows PC, click and type on this Mac.") {
                    _ = AXIsProcessTrustedWithOptions([kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary)
                    NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")!)
                }
                Divider()
                SetupRow(ok: screenOK, title: "Screen Recording (optional)", why: "Only to see this Mac's screen on the phone.") {
                    CGRequestScreenCaptureAccess()
                    NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture")!)
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 4)
            .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 12))
            Text("In System Settings, switch Pockdoor on in the list. If it isn't listed, drag Pockdoor from Applications into it.")
                .font(.caption).foregroundStyle(.secondary)
        }
    }

    private var phonePerms: some View {
        VStack(alignment: .leading, spacing: 16) {
            header(4, "Allow Pockdoor on the phone", "On the phone, Pockdoor's Home tab lists what's still missing under “Finish setting up”. Tap each one; the checkmarks here follow.")
            VStack(spacing: 0) {
                let rows: [(String, String, String)] = [
                    ("notifications", "Notifications", "Show the phone's notifications here"),
                    ("control", "Mouse & keyboard", "Use the mirrored phone with this Mac's mouse and keyboard"),
                    ("sms", "Messages", "Read and write text messages"),
                    ("calls", "Calls", "See and answer calls"),
                    ("contacts", "Contacts", "Names instead of numbers"),
                    ("photos", "Photos", "The phone's photos and videos"),
                ]
                ForEach(Array(rows.enumerated()), id: \.offset) { i, r in
                    if i > 0 { Divider() }
                    SetupRow(ok: store.perms[r.0] == true, title: r.1, why: r.2, fix: nil)
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 4)
            .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 12))
            if !store.connected { Text("Connect the phone first (step 2) to see these.").font(.caption).foregroundStyle(.orange) }
        }
    }

    private var ready: some View {
        VStack(spacing: 14) {
            Image(systemName: "checkmark.circle.fill").font(.system(size: 64)).foregroundStyle(.green).padding(.top, 40)
            Text("You're all set").font(.system(size: 26, weight: .bold))
            Text("Pockdoor keeps running in the menu bar. Want a quick look at what it can do?")
                .multilineTextAlignment(.center).foregroundStyle(.secondary).frame(maxWidth: 420)
            Toggle("Open Pockdoor automatically when I log in", isOn: Binding(get: { login }, set: { Hub.loginEnabled = $0; login = Hub.loginEnabled }))
                .toggleStyle(.switch).padding(.top, 4)
            Toggle("Smooth Wi-Fi while a game is open", isOn: Binding(get: { wifi.forGames }, set: { wifi.forGames = $0 }))
                .toggleStyle(.switch)
            Text("Stops short lag spikes in GeForce NOW, Roblox and other games by pausing AirDrop's radio while you play. macOS asks for your password once.")
                .font(.caption).multilineTextAlignment(.center).foregroundStyle(.secondary).frame(maxWidth: 420).fixedSize(horizontal: false, vertical: true)
            Button("Close") { close() }.buttonStyle(.plain).foregroundStyle(.secondary).padding(.top, 6)
        }
        .frame(maxWidth: .infinity)
    }
}

private struct SetupRow: View {
    let ok: Bool, title: String, why: String
    let fix: (() -> Void)?
    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: ok ? "checkmark.circle.fill" : "circle").font(.title3).foregroundStyle(ok ? .green : .secondary)
            VStack(alignment: .leading, spacing: 1) {
                Text(tr(title)).font(.system(size: 14, weight: .medium))
                Text(tr(why)).font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            if !ok, let fix { Button("Allow…", action: fix) }
        }
        .padding(.vertical, 9)
    }
}

extension SetupAssistant {
    /// At launch: remember that Accessibility was allowed; if a new version lost it, open the permission step.
    func checkPermissionsAfterUpdate() {
        let d = UserDefaults.standard
        let version = UpdateCheck.current, last = d.string(forKey: "lastLaunchedVersion")
        d.set(version, forKey: "lastLaunchedVersion")
        if AXIsProcessTrusted() { d.set(true, forKey: "axWasGranted"); return }
        guard d.bool(forKey: "axWasGranted"), let last, last != version, !SetupAssistant.unpaired else { return }
        dlog("setup: Accessibility lost after the update \(last) → \(version)")
        afterUpdate = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { self.show(step: 3) }
    }
}
