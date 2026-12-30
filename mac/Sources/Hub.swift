import AppKit
import Network
import IOKit.ps
import ServiceManagement
import Combine
import CryptoKit

/// Hub packet types (same numbers as HubProto on the phone). Both directions: [u8 type][u32 len][payload].
enum HT {
    static let hello: UInt8 = 1, helloOK: UInt8 = 2, helloBad: UInt8 = 3, ping: UInt8 = 4, pong: UInt8 = 5, status: UInt8 = 6
    static let hubNonce: UInt8 = 7   // phone->mac, 16 bytes, first packet (QR pairing proofs)
    static let notif: UInt8 = 10, notifGone: UInt8 = 11, notifAction: UInt8 = 12
    static let fileBegin: UInt8 = 20, fileData: UInt8 = 21, fileEnd: UInt8 = 22, fileCancel: UInt8 = 23
    static let fileStop: UInt8 = 24, fileResult: UInt8 = 25   // receiver -> sender, only with "fileAck" (Transfer.swift)
    static let clip: UInt8 = 30
    static let castReady: UInt8 = 40, castStopped: UInt8 = 41, castRequest: UInt8 = 42, castForget: UInt8 = 43
    static let screenStart: UInt8 = 50, screenStop: UInt8 = 51, screenFormat: UInt8 = 52, screenConfig: UInt8 = 53
    static let screenFrame: UInt8 = 54, screenKey: UInt8 = 55, screenDenied: UInt8 = 56
    static let screenCursor: UInt8 = 57, screenCursorImg: UInt8 = 58   // to a viewer that draws the pointer itself (a headset)
    // a Meta Quest's view, through the phone (HeadsetWindow.swift)
    static let viewStart: UInt8 = 90, viewStop: UInt8 = 91, viewFormat: UInt8 = 92, viewConfig: UInt8 = 93
    static let cameraStart: UInt8 = 96, cameraStop: UInt8 = 97, cameraFrame: UInt8 = 98, cameraKey: UInt8 = 99
    static let viewFrame: UInt8 = 94, viewKey: UInt8 = 95
    static let input: UInt8 = 60, macAction: UInt8 = 61, pointer: UInt8 = 62   // pointer: mac->phone, the pointer on the phone (Desk.swift)
    static let req: UInt8 = 70, resp: UInt8 = 71, event: UInt8 = 72
    static let agentReq: UInt8 = 80, agentResp: UInt8 = 81, agentEvent: UInt8 = 82   // Agents (AgentHub.swift)
}

/// One TCP connection to the phone's hub (port 27185).
final class HubLink {
    private let conn: NWConnection
    let queue = DispatchQueue(label: "phonecast.hub", qos: .userInteractive)
    private var closed = false
    var onPacket: ((UInt8, Data) -> Void)?   // called on `queue`
    var camera: CameraReceiver?   // confined to this authenticated link's queue
    var onReady: (() -> Void)?
    var onClose: ((String) -> Void)?
    private(set) var videoInFlight = 0
    private let lock = NSLock()

    /// The phone's address as this connection reaches it (for dev-server previews).
    var remoteHost: String? {
        if case .hostPort(let h, _) = conn.currentPath?.remoteEndpoint { return "\(h)".split(separator: "%").first.map(String.init) }
        return nil
    }

    /// SHA-256 of the phone's TLS certificate seen on this connection.
    private(set) var certFingerprint: String?
    /// The phone accepted the PIN (HELLO_OK). Nothing but pings is acted on before that.
    private(set) var ready = false
    /// The phone's nonce (QR proofs are HMACs over it); nil from phones older than QR pairing.
    private(set) var nonce: Data?
    /// The phone said "fileAck" in HELLO_OK: it understands FILE_STOP / FILE_RESULT (set before `onReady`).
    private(set) var fileAck = false
    /// HELLO_OK check (the phone's QR proof); false closes the link.
    var verifyOK: ((Data) -> Bool)?
    private var helloSent = false
    private var makeHello: ((Data?, String?, @escaping (Data?) -> Void) -> Void)?

    /// `trust(fingerprint)` decides whether this is the paired phone (key pinned on first pairing).
    init(endpoint: NWEndpoint, trust: @escaping (String) -> Bool) {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = 5
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 5
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        let q = DispatchQueue(label: "phonecast.hub.tls")
        var seen: String?
        sec_protocol_options_set_verify_block(sec, { _, secTrust, complete in
            let t = sec_trust_copy_ref(secTrust).takeRetainedValue()
            guard let chain = SecTrustCopyCertificateChain(t) as? [SecCertificate], let leaf = chain.first else { complete(false); return }
            let fp = SHA256.hash(data: SecCertificateCopyData(leaf) as Data).map { String(format: "%02X", $0) }.joined()
            seen = fp
            complete(trust(fp))
        }, q)
        let params = NWParameters(tls: tls, tcp: tcp)
        params.serviceClass = .responsiveData
        conn = NWConnection(to: endpoint, using: params)
        fpGetter = { seen }
    }
    private var fpGetter: () -> String? = { nil }

    /// `hello(nonce, fingerprint, answer)` builds HELLO once the phone's nonce is in (answer nil = close).
    func start(hello: @escaping (Data?, String?, @escaping (Data?) -> Void) -> Void) {
        makeHello = hello
        conn.stateUpdateHandler = { [weak self] st in
            guard let self else { return }
            switch st {
            case .ready:
                self.certFingerprint = self.fpGetter()
                self.readHeader()
                // phones from before QR pairing don't send a nonce: say hello without one
                self.queue.asyncAfter(deadline: .now() + 1.5) { [weak self] in self?.sayHello() }
            case .failed(let e): self.finish("failed: \(e.localizedDescription)")
            case .waiting(let e): self.finish("unreachable: \(e.localizedDescription)")
            case .cancelled: self.finish("disconnected")
            default: break
            }
        }
        conn.start(queue: queue)
    }

    func close(_ why: String = "closed") { queue.async { self.finish(why) } }

    private func sayHello() {
        if helloSent || closed { return }
        helloSent = true
        makeHello?(nonce, certFingerprint) { [weak self] d in
            guard let self else { return }
            self.queue.async { if let d { self.send(HT.hello, d) } else { self.finish("pairing cancelled") } }
        }
    }

    private func finish(_ why: String) {
        if closed { return }
        closed = true
        conn.cancel()
        camera?.ended(); camera = nil
        onClose?(why)
    }

    private func readHeader() {
        conn.receive(minimumIncompleteLength: 5, maximumLength: 5) { [weak self] d, _, done, err in
            guard let self else { return }
            guard let d, d.count == 5, err == nil else { self.finish(done ? "phone closed the link" : "read error"); return }
            let b = [UInt8](d)
            let len = Int(b[1]) << 24 | Int(b[2]) << 16 | Int(b[3]) << 8 | Int(b[4])
            if len == 0 { self.deliver(b[0], Data()); self.readHeader() } else { self.readBody(b[0], len) }
        }
    }

    private func readBody(_ t: UInt8, _ len: Int) {
        conn.receive(minimumIncompleteLength: len, maximumLength: len) { [weak self] d, _, _, err in
            guard let self else { return }
            guard let d, d.count == len, err == nil else { self.finish("read error"); return }
            self.deliver(t, d); self.readHeader()
        }
    }

    private func deliver(_ t: UInt8, _ p: Data) {
        if t == HT.hubNonce { if !helloSent, p.count == 16 { nonce = p; sayHello() }; return }
        if t == HT.helloOK {
            if let v = verifyOK, !v(p) { finish("the phone couldn't prove the QR pairing"); return }
            fileAck = ((try? JSONSerialization.jsonObject(with: p)) as? [String: Any])?["fileAck"] as? Bool == true
            ready = true; onReady?()
        }
        if t == HT.helloBad {
            let why = String(decoding: p, as: UTF8.self)
            finish(why == "locked" ? "locked" : why == "qr" ? "qr not known" : "wrong PIN"); return
        }
        onPacket?(t, p)
    }

    private func frame(_ t: UInt8, _ p: Data) -> Data {
        var d = Data(capacity: p.count + 5)
        let n = UInt32(p.count).bigEndian
        d.append(t); withUnsafeBytes(of: n) { d.append(contentsOf: $0) }; d.append(p)
        return d
    }

    func send(_ t: UInt8, _ p: Data = Data(), done: (() -> Void)? = nil) {
        if closed { done?(); return }
        conn.send(content: frame(t, p), completion: .contentProcessed { _ in done?() })
    }

    /// A video frame; false = dropped because the network is behind.
    func sendVideo(_ t: UInt8, _ p: Data, maxInFlight: Int = 3) -> Bool {
        lock.lock()
        if videoInFlight >= maxInFlight { lock.unlock(); return false }
        videoInFlight += 1; lock.unlock()
        send(t, p) { [weak self] in guard let self else { return }; self.lock.lock(); self.videoInFlight -= 1; self.lock.unlock() }
        return true
    }
}

/// The always-on link to the phone: notifications, messages, calls, files, clipboard, monitor.
/// UI state lives in `Store`; this class talks to the phone.
final class Hub: NSObject, NSMenuDelegate {
    static let shared = Hub()
    let store = Store.shared

    private(set) var link: HubLink?
    private var found: [String: NWEndpoint] = [:]
    private var browser: NWBrowser?
    private var candidateIndex = 0
    private var restartCandidates = false
    /// Linked through the internet relay: allow more delay, and move back to Wi-Fi when the phone shows up here.
    private var viaRelay = false
    private var lastWifiTry: CFTimeInterval = 0
    private var wifiProbing = false
    private var lastPong: CFTimeInterval = 0
    private var retryWork: DispatchWorkItem?
    private var statusItem: NSStatusItem!
    let stats = MacStats()
    let probes = DeviceProbes()
    let screen = MacScreen()
    private var clipCount = NSPasteboard.general.changeCount
    private var clipFromPhone = -1
    private var nextReq = 1
    private var pending: [Int: (Result<Any, HubError>) -> Void] = [:]
    /// Files the Mac asked for (request id -> what to do once it's here, or when it can't come).
    private struct Fetch { let then: (URL) -> Void; let failed: (() -> Void)? }
    private var wanted: [Int: Fetch] = [:]
    private var bag: Set<AnyCancellable> = []

    struct HubError: Error { let message: String; let permission: Bool }

    var connected: Bool { store.connected }
    var onCastReady: (() -> Void)?
    var onOpenWindow: (() -> Void)?
    var onOpenMain: (() -> Void)?

    func start() {
        // zips of folders an earlier run was sending when it quit or crashed
        DispatchQueue.global(qos: .utility).async { TransferTemp.cleanStaleZips() }
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        statusItem.button?.image = Self.menuGlyph(lit: false)
        statusItem.button?.imagePosition = .imageLeading
        let m = NSMenu(); m.delegate = self; statusItem.menu = m
        store.objectWillChange.sink { [weak self] _ in
            DispatchQueue.main.async { self?.refreshStatusItem() }
        }.store(in: &bag)
        refreshStatusItem()

        let b = NWBrowser(for: .bonjour(type: "_phonecasthub._tcp", domain: nil), using: .tcp)
        b.browseResultsChangedHandler = { [weak self] results, _ in
            DispatchQueue.main.async {
                guard let self else { return }
                var f: [String: NWEndpoint] = [:]
                for r in results { if case let .service(name, _, _, _) = r.endpoint { f[name] = r.endpoint } }
                self.found = f
                if !self.connected && self.link == nil { self.connect() }
            }
        }
        b.start(queue: .main)
        browser = b

        screen.hub = self
        probes.onUpdate = { [weak self] r in self?.store.devices = r }
        probes.start()
        Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.tick() }
        Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in self?.sendStatus() }
        Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in self?.watchClipboard() }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in self?.connect() }
        // the relay says the phone left this network: stop waiting on a home address, start over internet-first
        Relay.shared.onAway = { [weak self] in
            guard let self, !self.store.connected else { return }
            if let l = self.link, !l.ready, !self.asking {
                self.restartCandidates = true     // onClose starts over at the first (internet) way
                l.close("the phone is away")
            } else if self.link == nil {
                self.candidateIndex = 0; self.connect()
            }
        }
    }

    // MARK: connection

    private func candidates() -> [(NWEndpoint, String)] {
        let d = UserDefaults.standard
        if let h = ProcessInfo.processInfo.environment["PHONECAST_TEST_HOST"] {
            return [(.hostPort(host: NWEndpoint.Host(h), port: 27185), "test phone")]
        }
        var out: [(NWEndpoint, String)] = []
        for name in found.keys.sorted() { out.append((found[name]!, name)) }
        if let h = d.string(forKey: "host"), !h.isEmpty { out.append((.hostPort(host: NWEndpoint.Host(h), port: 27185), h)) }
        if let h = d.string(forKey: "lastHubHost"), !h.isEmpty, h != d.string(forKey: "host"), h != d.string(forKey: "tailnetHost") {
            out.append((.hostPort(host: NWEndpoint.Host(h), port: 27185), h))
        }
        if let ts = d.string(forKey: "tailnetHost"), !ts.isEmpty { out.append((.hostPort(host: NWEndpoint.Host(ts), port: 27185), "\(ts) (Tailscale)")) }
        // last: over the internet, from any network (see Relay.swift): direct IPv6 first, then the relay
        if Relay.forced { out = [] }
        var remote = Relay.shared.directEndpoints(27185)
        if let r = Relay.shared.endpoint(27185) { remote.append((r, Relay.label)) }
        // the phone is somewhere else (the relay knows): don't spend ~20 s on home addresses first
        return Relay.shared.phoneAway ? remote + out : out + remote
    }

    func connect() {
        retryWork?.cancel(); retryWork = nil
        guard link == nil else { return }
        let pin = UserDefaults.standard.string(forKey: "pin") ?? ""
        let c = candidates()
        guard !c.isEmpty else { store.linkState = "Looking for the phone…"; scheduleRetry(); return }
        if candidateIndex >= c.count { candidateIndex = 0 }
        let (ep, label) = c[candidateIndex]
        let l = HubLink(endpoint: ep) { fp in
            // first pairing: remember the phone's key; afterwards only that phone is accepted
            guard let pinned = UserDefaults.standard.string(forKey: "phoneKey") else { return true }
            return pinned == fp
        }
        link = l
        if !store.connected { store.linkState = tr("Connecting to %@…", label) }
        var usedQR = false
        let hello: (Data?, String?, @escaping (Data?) -> Void) -> Void = { [weak self] nonce, fp, answer in
            DispatchQueue.main.async {
                guard let self else { answer(nil); return }
                let pinned = UserDefaults.standard.string(forKey: "phoneKey")
                var o: [String: Any] = ["name": Pairing.name, "fileAck": true]   // FILE_STOP / FILE_RESULT understood
                // an own relay (defaults relayURL): the phone learns it here, at home
                if UserDefaults.standard.string(forKey: "relayURL") != nil { o["relay"] = Relay.base }
                // QR proof, bound to the certificate this Mac sees (a relay through another phone fails)
                if let nonce, let fp {
                    o["qr"] = Pairing.id
                    o["proof"] = Pairing.hex(Pairing.proof(nonce, "phonecast-hub", fp))
                    usedQR = true
                }
                if pinned != nil {
                    if !pin.isEmpty { o["pin"] = pin }          // known phone (TLS key pinned): PIN is safe to send
                    answer(try? JSONSerialization.data(withJSONObject: o))
                } else if usedQR && (pin.isEmpty || !self.qrRejected) {
                    // (without a PIN there's nothing else to try: keep offering the QR proof until the phone scans)
                    answer(try? JSONSerialization.data(withJSONObject: o))   // first contact: QR only, no PIN
                } else if !pin.isEmpty, let fp {
                    // the phone hasn't scanned this Mac: compare keys before the PIN goes out
                    self.confirmPairing(fp) { ok in
                        if ok { o["pin"] = pin; usedQR = false; o.removeValue(forKey: "proof"); o.removeValue(forKey: "qr") }
                        answer(ok ? try? JSONSerialization.data(withJSONObject: o) : nil)
                    }
                } else {
                    self.store.linkState = "Not paired yet: scan the QR code in Settings with Pockdoor on the phone"
                    answer(nil)
                }
            }
        }
        l.verifyOK = { [weak l] p in
            // with QR, the phone must prove it knows the key too (otherwise it's an impostor)
            guard usedQR else { return true }
            guard let l, let nonce = l.nonce, let fp = l.certFingerprint,
                  let o = (try? JSONSerialization.jsonObject(with: p)) as? [String: Any],
                  let proof = o["proof"] as? String else { return UserDefaults.standard.string(forKey: "phoneKey") != nil }
            let ok = proof == Pairing.hex(Pairing.proof(nonce, "phonecast-hub-phone", fp))
            if ok { DispatchQueue.main.async { UserDefaults.standard.set(fp, forKey: "phoneKey"); UserDefaults.standard.set(true, forKey: "qrPaired") } }
            return ok
        }
        l.onReady = { [weak self, weak l] in
            DispatchQueue.main.async {
                guard let self, let l, self.link === l else { return }
                NSLog("hub: connected via \(label)")
                self.viaRelay = Relay.isRemote(label)
                if case .hostPort(let h, _) = ep, label != "test phone", !self.viaRelay { UserDefaults.standard.set("\(h)", forKey: "lastHubHost") }
                if UserDefaults.standard.string(forKey: "phoneKey") == nil, let fp = l.certFingerprint {
                    UserDefaults.standard.set(fp, forKey: "phoneKey")   // pinned now that the PIN was right
                }
                self.store.connected = true; self.store.linkState = "Connected via \(label)"
                self.candidateIndex = 0; self.lastPong = CACurrentMediaTime()
                self.sendStatus()
                self.store.refreshAll()
                self.flushOutbox(l)
                AgentHub.shared.emit = { [weak l] o in
                    guard let l, let d = try? JSONSerialization.data(withJSONObject: o) else { return }
                    l.send(HT.agentEvent, d)
                }
                AgentHub.shared.emit?(["e": "hello", "installed": AgentShell.installed(), "enabled": AgentHub.shared.enabled, "tap": AgentUsage.tapInstalled()])
                AgentHub.shared.phoneConnected = true
                AgentPreview.shared.phoneHost = l.remoteHost
                if let t = ProcessInfo.processInfo.environment["PHONECAST_TEST_SEND"] { self.sendFiles([URL(fileURLWithPath: t)]) }
            }
        }
        l.onPacket = { [weak self, weak l] t, p in
            guard let self, let l else { return }
            self.packet(l, t, p)
        }
        // an address that never answers (e.g. a stale Bonjour entry after the phone app restarted) can
        // leave the connection "preparing" forever without an error: give up after 8 s, try the next one
        DispatchQueue.main.asyncAfter(deadline: .now() + 8) { [weak self, weak l] in
            guard let self, let l, self.link === l, !l.ready, !self.asking else { return }
            l.close("no answer")
        }
        l.onClose = { [weak self, weak l] why in
            DispatchQueue.main.async {
                guard let self, let l, self.link === l else { return }
                NSLog("hub: \(label) closed (\(why))")
                // a home way failed: ask the relay now whether the phone has left (instead of within 20 s)
                if !Relay.isRemote(label) { Relay.shared.check(force: true) }
                let wasConnected = self.store.connected
                self.link = nil
                AgentHub.shared.phoneConnected = false
                AgentHub.shared.emit = nil
                self.store.connected = false; self.store.phoneCasting = false
                self.store.nowPlaying = nil; self.store.ringing = false   // nothing to control while disconnected
                let keyChanged = why.contains("certificate") || why.contains("-98") || why.contains("handshake")
                if why == "pairing cancelled" {
                    // not paired (no QR scan, no PIN) or the key check was declined: keep the message, try now and then
                    if !self.store.linkState.hasPrefix("Not paired") { self.store.linkState = "Pairing cancelled — scan the QR code in Settings" }
                    self.scheduleRetry(6); return
                }
                if why == "the phone couldn't prove the QR pairing" {
                    self.store.linkState = "Something answered as your phone but couldn't prove the QR pairing — not connected"
                    self.scheduleRetry(10); return
                }
                self.store.linkState = why == "wrong PIN" ? "Wrong PIN (or too many tries: wait 5 minutes) — check Settings"
                    : keyChanged && UserDefaults.standard.string(forKey: "phoneKey") != nil
                        ? "The phone's key doesn't match the paired one. Reinstalled Pockdoor on the phone? Settings → Forget phone key"
                        : "Looking for the phone…"
                self.screen.stop()
                self.dropTransfers()
                Banners.shared.endCall()
                if why == "qr not known" {
                    // the phone hasn't scanned this Mac's QR code: next try uses the PIN (with key check)
                    self.qrRejected = true
                    // the phone may scan the code any moment: forget the refusal after 30 s
                    DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self] in self?.qrRejected = false }
                    if pin.isEmpty { self.store.linkState = "Not paired yet: scan the QR code in Settings with Pockdoor on the phone"; self.scheduleRetry(4) }
                    else { self.scheduleRetry(0.5) }
                    return
                }
                if why == "wrong PIN" { return }
                if why == "locked" {
                    self.store.linkState = "The phone is locked for a few minutes after wrong PINs — trying again…"
                    self.scheduleRetry(30); return
                }
                if self.restartCandidates { self.restartCandidates = false; self.candidateIndex = 0 }
                else if !wasConnected {
                    // the list can change between tries (the relay check reorders it, addresses come and go):
                    // go on after the way that just failed, not by position
                    if let i = self.candidates().firstIndex(where: { $0.1 == label }) { self.candidateIndex = i + 1 }
                }
                self.scheduleRetry(wasConnected ? 1 : (self.candidateIndex < self.candidates().count ? 0.3 : 4))
            }
        }
        l.start(hello: hello)
    }

    private var rejectedKeys = Set<String>()
    /// This session the phone said it doesn't know our QR id: use the PIN path.
    private var qrRejected = false
    /// Settings: the QR was just scanned / PIN changed — try QR again.
    func pairingChanged() { qrRejected = false; rejectedKeys.removeAll(); reconnect() }
    private var asking = false

    /// First pairing: the phone app shows its link key in Settings; only send the PIN if they match.
    private func confirmPairing(_ fp: String, _ answer: @escaping (Bool) -> Void) {
        if rejectedKeys.contains(fp) || asking { answer(false); return }
        if let pinned = UserDefaults.standard.string(forKey: "phoneKey") { answer(pinned == fp); return }
        asking = true
        let short = stride(from: 0, to: 32, by: 4).map { i -> String in
            let a = fp.index(fp.startIndex, offsetBy: i); return String(fp[a..<fp.index(a, offsetBy: 4)])
        }.joined(separator: " ")
        let a = NSAlert()
        a.messageText = tr("Pair with this phone?")
        a.informativeText = tr("Open Pockdoor on the phone → Settings. Its link key must be exactly:\n\n%@\n\nIf it's different, something else on this network is pretending to be your phone: don't pair.", short)
        a.addButton(withTitle: tr("Same key, pair")); a.addButton(withTitle: tr("Different / cancel"))
        NSApp.activate(ignoringOtherApps: true)
        let ok = a.runModal() == .alertFirstButtonReturn
        asking = false
        if ok { UserDefaults.standard.set(fp, forKey: "phoneKey") } else { rejectedKeys.insert(fp) }
        answer(ok)
    }

    private func scheduleRetry(_ after: Double = 4) {
        retryWork?.cancel()
        let w = DispatchWorkItem { [weak self] in self?.connect() }
        retryWork = w
        DispatchQueue.main.asyncAfter(deadline: .now() + after, execute: w)
    }

    /// The PIN or addresses changed.
    func reconnect() {
        link?.onClose = nil; link?.close("reconnecting"); link = nil
        dropTransfers()   // onClose (which would do it) is unhooked above
        store.connected = false; candidateIndex = 0; connect()
    }

    private func tick() {
        guard let l = link, connected else { return }
        // an incoming file that stalled (phone app killed mid-send, data lost): give it up, don't wait forever
        let now = Date()
        for (id, f) in incoming where f.isIdle(now: now) { failIncoming(id, .idle, l: l, stopSender: true) }
        if CACurrentMediaTime() - lastPong > (viaRelay ? 12 : 5) { l.close("the phone stopped answering"); return }
        // back on the same Wi-Fi as the phone: drop the relay for the direct way (at most every 5 min,
        // in case this Wi-Fi keeps devices apart and only the relay works)
        // Bonjour can keep a phone listed after it left, so first check it really answers here.
        if viaRelay, !Relay.forced, !Relay.shared.phoneAway, let ep = found.values.first, CACurrentMediaTime() - lastWifiTry > 60, !wifiProbing {
            lastWifiTry = CACurrentMediaTime()
            wifiProbing = true
            let tcp = NWProtocolTCP.Options(); tcp.connectionTimeout = 2
            let c = NWConnection(to: ep, using: NWParameters(tls: nil, tcp: tcp))
            var settled = false
            let done: (Bool) -> Void = { [weak self] ok in
                DispatchQueue.main.async {
                    guard let self, !settled else { return }
                    settled = true; self.wifiProbing = false; c.cancel()
                    guard ok, self.viaRelay, let l = self.link else { return }
                    NSLog("hub: the phone answers on this Wi-Fi now, leaving the relay")
                    self.candidateIndex = 0
                    l.close("switching to Wi-Fi")
                }
            }
            c.stateUpdateHandler = { st in
                switch st { case .ready: done(true); case .failed, .waiting: done(false); default: break }
            }
            c.start(queue: .main)
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { done(false) }
        }
        var t = CACurrentMediaTime().bitPattern.bigEndian
        l.send(HT.ping, Data(bytes: &t, count: 8))
    }

    // MARK: requests to the phone

    /// Ask the phone for data (see Features.kt). `done` runs on the main thread.
    func request(_ m: String, _ p: [String: Any] = [:], timeout: Double = 30, done: @escaping (Result<Any, HubError>) -> Void) {
        guard let l = link, connected else { done(.failure(HubError(message: "The phone isn't connected.", permission: false))); return }
        let id = nextReq; nextReq += 1
        pending[id] = done
        guard let d = try? JSONSerialization.data(withJSONObject: ["id": id, "m": m, "p": p]) else { return }
        l.send(HT.req, d)
        DispatchQueue.main.asyncAfter(deadline: .now() + timeout) { [weak self] in
            self?.pending.removeValue(forKey: id)?(.failure(HubError(message: "The phone didn't answer.", permission: false)))
        }
    }

    /// Ask for a file (photo, file browser item); `then` runs with the downloaded file, `failed` when it can't
    /// come (phone said no, transfer failed or stalled, link lost, cancelFetch). Returns the request id.
    /// `quiet`: no Transfers row and no error banner (background prefetch, e.g. for dragging a photo out).
    /// `into`: folder for the temp copy (the photo cache), instead of the system temp folder.
    @discardableResult
    func fetchFile(_ m: String, _ p: [String: Any], keep: Bool, quiet: Bool = false, into: URL? = nil,
                   failed: (() -> Void)? = nil, then: @escaping (URL) -> Void) -> Int {
        let req = nextReq; nextReq += 1
        wanted[req] = Fetch(then: then, failed: failed)
        if !keep { tempReqs.insert(req) }
        if quiet { quietReqs.insert(req) }
        if let into { fetchDirs[req] = into }
        var q = p; q["req"] = req
        request(m, q) { [weak self] r in
            guard case .failure(let e) = r, let self, self.wanted[req] != nil else { return }
            if !quiet { Banners.shared.info("Couldn't get it from the phone", e.message) }
            self.failFetch(req)
        }
        return req
    }
    private var tempReqs = Set<Int>()
    private var quietReqs = Set<Int>()
    private var fetchDirs: [Int: URL] = [:]
    /// Fetches given up before their FILE_BEGIN arrived: stopped as soon as it does.
    private var cancelledReqs = Set<Int>()

    /// Don't want a requested file any more (a photo tile scrolled away): stop the phone sending it and drop
    /// the partial file. `failed` runs for it.
    func cancelFetch(_ req: Int) {
        if let id = incomingReq.first(where: { $0.value.0 == req })?.key {
            failIncoming(id, .cancelled, l: link, stopSender: true)
        } else if wanted[req] != nil {
            cancelledReqs.insert(req)
            failFetch(req)
        }
    }

    /// The requested file is arriving right now (FILE_BEGIN seen, not stalled).
    func fetchInFlight(_ req: Int) -> Bool {
        guard let id = incomingReq.first(where: { $0.value.0 == req })?.key, let f = incoming[id] else { return false }
        return !f.isIdle()
    }

    private func failFetch(_ req: Int) {
        guard req != 0 else { return }
        tempReqs.remove(req); quietReqs.remove(req); fetchDirs[req] = nil
        wanted.removeValue(forKey: req)?.failed?()
    }

    // MARK: packets (on the link queue)

    private func packet(_ l: HubLink, _ t: UInt8, _ p: Data) {
        // nothing from a link that hasn't been accepted with the PIN may click, type or write files
        guard l.ready || t == HT.helloOK || t == HT.ping else { return }
        switch t {
        case HT.ping: l.send(HT.pong, p)
        case HT.input: screen.input(p)       // straight from the network queue: lowest delay
        case HT.macAction: let a = String(decoding: p, as: UTF8.self); DispatchQueue.main.async { MacActions.run(a) }
        case HT.screenKey: screen.forceKeyframe()
        case HT.cameraFrame, HT.cameraStop: l.camera?.packet(t, p)
        case HT.viewFrame, HT.viewConfig, HT.viewFormat, HT.viewStop: HeadsetWindow.shared.packet(t, p)   // decoded right on the network queue
        case HT.agentReq:
            guard let o = (try? JSONSerialization.jsonObject(with: p)) as? [String: Any] else { return }
            AgentHub.shared.handle(o) { [weak l] r in
                guard let l, let d = try? JSONSerialization.data(withJSONObject: r) else { return }
                l.send(HT.agentResp, d)
            }
        case HT.fileData:
            guard let id = FileWire.id(p) else { return }
            let body = p.dropFirst(4)
            DispatchQueue.main.async {
                // a late chunk from a link that's gone must not land in a new link's file with the same id
                guard self.link === l, let f = self.incoming[Int(id)] else { return }
                if !f.write(body) { self.failIncoming(Int(id), f.failure ?? .cancelled, l: l, stopSender: true) }
            }
        // answers to files the Mac sends; SendAcks is thread-safe and the send queue waits on it
        case HT.fileStop:
            if let id = FileWire.id(p) { acks.stop(id) }
        case HT.fileResult:
            if let r = FileWire.parseResult(p) {
                NSLog("hub: file result id=\(r.id) ok=\(r.ok) bytes=\(r.got)")
                acks.deliver(r)
            }
        default:
            DispatchQueue.main.async { self.mainPacket(l, t, p) }
        }
    }

    private func fileId(_ p: Data) -> Int? { FileWire.id(p).map { Int($0) } }

    private func mainPacket(_ l: HubLink, _ t: UInt8, _ p: Data) {
        guard link === l else { return }
        switch t {
        case HT.pong:
            lastPong = CACurrentMediaTime()
            if p.count == 8 {
                let sent = Double(bitPattern: p.withUnsafeBytes { $0.loadUnaligned(as: UInt64.self).bigEndian })
                let ms = (CACurrentMediaTime() - sent) * 1000
                store.rttMs = store.rttMs < 0 ? ms : store.rttMs * 0.7 + ms * 0.3
            }
        case HT.helloOK:
            if let o = json(p) {
                if let n = o["name"] as? String { store.phoneName = n }
                if let k = o["mirrorKey"] as? String { UserDefaults.standard.set(k, forKey: "mirrorKey") }
            }
        case HT.status:
            if let o = json(p) { store.applyStatus(o) }
        case HT.notif: if let o = json(p) { store.addNotification(o) }
        case HT.notifGone: store.removeNotification(String(decoding: p, as: UTF8.self))
        case HT.clip: receiveClip(String(decoding: p, as: UTF8.self))
        case HT.castReady: store.phoneCasting = true; onCastReady?()
        case HT.castStopped: store.phoneCasting = false
        case HT.resp:
            guard let o = json(p), let id = o["id"] as? Int, let done = pending.removeValue(forKey: id) else { return }
            if o["ok"] as? Bool == true { done(.success(o["data"] ?? NSNull())) }
            else { done(.failure(HubError(message: o["message"] as? String ?? "Failed", permission: o["error"] as? String == "permission"))) }
        case HT.event:
            guard let o = json(p) else { return }
            switch o["e"] as? String {
            case "code":
                guard UserDefaults.standard.object(forKey: "loginCodes") as? Bool ?? true,
                      let code = o["code"] as? String, NativeNotify.validCode(code),
                      let from = o["from"] as? String, from.count <= 40,
                      from.rangeOfCharacter(from: .controlCharacters) == nil,
                      store.allowsNotification(store.phoneStatus["smsPackage"] as? String ?? "sms") else { return }
                // Package visibility can hide the default SMS app on Android.
                guard store.phoneStatus["smsPackage"] != nil || !store.mutedApps.contains(where: {
                    $0.contains("messaging") || $0.hasSuffix(".mms") || $0.hasSuffix(".messages")
                }) else { return }
                NativeNotify.shared.loginCode(code, from: from)
            case "call": store.callEvent(o)
            case "media":
                if let t = o["title"] as? String, !t.isEmpty {
                    let art = (o["art"] as? String).flatMap { Data(base64Encoded: $0) }.flatMap(NSImage.init(data:))
                    store.nowPlaying = Store.NowPlaying(title: t, artist: o["artist"] as? String ?? "", app: o["app"] as? String ?? "",
                                                        playing: o["playing"] as? Bool ?? false, art: art ?? (store.nowPlaying?.title == t ? store.nowPlaying?.art : nil))
                } else { store.nowPlaying = nil }
            case "ring": store.ringing = o["on"] as? Bool ?? false
            case "open":
                // a link shared on the phone: open it in the Mac's browser (web links only)
                if let s = o["url"] as? String, let u = URL(string: s), ["http", "https"].contains(u.scheme?.lowercased() ?? "") {
                    NSWorkspace.shared.open(u)
                    Banners.shared.info(tr("Opened a link from %@", store.phoneName), u.host ?? s)
                }
            default: break
            }
        case HT.fileBegin:
            if let o = json(p), let id = o["id"] as? Int {
                let name = o["name"] as? String ?? "file"
                let size = (o["size"] as? NSNumber)?.int64Value ?? -1
                let req = o["req"] as? Int ?? 0
                // unrequested files say what they are for: "screenshot" (new on the phone), "clipimg" (a copied picture)
                let kind = o["kind"] as? String
                if req != 0, cancelledReqs.remove(req) != nil {
                    // given up before it started: tell the phone to stop (an older phone sends it anyway; it's dropped)
                    if l.fileAck {
                        l.send(HT.fileStop, FileWire.idData(UInt32(truncatingIfNeeded: id)))
                        l.send(HT.fileResult, FileWire.result(id: id, ok: false, got: 0, error: IncomingFile.Failure.cancelled.text))
                    }
                    return
                }
                if incoming[id] != nil { failIncoming(id, .cancelled, l: nil, stopSender: false) }   // id reused: old one is dead
                let tid = quietReqs.remove(req) != nil ? 0 : store.beginTransfer(name: name, outgoing: false, size: size)
                let isTemp = tempReqs.contains(req) || kind == "clipimg"
                // saved files: ~/Downloads, or the active phone's own sub-folder (PhoneProfiles.swift)
                let f = IncomingFile(name: name, size: size, temp: isTemp,
                                     base: fetchDirs.removeValue(forKey: req) ?? (isTemp ? nil : PhoneProfiles.downloadsDir)) { [weak self] f in
                    self?.store.progress(tid, f)
                }
                incoming[id] = f
                incomingReq[id] = (req, tid)
                if let kind { incomingKind[id] = kind }
                if let why = f.failure { failIncoming(id, why, l: l, stopSender: true) }   // couldn't even create the file
            }
        case HT.fileEnd:
            guard let id = fileId(p) else { return }
            guard let f = incoming[id] else { return }
            let url: URL
            switch f.finish() {
            case .failure(let why): failIncoming(id, why, l: l, stopSender: false); return
            case .success(let u): url = u
            }
            incoming[id] = nil
            let (req, tid) = incomingReq.removeValue(forKey: id) ?? (0, 0)
            let kind = incomingKind.removeValue(forKey: id)
            if l.fileAck { l.send(HT.fileResult, FileWire.result(id: id, ok: true, got: f.got)) }
            NSLog("hub: received file \(url.path)")
            store.finishTransfer(tid, url: url)
            tempReqs.remove(req); fetchDirs[req] = nil
            if kind == nil, req != 0, let then = wanted.removeValue(forKey: req)?.then { then(url) }
            else if kind == "clipimg", let img = NSImage(contentsOf: url) {
                let pb = NSPasteboard.general
                pb.clearContents(); pb.writeObjects([img])
                clipFromPhone = pb.changeCount; clipCount = pb.changeCount
                Banners.shared.info(tr("Picture copied from %@", store.phoneName), "Paste it anywhere (⌘V)")
                try? FileManager.default.removeItem(at: url)
            }
            else if kind == "screenshot", let img = NSImage(contentsOf: url) {
                // a new screenshot on the phone: also on the Mac's clipboard, ready to paste
                let pb = NSPasteboard.general
                pb.clearContents(); pb.writeObjects([img, url as NSURL])
                clipFromPhone = pb.changeCount; clipCount = pb.changeCount
                Banners.shared.file(url, from: store.phoneName + " · screenshot, copied")
            }
            else { Banners.shared.file(url, from: store.phoneName) }
        case HT.fileCancel:
            guard let id = fileId(p), incoming[id] != nil else { return }
            failIncoming(id, .cancelled, l: nil, stopSender: false)   // the sender gave up: it needs no answer
        case HT.screenStart:
            let b = [UInt8](p)
            let long = b.count >= 2 ? Int(b[0]) << 8 | Int(b[1]) : 1920
            let mbps = b.count >= 3 ? Int(b[2]) : 16
            // byte 4 bit 0: the viewer (a headset) draws the pointer itself, from SCREEN_CURSOR
            screen.start(longSide: long, mbps: mbps, ownCursor: b.count >= 4 && b[3] & 1 != 0)
            store.phoneControlsMac = true
        case HT.screenStop: screen.stop(); store.phoneControlsMac = false
        default: break
        }
    }

    private func json(_ d: Data) -> [String: Any]? { (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] }

    func notifAction(_ key: String, _ action: String, _ text: String = "") {
        guard let d = try? JSONSerialization.data(withJSONObject: ["key": key, "action": action, "text": text]) else { return }
        link?.send(HT.notifAction, d)
    }

    // MARK: clipboard

    private func receiveClip(_ text: String) {
        let pb = NSPasteboard.general
        pb.clearContents(); pb.setString(text, forType: .string)
        clipFromPhone = pb.changeCount; clipCount = pb.changeCount
        NSLog("hub: clipboard from phone (\(text.utf8.count) bytes)")
        Banners.shared.clipboard(text, from: store.phoneName)
    }

    private func watchClipboard() {
        let pb = NSPasteboard.general
        guard pb.changeCount != clipCount else { return }
        clipCount = pb.changeCount
        guard store.autoClipboard, connected, pb.changeCount != clipFromPhone else { return }
        // skip what password managers mark as secret
        if pb.types?.contains(Self.concealed) == true { return }
        if let s = pb.string(forType: .string), !s.isEmpty, s.utf8.count < 1_000_000 { link?.send(HT.clip, Data(s.utf8)) }
        else if pb.types?.contains(.fileURL) != true, let raw = pb.data(forType: .png) ?? pb.data(forType: .tiff) {
            // converting a big copied picture to PNG takes a moment: not on the main thread (the mirror would stutter)
            DispatchQueue.global(qos: .utility).async { [weak self] in
                guard let png = Self.pngData(raw) else { return }
                DispatchQueue.main.async { self?.sendClipImage(png) }
            }
        }
    }

    static func pngData(_ raw: Data) -> Data? {
        if raw.starts(with: [0x89, 0x50, 0x4E, 0x47]) { return raw }      // already PNG
        return NSBitmapImageRep(data: raw)?.representation(using: .png, properties: [:])
    }

    /// A copied picture as PNG (copied files are not pictures: Finder copies put file URLs, not image data).
    static func clipboardPNG(_ pb: NSPasteboard) -> Data? {
        if pb.types?.contains(.fileURL) == true { return nil }
        return (pb.data(forType: .png) ?? pb.data(forType: .tiff)).flatMap(pngData)
    }

    private func sendClipImage(_ png: Data) {
        guard png.count < 30_000_000 else { return }
        let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd 'at' HH.mm.ss"
        let u = FileManager.default.temporaryDirectory.appendingPathComponent("Clipboard \(f.string(from: Date())).png")
        DispatchQueue.global(qos: .utility).async { [weak self] in
            guard (try? png.write(to: u)) != nil else { return }
            DispatchQueue.main.async {
                self?.sendFiles([u], clip: true) { DispatchQueue.global().asyncAfter(deadline: .now() + 10) { try? FileManager.default.removeItem(at: u) } }
            }
        }
    }

    private static let concealed = NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")

    static func copyCode(_ code: String) {
        let item = NSPasteboardItem()
        guard item.setData(Data(), forType: concealed), item.setString(code, forType: .string) else { return }
        let pb = NSPasteboard.general
        pb.prepareForNewContents(with: [.currentHostOnly])
        pb.writeObjects([item])
    }

    @objc func sendClipboard(_ s: Any?) {
        guard NSPasteboard.general.types?.contains(Self.concealed) != true else { return }
        guard connected else { Banners.shared.info("Phone not connected", ""); return }
        if NSPasteboard.general.string(forType: .string)?.isEmpty != false, let png = Self.clipboardPNG(NSPasteboard.general) {
            sendClipImage(png); Banners.shared.info("Sent a picture to \(store.phoneName)'s clipboard", ""); return
        }
        guard let str = NSPasteboard.general.string(forType: .string), !str.isEmpty else { return }
        link?.send(HT.clip, Data(str.utf8))
        Banners.shared.info("Sent to \(store.phoneName)'s clipboard", String(str.prefix(120)))
    }

    // MARK: files

    private var incoming: [Int: IncomingFile] = [:]
    private var incomingReq: [Int: (Int, Int)] = [:]
    private var incomingKind: [Int: String] = [:]
    private var nextFileId: UInt32 = 1
    private let sendQueue = DispatchQueue(label: "phonecast.hub.files")
    /// FILE_STOP / FILE_RESULT for files the Mac sends.
    private let acks = SendAcks()

    /// An incoming file failed on this side (or the sender cancelled): partial file gone, Transfers row failed,
    /// whoever asked for it told. With a phone that understands it: FILE_STOP (if it may still be sending) and
    /// FILE_RESULT ok=false. `l` nil = say nothing to the phone.
    private func failIncoming(_ id: Int, _ why: IncomingFile.Failure, l: HubLink?, stopSender: Bool) {
        let f = incoming.removeValue(forKey: id)
        f?.abort(why)
        let (req, tid) = incomingReq.removeValue(forKey: id) ?? (0, 0)
        incomingKind[id] = nil
        store.failTransfer(tid)
        if let l, l.fileAck {
            if stopSender { l.send(HT.fileStop, FileWire.idData(UInt32(truncatingIfNeeded: id))) }
            l.send(HT.fileResult, FileWire.result(id: id, ok: false, got: f?.got ?? 0, error: why.text))
        }
        NSLog("hub: incoming file \(id) failed: \(why.text)")
        if tid != 0, why != .cancelled, let f {
            Banners.shared.info(tr("Couldn't receive %@", f.url.lastPathComponent), why.text)
        }
        failFetch(req)
    }

    /// The link is gone (or replaced): every transfer on it fails, nobody waits for an answer that can't come.
    private func dropTransfers() {
        for id in Array(incoming.keys) { failIncoming(id, .cancelled, l: nil, stopSender: false) }
        for req in Array(wanted.keys) { failFetch(req) }   // asked for, FILE_BEGIN never came
        cancelledReqs.removeAll()
        acks.stopAll()
        let p = pending; pending.removeAll()
        p.values.forEach { $0(.failure(HubError(message: "The phone disconnected.", permission: false))) }
    }

    @objc func chooseFiles(_ s: Any?) { choose(dir: nil) }

    /// Pick files or folders and send them (to the phone's Downloads/PhoneCast, or to `dir` on the phone).
    func choose(dir: String?, done: (() -> Void)? = nil) {
        let p = NSOpenPanel()
        p.allowsMultipleSelection = true; p.canChooseDirectories = true
        p.message = "Send to \(store.phoneName) — folders are sent as .zip"
        NSApp.activate(ignoringOtherApps: true)
        if p.runModal() == .OK { sendFiles(p.urls, dir: dir, done: done) }
    }

    /// Files waiting for the pinned phone to reconnect (memory only; see Outbox.swift).
    let outbox = Outbox()

    /// `offlineQueue: false` for screenshots and anything else that must not wait; clips and `dir` sends never queue.
    func sendFiles(_ urls: [URL], dir: String? = nil, clip: Bool = false, offlineQueue: Bool = true, done: (() -> Void)? = nil) {
        guard let l = link, connected else {
            if offlineQueue, dir == nil, !clip, let fp = UserDefaults.standard.string(forKey: "phoneKey") {
                DispatchQueue.main.async { self.offerQueue(urls, for: fp); done?() }
                return
            }
            Banners.shared.info("Phone not connected", "Open Pockdoor on the phone; it connects by itself."); return
        }
        sendQueue.async {
            for original in urls { self.sendOne(original, over: l, dir: dir, clip: clip) }
            DispatchQueue.main.async { done?() }
        }
    }

    /// Phone offline: ask, then keep regular files for exactly this pinned phone until it reconnects.
    private func offerQueue(_ urls: [URL], for fp: String) {
        let files = urls.filter { Outbox.snapshot($0) != nil }
        guard !files.isEmpty else {
            Banners.shared.info("Phone not connected", "Only regular files can wait for the phone; folders can't."); return
        }
        let a = NSAlert()
        a.messageText = tr("Phone not connected")
        a.informativeText = tr("Send %d file(s) when the phone reconnects? They stay on this Mac until then and are skipped if they change. Quitting Pockdoor forgets the queue.", files.count)
        a.addButton(withTitle: tr("Send when connected")); a.addButton(withTitle: tr("Cancel"))
        NSApp.activate(ignoringOtherApps: true)
        guard a.runModal() == .alertFirstButtonReturn else { return }
        let n = outbox.add(files, for: fp)
        Banners.shared.info("Queued", "\(outbox.count) file(s) will go out when \(store.phoneName) reconnects" + (n < files.count ? " (some skipped: limit \(Outbox.maxFiles) files / 2 GB)." : "."))
    }

    /// Authenticated + pinned phone is back: hand its queued files to the normal transfer path.
    private func flushOutbox(_ l: HubLink) {
        guard let fp = l.certFingerprint, fp == UserDefaults.standard.string(forKey: "phoneKey"), outbox.owner == fp else { return }
        let urls = outbox.take(for: fp)
        if !urls.isEmpty { sendFiles(urls, offlineQueue: false) }
    }

    @objc func cancelQueuedFiles(_ s: Any?) { outbox.cancel() }

    /// One file (a folder goes as one zip) on the send queue. Success only when every byte went out, and,
    /// with a phone that answers (fileAck), when the phone confirmed it has them all.
    private func sendOne(_ original: URL, over l: HubLink, dir: String?, clip: Bool) {
        var u = original
        var zipDir: URL?
        defer { if let zipDir { try? FileManager.default.removeItem(at: zipDir) } }   // never left behind, sent or not
        if original.hasDirectoryPath {
            // folders go as one zip (like Finder's "Compress"), in a folder of their own: two folders with the same
            // name sent at once must not share (or delete) each other's zip
            zipDir = try? TransferTemp.zipFolder()
            guard let zd = zipDir, let z = TransferTemp.zip(original, into: zd) else {
                failSendEarly(original.lastPathComponent + ".zip", "Couldn't zip the folder."); return
            }
            u = z
        }
        let size = Int64((try? u.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? -1)
        guard let fh = try? FileHandle(forReadingFrom: u) else { failSendEarly(u.lastPathComponent, "Couldn't open the file."); return }
        defer { try? fh.close() }
        let (id, tid) = DispatchQueue.main.sync { () -> (UInt32, Int) in
            self.nextFileId += 1
            return (self.nextFileId, self.store.beginTransfer(name: u.lastPathComponent, outgoing: true, size: size))
        }
        acks.register(id)
        defer { acks.remove(id) }
        let idData = FileWire.idData(id)
        var begin: [String: Any] = ["id": Int(id), "name": u.lastPathComponent, "size": size]
        if let dir { begin["dir"] = dir }
        if clip { begin["clip"] = true }
        l.send(HT.fileBegin, try! JSONSerialization.data(withJSONObject: begin))
        // at most 4 chunks (1 MB) queued. Start at 0 and signal 4 times: libdispatch traps when a
        // semaphore is freed below its starting value, which happens while sends are still in flight.
        let window = DispatchSemaphore(value: 0)
        for _ in 0..<4 { window.signal() }
        var sent: Int64 = 0, lastPct = -1
        let outcome = FileStreamer.stream(size: size, read: { try fh.read(upToCount: $0) }) { chunk in
            window.wait()
            // the link changed or the phone said FILE_STOP: give the slot back and stop
            if self.link !== l || self.acks.isStopped(id) { window.signal(); return false }
            l.send(HT.fileData, idData + chunk) { window.signal() }
            sent += Int64(chunk.count)
            let pct = size > 0 ? Int(sent * 100 / size) : -1
            if pct != lastPct { lastPct = pct
                let f = size > 0 ? Double(sent) / Double(size) : 0
                DispatchQueue.main.async { self.store.progress(tid, f) } }
            return true
        }
        var ok = outcome.ok
        var why: String?
        switch outcome {
        case .complete:
            l.send(HT.fileEnd, idData)
            if l.fileAck {
                // "sent" only once the phone says it has the whole file (a full disk there is a failure here too)
                switch acks.wait(id, timeout: 60) {
                case .result(let r):
                    ok = r.ok && (r.got < 0 || r.got == sent)
                    if !ok { why = r.error ?? tr("The phone got %lld of %lld bytes.", r.got, sent) }
                case .stopped:   // FILE_STOP (its FILE_RESULT with the reason may be right behind) or the link is gone
                    ok = false
                    if self.link === l { why = acks.resultAfterStop(id, grace: 2)?.error ?? tr("Stopped by the phone.") }
                case .timedOut: ok = false; why = tr("The phone didn't confirm it got the file.")
                }
            }
        case .readError(let e, _): why = tr("Couldn't read the file: %@", e)
        case .sizeMismatch: why = tr("The file changed while it was being sent.")
        case .stopped:
            if self.link === l {
                why = (l.fileAck ? acks.resultAfterStop(id, grace: 2)?.error : nil) ?? tr("Stopped by the phone.")
            }
        }
        if !outcome.ok { l.send(HT.fileCancel, idData) }   // nothing more is coming: the phone drops the partial file
        NSLog("hub: sent \(u.lastPathComponent): \(outcome)\(ok ? "" : " -> failed")")
        DispatchQueue.main.async {
            if ok { self.store.finishTransfer(tid, url: original) } else {
                self.store.failTransfer(tid)
                if let why { Banners.shared.info(tr("Couldn't send %@", u.lastPathComponent), why) }
            }
        }
    }

    /// Failed before a byte went out (zip or open failed): still a failed row, not silence.
    private func failSendEarly(_ name: String, _ why: String) {
        DispatchQueue.main.async {
            let tid = self.store.beginTransfer(name: name, outgoing: true, size: -1)
            self.store.failTransfer(tid)
            Banners.shared.info(tr("Couldn't send %@", name), tr(why))
        }
    }

    // MARK: status to the phone

    /// Sends the Mac status now instead of at the next 2 s tick.
    func pushStatus() { sendStatus() }

    private func sendStatus() {
        var o = stats.sample()
        store.macStats = o
        guard let l = link, connected else { return }
        o["name"] = Host.current().localizedName ?? "Mac"
        if store.rttMs >= 0 { o["rtt"] = Int(store.rttMs.rounded()) }
        o["devices"] = store.devices.map { r -> [String: Any] in
            var d: [String: Any] = ["name": r.name]
            if let ms = r.ms { d["ms"] = Int(ms.rounded()) }
            return d
        }
        if !PcDashboard.shared.base.isEmpty { o["dashboard"] = PcDashboard.shared.base }
        let sc = Continuity.shortcuts
        if !sc.isEmpty { o["shortcuts"] = sc }   // the phone's PC tab uses it too
        o["lidAwake"] = LidAwake.shared.statusForPhone
        o["lan"] = Desk.lanAddresses()   // shared keyboard & mouse: the PC dials these (the phone passes them on)
        if let t = store.transfers.first(where: { $0.state == .running }) { o["transfer"] = "\(t.outgoing ? "Sending" : "Receiving") \(t.name) \(Int(t.progress * 100)) %" }
        if let d = try? JSONSerialization.data(withJSONObject: o) { l.send(HT.status, d) }
    }

    // MARK: menu bar

    func refreshStatusItem() {
        guard let b = statusItem?.button else { return }
        if connected, let bat = store.phoneStatus["battery"] as? Int {
            b.title = " \(bat)%" + ((store.phoneStatus["charging"] as? Bool ?? false) ? "⚡" : "")
            b.appearsDisabled = false
        } else {
            b.title = ""
            b.appearsDisabled = true
        }
        // ☕︎ = the Mac won't sleep, not even with the lid closed
        if LidAwake.shared.on { b.title = " ☕︎" + b.title; b.appearsDisabled = false }
        b.toolTip = (connected ? "\(store.phoneName) connected" : "Phone not connected") + (LidAwake.shared.on ? " · " + LidAwake.shared.summary : "")
        // Dock + menu bar icon: the phone's screen is lit while it's connected, dark when not
        if dockShowsConnected != connected {
            dockShowsConnected = connected
            if let img = Bundle.main.image(forResource: connected ? "DockOn" : "DockOff") { NSApp.applicationIconImage = img }
            b.image = Self.menuGlyph(lit: connected)
        }
    }
    private var dockShowsConnected: Bool?

    static func menuGlyph(lit: Bool) -> NSImage? {
        let img = Bundle.main.image(forResource: lit ? "MenuGlyphOn" : "MenuGlyphOff")
        img?.isTemplate = true                       // follows the menu bar's light/dark colour
        return img ?? NSImage(systemSymbolName: "smartphone", accessibilityDescription: "Pockdoor")
    }

    func menuNeedsUpdate(_ m: NSMenu) {
        m.removeAllItems()
        func info(_ s: String) { let i = NSMenuItem(title: tr(s), action: nil, keyEquivalent: ""); i.isEnabled = false; m.addItem(i) }
        func act(_ s: String, _ sel: Selector, _ target: AnyObject? = nil) -> NSMenuItem {
            let i = NSMenuItem(title: tr(s), action: sel, keyEquivalent: ""); i.target = target ?? self; m.addItem(i); return i
        }
        if connected {
            info("\(store.phoneName)  ●  \(store.rttMs >= 0 ? "\(Int(store.rttMs.rounded())) ms" : "")  ·  \(store.phoneSummary)")
        } else {
            info(store.linkState)
        }
        if let t = store.transfers.first(where: { $0.state == .running }) { info("\(t.outgoing ? "Sending" : "Receiving") \(t.name) \(Int(t.progress * 100)) %") }
        if outbox.count > 0 {
            info("Waiting for phone: \(outbox.count) file(s)")
            _ = act("Cancel queued files", #selector(cancelQueuedFiles(_:)))
        }
        m.addItem(.separator())
        _ = act("Open Pockdoor", #selector(openMain(_:)))
        if connected, let np = store.nowPlaying {
            m.addItem(.separator())
            info("♫ \(np.title)" + (np.artist.isEmpty ? "" : " — \(np.artist)"))
            act("Previous", #selector(mediaCmd(_:))).representedObject = "prev"
            act(np.playing ? "Pause" : "Play", #selector(mediaCmd(_:))).representedObject = "toggle"
            act("Next", #selector(mediaCmd(_:))).representedObject = "next"
            m.addItem(.separator())
        }
        _ = act(store.phoneCasting ? "Show phone screen" : "Mirror phone", #selector(castPhone(_:)))
        if connected { _ = act(HeadsetWindow.shared.isShown ? "Close headset view" : "Show headset view (Meta Quest)", #selector(showHeadset(_:))) }
        if let w = store.phoneWeb {
            let i = NSMenuItem(title: tr("Open on Mac: %@", w.short.count > 50 ? String(w.short.prefix(50)) + "…" : w.short),
                               action: #selector(openPhoneWeb(_:)), keyEquivalent: "")
            i.target = self; i.toolTip = w.url.absoluteString; m.addItem(i)
        }
        _ = act("Send files to phone…", #selector(chooseFiles(_:)))
        _ = act("Send clipboard to phone", #selector(sendClipboard(_:)))
        act("Mute notifications", #selector(toggleMute(_:))).state = store.muteAll ? .on : .off
        if connected { act("Do Not Disturb on phone", #selector(togglePhoneDnd(_:))).state = store.phoneDnd ? .on : .off }
        _ = act(store.ringing ? "Stop ringing phone" : "Ring phone (find it)", #selector(ringPhone(_:)))
        _ = act("Show phone on a map", #selector(locatePhone(_:)))
        _ = act("Open this browser tab on phone", #selector(tabToPhone(_:)))
        _ = act("Open phone in Finder", #selector(phoneInFinder(_:)))
        let adv = NSMenu()
        for (t, sel, job) in [("Phone camera (back)", #selector(advCamBack(_:)), "camera"), ("Phone camera (front)", #selector(advCamFront(_:)), ""),
                              ("Phone microphone on the Mac", #selector(advMic(_:)), "mic"), ("Phone screen off while mirrored", #selector(advScreenOff(_:)), "screenoff")] {
            let i = NSMenuItem(title: tr(t), action: sel, keyEquivalent: ""); i.target = self
            if !job.isEmpty, Advanced.running(job) { i.state = .on }
            adv.addItem(i)
        }
        let advItem = NSMenuItem(title: tr("Advanced (USB debugging)"), action: nil, keyEquivalent: ""); advItem.submenu = adv; m.addItem(advItem)
        let lid = NSMenu(), la = LidAwake.shared
        let lidInfo = NSMenuItem(title: la.summary, action: nil, keyEquivalent: ""); lidInfo.isEnabled = false; lid.addItem(lidInfo)
        lid.addItem(.separator())
        for (t, mins) in [("For 1 hour", 60), ("For 2 hours", 120), ("For 8 hours", 480), ("Until I turn it off", 0)] {
            let i = NSMenuItem(title: tr(t), action: #selector(lidAwakeOn(_:)), keyEquivalent: ""); i.target = self; i.representedObject = mins; lid.addItem(i)
        }
        let off = NSMenuItem(title: tr("Off"), action: la.on ? #selector(lidAwakeOff(_:)) : nil, keyEquivalent: ""); off.target = self
        off.state = la.on ? .off : .on; lid.addItem(off)
        let lidItem = NSMenuItem(title: tr("Stay awake with lid closed"), action: nil, keyEquivalent: "")
        lidItem.state = la.on ? .on : .off; lidItem.submenu = lid; m.addItem(lidItem)
        let wifi = act("Smooth Wi-Fi for games", #selector(toggleSmoothWifi(_:)))
        wifi.state = AwdlGuard.shared.active ? .on : .off; wifi.toolTip = AwdlGuard.shared.summary
        m.addItem(.separator())
        for r in store.devices { info(r.name + "   " + (r.ms.map { "● \(Int($0.rounded())) ms" } ?? "○ offline")) }
        m.addItem(.separator())
        _ = act("Quit Pockdoor", #selector(NSApplication.terminate(_:)), NSApp)
    }

    @objc func openMain(_ s: Any?) { onOpenMain?() }
    @objc func openPhoneWeb(_ s: Any?) { openPhoneWebNow() }

    /// "Open on Mac": ask the phone for the full address first (Samsung Internet shows only the domain, the phone
    /// reads the whole one from the address bar), else open what the status had.
    func openPhoneWebNow() {
        guard let w = store.phoneWeb else { return }
        guard w.front else { NSWorkspace.shared.open(w.url); return }
        request("web.url", timeout: 4) { r in
            if case .success(let v) = r, let s = v as? String, let u = URL(string: s), u.scheme == "https" || u.scheme == "http" {
                NSWorkspace.shared.open(u)
            } else {
                NSWorkspace.shared.open(w.url)
            }
        }
    }
    @objc func lidAwakeOn(_ s: Any?) { LidAwake.shared.enable(minutes: (s as? NSMenuItem)?.representedObject as? Int ?? 0) }
    @objc func lidAwakeOff(_ s: Any?) { LidAwake.shared.disable() }
    @objc func toggleSmoothWifi(_ s: Any?) { let g = AwdlGuard.shared; g.active ? g.turnOff() : g.turnOn() }
    @objc func toggleMute(_ s: Any?) { store.muteAll.toggle() }

    // MARK: v0.3: media control + find my phone

    @objc func mediaCmd(_ s: Any?) {
        let a = ((s as? NSMenuItem)?.representedObject as? String) ?? (s as? String) ?? "toggle"
        mediaCommand(a)
    }
    func mediaCommand(_ a: String) {
        guard connected else { return }
        request("media.cmd", ["a": a]) { _ in }
        if a == "toggle", var np = store.nowPlaying { np.playing.toggle(); store.nowPlaying = np }   // feels instant; the phone confirms
    }
    @objc func ringPhone(_ s: Any?) { ring(!store.ringing) }
    @objc func locatePhone(_ s: Any?) { Continuity.locatePhone() }
    @objc func tabToPhone(_ s: Any?) { Continuity.sendTabToPhone() }
    @objc func phoneInFinder(_ s: Any?) { Continuity.openInFinder() }
    @objc func advCamBack(_ s: Any?) { Advanced.running("camera") ? Advanced.stop("camera") : Advanced.camera(facing: "back") }
    @objc func advCamFront(_ s: Any?) { Advanced.camera(facing: "front") }
    @objc func advMic(_ s: Any?) { Advanced.microphone(!Advanced.running("mic")) }
    @objc func advScreenOff(_ s: Any?) { Advanced.screenOff(!Advanced.running("screenoff")) }
    @objc func togglePhoneDnd(_ s: Any?) {
        let on = !store.phoneDnd
        store.phoneStatus["dnd"] = on            // feels instant; the phone's status confirms
        request("dnd.set", ["on": on]) { r in
            if case .failure(let e) = r { Banners.shared.info("Couldn't change Do Not Disturb", e.permission ? "Turn on notification access in the Pockdoor app on the phone." : e.message) }
        }
    }
    func ring(_ on: Bool) {
        guard connected else { Banners.shared.info("Phone not connected", "It can only ring while Pockdoor is connected."); return }
        request("phone.ring", ["on": on]) { [weak self] r in
            if case .failure(let e) = r { Banners.shared.info("Couldn't ring the phone", e.message) }
            else { self?.store.ringing = on }
        }
    }
    @objc func castPhone(_ s: Any?) { mirror() }
    @objc func showHeadset(_ s: Any?) { HeadsetWindow.shared.isShown ? HeadsetWindow.shared.close() : HeadsetWindow.shared.open() }

    /// Show the phone's screen: connect if it's already sharing, otherwise ask it to start.
    func mirror() {
        onOpenWindow?()
        if !store.phoneCasting { link?.send(HT.castRequest) }
        onCastReady?()
    }

    /// Autostart is on by default: switched on once (new installs and updates from before 0.11.13);
    /// after that only the Settings toggle changes it.
    static func defaultLoginOnce() {
        let d = UserDefaults.standard
        guard !d.bool(forKey: "loginDefaulted") else { return }
        d.set(true, forKey: "loginDefaulted")
        if !loginEnabled { loginEnabled = true }
    }

    static var loginEnabled: Bool {
        get { SMAppService.mainApp.status == .enabled }
        set {
            do { if newValue { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() } }
            catch { NSLog("login item: \(error)") }
        }
    }
}

/// This Mac's health: battery, CPU, memory, thermal state.
final class MacStats {
    private var lastTicks: [UInt32]?

    func sample() -> [String: Any] {
        var o: [String: Any] = [:]
        if let info = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
           let list = IOPSCopyPowerSourcesList(info)?.takeRetainedValue() as? [CFTypeRef] {
            for src in list {
                guard let d = IOPSGetPowerSourceDescription(info, src)?.takeUnretainedValue() as? [String: Any] else { continue }
                if let cur = d[kIOPSCurrentCapacityKey] as? Int, let max = d[kIOPSMaxCapacityKey] as? Int, max > 0 {
                    o["battery"] = cur * 100 / max
                    o["charging"] = (d[kIOPSPowerSourceStateKey] as? String) == kIOPSACPowerValue
                }
            }
        }
        var load = host_cpu_load_info()
        var count = mach_msg_type_number_t(MemoryLayout<host_cpu_load_info>.size / MemoryLayout<integer_t>.size)
        let r = withUnsafeMutablePointer(to: &load) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { host_statistics(mach_host_self(), HOST_CPU_LOAD_INFO, $0, &count) }
        }
        if r == KERN_SUCCESS {
            let t = [load.cpu_ticks.0, load.cpu_ticks.1, load.cpu_ticks.2, load.cpu_ticks.3] // user, system, idle, nice
            if let p = lastTicks {
                let d = zip(t, p).map { Double($0 &- $1) }
                let total = d.reduce(0, +)
                if total > 0 { o["cpu"] = Int(((total - d[2]) / total * 100).rounded()) }
            }
            lastTicks = t
        }
        var vm = vm_statistics64()
        var vc = mach_msg_type_number_t(MemoryLayout<vm_statistics64>.size / MemoryLayout<integer_t>.size)
        let vr = withUnsafeMutablePointer(to: &vm) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(vc)) { host_statistics64(mach_host_self(), HOST_VM_INFO64, $0, &vc) }
        }
        if vr == KERN_SUCCESS {
            let page = Double(vm_kernel_page_size)
            let used = Double(vm.active_count + vm.wire_count + vm.compressor_page_count) * page
            o["mem"] = Int((used / Double(ProcessInfo.processInfo.physicalMemory) * 100).rounded())
        }
        o["thermal"] = ["cool", "warm", "hot", "critical"][ProcessInfo.processInfo.thermalState.rawValue]
        return o
    }
}

/// Measures how fast other machines answer (TCP connect time), every 5 s.
final class DeviceProbes {
    struct Result: Identifiable { var id: String { name }; let name: String; let ms: Double? }
    private(set) var results: [Result] = []
    var onUpdate: (([Result]) -> Void)?
    private let q = DispatchQueue(label: "phonecast.probes")

    static let defaultConfig = ""   // set in Settings → Devices to watch

    var config: String {
        get { UserDefaults.standard.string(forKey: "monitorDevices") ?? Self.defaultConfig }
        set { UserDefaults.standard.set(newValue, forKey: "monitorDevices"); probe() }
    }

    private var targets: [(String, String, UInt16)] {
        config.split(separator: "\n").compactMap { line in
            let parts = line.split(whereSeparator: { $0 == " " || $0 == "\t" })
            guard let last = parts.last, parts.count >= 2 else { return nil }
            let hp = last.split(separator: ":")
            guard hp.count == 2, let port = UInt16(hp[1]) else { return nil }
            return (parts.dropLast().joined(separator: " "), String(hp[0]), port)
        }
    }

    func start() {
        results = targets.map { Result(name: $0.0, ms: nil) }
        onUpdate?(results)
        probe()
        Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in self?.probe() }
    }

    func probe() {
        let t = targets
        var out = [Result?](repeating: nil, count: t.count)
        let group = DispatchGroup()
        for (i, (name, host, port)) in t.enumerated() {
            group.enter()
            let c = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port)!, using: .tcp)
            let start = CACurrentMediaTime()
            var done = false
            func finish(_ ms: Double?) {
                if done { return }; done = true
                out[i] = Result(name: name, ms: ms); c.cancel(); group.leave()
            }
            c.stateUpdateHandler = { st in
                switch st {
                case .ready: finish((CACurrentMediaTime() - start) * 1000)
                case .failed, .waiting: finish(nil)
                default: break
                }
            }
            c.start(queue: q)
            q.asyncAfter(deadline: .now() + 2) { finish(nil) }
        }
        group.notify(queue: .main) { self.results = out.compactMap { $0 }; self.onUpdate?(self.results) }
    }
}
