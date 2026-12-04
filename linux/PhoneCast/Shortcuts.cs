using System.Diagnostics;

namespace PhoneCast;

/// The Linux side of the Mac's "Shortcuts as buttons on the phone": every executable file in
/// ~/.config/phonecast/shortcuts is a button on the phone's PC tab; tapping it runs the file here (in the background,
/// in the desktop session, so it may open windows, call hyprctl, notify-send…).
static class Shortcuts
{
    public static string Folder()
    {
        var cfg = Environment.GetEnvironmentVariable("XDG_CONFIG_HOME") is { Length: > 0 } x ? x : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".config");
        var d = Path.Combine(cfg, "phonecast", "shortcuts");
        Directory.CreateDirectory(d);
        return d;
    }

    static List<string> cache = new();
    static DateTime cachedAt;

    /// Button labels: the file names without extension, sorted.
    public static List<string> List()
    {
        if ((DateTime.UtcNow - cachedAt).TotalSeconds < 10) return cache;
        cachedAt = DateTime.UtcNow;
        try
        {
            cache = Files().Select(f => Path.GetFileNameWithoutExtension(f)).Distinct().OrderBy(n => n, StringComparer.CurrentCultureIgnoreCase).Take(40).ToList();
        }
        catch { cache = new(); }
        return cache;
    }

    static IEnumerable<string> Files() => Directory.GetFiles(Folder())
        .Where(f => !Path.GetFileName(f).StartsWith('.') && (File.GetUnixFileMode(f) & (UnixFileMode.UserExecute | UnixFileMode.GroupExecute | UnixFileMode.OtherExecute)) != 0);

    public static void Run(string name)
    {
        var f = Files().FirstOrDefault(p => Path.GetFileNameWithoutExtension(p) == name);
        if (f == null) { App.Log("shortcut not found: " + name); Banners.Info(tr("Shortcut not found"), name); return; }
        try
        {
            var psi = new ProcessStartInfo(f) { UseShellExecute = false, WorkingDirectory = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), RedirectStandardError = true, RedirectStandardOutput = true };
            var p = Process.Start(psi);
            App.Log("shortcut: " + name);
            Task.Run(() =>
            {
                var err = p.StandardError.ReadToEnd();
                p.StandardOutput.ReadToEnd();
                p.WaitForExit();
                if (p.ExitCode != 0) Banners.Info(tr("Shortcut failed"), name + (err.Trim() != "" ? ": " + err.Trim().Split('\n').Last() : ""));
            });
        }
        catch (Exception e) { Banners.Info(tr("Shortcut failed"), name + ": " + e.Message); }
    }

    /// Two small examples so the folder isn't empty.
    public static void AddExample()
    {
        var d = Folder();
        void Write(string file, string body)
        {
            var p = Path.Combine(d, file);
            if (File.Exists(p)) return;
            File.WriteAllText(p, body);
            File.SetUnixFileMode(p, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute | UnixFileMode.GroupRead | UnixFileMode.OtherRead);
        }
        Write("Next workspace.sh", "#!/bin/sh\n# PhoneCast shortcut: switch Hyprland to the next workspace\nhyprctl dispatch \'hl.dsp.focus({ workspace = \"e+1\" })\' 2>/dev/null | grep -q error && hyprctl dispatch workspace e+1\n");
        Write("Night light.sh", "#!/bin/sh\n# PhoneCast shortcut: toggle a warm screen (needs hyprsunset)\nif pgrep -x hyprsunset >/dev/null; then pkill -x hyprsunset; else setsid hyprsunset -t 4000 >/dev/null 2>&1 & fi\n");
        cachedAt = default;
    }
}
