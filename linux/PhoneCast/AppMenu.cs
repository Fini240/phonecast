using System.Runtime.InteropServices;
using SkiaSharp;

namespace PhoneCast;

/// The mirror window's menu bar on Linux: SDL windows have no native menu there, so PhoneCast draws the same menus
/// (Device, Game, View, Quality, Link, Help) at the top of the window itself, into the overlay texture. Clicks and
/// hovers on the bar and on an open menu are taken before they reach the phone. Hidden in full screen.
sealed unsafe partial class App
{
    sealed record MItem(M Id, string Text, string Key, bool Header = false, bool Sep = false);
    readonly List<(string title, List<MItem> items)> menus = new();
    int openMenu = -1, hoverItem = -1, hoverTitle = -1;
    readonly List<SKRect> titleRects = new();
    readonly List<(SKRect r, MItem it)> itemRects = new();
    SKRect dropRect;

    bool BarShown => !fullscreen && win != IntPtr.Zero;
    float BarH => BarShown ? 30 * Dpi : 0;

    void BuildMenu()
    {
        menus.Clear();
        void Sub(string title, params (M id, string text)[] items)
        {
            var l = new List<MItem>();
            foreach (var (id, raw) in items)
            {
                if (raw == "-") { l.Add(new MItem(0, "", "", Sep: true)); continue; }
                var parts = raw.Split('\t', 2);
                bool head = parts[0].StartsWith("#");
                l.Add(new MItem(id, tr(head ? parts[0][1..] : parts[0]), parts.Length > 1 ? parts[1] : "", Header: head));
            }
            menus.Add((tr(title.Replace("&", "")), l));
        }
        Sub("&Device",
            (M.Connect, "Connect…\tCtrl+K"), (M.Pair, "Pair with QR code…\tCtrl+P"), (M.Disconnect, "Disconnect\tCtrl+Shift+D"), (0, "-"),
            (M.Back, "Back\tCtrl+B"), (M.Home, "Home\tCtrl+H"), (M.Recents, "Recent apps\tCtrl+R"), (M.Notifications, "Notifications\tCtrl+N"), (M.QuickSettings, "Quick settings"), (0, "-"),
            (M.VolUp, "Volume up\tCtrl+Up"), (M.VolDown, "Volume down\tCtrl+Down"), (M.MutePhone, "Mute the phone"),
            (M.Screenshot, "Screenshot on the phone"), (M.LockPhone, "Lock the phone"), (M.PowerMenu, "Power menu"), (0, "-"),
            (M.OpenMain, "Open the PhoneCast window\tCtrl+Shift+M"), (M.CloseMirror, "Close the mirror"), (M.Quit, "Quit PhoneCast"));
        Sub("&Game",
            (M.EditMap, "Edit key map\tCtrl+E"), (M.Game, "Mouse aiming (game mode)\tCtrl+G"), (M.Typing, "Keys type text (instead of buttons)\tCtrl+T"),
            (M.Markers, "Show key markers in game mode\tCtrl+J"), (0, "-"), (M.SensUp, "Mouse-look faster\tCtrl+="), (M.SensDown, "Mouse-look slower\tCtrl+-"),
            (0, "-"), (M.ExportMap, "Export key map…"), (M.ImportMap, "Import key map…"), (M.ClearMap, "Clear key map"));
        Sub("&View",
            (M.Full, "Full screen\tF11"), (M.Fit, "Fit window to phone\tCtrl+0"), (0, "-"),
            (M.ScaleFit, "Fit — whole picture, black bars\tCtrl+1"), (M.ScaleFill, "Fill — no bars, crops the edges\tCtrl+2"), (M.ScaleStretch, "Stretch — no bars, distorts\tCtrl+3"),
            (0, "-"), (M.Mute, "Mute phone audio\tCtrl+M"), (M.Stats, "Show stats overlay (FPS, delay, phone heat)\tCtrl+O"));
        var q = new List<(M, string)> { (0, "#Resolution") };
        for (int i = 0; i < resolutions.Length; i++) q.Add((M.Res0 + i, resolutions[i].Item1));
        q.Add((0, "-")); q.Add((0, "#Bitrate"));
        for (int i = 0; i < bitrates.Length; i++) q.Add((M.Rate0 + i, $"{bitrates[i]} Mbit/s" + (bitrates[i] == 24 ? " (default)" : "")));
        q.Add((0, "-")); q.Add((0, "#Decoding"));
        q.Add((M.DecCpu, "Processor (default)")); q.Add((M.DecGpu, "Graphics card (VA-API)"));
        q.Add((0, "-")); q.Add((0, "#Phone screen shape"));
        q.Add((M.ShapeWhole, "Fit this screen — whole display")); q.Add((M.Shape169, "16:9")); q.Add((M.ShapeNormal, "Phone's normal shape"));
        q.Add((0, "#Sharpness (for the shapes above)"));
        q.Add((M.Sharp0, "Phone's own pixels (coolest)")); q.Add((M.Sharp2560, "Sharp — 2560 px wide")); q.Add((M.Sharp3200, "Sharpest — 3200 px wide (hotter)"));
        Sub("&Quality", q.ToArray());
        Sub("&Link",
            (M.LinkClip, "Send clipboard to the phone\tCtrl+Shift+C"), (M.LinkFiles, "Send files to the phone… (or drop them on the window)"), (0, "-"),
            (M.LinkPlay, "Play / pause the phone's music"), (M.LinkNext, "Next track"), (M.LinkPrev, "Previous track"), (0, "-"),
            (M.LinkRing, "Ring the phone"), (M.LinkLocate, "Show the phone on a map"), (0, "-"), (M.Record, "Record the mirror\tCtrl+Shift+R"));
        Sub("&Help", (M.Help, "Keyboard shortcuts\tCtrl+I"), (M.CheckUpdates, "Check for updates…"));
    }

    bool Checked(M id)
    {
        int res = Settings.Int("resolution", 0), sl = Settings.Int("shapeLong", 0);
        return id switch
        {
            M.Game => mode == Mode.Game, M.EditMap => mode == Mode.Edit, M.Markers => showMarkers, M.Typing => typing,
            M.Mute => audio.Muted, M.Stats => showStats, M.Full => fullscreen,
            M.ScaleFit => scale == Scale.Fit, M.ScaleFill => scale == Scale.Fill, M.ScaleStretch => scale == Scale.Stretch,
            >= M.Res0 and < M.Res0 + 4 => resolutions[(int)id - (int)M.Res0].Item2 == res,
            >= M.Rate0 and < M.Rate0 + 4 => bitrates[(int)id - (int)M.Rate0] == Bitrate,
            M.DecCpu => !dec.Hardware, M.DecGpu => dec.Hardware, M.Record => Recorder.Shared.Recording,
            M.Sharp0 => sl == 0, M.Sharp2560 => sl == 2560, M.Sharp3200 => sl == 3200,
            _ => false,
        };
    }

    void RefreshMenu() { overlayDirty = true; }

    // ---------- drawing (into the Skia overlay) ----------

    static SKTypeface face, faceBold;
    static SKTypeface Face(bool bold)
    {
        if (bold) return faceBold ??= SKTypeface.FromFamilyName("Inter", SKFontStyle.Bold) ?? SKTypeface.FromFamilyName(null, SKFontStyle.Bold);
        return face ??= SKTypeface.FromFamilyName("Inter") ?? SKTypeface.Default;
    }
    static SKPaint TextPaint(float size, SKColor c, bool bold = false) => new() { Typeface = Face(bold), TextSize = size, Color = c, IsAntialias = true, SubpixelText = true };

    void DrawMenuBar(SKCanvas g)
    {
        titleRects.Clear(); itemRects.Clear();
        if (!BarShown) return;
        float s = Dpi, h = BarH;
        using (var bg = new SKPaint { Color = new SKColor(30, 30, 33) }) g.DrawRect(0, 0, outW, h, bg);
        using (var line = new SKPaint { Color = new SKColor(60, 60, 66), StrokeWidth = 1 }) g.DrawLine(0, h - 0.5f, outW, h - 0.5f, line);
        using var tp = TextPaint(13 * s, new SKColor(235, 235, 240));
        float x = 6 * s;
        for (int i = 0; i < menus.Count; i++)
        {
            float w = tp.MeasureText(menus[i].title) + 20 * s;
            var r = new SKRect(x, 3 * s, x + w, h - 3 * s);
            titleRects.Add(r);
            if (i == openMenu || (openMenu < 0 && i == hoverTitle))
                using (var hb = new SKPaint { Color = i == openMenu ? new SKColor(70, 70, 78) : new SKColor(52, 52, 58), IsAntialias = true }) g.DrawRoundRect(r, 5 * s, 5 * s, hb);
            g.DrawText(menus[i].title, x + 10 * s, h / 2 + 4.5f * s, tp);
            x += w + 2 * s;
        }
        // mode hint on the right (game mode / typing), like the Windows title bar
        var hint = mode == Mode.Game ? tr("MOUSE AIMING (Esc to exit)") : mode == Mode.Edit ? tr("EDITING KEY MAP") : typing ? tr("TYPING (Ctrl+T for buttons)") : null;
        if (hint != null)
        {
            using var hp = TextPaint(11.5f * s, new SKColor(255, 200, 80), true);
            float hw = hp.MeasureText(hint);
            if (outW - hw - 12 * s > x) g.DrawText(hint, outW - hw - 12 * s, h / 2 + 4 * s, hp);
        }
        if (openMenu >= 0) DrawDropdown(g, s);
    }

    void DrawDropdown(SKCanvas g, float s)
    {
        var (_, items) = menus[openMenu];
        using var tp = TextPaint(13 * s, new SKColor(235, 235, 240));
        using var kp = TextPaint(12 * s, new SKColor(150, 150, 158));
        using var hp = TextPaint(11 * s, new SKColor(140, 140, 150), true);
        float rowH = 26 * s, sepH = 9 * s, padX = 30 * s;
        float wText = items.Max(i => (i.Header ? hp : tp).MeasureText(i.Text)), wKey = items.Max(i => kp.MeasureText(i.Key));
        float w = Math.Min(outW - 8 * s, padX + wText + (wKey > 0 ? 36 * s + wKey : 0) + 16 * s);
        float hgt = items.Sum(i => i.Sep ? sepH : rowH) + 10 * s;
        float x0 = Math.Min(titleRects[openMenu].Left, Math.Max(4 * s, outW - w - 4 * s)), y0 = BarH;
        dropRect = new SKRect(x0, y0, x0 + w, y0 + hgt);
        using (var sh = new SKPaint { Color = new SKColor(0, 0, 0, 90), IsAntialias = true, MaskFilter = SKMaskFilter.CreateBlur(SKBlurStyle.Normal, 6 * s) })
            g.DrawRoundRect(SKRect.Inflate(dropRect, 2 * s, 2 * s), 8 * s, 8 * s, sh);
        using (var bg = new SKPaint { Color = new SKColor(44, 44, 48), IsAntialias = true }) g.DrawRoundRect(dropRect, 8 * s, 8 * s, bg);
        using (var bd = new SKPaint { Color = new SKColor(70, 70, 76), IsAntialias = true, Style = SKPaintStyle.Stroke, StrokeWidth = 1 }) g.DrawRoundRect(dropRect, 8 * s, 8 * s, bd);
        float y = y0 + 5 * s;
        for (int i = 0; i < items.Count; i++)
        {
            var it = items[i];
            if (it.Sep)
            {
                using var lp = new SKPaint { Color = new SKColor(70, 70, 76), StrokeWidth = 1 };
                g.DrawLine(x0 + 10 * s, y + sepH / 2, x0 + w - 10 * s, y + sepH / 2, lp);
                y += sepH; continue;
            }
            var r = new SKRect(x0 + 4 * s, y, x0 + w - 4 * s, y + rowH);
            if (!it.Header)
            {
                itemRects.Add((r, it));
                if (i == hoverItem) using (var hb = new SKPaint { Color = new SKColor(0, 95, 184), IsAntialias = true }) g.DrawRoundRect(r, 5 * s, 5 * s, hb);
                if (Checked(it.Id)) g.DrawText("✓", x0 + 11 * s, y + rowH / 2 + 4.5f * s, tp);
                g.DrawText(it.Text, x0 + padX, y + rowH / 2 + 4.5f * s, tp);
                if (it.Key != "") g.DrawText(it.Key, x0 + w - 14 * s - kp.MeasureText(it.Key), y + rowH / 2 + 4 * s, kp);
            }
            else g.DrawText(it.Text.ToUpperInvariant(), x0 + padX - 18 * s, y + rowH / 2 + 4 * s, hp);
            y += rowH;
        }
    }

    // ---------- mouse on the bar / menu: true = taken ----------

    bool MenuMouse(int wx, int wy, int button, bool down, bool move)
    {
        if (!BarShown) { if (openMenu >= 0) { openMenu = -1; overlayDirty = true; } return false; }
        var (px, py) = ToPx(wx, wy);
        var p = new SKPoint((float)px, (float)py);
        int title = titleRects.FindIndex(r => r.Contains(p));
        if (move)
        {
            int ht = py < BarH ? title : -1;
            int hi = -1;
            if (openMenu >= 0)
            {
                if (title >= 0 && title != openMenu) { openMenu = title; hoverItem = -1; overlayDirty = true; return true; }
                var idx = itemRects.FindIndex(x => x.r.Contains(p));
                if (idx >= 0) hi = menus[openMenu].items.IndexOf(itemRects[idx].it);
            }
            if (ht != hoverTitle || hi != hoverItem) { hoverTitle = ht; hoverItem = hi; overlayDirty = true; }
            return openMenu >= 0 || py < BarH;
        }
        if (openMenu >= 0)
        {
            if (!down) return true;
            if (title >= 0) { openMenu = title == openMenu ? -1 : title; hoverItem = -1; overlayDirty = true; return true; }
            var hit = itemRects.FirstOrDefault(x => x.r.Contains(p));
            openMenu = -1; hoverItem = -1; overlayDirty = true;
            if (hit.it != null && button == 1) { var id = (int)hit.it.Id; Post(() => MenuCommand(id)); }
            return true;
        }
        if (py < BarH)
        {
            if (down && title >= 0 && button == 1) { openMenu = title; hoverItem = -1; overlayDirty = true; ReleaseAll(); }
            return true;
        }
        return false;
    }

    /// Keys while a menu is open: Esc closes, arrows move, Enter picks. True = taken.
    bool MenuKey(int scancode)
    {
        if (openMenu < 0) return false;
        var items = menus[openMenu].items;
        int Step(int from, int d)
        {
            for (int k = 0, i = from; k < items.Count; k++) { i = (i + d + items.Count) % items.Count; if (!items[i].Sep && !items[i].Header) return i; }
            return from;
        }
        switch (scancode)
        {
            case 41: openMenu = -1; break;                                                // Esc
            case 81: hoverItem = Step(hoverItem < 0 ? -1 : hoverItem, 1); break;          // Down
            case 82: hoverItem = Step(hoverItem < 0 ? 0 : hoverItem, -1); break;          // Up
            case 79: openMenu = (openMenu + 1) % menus.Count; hoverItem = -1; break;     // Right
            case 80: openMenu = (openMenu + menus.Count - 1) % menus.Count; hoverItem = -1; break; // Left
            case 40: case 88:                                                             // Enter
                if (hoverItem >= 0 && !items[hoverItem].Sep && !items[hoverItem].Header) { var id = (int)items[hoverItem].Id; Post(() => MenuCommand(id)); }
                openMenu = -1; break;
            default: return true;
        }
        overlayDirty = true;
        return true;
    }

    // ---------- SDL: premultiplied blending for the Skia overlay ----------
    [DllImport("SDL2")] static extern int SDL_ComposeCustomBlendMode(int srcColor, int dstColor, int colorOp, int srcAlpha, int dstAlpha, int alphaOp);
    static int PremulBlend() => SDL_ComposeCustomBlendMode(2 /*ONE*/, 6 /*ONE_MINUS_SRC_ALPHA*/, 1 /*ADD*/, 2, 6, 1);
}
