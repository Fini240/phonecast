using System.Diagnostics;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;

namespace PhoneCast;

/// Banners are desktop notifications (org.freedesktop.Notifications through notify-send: swaync, mako, dunst,
/// Quickshell, KDE, GNOME…) with buttons: Reply / Open on phone / Clear, Answer / Decline for calls, Open / Show in
/// folder for files. Most daemons have no text field in a notification, so Reply opens a small reply window.
/// Call from any thread.
static class Banners
{
    sealed class Shown { public Process P; public uint Id; }
    static readonly Dictionary<string, Shown> shown = new();
    static readonly object gate = new();
    static readonly bool have = Hypr.Has("notify-send");
    static string iconDir;

    static string AppIcon
    {
        get
        {
            var p = Path.Combine(AppContext.BaseDirectory, "Assets", "icon_on.png");
            return System.IO.File.Exists(p) ? p : "phonecast";
        }
    }

    /// Writes [img] to a cache file for notify-send's -i.
    static string IconFile(System.Drawing.Image img, string key)
    {
        if (img == null) return AppIcon;
        try
        {
            iconDir ??= Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), $"phonecast-{Environment.UserName}-icons", PhoneProfiles.ActiveId)).FullName;
            var f = Path.Combine(iconDir, Convert.ToHexString(System.Security.Cryptography.SHA1.HashData(System.Text.Encoding.UTF8.GetBytes(key)))[..16] + ".png");
            if (!System.IO.File.Exists(f)) System.IO.File.WriteAllBytes(f, img.Png());
            return f;
        }
        catch { return AppIcon; }
    }

    /// Shows one notification; [actions] (key, label) come back through [onAction] ("default" = clicked on the body).
    static void Notify(string key, string app, string title, string body, string icon, (string key, string label)[] actions,
        Action<string> onAction, bool sticky = false, bool critical = false, bool sound = false, int seconds = 0)
    {
        if (!have) { App.Log($"banner (no notify-send): {title} · {body}"); return; }
        if (key != null) Remove(key, keepPhone: true);
        var args = new List<string> { "-a", app ?? "PhoneCast", "-i", icon ?? AppIcon, "-p" };
        if (actions.Length > 0) args.Add("-w");
        foreach (var (k, l) in actions) args.Add($"--action={k}={l}");
        if (critical) args.AddRange(new[] { "-u", "critical" });
        if (sticky) args.AddRange(new[] { "-t", "0" });
        else if (seconds > 0) args.AddRange(new[] { "-t", (seconds * 1000).ToString() });
        if (sound && Store.Shared.NotifSound) args.AddRange(new[] { "-h", "string:sound-name:message-new-instant" });
        args.AddRange(new[] { "-h", "string:desktop-entry:phonecast" });
        args.Add("--"); args.Add(Trim(title, 200)); args.Add(Trim(body, 600));
        try
        {
            var psi = new ProcessStartInfo("notify-send") { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false };
            foreach (var a in args) psi.ArgumentList.Add(a);
            var p = Process.Start(psi);
            var s = new Shown { P = p };
            if (key != null) lock (gate) shown[key] = s;
            new Thread(() =>
            {
                try
                {
                    var first = p.StandardOutput.ReadLine();
                    if (uint.TryParse(first?.Trim(), out var id)) s.Id = id;
                    var act = p.StandardOutput.ReadLine()?.Trim();
                    p.WaitForExit();
                    if (key != null) lock (gate) { if (shown.GetValueOrDefault(key) == s) shown.Remove(key); }
                    if (!string.IsNullOrEmpty(act)) Ui.Post(() => onAction?.Invoke(act));
                }
                catch { }
            }) { IsBackground = true, Name = "banner" }.Start();
        }
        catch (Exception e) { App.Log("banner: " + e.Message); }
    }

    static string Trim(string s, int n) { s ??= ""; return s.Length > n ? s[..n] + "…" : s; }

    // ---------- the calls the rest of PhoneCast makes ----------

    public static void Show(Store.Notif n, System.Drawing.Image icon)
    {
        var acts = new List<(string, string)> { ("default", tr("Open")) };
        if (n.CanReply) acts.Add(("reply", tr("Reply")));
        acts.Add(("open", tr("Open on phone")));
        acts.Add(("clear", tr("Clear")));
        Notify(n.Key, n.App, n.Title, n.Text, IconFile(icon, n.Pkg), acts.ToArray(), a =>
        {
            switch (a)
            {
                case "default": MainForm.Open("notifications"); break;
                case "reply": ReplyWindow.Show(n); break;
                case "open": Store.Shared.Open(n); break;
                case "clear": Store.Shared.Dismiss(n); break;
            }
        }, sound: true);
    }

    public static void ShowCall(Dictionary<string, string> c)
    {
        var who = c.GetValueOrDefault("name") is string nm && nm != "" ? nm : c.GetValueOrDefault("number") ?? tr("Unknown");
        bool ringing = c.GetValueOrDefault("state") == "ringing";
        var acts = ringing ? new[] { ("answer", tr("Answer")), ("decline", tr("Decline")) } : new[] { ("decline", tr("End")) };
        Notify("call", tr("Phone call"), ringing ? tr("{0} is calling", who) : tr("On a call with {0}", who),
            ringing ? tr("Answer here; you talk on the phone or its headset.") : "", "call-start", acts, a =>
            {
                if (a == "answer") Store.Shared.Answer();
                else if (a == "decline") Store.Shared.HangUp();
                else MainForm.Open("calls");
            }, sticky: true, critical: ringing, sound: ringing);
    }

    public static void EndCall() => Remove("call");

    public static void File(string path, string from) =>
        Notify("file:" + path, from, System.IO.Path.GetFileName(path), tr("Saved in Downloads/PhoneCast"), "folder-download",
            new[] { ("default", tr("Open")), ("open", tr("Open")), ("reveal", tr("Show in folder")) },
            a => { if (a == "reveal") Ui.Reveal(path); else Ui.Shell(path); });

    public static void Info(string title, string text, Action click = null) =>
        Notify(null, "PhoneCast", title, text ?? "", AppIcon, click == null ? Array.Empty<(string, string)>() : new[] { ("default", tr("Open")) },
            _ => click?.Invoke(), seconds: 5);

    public static void Remove(string key) => Remove(key, keepPhone: false);

    static void Remove(string key, bool keepPhone)
    {
        Shown s;
        lock (gate) { if (!shown.Remove(key, out s)) return; }
        Close(s);
    }

    public static void RemoveAll()
    {
        List<Shown> all;
        lock (gate) { all = shown.Where(kv => kv.Key != "call").Select(kv => kv.Value).ToList(); foreach (var k in shown.Keys.Where(k => k != "call").ToList()) shown.Remove(k); }
        foreach (var s in all) Close(s);
    }

    static void Close(Shown s)
    {
        if (s.Id != 0)
            Hypr.Spawn("gdbus", $"call --session --dest org.freedesktop.Notifications --object-path /org/freedesktop/Notifications --method org.freedesktop.Notifications.CloseNotification {s.Id}");
        try { if (!s.P.HasExited) s.P.Kill(); } catch { }
    }
}

/// Settings toggle kept for the shared code: desktop notifications are the only banners on Linux.
static class Toasts
{
    public static bool Wanted { get => true; set { } }
}

/// The reply box for a notification (the daemon's own banner has no text field).
sealed class ReplyWindow : Window
{
    public static void Show(Store.Notif n)
    {
        var w = new ReplyWindow(n);
        w.Show();
        w.Activate();
    }

    ReplyWindow(Store.Notif n)
    {
        Title = tr("Reply to {0}", n.Title);
        Width = 440; SizeToContent = SizeToContent.Height; CanResize = false;
        Background = Ui.B(Ui.CardBg);
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        Topmost = true;
        Tray.SetFormIcon(this);
        var box = Ui.Input(tr("Reply…"), multiline: true);
        box.Height = 80; box.Margin = new Thickness(0, 8);
        void Send()
        {
            var t = (box.Text ?? "").Trim();
            if (t == "") return;
            Store.Shared.ReplyTo(n, t);
            Banners.Info(tr("Reply sent"), n.Title);
            Close();
        }
        box.KeyDown += (_, e) =>
        {
            if (e.Key == Key.Enter && (e.KeyModifiers & KeyModifiers.Shift) == 0) { e.Handled = true; Send(); }
            if (e.Key == Key.Escape) Close();
        };
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
        buttons.Children.Add(Ui.Button(tr("Cancel"), Close));
        buttons.Children.Add(Ui.Button(tr("Send"), Send, primary: true));
        Content = new StackPanel
        {
            Margin = new Thickness(16, 12),
            Children =
            {
                Ui.Label(n.App, Ui.Small, Ui.Sub), Ui.Label(n.Title, Ui.Body, null, 400, bold: true),
                Ui.Label(n.Text.Length > 300 ? n.Text[..300] + "…" : n.Text, Ui.Body, Ui.Sub, 400), box, buttons,
            },
        };
        Opened += (_, _) => box.Focus();
    }
}
