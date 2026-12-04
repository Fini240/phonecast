using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;
using QRCoder;

namespace PhoneCast;

/// First-run assistant: welcome → get the app (QR to the APK) → pair (this PC's QR code) → allow things on the phone → done.
sealed class SetupForm : Window
{
    const string ApkUrl = "https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast.apk";
    static SetupForm open;
    public static bool Unpaired => Settings.Str("phoneKey") == null && string.IsNullOrEmpty(Settings.Str("pin"));
    static Store S => Store.Shared;

    public static void ShowIt() => Ui.Post(() =>
    {
        try
        {
            if (open == null) { open = new SetupForm(); open.Closed += (_, _) => open = null; }
            open.Show(); open.Activate();
        }
        catch (Exception e) { App.Log("setup: " + e); MainForm.Open("settings"); S.Link.ShowPairing(); }
    });

    public static void ShowIfNew()
    {
        if (!Unpaired || Settings.Bool("setupSeen")) { Tour.StartIfNew(); return; }
        Store.Delay(0.7, ShowIt);
    }

    readonly ContentControl page = new() { Margin = new Thickness(32, 28, 32, 8) };
    readonly Button back, skip, next;
    readonly TextBlock dots = Ui.Label("", 14, Ui.Sub);
    readonly Avalonia.Threading.DispatcherTimer live = new() { Interval = TimeSpan.FromSeconds(1) };
    int step;
    const int Steps = 5;
    TextBlock pairState;
    StackPanel permRows;
    bool advancing;

    SetupForm()
    {
        Title = tr("Set up PhoneCast");
        Width = 640; Height = 540; CanResize = false;
        Background = Ui.B(Ui.Bg);
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        Tray.SetFormIcon(this);
        back = Ui.Button(tr("Back"), () => Go(step - 1));
        skip = Ui.Button(tr("Skip for now"), () => Finish(false));
        next = Ui.Button(tr("Get started"), () => { if (step == Steps - 1) Finish(true); else Go(step + 1); }, primary: true);
        var bar = new Grid { ColumnDefinitions = new ColumnDefinitions("Auto,*,Auto"), Margin = new Thickness(24, 8, 24, 16) };
        bar.Children.Add(back);
        dots.HorizontalAlignment = HorizontalAlignment.Center; Grid.SetColumn(dots, 1); bar.Children.Add(dots);
        var right = new StackPanel { Orientation = Orientation.Horizontal, Children = { skip, next } };
        Grid.SetColumn(right, 2); bar.Children.Add(right);
        var root = new DockPanel();
        DockPanel.SetDock(bar, Dock.Bottom);
        root.Children.Add(bar); root.Children.Add(page);
        Content = root;
        live.Tick += (_, _) => Refresh();
        live.Start();
        Closed += (_, _) => { live.Stop(); Settings.Set("setupSeen", true); };
        KeyDown += (_, e) => { if (e.Key == Key.Escape) Finish(false); };
        Go(0);
    }

    static Image Qr(string text, double size)
    {
        using var gen = new QRCodeGenerator();
        using var data = gen.CreateQrCode(text, QRCodeGenerator.ECCLevel.M);
        var png = new PngByteQRCode(data).GetGraphic(8, new byte[] { 0, 0, 0 }, new byte[] { 255, 255, 255 }, true);
        using var ms = new MemoryStream(png);
        return new Image { Source = new Avalonia.Media.Imaging.Bitmap(ms), Width = size, Height = size };
    }

    static Control QrBox(string text) => new Border { Background = Brushes.White, Padding = new Thickness(8), CornerRadius = new CornerRadius(8), Child = Qr(text, 210), VerticalAlignment = VerticalAlignment.Top, Margin = new Thickness(0, 0, 22, 0) };

    StackPanel Header(int? n, string title, string text)
    {
        var p = new StackPanel { Spacing = 4 };
        if (n is int k) p.Children.Add(Ui.Label(tr("Step {0} of 3", k), Ui.Small, Ui.Accent, bold: true));
        p.Children.Add(Ui.Label(tr(title), 22, bold: true));
        p.Children.Add(Ui.Label(tr(text), Ui.Body, Ui.Sub, 560));
        p.Children.Add(new Border { Height = 14 });
        return p;
    }

    void Go(int i)
    {
        step = Math.Clamp(i, 0, Steps - 1);
        pairState = null; permRows = null;
        var p = step switch { 0 => Welcome(), 1 => GetApp(), 2 => Pair(), 3 => Perms(), _ => Ready() };
        page.Content = p;
        back.IsVisible = step > 0 && step < Steps - 1;
        skip.IsVisible = step < Steps - 1;
        next.Content = step switch { 0 => tr("Get started"), 1 => tr("It's installed"), Steps - 1 => tr("Show me around"), _ => tr("Next") };
        next.IsEnabled = true;
        dots.Text = string.Join(" ", Enumerable.Range(0, Steps).Select(k => k == step ? "●" : "○"));
        Refresh();
    }

    Control Welcome()
    {
        var p = new StackPanel { Spacing = 10, HorizontalAlignment = HorizontalAlignment.Center };
        var img = new Image { Width = 96, Height = 96, HorizontalAlignment = HorizontalAlignment.Center };
        try { img.Source = new Avalonia.Media.Imaging.Bitmap(Path.Combine(AppContext.BaseDirectory, "Assets", "icon_on.png")); } catch { }
        p.Children.Add(img);
        var t = Ui.Label(tr("Welcome to PhoneCast"), 26, bold: true); t.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(t);
        var s = Ui.Label(tr("Your Android phone on this PC: its screen, notifications, messages, calls, photos and files. Let's connect it; it takes about two minutes."), Ui.Body, Ui.Sub, 480);
        s.TextAlignment = TextAlignment.Center; s.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(s);
        p.Children.Add(Ui.Label("📱  " + tr("Your Android phone (Android 11 or newer)") + "\n📶  " + tr("The phone and this PC on the same Wi-Fi for the first connection"), Ui.Body, null, 480));
        return p;
    }

    Control GetApp()
    {
        var p = Header(1, "Get PhoneCast on your phone", "Scan this code with the phone's camera. It downloads the app; then open the download to install it.");
        var right = Ui.Column(
            Ui.Label(tr("Android asks once whether your browser may install apps: allow it."), Ui.Body, null, 300),
            Ui.Label(tr("If Google Play Protect says “App blocked to protect your device”: open the Play Store → your profile picture → Play Protect → ⚙ → turn off “Scan apps with Play Protect”, install PhoneCast, then turn it back on."), Ui.Small, Ui.Sub, 300),
            Ui.Button(tr("Copy the download link"), () => PcClip.Set(ApkUrl)));
        p.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Children = { QrBox(ApkUrl), right } });
        return p;
    }

    Control Pair()
    {
        var p = Header(2, "Pair your phone", "Open PhoneCast on the phone and tap “Pair a computer” (or Settings → Scan a computer's QR code). Point the phone at this code.");
        Settings.Set("qrPaired", true);
        pairState = Ui.Label("", Ui.H2, null, 300);
        var right = Ui.Column(pairState,
            Ui.Label(tr("Pairing happens once. After that the phone and this PC find each other by themselves, at home and elsewhere, and everything between them is encrypted."), Ui.Body, Ui.Sub, 300),
            Ui.Label(tr("Keep this code private: it works like a password for this PC."), Ui.Small, Ui.Sub, 300));
        p.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Children = { QrBox(S.Link.PairCode()), right } });
        return p;
    }

    Control Perms()
    {
        var p = Header(3, "Allow PhoneCast on the phone", "On the phone, PhoneCast's Home tab lists what's still missing under “Finish setting up”. Tap each one; the checkmarks here follow.");
        permRows = new StackPanel { Spacing = 4 };
        var (card, body) = Ui.Card();
        body.Children.Add(permRows);
        p.Children.Add(card);
        return p;
    }

    Control Ready()
    {
        var p = new StackPanel { Spacing = 10, HorizontalAlignment = HorizontalAlignment.Center, Margin = new Thickness(0, 30, 0, 0) };
        var t = Ui.Label("✓", 48, Ui.Green, bold: true); t.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(t);
        var h = Ui.Label(tr("You're all set"), 24, bold: true); h.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(h);
        var s = Ui.Label(tr("PhoneCast keeps running in the tray. Want a quick look at what it can do?"), Ui.Body, Ui.Sub, 440);
        s.TextAlignment = TextAlignment.Center; s.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(s);
        var auto = Ui.Check(tr("Start PhoneCast automatically when I log in"), Autostart.Enabled, on => Autostart.Enabled = on);
        auto.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(auto);
        return p;
    }

    void Refresh()
    {
        if (pairState != null)
        {
            pairState.Text = S.Connected ? "✓  " + tr("Paired with {0}", S.PhoneName) : tr("Waiting for the phone…");
            pairState.Foreground = Ui.B(S.Connected ? Ui.Green : Ui.Text);
            next.IsEnabled = S.Connected; skip.IsVisible = !S.Connected;
            if (S.Connected && !advancing) { advancing = true; Store.Delay(1.2, () => Ui.Post(() => { advancing = false; if (step == 2) Go(3); })); }
        }
        if (permRows != null)
        {
            permRows.Children.Clear();
            foreach (var (k, title, why) in new[]
            {
                ("notifications", "Notifications", "Show the phone's notifications here"),
                ("control", "Mouse & keyboard", "Use the mirrored phone with this PC's mouse and keyboard"),
                ("sms", "Messages", "Read and write text messages"),
                ("calls", "Calls", "See and answer calls"),
                ("contacts", "Contacts", "Names instead of numbers"),
                ("photos", "Photos", "The phone's photos and videos"),
            })
            {
                bool ok = S.Perms.GetValueOrDefault(k);
                permRows.Children.Add(Ui.Label((ok ? "✓  " : "○  ") + tr(title) + "   —   " + tr(why), Ui.Body, ok ? Ui.Green : Ui.Sub));
            }
            if (!S.Connected) permRows.Children.Add(Ui.Label(tr("Connect the phone first (step 2) to see these."), Ui.Body, Ui.Orange));
        }
    }

    void Finish(bool tour)
    {
        Settings.Set("setupSeen", true);
        Close();
        MainForm.Open("overview");
        if (tour) Tour.Start(); else Tour.StartIfNew();
    }
}

/// The walkthrough: a card at the top of the window explains one page at a time (Next / Back / Skip; → ← Esc),
/// with that page open. Shown once per tour version; Settings → This PC and the tray menu replay it.
static class Tour
{
    const int Version = 1;
    record Step(string Section, string Title, string Text);

    static readonly Step[] Steps =
    {
        new("overview", "Welcome to PhoneCast", "Your phone, right on this PC: its screen, notifications, messages, calls, photos and files. Here's a quick look at the important parts."),
        new("overview", "Overview", "Phone and PC at a glance, with quick actions: find the phone, keep this PC awake, or continue the phone's web page here."),
        new("mirror", "Mirror", "See the phone's screen in a window and use it with your mouse and keyboard, games included."),
        new("notifications", "Notifications", "The phone's notifications arrive as desktop notifications. Reply, open them on the phone or clear them right there."),
        new("messages", "Messages", "Read and write the phone's text messages on this PC."),
        new("calls", "Calls", "See who's calling and answer or decline here; you talk on the phone or its headset."),
        new("photos", "Photos", "All the phone's photos and videos, to look at or save on this PC."),
        new("files", "Files", "Browse the phone's storage, download anything, and drop files on this window to put them on the phone."),
        new("apps", "Apps", "Open any of the phone's apps from the PC."),
        new("transfers", "Transfers", "Everything sent between the phone and the PC. On the phone: Share → PhoneCast."),
        new("agents", "Agents", "Your coding agents (Claude Code, Codex) in tmux on this PC: watch them, answer them and start new ones, here and from the phone."),
        new("settings", "Settings", "Notifications, the clipboard, keeping this PC awake, one keyboard and mouse for this PC and a Mac, Shortcuts for the phone, and more."),
        new("overview", "You're all set", "Replay this tour any time: Settings → This PC → Show the tour, or the tray icon."),
    };

    static int step = -1;
    static Border card;
    public static bool Running => step >= 0;

    public static void StartIfNew()
    {
        if (Settings.Int("tourSeen") >= Version) return;
        Store.Delay(0.9, Start);
    }

    public static void Start() => Ui.Post(() => { MainForm.Open(Steps[0].Section); Go(0); });

    static void Go(int i)
    {
        var f = MainForm.Instance;
        if (f == null) return;
        step = i;
        f.ShowSection(Steps[i].Section);
        var s = Steps[i];
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
        if (i < Steps.Length - 1) buttons.Children.Add(Ui.Button(tr("Skip"), Finish));
        if (i > 0) buttons.Children.Add(Ui.Button(tr("Back"), () => Go(step - 1)));
        buttons.Children.Add(Ui.Button(i == Steps.Length - 1 ? tr("Done") : i == 0 ? tr("Show me") : tr("Next"), Next, primary: true));
        var body = new DockPanel();
        DockPanel.SetDock(buttons, Dock.Right);
        body.Children.Add(buttons);
        body.Children.Add(new StackPanel
        {
            Children =
            {
                Ui.Label($"{i + 1} / {Steps.Length}", Ui.Small, Colors.White),
                new TextBlock { Text = tr(s.Title), FontSize = Ui.H2, FontWeight = FontWeight.SemiBold, Foreground = Brushes.White },
                new TextBlock { Text = tr(s.Text), FontSize = Ui.Body, Foreground = Brushes.White, TextWrapping = TextWrapping.Wrap, MaxWidth = 560 },
            },
        });
        card ??= new Border { Background = Ui.B(Ui.Accent), CornerRadius = new CornerRadius(10), Padding = new Thickness(16, 12), Margin = new Thickness(0, 0, 0, 12) };
        card.Child = body;
        f.ShowTourCard(card);
    }

    static void Next() { if (step < 0) return; if (step + 1 < Steps.Length) Go(step + 1); else Finish(); }

    public static void Finish()
    {
        step = -1;
        Settings.Set("tourSeen", Version);
        MainForm.Instance?.ShowTourCard(null);
    }

    public static void Key(Avalonia.Input.Key k)
    {
        if (step < 0) return;
        if (k == Avalonia.Input.Key.Right || k == Avalonia.Input.Key.Enter) Next();
        else if (k == Avalonia.Input.Key.Left && step > 0) Go(step - 1);
        else if (k == Avalonia.Input.Key.Escape) Finish();
    }
}
