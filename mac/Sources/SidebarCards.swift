import AppKit
import SwiftUI

// The top of the sidebar (like LinkMyMac): PhoneCast's name, a card for the phone, a collapsible card of quick
// controls (Do Not Disturb, ring, mirror, clipboard, and which computer the keyboard and mouse drive), and a small
// now-playing card at the bottom.

struct SidebarBrand: View {
    var body: some View {
        VStack(spacing: 6) {
            Image(nsImage: NSApp.applicationIconImage).resizable().frame(width: 46, height: 46)
            Text(verbatim: "PhoneCast").font(.system(size: 17, weight: .semibold))
        }
        .frame(maxWidth: .infinity)
        .padding(.top, 2).padding(.bottom, 4)
        .selectionDisabled()
    }
}

private struct SideCard<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        content
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(Color.primary.opacity(0.06)))
    }
}

struct SidebarPhoneCard: View {
    @EnvironmentObject var store: Store
    var body: some View {
        SideCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 10) {
                    ZStack(alignment: .bottomTrailing) {
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(store.connected ? Color.accentColor.opacity(0.18) : Color.primary.opacity(0.08))
                            .frame(width: 34, height: 40)
                            .overlay(Image(systemName: "smartphone").font(.system(size: 17)).foregroundStyle(store.connected ? Color.accentColor : .secondary))
                        Circle().fill(store.connected ? Color.green : Color.orange).frame(width: 9, height: 9)
                            .overlay(Circle().stroke(Color(nsColor: .windowBackgroundColor), lineWidth: 1.5)).offset(x: 3, y: 3)
                    }
                    VStack(alignment: .leading, spacing: 1) {
                        Text(store.phoneName).font(.system(size: 14, weight: .semibold)).lineLimit(1)
                        Text(store.connected ? (store.rttMs >= 0 ? tr("Connected · %d ms", Int(store.rttMs.rounded())) : tr("Connected")) : tr("Not connected"))
                            .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                if store.connected {
                    HStack(spacing: 10) {
                        if let net = (store.phoneStatus["net"] as? String)?.components(separatedBy: " · ").first, !net.isEmpty {
                            Label(net, systemImage: net.lowercased().contains("wi") ? "wifi" : "antenna.radiowaves.left.and.right")
                        }
                        Spacer(minLength: 0)
                        if let b = store.phoneStatus["battery"] as? Int {
                            let charging = store.phoneStatus["charging"] as? Bool ?? false
                            Label("\(b) %", systemImage: charging ? "battery.100.bolt" : b > 60 ? "battery.75" : b > 30 ? "battery.50" : "battery.25")
                                .help(phoneChargeText(store.phoneStatus) ?? "")
                        }
                        Menu {
                            Button(tr("Mirror phone")) { Hub.shared.mirror() }
                            Button(store.ringing ? tr("Stop ringing") : tr("Ring the phone")) { Hub.shared.ring(!store.ringing) }
                            Button(tr("Show on map")) { Continuity.locatePhone() }
                            Button(tr("Phone in Finder")) { Continuity.openInFinder() }
                            Button(tr("Send clipboard")) { Hub.shared.sendClipboard(nil) }
                        } label: { Image(systemName: "ellipsis") }
                            .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
                    }
                    .font(.caption).foregroundStyle(.secondary).labelStyle(.titleAndIcon)
                }
            }
        }
        .selectionDisabled()
    }
}

struct SidebarQuickControls: View {
    @EnvironmentObject var store: Store
    @ObservedObject private var desk = Desk.shared
    @AppStorage("quickControlsOpen") private var open = true

    var body: some View {
        SideCard {
            VStack(alignment: .leading, spacing: 8) {
                Button { withAnimation(.easeInOut(duration: 0.18)) { open.toggle() } } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "chevron.right").font(.caption.weight(.semibold)).rotationEffect(.degrees(open ? 90 : 0))
                        Text("Quick controls").font(.system(size: 12, weight: .semibold))
                        Spacer()
                    }
                    .foregroundStyle(.secondary).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                if open {
                    LazyVGrid(columns: [GridItem(.flexible(), spacing: 6), GridItem(.flexible(), spacing: 6)], spacing: 6) {
                        Tile(symbol: store.phoneDnd ? "moon.fill" : "moon", title: "Do Not Disturb", on: store.phoneDnd) { Hub.shared.togglePhoneDnd(nil) }
                        Tile(symbol: store.ringing ? "bell.and.waves.left.and.right.fill" : "bell", title: store.ringing ? "Ringing" : "Ring phone", on: store.ringing) { Hub.shared.ring(!store.ringing) }
                        Tile(symbol: "rectangle.on.rectangle", title: "Mirror", on: store.phoneCasting) { Hub.shared.mirror() }
                        Tile(symbol: "doc.on.clipboard", title: "Send clipboard", on: false) { Hub.shared.sendClipboard(nil) }
                    }
                    .disabled(!store.connected)
                    .opacity(store.connected ? 1 : 0.5)
                    if desk.state != .off && desk.state != .waiting {
                        Divider().padding(.vertical, 2)
                        HStack(spacing: 8) {
                            Image(systemName: "keyboard").font(.system(size: 15)).foregroundStyle(Color.accentColor)
                                .frame(width: 28, height: 28).background(Color.accentColor.opacity(0.15), in: RoundedRectangle(cornerRadius: 7))
                            VStack(alignment: .leading, spacing: 0) {
                                Text("Keyboard & mouse").font(.system(size: 12, weight: .semibold))
                                Text(desk.rttMs.map { tr("%d ms", $0) } ?? tr("Connected")).font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                        // which computer the keyboard and mouse drive right now (⌃⌥J does the same)
                        let onPc = desk.state == .sending
                        HStack(spacing: 6) {
                            Tile(symbol: "laptopcomputer", title: "Mac", sub: onPc ? "Use here" : "In use", on: !onPc) { if onPc { desk.jump() } }
                            Tile(symbol: "pc", title: "PC", sub: onPc ? "In use" : "Use here", on: onPc) { if !onPc { desk.jump() } }
                        }
                    }
                }
            }
        }
        .selectionDisabled()
    }

    private struct Tile: View {
        let symbol: String, title: String
        var sub: String? = nil
        let on: Bool
        let action: () -> Void
        @State private var hover = false
        var body: some View {
            Button(action: action) {
                VStack(spacing: 3) {
                    Image(systemName: symbol).font(.system(size: 17))
                    Text(tr(title)).font(.system(size: 11, weight: .medium)).lineLimit(2).multilineTextAlignment(.center)
                    if let sub { Text(tr(sub)).font(.system(size: 10)).foregroundStyle(.secondary) }
                }
                .foregroundStyle(on ? Color.accentColor : .primary)
                .frame(maxWidth: .infinity, minHeight: 58)
                .padding(.vertical, 4)
                .background(on ? Color.accentColor.opacity(0.16) : Color.primary.opacity(hover ? 0.09 : 0.05), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .onHover { hover = $0 }
        }
    }
}

/// The phone's media, small, at the bottom of the sidebar.
struct SidebarNowPlaying: View {
    let np: Store.NowPlaying
    var body: some View {
        SideCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Group {
                        if let art = np.art { Image(nsImage: art).resizable().aspectRatio(contentMode: .fill) }
                        else { Image(systemName: "music.note").foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity).background(.quaternary) }
                    }
                    .frame(width: 32, height: 32).clipShape(RoundedRectangle(cornerRadius: 6))
                    VStack(alignment: .leading, spacing: 0) {
                        Text(np.title).font(.system(size: 12, weight: .semibold)).lineLimit(1)
                        Text(np.artist.isEmpty ? np.app : np.artist).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                    }
                }
                HStack {
                    Spacer()
                    Button { Hub.shared.mediaCommand("prev") } label: { Image(systemName: "backward.fill") }
                    Spacer()
                    Button { Hub.shared.mediaCommand("toggle") } label: { Image(systemName: np.playing ? "pause.fill" : "play.fill").font(.system(size: 17)) }
                    Spacer()
                    Button { Hub.shared.mediaCommand("next") } label: { Image(systemName: "forward.fill") }
                    Spacer()
                }
                .buttonStyle(.plain).foregroundStyle(.primary)
            }
        }
    }
}
