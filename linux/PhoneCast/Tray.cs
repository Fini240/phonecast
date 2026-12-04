using System.Text.Json.Nodes;
using Avalonia.Controls;
using Avalonia.Media.Imaging;
using Avalonia.Platform;

namespace PhoneCast;

/// The tray icon (StatusNotifierItem: Waybar, Quickshell, KDE, GNOME with the AppIndicator extension): click opens
/// PhoneCast, the menu has the everyday actions. UI thread.
static class Tray
{
    static TrayIcon icon;
    static WindowIcon on, off, winOn, winOff;
    static NativeMenu menu;
    static string lastKey;

    static WindowIcon Load(string name)
    {
        try
        {
            var p = Path.Combine(AppContext.BaseDirectory, "Assets", name);
            if (File.Exists(p)) return new WindowIcon(p);
            return new WindowIcon(AssetLoader.Open(new Uri($"avares://phonecast/Assets/{name}")));
        }
        catch { return null; }
    }

    public static void Start()
    {
        on ??= Load("tray_on.png"); off ??= Load("tray_off.png");
        menu = new NativeMenu();
        icon = new TrayIcon { Icon = off, ToolTipText = "PhoneCast", Menu = menu, IsVisible = true };
        icon.Clicked += (_, _) => MainForm.Open();
        TrayIcon.SetIcons(Ui.AvApp, new TrayIcons { icon });
        menu.Opening += (_, _) => Build();
        Build();
        Update();
    }

    public static void SetFormIcon(Window w)
    {
        winOn ??= Load("icon_on.png"); winOff ??= Load("icon_off.png");
        var i = Store.Shared.Connected ? winOn : winOff;
        if (i != null) w.Icon = i;
    }

    public static void Update()
    {
        if (!Ui.OnUiThread) { Ui.Post(Update); return; }
        if (icon == null) return;
        var s = Store.Shared;
        icon.Icon = s.Connected ? on : off;
        var t = s.Connected ? tr("PhoneCast — linked with {0}", s.PhoneName) : tr("PhoneCast — phone not linked");
        if (KeepAwake.Shared.On) t = "☕ " + t;
        if (s.Media != null) t += $"\n♪ {(string)s.Media["title"]}";
        icon.ToolTipText = t;
        if (MainForm.Instance != null) SetFormIcon(MainForm.Instance);
        // some hosts never send "menu opening": rebuild when what it shows changed
        var key = $"{s.Connected}|{s.PhoneName}|{s.PhoneSummary}|{s.Media?["title"]}|{s.Media?["playing"]}|{s.Notifs.Count}|{s.Ringing}|{s.PhoneDnd}|{s.MuteAll}|{KeepAwake.Shared.Summary}|{Desk.Shared.State}|{s.PhoneWeb?.Url}|{s.Link?.MirrorConnected}";
        if (key != lastKey) { lastKey = key; Build(); }
    }

    static NativeMenuItem Item(string text, Action a, bool enabled = true)
    {
        var i = new NativeMenuItem(text) { IsEnabled = enabled };
        if (a != null) i.Click += (_, _) => { try { a(); } catch (Exception e) { App.Log("tray: " + e); } };
        return i;
    }

    static NativeMenuItem Check(string text, bool on, Action a, bool enabled = true)
    {
        var i = Item(text, a, enabled);
        i.ToggleType = NativeMenuItemToggleType.CheckBox;
        i.IsChecked = on;
        return i;
    }

    static void Build()
    {
        if (menu == null) return;
        var s = Store.Shared;
        var m = menu.Items;
        m.Clear();
        m.Add(Item(s.Connected ? tr("Linked with {0}", s.PhoneName) + (s.PhoneSummary != "" ? " · " + s.PhoneSummary : "") : tr("Phone not linked"), null, false));
        m.Add(Item(tr("Open PhoneCast"), () => MainForm.Open()));
        m.Add(Item(tr("Set up a phone…"), () => SetupForm.ShowIt()));
        m.Add(Item(tr("Show the tour"), () => Tour.Start()));
        m.Add(Item(tr("Mirror"), () => s.Link.Mirror(), s.Connected || s.Link?.MirrorConnected == true));
        if (s.PhoneWeb is Store.PhoneWebInfo w)
            m.Add(Item(tr("Open on PC: {0}", w.Short.Length > 50 ? w.Short[..50] + "…" : w.Short), () => s.OpenPhoneWeb()));
        m.Add(Item(tr("Phone in Files"), () => PhoneDrive.Open(), s.Connected));
        m.Add(Item(tr("Browser tab to the phone"), () =>
        {
            var url = BrowserTab.Current();
            if (url == null) Banners.Info(tr("No browser tab found"), tr("Open the page in Chrome, Brave, Firefox, Zen or another browser on the PC first."));
            else s.Link.Request("url.open", new JsonObject { ["url"] = url }, r => { if (!r.Ok) Banners.Info(tr("Couldn't open it on the phone"), r.Error); });
        }, s.Connected));
        m.Add(new NativeMenuItemSeparator());
        if (s.Media is JsonObject media)
        {
            bool playing = (bool?)media["playing"] ?? false;
            m.Add(Item($"♪ {(string)media["title"]} — {(string)media["artist"]}", null, false));
            m.Add(Item(playing ? tr("Pause") : tr("Play"), () => s.MediaCmd("toggle")));
            m.Add(Item(tr("Next"), () => s.MediaCmd("next")));
            m.Add(Item(tr("Previous"), () => s.MediaCmd("prev")));
            m.Add(new NativeMenuItemSeparator());
        }
        var nm = Item(tr("Notifications ({0})", s.Notifs.Count), null, s.Notifs.Count > 0);
        if (s.Notifs.Count > 0)
        {
            nm.Menu = new NativeMenu();
            foreach (var n in s.Notifs.Take(15))
            {
                var label = $"{n.App}: {n.Title}";
                nm.Menu.Items.Add(Item(label.Length > 60 ? label[..60] + "…" : label, () => MainForm.Open("notifications")));
            }
        }
        m.Add(nm);
        m.Add(Item(tr("Send clipboard to the phone"), ClipboardSync.SendNow, s.Connected));
        m.Add(Item(tr("Send files to the phone…"), async () =>
        {
            var f = await MainForm.PickFiles(tr("Send files to the phone"));
            if (f != null) s.Link.SendFiles(f);
        }, s.Connected));
        m.Add(Item(s.Ringing ? tr("Stop ringing the phone") : tr("Ring the phone"), () => s.Ring(!s.Ringing), s.Connected));
        m.Add(Check(tr("Do Not Disturb on the phone"), s.PhoneDnd, () => s.SetPhoneDnd(!s.PhoneDnd), s.Connected));
        if (Desk.Shared.State != Desk.St.Off) m.Add(Item(tr("Keyboard & mouse: {0}", Desk.Shared.Summary), null, false));
        m.Add(StayAwakeMenu());
        m.Add(Check(tr("Mute banners"), s.MuteAll, () => s.MuteAll = !s.MuteAll));
        m.Add(new NativeMenuItemSeparator());
        m.Add(Item(tr("Quit PhoneCast"), () => s.Link.Quit()));
    }

    static NativeMenuItem StayAwakeMenu()
    {
        var k = KeepAwake.Shared;
        var sa = Item(k.On ? tr("Stay awake: {0}", k.Summary) : tr("Stay awake"), null);
        sa.Menu = new NativeMenu();
        foreach (var (label, min) in new[] { (tr("1 hour"), 60), (tr("2 hours"), 120), (tr("8 hours"), 480), (tr("Until I turn it off"), 0) })
            sa.Menu.Items.Add(Item(label, () => k.Enable(min)));
        sa.Menu.Items.Add(new NativeMenuItemSeparator());
        sa.Menu.Items.Add(Item(tr("Off"), () => k.Disable(null), k.On));
        return sa;
    }

    public static void Stop()
    {
        if (icon == null) return;
        icon.IsVisible = false;
        icon.Dispose();
        icon = null;
    }
}
