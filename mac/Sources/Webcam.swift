import AppKit
import CoreImage
import CoreMediaIO
import SwiftUI

/// The phone camera as a webcam in Discord, WhatsApp, FaceTime…: macOS only takes virtual cameras from a system
/// extension signed with a paid developer account, so Pockdoor hands its picture to the free one that comes with OBS
/// ("OBS Virtual Camera"). OBS has to be installed and its camera approved once; OBS itself doesn't have to run.
final class Webcam {
    static let shared = Webcam()
    /// The fixed ID of OBS's camera (CMIO extension).
    static let deviceUID = "7626645E-4425-469E-9D8B-97E0FA59AC75"
    static let width = 1920, height = 1080
    static let obs = "com.obsproject.obs-studio"

    static var enabled: Bool {
        get { UserDefaults.standard.object(forKey: "webcam") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "webcam"); if !newValue { shared.stop() } }
    }

    private let q = DispatchQueue(label: "phonecast.webcam", qos: .userInitiated)
    private let busy = DispatchSemaphore(value: 1)
    private let ci = CIContext(options: [.cacheIntermediates: false])
    // on q
    private var device: CMIOObjectID = 0, stream: CMIOStreamID = 0
    private var queue: CMSimpleQueue?
    private var pool: CVPixelBufferPool?
    private var retryAt = Date.distantPast

    /// Any thread; a picture that comes while the last one is still being drawn is skipped.
    func show(_ image: CVPixelBuffer, turns: Int) {
        guard Self.enabled, busy.wait(timeout: .now()) == .success else { return }
        q.async { [self] in
            defer { busy.signal() }
            guard Self.enabled, open(), let out = draw(image, turns) else { return }
            send(out)
        }
    }

    /// The camera went off: apps see OBS's own placeholder again.
    func stop() { q.async { self.close() } }
    func stopOnQuit() { q.sync { close() } }

    private func close() {
        if stream != 0 { CMIODeviceStopStream(device, stream) }
        device = 0; stream = 0; queue = nil; pool = nil; retryAt = .distantPast
    }

    // MARK: finding OBS's camera

    static func find() -> CMIOObjectID? {
        list(CMIOObjectID(kCMIOObjectSystemObject), kCMIOHardwarePropertyDevices).first { uid($0) == deviceUID }
    }

    private static func address(_ s: Int) -> CMIOObjectPropertyAddress {
        .init(mSelector: CMIOObjectPropertySelector(s), mScope: CMIOObjectPropertyScope(kCMIOObjectPropertyScopeGlobal),
              mElement: CMIOObjectPropertyElement(kCMIOObjectPropertyElementMain))
    }
    private static func list(_ o: CMIOObjectID, _ s: Int) -> [CMIOObjectID] {
        var a = address(s), size: UInt32 = 0, used: UInt32 = 0
        guard CMIOObjectGetPropertyDataSize(o, &a, 0, nil, &size) == 0, size > 0 else { return [] }
        var ids = [CMIOObjectID](repeating: 0, count: Int(size) / MemoryLayout<CMIOObjectID>.size)
        guard CMIOObjectGetPropertyData(o, &a, 0, nil, size, &used, &ids) == 0 else { return [] }
        return ids
    }
    private static func uid(_ o: CMIOObjectID) -> String? {
        var a = address(kCMIODevicePropertyDeviceUID), used: UInt32 = 0
        var s: Unmanaged<CFString>?
        guard CMIOObjectGetPropertyData(o, &a, 0, nil, UInt32(MemoryLayout<CFString?>.size), &used, &s) == 0 else { return nil }
        return s?.takeRetainedValue() as String?
    }
    /// 0 = apps put pictures in, 1 = apps read them.
    private static func direction(_ o: CMIOObjectID) -> UInt32? {
        var a = address(kCMIOStreamPropertyDirection), used: UInt32 = 0, v: UInt32 = 9
        return CMIOObjectGetPropertyData(o, &a, 0, nil, 4, &used, &v) == 0 ? v : nil
    }

    private func open() -> Bool {
        if stream != 0 { return true }
        guard Date() >= retryAt else { return false }
        retryAt = Date().addingTimeInterval(3)
        guard let d = Self.find(), let s = Self.list(d, kCMIODevicePropertyStreams).first(where: { Self.direction($0) == 0 }) else { return false }
        var u: Unmanaged<CMSimpleQueue>?
        guard CMIOStreamCopyBufferQueue(s, { _, _, _ in }, nil, &u) == 0, let cq = u?.takeRetainedValue() else { return false }
        var p: CVPixelBufferPool?
        CVPixelBufferPoolCreate(nil, nil, [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA, kCVPixelBufferWidthKey: Self.width,
                                           kCVPixelBufferHeightKey: Self.height, kCVPixelBufferIOSurfacePropertiesKey: [:] as [CFString: Any]] as CFDictionary, &p)
        guard let p else { return false }
        let e = CMIODeviceStartStream(d, s)
        guard e == 0 else { NSLog("webcam: start failed (\(e))"); return false }
        (device, stream, queue, pool) = (d, s, cq, p)
        return true
    }

    // MARK: pictures

    /// Upright, whole, centred on black; `turns` are quarter turns clockwise.
    static func place(_ size: CGSize, turns: Int) -> CGAffineTransform {
        let side = turns % 2 == 1
        let w = side ? size.height : size.width, h = side ? size.width : size.height
        let k = min(CGFloat(width) / w, CGFloat(height) / h)
        return CGAffineTransform(translationX: -size.width / 2, y: -size.height / 2)
            .concatenating(.init(rotationAngle: -CGFloat(turns) * .pi / 2))
            .concatenating(.init(scaleX: k, y: k))
            .concatenating(.init(translationX: CGFloat(width) / 2, y: CGFloat(height) / 2))
    }

    private func draw(_ image: CVPixelBuffer, _ turns: Int) -> CVPixelBuffer? {
        guard let pool else { return nil }
        var out: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nil, pool, [kCVPixelBufferPoolAllocationThresholdKey: 8] as CFDictionary, &out) == 0, let out else { return nil }
        let box = CGRect(x: 0, y: 0, width: Self.width, height: Self.height)
        let src = CIImage(cvPixelBuffer: image)
        let pic = src.transformed(by: Self.place(src.extent.size, turns: turns)).composited(over: CIImage(color: .black).cropped(to: box))
        ci.render(pic, to: out, bounds: box, colorSpace: CGColorSpace(name: CGColorSpace.sRGB))
        return out
    }

    private func send(_ b: CVPixelBuffer) {
        guard let queue, CMSimpleQueueGetCount(queue) < CMSimpleQueueGetCapacity(queue) else { return }
        var f: CMVideoFormatDescription?, sample: CMSampleBuffer?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: b, formatDescriptionOut: &f)
        guard let f else { return }
        var t = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        guard CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: b, formatDescription: f, sampleTiming: &t, sampleBufferOut: &sample) == 0,
              let sample else { return }
        let r = Unmanaged.passRetained(sample)
        if CMSimpleQueueEnqueue(queue, element: r.toOpaque()) != 0 { r.release() }
    }

    // MARK: set-up

    enum State { case ready, notApproved, noOBS }
    static var state: State {
        if find() != nil { return .ready }
        return NSWorkspace.shared.urlForApplication(withBundleIdentifier: obs) == nil ? .noOBS : .notApproved
    }
}

/// Settings: the phone camera in video calls.
struct WebcamSection: View {
    @State private var on = Webcam.enabled
    @State private var state = Webcam.State.ready
    var body: some View {
        Section("Phone camera in video calls") {
            Toggle("Use the phone camera as a webcam", isOn: Binding(get: { on }, set: { on = $0; Webcam.enabled = $0 }))
            if on {
                switch state {
                case .ready:
                    Label("Ready", systemImage: "checkmark.circle.fill").foregroundStyle(.green)
                    Text("Start “Phone camera” in the Overview, then choose “OBS Virtual Camera” as the camera in Discord, WhatsApp or another app. OBS itself can stay closed. Keep the camera window open during the call; Esc closes it. Only the picture comes from the phone, not the sound.")
                        .font(.caption).foregroundStyle(.secondary)
                case .notApproved:
                    Text("One step is missing: in OBS, click “Start Virtual Camera” once and allow “OBS Virtual Camera” in System Settings → General → Login Items & Extensions → Camera Extensions. After that OBS can stay closed.")
                        .font(.caption).foregroundStyle(.secondary)
                    HStack {
                        Button("Open OBS") {
                            if let u = NSWorkspace.shared.urlForApplication(withBundleIdentifier: Webcam.obs) { NSWorkspace.shared.open(u) }
                        }
                        Button("Open System Settings") { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.LoginItems-Settings.extension")!) }
                        Button("Check again") { state = Webcam.state }
                    }
                case .noOBS:
                    Text("macOS needs a camera extension for this. The free app OBS Studio brings one: install it, start its virtual camera once and allow it. After that OBS can stay closed.")
                        .font(.caption).foregroundStyle(.secondary)
                    HStack {
                        Button("Get OBS Studio") { NSWorkspace.shared.open(URL(string: "https://obsproject.com/download")!) }
                        Button("Check again") { state = Webcam.state }
                    }
                }
            }
        }
        .onAppear { state = Webcam.state }
    }
}
