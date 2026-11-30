using System.Diagnostics;
using System.IO.Compression;
using System.Net.Http;
using System.Text.Json;
using System.Windows.Forms;

namespace PhoneCast;

/// <summary>At start and every 6 hours (and Settings → Check for updates): newest GitHub release → a pop-up with the
/// release notes (UpdateForm) → download the Windows zip → swap the files after this process quits (a small script)
/// → start the new version. "Install updates automatically" skips the pop-up (not while mirroring or sharing the
/// keyboard and mouse).</summary>
static class Updater
{
    // github.com's own "latest release" link answers with a redirect to /releases/tag/vX: no API call, so no
    // 60-per-hour limit (that limit is per IP and hits shared school/mobile IPs).
    const string Repo = "https://github.com/Fini240/phonecast";
    public static string Current => Environment.GetEnvironmentVariable("PHONECAST_FAKE_VERSION")   // update tests
        ?? (typeof(Updater).Assembly.GetName().Version is { } v ? $"{v.Major}.{v.Minor}.{v.Build}" : "0");
    public static bool Auto { get => Settings.Bool("updateAuto"); set => Settings.Set("updateAuto", value); }
    static readonly HashSet<string> shown = new();
    static System.Windows.Forms.Timer timer;

    /// At start: check now and every 6 hours.
    public static void Start()
    {
        Check(null, quiet: true);
        timer = new System.Windows.Forms.Timer { Interval = 6 * 3600 * 1000 };
        timer.Tick += (_, _) => Check(null, quiet: true);
        timer.Start();
    }

    /// The release's notes from the API (best effort; the redirect above doesn't need it).
    static async Task<string> Notes(string version)
    {
        try
        {
            using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(10) };
            http.DefaultRequestHeaders.UserAgent.ParseAdd("PhoneCast-Windows");
            var j = JsonDocument.Parse(await http.GetStringAsync($"https://api.github.com/repos/Fini240/phonecast/releases/tags/v{version}"));
            return j.RootElement.TryGetProperty("body", out var b) ? b.GetString() ?? "" : "";
        }
        catch { return ""; }
    }

    public static async Task<(string version, string zip, string page)?> Latest()
    {
        using var http = new HttpClient(new HttpClientHandler { AllowAutoRedirect = false });
        http.DefaultRequestHeaders.UserAgent.ParseAdd("PhoneCast-Windows");
        http.Timeout = TimeSpan.FromSeconds(15);
        using var r = await http.GetAsync(Repo + "/releases/latest");
        var loc = r.Headers.Location?.ToString() ?? throw new Exception($"GitHub answered {(int)r.StatusCode}");
        var tag = loc.TrimEnd('/').Split('/').Last();
        if (!tag.StartsWith("v")) throw new Exception("no release found");
        return (tag.TrimStart('v', 'V'), $"{Repo}/releases/download/{tag}/PhoneCast-windows-x64.zip", $"{Repo}/releases/tag/{tag}");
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

    /// <summary>quiet = only say something when there is an update.</summary>
    public static async void Check(IWin32Window owner, bool quiet)
    {
        try
        {
            var r = await Latest();
            if (r is not { } l) return;
            if (!Newer(l.version, Current))
            {
                if (!quiet) MessageBox.Show(owner, tr("PhoneCast {0} is the newest version.", Current), "PhoneCast", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            // the pop-up once per version and run (a skipped version only comes back when asked by hand)
            if (quiet && (Settings.Str("updateSkipped") == l.version || shown.Contains(l.version))) return;
            shown.Add(l.version);
            bool busy = Store.Shared.Link.MirrorConnected || Desk.Shared.State is Desk.St.Sending or Desk.St.Receiving;
            if (quiet && Auto && !busy) { App.Log($"update: installing {l.version} by itself"); await Install(l.zip, null); return; }
            new UpdateForm(l.version, await Notes(l.version), l.zip, l.page).Show();
        }
        catch (Exception e)
        {
            App.Log("update: " + e.Message);
            if (!quiet) MessageBox.Show(owner, tr("Couldn't check for updates:\n{0}", e.Message), "PhoneCast", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
    }

    public static async Task Install(string zipUrl, Action<int> progress)
    {
        var work = Path.Combine(Path.GetTempPath(), "phonecast-update-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(work);
        var zip = Path.Combine(work, "update.zip");
        using (var http = new HttpClient { Timeout = TimeSpan.FromMinutes(10) })
        {
            http.DefaultRequestHeaders.UserAgent.ParseAdd("PhoneCast-Windows");
            using var resp = await http.GetAsync(zipUrl, HttpCompletionOption.ResponseHeadersRead);
            resp.EnsureSuccessStatusCode();
            long total = resp.Content.Headers.ContentLength ?? -1, got = 0;
            await using var s = await resp.Content.ReadAsStreamAsync();
            await using var f = File.Create(zip);
            var buf = new byte[256 * 1024]; int n, last = -1;
            while ((n = await s.ReadAsync(buf)) > 0)
            {
                await f.WriteAsync(buf.AsMemory(0, n)); got += n;
                int pct = total > 0 ? (int)(got * 100 / total) : -1;
                if (pct != last) { last = pct; progress?.Invoke(pct); }
            }
        }
        var unpacked = Path.Combine(work, "new");
        ZipFile.ExtractToDirectory(zip, unpacked);
        // the zip may hold the files directly or in one folder
        var src = File.Exists(Path.Combine(unpacked, "PhoneCast.exe")) ? unpacked
            : Directory.GetDirectories(unpacked).FirstOrDefault(d => File.Exists(Path.Combine(d, "PhoneCast.exe")))
            ?? throw new Exception("the download has no PhoneCast.exe");
        var dest = AppContext.BaseDirectory.TrimEnd('\\');
        var exe = Path.Combine(dest, "PhoneCast.exe");
        // wait for this process to quit, copy the new files over, start PhoneCast again
        var script = Path.Combine(work, "update.cmd");
        File.WriteAllText(script,
            "@echo off\r\n" +
            $":wait\r\ntasklist /FI \"PID eq {Environment.ProcessId}\" | find \"{Environment.ProcessId}\" >nul && (timeout /t 1 >nul & goto wait)\r\n" +
            $"robocopy \"{src}\" \"{dest}\" /E /NFL /NDL /NJH /NJS >nul\r\n" +
            $"start \"\" \"{exe}\"\r\n");
        App.Log("update: installing from " + zipUrl);
        Process.Start(new ProcessStartInfo("cmd.exe", $"/c \"{script}\"") { CreateNoWindow = true, UseShellExecute = false });
        Environment.Exit(0);
    }
}

/// The "update available" pop-up: PhoneCast's icon, the versions, what's new, and one click to install.
sealed class UpdateForm : Form
{
    public UpdateForm(string version, string notes, string zip, string page)
    {
        Text = tr("Update PhoneCast");
        AutoScaleMode = AutoScaleMode.Dpi; Font = Ui.Body;
        BackColor = Ui.Bg; ForeColor = Ui.Text;
        FormBorderStyle = FormBorderStyle.FixedDialog; MaximizeBox = MinimizeBox = false;
        StartPosition = FormStartPosition.CenterScreen; TopMost = true; ShowInTaskbar = true;
        Tray.SetFormIcon(this); Ui.Chrome(this);
        int D(int v) => LogicalToDeviceUnits(v);
        ClientSize = new System.Drawing.Size(D(540), D(notes.Length > 0 ? 400 : 250));
        Padding = new Padding(D(22));

        var icon = new PictureBox { Image = Icon?.ToBitmap(), SizeMode = PictureBoxSizeMode.Zoom, Size = new System.Drawing.Size(D(56), D(56)), Location = new System.Drawing.Point(D(22), D(22)) };
        int x = D(96), w = ClientSize.Width - x - D(22);
        var title = new Label { Text = tr("A new version of PhoneCast is available"), Font = new System.Drawing.Font("Segoe UI Semibold", 13f), AutoSize = true, Location = new System.Drawing.Point(x, D(20)), MaximumSize = new System.Drawing.Size(w, 0) };
        var sub = new Label { Text = tr("PhoneCast {0} is out — you have {1}.", version, Updater.Current), ForeColor = Ui.Sub, AutoSize = true, Location = new System.Drawing.Point(x, D(52)) };
        Controls.AddRange(new Control[] { icon, title, sub });
        int y = D(84);
        if (notes.Length > 0)
        {
            Controls.Add(new Label { Text = tr("What's new"), Font = new System.Drawing.Font("Segoe UI Semibold", 9.5f), AutoSize = true, Location = new System.Drawing.Point(x, y) });
            var box = new TextBox { Text = notes.Replace("\r\n", "\n").Replace("\n", "\r\n"), Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical, BorderStyle = BorderStyle.None,
                BackColor = Ui.Card, ForeColor = Ui.Text, Location = new System.Drawing.Point(x, y + D(24)), Size = new System.Drawing.Size(w, D(140)), TabStop = false };
            Controls.Add(box);
            y += D(176);
        }
        var autoBox = new CheckBox { Text = tr("Install updates automatically from now on"), Checked = Updater.Auto, AutoSize = true, Location = new System.Drawing.Point(x, y), ForeColor = Ui.Text };
        autoBox.CheckedChanged += (_, _) => Updater.Auto = autoBox.Checked;
        var bar = new ProgressBar { Location = new System.Drawing.Point(x, y + D(36)), Size = new System.Drawing.Size(w, D(8)), Visible = false };
        var status = new Label { AutoSize = true, ForeColor = Ui.Sub, Location = new System.Drawing.Point(x, y + D(50)), Visible = false };
        Button B(string t, bool accent)
        {
            var b = new Button { Text = t, AutoSize = true, FlatStyle = FlatStyle.Flat, Padding = new Padding(D(8), D(2), D(8), D(2)), Cursor = Cursors.Hand,
                BackColor = accent ? Ui.Accent : Ui.Hover, ForeColor = accent ? Ui.AccentText : Ui.Text };
            b.FlatAppearance.BorderSize = accent ? 0 : 1; b.FlatAppearance.BorderColor = Ui.Line;
            return b;
        }
        var skip = B(tr("Skip this version"), false);
        var later = B(tr("Later"), false);
        var install = B(tr("Install and restart"), true);
        var row = new FlowLayoutPanel { FlowDirection = FlowDirection.RightToLeft, AutoSize = true, WrapContents = false, BackColor = System.Drawing.Color.Transparent };
        row.Controls.AddRange(new Control[] { install, later });
        row.Location = new System.Drawing.Point(ClientSize.Width - D(22) - row.PreferredSize.Width, y + D(34));
        skip.Location = new System.Drawing.Point(x, y + D(34) + D(3));
        var note = new Label { Text = tr("Takes a few seconds. PhoneCast keeps its pairing and settings; the Mac and the phone get their own update."),
            ForeColor = Ui.Sub, Font = Ui.Small, AutoSize = true, MaximumSize = new System.Drawing.Size(w, 0), Location = new System.Drawing.Point(x, y + D(80)) };
        Controls.AddRange(new Control[] { autoBox, skip, row, bar, status, note });
        ClientSize = new System.Drawing.Size(ClientSize.Width, note.Bottom + D(20));
        AcceptButton = install; CancelButton = later;

        skip.Click += (_, _) => { Settings.Set("updateSkipped", version); Close(); };
        later.Click += (_, _) => Close();
        install.Click += async (_, _) =>
        {
            if (zip == null) { Ui.Shell(page); Close(); return; }
            skip.Visible = row.Visible = autoBox.Visible = false;
            bar.Visible = status.Visible = true;
            status.Text = tr("Downloading PhoneCast {0}…", version);
            try
            {
                await Updater.Install(zip, pct => Ui.Post(() =>
                {
                    if (pct >= 0) { bar.Value = Math.Clamp(pct, 0, 100); status.Text = tr("Downloading PhoneCast {0}… {1} %", version, pct); }
                    if (pct >= 100) status.Text = tr("Installing… PhoneCast restarts by itself.");
                }));
            }
            catch (Exception e)
            {
                App.Log("update: " + e.Message);
                status.Text = tr("Update failed: {0}", e.Message);
                skip.Visible = row.Visible = autoBox.Visible = true; bar.Visible = false;
            }
        };
    }
}
