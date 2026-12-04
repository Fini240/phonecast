using System.Diagnostics;
using System.Net.Sockets;
using System.Security.Cryptography;

namespace PhoneCast;

/// This PC's battery, CPU and memory for Overview (UI thread, every 2 s, from /proc and /sys), plus the other machines'
/// connect times ("Devices to watch", every 10 s) and the auto-lock when the phone leaves.
static class PcStats
{
    public sealed class Sample { public int? Battery, Cpu, Mem; public bool Charging; public string Uptime; }

    static ulong lastIdle, lastTotal;
    static System.Windows.Forms.Timer timer;
    static int ticks;

    public static void Start()
    {
        timer = new System.Windows.Forms.Timer { Interval = 2000 };
        timer.Tick += (_, _) => Tick();
        timer.Start();
        Tick();
    }

    static void Tick()
    {
        var s = Store.Shared;
        s.Pc = Read();
        s.Fire("pc");
        if (s.Connected) SendToPhone(s);
        if (ticks++ % 5 == 0) Probe();
        if (ticks % 7 == 0) AutoLock.Check();
    }

    /// What the phone's PC tab shows (the same keys the Mac and Windows send).
    static void SendToPhone(Store s)
    {
        var p = s.Pc;
        var o = new System.Text.Json.Nodes.JsonObject { ["name"] = Environment.MachineName, ["os"] = "windows", ["platform"] = "linux" };
        var sc = Shortcuts.List(); o["shortcuts"] = new System.Text.Json.Nodes.JsonArray(sc.Select(x => (System.Text.Json.Nodes.JsonNode)x).ToArray());
        if (p.Battery is int b) { o["battery"] = b; o["charging"] = p.Charging; }
        if (p.Cpu is int c) o["cpu"] = c;
        if (p.Mem is int m) o["mem"] = m;
        o["thermal"] = CpuTemp() is double t ? $"{t:0} °C" : "—";
        if (s.Rtt >= 0) o["rtt"] = (int)Math.Round(s.Rtt);
        var devs = new System.Text.Json.Nodes.JsonArray();
        foreach (var d in s.Devices)
        {
            var j = new System.Text.Json.Nodes.JsonObject { ["name"] = d.name };
            if (d.ms is double ms) j["ms"] = (int)Math.Round(ms);
            devs.Add(j);
        }
        o["devices"] = devs;
        o["lidAwake"] = KeepAwake.Shared.StatusForPhone();
        s.Link?.SendStatus(o);
    }

    /// Battery percent (null without one) and whether mains power is connected.
    public static (int? battery, bool ac) Power()
    {
        int? bat = null; bool ac = true, sawAc = false;
        try
        {
            foreach (var d in Directory.GetDirectories("/sys/class/power_supply"))
            {
                var type = ReadText(Path.Combine(d, "type"));
                if (type == "Battery" && ReadText(Path.Combine(d, "scope")) != "Device" && int.TryParse(ReadText(Path.Combine(d, "capacity")), out var c))
                {
                    bat = c;
                    if (!sawAc) ac = ReadText(Path.Combine(d, "status")) is "Charging" or "Full" or "Not charging";
                }
                else if (type == "Mains") { sawAc = true; ac = ReadText(Path.Combine(d, "online")) == "1"; }
            }
        }
        catch { }
        return (bat, ac);
    }

    static string ReadText(string f) { try { return File.ReadAllText(f).Trim(); } catch { return null; } }

    static double? CpuTemp()
    {
        try
        {
            foreach (var h in Directory.GetDirectories("/sys/class/hwmon"))
                if (ReadText(Path.Combine(h, "name")) is "k10temp" or "coretemp" or "zenpower" && double.TryParse(ReadText(Path.Combine(h, "temp1_input")), out var v))
                    return v / 1000;
        }
        catch { }
        return null;
    }

    static Sample Read()
    {
        var o = new Sample();
        var (bat, ac) = Power();
        o.Battery = bat; o.Charging = ac;
        try
        {
            var cpu = File.ReadLines("/proc/stat").First().Split(' ', StringSplitOptions.RemoveEmptyEntries).Skip(1).Select(ulong.Parse).ToArray();
            ulong idle = cpu[3] + (cpu.Length > 4 ? cpu[4] : 0), total = (ulong)cpu.Take(8).Sum(x => (decimal)x);
            if (lastTotal > 0 && total > lastTotal) o.Cpu = (int)Math.Round(100.0 * (1 - (double)(idle - lastIdle) / (total - lastTotal)));
            lastIdle = idle; lastTotal = total;
            long memTotal = 0, memAvail = 0;
            foreach (var l in File.ReadLines("/proc/meminfo"))
            {
                if (l.StartsWith("MemTotal:")) memTotal = long.Parse(l.Split(' ', StringSplitOptions.RemoveEmptyEntries)[1]);
                else if (l.StartsWith("MemAvailable:")) memAvail = long.Parse(l.Split(' ', StringSplitOptions.RemoveEmptyEntries)[1]);
            }
            if (memTotal > 0) o.Mem = (int)Math.Round(100.0 * (memTotal - memAvail) / memTotal);
            var up = TimeSpan.FromSeconds(double.Parse(File.ReadAllText("/proc/uptime").Split(' ')[0], System.Globalization.CultureInfo.InvariantCulture));
            o.Uptime = up.TotalDays >= 1 ? tr("{0} d {1} h", (int)up.TotalDays, up.Hours) : tr("{0} h {1} min", up.Hours, up.Minutes);
        }
        catch { }
        return o;
    }

    // ---------- devices to watch ----------

    static bool probing;
    static void Probe()
    {
        var cfg = Store.Shared.DevicesConfig;
        var targets = cfg.Split('\n').Select(l => l.Trim().Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries))
            .Where(p => p.Length >= 2 && p[^1].Contains(':'))
            .Select(p => (name: string.Join(" ", p[..^1]), hp: p[^1])).ToList();
        if (targets.Count == 0) { if (Store.Shared.Devices.Count > 0) { Store.Shared.Devices = new(); Store.Shared.Fire("devices"); } return; }
        if (probing) return;
        probing = true;
        Task.Run(async () =>
        {
            var results = await Task.WhenAll(targets.Select(async t =>
            {
                var i = t.hp.LastIndexOf(':');
                if (!int.TryParse(t.hp[(i + 1)..], out var port)) return (t.name, (double?)null);
                try
                {
                    using var c = new TcpClient();
                    var sw = Stopwatch.StartNew();
                    var task = c.ConnectAsync(t.hp[..i], port);
                    if (await Task.WhenAny(task, Task.Delay(2000)) != task || task.IsFaulted) return (t.name, (double?)null);
                    return (t.name, (double?)sw.Elapsed.TotalMilliseconds);
                }
                catch { return (t.name, (double?)null); }
            }));
            Ui.Post(() => { probing = false; Store.Shared.Devices = results.ToList(); Store.Shared.Fire("devices"); });
        });
    }
}

/// Opt-in: lock this PC when the phone leaves. Only when the link has been gone for the chosen time after having been
/// connected AND nobody touched the keyboard or mouse for that long either.
static class AutoLock
{
    static DateTime? lostAt;
    static bool wasConnected;

    public static void Changed(bool connected)
    {
        if (connected) { wasConnected = true; lostAt = null; }
        else if (wasConnected && lostAt == null) lostAt = DateTime.Now;
    }

    public static void Check()
    {
        var s = Store.Shared;
        if (!s.AutoLock || lostAt is not DateTime lost || s.Connected) return;
        double wait = Math.Max(1, s.AutoLockMinutes) * 60;
        double idle = IdleSeconds();
        if ((DateTime.Now - lost).TotalSeconds < wait || idle < wait) return;
        lostAt = null; wasConnected = false;
        App.Log($"autolock: phone gone {(int)(DateTime.Now - lost).TotalSeconds} s, PC idle {(int)idle} s -> locking");
        LockNow();
    }

    /// Seconds since the last key press or mouse move (Desk.InputWatch reads the input devices).
    public static double IdleSeconds() => Desk.InputWatch.IdleSeconds;

    /// The session's screen locker: hyprlock on Hyprland, else whatever logind's lock signal starts.
    public static void LockNow()
    {
        if (Hypr.Available && Hypr.Has("hyprlock"))
        {
            if (Hypr.Run("pgrep", "-x hyprlock", 2000) is string r && r.Trim() != "") return;
            Hypr.Spawn("hyprlock");
            return;
        }
        Hypr.Run("loginctl", "lock-session", 3000);
    }
}

/// Clipboard both ways, through wl-clipboard (wl-copy / wl-paste: Wayland gives the clipboard only to the app in front,
/// these tools are the standard way round it). Copies on this PC go to the phone by themselves when "Copy to the phone
/// automatically" is on; what came from the phone isn't sent back.
static class ClipboardSync
{
    static string ours;   // hash of what we put on the clipboard last
    static System.Windows.Forms.Timer debounce;
    static Process watch;

    public static void Start()
    {
        debounce = new System.Windows.Forms.Timer { Interval = 300 };
        debounce.Tick += (_, _) => { debounce.Stop(); Send(auto: true); };
        if (!Hypr.Has("wl-paste")) { App.Log("clip: wl-clipboard missing, no automatic clipboard"); return; }
        new Thread(() =>
        {
            while (true)
            {
                try
                {
                    var psi = new ProcessStartInfo("wl-paste", "--watch echo x") { RedirectStandardOutput = true, UseShellExecute = false };
                    watch = Process.Start(psi);
                    bool first = true;
                    while (watch.StandardOutput.ReadLine() != null)
                    {
                        if (first) { first = false; continue; }   // wl-paste reports the current clipboard once at start
                        if (Store.Shared.AutoClipboard) Ui.Post(() => { debounce.Stop(); debounce.Start(); });
                    }
                }
                catch (Exception e) { App.Log("clip watch: " + e.Message); }
                Thread.Sleep(3000);
            }
        }) { IsBackground = true, Name = "clip-watch" }.Start();
    }

    static string Hash(byte[] b) => Convert.ToHexString(SHA1.HashData(b));

    static void Copy(byte[] data, string type)
    {
        try
        {
            var psi = new ProcessStartInfo("wl-copy", "--type " + type) { RedirectStandardInput = true, UseShellExecute = false };
            using var p = Process.Start(psi);
            p.StandardInput.BaseStream.Write(data); p.StandardInput.Close();
            p.WaitForExit(3000);
            ours = Hash(data);
        }
        catch (Exception e) { App.Log("clip: " + e.Message); }
    }

    public static void FromPhone(string text) => Copy(System.Text.Encoding.UTF8.GetBytes(text), "text/plain;charset=utf-8");

    public static void FromPhone(System.Drawing.Image img, string file = null) => Copy(img.Png(), "image/png");

    public static void SendNow() => Send(auto: false);

    static byte[] Paste(string type)
    {
        try
        {
            var psi = new ProcessStartInfo("wl-paste", $"--no-newline --type \"{type}\"") { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false };
            using var p = Process.Start(psi);
            using var ms = new MemoryStream();
            var copy = p.StandardOutput.BaseStream.CopyToAsync(ms);
            if (!p.WaitForExit(3000)) { try { p.Kill(); } catch { } return null; }
            copy.Wait(1000);
            return p.ExitCode == 0 ? ms.ToArray() : null;
        }
        catch { return null; }
    }

    static void Send(bool auto)
    {
        var s = Store.Shared;
        if (!s.Connected) { if (!auto) Banners.Info(tr("The phone isn't linked"), tr("Open PhoneCast on the phone; the link connects by itself.")); return; }
        Task.Run(() =>
        {
            try
            {
                var types = (Hypr.Run("wl-paste", "--list-types", 2000) ?? "").Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
                if (types.Contains("text/uri-list") && !auto)
                {
                    var uris = System.Text.Encoding.UTF8.GetString(Paste("text/uri-list") ?? Array.Empty<byte>());
                    var files = uris.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
                        .Where(u => u.StartsWith("file://")).Select(u => Uri.UnescapeDataString(new Uri(u).LocalPath)).Where(f => File.Exists(f) || Directory.Exists(f)).ToArray();
                    if (files.Length > 0) { Ui.Post(() => s.Link.SendFiles(files)); return; }
                }
                if (types.Contains("text/uri-list") && auto && !types.Any(t => t.StartsWith("text/plain"))) return;   // copying files shouldn't upload them
                var img = types.FirstOrDefault(t => t is "image/png" or "image/jpeg");
                if (img != null && Paste(img) is byte[] ib && ib.Length > 0)
                {
                    if (Hash(ib) == ours) return;
                    Ui.Post(() => s.Link.SendClipImage(new System.Drawing.Image(ib)));
                    return;
                }
                var tb = Paste(types.FirstOrDefault(t => t.StartsWith("text/plain;charset=utf-8")) ?? (types.Contains("UTF8_STRING") ? "UTF8_STRING" : "text/plain"));
                if (tb == null || tb.Length == 0) { if (!auto) Banners.Info(tr("The clipboard is empty"), ""); return; }
                if (Hash(tb) == ours || tb.Length > 1_000_000) return;
                var t = System.Text.Encoding.UTF8.GetString(tb);
                Ui.Post(() =>
                {
                    s.Link.SendClipText(t);
                    if (!auto) Banners.Info(tr("Copied to the phone"), t.Length > 80 ? t[..80] + "…" : t);
                });
            }
            catch (Exception e) { App.Log("clip send: " + e.Message); }
        });
    }
}
