using System.Collections.Concurrent;
using System.Diagnostics;
using System.Drawing;
using System.Net;
using SkiaSharp;
using System.Text;
using FFmpeg.AutoGen;

namespace PhoneCast;

enum Mode { Normal, Game, Edit }
enum Scale { Fit = 0, Fill = 1, Stretch = 2 }

sealed unsafe partial class App
{
    // ---------- window / rendering ----------
    IntPtr win, ren;
    IntPtr videoTex, overlayTex;
    uint videoFmt; int texW, texH;
    int outW, outH;
    SKBitmap overlayBmp;
    bool overlayDirty = true, hasOverlay, needRender = true, fullscreen;
    uint wakeEvent;
    int wakePending;

    // ---------- media / connection ----------
    readonly H264Decoder dec;
    readonly AudioSink audio = new();
    readonly MdnsBrowser mdns = new();
    Link link;
    UdpVideoIn udp;
    bool udpActive;
    double udpOnAt;
    readonly ConcurrentQueue<(byte type, byte[] p, Link from)> videoQ = new();
    readonly ConcurrentQueue<Action> mainQ = new();

    int videoW = 1080, videoH = 2340;
    bool sizedOnce;
    bool controlAvailable;
    string stateText = "Not connected", deviceLabel = "", message = "Not connected\nCtrl+K to connect";
    bool wantConnected, viaUSB, usbBusy, linkWasReady;
    double usbRetryAt, retryDelay = 2, lastPong, rttMs, lastFrameAt;
    int wifiIndex, fps, lastFrames, resyncs;
    readonly List<double> stutters = new();
    Health health;
    sealed class Health { public double TempC, Watts; public int Battery, Thermal, Headroom; public bool Plugged; public double? CpuC, GpuC; }

    // ---------- input ----------
    Mode mode = Mode.Normal;
    Scale scale = (Scale)Settings.Int("scale", 0);
    bool typing, showMarkers = true, showStats = Settings.Bool("statsOverlay", false);
    KeyMap map = KeyMap.Load("").map;
    bool leftDown, scrolling;
    NPoint scrollPos = new(0, 0);
    double scrollLastAt;
    readonly Dictionary<string, byte> held = new();
    readonly List<byte> freeIds = new() { 2, 3, 4, 5, 6, 7, 8 };
    readonly HashSet<int> joyKeys = new();
    bool joyDown, lookDown;
    NPoint lookPos = new(0, 0), joyTarget, pending, hover;
    double lookHoldUntil;
    bool lookFlushPending;
    readonly Dictionary<string, double> pressedAt = new();
    string dragging;
    double suppressTextUntil;
    const byte JoyId = 1, LookId = 9, MouseId = 0, ScrollId = 8;
    const double MinPress = 0.06;
    static readonly Dictionary<int, (double, double)> Wasd = new() { [26] = (0, -1), [4] = (-1, 0), [22] = (0, 1), [7] = (1, 0) };
    static readonly int[] WasdKeys = { 26, 4, 22, 7 };
    static readonly Dictionary<int, int> Canonical = new() { [229] = 225, [228] = 224, [230] = 226 };

    // ---------- timers ----------
    readonly List<(double due, Action a)> timers = new();
    static double Now => Stopwatch.GetTimestamp() / (double)Stopwatch.Frequency;
    void After(double s, Action a) => timers.Add((Now + s, a));

    static readonly string LogPath = Path.Combine(Settings.LogDir, "phonecast.log");
    static readonly string LagLog = Path.Combine(Settings.LogDir, "lag.log");
    public static void Log(string s)
    {
        try { File.AppendAllText(LogPath, $"{DateTime.Now:HH:mm:ss.fff} {s}\n"); } catch { }
        LogTap?.Invoke(s);
    }
    public static Action<string> LogTap;

    static readonly bool NoUsb = Environment.GetEnvironmentVariable("PHONECAST_NO_USB") != null;
    static readonly string TestHost = Environment.GetEnvironmentVariable("PHONECAST_TEST_HOST");

    readonly (string, int)[] resolutions = { ("Match this screen (sharpest)", 0), ("1440p", 1440), ("1080p", 1080), ("720p (fastest)", 720) };
    readonly int[] bitrates = { 8, 16, 24, 40 };
    int Bitrate { get { int b = Settings.Int("bitrate", 0); return b == 0 ? 24 : b; } }

    /// Started at sign-in (Run key "--tray"): no window, just the tray icon.
    public static bool StartInTray;

    public App()
    {
        try { if (new FileInfo(LogPath).Length > 4 << 20) File.Delete(LogPath); } catch { }
        Log($"---- PhoneCast {Version} for Linux starting ({Hypr.DesktopName})");
        ffmpeg.RootPath = Directory.Exists(Path.Combine(AppContext.BaseDirectory, "ffmpeg")) ? Path.Combine(AppContext.BaseDirectory, "ffmpeg") : "/usr/lib";
        FfmpegLinux.Setup();
        dec = new H264Decoder();
        dec.OnNeedKeyframe = () => link?.Send(CT.Keyframe);
        Log($"decoder: {(dec.Hardware ? "VA-API hardware" : "software")}");
    }

    // =====================================================================
    public void Run()
    {
        Sdl.Hint("SDL_VIDEO_WAYLAND_ALLOW_LIBDECOR", "1");
        Sdl.Hint("SDL_APP_NAME", "PhoneCast");
        Sdl.Hint("SDL_VIDEO_X11_WMCLASS", "phonecast-mirror");
        Sdl.Hint("SDL_VIDEO_WAYLAND_WMCLASS", "phonecast-mirror");
        Sdl.Hint("SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS", "0");
        Sdl.Hint("SDL_MOUSE_FOCUS_CLICKTHROUGH", "1");
        Sdl.Hint("SDL_MOUSE_RELATIVE_MODE_CENTER", "1");
        Sdl.Hint("SDL_WINDOWS_NO_CLOSE_ON_ALT_F4", "1");
        Sdl.Hint("SDL_JOYSTICK_ALLOW_BACKGROUND_EVENTS", "0");
        if (Sdl.SDL_Init(Sdl.INIT_VIDEO | Sdl.INIT_AUDIO | Sdl.INIT_EVENTS | Sdl.INIT_GAMECONTROLLER) != 0) { Log("SDL failed: " + Sdl.Error); Console.Error.WriteLine("SDL failed: " + Sdl.Error); return; }
        int w = Settings.Int("winW", 420), h = Settings.Int("winH", 860);
        int x = Settings.Has("winX") ? Settings.Int("winX") : Sdl.WINDOWPOS_CENTERED, y = Settings.Has("winY") ? Settings.Int("winY") : Sdl.WINDOWPOS_CENTERED;
        win = Sdl.CreateWindow("PhoneCast", x, y, w, h, Sdl.WINDOW_RESIZABLE | Sdl.WINDOW_HIDDEN);
        Sdl.SDL_SetWindowMinimumSize(win, 200, 200);
        BuildMenu();
        WindowIcon(false);
        // the PhoneCast window, banners and tray run on their own thread; the mirror window stays hidden until it is used
        Ui.Start(() =>
        {
            Store.Shared.Link = this;
            Tray.Start();
            ClipboardSync.Start();
            PcStats.Start();
            KeepAwake.Shared.Start();
            Single.Listen();
            Desk.InputWatch.Start();
            AgentHub.Shared.Start();   // idle time (auto-lock, "away" on the phone) from the real keyboards and mice
            PhoneWeb.Apply();
            Hypr.WindowRules();
            Autostart.DefaultOnce();
            if (!StartInTray) MainForm.Open(Environment.GetEnvironmentVariable("PHONECAST_PANE"));   // PHONECAST_PANE=settings (tests)
            // started by "Send to" while PhoneCast wasn't running: send once the phone is linked
            if (StartArgs.Contains("--send")) SendWhenLinked(StartArgs, 0);
        });
        After(5, () => Ui.Post(Updater.Start));   // now and every 6 hours; a pop-up when there's a new version
        SelfTest();
        if (Environment.GetEnvironmentVariable("PHONECAST_SELFTEST") == "mirror") After(2, () => { ShowMirrorWindow(); overlayDirty = true; });
        ren = Sdl.SDL_CreateRenderer(win, -1, Sdl.RENDERER_ACCELERATED);
        Sdl.SDL_RenderSetVSync(ren, 0);
        Sdl.SDL_EventState(Sdl.SYSWMEVENT, 1);
        wakeEvent = Sdl.SDL_RegisterEvents(1);
        Sdl.SDL_StartTextInput();
        Log($"window {w}x{h}, video {Sdl.VideoDriver()}, renderer {(ren != IntPtr.Zero ? "ok" : Sdl.Error)}");

        mdns.Start();
        double nextFps = Now + 1, nextPing = Now + 0.5, nextCable = Now + 3, nextLog = Now + 5, nextHub = Now + 0.5, nextPad = Now;
        double autoExit = double.TryParse(Environment.GetEnvironmentVariable("PHONECAST_AUTOEXIT"), out var ae) ? Now + ae : 0;
        // The mirror connects when the phone shares its screen (the link says so), or from Mirror.
        bool quit = false;
        while (!quit)
        {
            double now = Now;
            double nextDue = timers.Count > 0 ? timers.Min(t => t.due) : now + 0.01;
            int wait = (int)Math.Clamp((nextDue - now) * 1000, 0, 10);
            if (Sdl.SDL_WaitEventTimeout(out var e, wait) == 1)
            {
                do { if (!HandleEvent(ref e)) quit = true; } while (Sdl.SDL_PollEvent(out e) == 1);
            }
            Interlocked.Exchange(ref wakePending, 0);
            while (mainQ.TryDequeue(out var a)) { try { a(); } catch (Exception ex) { Log("main: " + ex); } }
            DrainVideo();
            now = Now;
            if (timers.Count > 0)
            {
                var due = timers.Where(t => t.due <= now).ToList();
                timers.RemoveAll(t => t.due <= now);
                foreach (var t in due) { try { t.a(); } catch (Exception ex) { Log("timer: " + ex); } }
            }
            if (scrolling && now - scrollLastAt > 0.06) { Send(TouchA.Up, ScrollId, scrollPos); scrolling = false; }
            if (now >= nextFps) { nextFps = now + 1; TickFps(); }
            if (now >= nextPing) { nextPing = now + 0.5; Ping(); }
            if (now >= nextCable) { nextCable = now + 3; WatchCable(); }
            if (now >= nextHub) { nextHub = now + (hubUp ? 3 : 1); HubTick(); }
            if (now >= nextPad) { nextPad = now + 1.0 / 120; PadTick(); }
            if (now >= nextLog) { nextLog = now + 5; if (stateText == "Connected") Log($"stats: {videoW}x{videoH} {fps} fps {Transport} rtt {rttMs:0} ms decode {dec.DecodeMs:0.0} ms ({(dec.Hardware ? "hw" : "sw")}) skipped {resyncs} audio {audio.BufferedMs} ms" + (udp != null && udpActive ? $" udp lost {udp.Lost} repaired {udp.Repaired} resent {udp.ResentFrames}" : "")); }
            if (autoExit > 0 && now > autoExit) quit = true;
            if (overlayDirty) { RedrawOverlay(); needRender = true; }
            if (needRender) Render();
        }
        Recorder.Shared.Stop();
        HubShutdown();
        if (mirrorShown) SaveWindow();
        link?.Close();
        UsbBridge.Shared.Stop();
        audio.Stop();
        mdns.Stop();
        Sdl.SDL_Quit();
    }

    void Wake()
    {
        if (Interlocked.Exchange(ref wakePending, 1) == 1) return;
        var e = new Sdl.Event { type = wakeEvent };
        Sdl.SDL_PushEvent(ref e);
    }

    void Post(Action a) { mainQ.Enqueue(a); Wake(); }

    void SaveWindow()
    {
        if (fullscreen) return;
        Sdl.SDL_GetWindowSize(win, out int w, out int h);
        Sdl.SDL_GetWindowPosition(win, out int x, out int y);
        Settings.Set("winW", w); Settings.Set("winH", h); Settings.Set("winX", x); Settings.Set("winY", y);
    }

    // =====================================================================
    // video

    void DrainVideo()
    {
        bool shown = false;
        // Only what is queued now (frames keep arriving while we decode). If the decoder fell far behind
        // (window dragged, menu open, slow PC), skip to the next keyframe instead of lagging forever.
        int n = videoQ.Count;
        if (n > 24)
        {
            int frames = videoQ.Count(i => i.type == PT.Frame);
            if (frames > 20)
            {
                Log($"video: {frames} frames behind, skipping to the next keyframe");
                var keep = new List<(byte, byte[], Link)>();
                while (videoQ.TryDequeue(out var it)) if (it.type != PT.Frame) keep.Add(it);
                foreach (var it in keep) videoQ.Enqueue(it);
                dec.SkipToKeyframe();
                n = videoQ.Count;
            }
        }
        while (n-- > 0 && videoQ.TryDequeue(out var item))
        {
            if (item.from != link) continue;
            switch (item.type)
            {
                case PT.Format:
                    if (item.p.Length < 8) break;
                    int w = item.p[0] << 24 | item.p[1] << 16 | item.p[2] << 8 | item.p[3];
                    int h = item.p[4] << 24 | item.p[5] << 16 | item.p[6] << 8 | item.p[7];
                    dec.Reset();
                    bool rotated = sizedOnce && Math.Abs((double)w / h - (double)videoW / videoH) > 0.01;
                    videoW = w; videoH = h;
                    Recorder.Shared.Format(w, h);
                    SwitchKeyLayout(w, h);
                    if (!sizedOnce || rotated) { FitWindow(); sizedOnce = true; }
                    overlayDirty = true;
                    UpdateTitle();
                    break;
                case PT.Config: dec.Config(item.p); Recorder.Shared.Config(item.p); break;
                case PT.Frame:
                    Recorder.Shared.Video(item.p);
                    dec.Decode(item.p, f => { Upload((AVFrame*)f); shown = true; });
                    break;
            }
        }
        if (shown) needRender = true;
    }

    void Upload(AVFrame* f)
    {
        uint fmt = f->format == (int)AVPixelFormat.AV_PIX_FMT_NV12 ? Sdl.PIXELFORMAT_NV12
                 : (f->format == (int)AVPixelFormat.AV_PIX_FMT_YUV420P || f->format == (int)AVPixelFormat.AV_PIX_FMT_YUVJ420P) ? Sdl.PIXELFORMAT_IYUV : 0;
        if (fmt == 0) return;
        if (videoTex == IntPtr.Zero || texW != f->width || texH != f->height || videoFmt != fmt)
        {
            if (videoTex != IntPtr.Zero) Sdl.SDL_DestroyTexture(videoTex);
            videoTex = Sdl.SDL_CreateTexture(ren, fmt, Sdl.TEXTUREACCESS_STREAMING, f->width, f->height);
            texW = f->width; texH = f->height; videoFmt = fmt;
            Log($"video texture {texW}x{texH} {(fmt == Sdl.PIXELFORMAT_NV12 ? "NV12" : "IYUV")}");
        }
        if (fmt == Sdl.PIXELFORMAT_NV12)
            Sdl.SDL_UpdateNVTexture(videoTex, null, f->data[0], f->linesize[0], f->data[1], f->linesize[1]);
        else
            Sdl.SDL_UpdateYUVTexture(videoTex, null, f->data[0], f->linesize[0], f->data[1], f->linesize[1], f->data[2], f->linesize[2]);
    }

    void Render()
    {
        needRender = false;
        if (ren == IntPtr.Zero) return;
        Sdl.SDL_GetRendererOutputSize(ren, out int w, out int h);
        if (w != outW || h != outH) { outW = w; outH = h; overlayDirty = true; RedrawOverlay(); }
        Sdl.SDL_SetRenderDrawColor(ren, 0, 0, 0, 255);
        Sdl.SDL_RenderClear(ren);
        if (videoTex != IntPtr.Zero && stateText == "Connected")
        {
            var r = VideoRectPx();
            var dst = new Sdl.Rect { x = (int)Math.Round(r.X), y = (int)Math.Round(r.Y), w = (int)Math.Round(r.Width), h = (int)Math.Round(r.Height) };
            var clip = new Sdl.Rect { x = 0, y = (int)BarH, w = outW, h = outH - (int)BarH };
            Sdl.SDL_RenderSetClipRect(ren, &clip);
            Sdl.SDL_RenderCopy(ren, videoTex, null, &dst);
            Sdl.SDL_RenderSetClipRect(ren, null);
        }
        if (hasOverlay && overlayTex != IntPtr.Zero) Sdl.SDL_RenderCopy(ren, overlayTex, null, null);
        Sdl.SDL_RenderPresent(ren);
    }

    /// Where the phone picture sits, in renderer pixels (may reach past the edges in Fill mode).
    RectangleF VideoRectPx()
    {
        double top = BarH;
        double bw = Math.Max(outW, 1), bh = Math.Max(outH - top, 1), vw = Math.Max(videoW, 1), vh = Math.Max(videoH, 1);
        switch (scale)
        {
            case Scale.Stretch: return new RectangleF(0, (float)top, (float)bw, (float)bh);
            case Scale.Fill:
                {
                    double k = Math.Max(bw / vw, bh / vh);
                    return new RectangleF((float)((bw - vw * k) / 2), (float)(top + (bh - vh * k) / 2), (float)(vw * k), (float)(vh * k));
                }
            default:
                {
                    double k = Math.Min(bw / vw, bh / vh);
                    return new RectangleF((float)((bw - vw * k) / 2), (float)(top + (bh - vh * k) / 2), (float)(vw * k), (float)(vh * k));
                }
        }
    }

    /// Window (mouse) coordinates -> renderer pixels.
    (double, double) ToPx(int x, int y)
    {
        Sdl.SDL_GetWindowSize(win, out int ww, out int wh);
        return (x * (double)outW / Math.Max(ww, 1), y * (double)outH / Math.Max(wh, 1));
    }

    NPoint Norm(int x, int y)
    {
        var (px, py) = ToPx(x, y);
        var r = VideoRectPx();
        return new NPoint(Math.Clamp((px - r.X) / r.Width, 0, 1), Math.Clamp((py - r.Y) / r.Height, 0, 1));
    }

    PointF ViewPoint(NPoint n)
    {
        var r = VideoRectPx();
        return new PointF((float)(r.X + n.x * r.Width), (float)(r.Y + n.y * r.Height));
    }

    float Dpi
    {
        get
        {
            if (win == IntPtr.Zero) return 1f;
            Sdl.SDL_GetWindowSize(win, out int ww, out _);
            return Math.Max(1f, outW / (float)Math.Max(1, ww));
        }
    }

    void FitWindow()
    {
        if (fullscreen) return;
        int d = Sdl.SDL_GetWindowDisplayIndex(win);
        if (Sdl.SDL_GetDisplayUsableBounds(d, out var u) != 0) return;
        double maxH = u.h * 0.88, maxW = u.w * 0.9;
        double k = Math.Min(maxH / videoH, maxW / videoW);
        int w = (int)Math.Round(videoW * k), h = (int)Math.Round(videoH * k) + 30;
        Sdl.SDL_GetWindowPosition(win, out int x, out int y);
        Sdl.SDL_GetWindowSize(win, out int ow, out _);
        int nx = Math.Clamp(x + ow / 2 - w / 2, u.x, Math.Max(u.x, u.x + u.w - w));
        int ny = Math.Clamp(y, u.y + 30, Math.Max(u.y + 30, u.y + u.h - h - 10));
        Sdl.SDL_SetWindowSize(win, w, h);
        Sdl.SDL_SetWindowPosition(win, nx, ny);
        needRender = true;
    }

    void ToggleFullScreen()
    {
        fullscreen = !fullscreen;
        openMenu = -1;
        if (fullscreen) { SaveWindow(); Sdl.SDL_SetWindowFullscreen(win, Sdl.WINDOW_FULLSCREEN_DESKTOP); }
        else Sdl.SDL_SetWindowFullscreen(win, 0);
        overlayDirty = true;
        RefreshMenu();
        WindowIcon(iconConnected);   // SDL may reset it when switching full screen
    }

    // ---- window icon: phone screen lit while connected, dark when not ----
    bool iconConnected;
    void WindowIcon(bool connected)
    {
        iconConnected = connected;
        if (win == IntPtr.Zero) return;
        try
        {
            var f = Path.Combine(AppContext.BaseDirectory, "Assets", connected ? "icon_on.png" : "icon_off.png");
            if (!File.Exists(f)) return;
            using var src = SKBitmap.Decode(f);
            using var bmp = src.Resize(new SKImageInfo(128, 128, SKColorType.Bgra8888, SKAlphaType.Unpremul), SKFilterQuality.High);
            var surf = Sdl.SDL_CreateRGBSurfaceWithFormatFrom(bmp.GetPixels(), 128, 128, 32, bmp.RowBytes, Sdl.PIXELFORMAT_ARGB8888);
            if (surf != IntPtr.Zero) { Sdl.SDL_SetWindowIcon(win, surf); Sdl.SDL_FreeSurface(surf); }
        }
        catch (Exception e) { Log("icon: " + e.Message); }
    }

    // =====================================================================
    // overlay (stats, messages, key markers) drawn with GDI+ into a transparent texture

    void RedrawOverlay()
    {
        overlayDirty = false;
        if (outW <= 0 || outH <= 0 || ren == IntPtr.Zero) return;
        if (overlayBmp == null || overlayBmp.Width != outW || overlayBmp.Height != outH || overlayTex == IntPtr.Zero)
        {
            overlayBmp?.Dispose();
            overlayBmp = new SKBitmap(new SKImageInfo(outW, outH, SKColorType.Bgra8888, SKAlphaType.Premul));
            if (overlayTex != IntPtr.Zero) Sdl.SDL_DestroyTexture(overlayTex);
            overlayTex = Sdl.SDL_CreateTexture(ren, Sdl.PIXELFORMAT_ARGB8888, Sdl.TEXTUREACCESS_STREAMING, outW, outH);
            if (Sdl.SDL_SetTextureBlendMode(overlayTex, PremulBlend()) != 0)
            {
                Log("overlay: premultiplied blend not supported by this renderer, plain blending: " + Sdl.Error);
                Sdl.SDL_SetTextureBlendMode(overlayTex, 1 /* SDL_BLENDMODE_BLEND */);
            }
        }
        bool drew = false;
        using (var g = new SKCanvas(overlayBmp))
        {
            g.Clear(SKColors.Transparent);
            float s = Dpi;
            drew |= DrawMarkers(g, s);
            drew |= DrawStats(g, s);
            if (!string.IsNullOrEmpty(message))
            {
                using var big = TextPaint(15f * s, new SKColor(210, 210, 215, 220));
                var lines = message.Split('\n');
                float lh = big.FontSpacing, y = outH / 2f + BarH / 2 - lines.Length * lh / 2 + big.TextSize;
                foreach (var l in lines) { g.DrawText(l, (outW - big.MeasureText(l)) / 2, y, big); y += lh; }
                drew = true;
            }
            if (BarShown) { DrawMenuBar(g); drew = true; }
        }
        hasOverlay = drew;
        if (!drew || overlayTex == IntPtr.Zero) return;
        Sdl.SDL_UpdateTexture(overlayTex, null, (void*)overlayBmp.GetPixels(), overlayBmp.RowBytes);
    }

    static readonly string[] ThermalNames = { "cool", "light", "moderate", "hot — slowing down", "very hot — slowing down", "emergency", "shutting down" };

    bool DrawStats(SKCanvas g, float s)
    {
        if (!showStats || stateText != "Connected") return false;
        var lines = new List<List<(string, SKColor)>> { new() };
        SKColor white = SKColors.White, warn = new(255, 159, 10), bad = new(255, 69, 58);
        void Add(string t, SKColor? c = null) => lines[^1].Add((t, c ?? white));
        void Line() => lines.Add(new());
        Add($"{fps} fps", fps < 20 ? warn : white);
        Add($" · {Transport} {(int)rttMs} ms", rttMs > 40 ? warn : white);
        Add($" · decode {dec.DecodeMs:0.0} ms{(dec.Hardware ? "" : " (software)")} · skipped {resyncs}");
        if (!audio.Muted) Add($" · audio {audio.BufferedMs} ms", audio.BufferedMs > 70 ? warn : white);
        int st = StuttersLast10s();
        Add($" · stutters {st}/10 s", st > 2 ? warn : white);
        if (udpActive && udp != null) Add($" · repaired {udp.Repaired} · resent {udp.ResentFrames} · lost {udp.Lost}", udp.Lost > 0 ? warn : white);
        if (health != null)
        {
            var h = health;
            Line(); Add("Battery "); Add($"{h.TempC:0.0} °C", h.TempC >= 45 ? bad : h.TempC >= 40 ? warn : white);
            Add($" · {h.Battery}%");
            if (Math.Abs(h.Watts) >= 0.1) Add(h.Watts > 0 ? $" · charging {h.Watts:0.0} W" : $" · using {-h.Watts:0.0} W");
            else if (h.Plugged) Add(" · plugged in");
            if (h.CpuC != null || h.GpuC != null)
            {
                Line();
                if (h.CpuC is double c) Add($"CPU {c:0} °C", c >= 85 ? bad : c >= 70 ? warn : white);
                if (h.GpuC is double gg) { if (h.CpuC != null) Add(" · "); Add($"GPU {gg:0} °C", gg >= 85 ? bad : gg >= 70 ? warn : white); }
            }
            Line(); Add("Heat "); Add(ThermalNames[Math.Clamp(h.Thermal, 0, 6)], h.Thermal >= 3 ? bad : h.Thermal >= 2 ? warn : white);
            if (h.Headroom != 255) Add($" · {h.Headroom}% to throttling", h.Headroom >= 100 ? bad : h.Headroom >= 85 ? warn : white);
        }
        using var font = new SKPaint { Typeface = SKTypeface.FromFamilyName("monospace") ?? SKTypeface.Default, TextSize = 11.5f * s, IsAntialias = true };
        float lineH = font.FontSpacing + 1, maxW = 0;
        foreach (var l in lines) maxW = Math.Max(maxW, l.Sum(p => font.MeasureText(p.Item1)));
        float x0 = 8 * s, y0 = 8 * s + BarH, pad = 7 * s;
        using (var bg = new SKPaint { Color = new SKColor(0, 0, 0, 150) })
            g.DrawRect(x0, y0, maxW + pad * 2, lines.Count * lineH + pad * 1.4f, bg);
        float y = y0 + pad * 0.7f - font.FontMetrics.Ascent;
        foreach (var l in lines)
        {
            float x = x0 + pad;
            foreach (var (t, c) in l) { font.Color = c; g.DrawText(t, x, y, font); x += font.MeasureText(t); }
            y += lineH;
        }
        return true;
    }

    bool DrawMarkers(SKCanvas g, float s)
    {
        if (mode == Mode.Normal || !(mode == Mode.Edit || showMarkers) || stateText != "Connected") return false;
        bool editing = mode == Mode.Edit;
        byte alpha = (byte)(editing ? 230 : 90);
        var r = VideoRectPx();
        var vr = new SKRect(r.X, r.Y, r.Right, r.Bottom);
        if (editing) using (var dim = new SKPaint { Color = new SKColor(0, 0, 0, 64) }) g.DrawRect(vr, dim);
        using var font = TextPaint(11f * s, SKColors.White, true);
        void Center(string t, SKPoint c, SKPaint p) => g.DrawText(t, c.X - p.MeasureText(t) / 2, c.Y + p.TextSize * 0.36f, p);
        void Marker(NPoint n, string label, SKColor c, float rad = 16)
        {
            rad *= s;
            var p = ViewPoint(n);
            var pt = new SKPoint(p.X, p.Y);
            using var fill = new SKPaint { Color = c.WithAlpha((byte)(alpha * 0.55)), IsAntialias = true };
            using var pen = new SKPaint { Color = SKColors.White.WithAlpha(alpha), IsAntialias = true, Style = SKPaintStyle.Stroke, StrokeWidth = 1.5f * s };
            g.DrawCircle(pt, rad, fill); g.DrawCircle(pt, rad, pen);
            font.Color = SKColors.White.WithAlpha(alpha);
            Center(label, pt, font);
        }
        foreach (var b in map.binds.Values) Marker(new NPoint(b.x, b.y), b.label, new SKColor(10, 132, 255));
        float minSide = Math.Min(r.Width, r.Height);
        if (map.joy != null)
        {
            var c = ViewPoint(map.joy); float rad = (float)map.joyR * minSide;
            using var pen = new SKPaint { Color = SKColors.White.WithAlpha((byte)(alpha * 0.8)), IsAntialias = true, Style = SKPaintStyle.Stroke, StrokeWidth = 1.5f * s };
            g.DrawCircle(c.X, c.Y, rad, pen);
            Marker(map.joy, "WASD", new SKColor(48, 209, 88), 22);
        }
        if (map.look != null)
        {
            var c = ViewPoint(map.look); float rad = (float)map.lookR * minSide;
            using var pen = new SKPaint { Color = SKColors.White.WithAlpha((byte)(alpha * 0.8)), IsAntialias = true, Style = SKPaintStyle.Stroke, StrokeWidth = 1.5f * s, PathEffect = SKPathEffect.CreateDash(new[] { 5f * s, 4f * s }, 0) };
            g.DrawCircle(c.X, c.Y, rad, pen);
            Marker(map.look, "LOOK", new SKColor(255, 159, 10), 22);
        }
        if (pending != null)
        {
            var c = ViewPoint(pending);
            using var pen = new SKPaint { Color = new SKColor(255, 215, 0), StrokeWidth = 2 * s, IsAntialias = true };
            g.DrawLine(c.X - 14 * s, c.Y, c.X + 14 * s, c.Y, pen);
            g.DrawLine(c.X, c.Y - 14 * s, c.X, c.Y + 14 * s, pen);
        }
        if (editing)
        {
            if (recording != null)
                foreach (var (rp, ri) in recording.Select((rp, ri) => (rp, ri)))
                {
                    var c = ViewPoint(rp);
                    using var rb = new SKPaint { Color = new SKColor(230, 60, 140, 200), IsAntialias = true };
                    g.DrawCircle(c.X, c.Y, 12 * s, rb);
                    font.Color = SKColors.White;
                    Center((ri + 1).ToString(), new SKPoint(c.X, c.Y), font);
                }
            string help = recording != null
                ? $"MACRO — click the spots in the order they should be tapped ({recording.Count} so far), then press the key that runs them.  Esc: cancel"
                : pending == null
                ? "KEY MAP — click a button on the phone screen, then press the key or mouse button for it.\nMovement: click the middle of the joystick, then press W (scroll to resize) · Alt-click: joystick · Ctrl-click: mouse-look area · drag a marker to move it · Shift+T over a marker: turbo · Shift+M: record a macro · Backspace over a marker: delete · Esc: done"
                : "Now press a key, or click a mouse button, to bind this spot.  Esc: cancel";
            using var hf = TextPaint(12f * s, SKColors.White);
            var wrapped = Wrap(help, hf, outW - 40 * s);
            float lh = hf.FontSpacing;
            var box = new SKRect(12 * s, 12 * s + BarH, outW - 12 * s, 12 * s + BarH + wrapped.Count * lh + 12 * s);
            using (var bg = new SKPaint { Color = new SKColor(0, 0, 0, 180) }) g.DrawRect(box, bg);
            float y = box.Top + 6 * s + hf.TextSize;
            foreach (var l in wrapped) { g.DrawText(l, (outW - hf.MeasureText(l)) / 2, y, hf); y += lh; }
        }
        return true;
    }

    static List<string> Wrap(string text, SKPaint p, float width)
    {
        var outL = new List<string>();
        foreach (var para in text.Split('\n'))
        {
            var line = "";
            foreach (var w in para.Split(' '))
            {
                var t = line == "" ? w : line + " " + w;
                if (p.MeasureText(t) > width && line != "") { outL.Add(line); line = w; } else line = t;
            }
            outL.Add(line);
        }
        return outL;
    }

    void SetMessage(string m) { message = m; overlayDirty = true; }

    // =====================================================================
    // stats / title

    int StuttersLast10s() { lock (stutters) { var n = Now; stutters.RemoveAll(t => n - t > 10); return stutters.Count; } }
    string Transport => viaUSB || deviceLabel == TetherLabel ? (udpActive ? "USB UDP" : "USB") : udpActive ? "Wi-Fi UDP" : "Wi-Fi";

    void TickFps()
    {
        int f = dec.Frames;
        fps = f - lastFrames; lastFrames = f;
        UpdateTitle();
        if (showStats) overlayDirty = true;
    }

    void UpdateTitle()
    {
        var parts = new List<string> { "PhoneCast" };
        if (deviceLabel != "") parts.Add(deviceLabel);
        if (stateText == "Connected")
        {
            parts.Add($"{videoW}×{videoH} · {fps} fps · {Transport} {(int)rttMs} ms · decode {dec.DecodeMs:0.0} ms · skipped {resyncs}");
            if (!controlAvailable) parts.Add("view only — turn on mouse & keyboard in the phone app");
        }
        else parts.Add(stateText);
        switch (mode)
        {
            case Mode.Game: parts.Add($"MOUSE AIMING (Esc to exit) · speed {map.sens:0.0}×"); break;
            case Mode.Edit: parts.Add("EDITING KEY MAP"); break;
            default: if (typing) parts.Add("TYPING (Ctrl+T for buttons)"); break;
        }
        Sdl.SetTitle(win, string.Join(" — ", parts));
    }

    void LogLag(double gapMs)
    {
        try { File.AppendAllText(LagLog, $"{DateTime.Now:O} gap={(int)gapMs}ms rtt={(int)rttMs}ms decode={dec.DecodeMs:0.0}ms resyncs={resyncs}\n"); } catch { }
    }

    /// PHONECAST_SELFTEST=1 (test env file): encodes 3 s of this PC's screen to selftest.h264, reads the browser tab,
    /// switches Stay awake on and off, and logs what happened. Nothing goes to the phone.
    public static string[] StartArgs = Array.Empty<string>();

    static void SendWhenLinked(string[] args, int tries)
    {
        if (Store.Shared.Connected || tries > 30) { Single.Handle(args); return; }
        var t = new System.Windows.Forms.Timer { Interval = 1000 };
        t.Tick += (_, _) => { t.Dispose(); SendWhenLinked(args, tries + 1); };
        t.Start();
    }

    static void SelfTest()
    {
        if (Environment.GetEnvironmentVariable("PHONECAST_SELFTEST") == "drive")
        {
            new Thread(() => { Thread.Sleep(5000); PhoneDrive.Open(false); }) { IsBackground = true }.Start();
            return;
        }
        if (Environment.GetEnvironmentVariable("PHONECAST_SELFTEST") == "panes")
        {
            new Thread(() =>
            {
                Thread.Sleep(6000);
                foreach (var k in new[] { "notifications", "messages", "calls", "contacts", "photos", "files", "apps", "transfers", "mirror", "settings", "overview" })
                {
                    Ui.Post(() => MainForm.Open(k));
                    Thread.Sleep(4000);
                    Log("selftest: pane " + k + " shown");
                }
            }) { IsBackground = true }.Start();
            return;
        }
        if (Environment.GetEnvironmentVariable("PHONECAST_SELFTEST") == "webreset") { Settings.Set("phoneWeb", false); Ui.Post(PhoneWeb.Apply); return; }
        if (Environment.GetEnvironmentVariable("PHONECAST_SELFTEST") == "web")
        {
            Settings.Set("phoneWeb", true);
            File.WriteAllText(Path.Combine(AppContext.BaseDirectory, "selftest-code.txt"), PhoneWeb.Code);
            Ui.Post(PhoneWeb.Apply);
            return;
        }
        if (Environment.GetEnvironmentVariable("PHONECAST_SELFTEST") != "1") return;
        new Thread(() =>
        {
            Thread.Sleep(3000);
            var file = Path.Combine(AppContext.BaseDirectory, "selftest.h264");
            using var fs = File.Create(file);
            int frames = 0, configs = 0;
            var sc = new PcScreen((t, d) =>
            {
                if (t == HubLink.ScreenConfig) { configs++; fs.Write(d); }
                else if (t == HubLink.ScreenDenied) Log("selftest: denied " + System.Text.Encoding.UTF8.GetString(d));
                else if (t == HubLink.ScreenFormat) Log($"selftest: format {d[2] << 8 | d[3]}x{d[6] << 8 | d[7]}");
            }, (t, d, max) => { frames++; lock (fs) fs.Write(d, 1, d.Length - 1); return true; });
            sc.Start(1920, 16);
            Thread.Sleep(3000);
            sc.Stop();
            Log($"selftest: {frames} frames, {configs} configs, {fs.Length / 1024} KB");
            Log("selftest: browser tab = " + (BrowserTab.Current() ?? "(none)"));
            KeepAwake.Shared.Enable(60);
            Log("selftest: stay awake " + KeepAwake.Shared.Summary + " lidOwned=" + Settings.Str("lidOwned"));
            Thread.Sleep(1000);
            KeepAwake.Shared.Disable(null);
            Log("selftest: stay awake off, lidOwned=" + (Settings.Str("lidOwned") ?? "none"));
        }) { IsBackground = true, Name = "selftest" }.Start();
    }
}
