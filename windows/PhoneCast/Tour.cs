using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace PhoneCast;

/// The first-open walkthrough (the Windows half of the Mac's Tour.swift): the window dims, one part at a time is
/// left clear with a white frame, and a card in PhoneCast's own colours with an arrow says what it does
/// (Next / Back / Skip; → ← Enter Esc). Each step opens its page. Shown once per tour version; Settings → This PC
/// and the tray menu replay it.
static class Tour
{
    const int Version = 1;
    record Step(string Target, string Section, string Title, string Text);

    static readonly Step[] Steps =
    {
        new(null, "overview", "Welcome to PhoneCast", "Your phone, right on this PC: its screen, notifications, messages, calls, photos and files. Here's a quick look at the important parts."),
        new("phone", "overview", "Your phone", "Shows whether the phone is linked, with its battery and connection. Everything works over Wi-Fi, no cable needed."),
        new("overview", "overview", "Overview", "Phone and PC at a glance, with quick actions: send files or the clipboard, find the phone, or continue the phone's web page here."),
        new("mirror", "mirror", "Mirror", "See the phone's screen in a window and use it with your mouse and keyboard, games included."),
        new("notifications", "notifications", "Notifications", "The phone's notifications arrive as normal Windows notifications. Reply, open them on the phone or clear them right there."),
        new("messages", "messages", "Messages", "Read and write the phone's text messages on this PC."),
        new("calls", "calls", "Calls", "See who's calling and answer or decline here; you talk on the phone or its headset."),
        new("photos", "photos", "Photos", "All the phone's photos and videos, to look at or save on this PC."),
        new("files", "files", "Files", "Browse the phone's storage, download anything, and drop files on this window to put them on the phone."),
        new("apps", "apps", "Apps", "Open any of the phone's apps from the PC."),
        new("transfers", "transfers", "Transfers", "Everything sent between the phone and the PC. On the phone: Share → PhoneCast."),
        new("settings", "settings", "Settings", "Notifications, the clipboard, keeping this PC awake, one keyboard and mouse for this PC and a Mac, and more."),
        new(null, "overview", "You're all set", "Replay this tour any time: Settings → This PC → Show the tour, or the tray icon."),
    };

    static Overlay overlay;
    static Bubble bubble;
    static int step = -1;
    public static bool Running => step >= 0;

    /// First open (and after a new tour version).
    public static void StartIfNew()
    {
        if (Settings.Int("tourSeen") >= Version) return;
        var t = new System.Windows.Forms.Timer { Interval = 900 };
        t.Tick += (_, _) => { t.Stop(); t.Dispose(); Start(); };
        t.Start();
    }

    public static void Start() => Ui.Post(() =>
    {
        MainForm.Open(Steps[0].Section);
        var f = MainForm.Instance;
        if (f == null) return;
        if (overlay == null)
        {
            overlay = new Overlay { Owner = f };
            bubble = new Bubble { Owner = overlay };
            f.Move += (_, _) => Place();
            f.Resize += (_, _) => { if (f.WindowState == FormWindowState.Minimized) Finish(); else Place(); };
            f.FormClosing += (_, _) => Finish();
        }
        Go(0);
    });

    static void Go(int i)
    {
        step = i;
        MainForm.Instance.ShowSection(Steps[i].Section);
        if (!overlay.Visible) overlay.Show(MainForm.Instance);
        bubble.Fill(Steps[i], i, Steps.Length);
        if (!bubble.Visible) bubble.Show(overlay);
        Place();
        bubble.Activate();
    }

    public static void Next() { if (step < 0) return; if (step + 1 < Steps.Length) Go(step + 1); else Finish(); }
    public static void Back() { if (step > 0) Go(step - 1); }

    public static void Finish()
    {
        if (step < 0) return;
        step = -1;
        Settings.Set("tourSeen", Version);
        bubble?.Hide(); overlay?.Hide();
        var paired = Settings.Bool("qrPaired") || Settings.Str("pin") != null;
        MainForm.Instance?.ShowSection(paired ? "overview" : "settings");   // a PC that isn't paired yet goes on to pairing
        MainForm.Instance?.Activate();
    }

    /// Lays out the dimming, the hole and the card for the current step (screen pixels).
    static void Place()
    {
        if (step < 0 || MainForm.Instance is not MainForm f) return;
        var area = f.RectangleToScreen(f.ClientRectangle);
        float k = f.DeviceDpi / 96f;
        int Px(float v) => (int)(v * k);
        Rectangle? hole = Steps[step].Target is string t ? f.TourTarget(t) : null;
        if (hole is Rectangle h0) hole = Rectangle.Inflate(h0, Px(4), Px(2));
        bubble.Width = Px(360);
        bubble.PerformLayout();
        var bs = bubble.PreferredSizeFor(Px(360));
        int arrow = Px(12), gap = Px(6);
        Point at;
        bool right = true;
        if (hole is Rectangle h)
        {
            right = h.Right + arrow + gap + bs.Width < area.Right;
            int x = right ? h.Right + arrow + gap : h.Left - arrow - gap - bs.Width;
            int y = Math.Clamp(h.Top + h.Height / 2 - bs.Height / 2, area.Top + Px(12), area.Bottom - bs.Height - Px(12));
            at = new Point(x, y);
        }
        else at = new Point(area.Left + (area.Width - bs.Width) / 2, area.Top + (area.Height - bs.Height) / 2);
        bubble.Bounds = new Rectangle(at, bs);
        overlay.Render(area, hole, new Rectangle(at, bs), right, arrow, k);
    }

    // ---------- the dimming: one per-pixel-alpha window (clear where the highlighted part is) ----------
    sealed class Overlay : Form
    {
        public Overlay() { FormBorderStyle = FormBorderStyle.None; ShowInTaskbar = false; StartPosition = FormStartPosition.Manual; }
        protected override bool ShowWithoutActivation => true;
        protected override CreateParams CreateParams { get { var c = base.CreateParams; c.ExStyle |= 0x80000 /* LAYERED */ | 0x80 /* TOOLWINDOW */; return c; } }

        public void Render(Rectangle area, Rectangle? hole, Rectangle card, bool arrowLeft, int arrow, float k)
        {
            using var bmp = new Bitmap(Math.Max(1, area.Width), Math.Max(1, area.Height), PixelFormat.Format32bppArgb);
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.FromArgb(150, 0, 0, 0));
                if (hole is Rectangle h)
                {
                    var r = new Rectangle(h.X - area.X, h.Y - area.Y, h.Width, h.Height);
                    using var path = Ui.Round(r, 7 * k);
                    g.CompositingMode = CompositingMode.SourceCopy;
                    using (var clear = new SolidBrush(Color.FromArgb(0, 0, 0, 0))) g.FillPath(clear, path);
                    g.CompositingMode = CompositingMode.SourceOver;
                    using (var pen = new Pen(Color.FromArgb(235, 255, 255, 255), 2 * k)) g.DrawPath(pen, path);
                    // the card's arrow, pointing at the highlighted part
                    int cy = Math.Clamp(h.Y + h.Height / 2, card.Top + (int)(20 * k), card.Bottom - (int)(20 * k)) - area.Y;
                    int ex = (arrowLeft ? card.Left : card.Right) - area.X;
                    int tip = arrowLeft ? ex - arrow : ex + arrow;
                    using var b = new SolidBrush(Ui.Card);
                    g.FillPolygon(b, new[] { new Point(ex, cy - arrow), new Point(tip, cy), new Point(ex, cy + arrow) });
                }
            }
            Bounds = area;
            Apply(bmp, area.Location);
        }

        void Apply(Bitmap bmp, Point at)
        {
            IntPtr screen = GetDC(IntPtr.Zero), mem = CreateCompatibleDC(screen), hb = IntPtr.Zero, old = IntPtr.Zero;
            try
            {
                hb = bmp.GetHbitmap(Color.FromArgb(0));
                old = SelectObject(mem, hb);
                var size = new SIZE { cx = bmp.Width, cy = bmp.Height };
                var src = new POINT(); var dst = new POINT { x = at.X, y = at.Y };
                var blend = new BLENDFUNCTION { BlendOp = 0, BlendFlags = 0, SourceConstantAlpha = 255, AlphaFormat = 1 };
                UpdateLayeredWindow(Handle, screen, ref dst, ref size, mem, ref src, 0, ref blend, 2 /* ULW_ALPHA */);
            }
            finally
            {
                ReleaseDC(IntPtr.Zero, screen);
                if (hb != IntPtr.Zero) { SelectObject(mem, old); DeleteObject(hb); }
                DeleteDC(mem);
            }
        }

        [StructLayout(LayoutKind.Sequential)] struct POINT { public int x, y; }
        [StructLayout(LayoutKind.Sequential)] struct SIZE { public int cx, cy; }
        [StructLayout(LayoutKind.Sequential, Pack = 1)] struct BLENDFUNCTION { public byte BlendOp, BlendFlags, SourceConstantAlpha, AlphaFormat; }
        [DllImport("user32", SetLastError = true)] static extern bool UpdateLayeredWindow(IntPtr h, IntPtr dst, ref POINT pd, ref SIZE s, IntPtr src, ref POINT ps, int key, ref BLENDFUNCTION b, int flags);
        [DllImport("user32")] static extern IntPtr GetDC(IntPtr h);
        [DllImport("user32")] static extern int ReleaseDC(IntPtr h, IntPtr dc);
        [DllImport("gdi32")] static extern IntPtr CreateCompatibleDC(IntPtr dc);
        [DllImport("gdi32")] static extern bool DeleteDC(IntPtr dc);
        [DllImport("gdi32")] static extern IntPtr SelectObject(IntPtr dc, IntPtr o);
        [DllImport("gdi32")] static extern bool DeleteObject(IntPtr o);
    }

    // ---------- the card: PhoneCast's card colours, accent button ----------
    sealed class Bubble : Form
    {
        readonly Label title = new() { AutoSize = true, Font = new Font("Segoe UI Semibold", 12f), ForeColor = Ui.Text, BackColor = Color.Transparent };
        readonly Label text = new() { AutoSize = true, Font = Ui.Body, ForeColor = Ui.Sub, BackColor = Color.Transparent };
        readonly Label count = new() { AutoSize = true, Font = Ui.Small, ForeColor = Ui.Sub, BackColor = Color.Transparent };
        readonly LinkLabel skip = new() { AutoSize = true, Font = Ui.Body, LinkColor = Ui.Sub, ActiveLinkColor = Ui.Text, LinkBehavior = LinkBehavior.NeverUnderline, BackColor = Color.Transparent };
        readonly Button back = new(), next = new();
        int pad;

        public Bubble()
        {
            FormBorderStyle = FormBorderStyle.None; ShowInTaskbar = false; StartPosition = FormStartPosition.Manual;
            BackColor = Ui.Card; KeyPreview = true; AutoScaleMode = AutoScaleMode.Dpi;
            Ui.Chrome(this, round: true);
            foreach (var (b, accent) in new[] { (back, false), (next, true) })
            {
                b.FlatStyle = FlatStyle.Flat; b.FlatAppearance.BorderSize = accent ? 0 : 1; b.FlatAppearance.BorderColor = Ui.Line;
                b.BackColor = accent ? Ui.Accent : Ui.Hover; b.ForeColor = accent ? Ui.AccentText : Ui.Text;
                b.Font = new Font("Segoe UI Semibold", 9.5f); b.AutoSize = true; b.Cursor = Cursors.Hand; b.TabStop = false;
            }
            skip.Text = tr("Skip");
            back.Text = tr("Back");
            skip.Click += (_, _) => Finish();
            back.Click += (_, _) => Back();
            next.Click += (_, _) => Next();
            Controls.AddRange(new Control[] { title, text, count, skip, back, next });
            KeyDown += (_, e) =>
            {
                if (e.KeyCode is Keys.Right or Keys.Enter or Keys.Space) { Next(); e.Handled = true; }
                else if (e.KeyCode == Keys.Left) { Back(); e.Handled = true; }
                else if (e.KeyCode == Keys.Escape) { Finish(); e.Handled = true; }
            };
        }
        protected override bool ShowWithoutActivation => false;
        protected override CreateParams CreateParams { get { var c = base.CreateParams; c.ExStyle |= 0x80 /* TOOLWINDOW */; c.ClassStyle |= 0x20000 /* DROPSHADOW */; return c; } }

        public void Fill(Step s, int i, int n)
        {
            title.Text = tr(s.Title);
            text.Text = tr(s.Text);
            count.Text = $"{i + 1} / {n}";
            skip.Visible = i < n - 1;
            back.Visible = i > 0;
            next.Text = i == n - 1 ? tr("Done") : i == 0 ? tr("Show me") : tr("Next");
        }

        /// Lays the controls out for [w] pixels and returns the card's size.
        public Size PreferredSizeFor(int w)
        {
            float k = DeviceDpi / 96f;
            pad = (int)(18 * k);
            int inner = w - 2 * pad;
            title.MaximumSize = new Size(inner, 0); text.MaximumSize = new Size(inner, 0);
            title.Location = new Point(pad, pad);
            text.Location = new Point(pad, title.Bottom + (int)(6 * k));
            int row = text.Bottom + (int)(14 * k);
            next.Padding = back.Padding = new Padding((int)(8 * k), (int)(2 * k), (int)(8 * k), (int)(2 * k));
            int bh = Math.Max(next.PreferredSize.Height, back.PreferredSize.Height);
            int x = w - pad;
            next.Size = next.PreferredSize; x -= next.Width; next.Location = new Point(x, row);
            if (back.Visible) { back.Size = back.PreferredSize; x -= back.Width + (int)(8 * k); back.Location = new Point(x, row); }
            if (skip.Visible) { x -= skip.PreferredWidth + (int)(12 * k); skip.Location = new Point(x, row + (bh - skip.PreferredHeight) / 2); }
            count.Location = new Point(pad, row + (bh - count.PreferredHeight) / 2);
            return new Size(w, row + bh + pad);
        }
    }
}
