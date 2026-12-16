using System.Drawing;
using System.Drawing.Imaging;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Toolkit.Uwp.Notifications;

namespace PhoneCast;

/// The phone's notifications as real Windows notifications (Action Center, Focus assist, the system's look), with
/// a reply box and Open on phone / Clear buttons. Falls back to PhoneCast's own banners (Banners.cs) when Windows
/// has notifications for the app turned off, or when "Use Windows notifications" is off. Call from any thread.
static class Toasts
{
    public static bool Wanted { get => Settings.Bool("nativeNotifs", true); set => Settings.Set("nativeNotifs", value); }
    static bool? enabled;
    public static bool Active => Wanted && Enabled;
    static bool Enabled
    {
        get
        {
            if (enabled is bool b) return b;
            try { enabled = ToastNotificationManagerCompat.CreateToastNotifier().Setting == Windows.UI.Notifications.NotificationSetting.Enabled; }
            catch (Exception e) { App.Log("toasts: unavailable " + e.Message); enabled = false; }
            App.Log($"toasts: Windows notifications {(enabled == true ? "allowed" : "off")}");
            return enabled.Value;
        }
    }

    public static void Start()
    {
        ToastNotificationManagerCompat.OnActivated += e =>
        {
            var a = ToastArguments.Parse(e.Argument);
            a.TryGetValue("kind", out var kind); a.TryGetValue("action", out var action);
            string reply = e.UserInput.TryGetValue("reply", out var r) ? r as string : null;
            Ui.Post(() =>
            {
                switch (kind)
                {
                    case "phone":
                        if (!a.TryGetValue("key", out var key)) return;
                        var n = Store.Shared.Notifs.FirstOrDefault(x => x.Key == key);
                        if (n == null) { MainForm.Open("notifications"); return; }
                        if (action == "reply" && !string.IsNullOrWhiteSpace(reply)) Store.Shared.ReplyTo(n, reply);
                        else if (action == "clear") Store.Shared.Dismiss(n);
                        else if (action == "open") Store.Shared.Open(n);
                        else MainForm.Open("notifications");   // a click on the notification itself
                        break;
                    case "file":
                        if (a.TryGetValue("path", out var p)) { if (action == "folder") Ui.Reveal(p); else Ui.Shell(p); }
                        break;
                    default: MainForm.Open(null); break;
                }
            });
        };
    }

    static string Tag(string key) => Convert.ToHexString(SHA1.HashData(Encoding.UTF8.GetBytes(key)))[..16];   // tags are limited to 64 chars

    public static void Phone(Store.Notif n, Image icon, bool sound)
    {
        var b = new ToastContentBuilder()
            .AddArgument("kind", "phone").AddArgument("key", n.Key)
            .AddText(string.IsNullOrEmpty(n.Title) ? n.App : n.Title)
            .AddAttributionText(n.App);
        if (!string.IsNullOrEmpty(n.Text)) b.AddText(n.Text);
        if (IconFile(icon, n.Pkg) is string f) b.AddAppLogoOverride(new Uri(f), ToastGenericAppLogoCrop.Default);
        if (n.CanReply)
        {
            b.AddInputTextBox("reply", placeHolderContent: tr("Reply…"));
            b.AddButton(new ToastButton().SetContent(tr("Send")).AddArgument("action", "reply").SetTextBoxId("reply"));
        }
        b.AddButton(new ToastButton().SetContent(tr("Open on phone")).AddArgument("action", "open").SetBackgroundActivation());
        b.AddButton(new ToastButton().SetContent(tr("Clear")).AddArgument("action", "clear").SetBackgroundActivation());
        if (!sound) b.AddAudio(new ToastAudio { Silent = true });
        Show(b, Tag(n.Key), "phone");
    }

    public static void File(string path, string from)
    {
        var b = new ToastContentBuilder().AddArgument("kind", "file").AddArgument("path", path)
            .AddText(Path.GetFileName(path)).AddText(tr("Saved in Downloads\\PhoneCast")).AddAttributionText(from)
            .AddButton(new ToastButton().SetContent(tr("Open")).AddArgument("action", "open"))
            .AddButton(new ToastButton().SetContent(tr("Show in folder")).AddArgument("action", "folder"))
            .AddAudio(new ToastAudio { Silent = true });
        Show(b, Tag(path), "file");
    }

    public static void Info(string title, string text)
    {
        var b = new ToastContentBuilder().AddArgument("kind", "info").AddText(title);
        if (!string.IsNullOrEmpty(text)) b.AddText(text);
        b.AddAudio(new ToastAudio { Silent = true });
        Show(b, Tag(Guid.NewGuid().ToString()), "info");
    }

    static void Show(ToastContentBuilder b, string tag, string group)
    {
        try { b.Show(t => { t.Tag = tag; t.Group = group; }); }
        catch (Exception e) { App.Log("toasts: " + e.Message); enabled = false; }
    }

    /// Cleared on the phone (or here): gone from Action Center too.
    public static void Remove(string key) { try { ToastNotificationManagerCompat.History.Remove(Tag(key), "phone"); } catch { } }
    public static void RemoveAll() { try { ToastNotificationManagerCompat.History.RemoveGroup("phone"); } catch { } }

    static string IconFile(Image icon, string pkg)
    {
        if (icon == null) return null;
        try
        {
            var dir = PhoneProfiles.ScopedDir(Path.Combine(Settings.LogDir, "icons"));   // icons are per phone (same package, other phone's icon)
            Directory.CreateDirectory(dir);
            var f = Path.Combine(dir, string.Concat(pkg.Split(Path.GetInvalidFileNameChars())) + ".png");
            if (!System.IO.File.Exists(f)) lock (icon) icon.Save(f, ImageFormat.Png);
            return f;
        }
        catch { return null; }
    }
}
