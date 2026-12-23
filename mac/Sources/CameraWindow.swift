import AppKit
import AVFoundation

// The Hub reader must never wait for VideoToolbox. When behind, skip dependent
// frames until the next complete IDR (the phone repeats SPS/PPS with it).
final class CameraReceiver {
    let sink = VideoSink(recordable: false)
    let id = Data((0..<8).map { _ in UInt8.random(in: 0...255) })
    private let decode = DispatchQueue(label: "phonecast.camera.decode", qos: .userInitiated)
    private let slots = DispatchSemaphore(value: 2)
    private var waiting = true
    var geometry: ((Int, Int, Int) -> Void)?
    var done: (() -> Void)?
    private var lastGeometry: [Int] = []

    func packet(_ type: UInt8, _ p: Data) {
        guard p.prefix(8) == id else { return }
        if type == HT.cameraStop { ended(); return }
        guard p.count > 14, p.count <= (2 << 20) + 14 else { ended(); return }
        let h = [UInt8](p.prefix(14))
        let width = Int(h[8]) * 256 + Int(h[9]), height = Int(h[10]) * 256 + Int(h[11])
        let turns = Int(h[12])
        guard (1...1920).contains(width), (1...1080).contains(height),
              turns < 4, h[13] <= 1 else { ended(); return }
        if waiting && h[13] == 0 { return }
        guard slots.wait(timeout: .now()) == .success else {
            if !waiting { sink.onNeedKeyframe?() }
            waiting = true
            return
        }
        waiting = false
        if lastGeometry != [width, height, turns] {
            lastGeometry = [width, height, turns]
            geometry?(width, height, turns)
        }
        decode.async {
            defer { self.slots.signal() }
            self.sink.onImage = { Webcam.shared.show($0, turns: turns) }
            self.sink.frame(Data(p.dropFirst(13)))
        }
    }

    func ended() {
        done?()
        done = nil
        decode.async { self.sink.reset(); self.sink.layer.flushAndRemoveImage(); Webcam.shared.stop() }
    }
}

final class CameraWindow: NSWindow {
    private static var current: CameraWindow?
    private let receiver = CameraReceiver()
    private weak var link: HubLink?
    private let hint = NSTextField(wrappingLabelWithString: tr("Tap the request on your phone to start its camera."))

    static func open() {
        guard let link = Hub.shared.link, link.ready else { return }
        if let current, current.link === link { current.makeKeyAndOrderFront(nil); return }
        current?.close()
        let w = CameraWindow(contentRect: NSRect(x: 0, y: 0, width: 800, height: 450),
                             styleMask: .borderless, backing: .buffered, defer: false)
        current = w
        w.link = link
        w.title = tr("Phone camera")
        w.isReleasedWhenClosed = false
        w.backgroundColor = .black
        w.isMovableByWindowBackground = true
        w.contentView?.wantsLayer = true
        let r = w.receiver
        w.contentView?.layer?.addSublayer(r.sink.layer)
        w.hint.textColor = .white
        w.hint.font = .systemFont(ofSize: 15)
        w.hint.alignment = .center
        w.hint.translatesAutoresizingMaskIntoConstraints = false
        if let v = w.contentView {
            v.addSubview(w.hint)
            NSLayoutConstraint.activate([w.hint.centerXAnchor.constraint(equalTo: v.centerXAnchor),
                                         w.hint.centerYAnchor.constraint(equalTo: v.centerYAnchor),
                                         w.hint.widthAnchor.constraint(lessThanOrEqualToConstant: 420)])
        }
        r.geometry = { [weak w] width, height, turns in
            DispatchQueue.main.async { w?.fit(width, height, turns) }
        }
        r.done = { [weak w] in DispatchQueue.main.async { w?.close() } }
        r.sink.onNeedKeyframe = { [weak link, weak r] in
            link?.queue.async { [weak link, weak r] in
                if let r, link?.camera === r { link?.send(HT.cameraKey, r.id) }
            }
        }
        w.center()
        w.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        link.queue.async {
            link.camera = r
            link.send(HT.cameraStart, r.id)
        }
    }

    private func fit(_ width: Int, _ height: Int, _ turns: Int) {
        hint.isHidden = true
        let portrait = turns % 2 == 1
        let size = CGSize(width: portrait ? height : width, height: portrait ? width : height)
        let visible = screen?.visibleFrame ?? frame
        let scale = min(1, visible.width * 0.75 / size.width, visible.height * 0.75 / size.height)
        let box = CGSize(width: size.width * scale, height: size.height * scale)
        let center = NSPoint(x: frame.midX, y: frame.midY)
        setFrame(NSRect(x: center.x - box.width / 2, y: center.y - box.height / 2,
                        width: box.width, height: box.height), display: true)
        let layer = receiver.sink.layer
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        layer.bounds = CGRect(x: 0, y: 0, width: CGFloat(width) * scale, height: CGFloat(height) * scale)
        layer.position = CGPoint(x: box.width / 2, y: box.height / 2)
        layer.setAffineTransform(CGAffineTransform(rotationAngle: -CGFloat(turns) * .pi / 2))
        CATransaction.commit()
    }

    override var canBecomeKey: Bool { true }
    override func keyDown(with event: NSEvent) {
        if event.keyCode == 53 { close() } else { super.keyDown(with: event) }
    }
    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        if event.modifierFlags.contains(.command), event.charactersIgnoringModifiers == "w" {
            close(); return true
        }
        return super.performKeyEquivalent(with: event)
    }
    override func close() {
        if Self.current === self {
            Self.current = nil
            if let link {
                link.queue.async { [receiver] in
                    guard link.camera === receiver else { return }
                    link.camera = nil
                    link.send(HT.cameraStop, receiver.id)
                    receiver.ended()
                }
            }
        }
        super.close()
    }
}
