using System.Drawing;
using System.Windows.Forms;
using QRCoder;

namespace PhoneCast;

/// First-time setup for someone new (the Windows half of the Mac's SetupAssistant.swift): get the app onto the
/// phone (a QR code that downloads it), pair by scanning this PC's code (moves on by itself once the phone
/// connects), allow what's needed on the phone (live checkmarks), then the tour. Opens by itself while no phone
/// is paired; the tray menu and Settings → This PC reopen it.
sealed class SetupForm : Form
{
    const string ApkUrl = "https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast.apk";
    static SetupForm open;
    /// No phone has linked yet: no phone key saved and no PIN (qrPaired alone only means a code was shown).
    public static bool Unpaired => Settings.Str("phoneKey") == null && string.IsNullOrEmpty(Settings.Str("pin"));

    public static void ShowIt() => Ui.Post(() =>
    {
        try
        {
            if (open == null || open.IsDisposed) open = new SetupForm();
            open.Show(); open.Activate();
        }
        catch (Exception e)
        {
            // never leave a new user without a way in: the old pairing dialog
            App.Log("setup: " + e);
            MainForm.Open("settings"); Store.Shared.Link.ShowPairing();
        }
    });

    /// First open of a PC with no paired phone.
    public static void ShowIfNew()
    {
        if (!Unpaired || Settings.Bool("setupSeen")) { Tour.StartIfNew(); return; }
        var t = new System.Windows.Forms.Timer { Interval = 700 };
        t.Tick += (_, _) => { t.Stop(); t.Dispose(); ShowIt(); };
        t.Start();
    }

    readonly Panel page = new() { Dock = DockStyle.Fill };
    readonly Panel bar = new() { Dock = DockStyle.Bottom };
    readonly Button back, skip, next;
    readonly Label dots = new() { AutoSize = true, Font = new Font("Segoe UI", 14f), ForeColor = Ui.Sub };
    readonly System.Windows.Forms.Timer live = new() { Interval = 1000 };
    int step;
    const int Steps = 5;
    Label pairState; FlowLayoutPanel permRows;
    bool advancing;

    SetupForm()
    {
        Text = tr("Set up PhoneCast");
        AutoScaleMode = AutoScaleMode.Dpi; Font = Ui.Body;
        BackColor = Ui.Bg; ForeColor = Ui.Text;
        FormBorderStyle = FormBorderStyle.FixedDialog; MaximizeBox = MinimizeBox = false;
        StartPosition = FormStartPosition.CenterScreen; ShowInTaskbar = true;
        Tray.SetFormIcon(this); Ui.Chrome(this);
        ClientSize = new Size(LogicalToDeviceUnits(660), LogicalToDeviceUnits(560));
        page.Padding = new Padding(D(36), D(30), D(36), D(10));
        bar.Height = D(64); bar.Padding = new Padding(D(24), D(14), D(24), D(14));
        back = Btn(tr("Back"), false); skip = Btn(tr("Skip for now"), false); next = Btn(tr("Get started"), true);
        var right = new FlowLayoutPanel { Dock = DockStyle.Right, FlowDirection = FlowDirection.RightToLeft, AutoSize = true, WrapContents = false, BackColor = Color.Transparent };
        right.Controls.AddRange(new Control[] { next, skip, back });
        bar.Controls.Add(right);
        bar.Controls.Add(dots);
        dots.Location = new Point(D(24), D(16));
        bar.Paint += (_, e) => { using var p = new Pen(Ui.Line); e.Graphics.DrawLine(p, 0, 0, bar.Width, 0); };
        Controls.Add(page); Controls.Add(bar);
        back.Click += (_, _) => Go(step - 1);
        skip.Click += (_, _) => Go(step + 1);
        next.Click += (_, _) => { if (step == Steps - 1) Finish(true); else Go(step + 1); };
        AcceptButton = next;
        live.Tick += (_, _) => Refresh_();
        live.Start();
        // closed early: it comes back at the next start until a phone is paired
        FormClosed += (_, _) => { live.Stop(); if (S.Connected) Settings.Set("setupSeen", true); };
        Go(0);
    }

    int D(int v) => LogicalToDeviceUnits(v);

    Button Btn(string t, bool accent)
    {
        var b = new Button { Text = t, AutoSize = true, FlatStyle = FlatStyle.Flat, Padding = new Padding(D(10), D(3), D(10), D(3)), Margin = new Padding(D(6), 0, 0, 0),
            Cursor = Cursors.Hand, BackColor = accent ? Ui.Accent : Ui.Hover, ForeColor = accent ? Ui.AccentText : Ui.Text, Font = new Font("Segoe UI Semibold", 9.5f) };
        b.FlatAppearance.BorderSize = accent ? 0 : 1; b.FlatAppearance.BorderColor = Ui.Line;
        return b;
    }

    void Finish(bool tour)
    {
        Settings.Set("setupSeen", true);
        Close();
        if (tour) Tour.Start(); else Tour.StartIfNew();
    }

    void Go(int s)
    {
        step = Math.Clamp(s, 0, Steps - 1);
        if (step == 2) S.Link.BeginQrPairing();   // the phone may scan the code from now on
        page.SuspendLayout();
        page.Controls.Clear();
        pairState = null; permRows = null;
        switch (step)
        {
            case 0: Welcome(); break;
            case 1: GetApp(); break;
            case 2: Pair(); break;
            case 3: PhonePerms(); break;
            default: Ready(); break;
        }
        page.ResumeLayout();
        dots.Text = string.Concat(Enumerable.Range(0, Steps).Select(i => i == step ? "● " : "○ "));
        back.Visible = step > 0 && step < Steps - 1;
        skip.Visible = step == 2 && !S.Connected;
        next.Text = step switch { 0 => tr("Get started"), 1 => tr("It's installed"), Steps - 1 => tr("Show me around"), _ => tr("Next") };
        next.Enabled = step != 2 || S.Connected;
        Refresh_();
    }

    static Store S => Store.Shared;

    // ---------- pieces ----------
    /// The page's usable width (from the form's fixed size, so it's right while the form is still being built).
    int PageW => Math.Max(D(300), ClientSize.Width - page.Padding.Horizontal);
    Label Text_(string t, Font f, Color c, int y, int w = 0) =>
        Add(new Label { Text = t, Font = f, ForeColor = c, AutoSize = true, MaximumSize = new Size(w > 0 ? w : PageW, 0), Location = new Point(page.Padding.Left, y) });
    T Add<T>(T c) where T : Control { page.Controls.Add(c); return c; }

    int Header(int? n, string title, string text)
    {
        int y = page.Padding.Top;
        if (n is int k) { Text_(tr("Step {0} of 3", k), new Font("Segoe UI Semibold", 9f), Ui.Accent, y); y += D(22); }
        var t = Text_(tr(title), new Font("Segoe UI", 18f, FontStyle.Bold), Ui.Text, y);
        var s = Text_(tr(text), Ui.Body, Ui.Sub, t.Bottom + D(6));
        return s.Bottom + D(18);
    }

    PictureBox Qr(string text, int x, int y)
    {
        using var gen = new QRCodeGenerator();
        using var data = gen.CreateQrCode(text, QRCodeGenerator.ECCLevel.M);
        var png = new PngByteQRCode(data).GetGraphic(8, new byte[] { 0, 0, 0 }, new byte[] { 255, 255, 255 }, true);
        return Add(new PictureBox { Image = Image.FromStream(new MemoryStream(png)), SizeMode = PictureBoxSizeMode.Zoom, BackColor = Color.White,
            Size = new Size(D(210), D(210)), Location = new Point(x, y), Padding = new Padding(D(8)) });
    }

    void Welcome()
    {
        var icon = Add(new PictureBox { Image = Icon?.ToBitmap(), SizeMode = PictureBoxSizeMode.Zoom, Size = new Size(D(88), D(88)) });
        icon.Location = new Point(((PageW + page.Padding.Horizontal) - icon.Width) / 2, D(46));
        var t = Text_(tr("Welcome to PhoneCast"), new Font("Segoe UI", 20f, FontStyle.Bold), Ui.Text, icon.Bottom + D(16));
        t.Left = ((PageW + page.Padding.Horizontal) - t.PreferredWidth) / 2;
        var s = Text_(tr("Your Android phone on this PC: its screen, notifications, messages, calls, photos and files. Let's connect it; it takes about two minutes."), Ui.Body, Ui.Sub, t.Bottom + D(10), D(460));
        s.TextAlign = ContentAlignment.TopCenter; s.Left = ((PageW + page.Padding.Horizontal) - s.Width) / 2;
        var n = Text_("📱  " + tr("Your Android phone (Android 11 or newer)") + "\n📶  " + tr("The phone and this PC on the same Wi-Fi for the first connection"), Ui.Body, Ui.Text, s.Bottom + D(20));
        n.Left = ((PageW + page.Padding.Horizontal) - n.PreferredWidth) / 2;
    }

    void GetApp()
    {
        int y = Header(1, "Get PhoneCast on your phone", "Scan this code with the phone's camera. It downloads the app; then open the download to install it.");
        var q = Qr(ApkUrl, page.Padding.Left, y);
        int x = q.Right + D(22), w = (PageW + page.Padding.Horizontal) - page.Padding.Right - x;
        var a = Text_(tr("Android asks once whether your browser may install apps: allow it."), Ui.Body, Ui.Text, y, w); a.Left = x;
        var b = Text_(tr("If Google Play Protect says “App blocked to protect your device”: open the Play Store → your profile picture → Play Protect → ⚙ → turn off “Scan apps with Play Protect”, install PhoneCast, then turn it back on. Android does this for apps from outside the Play Store that use Accessibility, which PhoneCast needs for mouse and keyboard."),
            Ui.Small, Ui.Sub, a.Bottom + D(12), w); b.Left = x;
        var copy = Add(Btn(tr("Copy the download link"), false)); copy.Location = new Point(x, b.Bottom + D(12));
        copy.Click += (_, _) => Clipboard.SetText(ApkUrl);
    }

    void Pair()
    {
        int y = Header(2, "Pair your phone", "Open PhoneCast on the phone and tap “Pair a computer” (or Settings → Scan a computer's QR code). Point the phone at this code.");
        var q = Qr(S.Link.PairCode(), page.Padding.Left, y);
        int x = q.Right + D(22), w = (PageW + page.Padding.Horizontal) - page.Padding.Right - x;
        pairState = Text_("", new Font("Segoe UI Semibold", 11f), Ui.Text, y, w); pairState.Left = x;
        var n = Text_(tr("Pairing happens once. After that the phone and this PC find each other by themselves, at home and elsewhere, and everything between them is encrypted."), Ui.Body, Ui.Sub, y + D(36), w); n.Left = x;
        var k = Text_(tr("Keep this code private: it works like a password for this PC."), Ui.Small, Ui.Sub, n.Bottom + D(12), w); k.Left = x;
    }

    void PhonePerms()
    {
        int y = Header(3, "Allow PhoneCast on the phone", "On the phone, PhoneCast's Home tab lists what's still missing under “Finish setting up”. Tap each one; the checkmarks here follow.");
        permRows = Add(new FlowLayoutPanel { FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoSize = true, BackColor = Ui.Card,
            Location = new Point(page.Padding.Left, y), Padding = new Padding(D(14), D(6), D(14), D(6)) });
    }

    void Ready()
    {
        var t = Text_("✓", new Font("Segoe UI", 44f, FontStyle.Bold), Ui.Green, D(50)); t.Left = ((PageW + page.Padding.Horizontal) - t.PreferredWidth) / 2;
        var h = Text_(tr("You're all set"), new Font("Segoe UI", 20f, FontStyle.Bold), Ui.Text, t.Bottom + D(8)); h.Left = ((PageW + page.Padding.Horizontal) - h.PreferredWidth) / 2;
        var s = Text_(tr("PhoneCast keeps running in the tray (next to the clock). Want a quick look at what it can do?"), Ui.Body, Ui.Sub, h.Bottom + D(10), D(440));
        s.TextAlign = ContentAlignment.TopCenter; s.Left = ((PageW + page.Padding.Horizontal) - s.Width) / 2;
        var auto = Add(Ui.Check(tr("Start PhoneCast automatically when I sign in to Windows"), Autostart.Enabled, on => Autostart.Enabled = on));
        auto.Location = new Point(((PageW + page.Padding.Horizontal) - auto.PreferredSize.Width) / 2, s.Bottom + D(14));
        var close = Add(new LinkLabel { Text = tr("Close"), AutoSize = true, LinkColor = Ui.Sub, LinkBehavior = LinkBehavior.NeverUnderline });
        close.Location = new Point(((PageW + page.Padding.Horizontal) - close.PreferredWidth) / 2, auto.Bottom + D(16));
        close.Click += (_, _) => Finish(false);
    }

    /// Live state (every second): the pairing status, the phone's permissions.
    void Refresh_()
    {
        if (pairState != null)
        {
            pairState.Text = S.Connected ? "✓  " + tr("Paired with {0}", S.PhoneName) : tr("Waiting for the phone…");
            pairState.ForeColor = S.Connected ? Ui.Green : Ui.Text;
            next.Enabled = S.Connected; skip.Visible = !S.Connected;
            if (S.Connected && !advancing)
            {
                advancing = true;
                var t = new System.Windows.Forms.Timer { Interval = 1200 };
                t.Tick += (_, _) => { t.Stop(); t.Dispose(); advancing = false; if (step == 2) Go(3); };
                t.Start();
            }
        }
        if (permRows != null)
        {
            var rows = new (string k, string title, string why)[]
            {
                ("notifications", "Notifications", "Show the phone's notifications here"),
                ("control", "Mouse & keyboard", "Use the mirrored phone with this PC's mouse and keyboard"),
                ("sms", "Messages", "Read and write text messages"),
                ("calls", "Calls", "See and answer calls"),
                ("contacts", "Contacts", "Names instead of numbers"),
                ("photos", "Photos", "The phone's photos and videos"),
            };
            permRows.SuspendLayout();
            permRows.Controls.Clear();
            foreach (var r in rows)
            {
                bool ok = S.Perms.GetValueOrDefault(r.k);
                permRows.Controls.Add(new Label { AutoSize = true, Margin = new Padding(0, D(5), 0, D(5)), ForeColor = ok ? Ui.Green : Ui.Sub,
                    Text = (ok ? "✓  " : "○  ") + tr(r.title) + "   —   " + tr(r.why), Font = Ui.Body });
            }
            if (!S.Connected) permRows.Controls.Add(new Label { AutoSize = true, ForeColor = Ui.Orange, Text = tr("Connect the phone first (step 2) to see these."), Margin = new Padding(0, D(8), 0, 0) });
            permRows.ResumeLayout();
        }
    }
}
