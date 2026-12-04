using System.Diagnostics;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// The desktop PhoneCast runs on. On Hyprland it talks to the compositor's IPC socket (monitors, cursor position,
/// moving the cursor, the active window); elsewhere those parts fall back to what Wayland/X11 let any app do.
static class Hypr
{
    static readonly string Sig = Environment.GetEnvironmentVariable("HYPRLAND_INSTANCE_SIGNATURE");
    static readonly string Runtime = Environment.GetEnvironmentVariable("XDG_RUNTIME_DIR") ?? $"/run/user/{LNative.getuid()}";
    static string SocketPath => Path.Combine(Runtime, "hypr", Sig ?? "", ".socket.sock");
    public static bool Available => !string.IsNullOrEmpty(Sig) && File.Exists(SocketPath);
    public static string DesktopName => Available ? "Hyprland" : Environment.GetEnvironmentVariable("XDG_CURRENT_DESKTOP") ?? "Linux";

    /// One IPC request ("j/monitors", "cursorpos", "dispatch movecursor 10 10"), the reply as text; null on failure.
    public static string Request(string cmd, int timeoutMs = 500)
    {
        if (!Available) return null;
        try
        {
            using var s = new Socket(AddressFamily.Unix, SocketType.Stream, ProtocolType.Unspecified);
            s.ReceiveTimeout = timeoutMs; s.SendTimeout = timeoutMs;
            s.Connect(new UnixDomainSocketEndPoint(SocketPath));
            s.Send(Encoding.UTF8.GetBytes(cmd));
            var buf = new byte[65536]; var ms = new MemoryStream();
            int n;
            while ((n = s.Receive(buf)) > 0) ms.Write(buf, 0, n);
            return Encoding.UTF8.GetString(ms.ToArray());
        }
        catch { return null; }
    }

    public sealed record Monitor(string Name, int X, int Y, int W, int H, double Scale, bool Focused)
    {
        public System.Drawing.Rectangle Rect => new(X, Y, W, H);
        /// Size in pixels (the logical size times the scale).
        public int PixelW => (int)Math.Round(W * Scale);
        public int PixelH => (int)Math.Round(H * Scale);
    }

    static Monitor[] cached; static double cachedAt;
    /// Monitors in the compositor's layout (logical coordinates).
    public static Monitor[] Monitors(bool fresh = false)
    {
        double now = Stopwatch.GetTimestamp() / (double)Stopwatch.Frequency;
        if (!fresh && cached != null && now - cachedAt < 2) return cached;
        var list = new List<Monitor>();
        try
        {
            if (Request("j/monitors") is string j && JsonNode.Parse(j) is JsonArray a)
                foreach (var m in a.OfType<JsonObject>())
                {
                    double sc = (double?)m["scale"] ?? 1;
                    int tr = (int?)m["transform"] ?? 0;
                    int pw = (int?)m["width"] ?? 0, ph = (int?)m["height"] ?? 0;
                    if (tr % 2 == 1) (pw, ph) = (ph, pw);
                    list.Add(new Monitor((string)m["name"], (int?)m["x"] ?? 0, (int?)m["y"] ?? 0,
                        (int)Math.Round(pw / sc), (int)Math.Round(ph / sc), sc, (bool?)m["focused"] ?? false));
                }
        }
        catch (Exception e) { App.Log("hypr: monitors " + e.Message); }
        if (list.Count == 0) list.Add(new Monitor("screen", 0, 0, 1920, 1080, 1, true));
        cached = list.ToArray(); cachedAt = now;
        return cached;
    }

    public static Monitor Focused => Monitors().FirstOrDefault(m => m.Focused) ?? Monitors()[0];
    public static Monitor ByName(string n) => Monitors().FirstOrDefault(m => m.Name == n);

    /// The bounding box of every monitor.
    public static System.Drawing.Rectangle Desktop() =>
        Monitors().Select(m => m.Rect).Aggregate(System.Drawing.Rectangle.Union);

    /// The pointer in layout coordinates.
    public static System.Drawing.Point? Cursor()
    {
        var r = Request("cursorpos", 200);
        if (r == null) return null;
        var p = r.Split(',', StringSplitOptions.TrimEntries);
        return p.Length == 2 && int.TryParse(p[0], out var x) && int.TryParse(p[1], out var y) ? new System.Drawing.Point(x, y) : null;
    }

    public static void MoveCursor(int x, int y) => Dispatch($"movecursor {x} {y}", $"hl.dsp.cursor.move({{ x = {x}, y = {y} }})", 200);

    static bool? lua;
    /// Hyprland 0.57+ takes Lua dispatchers (hl.dsp.…); older versions the classic "dispatch name args". Learn once which.
    public static string Dispatch(string classic, string luaCode, int timeoutMs = 1000)
    {
        if (lua != false)
        {
            var r = Request("dispatch " + luaCode, timeoutMs);
            if (r != null && !r.Contains("error")) { lua = true; return r; }
            if (lua == true) return r;
        }
        var c = Request("dispatch " + classic, timeoutMs);
        if (c != null && c.Trim() == "ok") lua = false;
        return c;
    }

    /// The focused window: (class, title, pid).
    public static (string cls, string title, int pid)? ActiveWindow()
    {
        try
        {
            if (Request("j/activewindow") is string j && JsonNode.Parse(j) is JsonObject o && o["class"] != null)
                return ((string)o["class"], (string)o["title"], (int?)o["pid"] ?? 0);
        }
        catch { }
        return null;
    }

    /// The keyboard layout the compositor uses ("de", "us"...), for typing shortcuts on the right keys.
    public static (string layout, string variant) KeyboardLayout()
    {
        string Opt(string name)
        {
            try { if (Request("j/getoption " + name) is string j && JsonNode.Parse(j) is JsonObject o) return ((string)o["str"])?.Trim(); } catch { }
            return null;
        }
        var l = Opt("input:kb_layout");
        var v = Opt("input:kb_variant");
        if (string.IsNullOrEmpty(l) || l == "[[EMPTY]]") l = Environment.GetEnvironmentVariable("XKB_DEFAULT_LAYOUT") ?? "us";
        if (v == "[[EMPTY]]") v = "";
        return (l.Split(',')[0], (v ?? "").Split(',')[0]);
    }

    /// Runs a program and returns its output (null on failure).
    public static string Run(string exe, string args, int timeoutMs = 5000, string stdin = null)
    {
        try
        {
            var psi = new ProcessStartInfo(exe, args) { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false, RedirectStandardInput = stdin != null };
            using var p = Process.Start(psi);
            if (stdin != null) { p.StandardInput.Write(stdin); p.StandardInput.Close(); }
            var o = p.StandardOutput.ReadToEndAsync();
            if (!p.WaitForExit(timeoutMs)) { try { p.Kill(true); } catch { } return null; }
            return o.Result;
        }
        catch { return null; }
    }

    public static bool Has(string tool) =>
        (Environment.GetEnvironmentVariable("PATH") ?? "/usr/bin").Split(':').Any(d => File.Exists(Path.Combine(d, tool)));

    /// Starts a program and forgets it.
    public static void Spawn(string exe, params string[] args)
    {
        try
        {
            var psi = new ProcessStartInfo(exe) { UseShellExecute = false };
            foreach (var a in args) psi.ArgumentList.Add(a);
            Process.Start(psi);
        }
        catch (Exception e) { App.Log($"spawn {exe}: {e.Message}"); }
    }

    /// Floating windows for the mirror (phone-shaped) and PhoneCast's small windows (setup, reply, dialogs), which
    /// Hyprland would otherwise tile. The rule syntax changed between Hyprland versions: try the forms in turn.
    public static void WindowRules()
    {
        if (!Available) return;
        // Lua config (Hyprland 0.57+)
        var r = Request("eval hl.window_rule({ name = \"phonecast-mirror\", match = { class = \"^(phonecast-mirror)$\" }, float = true }) " +
                        "hl.window_rule({ name = \"phonecast-dialogs\", match = { class = \"^(phonecast)$\", title = \"^(Set up PhoneCast|Reply to .*|Pair this PC.*|Connect to your phone|Update PhoneCast|New message|Export key map|Import key map)$\" }, float = true, center = true })")?.Trim();
        if (r == "ok") { App.Log("hyprland rules: lua"); return; }
        // older hyprlang config
        foreach (var form in new[] { "keyword windowrulev2 float, class:^(phonecast-mirror)$", "keyword windowrule float, class:^(phonecast-mirror)$" })
            if (Request(form)?.Trim() == "ok") { App.Log("hyprland rules: " + form); Request("keyword windowrulev2 float, class:^(phonecast)$, title:^(Set up PhoneCast|Reply to .*|Pair this PC.*|Connect to your phone|Update PhoneCast|New message)$"); return; }
        App.Log("hyprland rules: couldn't add (" + r + ")");
    }
}
