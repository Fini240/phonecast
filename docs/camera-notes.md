# Phone camera to OBS without USB debugging

**Why bypass the mirror.** The mirror authenticates viewers at HELLO, but
`Link.swift:33` disables TLS. `StreamServer.kt:onFrame` fans the same H.264 out to
all viewers over raw TCP or `UdpVideo.kt:send` datagrams. The UDP token and repair
shards provide no confidentiality. `Media.kt:VideoEncoder` requires a concrete
StreamServer. Swapping the display for Camera2 would expose camera frames to
other viewers and the network. Disconnecting the approving Mac could leave
other viewers receiving video.

**Prototype.** Call `CameraWindow.open()` on the Mac main thread with an active
QR-paired Hub link. The black window waits for phone consent. Drag the picture
to move it. Esc or ⌘W closes it and sends Stop. A separate VideoSink decodes
off the Hub reader and cannot feed the mirror recorder. No audio or remote input.

Hub TLS 1.3 packets use the existing type and big-endian length header. Start
(96), Stop (97), Frame (98) and Key (99) begin with an opaque eight-byte Mac
request ID. Frame adds u16 width, u16 height, u8 clockwise quarter turns and
u8 key flag, then Annex B AVC with SPS/PPS on sync frames. Approval is bound to
the authenticated Client object and a phone-local token. No reconnect resume.
Like Quest, skip dependent frames after congestion and request a sync frame.
A separate two-frame queue yields to control and bulk at every packet boundary.
An in-flight TCP write can still delay another packet.

Camera2 feeds a MediaCodec Surface, preferring 1920×1080 at 30 fps. Use Switch
camera in the ongoing notification. Rotation follows the display using
[CameraX's relative image rotation](https://github.com/androidx/androidx/blob/androidx-main/camera/camera-core/src/main/java/androidx/camera/core/impl/utils/CameraOrientationUtil.java).
Verify both lenses, orientation lock, OBS output, file traffic and disconnects
on hardware before shipping.

**Android 14–17, target 35.** A background Hub request alone cannot start a
[camera foreground service](https://developer.android.com/develop/background-work/services/fgs/service-types#camera).
CAMERA is while-in-use. From API 34 the OS can throw SecurityException at
service creation even if a permission check succeeds. A notification interaction
is a [limited exception](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start#wiu-exemptions).
Use a visible activity for reliable consent. Tap the request on the phone,
tap Start camera for the named Mac and grant camera access if prompted.
Reject expired requests and blocked notifications. Promote while visible with
type camera and an ongoing notification with Stop before opening the camera.
Capture can then continue in background. The manifest adds CAMERA,
FOREGROUND_SERVICE_CAMERA and a private consent activity and camera service, retaining the existing
FOREGROUND_SERVICE and POST_NOTIFICATIONS. Keep mediaProjection separate.

**OBS 32.1.2 on this Mac.** The installed mac-capture plugin contains
WindowCapture and initWithDesktopIndependentWindow:. [OBS documents single-window
capture](https://obsproject.com/kb/macos-screen-capture-source), including a toggle
for empty titles. Expect a visible named borderless window to work via macOS
Screen Capture → Window Capture → Start Virtual Camera. Verify enumeration,
moving frames and call output live. None were tested. The bundled
mac-camera-extension contains OBSCameraStreamSink and OBSCameraStreamSource.
mac-virtualcam imports CMIOStreamCopyBufferQueue, CMIODeviceStartStream and
CMSimpleQueueEnqueue. This supports a possible direct producer, but proves
neither third-party authorization nor a stable contract or even activation.
Use OBS as the producer.
