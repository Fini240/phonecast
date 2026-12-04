using System.Diagnostics;
using System.Net.Http;
using System.Text.Json;
using Avalonia.Controls;

namespace PhoneCast;

/// At start and every 6 hours (and Settings → Check for updates): the newest GitHub release → a pop-up with the notes
/// → download PhoneCast-linux-x64.tar.gz → unpack next to the installed copy → swap the folders after this process
/// quits (a small sh script) → start the new version.
static class Updater
{
    const string Repo = "https://github.com/Fini240/phonecast";
    const string Asset = "PhoneCast-linux-x64.tar.gz";
    public static string Current => Environment.GetEnvironmentVariable("PHONECAST_FAKE_VERSION") ?? App.Version;
    public static bool Auto { get => Settings.Bool("updateAuto"); set => Settings.Set("updateAuto", value); }
    static readonly HashSet<string> shown = new();
    static Avalonia.Threading.DispatcherTimer timer;

    public static void Start()
    {
        Check(quiet: true);
        timer = new Avalonia.Threading.DispatcherTimer { Interval = TimeSpan.FromHours(6) };
        timer.Tick += (_, _) => Check(quiet: true);
        timer.Start();
    }

    static async Task<string> Notes(string version)
    {
        try
        {
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(10) };
            http.DefaultRequestHeaders.UserAgent.ParseAdd("PhoneCast-Linux");
            var j = JsonDocument.Parse(await http.GetStringAsync($"https://api.github.com/repos/Fini240/phonecast/releases/tags/v{version}"));
            return j.RootElement.TryGetProperty("body", out var b) ? b.GetString() ?? "" : "";
        }
        catch { return ""; }
    }

    public static async Task<(string version, string url, string page)?> Latest()
    {
        using var http = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false });
        http.DefaultRequestHeaders.UserAgent.ParseAdd("PhoneCast-Linux");
        http.Timeout = TimeSpan.FromSeconds(15);
        using var r = await http.GetAsync(Repo + "/releases/latest");
        var loc = r.Headers.Location?.ToString() ?? throw new Exception($"GitHub answered {(int)r.StatusCode}");
        var tag = loc.TrimEnd('/').Split('/').Last();
        if (!tag.StartsWith("v")) throw new Exception("no release found");
        return (tag.TrimStart('v', 'V'), $"{Repo}/releases/download/{tag}/{Asset}", $"{Repo}/releases/tag/{tag}");
    }

    public static bool Newer(string a, string b)
    {
        var x = a.Split('.').Select(s => int.TryParse(s, out var n) ? n : 0).ToArray();
        var y = b.Split('.').Select(s => int.TryParse(s, out var n) ? n : 0).ToArray();
        for (int i = 0; i < Math.Max(x.Length, y.Length); i++)
        {
            int p = i < x.Length ? x[i] : 0, q = i < y.Length ? y[i] : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    /// quiet = only say something when there is an update. UI thread.
    public static async void Check(bool quiet)
    {
        try
        {
            var r = await Latest();
            if (r is not { } l) return;
            if (!Newer(l.version, Current))
            {
                if (!quiet) await Dialogs.Ask("PhoneCast", tr("PhoneCast {0} is the newest version.", Current), tr("OK"));
                return;
            }
            if (quiet && (Settings.Str("updateSkipped") == l.version || shown.Contains(l.version))) return;
            shown.Add(l.version);
            bool busy = Store.Shared.Link.MirrorConnected || Desk.Shared.State is Desk.St.Sending or Desk.St.Receiving;
            if (quiet && Auto && !busy) { App.Log($"update: installing {l.version} by itself"); await Install(l.url, null); return; }
            var notes = await Notes(l.version);
            var body = Ui.Column(
                Ui.Label(tr("PhoneCast {0} is out (you have {1}).", l.version, Current), Ui.H2),
                new ScrollViewer { MaxHeight = 320, Content = new SelectableTextBlock { Text = string.IsNullOrWhiteSpace(notes) ? tr("See what's new on GitHub.") : notes, TextWrapping = Avalonia.Media.TextWrapping.Wrap, MaxWidth = 520, FontSize = Ui.Small } },
                Ui.Check(tr("Install updates automatically"), Auto, on => Auto = on));
            if (await Dialogs.Ask(tr("Update PhoneCast"), body, tr("Install and restart"), tr("Later")))
            {
                Banners.Info(tr("Downloading PhoneCast {0}…", l.version), tr("It restarts by itself when it's done."));
                await Install(l.url, null);
            }
            else Settings.Set("updateSkipped", l.version);
        }
        catch (Exception e)
        {
            App.Log("update: " + e.Message);
            if (!quiet) await Dialogs.Ask("PhoneCast", tr("Couldn't check for updates:\n{0}", e.Message), tr("OK"));
        }
    }

    public static async Task Install(string url, Action<int> progress)
    {
        var dest = AppContext.BaseDirectory.TrimEnd('/');
        var parent = Path.GetDirectoryName(dest);
        var work = Path.Combine(parent, ".phonecast-update-" + Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(work);
        var tgz = Path.Combine(work, Asset);
        using (var http = new HttpClient { Timeout = TimeSpan.FromMinutes(10) })
        {
            http.DefaultRequestHeaders.UserAgent.ParseAdd("PhoneCast-Linux");
            using var resp = await http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead);
            resp.EnsureSuccessStatusCode();
            long total = resp.Content.Headers.ContentLength ?? -1, got = 0;
            await using var s = await resp.Content.ReadAsStreamAsync();
            await using var f = File.Create(tgz);
            var buf = new byte[256 * 1024]; int n, last = -1;
            while ((n = await s.ReadAsync(buf)) > 0)
            {
                await f.WriteAsync(buf.AsMemory(0, n)); got += n;
                int pct = total > 0 ? (int)(got * 100 / total) : -1;
                if (pct != last) { last = pct; progress?.Invoke(pct); }
            }
        }
        var unpacked = Path.Combine(work, "new");
        Directory.CreateDirectory(unpacked);
        if (Hypr.Run("tar", $"-xzf \"{tgz}\" -C \"{unpacked}\"", 120000) == null) throw new Exception("couldn't unpack the download");
        var src = File.Exists(Path.Combine(unpacked, "phonecast")) ? unpacked
            : Directory.GetDirectories(unpacked).FirstOrDefault(d => File.Exists(Path.Combine(d, "phonecast")))
            ?? throw new Exception("the download has no phonecast");
        var script = Path.Combine(work, "update.sh");
        File.WriteAllText(script,
            "#!/bin/sh\n" +
            $"while kill -0 {Environment.ProcessId} 2>/dev/null; do sleep 0.3; done\n" +
            $"rm -rf \"{dest}.old\"; mv \"{dest}\" \"{dest}.old\" && mv \"{src}\" \"{dest}\" || {{ mv \"{dest}.old\" \"{dest}\"; }}\n" +
            $"rm -rf \"{dest}.old\" \"{work}\"\n" +
            $"setsid \"{dest}/phonecast\" --tray >/dev/null 2>&1 &\n");
        App.Log("update: installing from " + url);
        var psi = new ProcessStartInfo("setsid", $"sh \"{script}\"") { UseShellExecute = false };
        Process.Start(psi);
        Store.Shared.Link.Quit();
    }
}
