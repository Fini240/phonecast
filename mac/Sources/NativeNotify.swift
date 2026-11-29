import AppKit
import UserNotifications

/// The phone's notifications as real macOS notifications (Notification Centre, Focus, the system's look), with
/// Reply / Open on phone / Clear as notification actions. Falls back to PhoneCast's own banners (Banners.swift)
/// when macOS doesn't allow notifications for the app, or when "Use macOS notifications" is off.
final class NativeNotify: NSObject, UNUserNotificationCenterDelegate {
    static let shared = NativeNotify()
    private let center = UNUserNotificationCenter.current()
    /// macOS said yes (checked at launch and whenever the setting is switched on).
    private(set) var allowed = false
    private(set) var status = "…"

    var wanted: Bool {
        get { UserDefaults.standard.object(forKey: "nativeNotifs") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "nativeNotifs"); if newValue { start() } }
    }
    var active: Bool { wanted && allowed }

    private static let catReply = "phone.reply", catPlain = "phone.plain", catFile = "phone.file", catLink = "phone.link"

    func start() {
        center.delegate = self
        let reply = UNTextInputNotificationAction(identifier: "reply", title: tr("Reply"), options: [], textInputButtonTitle: tr("Send"), textInputPlaceholder: tr("Reply…"))
        let open = UNNotificationAction(identifier: "open", title: tr("Open on phone"), options: [])
        let clear = UNNotificationAction(identifier: "clear", title: tr("Clear"), options: [.destructive])
        let finder = UNNotificationAction(identifier: "finder", title: tr("Show in Finder"), options: [.foreground])
        let link = UNNotificationAction(identifier: "link", title: tr("Open link"), options: [.foreground])
        center.setNotificationCategories([
            UNNotificationCategory(identifier: Self.catReply, actions: [reply, open, clear], intentIdentifiers: []),
            UNNotificationCategory(identifier: Self.catPlain, actions: [open, clear], intentIdentifiers: []),
            UNNotificationCategory(identifier: Self.catFile, actions: [finder], intentIdentifiers: []),
            UNNotificationCategory(identifier: Self.catLink, actions: [link], intentIdentifiers: []),
        ])
        center.requestAuthorization(options: [.alert, .sound, .badge]) { ok, err in
            self.center.getNotificationSettings { s in
                DispatchQueue.main.async {
                    self.allowed = ok && s.authorizationStatus == .authorized
                    self.status = self.allowed ? "allowed" : (err.map { "\($0.localizedDescription)" } ?? "status \(s.authorizationStatus.rawValue)")
                    NSLog("native notifications: %@", self.status)
                    dlog("notifications: macOS says \(self.status)")
                }
            }
        }
    }

    // MARK: posting

    func phone(_ n: PhoneNotif, icon: NSImage?, sound: Bool) {
        let c = UNMutableNotificationContent()
        c.title = n.title.isEmpty ? n.app : n.title
        if !n.title.isEmpty { c.subtitle = n.app }
        c.body = n.text
        c.threadIdentifier = n.pkg                       // grouped per phone app in Notification Centre
        c.categoryIdentifier = n.canReply ? Self.catReply : Self.catPlain
        c.userInfo = ["key": n.key, "kind": "phone"]
        if sound { c.sound = .default }
        if let a = attachment(icon, name: n.pkg) { c.attachments = [a] }   // the phone app's icon next to the text
        center.add(UNNotificationRequest(identifier: n.key, content: c, trigger: nil)) { err in dlog("notifications: \(n.pkg) " + (err.map { "rejected: \($0.localizedDescription)" } ?? "shown by macOS")) }
    }

    func file(_ url: URL, from phone: String) {
        let c = UNMutableNotificationContent()
        c.title = tr("From %@: %@", phone, url.lastPathComponent)
        c.body = tr("Saved in Downloads")
        c.categoryIdentifier = Self.catFile
        c.userInfo = ["kind": "file", "path": url.path]
        add(c)
    }

    func clipboard(_ text: String, from phone: String, link: URL?) {
        let c = UNMutableNotificationContent()
        c.title = link == nil ? tr("Copied from %@", phone) : tr("Link from %@", phone)
        c.body = String(text.prefix(240))
        if let link { c.categoryIdentifier = Self.catLink; c.userInfo = ["kind": "link", "url": link.absoluteString] }
        add(c)
    }

    func info(_ title: String, _ text: String) {
        let c = UNMutableNotificationContent()
        c.title = title; c.body = text
        add(c)
    }

    private func add(_ c: UNMutableNotificationContent) {
        center.add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil)) { err in if let err { dlog("notifications: rejected: \(err.localizedDescription)") } }
    }

    /// Cleared on the phone (or here): gone from Notification Centre too.
    func remove(_ key: String) {
        center.removeDeliveredNotifications(withIdentifiers: [key])
        center.removePendingNotificationRequests(withIdentifiers: [key])
    }
    func removeAll() { center.removeAllDeliveredNotifications() }

    private func attachment(_ img: NSImage?, name: String) -> UNNotificationAttachment? {
        guard let img, let tiff = img.tiffRepresentation, let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:]) else { return nil }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("PhoneCast-icons", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // macOS moves the file into its own store, so each notification gets its own copy
        let u = dir.appendingPathComponent("\(name.replacingOccurrences(of: "/", with: "_"))-\(UUID().uuidString.prefix(6)).png")
        guard (try? png.write(to: u)) != nil else { return nil }
        return try? UNNotificationAttachment(identifier: "icon", url: u, options: [UNNotificationAttachmentOptionsTypeHintKey: "public.png"])
    }

    // MARK: delegate

    /// Also show them while PhoneCast is the front app (macOS hides them by default then).
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .list, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        let info = response.notification.request.content.userInfo
        let action = response.actionIdentifier
        DispatchQueue.main.async {
            defer { done() }
            switch info["kind"] as? String {
            case "phone":
                guard let key = info["key"] as? String, let n = Store.shared.notifications.first(where: { $0.key == key }) else { return }
                switch action {
                case "reply": if let t = (response as? UNTextInputNotificationResponse)?.userText, !t.isEmpty { Store.shared.reply(n, t) }
                case "clear": Store.shared.dismiss(n)
                case UNNotificationDismissActionIdentifier: break
                default: Store.shared.open(n)            // a click on the notification, or "Open on phone"
                }
            case "file":
                if let p = info["path"] as? String {
                    let u = URL(fileURLWithPath: p)
                    if action == "finder" { NSWorkspace.shared.activateFileViewerSelecting([u]) } else if action == UNNotificationDefaultActionIdentifier { NSWorkspace.shared.open(u) }
                }
            case "link":
                if let s = info["url"] as? String, let u = URL(string: s), action != UNNotificationDismissActionIdentifier { NSWorkspace.shared.open(u) }
            default: break
            }
        }
    }
}
