using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;
using Avalonia.Platform.Storage;

namespace PhoneCast;

/// The PhoneCast window: a sidebar (Overview, Mirror, Notifications, Messages, Calls, Contacts, Photos, Files, Apps,
/// Transfers, Agents, Settings) and the section on the right. Closing it hides it; PhoneCast keeps running in the tray.
sealed class MainForm : Window
{
    public static MainForm Instance;
    public static bool Quitting;

    static readonly (string key, string title, string glyph)[] Sections =
    {
        ("overview", "Overview", Glyph.Home), ("mirror", "Mirror", Glyph.Mirror), ("notifications", "Notifications", Glyph.Bell),
        ("messages", "Messages", Glyph.Message), ("calls", "Calls", Glyph.Phone), ("contacts", "Contacts", Glyph.Contact),
        ("photos", "Photos", Glyph.Photo), ("files", "Files", Glyph.Folder), ("apps", "Apps", Glyph.Apps),
        ("transfers", "Transfers", Glyph.Transfer), ("agents", "Agents", Glyph.Agent), ("settings", "Settings", Glyph.Settings),
    };

    readonly ListBox nav = new();
    readonly ContentControl content = new();
    readonly ContentControl tourHost = new();

    /// The tour's card above the section (null hides it).
    public void ShowTourCard(Control c) => tourHost.Content = c;
    readonly TextBlock phoneName = Ui.Label("", Ui.H2), phoneState = Ui.Label("", Ui.Small, Ui.Sub, 190);
    readonly Dictionary<string, Section> built = new();
    readonly Dictionary<string, TextBlock> badges = new();
    Section current;
    string currentKey;
    bool settingNav;
    static bool toldTray = Settings.Bool("toldTray");

    /// Shows the window (creating it once) at [section]. Any thread.
    public static void Open(string section = null)
    {
        void Go()
        {
            Instance ??= new MainForm();
            if (!Instance.IsVisible) Instance.Show();
            if (Instance.WindowState == WindowState.Minimized) Instance.WindowState = WindowState.Normal;
            Instance.Activate();
            if (section != null) Instance.ShowSection(section);
        }
        if (Ui.OnUiThread) Go(); else Ui.Post(Go);
    }

    MainForm()
    {
        Title = "PhoneCast";
        Width = Settings.Int("mainW", 1060); Height = Settings.Int("mainH", 720);
        MinWidth = 760; MinHeight = 500;
        Background = Ui.B(Ui.Bg);
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        Tray.SetFormIcon(this);
        DragDrop.SetAllowDrop(this, true);

        var head = new StackPanel { Margin = new Thickness(8, 6, 0, 14), Children = { phoneName, phoneState, BuildPhonePicker() } };
        nav.Background = Brushes.Transparent;
        var items = new List<Control>();
        foreach (var (k, t, g) in Sections)
        {
            var badge = new TextBlock { FontSize = 11, Foreground = Brushes.White, VerticalAlignment = VerticalAlignment.Center };
            var bb = new Border { Background = Ui.B(Ui.Accent), CornerRadius = new CornerRadius(9), Padding = new Thickness(6, 1), Child = badge, IsVisible = false, VerticalAlignment = VerticalAlignment.Center };
            badges[k] = badge;
            var row = new DockPanel { Tag = k, Margin = new Thickness(2, 3) };
            DockPanel.SetDock(bb, Dock.Right);
            row.Children.Add(bb);
            row.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Children = { Ui.Icon(g, 18), new TextBlock { Text = tr(t), FontSize = Ui.Body, VerticalAlignment = VerticalAlignment.Center } } });
            items.Add(new ListBoxItem { Content = row, Tag = k, CornerRadius = new CornerRadius(6) });
        }
        nav.ItemsSource = items;
        nav.SelectionChanged += (_, _) => { if (!settingNav && nav.SelectedItem is ListBoxItem li && li.Tag is string key) ShowSection(key); };
        var side = new DockPanel { Background = Ui.B(Ui.Side), Width = 230 };
        var sideInner = new DockPanel { Margin = new Thickness(10) };
        DockPanel.SetDock(head, Dock.Top);
        sideInner.Children.Add(head);
        sideInner.Children.Add(nav);
        side.Children.Add(sideInner);

        var root = new DockPanel();
        DockPanel.SetDock(side, Dock.Left);
        root.Children.Add(side);
        var main = new DockPanel { Margin = new Thickness(24, 18, 24, 18) };
        content.Padding = new Thickness(0);
        DockPanel.SetDock(tourHost, Dock.Top);
        main.Children.Add(tourHost);
        main.Children.Add(content);
        root.Children.Add(main);
        Content = root;

        Store.Shared.Changed += OnChanged;
        UpdateHeader();
        ShowSection(Settings.Bool("qrPaired") || Settings.Str("pin") != null ? "overview" : "settings");
        Opened += (_, _) => SetupForm.ShowIfNew();

        AddHandler(DragDrop.DropEvent, (_, e) =>
        {
            var files = e.Data.GetFiles()?.Select(f => f.TryGetLocalPath()).Where(p => p != null).ToArray();
            if (files is { Length: > 0 }) Store.Shared.Link.SendFiles(files, current is FilesSection fs ? fs.DropFolder : null);
        });
        AddHandler(DragDrop.DragOverEvent, (_, e) => e.DragEffects = e.Data.Contains(DataFormats.Files) ? DragDropEffects.Copy : DragDropEffects.None);
        KeyDown += (_, e) =>
        {
            if (e.Key == Key.O && e.KeyModifiers == (KeyModifiers.Control | KeyModifiers.Shift)) { Store.Shared.OpenPhoneWeb(); e.Handled = true; }
            else if (Tour.Running && e.Source is not TextBox) Tour.Key(e.Key);
        };
    }

    // ---------- remembered phones: the picker and the account button (under the phone's name) ----------

    Button pickerButton;

    Control BuildPhonePicker()
    {
        pickerButton = Ui.Button("", null);
        pickerButton.Margin = new Thickness(0, 4, 6, 4);
        pickerButton.MaxWidth = 130;
        pickerButton.Click += (_, _) => ShowPhoneMenu();
        var account = Ui.Button(tr("Account"), () => AccountUI.Open());
        account.Margin = new Thickness(0, 4, 0, 4);
        UpdatePicker();
        PhoneProfiles.Changed += UpdatePicker;
        return new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 6, 0, 0), Children = { pickerButton, account } };
    }

    void UpdatePicker()
    {
        if (pickerButton == null) return;
        pickerButton.Content = new TextBlock { Text = PhoneProfiles.Active.name + " ▾", TextTrimming = TextTrimming.CharacterEllipsis };
    }

    void ShowPhoneMenu()
    {
        var active = PhoneProfiles.ActiveId;
        var all = PhoneProfiles.All;
        var items = new List<(string, Action)>();
        foreach (var p in all) { var id = p.id; items.Add(((id == active ? "✓ " : "    ") + p.name, () => SwitchPhone(id))); }
        items.Add(("-", null));
        items.Add((tr("Add a phone…"), AddPhone));
        foreach (var p in all) { var id = p.id; var name = p.name; items.Add((tr("Rename {0}…", name), () => RenamePhone(id, name))); }
        foreach (var p in all) { var id = p.id; var name = p.name; items.Add((tr("Forget {0}", name), () => ForgetPhone(id, name))); }
        Ui.Menu(items.ToArray()).Open(pickerButton);
    }

    /// Switching restarts PhoneCast (the other phone's notifications, photos and files are never mixed in): ask when a transfer would be cut.
    async Task<bool> OkToRestart(string extra = null)
    {
        bool busy = Store.Shared.Transfers.Any(t => t.State == Store.TState.Running);
        if (!busy && extra == null) return true;
        var text = (busy ? tr("A transfer is still running. PhoneCast restarts to switch phones and it would stop.") + " " : "") + extra;
        return await Dialogs.Ask("PhoneCast", text.Trim(), tr("Continue"), tr("Cancel"));
    }

    async void SwitchPhone(string id) { if (id != PhoneProfiles.ActiveId && await OkToRestart()) PhoneProfiles.Switch(id); }

    async void AddPhone()
    {
        if (await OkToRestart(tr("PhoneCast restarts and shows the pairing code (or PIN) for the new phone. The phones you already added stay saved."))) PhoneProfiles.AddAndSwitch();
    }

    async void RenamePhone(string id, string current)
    {
        var box = Ui.Input(); box.Text = current; box.MinWidth = 280;
        if (await Dialogs.Ask(tr("Rename phone"), box, tr("OK"), tr("Cancel"), this)) PhoneProfiles.Rename(id, box.Text);
    }

    async void ForgetPhone(string id, string name)
    {
        bool isActive = id == PhoneProfiles.ActiveId;
        var text = isActive
            ? tr("Forget {0}? Its pairing and key maps are removed and PhoneCast restarts. Files already received stay in Downloads.", name)
            : tr("Forget {0}? Its pairing and key maps are removed. Files already received stay in Downloads.", name);
        if (await Dialogs.Ask("PhoneCast", text, tr("Forget"), tr("Cancel"))) PhoneProfiles.Forget(id);
    }

    void OnChanged(string what)
    {
        if (what is "status" or "notifications" or "messages" or "transfers") UpdateHeader();
        try { current?.Changed(what); } catch (Exception e) { App.Log("ui section: " + e); }
    }

    void UpdateHeader()
    {
        var s = Store.Shared;
        phoneName.Text = s.Connected ? s.PhoneName : tr("PhoneCast");
        phoneState.Text = s.Connected
            ? string.Join(" · ", new[] { tr("Connected"), s.PhoneSummary }.Where(x => !string.IsNullOrEmpty(x)))
            : (Settings.Bool("qrPaired") || Settings.Str("pin") != null ? tr("Looking for the phone…") : tr("Not paired yet"));
        phoneState.Foreground = Ui.B(s.Connected ? Ui.Green : Ui.Sub);
        foreach (var (k, tb) in badges)
        {
            int n = k switch
            {
                "notifications" => s.Notifs.Count,
                "messages" => s.Threads.Sum(t => (int?)t["unread"] ?? 0),
                "transfers" => s.Transfers.Count(t => t.State == Store.TState.Running),
                _ => 0,
            };
            tb.Text = n > 99 ? "99+" : n.ToString();
            ((Border)tb.Parent).IsVisible = n > 0;
        }
        Tray.Update();
        Title = s.Connected ? $"PhoneCast — {s.PhoneName}" : "PhoneCast";
    }

    public void ShowSection(string key)
    {
        if (key == currentKey && current != null) { current.Shown(); return; }
        if (!built.TryGetValue(key, out var sec))
        {
            sec = key switch
            {
                "overview" => new OverviewSection(),
                "mirror" => new MirrorSection(),
                "notifications" => new NotificationsSection(),
                "messages" => new MessagesSection(),
                "calls" => new CallsSection(),
                "contacts" => new ContactsSection(),
                "photos" => new PhotosSection(),
                "files" => new FilesSection(),
                "apps" => new AppsSection(),
                "transfers" => new TransfersSection(),
                "agents" => new AgentsSection(),
                _ => new SettingsSection(),
            };
            built[key] = sec;
        }
        content.Content = sec;
        current = sec;
        currentKey = key;
        settingNav = true;
        nav.SelectedItem = ((List<Control>)nav.ItemsSource).OfType<ListBoxItem>().FirstOrDefault(i => (string)i.Tag == key);
        settingNav = false;
        sec.Shown();
    }

    protected override void OnClosing(WindowClosingEventArgs e)
    {
        if (WindowState == WindowState.Normal) { Settings.Set("mainW", (int)Width); Settings.Set("mainH", (int)Height); }
        if (!Quitting)
        {
            e.Cancel = true;
            Hide();
            if (!toldTray)
            {
                toldTray = true; Settings.Set("toldTray", true);
                Banners.Info(tr("PhoneCast keeps running"), tr("Notifications, calls and the clipboard still come to this PC. Open PhoneCast again from the tray icon."));
            }
            return;
        }
        Store.Shared.Changed -= OnChanged;
        base.OnClosing(e);
    }

    /// Picks files to open (null when cancelled).
    public static async Task<string[]> PickFiles(string title, bool multiple = true)
    {
        var top = Ui.ActiveWindow ?? Instance;
        if (top == null) return null;
        var r = await top.StorageProvider.OpenFilePickerAsync(new FilePickerOpenOptions { Title = title, AllowMultiple = multiple });
        var paths = r.Select(f => f.TryGetLocalPath()).Where(p => p != null).ToArray();
        return paths.Length == 0 ? null : paths;
    }

    public static async Task<string> SaveFile(string title, string suggested, string ext)
    {
        var top = Ui.ActiveWindow ?? Instance;
        if (top == null) return null;
        var r = await top.StorageProvider.SaveFilePickerAsync(new FilePickerSaveOptions { Title = title, SuggestedFileName = suggested, DefaultExtension = ext });
        return r?.TryGetLocalPath();
    }
}

/// One page of the window.
abstract class Section : DockPanel
{
    protected Section() { LastChildFill = true; }
    /// The section was opened (load what it shows).
    public virtual void Shown() { }
    /// Store changed [what].
    public virtual void Changed(string what) { }

    protected static Store S => Store.Shared;

    /// A title row: big title on the left, controls on the right; docked at the top.
    protected void Header(string title, params Control[] right)
    {
        var g = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto"), Margin = new Thickness(0, 0, 0, 10) };
        g.Children.Add(Ui.Label(title, Ui.H1));
        var flow = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
        foreach (var c in right) flow.Children.Add(c);
        Grid.SetColumn(flow, 1);
        g.Children.Add(flow);
        SetDock(g, Avalonia.Controls.Dock.Top);
        Children.Insert(0, g);
    }

    /// Docks [c] at the bottom.
    protected void Bottom(Control c) { SetDock(c, Avalonia.Controls.Dock.Bottom); Children.Insert(Math.Min(1, Children.Count), c); }

    /// The filling part below the header.
    protected readonly ContentControl Host = new();
    protected void AddHost() => Children.Add(Host);

    /// Not connected / permission / error states shared by the phone sections. Returns null when fine.
    protected Control StateFor(string section, string what, string perm)
    {
        if (!S.Connected)
            return Ui.Placeholder(Glyph.Disconnected, tr("Phone not connected"),
                tr("Open PhoneCast on the phone. It connects by itself over Wi-Fi, Tailscale or the USB cable."),
                Settings.Bool("qrPaired") || Settings.Str("pin") != null ? null : tr("Pair with QR code"), () => S.Link.ShowPairing());
        if (S.Errors.TryGetValue(section, out var err))
        {
            if (err == "permission")
                return Ui.Placeholder(Glyph.Lock, tr("Allow {0} on the phone", tr(what)),
                    tr("Open PhoneCast on the phone → Phone features on the computer, and allow {0}.", tr(perm)), tr("Try again"), () => Shown());
            return Ui.Placeholder(Glyph.Warning, tr("Couldn't load {0}", tr(what)), err, tr("Try again"), () => Shown());
        }
        return null;
    }
}
