namespace PhoneCast;

/// A small in-memory queue of regular files the user asked to send while the pinned phone was offline.
/// Shared by Windows and Linux (AppHub.cs). Nothing is copied or written to disk: an entry is the file's path plus
/// the size and modified time seen at confirmation, and it is delivered only if the file is still exactly that
/// when the same pinned phone logs in again. Folders, links, temp files (clips, screenshots) and files sent to a
/// custom phone folder never get here; the caller filters those before asking.
sealed class Outbox
{
    public const int MaxFiles = 20;
    public const long MaxFileBytes = 256L << 20;
    public const long MaxTotalBytes = 1L << 30;

    public sealed record Item(string Path, string Name, long Size, long MTimeTicks);

    public TimeSpan Ttl = TimeSpan.FromHours(12);
    public Func<DateTime> Now = () => DateTime.UtcNow;
    /// Paths that must never be queued (PhoneCast's own temp folder).
    public Func<string, bool> Excluded = _ => false;

    readonly object gate = new();
    readonly List<Item> items = new();
    string key;
    DateTime queuedAt;

    public int Count { get { lock (gate) return items.Count; } }

    /// The file as it is now, or null if it isn't a plain, bounded, queueable file.
    public Item Snapshot(string path)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(path)) return null;
            var full = System.IO.Path.GetFullPath(path);
            if (Excluded(full)) return null;
            var fi = new FileInfo(full);
            if (!fi.Exists || (fi.Attributes & (FileAttributes.Directory | FileAttributes.ReparsePoint | FileAttributes.Device)) != 0) return null;
            if (fi.LinkTarget != null || fi.Length > MaxFileBytes) return null;
            return new Item(full, fi.Name, fi.Length, fi.LastWriteTimeUtc.Ticks);
        }
        catch { return null; }
    }

    /// The queueable part of [paths], within the limits; [rejected] counts the rest.
    public List<Item> Prepare(IEnumerable<string> paths, out int rejected)
    {
        var ok = new List<Item>(); rejected = 0;
        long total; int have;
        lock (gate) { total = items.Sum(i => i.Size); have = items.Count; }
        foreach (var p in paths)
        {
            var s = Snapshot(p);
            if (s == null || ok.Any(o => o.Path == s.Path) || ok.Count + have >= MaxFiles || total + s.Size > MaxTotalBytes) { rejected++; continue; }
            ok.Add(s); total += s.Size;
        }
        return ok;
    }

    /// Queues confirmed [add] for the phone pinned as [phoneKey]. Re-checks every file; returns how many were kept.
    public int Add(string phoneKey, IEnumerable<Item> add)
    {
        if (string.IsNullOrEmpty(phoneKey)) return 0;
        lock (gate)
        {
            if (key != phoneKey) { items.Clear(); key = phoneKey; }
            if (items.Count == 0) queuedAt = Now();
            int kept = 0;
            foreach (var a in add)
            {
                var now = Snapshot(a.Path);
                if (now == null || now.Size != a.Size || now.MTimeTicks != a.MTimeTicks) continue;
                items.RemoveAll(i => i.Path == a.Path);
                if (items.Count >= MaxFiles || items.Sum(i => i.Size) + a.Size > MaxTotalBytes) continue;
                items.Add(a); kept++;
            }
            if (items.Count == 0) key = null;
            return kept;
        }
    }

    /// Empties the queue on every call. Returns the paths still unchanged if [phoneKey] is the phone they were
    /// confirmed for (and they're not too old); [skipped] counts files that changed, vanished or expired.
    public List<string> Take(string phoneKey, out int skipped)
    {
        List<Item> mine;
        lock (gate)
        {
            mine = new List<Item>(items); items.Clear();
            var forKey = key; key = null;
            if (mine.Count == 0) { skipped = 0; return new(); }
            if (string.IsNullOrEmpty(phoneKey) || forKey != phoneKey || Now() - queuedAt > Ttl) { skipped = mine.Count; return new(); }
        }
        var ready = new List<string>(); skipped = 0;
        foreach (var i in mine)
        {
            var now = Snapshot(i.Path);
            if (now != null && now.Size == i.Size && now.MTimeTicks == i.MTimeTicks) ready.Add(i.Path); else skipped++;
        }
        return ready;
    }

    public void Clear() { lock (gate) { items.Clear(); key = null; } }
}
