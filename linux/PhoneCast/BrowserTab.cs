using System.Text;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// "Browser tab to the phone": the address of the page open in the browser in front. Linux has no UI Automation, so the
/// browser window's title (from Hyprland) is matched against the browser's own session file: Chromium-family browsers
/// (Chrome, Chromium, Brave, Edge, Vivaldi, Opera) keep "Current Session" (SNSS), Firefox-family (Firefox, Zen,
/// LibreWolf, Floorp) sessionstore-backups/recovery.jsonlz4. Without a match, the newest tab of that browser.
static class BrowserTab
{
    static readonly string Home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
    static readonly string Cfg = Environment.GetEnvironmentVariable("XDG_CONFIG_HOME") is { Length: > 0 } x ? x : Path.Combine(Home, ".config");

    static readonly (string cls, string[] dirs)[] Chromium =
    {
        ("google-chrome", new[] { "google-chrome" }), ("chromium", new[] { "chromium" }), ("brave", new[] { "BraveSoftware/Brave-Browser" }),
        ("microsoft-edge", new[] { "microsoft-edge" }), ("vivaldi", new[] { "vivaldi" }), ("opera", new[] { "opera" }),
        ("thorium", new[] { "thorium" }), ("helium", new[] { "net.imput.helium" }),
    };
    static readonly (string cls, string dir)[] Firefox =
    {
        ("firefox", ".mozilla/firefox"), ("zen", ".zen"), ("librewolf", ".librewolf"), ("floorp", ".floorp"), ("waterfox", ".waterfox"),
    };

    public static string Current()
    {
        try
        {
            // the browser window: the active one if it is a browser, else the most recently focused browser window
            var wins = Clients();
            var w = wins.FirstOrDefault(c => IsBrowser(c.cls));
            if (w.cls == null) return null;
            var title = w.title ?? "";
            var lc = w.cls.ToLowerInvariant();
            foreach (var (cls, dirs) in Chromium)
                if (lc.Contains(cls))
                    foreach (var d in dirs)
                        if (FromChromium(Path.Combine(Cfg, d), title) is string u) return u;
            foreach (var (cls, dir) in Firefox)
                if (lc.Contains(cls))
                    if (FromFirefox(Path.Combine(Home, dir), title) is string u) return u;
            return null;
        }
        catch (Exception e) { App.Log("browser tab: " + e.Message); return null; }
    }

    static bool IsBrowser(string cls)
    {
        if (cls == null) return false;
        var l = cls.ToLowerInvariant();
        return Chromium.Any(c => l.Contains(c.cls)) || Firefox.Any(f => l.Contains(f.cls));
    }

    /// Windows, most recently focused first (Hyprland's focusHistoryID).
    static List<(string cls, string title)> Clients()
    {
        var outL = new List<(string, string, int)>();
        if (Hypr.Request("j/clients") is string j && JsonNode.Parse(j) is JsonArray a)
            foreach (var c in a.OfType<JsonObject>())
                outL.Add(((string)c["class"], (string)c["title"], (int?)c["focusHistoryID"] ?? 999));
        return outL.OrderBy(c => c.Item3).Select(c => (c.Item1, c.Item2)).ToList();
    }

    static bool TitleMatches(string window, string tab) =>
        !string.IsNullOrEmpty(tab) && (window == tab || window.StartsWith(tab + " - ") || window.StartsWith(tab + " — ") || window.StartsWith(tab + " – "));

    // ---------- Chromium: SNSS session file ----------

    static string FromChromium(string root, string title)
    {
        if (!Directory.Exists(root)) return null;
        // the newest session file of any profile
        var files = Directory.GetDirectories(root).SelectMany(p =>
        {
            var s = Path.Combine(p, "Sessions");
            return Directory.Exists(s) ? Directory.GetFiles(s, "Session_*") : Array.Empty<string>();
        }).Concat(Directory.GetDirectories(root).Select(p => Path.Combine(p, "Current Session")).Where(File.Exists))
          .OrderByDescending(File.GetLastWriteTimeUtc).Take(2);
        string newest = null;
        foreach (var f in files)
        {
            byte[] data;
            using (var fs = new FileStream(f, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete)) { data = new byte[fs.Length]; fs.ReadExactly(data); }
            var navs = ParseSnss(data);
            var hit = navs.LastOrDefault(n => TitleMatches(title, n.title));
            if (hit.url != null) return hit.url;
            newest ??= navs.LastOrDefault(n => n.url != null && n.url.StartsWith("http")).url;
        }
        return newest;
    }

    /// (url, title) of every tab navigation record, in file order.
    static List<(string url, string title)> ParseSnss(byte[] d)
    {
        var outL = new List<(string, string)>();
        if (d.Length < 8 || Encoding.ASCII.GetString(d, 0, 4) != "SNSS") return outL;
        int o = 8;
        while (o + 3 <= d.Length)
        {
            int size = d[o] | d[o + 1] << 8;
            if (size == 0 || o + 2 + size > d.Length) break;
            byte cmd = d[o + 2];
            if (cmd == 6 /* kCommandUpdateTabNavigation */)
            {
                try
                {
                    int p = o + 3;
                    p += 4;              // pickle payload size
                    p += 4 + 4;          // tab id, navigation index
                    int ulen = BitConverter.ToInt32(d, p); p += 4;
                    var url = Encoding.UTF8.GetString(d, p, ulen); p += (ulen + 3) & ~3;
                    int tlen = BitConverter.ToInt32(d, p); p += 4;
                    var t = Encoding.Unicode.GetString(d, p, tlen * 2);
                    outL.Add((url, t));
                }
                catch { }
            }
            o += 2 + size;
        }
        return outL;
    }

    // ---------- Firefox: mozlz4 session store ----------

    static string FromFirefox(string root, string title)
    {
        if (!Directory.Exists(root)) return null;
        var f = Directory.GetDirectories(root).Select(p => Path.Combine(p, "sessionstore-backups", "recovery.jsonlz4"))
            .Where(File.Exists).OrderByDescending(File.GetLastWriteTimeUtc).FirstOrDefault();
        if (f == null) return null;
        var raw = File.ReadAllBytes(f);
        if (raw.Length < 12 || Encoding.ASCII.GetString(raw, 0, 8) != "mozLz40\0") return null;
        int size = BitConverter.ToInt32(raw, 8);
        var json = Encoding.UTF8.GetString(Lz4Block(raw, 12, size));
        var o = JsonNode.Parse(json) as JsonObject;
        string newest = null; long newestAt = 0;
        foreach (var w in (o?["windows"] as JsonArray)?.OfType<JsonObject>() ?? Enumerable.Empty<JsonObject>())
            foreach (var t in (w["tabs"] as JsonArray)?.OfType<JsonObject>() ?? Enumerable.Empty<JsonObject>())
            {
                var entries = t["entries"] as JsonArray;
                int idx = ((int?)t["index"] ?? entries?.Count ?? 0) - 1;
                if (entries == null || idx < 0 || idx >= entries.Count) continue;
                var e = entries[idx] as JsonObject;
                var url = (string)e?["url"]; var tt = (string)e?["title"];
                if (url == null || !url.StartsWith("http")) continue;
                if (TitleMatches(title, tt)) return url;
                long at = (long?)t["lastAccessed"] ?? 0;
                if (at > newestAt) { newestAt = at; newest = url; }
            }
        return newest;
    }

    static byte[] Lz4Block(byte[] src, int start, int outSize)
    {
        var dst = new byte[outSize];
        int s = start, d = 0;
        while (s < src.Length && d < outSize)
        {
            int token = src[s++];
            int lit = token >> 4;
            if (lit == 15) { int b; do { b = src[s++]; lit += b; } while (b == 255); }
            Array.Copy(src, s, dst, d, lit); s += lit; d += lit;
            if (s >= src.Length || d >= outSize) break;
            int off = src[s] | src[s + 1] << 8; s += 2;
            int len = token & 15;
            if (len == 15) { int b; do { b = src[s++]; len += b; } while (b == 255); }
            len += 4;
            for (int i = 0; i < len && d < outSize; i++, d++) dst[d] = dst[d - off];
        }
        return dst;
    }
}
