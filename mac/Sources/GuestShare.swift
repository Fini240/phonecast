import AppKit

enum GuestShare {
    static func open() {
        NSWorkspace.shared.open(URL(string: "https://phonecast-relay.fini240.workers.dev/share")!)
    }
}
