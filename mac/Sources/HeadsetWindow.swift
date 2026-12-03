import AppKit

/// A Meta Quest's view on the Mac. The headset shares it (Horizon asks for consent in the headset each
/// time), the phone passes it on as VIEW_* packets, decoded like the phone's mirror (VideoSink).
/// Opens by itself when the headset starts sharing; closing the window stops the sharing.
final class HeadsetWindow: NSObject, NSWindowDelegate {
    static let shared = HeadsetWindow()

    private var window: NSWindow?
    private let sink = VideoSink()
    private var label: PassthroughLabel?
    private var shown = 0   // frames since the window opened or the headset (re)started (network queue)

    var isShown: Bool { window?.isVisible == true }

    override init() {
        super.init()
        sink.onNeedKeyframe = { Hub.shared.link?.send(HT.viewKey) }
    }

    /// From the menu: open the window and ask the headset for its view.
    func open() {
        show()
        Hub.shared.link?.send(HT.viewStart)
        message(tr("Asking the headset…\nPut it on and tap the PhoneCast notification there (or press “Show my view on the Mac” in PhoneCast)."))
    }

    func close() { window?.close() }

    /// VIEW_* from the phone, on the hub's network queue (frames are decoded right here).
    func packet(_ t: UInt8, _ p: Data) {
        switch t {
        case HT.viewFrame:
            sink.frame(p)
            shown += 1
            if shown == 1 { DispatchQueue.main.async { self.message(nil) } }
        case HT.viewConfig:
            sink.config(p)
        case HT.viewFormat:
            guard p.count >= 8 else { return }
            let b = [UInt8](p)
            let w = Int(b[0]) << 24 | Int(b[1]) << 16 | Int(b[2]) << 8 | Int(b[3])
            let h = Int(b[4]) << 24 | Int(b[5]) << 16 | Int(b[6]) << 8 | Int(b[7])
            sink.reset(); shown = 0
            DispatchQueue.main.async {
                self.show()
                if w > 0, h > 0 { self.window?.contentAspectRatio = NSSize(width: w, height: h) }
                self.message(tr("Waiting for the headset's picture…"))
            }
        case HT.viewStop:
            let why = p.isEmpty ? tr("The headset stopped sharing its view.") : String(decoding: p, as: UTF8.self)
            DispatchQueue.main.async { if self.isShown { self.message(why) } }
        default: break
        }
    }

    private func show() {
        if window == nil {
            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 1120, height: 630),
                             styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
            w.title = tr("Meta Quest — headset view")
            w.isReleasedWhenClosed = false
            w.collectionBehavior = [.fullScreenPrimary]
            w.contentAspectRatio = NSSize(width: 16, height: 9)
            w.delegate = self
            let v = NSView()
            v.wantsLayer = true
            v.layer?.backgroundColor = .black
            sink.layer.frame = v.bounds
            sink.layer.autoresizingMask = [.layerWidthSizable, .layerHeightSizable]
            v.layer?.addSublayer(sink.layer)
            let l = PassthroughLabel(wrappingLabelWithString: "")
            l.textColor = .white; l.alignment = .center; l.font = .systemFont(ofSize: 15)
            l.translatesAutoresizingMaskIntoConstraints = false
            v.addSubview(l)
            NSLayoutConstraint.activate([l.centerXAnchor.constraint(equalTo: v.centerXAnchor), l.centerYAnchor.constraint(equalTo: v.centerYAnchor),
                                         l.widthAnchor.constraint(lessThanOrEqualTo: v.widthAnchor, constant: -80)])
            w.contentView = v
            w.center()
            window = w; label = l
        }
        if window?.isVisible != true { window?.makeKeyAndOrderFront(nil) }
        NSApp.activate(ignoringOtherApps: true)
    }

    private func message(_ s: String?) {
        label?.stringValue = s ?? ""
        label?.isHidden = s == nil
    }

    func windowWillClose(_ n: Notification) {
        Hub.shared.link?.send(HT.viewStop)
        sink.layer.flushAndRemoveImage()
        Hub.shared.link?.queue.async { self.sink.reset(); self.shown = 0 }
    }
}
