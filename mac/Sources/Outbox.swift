import Foundation

/// Files waiting for ONE specific phone (identified by its pinned TLS key fingerprint) to come back online.
/// Memory only (gone on quit), bounded, regular files only. Foundation-only so it can be tested standalone.
/// Main-thread use only.
final class Outbox {
    struct Item { let url: URL; let size: Int64; let mtime: Date }

    static let maxFiles = 20
    static let maxBytes: Int64 = 2 << 30

    private(set) var owner: String?
    private(set) var items: [Item] = []

    var count: Int { items.count }
    var bytes: Int64 { items.reduce(0) { $0 + $1.size } }

    /// Snapshot of a regular, non-symlink file; nil for folders, links, missing files.
    static func snapshot(_ u: URL) -> Item? {
        guard u.isFileURL, let v = try? u.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey, .contentModificationDateKey]),
              v.isRegularFile == true, v.isSymbolicLink != true,
              let s = v.fileSize, let m = v.contentModificationDate else { return nil }
        return Item(url: u.standardizedFileURL, size: Int64(s), mtime: m)
    }

    /// Queue `urls` for the phone `fp`. Anything queued for a different phone is dropped first (never mixed).
    /// Returns how many were accepted (skipped: not regular files, duplicates, over the limits).
    @discardableResult
    func add(_ urls: [URL], for fp: String) -> Int {
        if owner != fp { items = []; owner = fp }
        var n = 0
        for u in urls {
            guard let it = Outbox.snapshot(u), items.count < Outbox.maxFiles,
                  bytes + it.size <= Outbox.maxBytes,
                  !items.contains(where: { $0.url == it.url }) else { continue }
            items.append(it); n += 1
        }
        return n
    }

    /// Everything still unchanged (same size + mtime), only if `fp` is the owner; the queue is emptied either way.
    /// Another phone gets nothing and does not clear the queue.
    func take(for fp: String) -> [URL] {
        guard owner == fp else { return [] }
        let out = items.compactMap { it -> URL? in
            guard let now = Outbox.snapshot(it.url), now.size == it.size, now.mtime == it.mtime else { return nil }
            return it.url
        }
        cancel()
        return out
    }

    func cancel() { items = []; owner = nil }
}
