import Foundation

/// A folder of downloaded files with a byte limit: least recently used first out. The index lives in memory,
/// so whatever is in the folder at launch is left over (or half written) from an earlier run and is cleared.
/// Used by PhotoCache (MainWindow.swift); Foundation only, so Tests/photocache builds it on its own.
/// Files may sit in their own subfolder of `dir` (IncomingFile's temp folders); that subfolder goes with them.
final class DiskLRU {
    struct Entry {
        let url: URL
        let size: Int64
        var used: Date
        var pinnedUntil: Date?
    }

    let dir: URL
    let limit: Int64
    private(set) var entries: [String: Entry] = [:]
    var totalBytes: Int64 { entries.values.reduce(0) { $0 + $1.size } }

    init(dir: URL, limit: Int64) { self.dir = dir; self.limit = limit }

    /// At launch: nothing in the folder is known any more (orphans, partial downloads): empty it.
    func reset() {
        entries.removeAll()
        let fm = FileManager.default
        try? fm.removeItem(at: dir)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    /// A finished download. Only active drags may exceed the limit; returns the evicted keys.
    @discardableResult
    func add(_ key: String, _ url: URL, pinFor: TimeInterval = 0, now: Date = Date()) -> [String] {
        if let old = entries[key], old.url != url { delete(old.url) }
        let size = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value ?? 0
        if size > limit && pinFor <= 0 {
            entries[key] = nil
            delete(url)
            return [key]
        }
        entries[key] = Entry(url: url, size: size, used: now, pinnedUntil: nil)
        touchFile(url, now)
        if pinFor > 0 { pin(key, for: pinFor, now: now) }
        return enforce(now: now)
    }

    /// The file, if still there; counts as a use.
    func url(_ key: String, now: Date = Date()) -> URL? {
        guard let e = entries[key] else { return nil }
        guard FileManager.default.fileExists(atPath: e.url.path) else { entries[key] = nil; delete(e.url); return nil }
        entries[key]!.used = now
        touchFile(e.url, now)
        return e.url
    }

    /// Handed to a drag (the receiver may read it a bit later): not evicted for `seconds`.
    func pin(_ key: String, for seconds: TimeInterval = 60, now: Date = Date()) {
        let until = now.addingTimeInterval(seconds)
        entries[key]?.pinnedUntil = until
        entries[key]?.used = now
        // Recheck even if no more photos arrive. A later drag may have renewed the pin.
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds) { [weak self] in
            guard let self, self.entries[key]?.pinnedUntil == until else { return }
            self.entries[key]?.pinnedUntil = nil
            self.enforce()
        }
    }

    func remove(_ key: String) { if let e = entries.removeValue(forKey: key) { delete(e.url) } }

    /// A download that arrived after nobody wanted it any more: delete it if it's ours.
    func discard(_ url: URL) { if inside(url) { delete(url) } }

    @discardableResult
    func enforce(now: Date = Date()) -> [String] {
        var total = totalBytes
        guard total > limit else { return [] }
        var out: [String] = []
        for (k, e) in entries.sorted(by: { $0.value.used < $1.value.used }) {
            if total <= limit { break }
            if let p = e.pinnedUntil, p > now { continue }
            entries[k] = nil; delete(e.url)
            total -= e.size; out.append(k)
        }
        return out
    }

    private func inside(_ url: URL) -> Bool {
        url.standardizedFileURL.path.hasPrefix(dir.standardizedFileURL.path + "/")
    }

    /// The file, and its own subfolder if it has one directly under `dir`.
    private func delete(_ url: URL) {
        let fm = FileManager.default
        let parent = url.deletingLastPathComponent()
        if parent.deletingLastPathComponent().standardizedFileURL.path == dir.standardizedFileURL.path {
            try? fm.removeItem(at: parent)
        } else {
            try? fm.removeItem(at: url)
        }
    }

    private func touchFile(_ url: URL, _ now: Date) {
        try? FileManager.default.setAttributes([.modificationDate: now], ofItemAtPath: url.path)
    }
}
