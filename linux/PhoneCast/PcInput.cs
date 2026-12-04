namespace PhoneCast;

/// The phone controlling this PC (the phone's PC tab): its touches, trackpad and keys become mouse and keyboard input
/// through two virtual uinput devices (an absolute pointer spanning the desktop and a keyboard), like the Mac's
/// MacScreen.input and the Windows PcInput. Key codes arrive as Mac key codes; ⌘ becomes Ctrl, ⌥ Alt, ⌃ Super.
/// Letters go to the key that types them on this keyboard layout (Ctrl+Z stays Ctrl+Z on a German keyboard).
static class PcInput
{
    static LNative.Uinput pointer, keyboard;
    static System.Drawing.Rectangle box;      // the desktop the absolute axes span
    static System.Drawing.Point lastPos;
    static double wheelRestX, wheelRestY;
    static Dictionary<char, (int key, int mods)> chars;
    static string error;

    static bool Ready()
    {
        if (pointer != null) return true;
        if (error != null) return false;
        try
        {
            box = Hypr.Desktop();
            pointer = new LNative.Uinput("PhoneCast pointer", new[] { (int)LNative.BTN_LEFT, LNative.BTN_RIGHT, LNative.BTN_MIDDLE },
                new[] { (int)LNative.REL_WHEEL, LNative.REL_HWHEEL, LNative.REL_WHEEL_HI_RES, LNative.REL_HWHEEL_HI_RES }, (box.Width - 1, box.Height - 1));
            keyboard = new LNative.Uinput("PhoneCast keyboard", Enumerable.Range(1, 248));
            var (l, v) = Hypr.KeyboardLayout();
            chars = LNative.CharMap(l, v);
            App.Log($"pcinput: virtual devices ready, desktop {box}, layout {l}{(v != "" ? "/" + v : "")} ({chars.Count} characters)");
            Thread.Sleep(150);   // the compositor needs a moment to pick up new devices
            return true;
        }
        catch (Exception e)
        {
            error = e.Message;
            App.Log("pcinput: " + e.Message);
            Banners.Info(tr("The phone can't control this PC"), e.Message);
            return false;
        }
    }

    public static void Handle(byte[] b)
    {
        if (b.Length == 0 || !Ready()) return;
        try
        {
            switch (b[0])
            {
                case 0: // move (absolute, 0..65535 of the screen shown on the phone)
                    if (b.Length >= 5) MoveAbs(U16(b, 1), U16(b, 3));
                    break;
                case 1: case 2: // button down / up at a position
                    if (b.Length >= 6) { MoveAbs(U16(b, 2), U16(b, 4)); Button(b[1] == 1, b[0] == 1); }
                    break;
                case 3: // scroll (pixels)
                    if (b.Length >= 5) Scroll(S16(b, 1), S16(b, 3));
                    break;
                case 4: // text (u8 mods, utf8)
                    if (b.Length >= 2)
                    {
                        var text = System.Text.Encoding.UTF8.GetString(b, 2, b.Length - 2);
                        if (b[1] != 0 && text.Length == 1) CharWithMods(text[0], b[1]);
                        else TypeText(text);
                    }
                    break;
                case 5: // key (u16 Mac key code, u8 mods)
                    if (b.Length >= 4) MacKey(U16(b, 1), b[3]);
                    break;
                case 6: // trackpad: move by dx, dy points from where the cursor is
                    if (b.Length >= 5) MoveRel(S16(b, 1), S16(b, 3));
                    break;
                case 7: // trackpad: button at the cursor (u8 button, u8 down)
                    if (b.Length >= 3) Button(b[1] == 1, b[2] == 1);
                    break;
            }
        }
        catch (Exception e) { App.Log("pcinput: " + e.Message); }
    }

    static int U16(byte[] b, int o) => b[o] << 8 | b[o + 1];
    static int S16(byte[] b, int o) => (short)(b[o] << 8 | b[o + 1]);

    // ---------- mouse ----------

    /// The screen the phone shows (the one PcScreen sends, else the focused one).
    static System.Drawing.Rectangle Shown => (PcScreen.ShownMonitor ?? Hypr.Focused).Rect;

    static void MoveAbs(int x, int y)
    {
        var s = Shown;
        Warp(s.X + x * (s.Width - 1) / 65535, s.Y + y * (s.Height - 1) / 65535);
    }

    static void Warp(int x, int y)
    {
        x = Math.Clamp(x, box.Left, box.Right - 1); y = Math.Clamp(y, box.Top, box.Bottom - 1);
        lastPos = new System.Drawing.Point(x, y);
        pointer.Emit(LNative.EV_ABS, LNative.ABS_X, x - box.X);
        pointer.Emit(LNative.EV_ABS, LNative.ABS_Y, y - box.Y);
        pointer.Sync();
    }

    static double lastRelAt;
    static void MoveRel(int dx, int dy)
    {
        // Mac points -> layout coordinates (Hyprland's are logical points already); ask where the cursor is now and
        // then, while the finger keeps moving, keep counting from our own last position
        double now = Environment.TickCount64 / 1000.0;
        if (now - lastRelAt > 0.5 && Hypr.Cursor() is System.Drawing.Point p) lastPos = p;
        lastRelAt = now;
        Warp(lastPos.X + dx, lastPos.Y + dy);
    }

    static void Button(bool right, bool down)
    {
        pointer.Emit(LNative.EV_KEY, right ? LNative.BTN_RIGHT : LNative.BTN_LEFT, down ? 1 : 0);
        pointer.Sync();
    }

    static void Scroll(int dx, int dy)
    {
        // pixels -> wheel (120 hi-res units = one notch ≈ 60 px); the phone sends the Mac's direction
        wheelRestY += dy * 2.0; wheelRestX += -dx * 2.0;
        int wy = (int)wheelRestY, wx = (int)wheelRestX;
        wheelRestY -= wy; wheelRestX -= wx;
        if (wy != 0) pointer.Emit(LNative.EV_REL, LNative.REL_WHEEL_HI_RES, wy);
        if (wx != 0) pointer.Emit(LNative.EV_REL, LNative.REL_HWHEEL_HI_RES, wx);
        if (wy != 0 || wx != 0) pointer.Sync();
    }

    // ---------- keyboard ----------

    static List<int> Mods(byte m)
    {
        var l = new List<int>();
        if ((m & 1) != 0) l.Add(LNative.KEY_LEFTCTRL);   // ⌘
        if ((m & 2) != 0) l.Add(LNative.KEY_LEFTALT);    // ⌥
        if ((m & 4) != 0) l.Add(LNative.KEY_LEFTMETA);   // ⌃
        if ((m & 8) != 0) l.Add(LNative.KEY_LEFTSHIFT);  // ⇧
        return l;
    }

    const int KEY_TAB = 15, KEY_Q = 16, KEY_SPACE = 57, KEY_BACKSPACE = 14, KEY_LEFT = 105, KEY_RIGHT = 106, KEY_HOME = 102, KEY_END = 107, KEY_ENTER = 28;

    static void MacKey(int mac, byte mods)
    {
        // letters and punctuation: the key that types that character here
        int key;
        var extra = new List<int>();
        if (LNative.MacToChar.TryGetValue(mac, out var ch) && chars.TryGetValue(ch, out var k) && (k.mods & 2) == 0) { key = k.key; if ((k.mods & 1) != 0) extra.Add(LNative.KEY_LEFTSHIFT); }
        else if (!LNative.MacToEvdev.TryGetValue(mac, out key)) return;
        bool cmd = (mods & 1) != 0;
        // Mac habits that mean something else here
        if (cmd && mac == 48) { Chord(new() { LNative.KEY_LEFTALT }, KEY_TAB); return; }                       // ⌘Tab -> Alt+Tab
        if (cmd && mac == 12) { if (Hypr.Available) Hypr.Dispatch("killactive", "hl.dsp.window.close()"); return; }            // ⌘Q -> close the window
        if (cmd && mac == 49) { Chord(new(), LNative.KEY_LEFTMETA); return; }                                  // ⌘Space -> the launcher (Super)
        if (cmd && (mac == 123 || mac == 124)) { Chord(Mods((byte)(mods & ~1)), mac == 123 ? KEY_HOME : KEY_END); return; } // ⌘←/→
        if ((mods & 2) != 0 && mac == 51) { Chord(new() { LNative.KEY_LEFTCTRL }, KEY_BACKSPACE); return; }   // ⌥⌫ -> Ctrl+Backspace
        var m = Mods(mods); foreach (var e in extra) if (!m.Contains(e)) m.Add(e);
        Chord(m, key);
    }

    static void CharWithMods(char c, byte mods)
    {
        if (!chars.TryGetValue(char.ToLowerInvariant(c), out var k) && !chars.TryGetValue(c, out k)) { TypeText(c.ToString()); return; }
        var m = Mods(mods);
        if ((k.mods & 1) != 0 && !m.Contains(LNative.KEY_LEFTSHIFT)) m.Add(LNative.KEY_LEFTSHIFT);
        if ((k.mods & 2) != 0) m.Add(LNative.KEY_RIGHTALT);
        if ((mods & 1) != 0 && k.key == KEY_Q && Hypr.Available) { Hypr.Dispatch("killactive", "hl.dsp.window.close()"); return; }
        Chord(m, k.key);
    }

    static void Chord(List<int> mods, int key)
    {
        foreach (var m in mods) keyboard.Emit(LNative.EV_KEY, (ushort)m, 1);
        if (mods.Count > 0) keyboard.Sync();
        keyboard.Emit(LNative.EV_KEY, (ushort)key, 1); keyboard.Sync();
        keyboard.Emit(LNative.EV_KEY, (ushort)key, 0); keyboard.Sync();
        for (int i = mods.Count - 1; i >= 0; i--) keyboard.Emit(LNative.EV_KEY, (ushort)mods[i], 0);
        if (mods.Count > 0) keyboard.Sync();
    }

    /// Text: characters this layout has go out as key presses; anything else (emoji, other scripts) through wtype
    /// (the Wayland virtual keyboard), which can type any character.
    static void TypeText(string s)
    {
        var rest = new System.Text.StringBuilder();
        void FlushRest()
        {
            if (rest.Length == 0) return;
            if (Hypr.Has("wtype")) Hypr.Run("wtype", "-- " + Quote(rest.ToString()), 5000);
            else App.Log("pcinput: can't type '" + rest + "' (install wtype)");
            rest.Clear();
        }
        foreach (var ch in s)
        {
            if (ch == '\n' || ch == '\r') { FlushRest(); Chord(new(), KEY_ENTER); continue; }
            if (chars.TryGetValue(ch, out var k))
            {
                FlushRest();
                var m = new List<int>();
                if ((k.mods & 1) != 0) m.Add(LNative.KEY_LEFTSHIFT);
                if ((k.mods & 2) != 0) m.Add(LNative.KEY_RIGHTALT);
                Chord(m, k.key);
            }
            else rest.Append(ch);
        }
        FlushRest();
    }

    static string Quote(string s) => "'" + s.Replace("'", "'\\''") + "'";

    // ---------- buttons on the phone's PC tab (MAC_ACTION) ----------

    const int KEY_MUTE = 113, KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115, KEY_NEXTSONG = 163, KEY_PLAYPAUSE = 164, KEY_PREVIOUSSONG = 165;

    /// [sendFile] sends a file to the phone (the screenshot).
    public static void Action(string a, Action<string> sendFile, Action<string> openOnPhone = null)
    {
        App.Log("pc action: " + a);
        switch (a)
        {
            case "volup": Media("wpctl", "set-volume -l 1.5 @DEFAULT_AUDIO_SINK@ 5%+", KEY_VOLUMEUP); return;
            case "voldown": Media("wpctl", "set-volume @DEFAULT_AUDIO_SINK@ 5%-", KEY_VOLUMEDOWN); return;
            case "mute": Media("wpctl", "set-mute @DEFAULT_AUDIO_SINK@ toggle", KEY_MUTE); return;
            case "play": Media("playerctl", "play-pause", KEY_PLAYPAUSE); return;
            case "next": Media("playerctl", "next", KEY_NEXTSONG); return;
            case "prev": Media("playerctl", "previous", KEY_PREVIOUSSONG); return;
            case "lock": AutoLock.LockNow(); return;
            case "displaysleep":
                if (Hypr.Available) Hypr.Dispatch("dpms off", "hl.dsp.dpms({ action = \"off\" })");
                else Hypr.Run("loginctl", "lock-session");
                return;
            case "screenshot":
                {
                    var path = Screenshot();
                    if (path != null) sendFile(path);
                    return;
                }
            case "tab":
                {
                    var url = BrowserTab.Current();
                    if (url == null) Banners.Info(tr("No browser tab found"), tr("Open the page in Chrome, Edge, Brave, Firefox or Opera on the PC first."));
                    else openOnPhone?.Invoke(url);
                    return;
                }
        }
        if (a.StartsWith("lidawake:")) { KeepAwake.Shared.Action(a[9..]); return; }
        if (a.StartsWith("shortcut:")) { Shortcuts.Run(a[9..]); return; }
        App.Log("pc action: unknown " + a);
    }

    /// The tool if it's there (PipeWire's wpctl, playerctl), else the media key.
    static void Media(string tool, string args, int key)
    {
        if (Hypr.Has(tool) && Hypr.Run(tool, args, 3000) != null) return;
        if (Ready()) Chord(new(), key);
    }

    /// The whole desktop (all screens) to Pictures/Screenshots.
    public static string Screenshot()
    {
        try
        {
            var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyPictures) is { Length: > 0 } pic ? pic
                : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Pictures"), "Screenshots");
            Directory.CreateDirectory(dir);
            var path = Path.Combine(dir, $"Screenshot {DateTime.Now:yyyy-MM-dd 'at' HH.mm.ss}.png");
            if (Hypr.Has("grim")) Hypr.Run("grim", "\"" + path + "\"", 10000);
            else if (Hypr.Has("spectacle")) Hypr.Run("spectacle", $"-b -n -f -o \"{path}\"", 10000);
            else if (Hypr.Has("gnome-screenshot")) Hypr.Run("gnome-screenshot", $"-f \"{path}\"", 10000);
            return File.Exists(path) ? path : null;
        }
        catch (Exception e) { App.Log("screenshot: " + e.Message); return null; }
    }
}
