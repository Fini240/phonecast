using System.Collections.Concurrent;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// "Shared keyboard & mouse" with the linked Mac (the Linux half of the Mac's Desk.swift, ported from the Windows app).
/// Push the pointer over the desktop edge that faces the Mac and this PC's keyboard and mouse drive the Mac; the
/// Mac's come over here the same way. The PC dials the Mac directly on TCP 27196 (the Mac's addresses and a shared
/// secret come from the phone's STATUS, "desk"); both prove the secret, then every event is AES-GCM encrypted.
///
/// Wayland has no global hooks, so: the real keyboards and mice are read with evdev (the user is in the "input" group)
/// and grabbed (EVIOCGRAB) while the pointer is on the Mac, so nothing reaches this desktop; the pointer position and
/// the monitors come from Hyprland's IPC; the Mac's input arrives through a virtual uinput mouse and keyboard.
sealed class Desk
{
    public static readonly Desk Shared = new();
    const int Port = 27196;

    public enum St { Off, Waiting, Local, Sending, Receiving }
    public volatile St State = St.Off;
    public string MacName = "Mac";
    public bool Enabled { get => Settings.Bool("deskEnabled", true); set { Settings.Set("deskEnabled", value); Changed(); } }
    public string Summary => State switch
    {
        St.Off => tr("Off"),
        St.Waiting => tr("Looking for the Mac…"),
        St.Local => tr("Connected to {0}", MacName) + Extra,
        St.Sending => tr("Keyboard and mouse are on {0}", MacName) + Extra,
        _ => tr("{0}'s keyboard and mouse are on this PC", MacName) + Extra,
    };
    string Extra => (RttMs is int ms ? " · " + tr("{0} ms", ms) : "") + (Locked || PeerLocked ? " · " + tr("pointer locked to this screen") : "")
        + (KbdAway && State != St.Sending ? " · " + tr("this PC's keyboard types on {0}", MacName) : "");
    /// Round trip to the Mac (pings every second).
    public volatile object RttMs;
    /// Ctrl+Alt+L here / ⌃⌥L on the Mac: keep the pointer on the screen it's on.
    public volatile bool Locked, PeerLocked;
    /// The Mac's own mouse clicked on the Mac last: this PC's keyboard types there although the pointer is home
    /// ("keyboard follows the click"). Back on a click on this PC, or when this PC's pointer crosses.
    public volatile bool KbdAway;
    /// Switching rules and speeds, set on the Mac (M.options), the same both ways.
    public sealed class Opts { public int delay; public bool doubleTap; public int corner; public bool needCtrl, dim; public double pcSpeed = 1, macSpeed = 1, pcScroll = 1, macScroll = 1; public bool invertMac = true, followClick = true; }
    public volatile Opts O = new();

    byte[] key;
    string[] macAddrs = Array.Empty<string>();
    TcpClient tcp;
    NetworkStream ns;
    AesGcm aes;
    long sendCounter, recvCounter;
    readonly object sendLock = new();
    bool swap = true;
    Thread loop;
    readonly BlockingCollection<byte[]> outbox = new(new ConcurrentQueue<byte[]>());
    Thread sender;
    volatile bool peerPings;

    // ---------- setup ----------

    /// The phone's STATUS (UI thread).
    public void Update(JsonObject phone)
    {
        // PHONECAST_DESK_TEST=<base64 key>|<Mac address> (tests without the phone handing out the secret)
        if (Environment.GetEnvironmentVariable("PHONECAST_DESK_TEST") is string test && test.Contains('|'))
        {
            var p = test.Split('|');
            key = Convert.FromBase64String(p[0]); macAddrs = new[] { p[1] };
            Start(); return;
        }
        if (phone["desk"] is not JsonObject d) return;
        try { key = Convert.FromBase64String((string)d["key"] ?? ""); } catch { key = null; }
        macAddrs = (d["peers"] as JsonArray)?.OfType<JsonObject>().Where(p => (string)p["os"] == "mac")
            .SelectMany(p => (p["lan"] as JsonArray)?.Select(x => (string)x) ?? Enumerable.Empty<string>()).Where(x => x != null).ToArray() ?? Array.Empty<string>();
        if ((string)(d["peers"] as JsonArray)?.OfType<JsonObject>().FirstOrDefault(p => (string)p["os"] == "mac")?["name"] is string n) MacName = n;
        Start();
    }

    void Start()
    {
        if (loop != null) return;
        // monitors plugged in, unplugged or rearranged: tell the Mac (Hyprland has no change signal we can get cheaply)
        new Thread(() => { while (true) { Thread.Sleep(3000); var now = Hypr.Monitors(true).Select(m => m.Rect).ToArray(); if (!now.SequenceEqual(screens)) { screens = now; SendScreens(); Changed(); } } }) { IsBackground = true, Name = "desk-screens" }.Start();
        // encryption and the socket write happen on the sender thread, never on the input reader; also the 1 s ping
        sender = new Thread(SendLoop) { IsBackground = true, Name = "desk-send", Priority = ThreadPriority.AboveNormal };
        sender.Start();
        loop = new Thread(Loop) { IsBackground = true, Name = "desk" };
        loop.Start();
    }

    void Changed() => Ui.Post(() => Store.Shared.Fire("pc"));

    void Loop()
    {
        while (true)
        {
            if (!Enabled || key == null || macAddrs.Length == 0)
            {
                if (State != St.Off) { State = St.Off; Changed(); }
                Thread.Sleep(2000); continue;
            }
            if (State == St.Off) { State = St.Waiting; Changed(); }
            foreach (var a in macAddrs.OrderBy(x => x.StartsWith("100.") ? 1 : 0))   // the home network before Tailscale
            {
                if (!Enabled) break;
                try { Session(a); } catch (Exception e) { App.Log($"desk: {a}: {e.Message}"); }
                Cleanup();
            }
            Thread.Sleep(5000);
        }
    }

    void Session(string addr)
    {
        var c = new TcpClient { NoDelay = true };
        var t = c.ConnectAsync(addr, Port);
        if (!t.Wait(2500) || !c.Connected) { c.Dispose(); throw new Exception("no answer"); }
        tcp = c; ns = c.GetStream();
        ns.ReadTimeout = 10000;
        var nP = RandomNumberGenerator.GetBytes(16);
        ns.Write(Encoding.ASCII.GetBytes("PCDK").Concat(new byte[] { 1 }).Concat(nP).ToArray());
        var r = ReadN(16 + 32);
        var nM = r[..16];
        if (!CryptographicOperations.FixedTimeEquals(r[16..], Mac("mac", nP, nM))) throw new Exception("the Mac didn't prove the secret");
        var name = new byte[64];
        var nb = Encoding.UTF8.GetBytes(Environment.MachineName); Array.Copy(nb, name, Math.Min(64, nb.Length));
        ns.Write(Mac("pc", nP, nM).Concat(name).ToArray());
        aes = new AesGcm(Mac("session", nP, nM), 16);
        sendCounter = recvCounter = 0;
        ns.ReadTimeout = Timeout.Infinite;
        peerPings = false; RttMs = null; PeerLocked = false;
        while (outbox.TryTake(out _)) { }
        App.Log($"desk: connected to {MacName} at {addr}");
        State = St.Local; Changed();
        InputWatch.Start();
        SendScreens();
        Send(LockMsg, (byte)(Locked ? 1 : 0));
        while (true)
        {
            var h = ReadN(2);
            var body = ReadN(h[0] << 8 | h[1]);
            var nonce = new byte[12]; nonce[0] = 1; BitConverter.GetBytes(recvCounter++).Reverse().ToArray().CopyTo(nonce, 4);
            var plain = new byte[body.Length - 16];
            aes.Decrypt(nonce, body[..^16], body[^16..], plain);
            Handle(plain);
        }
    }

    byte[] Mac(string label, byte[] a, byte[] b) => HMACSHA256.HashData(key, Encoding.ASCII.GetBytes(label).Concat(a).Concat(b).ToArray());

    byte[] ReadN(int n)
    {
        var b = new byte[n];
        for (int o = 0; o < n;) { int r = ns.Read(b, o, n - o); if (r <= 0) throw new IOException("closed"); o += r; }
        return b;
    }

    void Cleanup()
    {
        var was = State;
        try { tcp?.Close(); } catch { }
        tcp = null; ns = null; aes?.Dispose(); aes = null;
        if (was == St.Sending || was == St.Receiving) ReleaseAll();
        KbdAway = false;
        if (State != St.Off) State = Enabled ? St.Waiting : St.Off;
        InputWatch.UpdateGrab();   // never leave this PC's keyboard and mouse grabbed
        if (was != St.Waiting && was != St.Off) { App.Log("desk: disconnected"); Changed(); }
    }

    /// Any thread: queued for the sender thread.
    void Send(params byte[] msg) { if (ns != null) outbox.Add(msg); }

    // Mouse moves are bundled: a gaming mouse reports ~1000 times a second, and one Wi-Fi packet per report made the
    // link (and the Mac) queue up. At most one combined move every 4 ms (250 a second); nothing is lost, and a click
    // or key queued after a move still goes out after it.
    static readonly byte[] MoveMarker = { 0xFF };
    readonly object moveLock = new();
    int pendX, pendY; bool movePending; long lastMoveTicks;
    public void AddMove(int dx, int dy)
    {
        if (ns == null) return;
        lock (moveLock)
        {
            pendX += dx; pendY += dy;
            if (movePending) return;
            movePending = true;
        }
        outbox.Add(MoveMarker);
    }
    void FlushMove()
    {
        long wait = 4 - (Environment.TickCount64 - lastMoveTicks);
        if (wait > 0) Thread.Sleep((int)wait);
        int x, y;
        lock (moveLock) { x = pendX; y = pendY; pendX = pendY = 0; movePending = false; }
        lastMoveTicks = Environment.TickCount64;
        if (x != 0 || y != 0) Write(new byte[] { Move }.Concat(I16(x)).Concat(I16(y)).Concat(Stamp()).ToArray());
    }

    void SendLoop()
    {
        long lastPing = 0;
        while (true)
        {
            if (outbox.TryTake(out var m, 250)) { if (ReferenceEquals(m, MoveMarker)) FlushMove(); else Write(m); }
            long now = Environment.TickCount64;
            if (ns != null && now - lastPing >= 1000)
            {
                lastPing = now;
                // the Mac answers (0.11.5+): from then on a link that stays silent for 5 s is dead, and nothing stays pressed
                if (peerPings && ns != null) try { ns.ReadTimeout = 5000; } catch { }
                Write(new byte[] { Ping }.Concat(BitConverter.GetBytes(System.Diagnostics.Stopwatch.GetTimestamp()).Reverse()).ToArray());
            }
        }
    }

    void Write(byte[] msg)
    {
        lock (sendLock)
        {
            if (ns == null || aes == null) return;
            var nonce = new byte[12]; nonce[0] = 2; BitConverter.GetBytes(sendCounter++).Reverse().ToArray().CopyTo(nonce, 4);
            var ct = new byte[msg.Length]; var tag = new byte[16];
            aes.Encrypt(nonce, msg, ct, tag);
            var f = new byte[2 + ct.Length + 16];
            f[0] = (byte)((ct.Length + 16) >> 8); f[1] = (byte)(ct.Length + 16);
            ct.CopyTo(f, 2); tag.CopyTo(f, 2 + ct.Length);
            try { ns.Write(f); } catch { }
        }
    }

    // message types (same as Desk.swift)
    const byte Hello = 0, Enter = 1, Leave = 2, Move = 3, Button = 4, Wheel = 5, Key = 6, ReleaseAllMsg = 7, Layout = 8, Screens = 9, SetOrigin = 10,
        Ping = 11, Pong = 12, LockMsg = 14, Options = 15, Home = 16,
        Focus = 17;   // "a real click here": the other computer's keyboard should type here now

    // moves from the Mac: how evenly they arrive (logged every 5 s while they flow)
    int statN, statLate50; long statLate, statLast, statSince; long? minSkew;
    void NoteMove(byte[] m)
    {
        long now = Environment.TickCount64;
        if (now - statLast > 1000) { statSince = now; statN = 0; statLate = 0; statLate50 = 0; }
        statLast = now; statN++;
        if (m.Length >= 9)   // the Mac's send time (ms, wraps): how much later than the best case this move arrived
        {
            long sent = (long)((uint)m[5] << 24 | (uint)m[6] << 16 | (uint)m[7] << 8 | m[8]);
            long skew = (now - sent) & 0xFFFFFFFF;
            if (minSkew == null || skew < minSkew) minSkew = skew;
            long late = skew - minSkew.Value;
            statLate = Math.Max(statLate, late); if (late > 50) statLate50++;
        }
        if (now - statSince >= 5000) { App.Log($"desk: {statN} moves from the Mac in 5 s, latest {statLate} ms over the best case, {statLate50} over 50 ms, rtt {RttMs ?? "?"} ms"); statSince = now; statN = 0; statLate = 0; statLate50 = 0; }
    }
    static byte[] Stamp() { uint t = (uint)Environment.TickCount64; return new[] { (byte)(t >> 24), (byte)(t >> 16), (byte)(t >> 8), (byte)t }; }

    // ---------- layout: this PC's monitors and the Mac's displays on one plane (this PC's pixels) ----------

    /// The Mac's displays on the plane (from the Mac; remembered for the editor while it's offline).
    public List<System.Drawing.Rectangle> MacRects = LoadRects();
    /// The phone's block on the plane (empty = the pointer can't go there right now). The Mac drives the phone: this
    /// PC hands its pointer to the Mac at a point inside it, like for the Mac's own displays.
    public volatile object PhoneRect = System.Drawing.Rectangle.Empty;
    System.Drawing.Rectangle Phone => (System.Drawing.Rectangle)PhoneRect;
    /// The Mac's displays and the phone: everything this PC's pointer can be handed to.
    System.Drawing.Rectangle MacSideAt(System.Drawing.Point q)
    {
        var mac = MacRects.FirstOrDefault(r => r.Contains(q));
        return !mac.IsEmpty ? mac : Phone.Contains(q) ? Phone : System.Drawing.Rectangle.Empty;
    }
    /// This PC's monitors in Hyprland's layout (logical pixels), refreshed every 3 s.
    static volatile System.Drawing.Rectangle[] screens = Hypr.Monitors().Select(m => m.Rect).ToArray();
    public static List<System.Drawing.Rectangle> PcScreens() => screens.ToList();

    static List<System.Drawing.Rectangle> LoadRects()
    {
        try
        {
            return (Settings.Str("deskMacRects") ?? "").Split(';', StringSplitOptions.RemoveEmptyEntries)
                .Select(r => r.Split(',').Select(int.Parse).ToArray()).Where(v => v.Length == 4)
                .Select(v => new System.Drawing.Rectangle(v[0], v[1], v[2], v[3])).ToList();
        }
        catch { return new(); }
    }

    static byte[] I32(int v) => new[] { (byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v };
    static int ReadI32(byte[] m, int o) => m[o] << 24 | m[o + 1] << 16 | m[o + 2] << 8 | m[o + 3];
    static byte[] Pt(System.Drawing.Point p) => I32(p.X).Concat(I32(p.Y)).ToArray();
    static System.Drawing.Point Clamp(System.Drawing.Point p, System.Drawing.Rectangle r) =>
        new(Math.Clamp(p.X, r.Left, r.Right - 1), Math.Clamp(p.Y, r.Top, r.Bottom - 1));

    /// This PC's monitors, for the Mac (on connect and whenever they change).
    void SendScreens()
    {
        var s = PcScreens();
        var m = new List<byte> { Screens, (byte)s.Count };
        foreach (var r in s) { m.AddRange(I32(r.X)); m.AddRange(I32(r.Y)); m.AddRange(I32(r.Width)); m.AddRange(I32(r.Height)); }
        Send(m.ToArray());
    }

    /// Rearranged in this PC's editor: the Mac's new top-left on the plane (the Mac keeps the layout and sends it back).
    public void SetMacOrigin(System.Drawing.Point o) => Send(new byte[] { SetOrigin }.Concat(Pt(o)).ToArray());
    public bool Connected => ns != null;

    /// The Mac block dropped at [m]: snapped against the nearest monitor edge with at least 100 px in common,
    /// overlapping no monitor (the same rule as the Mac's editor).
    public static System.Drawing.Point Snap(System.Drawing.Rectangle m)
    {
        const int minOverlap = 100;
        var screens = PcScreens();
        System.Drawing.Point? best = null; double bestD = double.MaxValue;
        foreach (var sc in screens)
        {
            int y = Math.Min(Math.Max(m.Y, sc.Top - m.Height + minOverlap), sc.Bottom - minOverlap);
            int x = Math.Min(Math.Max(m.X, sc.Left - m.Width + minOverlap), sc.Right - minOverlap);
            foreach (var o in new[] { new System.Drawing.Point(sc.Left - m.Width, y), new System.Drawing.Point(sc.Right, y), new System.Drawing.Point(x, sc.Top - m.Height), new System.Drawing.Point(x, sc.Bottom) })
            {
                var cand = new System.Drawing.Rectangle(o, m.Size);
                if (screens.Any(r => { var i = System.Drawing.Rectangle.Intersect(r, cand); return i.Width > 1 && i.Height > 1; })) continue;
                double d = Math.Sqrt(Math.Pow(o.X - m.X, 2) + Math.Pow(o.Y - m.Y, 2));
                if (d < bestD) { bestD = d; best = o; }
            }
        }
        return best ?? m.Location;
    }

    static byte[] F32(double v) { var b = BitConverter.GetBytes((float)v); Array.Reverse(b); return b; }
    static double ReadF32(byte[] m, int o) { var b = m[o..(o + 4)]; Array.Reverse(b); return BitConverter.ToSingle(b); }
    static byte[] I16(int v) { short s = (short)Math.Clamp(v, short.MinValue, short.MaxValue); return new[] { (byte)(s >> 8), (byte)s }; }
    static int ReadI16(byte[] m, int o) => (short)(m[o] << 8 | m[o + 1]);

    // ---------- the Mac's messages (desk thread) ----------

    void Handle(byte[] m)
    {
        if (m.Length == 0) return;
        switch (m[0])
        {
            case Hello when m.Length >= 3:
                swap = m[2] == 1;
                break;
            case Ping when m.Length >= 9: Send(new[] { Pong }.Concat(m[1..]).ToArray()); break;
            case Pong when m.Length >= 9:
                {
                    peerPings = true;
                    long t = 0; for (int i = 1; i < 9; i++) t = t << 8 | m[i];
                    int ms = (int)((System.Diagnostics.Stopwatch.GetTimestamp() - t) * 1000 / System.Diagnostics.Stopwatch.Frequency);
                    // the readout only refreshes the UI when it really moved (not every second)
                    if (RttMs is not int old || Math.Abs(old - ms) >= 5) { RttMs = ms; Changed(); } else RttMs = ms;
                    break;
                }
            case LockMsg when m.Length >= 2: PeerLocked = m[1] == 1; Changed(); break;
            case Focus:   // the Mac's own mouse clicked on the Mac: this PC's keyboard follows (the pointer stays here)
                if (State != St.Sending && O.followClick && !KbdAway) { KbdAway = true; App.Log("desk: keyboard -> the Mac (clicked there)"); Changed(); }
                break;
            case Options:
                try
                {
                    var j = System.Text.Json.Nodes.JsonNode.Parse(Encoding.UTF8.GetString(m, 1, m.Length - 1));
                    double D(string k) => (double?)j[k] ?? 1;
                    O = new Opts { delay = (int?)j["delay"] ?? 0, doubleTap = (bool?)j["doubleTap"] ?? false, corner = (int?)j["corner"] ?? 0,
                        needCtrl = (bool?)j["needCtrl"] ?? false, dim = (bool?)j["dim"] ?? false,
                        pcSpeed = D("pcSpeed"), macSpeed = D("macSpeed"), pcScroll = D("pcScroll"), macScroll = D("macScroll"),
                        invertMac = (bool?)j["invertMac"] ?? true, followClick = (bool?)j["followClick"] ?? true };
                    if (!O.followClick) KeysHome();
                    if (State != St.Sending) Dim(false);
                } catch (Exception e) { App.Log("desk: bad options " + e.Message); }
                break;
            case Home:   // the Mac took its keyboard and mouse back (its jump hotkey)
                if (State == St.Receiving) { State = St.Local; ReleaseAll(); Changed(); }
                else if (State == St.Sending) { State = St.Local; InputWatch.Release(null); Dim(false); Changed(); }
                break;
            case Layout when m.Length >= 2 && m.Length >= 2 + m[1] * 16:
                {
                    var l = new List<System.Drawing.Rectangle>();
                    for (int i = 0; i < m[1]; i++) { int o = 2 + i * 16; l.Add(new(ReadI32(m, o), ReadI32(m, o + 4), ReadI32(m, o + 8), ReadI32(m, o + 12))); }
                    MacRects = l;
                    // then the phone (Mac 0.12+): u8 count, its rect
                    int po = 2 + m[1] * 16;
                    PhoneRect = m.Length >= po + 17 && m[po] == 1
                        ? new System.Drawing.Rectangle(ReadI32(m, po + 1), ReadI32(m, po + 5), ReadI32(m, po + 9), ReadI32(m, po + 13))
                        : System.Drawing.Rectangle.Empty;
                    Settings.Set("deskMacRects", string.Join(";", l.Select(r => $"{r.X},{r.Y},{r.Width},{r.Height}")));
                    Changed();
                    break;
                }
            case Enter when m.Length >= 9:   // the Mac's pointer came over (at a point on the plane): this PC is driven by the Mac now
                {
                    App.Log("desk: the Mac's pointer came over");
                    if (State == St.Sending) { InputWatch.Release(null); Dim(false); }
                    State = St.Receiving;
                    backGate.Reset(); remX = remY = 0;
                    var p = OnPc(new System.Drawing.Point(ReadI32(m, 1), ReadI32(m, 5)));
                    backArmed = false; backFrom = p;   // no bouncing straight back from the edge it came in at
                    Inject.MoveTo(p.X, p.Y);
                    Changed();
                    break;
                }
            case Leave when m.Length >= 9:   // our pointer came back from the Mac
                {
                    if (State != St.Sending) break;
                    App.Log("desk: pointer back from the Mac");
                    State = St.Local;
                    KeysHome();
                    InputWatch.Release(OnPc(new System.Drawing.Point(ReadI32(m, 1), ReadI32(m, 5))));
                    Dim(false);
                    Changed();
                    break;
                }
            case Move when State == St.Receiving && m.Length >= 5: NoteMove(m); InjectMove(ReadI16(m, 1), ReadI16(m, 3)); break;
            case Button when State == St.Receiving && m.Length >= 3:
                if (m[2] == 1) KeysHome();   // the Mac's pointer clicked here: this PC's keyboard types here too
                Inject.Button(m[1], m[2] == 1);
                break;
            case Wheel when State == St.Receiving && m.Length >= 5: Inject.Wheel(ReadI16(m, 1), ReadI16(m, 3)); break;   // the Mac applies its scroll speed
            // not only while the Mac's pointer is here: its keyboard also follows a click on this PC
            case Key when m.Length >= 4:
                {
                    int hid = m[1] << 8 | m[2];
                    if (swap) hid = hid switch { 0xE0 => 0xE3, 0xE3 => 0xE0, 0xE4 => 0xE7, 0xE7 => 0xE4, _ => hid };
                    Inject.Key(hid, m[3] == 1);
                    break;
                }
            case ReleaseAllMsg: ReleaseAll(); break;
        }
    }

    static System.Drawing.Rectangle Desktop() => Hypr.Desktop();

    /// A point on this PC nearest to [p] (inside the monitor that contains it, else the nearest monitor).
    static System.Drawing.Point OnPc(System.Drawing.Point p)
    {
        var s = PcScreens();
        if (s.Any(r => r.Contains(p))) return p;
        var near = s.OrderBy(r => Math.Max(Math.Max(r.Left - p.X, p.X - r.Right), 0) + Math.Max(Math.Max(r.Top - p.Y, p.Y - r.Bottom), 0)).First();
        return Clamp(p, near);
    }

    /// Mac points -> pixels here (a little faster, the PC's desktop is wider).
    double remX, remY;
    readonly EdgeGate backGate = new();
    bool backArmed = true; System.Drawing.Point backFrom;
    void InjectMove(int dx, int dy)
    {
        remX += dx * 1.5; remY += dy * 1.5;
        int mx = (int)remX, my = (int)remY; remX -= mx; remY -= my;
        var now = Inject.Pos();
        var p = new System.Drawing.Point(now.X + mx, now.Y + my);
        var screens = Desk.screens;
        if (!screens.Any(r => r.Contains(p)))
        {
            var mac = MacSideAt(p);
            var o = O;
            bool pushing = !mac.IsEmpty && backArmed && !PeerLocked && !Inject.AnyButton && !InCorner(now, o.corner)
                && (!o.needCtrl || Inject.CtrlOrWin);
            if (backGate.Pass(pushing, o))
            {
                App.Log("desk: the Mac's pointer went back");
                State = St.Local;
                InputWatch.Disarm(now);
                ReleaseAll();
                Send(new byte[] { Leave }.Concat(Pt(Clamp(p, mac))).ToArray());
                Changed();
                return;
            }
            p = Clamp(p, screens.FirstOrDefault(r => r.Contains(now), Desktop()));
        }
        else backGate.Pass(false, O);
        if (!backArmed && Math.Abs(p.X - backFrom.X) + Math.Abs(p.Y - backFrom.Y) > 20) backArmed = true;
        Inject.MoveTo(p.X, p.Y);
    }

    /// Within [size] px of a corner of the monitor that holds [p] (Synergy's dead corners).
    static bool InCorner(System.Drawing.Point p, int size)
    {
        if (size <= 0) return false;
        var r = screens.FirstOrDefault(x => { var g = x; g.Inflate(2, 2); return g.Contains(p); });
        if (r.IsEmpty) return false;
        return (p.X - r.Left < size || r.Right - p.X < size) && (p.Y - r.Top < size || r.Bottom - p.Y < size);
    }

    /// Ctrl+Alt+L: keep the pointer on this screen until pressed again.
    void ToggleLock()
    {
        Locked = !Locked;
        Send(LockMsg, (byte)(Locked ? 1 : 0));
        App.Log($"desk: pointer {(Locked ? "locked" : "unlocked")}");
        Changed();
    }

    /// Ctrl+Alt+J: straight to the Mac (the middle of its main display), or back home.
    void Jump()
    {
        switch (State)
        {
            case St.Local:
                if (MacRects.Count == 0) return;
                var r = MacRects[0];
                InputWatch.BeginAt(new System.Drawing.Point(r.Left + r.Width / 2, r.Top + r.Height / 2));
                break;
            case St.Sending:
                State = St.Local;
                KeysHome();
                Send(Home);
                var b = Hypr.Focused.Rect;
                InputWatch.Release(new System.Drawing.Point(b.Left + b.Width / 2, b.Top + b.Height / 2));
                Changed();
                break;
            case St.Receiving:
                State = St.Local;
                Send(Home);
                ReleaseAll();
                Changed();
                break;
        }
    }

    /// "Dim the unused computer" isn't possible on Wayland without a compositor plugin; the option is ignored here.
    void Dim(bool on) { }

    void ReleaseAll() => Inject.ReleaseAll();

    /// This PC's own mouse clicked here: this keyboard types here again, and the Mac's comes over.
    void ClickedHere()
    {
        KeysHome();
        if (O.followClick) Send(Focus);
    }
    /// This PC's keyboard back on this PC (anything still held on the Mac is let go).
    void KeysHome()
    {
        if (!KbdAway) return;
        KbdAway = false;
        InputWatch.ClearHeld();
        InputWatch.UpdateGrab();
        Send(ReleaseAllMsg);
        App.Log("desk: keyboard back on this PC");
        Changed();
    }

    void BeginSending(System.Drawing.Point entry)
    {
        if (State == St.Receiving) ReleaseAll();
        KbdAway = false;
        State = St.Sending;
        InputWatch.UpdateGrab();
        App.Log("desk: pointer -> the Mac");
        Send(new byte[] { Enter }.Concat(Pt(entry)).ToArray());
        Changed();
    }

    /// The real keyboards and mice (evdev): idle time for the auto-lock, the push against the edge that faces the Mac,
    /// and, while this PC's input belongs to the Mac, every event, grabbed so the desktop here doesn't see it.
    internal static class InputWatch
    {
        sealed class Dev { public int Fd; public string Path, Name; public bool Kbd, Mouse, Grabbed; }
        static readonly List<Dev> devs = new();
        static readonly object gate = new();
        static Thread thread;
        static long lastInputTicks = Environment.TickCount64;
        public static double IdleSeconds => (Environment.TickCount64 - Interlocked.Read(ref lastInputTicks)) / 1000.0;
        public static bool Running => thread != null;
        static readonly HashSet<int> held = new();
        static bool ctrl, alt, shift, meta;
        static readonly HashSet<int> buttonsDown = new();
        static double accX, accY;
        static int wheelHi, hwheelHi, wheelLo, hwheelLo; static bool sawHiRes;

        public static void Start()
        {
            if (thread != null) return;
            thread = new Thread(Loop) { IsBackground = true, Name = "desk-input", Priority = ThreadPriority.AboveNormal };
            thread.Start();
        }

        static void Rescan()
        {
            var paths = Directory.Exists("/dev/input") ? Directory.GetFiles("/dev/input", "event*") : Array.Empty<string>();
            lock (gate)
            {
                foreach (var d in devs.Where(d => !File.Exists(d.Path)).ToList()) { LNative.close(d.Fd); devs.Remove(d); }
                foreach (var p in paths)
                {
                    if (devs.Any(d => d.Path == p)) continue;
                    int fd = LNative.open(p, LNative.O_RDONLY | LNative.O_NONBLOCK | LNative.O_CLOEXEC);
                    if (fd < 0) continue;
                    var name = LNative.DeviceName(fd);
                    bool kbd = LNative.HasBit(fd, LNative.EV_KEY, 30 /* KEY_A */) && LNative.HasBit(fd, LNative.EV_KEY, 28 /* KEY_ENTER */);
                    bool mouse = LNative.HasBit(fd, LNative.EV_REL, LNative.REL_X) && LNative.HasBit(fd, LNative.EV_KEY, LNative.BTN_LEFT);
                    if (name.StartsWith("PhoneCast") || name.Contains("ydotool") || (!kbd && !mouse)) { LNative.close(fd); continue; }
                    devs.Add(new Dev { Fd = fd, Path = p, Name = name, Kbd = kbd, Mouse = mouse });
                    App.Log($"desk: input device {p} '{name}'{(kbd ? " keyboard" : "")}{(mouse ? " mouse" : "")}");
                }
            }
            UpdateGrab();
        }

        /// Grab the devices whose input belongs to the Mac now: everything while sending, keyboards while the keyboard
        /// follows a click on the Mac.
        public static void UpdateGrab()
        {
            var s = Shared;
            bool all = s.State == St.Sending, kbd = all || (s.KbdAway && s.ns != null);
            lock (gate)
                foreach (var d in devs)
                {
                    bool want = d.Mouse ? all : d.Kbd && kbd;
                    if (want == d.Grabbed) continue;
                    if (want && AnyKeyDown(d)) continue;   // grabbing mid-press would leave the key stuck down here
                    LNative.ioctl(d.Fd, LNative.EVIOCGRAB, want ? 1 : 0);
                    d.Grabbed = want;
                }
        }

        /// Keys or buttons physically held on [d] (EVIOCGKEY).
        static unsafe bool AnyKeyDown(Dev d)
        {
            var b = stackalloc byte[96];
            int n = LNative.ioctl(d.Fd, 0x80004518UL | (96UL << 16), b);
            for (int i = 0; i < n; i++) if (b[i] != 0) return true;
            return false;
        }

        static unsafe void Loop()
        {
            long nextScan = 0;
            var ev = new LNative.InputEvent();
            var fds = new LNative.PollFd[64];
            while (true)
            {
                long now = Environment.TickCount64;
                if (now >= nextScan) { Rescan(); nextScan = now + 3000; }
                Dev[] list; lock (gate) list = devs.ToArray();
                int n = Math.Min(list.Length, fds.Length);
                for (int i = 0; i < n; i++) fds[i] = new LNative.PollFd { fd = list[i].Fd, events = 1 /* POLLIN */ };
                int r;
                fixed (LNative.PollFd* pf = fds) r = n == 0 ? 0 : LNative.poll(pf, (ulong)n, 500);
                if (n == 0) { Thread.Sleep(500); continue; }
                if (r <= 0) continue;
                for (int i = 0; i < n; i++)
                {
                    if ((fds[i].revents & 1) == 0) { if ((fds[i].revents & 0x18) != 0) nextScan = 0; continue; }   // POLLERR/POLLHUP: unplugged
                    while (LNative.read(list[i].Fd, &ev, sizeof(LNative.InputEvent)) == sizeof(LNative.InputEvent))
                    {
                        try { Event(list[i], ev); } catch (Exception e) { App.Log("desk input: " + e.Message); }
                    }
                }
            }
        }

        static int moveX, moveY; static long lastEdgeCheck;

        static void Event(Dev d, LNative.InputEvent e)
        {
            if (e.type == LNative.EV_SYN) { if (d.Mouse) Report(); return; }
            if (e.type is LNative.EV_KEY or LNative.EV_REL) Interlocked.Exchange(ref lastInputTicks, Environment.TickCount64);
            var s = Shared;
            if (e.type == LNative.EV_REL && d.Mouse)
            {
                switch (e.code)
                {
                    case LNative.REL_X: moveX += e.value; break;
                    case LNative.REL_Y: moveY += e.value; break;
                    case LNative.REL_WHEEL_HI_RES: sawHiRes = true; wheelHi += e.value; break;
                    case LNative.REL_HWHEEL_HI_RES: sawHiRes = true; hwheelHi += e.value; break;
                    case LNative.REL_WHEEL: wheelLo += e.value; break;
                    case LNative.REL_HWHEEL: hwheelLo += e.value; break;
                }
                return;
            }
            if (e.type != LNative.EV_KEY || e.value == 2 /* auto-repeat: the Mac repeats by itself */) return;
            bool down = e.value == 1;
            int code = e.code;
            if (code >= LNative.BTN_LEFT && code <= LNative.BTN_EXTRA)
            {
                if (down) buttonsDown.Add(code); else buttonsDown.Remove(code);
                if (s.State == St.Sending)
                {
                    byte b = code switch { LNative.BTN_LEFT => 0, LNative.BTN_RIGHT => 1, LNative.BTN_MIDDLE => 2, LNative.BTN_SIDE => 3, _ => 4 };
                    s.Send(Button, b, (byte)(down ? 1 : 0));
                }
                else if (down && s.ns != null) s.ClickedHere();
                return;
            }
            switch (code)
            {
                case 29: case 97: ctrl = down; break;
                case 56: case 100: alt = down; break;
                case 42: case 54: shift = down; break;
                case 125: case 126: meta = down; break;
            }
            // Ctrl+Alt+L locks the pointer to this screen, Ctrl+Alt+J jumps to the Mac and back
            if (down && s.ns != null && (code == 38 || code == 36) && ctrl && alt && !shift && !meta)
            {
                if (code == 38) s.ToggleLock(); else s.Jump();
                return;
            }
            if (d.Kbd && (s.State == St.Sending || (s.KbdAway && s.ns != null)) && LNative.EvdevToHid.TryGetValue(code, out var hid))
            {
                lock (held) { if (down) held.Add(hid); else held.Remove(hid); }
                s.Send(Key, (byte)(hid >> 8), (byte)hid, (byte)(down ? 1 : 0));
                if (!down) UpdateGrab();   // a grab that waited for a key to come up
            }
        }

        /// One mouse report (SYN): moves and wheel go to the Mac while sending; at home, check the edge.
        static void Report()
        {
            var s = Shared;
            int dx = moveX, dy = moveY; moveX = moveY = 0;
            int wy = sawHiRes ? wheelHi : wheelLo * 120, wx = sawHiRes ? hwheelHi : hwheelLo * 120;
            wheelHi = hwheelHi = wheelLo = hwheelLo = 0;
            if (s.State == St.Sending)
            {
                if (dx != 0 || dy != 0)
                {
                    // device counts, no desktop acceleration: a gentle one so big moves cross the Mac's screen
                    double v = Math.Sqrt(dx * dx + dy * dy), gain = (1 + Math.Min(v, 40) / 25) * s.O.macSpeed;
                    accX += dx * gain; accY += dy * gain;
                    int x = (int)accX, y = (int)accY; accX -= x; accY -= y;
                    if (x != 0 || y != 0) s.AddMove(x, y);
                }
                double k = s.O.macScroll * (s.O.invertMac ? -1 : 1);
                if (wy != 0) s.Send(new byte[] { Wheel }.Concat(I16(0)).Concat(I16((int)(wy * k))).ToArray());
                if (wx != 0) s.Send(new byte[] { Wheel }.Concat(I16((int)(-wx * k))).Concat(I16(0)).ToArray());
                return;
            }
            if ((dx != 0 || dy != 0) && s.ns != null && s.State is St.Local or St.Receiving)
            {
                long now = Environment.TickCount64;
                if (now - lastEdgeCheck < 8) return;
                lastEdgeCheck = now;
                if (Hypr.Cursor() is System.Drawing.Point p) EdgeCheck(p.X, p.Y, dx, dy);
            }
        }

        public static void Release(System.Drawing.Point? at)
        {
            if (at is { } p) { Disarm(p); Inject.MoveTo(p.X, p.Y); }
            lock (held) held.Clear();
            UpdateGrab();
            Shared.Send(ReleaseAllMsg);
        }

        public static void ClearHeld() { lock (held) held.Clear(); }

        static readonly EdgeGate edgeGate = new();
        static int lastX = int.MinValue, lastY, edgeHits;
        static bool armed = true;
        static System.Drawing.Point disarmedAt;
        public static void Disarm(System.Drawing.Point p) { armed = false; disarmedAt = p; }

        /// The pointer pressed against a monitor edge that touches the Mac: Hyprland keeps it on the same pixel while
        /// the mouse keeps pushing outward (the movement [dx],[dy] points out of the desktop there).
        static void EdgeCheck(int x, int y, int dx, int dy)
        {
            if (!armed) { if (Math.Abs(x - disarmedAt.X) + Math.Abs(y - disarmedAt.Y) > 20) armed = true; lastX = x; lastY = y; return; }
            bool stuck = Math.Abs(x - lastX) <= 2 && Math.Abs(y - lastY) <= 2;
            lastX = x; lastY = y;
            System.Drawing.Point? entry = null;
            var scr = screens;
            foreach (var (ox, oy) in new[] { (-3, 0), (3, 0), (0, -3), (0, 3) })
            {
                if ((ox != 0 && Math.Sign(ox) != Math.Sign(dx)) || (oy != 0 && Math.Sign(oy) != Math.Sign(dy))) continue;   // not pushing that way
                var q = new System.Drawing.Point(x + ox, y + oy);
                if (scr.Any(r => r.Contains(q))) continue;
                var mac = Shared.MacSideAt(q);
                if (!mac.IsEmpty) { entry = Clamp(q, mac); break; }
            }
            if (entry != null && stuck) edgeHits++; else edgeHits = 0;
            var o = Shared.O;
            bool pushing = edgeHits >= 2 && Shared.ns != null && !Shared.Locked
                && buttonsDown.Count == 0
                && (!o.needCtrl || ctrl)
                && !InCorner(new System.Drawing.Point(x, y), o.corner);
            if (edgeGate.Pass(pushing, o) && entry != null)
            {
                edgeHits = 0;
                BeginAt(entry.Value);
            }
        }

        public static void BeginAt(System.Drawing.Point entry)
        {
            accX = accY = 0;
            Shared.BeginSending(entry);
        }
    }

    // ---------- injection: the Mac drives this PC (virtual uinput mouse + keyboard) ----------

    static class Inject
    {
        static LNative.Uinput pointer, keyboard;
        static System.Drawing.Rectangle box;
        static System.Drawing.Point pos; static long posAt;
        static readonly HashSet<int> keys = new();
        static readonly HashSet<int> buttons = new();
        public static bool AnyButton => buttons.Count > 0;
        public static bool CtrlOrWin => keys.Contains(0xE0) || keys.Contains(0xE4) || keys.Contains(0xE3) || keys.Contains(0xE7);

        static bool Ready()
        {
            if (pointer != null) return true;
            try
            {
                box = Hypr.Desktop();
                pointer = new LNative.Uinput("PhoneCast desk pointer", new[] { (int)LNative.BTN_LEFT, LNative.BTN_RIGHT, LNative.BTN_MIDDLE, LNative.BTN_SIDE, LNative.BTN_EXTRA },
                    new[] { (int)LNative.REL_WHEEL, LNative.REL_HWHEEL, LNative.REL_WHEEL_HI_RES, LNative.REL_HWHEEL_HI_RES }, (box.Width - 1, box.Height - 1));
                keyboard = new LNative.Uinput("PhoneCast desk keyboard", Enumerable.Range(1, 248));
                return true;
            }
            catch (Exception e) { App.Log("desk: inject " + e.Message); return false; }
        }

        /// Where the pointer is: our own last move, or Hyprland's answer when the real mouse moved since.
        public static System.Drawing.Point Pos()
        {
            long now = Environment.TickCount64;
            if (now - posAt > 250 || InputWatch.IdleSeconds * 1000 < now - posAt)
                if (Hypr.Cursor() is System.Drawing.Point p) { pos = p; posAt = now; }
            return pos;
        }

        public static void MoveTo(int x, int y)
        {
            if (!Ready()) return;
            var d = Hypr.Desktop();
            if (d != box) { box = d; }   // the device's range stays; positions are scaled into it
            x = Math.Clamp(x, box.Left, box.Right - 1); y = Math.Clamp(y, box.Top, box.Bottom - 1);
            pos = new System.Drawing.Point(x, y); posAt = Environment.TickCount64;
            pointer.Emit(LNative.EV_ABS, LNative.ABS_X, x - box.X);
            pointer.Emit(LNative.EV_ABS, LNative.ABS_Y, y - box.Y);
            pointer.Sync();
        }

        public static void Button(int b, bool down)
        {
            if (!Ready()) return;
            if (down) buttons.Add(b); else buttons.Remove(b);
            ushort code = b switch { 0 => LNative.BTN_LEFT, 1 => LNative.BTN_RIGHT, 2 => LNative.BTN_MIDDLE, 3 => LNative.BTN_SIDE, _ => LNative.BTN_EXTRA };
            pointer.Emit(LNative.EV_KEY, code, down ? 1 : 0);
            pointer.Sync();
        }

        public static void Wheel(int dx, int dy)
        {
            if (!Ready()) return;
            if (dy != 0) pointer.Emit(LNative.EV_REL, LNative.REL_WHEEL_HI_RES, dy);
            if (dx != 0) pointer.Emit(LNative.EV_REL, LNative.REL_HWHEEL_HI_RES, -dx);
            pointer.Sync();
        }

        public static void Key(int hid, bool down)
        {
            if (hid < 0 || hid > 255 || LNative.HidToEvdev[hid] == 0 || !Ready()) return;
            if (down) keys.Add(hid); else keys.Remove(hid);
            keyboard.Emit(LNative.EV_KEY, (ushort)LNative.HidToEvdev[hid], down ? 1 : 0);
            keyboard.Sync();
        }

        public static void ReleaseAll()
        {
            foreach (var k in keys.ToList()) Key(k, false);
            foreach (var b in buttons.ToList()) Button(b, false);
        }
    }
}

/// When a push against the shared edge may switch: at once, after staying pushed for `delay` ms, or on a quick
/// second tap (Synergy's switchDelay / switchDoubleTap; either is enough when both are on). Same as Desk.swift.
sealed class EdgeGate
{
    long? pushSince; long lastPushEnd;
    public void Reset() { pushSince = null; lastPushEnd = 0; }
    public bool Pass(bool pushing, Desk.Opts o)
    {
        long now = Environment.TickCount64;
        if (!pushing) { if (pushSince != null) { lastPushEnd = now; pushSince = null; } return false; }
        bool fresh = pushSince == null;
        if (fresh) pushSince = now;
        if (o.delay <= 0 && !o.doubleTap) return true;
        if (o.doubleTap && fresh && lastPushEnd > 0 && now - lastPushEnd < 500) { Reset(); return true; }
        if (o.delay > 0 && now - pushSince >= o.delay) { Reset(); return true; }
        return false;
    }
}
