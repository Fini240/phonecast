namespace PhoneCast;

static class Program
{
    [System.Runtime.InteropServices.DllImport("libc", EntryPoint = "setenv")] static extern int setenv(string name, string value, int overwrite);
    /// .NET keeps its own copy of the environment: native libraries (X11, SDL) only see what setenv() wrote.
    static void SetEnv(string k, string v) { Environment.SetEnvironmentVariable(k, v); try { setenv(k, v, 1); } catch { } }

    static void Main()
    {
        // test switches can also come from a file next to the binary (PHONECAST_TEST_HOST=…, one per line)
        var envFile = Path.Combine(AppContext.BaseDirectory, "PhoneCast.test.env");
        if (File.Exists(envFile))
            foreach (var line in File.ReadAllLines(envFile))
                if (line.Split('=', 2) is { Length: 2 } kv && kv[0].Trim() != "") Environment.SetEnvironmentVariable(kv[0].Trim(), kv[1].Trim());
        // the window toolkit talks X11 (XWayland under Hyprland): started without DISPLAY (a systemd unit, ssh), find it
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("DISPLAY")) && Directory.Exists("/tmp/.X11-unix"))
            if (Directory.GetFiles("/tmp/.X11-unix", "X*").Select(Path.GetFileName).Where(f => f.Length > 1 && f[1..].All(char.IsDigit)).OrderBy(f => f.Length).ThenBy(f => f).FirstOrDefault() is string x)
                SetEnv("DISPLAY", ":" + x[1..]);
        AppDomain.CurrentDomain.UnhandledException += (_, e) => App.Log("CRASH: " + e.ExceptionObject);
        var args = Environment.GetCommandLineArgs().Skip(1).ToArray();
        if (args.Contains("--version")) { Console.WriteLine(App.Version); return; }
        if (args.Contains("--agents-selftest")) { AgentSelfTest.Run(args); return; }
        App.StartInTray = args.Contains("--tray") || args.Contains("--send");
        PhoneProfiles.WaitForPredecessor(args);   // relaunched for another phone: wait until the old PhoneCast is gone
        if (!Single.Claim(args)) return;    // PhoneCast already runs: it got the files / shows its window
        App.StartArgs = args;
        DesktopEntry.Install();
        try { new App().Run(); }
        catch (Exception e)
        {
            App.Log("CRASH: " + e);
            Console.Error.WriteLine("PhoneCast crashed: " + e);
            Hypr.Run("notify-send", $"-a PhoneCast \"PhoneCast crashed\" \"{e.Message.Replace("\"", "'")}\"");
        }
    }
}

/// The app's .desktop file and icon in ~/.local/share, so launchers (rofi, fuzzel, walker…) list PhoneCast, the
/// notification daemon shows its icon, and file managers offer "Open with PhoneCast" (sends files to the phone).
static class DesktopEntry
{
    public static void Install()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (exe == null || exe.EndsWith("/dotnet")) return;
            var share = Environment.GetEnvironmentVariable("XDG_DATA_HOME") is { Length: > 0 } x ? x : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".local", "share");
            var apps = Path.Combine(share, "applications");
            var icons = Path.Combine(share, "icons", "hicolor", "256x256", "apps");
            Directory.CreateDirectory(apps); Directory.CreateDirectory(icons);
            var src = Path.Combine(AppContext.BaseDirectory, "Assets", "icon_on.png");
            var icon = Path.Combine(icons, "phonecast.png");
            if (File.Exists(src) && (!File.Exists(icon) || new FileInfo(icon).Length != new FileInfo(src).Length)) File.Copy(src, icon, true);
            var desktop = Path.Combine(apps, "phonecast.desktop");
            var text = "[Desktop Entry]\nType=Application\nName=PhoneCast\nGenericName=Phone on this PC\n" +
                       "Comment=Your Android phone on this PC: screen, notifications, messages, calls, files\n" +
                       $"Exec=\"{exe}\" %F\nIcon=phonecast\nTerminal=false\nCategories=Utility;Network;\nStartupWMClass=phonecast\n" +
                       "Keywords=phone;android;mirror;sms;notifications;\n";
            if (!File.Exists(desktop) || File.ReadAllText(desktop) != text)
            {
                File.WriteAllText(desktop, text);
                Hypr.Spawn("update-desktop-database", apps);
            }
        }
        catch (Exception e) { App.Log("desktop entry: " + e.Message); }
    }
}
