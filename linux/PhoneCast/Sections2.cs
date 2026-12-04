using System.Text.Json.Nodes;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;
using R = System.Drawing.Rectangle;

namespace PhoneCast;

sealed class ContactsSection : Section
{
    readonly RowList list = new();
    readonly TextBox search = Ui.Input(tr("Search"));

    public ContactsSection()
    {
        search.Width = 220;
        search.TextChanged += (_, _) => Refresh2();
        Header(tr("Contacts"), search, Ui.Button(tr("Refresh"), () => S.LoadContacts()));
        AddHost();
        list.Activated += r => { if (First((JsonObject)r.Tag) is string n) S.Dial(n); };
        list.Menu += r =>
        {
            var o = (JsonObject)r.Tag;
            var items = new List<(string, Action)>();
            if (o["numbers"] is JsonArray nums)
                foreach (var n in nums.OfType<JsonObject>())
                {
                    var num = (string)n["n"]; var label = (string)n["label"];
                    var suffix = string.IsNullOrEmpty(label) ? num : $"{num} ({label})";
                    if (items.Count > 0) items.Add(("-", null));
                    items.Add((tr("Call {0}", suffix), () => S.Dial(num)));
                    items.Add((tr("Text {0}", suffix), () => MessagesSection.ComposeTo(num)));
                    items.Add((tr("Copy {0}", num), () => PcClip.Set(num)));
                }
            return items.Count == 0 ? null : Ui.Menu(items.ToArray());
        };
    }

    static string First(JsonObject c) => (c["numbers"] as JsonArray)?.OfType<JsonObject>().Select(n => (string)n["n"]).FirstOrDefault();

    public override void Shown() { Refresh2(); if (S.Connected && S.Contacts.Count == 0) S.LoadContacts(); }
    public override void Changed(string what) { if (what is "contacts" or "status") Refresh2(); }

    void Refresh2()
    {
        var state = S.Contacts.Count == 0 ? StateFor("contacts", "contacts", "contacts") : null;
        if (state == null && S.Contacts.Count == 0) state = Ui.Placeholder(Glyph.Contact, S.Loading.Contains("contacts") ? tr("Loading…") : tr("No contacts"), "");
        if (state != null) { Host.Content = state; return; }
        var q = (search.Text ?? "").Trim().ToLowerInvariant();
        list.SetRows(S.Contacts.Where(c => q == "" || ((string)c["name"] ?? "").ToLowerInvariant().Contains(q)
                || (c["numbers"] as JsonArray)?.OfType<JsonObject>().Any(n => ((string)n["n"] ?? "").Replace(" ", "").Contains(q.Replace(" ", ""))) == true)
            .Select((c, i) => new Row
            {
                Key = i + (string)c["name"], Glyph = Glyph.Contact, Title = (string)c["name"],
                Sub = string.Join("  ·  ", (c["numbers"] as JsonArray)?.OfType<JsonObject>().Select(n => (string)n["n"] + (string.IsNullOrEmpty((string)n["label"]) ? "" : $" ({(string)n["label"]})")) ?? Array.Empty<string>()),
                Tag = c,
            }));
        Host.Content = list;
    }
}

// =====================================================================

sealed class PhotosSection : Section
{
    readonly WrapPanel grid = new() { Orientation = Orientation.Horizontal };
    readonly ScrollViewer scroll;
    readonly TextBlock count = Ui.Label("", Ui.Body, Ui.Sub);
    readonly Button save;
    readonly HashSet<string> selected = new();
    readonly Dictionary<string, Border> tiles = new();
    int shownCount = -1;

    public PhotosSection()
    {
        count.Margin = new Thickness(0, 0, 12, 0);
        save = Ui.Button(tr("Save to Downloads"), Save, primary: true);
        Header(tr("Photos"), count, save, Ui.Button(tr("Refresh"), () => { shownCount = -1; S.LoadPhotos(); }));
        scroll = new ScrollViewer { Content = grid };
        scroll.ScrollChanged += (_, _) =>
        {
            // near the bottom: the next page
            if (!S.PhotosDone && !S.Loading.Contains("photos") && scroll.Offset.Y + scroll.Viewport.Height > scroll.Extent.Height - 300 && S.Photos.Count > 0) S.LoadPhotos(more: true);
        };
        AddHost();
    }

    public override void Shown() { Refresh2(); if (S.Connected && S.Photos.Count == 0) S.LoadPhotos(); }
    public override void Changed(string what) { if (what is "photos" or "status") Refresh2(); }

    void Refresh2()
    {
        count.Text = S.Photos.Count == 0 ? "" : tr("{0} photos and videos", S.Photos.Count) + (S.PhotosDone ? "" : "+");
        save.Content = selected.Count > 0 ? tr("Save {0} to Downloads", selected.Count) : tr("Save to Downloads");
        save.IsEnabled = selected.Count > 0;
        var state = S.Photos.Count == 0 ? StateFor("photos", "photos", "photos and videos") : null;
        if (state == null && S.Photos.Count == 0) state = Ui.Placeholder(Glyph.Photo, S.Loading.Contains("photos") ? tr("Loading…") : tr("No photos"), "");
        if (state != null) { Host.Content = state; shownCount = -1; return; }
        Host.Content = scroll;
        if (shownCount < 0 || shownCount > S.Photos.Count) { grid.Children.Clear(); tiles.Clear(); shownCount = 0; }
        for (int i = shownCount; i < S.Photos.Count; i++) grid.Children.Add(Tile(S.Photos[i]));
        shownCount = S.Photos.Count;
        foreach (var (uri, t) in tiles) t.BorderBrush = selected.Contains(uri) ? Ui.B(Ui.Accent) : Brushes.Transparent;
    }

    Border Tile(JsonObject p)
    {
        var uri = (string)p["uri"];
        var img = Ui.FromBase64((string)p["thumb"]);
        var g = new Grid { Width = 132, Height = 132, Background = Ui.B(Ui.CardBg) };
        if (img?.Av != null) g.Children.Add(new Image { Source = img.Av, Stretch = Stretch.UniformToFill });
        if ((bool?)p["video"] == true)
            g.Children.Add(new Border
            {
                Width = 28, Height = 28, CornerRadius = new CornerRadius(14), Background = new SolidColorBrush(Color.FromArgb(140, 0, 0, 0)),
                HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Bottom, Margin = new Thickness(6),
                Child = new TextBlock { Text = Glyph.Play, FontFamily = Ui.Icons, FontSize = 18, Foreground = Brushes.White, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center },
            });
        var t = new Border { Child = g, BorderThickness = new Thickness(3), BorderBrush = Brushes.Transparent, Margin = new Thickness(2), Cursor = new Cursor(StandardCursorType.Hand), ClipToBounds = true };
        ToolTip.SetTip(t, $"{(string)p["name"]}\n{Ui.FromMs((long?)p["date"] ?? 0):g} · {Ui.Size((long?)p["size"] ?? 0)}\n" + tr("Double-click to open, Ctrl-click to select"));
        t.PointerPressed += (_, e) =>
        {
            if (e.GetCurrentPoint(t).Properties.IsLeftButtonPressed && (e.KeyModifiers & (KeyModifiers.Control | KeyModifiers.Shift)) != 0) Toggle(uri);
        };
        t.DoubleTapped += (_, _) => OpenPhoto(p);
        t.ContextMenu = Ui.Menu((tr("Open"), () => OpenPhoto(p)),
            (tr("Save to Downloads"), () => S.Link.FetchFile("photo.get", new JsonObject { ["uri"] = uri }, true, _ => { })),
            (tr("Select"), () => Toggle(uri)));
        tiles[uri] = t;
        return t;
    }

    void Toggle(string uri) { if (!selected.Remove(uri)) selected.Add(uri); Refresh2(); }

    public static void OpenPhoto(JsonObject p) =>
        S.Link.FetchFile("photo.get", new JsonObject { ["uri"] = (string)p["uri"] }, false, Ui.Shell);

    void Save()
    {
        foreach (var uri in selected.ToList())
            S.Link.FetchFile("photo.get", new JsonObject { ["uri"] = uri }, true, _ => { });
        Banners.Info(tr("Saving {0} to Downloads/PhoneCast", selected.Count), "");
        selected.Clear();
        Refresh2();
    }
}

// =====================================================================

sealed class FilesSection : Section
{
    readonly RowList list = new();
    readonly TextBlock crumbs = Ui.Label("", Ui.Body, Ui.Sub);
    bool loadedOnce;

    /// Files dropped on the window while this section is open go into this phone folder.
    public string DropFolder => S.FilePath;

    public FilesSection()
    {
        crumbs.Margin = new Thickness(0, 0, 12, 0);
        Header(tr("Files"), crumbs, Ui.Button("", () => { if (S.FilePath != "") S.LoadFiles(Parent(S.FilePath)); }, glyph: Glyph.Up),
            Ui.Button(tr("Upload…"), Upload), Ui.Button(tr("Refresh"), () => S.LoadFiles(S.FilePath)), Ui.Button(tr("Open in Files"), PhoneDrive.Open));
        var hint = Ui.Label(tr("Double-click to open · drop files here to upload into this folder"), Ui.Small, Ui.Sub);
        hint.Margin = new Thickness(0, 6, 0, 0);
        Bottom(hint);
        AddHost();
        list.Activated += r => Open((JsonObject)r.Tag);
        list.Menu += r =>
        {
            var f = (JsonObject)r.Tag;
            bool dir = (bool?)f["dir"] ?? false;
            return Ui.Menu((tr("Open"), () => Open(f)),
                (dir ? tr("Download as .zip") : tr("Download"), () => S.Link.FetchFile("file.get", new JsonObject { ["path"] = Join((string)f["name"]) }, true, _ => { })),
                ("-", null), (tr("Delete on phone…"), () => Delete(f)));
        };
    }

    static string Parent(string p) { int i = p.LastIndexOf('/'); return i < 0 ? "" : p[..i]; }
    string Join(string name) => S.FilePath == "" ? name : S.FilePath + "/" + name;

    void Open(JsonObject f)
    {
        if ((bool?)f["dir"] ?? false) S.LoadFiles(Join((string)f["name"]));
        else S.Link.FetchFile("file.get", new JsonObject { ["path"] = Join((string)f["name"]) }, false, Ui.Shell);
    }

    async void Delete(JsonObject f)
    {
        var name = (string)f["name"];
        if (!await Dialogs.Confirm(tr("Delete “{0}” on the phone? This can't be undone.", name), tr("Delete"))) return;
        S.Link.Request("file.delete", new JsonObject { ["path"] = Join(name) }, r =>
        {
            if (!r.Ok) Banners.Info(tr("Couldn't delete {0}", name), r.Error);
            S.LoadFiles(S.FilePath);
        });
    }

    async void Upload()
    {
        var files = await MainForm.PickFiles(tr("Upload to the phone"));
        if (files != null) { S.Link.SendFiles(files, S.FilePath); Store.Delay(2, () => S.LoadFiles(S.FilePath)); }
    }

    public override void Shown() { Refresh2(); if (S.Connected && !loadedOnce) { loadedOnce = true; S.LoadFiles(""); } }
    public override void Changed(string what) { if (what is "files" or "status") Refresh2(); if (what == "status" && !S.Connected) loadedOnce = false; }

    void Refresh2()
    {
        crumbs.Text = tr("Phone") + (S.FilePath == "" ? "" : " › " + S.FilePath.Replace("/", " › "));
        var state = StateFor("files", "files", "“All files access”");
        if (state != null) { Host.Content = state; return; }
        if (S.Files.Count == 0) { Host.Content = Ui.Placeholder(Glyph.Folder, S.Loading.Contains("files") ? tr("Loading…") : tr("Empty folder"), ""); return; }
        list.SetRows(S.Files.Select(f =>
        {
            bool dir = (bool?)f["dir"] ?? false;
            var name = (string)f["name"];
            var ext = Path.GetExtension(name).ToLowerInvariant();
            string glyph = dir ? Glyph.Folder : ext is ".jpg" or ".jpeg" or ".png" or ".heic" or ".webp" or ".gif" ? Glyph.Photo : ext is ".mp4" or ".mkv" or ".mov" or ".webm" ? Glyph.Video : ext is ".mp3" or ".m4a" or ".flac" or ".ogg" or ".wav" ? Glyph.Music : Glyph.Doc;
            long size = (long?)f["size"] ?? 0;
            return new Row
            {
                Key = name, Glyph = glyph, GlyphColor = dir ? Ui.Orange : Ui.Accent, Title = name,
                Sub = (dir ? tr("{0} items", size) : Ui.Size(size)) + " · " + Ui.FromMs((long?)f["date"] ?? 0).ToString("g"), Tag = f,
            };
        }));
        Host.Content = list;
    }
}

// =====================================================================

sealed class AppsSection : Section
{
    readonly WrapPanel grid = new() { Orientation = Orientation.Horizontal };
    readonly ScrollViewer scroll;
    readonly TextBox search = Ui.Input(tr("Search"));
    readonly Dictionary<string, System.Drawing.Image> icons = new();

    public AppsSection()
    {
        search.Width = 220;
        search.TextChanged += (_, _) => Refresh2();
        Header(tr("Apps"), search, Ui.Button(tr("Refresh"), () => S.LoadApps()));
        Bottom(Ui.Label(tr("Click an app to open it on the phone and show it in the mirror. Right-click: in its own window (USB debugging)."), Ui.Small, Ui.Sub, 900));
        scroll = new ScrollViewer { Content = grid };
        AddHost();
    }

    public override void Shown() { Refresh2(); if (S.Connected && S.Apps.Count == 0) S.LoadApps(); }
    public override void Changed(string what) { if (what is "apps" or "status") Refresh2(); }

    void Refresh2()
    {
        var state = S.Apps.Count == 0 ? StateFor("apps", "apps", "") : null;
        if (state == null && S.Apps.Count == 0) state = Ui.Placeholder(Glyph.Apps, tr("Loading…"), "");
        if (state != null) { Host.Content = state; return; }
        var q = (search.Text ?? "").Trim().ToLowerInvariant();
        grid.Children.Clear();
        foreach (var a in S.Apps.Where(a => q == "" || ((string)a["name"] ?? "").ToLowerInvariant().Contains(q)))
        {
            var pkg = (string)a["pkg"];
            if (!icons.TryGetValue(pkg, out var img)) icons[pkg] = img = Ui.FromBase64((string)a["icon"]);
            var col = new StackPanel { Spacing = 6, HorizontalAlignment = HorizontalAlignment.Center };
            if (img?.Av != null) col.Children.Add(new Image { Source = img.Av, Width = 40, Height = 40 });
            else col.Children.Add(Ui.Icon(Glyph.Apps, 36));
            col.Children.Add(new TextBlock { Text = (string)a["name"], FontSize = Ui.Small, TextTrimming = TextTrimming.CharacterEllipsis, TextAlignment = TextAlignment.Center, MaxWidth = 92, HorizontalAlignment = HorizontalAlignment.Center });
            var app = a;
            var b = new Button
            {
                Content = col, Width = 104, Height = 92, Margin = new Thickness(4), Background = Ui.B(Ui.CardBg), CornerRadius = new CornerRadius(8),
                Cursor = new Cursor(StandardCursorType.Hand), HorizontalContentAlignment = HorizontalAlignment.Center, VerticalContentAlignment = VerticalAlignment.Center,
            };
            b.Click += (_, _) => S.OpenApp(app);
            b.ContextMenu = Ui.Menu((tr("Open on the phone"), () => S.OpenApp(app)),
                (tr("Open in its own window (USB debugging)"), () => Advanced.OpenAppWindow(pkg, (string)app["name"])));
            grid.Children.Add(b);
        }
        Host.Content = scroll;
    }
}

// =====================================================================

sealed class TransfersSection : Section
{
    readonly RowList list = new();

    public TransfersSection()
    {
        Header(tr("Transfers"),
            Ui.Button(tr("Send files…"), async () =>
            {
                var f = await MainForm.PickFiles(tr("Send files to the phone"));
                if (f != null) S.Link.SendFiles(f);
            }, primary: true),
            Ui.Button(tr("Open Downloads/PhoneCast"), () => Ui.Shell(App.DownloadsDir)));
        AddHost();
        list.Activated += r => { if (r.Tag is Store.Transfer t && t.Path != null) Ui.Shell(t.Path); };
        list.Menu += r => r.Tag is Store.Transfer t && t.Path != null
            ? Ui.Menu((tr("Open"), () => Ui.Shell(t.Path)), (tr("Show in folder"), () => Ui.Reveal(t.Path))) : null;
    }

    public override void Shown() => Refresh2();
    public override void Changed(string what) { if (what == "transfers") Refresh2(); }

    void Refresh2()
    {
        if (S.Transfers.Count == 0)
        {
            Host.Content = Ui.Placeholder(Glyph.Transfer, tr("Drop files here"),
                tr("Files dropped on this window go to the phone's Downloads/PhoneCast. Files from the phone land in Downloads/PhoneCast on this PC."));
            return;
        }
        list.SetRows(S.Transfers.Select(t => new Row
        {
            Key = t.Id.ToString(), Glyph = t.Outgoing ? Glyph.Up : Glyph.Download,
            GlyphColor = t.State == Store.TState.Failed ? Ui.Red : t.State == Store.TState.Done ? Ui.Green : Ui.Accent,
            Title = t.Name,
            Sub = (t.Outgoing ? tr("To the phone") : tr("From the phone")) + " · " +
                  (t.State == Store.TState.Running ? $"{t.Progress * 100:0} %" : t.State == Store.TState.Done ? tr("done") : tr("failed")) +
                  (t.Size > 0 ? " · " + Ui.Size(t.Size) : ""),
            Progress = t.State == Store.TState.Running ? t.Progress : null,
            Right = Ui.Ago(t.When), Tag = t,
        }));
        Host.Content = list;
    }
}

// =====================================================================

sealed class SettingsSection : Section
{
    readonly StackPanel flow = new() { Orientation = Orientation.Vertical };
    readonly TextBlock pairState = Ui.Label("", Ui.Body, null, 540), keyLabel = Ui.Label("", Ui.Small, Ui.Sub, 540), dndState = Ui.Label("", Ui.Small, Ui.Sub, 540);
    readonly StackPanel apps = new();
    readonly TextBlock awakeState = Ui.Label("", Ui.Body, null, 540), webState = Ui.Label("", Ui.Body, null, 540),
        advState = Ui.Label("", Ui.Body, null, 540), deskState = Ui.Label("", Ui.Body, null, 540), advResult = Ui.Label("", Ui.Small, Ui.Sub, 540);
    readonly StackPanel perms = new();
    readonly DeskLayoutView deskLayout = new() { Width = 540, Height = 220 };
    bool advChecking, filling;
    string appsKey;
    const int W = 540;

    /// adb is slow: ask in the background.
    void RefreshAdvanced()
    {
        if (advChecking) return;
        advChecking = true;
        Task.Run(() => { var t = Advanced.Status(); Ui.Post(() => { advState.Text = t; advChecking = false; }); });
    }

    static TextBlock Note(string t) => Ui.Label(t, Ui.Small, Ui.Sub, W);

    public SettingsSection()
    {
        Header(tr("Settings"));
        var scroll = new ScrollViewer { Content = flow };
        Children.Add(scroll);

        StackPanel b;
        Border pair, sec, notif, clip, control, desk, awake, files, web, lockCard, dev, adv, pc, phone, scripts, agentsCard;

        (pair, b) = Ui.Card(tr("Pair a phone"), Glyph.Phone);
        b.Children.Add(pairState);
        b.Children.Add(Note(tr("Phone app → Settings → “Scan computer's QR code”. Both sides then prove a shared key to each other on every connection: no PIN to type, and nothing secret crosses the network.")));
        b.Children.Add(Ui.Row(
            Ui.Button(tr("Pair with QR code…"), () => S.Link.ShowPairing(), primary: true),
            Ui.Button(tr("PIN or address…"), () => S.Link.ShowConnect()),
            Ui.Button(tr("New QR code"), async () =>
            {
                if (await Dialogs.Confirm(tr("Phones paired by QR code have to scan the new code again. Continue?"), tr("New QR code"))) S.Link.NewPairCode();
            })));

        (sec, b) = Ui.Card(tr("Security"), Glyph.Lock);
        b.Children.Add(keyLabel);
        b.Children.Add(Note(tr("The link (notifications, messages, files, clipboard) is encrypted with TLS 1.3 and only accepts this phone's key. The mirror's video isn't encrypted to keep it fast; away from home, Tailscale encrypts it.")));
        b.Children.Add(Ui.Button(tr("Forget phone key (after reinstalling PhoneCast on the phone)"), () => { S.Link.ForgetPhoneKey(); Fill(); }));

        (notif, b) = Ui.Card(tr("Notifications"), Glyph.Bell);
        b.Children.Add(Note(tr("They come up as desktop notifications (your notification daemon), with Reply, Open on phone and Clear.")));
        b.Children.Add(Ui.Check(tr("Show banners"), !S.MuteAll, on => { if (!filling) S.MuteAll = !on; }));
        b.Children.Add(Ui.Check(tr("Play a sound"), S.NotifSound, on => S.NotifSound = on));
        b.Children.Add(Ui.Check(tr("Quiet while the phone is on Do Not Disturb"), S.FollowPhoneDnd, on => S.FollowPhoneDnd = on));
        b.Children.Add(dndState);
        var hours = Enumerable.Range(0, 24).Select(h => $"{h:00}:00").ToList();
        b.Children.Add(Ui.Row(Ui.Check(tr("Quiet hours from"), S.QuietHours, on => S.QuietHours = on), Ui.Combo(hours, S.QuietFrom, i => S.QuietFrom = i), Ui.Label(tr("to")), Ui.Combo(hours, S.QuietTo, i => S.QuietTo = i)));
        b.Children.Add(Ui.Label(tr("Banners per app"), Ui.Body, bold: true));
        b.Children.Add(new Border { Child = new ScrollViewer { Content = apps, MaxHeight = 170 }, BorderBrush = Ui.B(Ui.Line), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(6), Padding = new Thickness(8, 4), Width = W });
        b.Children.Add(Note(tr("Apps appear here after their first notification.")));

        (clip, b) = Ui.Card(tr("Clipboard"), Glyph.Doc);
        b.Children.Add(Ui.Check(tr("Copy to the phone automatically when I copy on this PC"), S.AutoClipboard, on => S.AutoClipboard = on));
        b.Children.Add(Note(tr("Text and pictures. From the phone: copying lands here by itself, or Share → “PhoneCast to Mac”. Ctrl+Shift+C in the mirror sends the clipboard by hand.")));

        (control, b) = Ui.Card(tr("Control this PC from the phone"), Glyph.Keyboard);
        b.Children.Add(Ui.Check(tr("Let the phone see and control this PC"), S.AllowControl, on => S.AllowControl = on));
        b.Children.Add(Note(tr("On the phone: the PC tab → “Open the PC's screen” or “Trackpad & keyboard only”, plus volume, media, lock, screen off, screenshot and the browser tab. ⌘ on the phone is Ctrl here, ⌃ is Super. The screen comes from gpu-screen-recorder, the input goes through /dev/uinput (you need to be in the “input” group).")));

        (desk, b) = Ui.Card(tr("Shared keyboard & mouse"), Glyph.Keyboard);
        b.Children.Add(Ui.Check(tr("Use this PC's keyboard and mouse on the Mac, and the Mac's on this PC"), Desk.Shared.Enabled, on => Desk.Shared.Enabled = on));
        b.Children.Add(deskState);
        b.Children.Add(deskLayout);
        b.Children.Add(Note(tr("Drag the Mac next to any edge of a monitor. Push the pointer over that border and this PC's keyboard and mouse work the Mac; push it back to come home. It works the other way round too. The Mac and this PC talk directly on your network, encrypted with a key only your phone hands out; the clipboard is shared too. The ⌘/Ctrl swap is set on the Mac.")));
        b.Children.Add(Note(tr("Ctrl+Alt+J jumps to the Mac and back, Ctrl+Alt+L keeps the pointer on the screen it's on until you press it again (⌃⌥J / ⌃⌥L on the Mac). Switch delay, double-tap, dead corners, hold Ctrl to switch, \"the keyboards type where you clicked last\" and the mouse and scroll speeds are set on the Mac (Settings → Shared keyboard & mouse → Switching and speed) and apply here too. Dimming the unused computer isn't possible on Wayland.")));

        (awake, b) = Ui.Card(tr("Stay awake"), Glyph.Power);
        b.Children.Add(awakeState);
        b.Children.Add(Ui.Row(
            Ui.Button(tr("1 hour"), () => KeepAwake.Shared.Enable(60)), Ui.Button(tr("2 hours"), () => KeepAwake.Shared.Enable(120)),
            Ui.Button(tr("8 hours"), () => KeepAwake.Shared.Enable(480)), Ui.Button(tr("Until I turn it off"), () => KeepAwake.Shared.Enable(0)),
            Ui.Button(tr("Off"), () => KeepAwake.Shared.Disable(null))));
        b.Children.Add(Note(tr("While on, this PC doesn't go to sleep (a systemd inhibitor: also blocks idle suspend scripts that call systemctl suspend), and closing a laptop's lid does nothing, so the phone can still reach it. Turns itself off on battery at {0} % and when PhoneCast quits. Also in the tray and on the phone's PC tab.", KeepAwake.Shared.MinBattery)));

        (web, b) = Ui.Card(tr("Phone in a browser"), Glyph.Globe);
        b.Children.Add(Ui.Check(tr("Show the phone's notifications and messages on other devices in my network"), Settings.Bool("phoneWeb"), on => { Settings.Set("phoneWeb", on); PhoneWeb.Apply(); Fill(); }));
        b.Children.Add(webState);
        b.Children.Add(Ui.Row(Ui.Button(tr("New code"), () => { PhoneWeb.NewCode(); Fill(); }), Ui.Button(tr("Open it here"), () => Ui.Shell($"http://localhost:{PhoneWeb.Port}/phone"))));
        b.Children.Add(Note(tr("For an iPad or a school laptop: open the address there and enter the code. It goes through this PC's link, so nothing leaves your network. If a firewall (ufw, firewalld) is on, allow TCP {0} for your home network.", PhoneWeb.Port)));

        (adv, b) = Ui.Card(tr("Advanced (USB debugging)"), Glyph.Gamepad);
        b.Children.Add(advState);
        var shapes = new[] { "tall", "wide", "phone" };
        b.Children.Add(Ui.Row(Ui.Label(tr("App windows:")), Ui.Combo(new[] { tr("Tall (phone app)"), tr("Wide (tablet app)"), tr("The phone's own size") }, Math.Max(0, Array.IndexOf(shapes, Advanced.AppShape)), i => Advanced.AppShape = shapes[i])));
        b.Children.Add(Ui.Row(Ui.Button(tr("Phone camera (back)"), () => Advanced.Camera("back")), Ui.Button(tr("Phone camera (front)"), () => Advanced.Camera("front")), Ui.Button(tr("Stop camera"), () => Advanced.Stop("camera"))));
        b.Children.Add(Ui.Check(tr("Play the phone's microphone on this PC"), Advanced.Running("mic"), on => Advanced.Microphone(on)));
        b.Children.Add(Ui.Check(tr("Turn the phone's screen off while it's mirrored"), Settings.Bool("advancedScreenOff"), on => Advanced.ScreenOff(on)));
        var pairAddr = Ui.Input(tr("IP:port")); var pairCode = Ui.Input(tr("Code")); var connAddr = Ui.Input(tr("IP:port"));
        pairAddr.Width = connAddr.Width = 160; pairCode.Width = 90;
        b.Children.Add(Ui.Row(Ui.Label(tr("Wireless debugging:")), pairAddr, pairCode, Ui.Button(tr("Pair"), () => { var a = pairAddr.Text; var c = pairCode.Text; Task.Run(() => { var r = Advanced.Pair(a, c); Ui.Post(() => { advResult.Text = r; RefreshAdvanced(); }); }); })));
        b.Children.Add(Ui.Row(Ui.Label(tr("then connect to:")), connAddr, Ui.Button(tr("Connect"), () => { var a = connAddr.Text; Task.Run(() => { var r = Advanced.Connect(a); Ui.Post(() => { advResult.Text = r; RefreshAdvanced(); }); }); })));
        b.Children.Add(advResult);
        b.Children.Add(Note(tr("Phone apps in their own windows (right-click an app in Apps), the phone's camera as a window for calls or OBS, its microphone, and a really dark phone screen while mirroring. Needs USB debugging on the phone and scrcpy on this PC (sudo pacman -S scrcpy android-tools). Nothing else in PhoneCast needs it.")));

        (files, b) = Ui.Card(tr("Files"), Glyph.Folder);
        b.Children.Add(Note(tr("The phone's storage opens in your file manager (GVfs/WebDAV) with Files → Open in Files, or the tray. Files dropped on this window go to the phone.")));
        b.Children.Add(Ui.Button(tr("Open the phone in Files"), PhoneDrive.Open));

        (scripts, b) = Ui.Card(tr("Shortcuts"), Glyph.Script);
        b.Children.Add(Note(tr("Scripts in this folder show up on the phone's PC tab under Shortcuts: tap one and it runs here. Any executable file works (sh, python, …); the file name is the button's label.")));
        b.Children.Add(Ui.Row(Ui.Button(tr("Open the Shortcuts folder"), () => Ui.Shell(Shortcuts.Folder())), Ui.Button(tr("Add an example"), () => { Shortcuts.AddExample(); Ui.Shell(Shortcuts.Folder()); })));

        (agentsCard, b) = Ui.Card(tr("Agents"), Glyph.Agent);
        b.Children.Add(Note(tr("The phone's Agents tab shows the Claude Code and Codex chats on this PC: read them, answer their questions, send messages, start new ones. Chats started from the phone run in tmux, so a terminal here can join them.")));
        b.Children.Add(Ui.Check(tr("Show this PC's agents on the phone"), AgentHub.Shared.Enabled, on => AgentHub.Shared.Enabled = on));
        b.Children.Add(Note(tr("The phone's Agents tab shows one computer at a time. With this on, it shows this PC's chats instead of the Mac's; turn it off and reconnect the Mac to switch back.")));
        b.Children.Add(Ui.Check(tr("Terminal integration: claude/codex typed in fish or bash can be answered from the phone"), AgentShell.Installed(), on => { try { if (on) AgentShell.Install(); else AgentShell.Uninstall(); } catch (Exception e) { App.Log("agents: " + e.Message); } }));
        b.Children.Add(Ui.Check(tr("Show a banner here when an agent needs you"), Settings.Bool("agentBanners", true), on => Settings.Set("agentBanners", on)));
        b.Children.Add(Note(tr("New terminals pick the integration up; type `pa` to join a running agent terminal. Needs tmux (sudo pacman -S tmux).")));

        (lockCard, b) = Ui.Card(tr("Lock this PC when the phone leaves"), Glyph.Lock);
        var mins = new[] { 1, 2, 5, 10 };
        b.Children.Add(Ui.Row(Ui.Check(tr("Lock when the phone has been gone for"), S.AutoLock, on => S.AutoLock = on),
            Ui.Combo(mins.Select(m => tr("{0} min", m)), Array.IndexOf(mins, S.AutoLockMinutes) is int ix && ix >= 0 ? ix : 1, i => S.AutoLockMinutes = mins[i])));
        b.Children.Add(Note(tr("Locks only when the phone's link has been gone that long AND nobody has touched this PC's keyboard or mouse for that long, so it never locks while you work. Uses hyprlock when it's installed, else loginctl lock-session.")));

        (dev, b) = Ui.Card(tr("Devices to watch"), Glyph.Network);
        var devBox = Ui.Input("", multiline: true);
        devBox.Width = W; devBox.Height = 90;
        devBox.Text = S.DevicesConfig;
        b.Children.Add(devBox);
        b.Children.Add(Ui.Row(Ui.Button(tr("Save"), () => S.DevicesConfig = (devBox.Text ?? "").Replace("\r\n", "\n").Trim()), Note(tr("One per line: name, then host:port (for example “NAS 192.168.1.10:445”)."))));

        (pc, b) = Ui.Card(tr("This PC"), Glyph.Pc);
        b.Children.Add(Ui.Check(tr("Start PhoneCast when I log in"), Autostart.Enabled, on => Autostart.Enabled = on));
        b.Children.Add(Ui.Row(
            Ui.Button(tr("Check for updates"), () => Updater.Check(quiet: false)),
            Ui.Button(tr("Open log folder"), () => Ui.Shell(Settings.LogDir)),
            Ui.Button(tr("Show the tour"), () => Tour.Start()),
            Ui.Button(tr("Set up a phone…"), () => SetupForm.ShowIt())));
        b.Children.Add(Note(tr("PhoneCast {0} for Linux · language follows the system (English or German).", App.Version)));

        (phone, b) = Ui.Card(tr("Phone"), Glyph.Phone);
        b.Children.Add(perms);
        b.Children.Add(Note(tr("Missing ones are allowed in the PhoneCast app on the phone (Phone features on the computer).")));

        foreach (var c in new[] { pair, sec, notif, clip, control, desk, awake, files, scripts, agentsCard, web, lockCard, dev, adv, pc, phone })
        {
            c.Width = W + 34;
            c.HorizontalAlignment = HorizontalAlignment.Left;
            flow.Children.Add(c);
        }
        Fill();
        if (Environment.GetEnvironmentVariable("PHONECAST_SCROLL") == "desk") AttachedToVisualTree += (_, _) => Avalonia.Threading.Dispatcher.UIThread.Post(() => desk.BringIntoView(), Avalonia.Threading.DispatcherPriority.Background);
    }

    public override void Shown() { Fill(); RefreshAdvanced(); }
    public override void Changed(string what) { if (what is "settings" or "status" or "pc" or "desk") Fill(); }

    void Fill()
    {
        filling = true;
        bool qr = Settings.Bool("qrPaired"), pin = !string.IsNullOrEmpty(Settings.Str("pin"));
        pairState.Text = S.Connected ? tr("Connected to {0}.", S.PhoneName) + (qr ? " " + tr("Paired by QR code.") : "")
            : qr ? tr("Paired by QR code. Waiting for the phone…") : pin ? tr("Uses the PIN. Waiting for the phone…") : tr("Not paired yet: scan this PC's QR code with the phone.");
        var key = Settings.Str("phoneKey");
        keyLabel.Text = key == null ? tr("No phone key yet (saved on the first connection).") : tr("Phone key: {0}", string.Join(" ", Enumerable.Range(0, Math.Min(8, key.Length / 4)).Select(i => key.Substring(i * 4, 4))) + " …");
        deskState.Text = Desk.Shared.Summary;
        deskLayout.InvalidateVisual();
        var ka = KeepAwake.Shared;
        awakeState.Text = ka.On ? tr("On · {0}", ka.Summary) : tr("Off");
        awakeState.Foreground = Ui.B(ka.On ? Ui.Orange : Ui.Text);
        webState.Text = PhoneWeb.Running ? tr("On. Address: {0} · code {1}", string.Join("  or  ", PhoneWeb.Urls().Take(2)), PhoneWeb.Code) : tr("Off");
        dndState.Text = S.Connected ? (S.PhoneDnd ? tr("The phone is on Do Not Disturb now.") : tr("The phone isn't on Do Not Disturb.")) : "";

        var muted = S.MutedApps;
        var names = S.AppNames.OrderBy(kv => kv.Value, StringComparer.CurrentCultureIgnoreCase).ToList();
        var k = string.Join("|", names.Select(n => n.Key + (muted.Contains(n.Key) ? "-" : "+")));
        if (k != appsKey)
        {
            appsKey = k;
            apps.Children.Clear();
            foreach (var (pkg, name) in names)
            {
                var p = pkg;
                apps.Children.Add(Ui.Check(name, !muted.Contains(pkg), on => { if (!filling) S.SetAppMuted(p, !on); }));
            }
            if (names.Count == 0) apps.Children.Add(Ui.Label("—", Ui.Body, Ui.Sub));
        }

        perms.Children.Clear();
        if (!S.Connected || S.Perms.Count == 0) perms.Children.Add(Ui.Label(tr("Shown once the phone is connected."), Ui.Body, Ui.Sub));
        else
            foreach (var (pk, label) in new[] { ("notifications", "Notifications"), ("sms", "Messages (SMS)"), ("calls", "Call log"), ("callControl", "Answer and place calls"), ("contacts", "Contacts"), ("photos", "Photos and videos"), ("files", "All files access"), ("control", "Mouse & keyboard (mirror)") })
            {
                bool ok = S.Perms.GetValueOrDefault(pk);
                perms.Children.Add(Ui.Row(Ui.Icon(ok ? Glyph.Check : Glyph.Cancel, 16, ok ? Ui.Green : Ui.Red), Ui.Label(tr(label))));
            }
        filling = false;
    }
}

/// Where the Mac sits next to this PC's monitors; drag the Mac to another edge.
sealed class DeskLayoutView : Control
{
    Point? dragFrom;
    Vector drag;

    public DeskLayoutView() { ClipToBounds = true; }

    (System.Drawing.RectangleF b, double sc, double ox, double oy) Map()
    {
        var all = Desk.PcScreens().Concat(Desk.Shared.MacRects).ToList();
        if (Desk.Shared.PhoneRect is R ph && !ph.IsEmpty) all.Add(ph);
        if (all.Count == 0) all.Add(new R(0, 0, 1920, 1080));
        var u = all.Aggregate(all[0], R.Union);
        var mac = Desk.Shared.MacRects;
        var macU = mac.Count > 0 ? mac.Aggregate(mac[0], R.Union) : new R(0, 0, 1600, 1000);
        var b = System.Drawing.RectangleF.Inflate(u, macU.Width * 0.45f, macU.Height * 0.45f);
        double w = Bounds.Width, h = Bounds.Height;
        double sc = Math.Min(w / b.Width, h / b.Height);
        return (b, sc, (w - b.Width * sc) / 2, (h - b.Height * sc) / 2);
    }

    static Rect View(R r, (System.Drawing.RectangleF b, double sc, double ox, double oy) m) =>
        new(m.ox + (r.X - m.b.X) * m.sc, m.oy + (r.Y - m.b.Y) * m.sc, r.Width * m.sc, r.Height * m.sc);

    public override void Render(DrawingContext g)
    {
        g.FillRectangle(Ui.B(Ui.CardBg), new Rect(Bounds.Size));
        var m = Map();
        var pcs = Desk.PcScreens();
        var names = Hypr.Monitors().Select(x => x.Name).ToList();
        for (int i = 0; i < pcs.Count; i++)
        {
            var v = View(pcs[i], m);
            g.DrawRectangle(new SolidColorBrush(Color.FromArgb(70, 128, 128, 128)), new Pen(Brushes.Gray), v);
            Text(g, $"{(i < names.Count ? names[i] : "PC " + (i + 1))}\n{pcs[i].Width}×{pcs[i].Height}", v, Ui.Text, false);
        }
        var mac = Desk.Shared.MacRects;
        if (mac.Count == 0)
        {
            Text(g, tr("The Mac shows up here once it's connected."), new Rect(0, Bounds.Height - 24, Bounds.Width, 20), Ui.Sub, false);
            return;
        }
        if (Desk.Shared.PhoneRect is R ph && !ph.IsEmpty)
        {
            var v = View(ph, m).Translate(drag);
            g.DrawRectangle(new SolidColorBrush(Color.FromArgb(130, 60, 180, 90)), new Pen(new SolidColorBrush(Color.FromRgb(60, 180, 90)), 2), v);
            Text(g, tr("Phone"), v, Colors.White, false);
        }
        foreach (var r in mac)
        {
            var v = View(r, m).Translate(drag);
            g.DrawRectangle(new SolidColorBrush(Color.FromArgb(150, Ui.Accent.R, Ui.Accent.G, Ui.Accent.B)), new Pen(Ui.B(Ui.Accent), 2), v);
            Text(g, "Mac", v, Colors.White, true);
        }
    }

    static void Text(DrawingContext g, string s, Rect r, Color c, bool bold)
    {
        var ft = new FormattedText(s, System.Globalization.CultureInfo.CurrentCulture, FlowDirection.LeftToRight,
            new Typeface(FontFamily.Default, FontStyle.Normal, bold ? FontWeight.Bold : FontWeight.Normal), Ui.Small, Ui.B(c)) { TextAlignment = TextAlignment.Center, MaxTextWidth = Math.Max(1, r.Width) };
        g.DrawText(ft, new Point(r.X, r.Y + (r.Height - ft.Height) / 2));
    }

    bool OnMac(Point p) { var m = Map(); return Desk.Shared.MacRects.Any(r => View(r, m).Contains(p)); }

    protected override void OnPointerPressed(PointerPressedEventArgs e)
    {
        var p = e.GetPosition(this);
        if (e.GetCurrentPoint(this).Properties.IsLeftButtonPressed && OnMac(p)) { dragFrom = p; e.Pointer.Capture(this); }
    }

    protected override void OnPointerMoved(PointerEventArgs e)
    {
        var p = e.GetPosition(this);
        Cursor = new Cursor(dragFrom != null ? StandardCursorType.SizeAll : OnMac(p) ? StandardCursorType.Hand : StandardCursorType.Arrow);
        if (dragFrom is { } f) { drag = p - f; InvalidateVisual(); }
    }

    protected override void OnPointerReleased(PointerReleasedEventArgs e)
    {
        if (dragFrom == null) return;
        e.Pointer.Capture(null);
        var m = Map();
        var mac = Desk.Shared.MacRects;
        var u = mac.Aggregate(mac[0], R.Union);
        int dx = (int)Math.Round(drag.X / m.sc), dy = (int)Math.Round(drag.Y / m.sc);
        dragFrom = null; drag = default;
        var o = Desk.Snap(new R(u.X + dx, u.Y + dy, u.Width, u.Height));
        Desk.Shared.MacRects = mac.Select(r => new R(r.X + o.X - u.X, r.Y + o.Y - u.Y, r.Width, r.Height)).ToList();
        if (Desk.Shared.Connected) Desk.Shared.SetMacOrigin(o);
        InvalidateVisual();
    }
}

/// "Start PhoneCast when I log in": ~/.config/autostart/phonecast.desktop (starts in the tray, no window).
static class Autostart
{
    static string File => Path.Combine(Environment.GetEnvironmentVariable("XDG_CONFIG_HOME") is { Length: > 0 } x ? x : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".config"), "autostart", "phonecast.desktop");

    /// On by default (switched on once); after that only the Settings checkbox changes it. Repoints the entry if the binary moved.
    public static void DefaultOnce()
    {
        if (!Settings.Bool("autostartDefaulted")) { Settings.Set("autostartDefaulted", true); Enabled = true; return; }
        try { if (System.IO.File.Exists(File) && !System.IO.File.ReadAllText(File).Contains(Exe)) Enabled = true; } catch { }
    }

    static string Exe => Environment.ProcessPath ?? "phonecast";

    public static bool Enabled
    {
        get => System.IO.File.Exists(File);
        set
        {
            try
            {
                if (value)
                {
                    Directory.CreateDirectory(Path.GetDirectoryName(File));
                    System.IO.File.WriteAllText(File, $"[Desktop Entry]\nType=Application\nName=PhoneCast\nComment=Your phone on this PC\nExec=\"{Exe}\" --tray\nIcon=phonecast\nTerminal=false\nX-GNOME-Autostart-enabled=true\n");
                }
                else if (System.IO.File.Exists(File)) System.IO.File.Delete(File);
            }
            catch (Exception e) { App.Log("autostart: " + e.Message); }
        }
    }
}
