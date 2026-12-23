// Webcam check: feeds a four-colour picture through Webcam.swift into OBS's camera and reads it back like a video-call app.
//   swiftc -swift-version 5 Sources/Webcam.swift Tests/webcam/main.swift -o /tmp/webcam-test && /tmp/webcam-test
// Needs OBS's camera approved and camera permission for the terminal. Never asks for the permission itself.
import AVFoundation
import AppKit

setvbuf(stdout, nil, _IONBF, 0)
var failed = 0
func check(_ ok: Bool, _ what: String) { print((ok ? "ok   " : "FAIL ") + what); if !ok { failed += 1 } }

func picture(_ w: Int, _ h: Int) -> CVPixelBuffer {
    var b: CVPixelBuffer?
    CVPixelBufferCreate(nil, w, h, kCVPixelFormatType_32BGRA, [kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]] as CFDictionary, &b)
    let c = CIContext(), q = [(0, 1, CIColor.red), (1, 1, CIColor.green), (0, 0, CIColor.blue), (1, 0, CIColor.white)]
    var i = CIImage(color: .black).cropped(to: CGRect(x: 0, y: 0, width: w, height: h))
    for (x, y, col) in q { i = CIImage(color: col).cropped(to: CGRect(x: x * w / 2, y: y * h / 2, width: w / 2, height: h / 2)).composited(over: i) }
    c.render(i, to: b!, bounds: i.extent, colorSpace: CGColorSpace(name: CGColorSpace.sRGB))
    return b!
}

final class Reader: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    let s = AVCaptureSession(), lock = NSLock()
    var last: CVPixelBuffer?, n = 0
    func start() throws {
        guard let d = AVCaptureDevice(uniqueID: Webcam.deviceUID) else { throw NSError(domain: "no OBS camera", code: 1) }
        s.addInput(try AVCaptureDeviceInput(device: d))
        let o = AVCaptureVideoDataOutput()
        o.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        o.setSampleBufferDelegate(self, queue: DispatchQueue(label: "read"))
        s.addOutput(o); s.startRunning()
    }
    func captureOutput(_ o: AVCaptureOutput, didOutput b: CMSampleBuffer, from c: AVCaptureConnection) {
        lock.lock(); last = CMSampleBufferGetImageBuffer(b); n += 1; lock.unlock()
    }
    func count() -> Int { lock.lock(); defer { lock.unlock() }; return n }
    /// Colour at a point given as a fraction of the picture, from the top left.
    func at(_ x: Double, _ y: Double) -> String {
        lock.lock(); defer { lock.unlock() }
        guard let b = last else { return "nothing" }
        CVPixelBufferLockBaseAddress(b, .readOnly); defer { CVPixelBufferUnlockBaseAddress(b, .readOnly) }
        let w = CVPixelBufferGetWidth(b), h = CVPixelBufferGetHeight(b)
        let p = CVPixelBufferGetBaseAddress(b)!.assumingMemoryBound(to: UInt8.self) + Int(y * Double(h)) * CVPixelBufferGetBytesPerRow(b) + Int(x * Double(w)) * 4
        switch (p[2] > 128, p[1] > 128, p[0] > 128) {
        case (true, false, false): return "red"; case (false, true, false): return "green"; case (false, false, true): return "blue"
        case (true, true, true): return "white"; case (false, false, false): return "black"; default: return "\(p[2]),\(p[1]),\(p[0])"
        }
    }
}

func feed(_ b: CVPixelBuffer, turns: Int, _ seconds: Double) {
    let end = Date().addingTimeInterval(seconds)
    while Date() < end { Webcam.shared.show(b, turns: turns); usleep(33_000) }
}

let auth = AVCaptureDevice.authorizationStatus(for: .video).rawValue
print("camera permission: \(auth) (3 = allowed)")
print("state: \(Webcam.state)")
check(Webcam.state == .ready, "OBS's camera is found")
guard auth == 3 else { print("no camera permission here: feeding only"); feed(picture(1280, 720), turns: 0, 3); Webcam.shared.stopOnQuit(); exit(2) }
let r = Reader()
do { try r.start() } catch { check(false, "open the camera: \(error)"); exit(1) }

let wide = picture(1280, 720)
feed(wide, turns: 0, 3)
var a = r.count(); feed(wide, turns: 0, 3)
print("pictures per second: \((r.count() - a) / 3)")
check((r.count() - a) / 3 >= 24, "smooth")
check([r.at(0.25, 0.25), r.at(0.75, 0.25), r.at(0.25, 0.75), r.at(0.75, 0.75)] == ["red", "green", "blue", "white"], "wide: upright, not mirrored")
feed(wide, turns: 1, 1.5)
check([r.at(0.42, 0.25), r.at(0.58, 0.25), r.at(0.42, 0.75), r.at(0.58, 0.75), r.at(0.1, 0.5)] == ["blue", "red", "white", "green", "black"], "quarter turn clockwise, black at the sides")
feed(wide, turns: 2, 1.5)
check([r.at(0.25, 0.25), r.at(0.75, 0.75)] == ["white", "red"], "upside down")
feed(wide, turns: 3, 1.5)
check([r.at(0.42, 0.25), r.at(0.58, 0.25), r.at(0.9, 0.5)] == ["green", "white", "black"], "three quarter turns")
Webcam.shared.stop(); sleep(2)
let gone = [r.at(0.25, 0.25), r.at(0.75, 0.25), r.at(0.25, 0.75), r.at(0.75, 0.75)]
check(gone != ["red", "green", "blue", "white"] && gone != ["green", "white", "red", "blue"], "stopped: phone picture is gone (\(gone))")
feed(wide, turns: 0, 2)
check(r.at(0.25, 0.25) == "red", "starts again after a stop")
Webcam.shared.stopOnQuit(); r.s.stopRunning()
print(failed == 0 ? "all ok" : "\(failed) failed"); exit(failed == 0 ? 0 : 1)
