using System.Collections.Concurrent;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using System.Windows.Forms;

namespace PhoneCast;

/// "Shared keyboard & mouse" with the linked Mac (the Windows half of the Mac's Desk.swift; Tether built in).
/// Push the pointer over the desktop edge that faces the Mac and this PC's keyboard and mouse drive the Mac; the
/// Mac's come over here the same way. The PC dials the Mac directly on TCP 27196 (the Mac's addresses and a shared
/// secret come from the phone's STATUS, "desk"); both prove the secret, then every event is AES-GCM encrypted.
///
/// Capture: low-level hooks swallow input while the pointer is on the Mac; Raw Input supplies the mouse's own
/// movement, because hook positions are clamped at the desktop edge (Tether's lesson). Injection: SendInput with
/// scan codes, marked in dwExtraInfo so our own hooks let it through.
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
        Microsoft.Win32.SystemEvents.DisplaySettingsChanged += (_, _) => { screens = Screen.AllScreens.Select(x => x.Bounds).ToArray(); SendScreens(); };
        // encryption and the socket write happen here, never inside the low-level hooks (a slow write there stalls
        // every mouse move on the PC, and Windows drops hooks that take too long); also the 1 s ping
        timeBeginPeriod(1);   // Sleep(1..4) otherwise waits a whole 15.6 ms tick: the move bundling ran at ~64 Hz
        sender = new Thread(SendLoop) { IsBackground = true, Name = "desk-send", Priority = ThreadPriority.AboveNormal };
        sender.Start();
        loop = new Thread(Loop) { IsBackground = true, Name = "desk" };
        loop.Start();
    }

    void Changed() => Ui.Post(() => Store.Shared.Fire("pc"));
    [DllImport("winmm")] static extern uint timeBeginPeriod(uint ms);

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
        Capture.Start();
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
    /// Cached (Screen.AllScreens allocates; it ran on every mouse move inside the hook), refreshed on display changes.
    static volatile System.Drawing.Rectangle[] screens = Screen.AllScreens.Select(x => x.Bounds).ToArray();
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
                else if (State == St.Sending) { State = St.Local; Capture.Release(null); Dim(false); Changed(); }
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
                    if (State == St.Sending) { Capture.Release(null); Dim(false); }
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
                    Capture.Release(OnPc(new System.Drawing.Point(ReadI32(m, 1), ReadI32(m, 5))));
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

    static System.Drawing.Rectangle Desktop() => SystemInformation.VirtualScreen;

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
        // 1.5 px per Mac point; the fractions are kept (rounding each move made slow moves jumpy)
        remX += dx * 1.5; remY += dy * 1.5;
        int mx = (int)remX, my = (int)remY; remX -= mx; remY -= my;
        Inject.GetCursorPos(out var cur);
        var now = new System.Drawing.Point(cur.X, cur.Y);
        var p = new System.Drawing.Point(cur.X + mx, cur.Y + my);
        var screens = Desk.screens;
        if (!screens.Any(r => r.Contains(p)))
        {
            // off this PC's monitors: onto the Mac goes back to the Mac, anywhere else stays at the edge
            var mac = MacSideAt(p);
            var o = O;
            bool pushing = !mac.IsEmpty && backArmed && !PeerLocked && !Inject.AnyButton && !InCorner(now, o.corner)
                && (!o.needCtrl || Inject.CtrlOrWin);   // the Mac's ⌃ arrives as Ctrl, or as Win with the swap
            if (backGate.Pass(pushing, o))
            {
                App.Log("desk: the Mac's pointer went back");
                State = St.Local;
                Capture.Disarm(now);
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

    /// Ctrl+Alt+L (hook thread): keep the pointer on this screen until pressed again.
    void ToggleLock()
    {
        Locked = !Locked;
        Send(LockMsg, (byte)(Locked ? 1 : 0));
        App.Log($"desk: pointer {(Locked ? "locked" : "unlocked")}");
        Changed();
    }

    /// Ctrl+Alt+J (hook thread): straight to the Mac (the middle of its main display), or back home.
    void Jump()
    {
        switch (State)
        {
            case St.Local:
                if (MacRects.Count == 0) return;
                var r = MacRects[0];
                Capture.BeginAt(new System.Drawing.Point(r.Left + r.Width / 2, r.Top + r.Height / 2));
                break;
            case St.Sending:
                State = St.Local;
                KeysHome();
                Send(Home);
                var b = Screen.PrimaryScreen.Bounds;
                Capture.Release(new System.Drawing.Point(b.Left + b.Width / 2, b.Top + b.Height / 2));
                Dim(false);
                Changed();
                break;
            case St.Receiving:   // the Mac's mouse was here: take this PC back
                State = St.Local;
                Send(Home);
                ReleaseAll();
                Changed();
                break;
        }
    }

    // ---------- dim the monitors that aren't in use (ShareMouse) ----------
    readonly List<Form> dims = new();
    void Dim(bool on) => Ui.Post(() =>
    {
        if (!on) { foreach (var f in dims) f.Close(); dims.Clear(); return; }
        if (dims.Count > 0) return;
        foreach (var sc in Screen.AllScreens)
        {
            var f = new DimForm(sc.Bounds);
            f.Show();
            dims.Add(f);
        }
    });
    sealed class DimForm : Form
    {
        public DimForm(System.Drawing.Rectangle b)
        {
            FormBorderStyle = FormBorderStyle.None; ShowInTaskbar = false; StartPosition = FormStartPosition.Manual;
            Bounds = b; BackColor = System.Drawing.Color.Black; Opacity = 0.45; TopMost = true;
        }
        protected override bool ShowWithoutActivation => true;
        protected override CreateParams CreateParams
        {   // click-through, no taskbar button, never takes focus
            get { var c = base.CreateParams; c.ExStyle |= 0x80000 /* LAYERED */ | 0x20 /* TRANSPARENT */ | 0x80 /* TOOLWINDOW */ | 0x08000000 /* NOACTIVATE */ | 0x8 /* TOPMOST */; return c; }
        }
    }

    void ReleaseAll() => Inject.ReleaseAll();

    /// This PC's own mouse clicked here (hook thread): this keyboard types here again, and the Mac's comes over.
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
        Capture.ClearHeld();
        Send(ReleaseAllMsg);
        App.Log("desk: keyboard back on this PC");
        Changed();
    }

    // ---------- capture (hook thread): this PC's keyboard and mouse to the Mac ----------

    void BeginSending(System.Drawing.Point entry)
    {
        // the Mac's pointer was here and this PC's own mouse pushed over: the Mac's pointer stays on the Mac
        if (State == St.Receiving) ReleaseAll();
        KbdAway = false;
        State = St.Sending;
        Dim(O.dim);
        App.Log("desk: pointer -> the Mac");
        Send(new byte[] { Enter }.Concat(Pt(entry)).ToArray());
        Changed();
    }

    static class Capture
    {
        static Thread thread;
        static IntPtr mouseHook, keyHook;
        static HookProc mouseProc, keyProc;   // kept alive: the hooks call into them
        static RawWindow raw;
        static readonly HashSet<int> held = new();
        static double restX, restY;

        public static void Start()
        {
            if (thread != null) return;
            thread = new Thread(() =>
            {
                mouseProc = MouseHook; keyProc = KeyHook;
                var mod = GetModuleHandle(null);
                mouseHook = SetWindowsHookEx(14 /* WH_MOUSE_LL */, mouseProc, mod, 0);
                keyHook = SetWindowsHookEx(13 /* WH_KEYBOARD_LL */, keyProc, mod, 0);
                App.Log($"desk: hooks {(mouseHook != IntPtr.Zero && keyHook != IntPtr.Zero ? "on" : "FAILED")}");
                Application.Run();
            }) { IsBackground = true, Name = "desk-hooks" };
            thread.SetApartmentState(ApartmentState.STA);
            thread.Start();
        }

        /// Give the pointer back to this PC (optionally placing it).
        public static void Release(System.Drawing.Point? at)
        {
            if (at is { } p) { Disarm(p); Inject.MoveTo(p.X, p.Y); }
            lock (held) held.Clear();
            Shared.Send(ReleaseAllMsg);
        }

        static bool Ours(IntPtr extra) => extra == Inject.Mark;
        public static void ClearHeld() { lock (held) held.Clear(); }

        static IntPtr MouseHook(int code, IntPtr w, IntPtr l)
        {
            if (code >= 0)
            {
                var m = Marshal.PtrToStructure<MSLLHOOKSTRUCT>(l);
                int msg = (int)w;
                // also while the Mac's pointer is here: this PC's own mouse can still push over to the Mac
                if (!Ours(m.dwExtraInfo) && Shared.State is St.Local or St.Receiving && msg == 0x0200) EdgeCheck(m.x, m.y);
                if (!Ours(m.dwExtraInfo) && Shared.State != St.Sending && Shared.ns != null && msg is 0x0201 or 0x0204 or 0x0207 or 0x020B) Shared.ClickedHere();
                if (!Ours(m.dwExtraInfo) && Shared.State == St.Sending)
                {
                    switch (msg)
                    {
                        case 0x0200:   // the would-be position minus where the pointer is parked = the movement
                            {
                                int dx = m.x - parked.X, dy = m.y - parked.Y;
                                // a position from before the pointer was parked: not a movement
                                if (Math.Abs(dx) > 400 || Math.Abs(dy) > 400) break;
                                // the speed setting, keeping the fractions
                                accX += dx * Shared.O.macSpeed; accY += dy * Shared.O.macSpeed;
                                int sx = (int)accX, sy = (int)accY; accX -= sx; accY -= sy;
                                if (sx != 0 || sy != 0) Shared.AddMove(sx, sy);
                                break;
                            }
                        case 0x0201: case 0x0202: Shared.Send(Button, 0, (byte)(msg == 0x0201 ? 1 : 0)); break;
                        case 0x0204: case 0x0205: Shared.Send(Button, 1, (byte)(msg == 0x0204 ? 1 : 0)); break;
                        case 0x0207: case 0x0208: Shared.Send(Button, 2, (byte)(msg == 0x0207 ? 1 : 0)); break;
                        case 0x020B: case 0x020C:
                            Shared.Send(Button, (byte)((m.mouseData >> 16) == 1 ? 3 : 4), (byte)(msg == 0x020B ? 1 : 0)); break;
                        // scroll speed and the "turn round" option (set on the Mac) are applied here, on the sending side
                        case 0x020A: Shared.Send(new byte[] { Wheel }.Concat(I16(0)).Concat(I16((int)((short)(m.mouseData >> 16) * Shared.O.macScroll * (Shared.O.invertMac ? -1 : 1)))).ToArray()); break;
                        case 0x020E: Shared.Send(new byte[] { Wheel }.Concat(I16((int)(-(short)(m.mouseData >> 16) * Shared.O.macScroll * (Shared.O.invertMac ? -1 : 1)))).Concat(I16(0)).ToArray()); break;
                    }
                    return (IntPtr)1;   // swallowed: the pointer is on the Mac
                }
            }
            return CallNextHookEx(IntPtr.Zero, code, w, l);
        }

        static IntPtr KeyHook(int code, IntPtr w, IntPtr l)
        {
            if (code >= 0)
            {
                var k = Marshal.PtrToStructure<KBDLLHOOKSTRUCT>(l);
                bool isDown = (int)w == 0x0100 || (int)w == 0x0104;
                // modifiers tracked here: GetAsyncKeyState doesn't see keys this hook swallowed (while sending)
                if (!Ours(k.dwExtraInfo)) switch (k.vkCode)
                {
                    case 0xA2: case 0xA3: case 0x11: ctrl = isDown; break;
                    case 0xA4: case 0xA5: case 0x12: alt = isDown; break;
                    case 0xA0: case 0xA1: case 0x10: shift = isDown; break;
                    case 0x5B: case 0x5C: win = isDown; break;
                }
                // Ctrl+Alt+L locks the pointer to this screen, Ctrl+Alt+J jumps to the Mac and back
                if (!Ours(k.dwExtraInfo) && isDown && Shared.ns != null && (k.vkCode == 0x4C || k.vkCode == 0x4A)
                    && ctrl && alt && !shift && !win)
                {
                    if (k.vkCode == 0x4C) Shared.ToggleLock(); else Shared.Jump();
                    return (IntPtr)1;
                }
                if (!Ours(k.dwExtraInfo) && (Shared.State == St.Sending || (Shared.KbdAway && Shared.ns != null)))
                {
                    bool down = isDown;
                    int sc = (int)k.scanCode | ((k.flags & 1) != 0 ? 0xE000 : 0);
                    if (k.vkCode == 0x5B) sc = 0xE05B; else if (k.vkCode == 0x5C) sc = 0xE05C;
                    if (DeskKeys.Hid(sc) is int hid)
                    {
                        lock (held) { if (down) held.Add(hid); else held.Remove(hid); }
                        Shared.Send(Key, (byte)(hid >> 8), (byte)hid, (byte)(down ? 1 : 0));
                    }
                    return (IntPtr)1;
                }
            }
            return CallNextHookEx(IntPtr.Zero, code, w, l);
        }

        static bool Down(int vk) => (GetAsyncKeyState(vk) & 0x8000) != 0;
        static bool ctrl, alt, shift, win;
        [DllImport("user32")] static extern short GetAsyncKeyState(int vk);
        static double accX, accY;
        static readonly EdgeGate gate = new();
        static int lastX = int.MinValue, lastY, edgeHits;
        public static bool armed = true;
        static System.Drawing.Point parked;

        /// The pointer pressed against the edge that faces the Mac: Windows keeps reporting the same edge pixel while
        /// the mouse keeps moving (outward); sliding along the edge changes y and doesn't count.
        static System.Drawing.Point disarmedAt;
        public static void Disarm(System.Drawing.Point p) { armed = false; disarmedAt = p; }

        /// The pointer pressed against a monitor edge that touches the Mac: Windows keeps reporting (nearly) the same
        /// pixel while the mouse keeps pushing outward. Works on every side the Mac was placed in the editor.
        static void EdgeCheck(int x, int y)
        {
            // just came back: only cross again once the pointer has been away from where it came in
            if (!armed) { if (Math.Abs(x - disarmedAt.X) + Math.Abs(y - disarmedAt.Y) > 20) armed = true; lastX = x; lastY = y; return; }
            bool stuck = Math.Abs(x - lastX) <= 2 && Math.Abs(y - lastY) <= 2;
            lastX = x; lastY = y;
            System.Drawing.Point? entry = null;
            var screens = Desk.screens;
            foreach (var (ox, oy) in new[] { (-3, 0), (3, 0), (0, -3), (0, 3) })
            {
                var q = new System.Drawing.Point(x + ox, y + oy);
                if (screens.Any(r => r.Contains(q))) continue;          // still this PC: not an outer edge that way
                var mac = Shared.MacSideAt(q);
                if (!mac.IsEmpty) { entry = Clamp(q, mac); break; }
            }
            if (entry != null && stuck) edgeHits++; else edgeHits = 0;
            var o = Shared.O;
            bool pushing = edgeHits >= 2 && Shared.ns != null && !Shared.Locked
                && !Down(0x01) && !Down(0x02) && !Down(0x04)        // never in the middle of a drag (no file drag across)
                && (!o.needCtrl || ctrl)
                && !InCorner(new System.Drawing.Point(x, y), o.corner);
            if (gate.Pass(pushing, o) && entry != null)
            {
                edgeHits = 0;
                BeginAt(entry.Value);
            }
        }

        /// Hand the pointer to the Mac at [entry] (plane point) and park it here.
        public static void BeginAt(System.Drawing.Point entry)
        {
            accX = accY = 0;
            Shared.BeginSending(entry);
            // park the pointer in the middle of the main screen: half a screen of room in every direction
            var b = Screen.PrimaryScreen.Bounds;
            parked = new System.Drawing.Point(b.Left + b.Width / 2, b.Top + b.Height / 2);
            Inject.MoveTo(parked.X, parked.Y);
        }

        /// Raw mouse movement (hook thread).
        static int rawCount;
        public static void RawMove(int dx, int dy)
        {
            if (Shared.State == St.Sending)
            {
                // device counts, no Windows acceleration: add a gentle one so big moves cross the Mac's screen
                double v = Math.Sqrt(dx * dx + dy * dy), gain = 1 + Math.Min(v, 40) / 25;
                restX += dx * gain; restY += dy * gain;
                int x = (int)restX, y = (int)restY; restX -= x; restY -= y;
                if (x != 0 || y != 0) Shared.Send(new byte[] { Move }.Concat(I16(x)).Concat(I16(y)).ToArray());
            }

        }

        static int wmInput;
        sealed class RawWindow : NativeWindow
        {
            public RawWindow()
            {
                CreateHandle(new CreateParams());
                var rid = new RAWINPUTDEVICE { usUsagePage = 1, usUsage = 2, dwFlags = 0x100 /* RIDEV_INPUTSINK */, hwndTarget = Handle };
                bool ok = RegisterRawInputDevices(new[] { rid }, 1, (uint)Marshal.SizeOf<RAWINPUTDEVICE>());
                App.Log($"desk: raw input {(ok ? "on" : "FAILED " + Marshal.GetLastWin32Error())}");
            }

            protected override void WndProc(ref Message m)
            {
                if (m.Msg == 0x00FF /* WM_INPUT */)
                {
                    uint size = 0;
                    int hdr = Marshal.SizeOf<RAWINPUTHEADER>();
                    GetRawInputData(m.LParam, 0x10000003, IntPtr.Zero, ref size, (uint)hdr);
                    var buf = Marshal.AllocHGlobal((int)size);
                    try
                    {
                        if (GetRawInputData(m.LParam, 0x10000003, buf, ref size, (uint)hdr) == size)
                        {
                            var h = Marshal.PtrToStructure<RAWINPUTHEADER>(buf);
                            if (wmInput < 3) { var mm = Marshal.PtrToStructure<RAWMOUSE>(buf + hdr); App.Log($"desk: raw type {h.dwType} flags {mm.usFlags} dx {mm.lLastX} extra {mm.ulExtraInformation:X}"); }
                            if (h.dwType == 0)   // mouse
                            {
                                var mouse = Marshal.PtrToStructure<RAWMOUSE>(buf + hdr);
                                // relative movement from a real mouse (not our own SendInput, not absolute tablets)
                                if ((mouse.usFlags & 1) == 0 && mouse.ulExtraInformation != (uint)Inject.Mark) RawMove(mouse.lLastX, mouse.lLastY);
                            }
                        }
                    }
                    finally { Marshal.FreeHGlobal(buf); }
                }
                base.WndProc(ref m);
            }
        }

        delegate IntPtr HookProc(int code, IntPtr w, IntPtr l);
        [StructLayout(LayoutKind.Sequential)] struct MSLLHOOKSTRUCT { public int x, y, mouseData, flags, time; public IntPtr dwExtraInfo; }
        [StructLayout(LayoutKind.Sequential)] struct KBDLLHOOKSTRUCT { public uint vkCode, scanCode, flags, time; public IntPtr dwExtraInfo; }
        [StructLayout(LayoutKind.Sequential)] struct RAWINPUTDEVICE { public ushort usUsagePage, usUsage; public uint dwFlags; public IntPtr hwndTarget; }
        [StructLayout(LayoutKind.Sequential)] struct RAWINPUTHEADER { public uint dwType, dwSize; public IntPtr hDevice, wParam; }
        [StructLayout(LayoutKind.Sequential)] struct RAWMOUSE { public ushort usFlags; public ushort pad; public ushort usButtonFlags, usButtonData; public uint ulRawButtons; public int lLastX, lLastY; public uint ulExtraInformation; }
        [DllImport("user32", SetLastError = true)] static extern IntPtr SetWindowsHookEx(int id, HookProc fn, IntPtr mod, uint thread);
        [DllImport("user32")] static extern IntPtr CallNextHookEx(IntPtr h, int code, IntPtr w, IntPtr l);
        [DllImport("kernel32")] static extern IntPtr GetModuleHandle(string name);
        [DllImport("user32", SetLastError = true)] static extern bool RegisterRawInputDevices(RAWINPUTDEVICE[] d, uint n, uint size);
        [DllImport("user32")] static extern uint GetRawInputData(IntPtr h, uint cmd, IntPtr data, ref uint size, uint hdr);
    }

    // ---------- injection: the Mac drives this PC ----------

    static class Inject
    {
        public static readonly IntPtr Mark = (IntPtr)0x50434453;   // "PCDS": our own SendInput, so our hooks let it pass
        static readonly HashSet<int> keys = new();
        static readonly HashSet<int> buttons = new();
        public static bool AnyButton => buttons.Count > 0;
        public static bool CtrlOrWin => keys.Contains(0xE0) || keys.Contains(0xE4) || keys.Contains(0xE3) || keys.Contains(0xE7);

        public static void MoveTo(int x, int y)
        {
            var d = SystemInformation.VirtualScreen;
            // 0..65535 over the virtual desktop; the -1 keeps the far edge reachable
            int ax = (int)((x - d.Left) * 65535L / Math.Max(1, d.Width - 1)), ay = (int)((y - d.Top) * 65535L / Math.Max(1, d.Height - 1));
            Send(MouseIn(ax, ay, 0x0001 | 0x8000 | 0x4000 /* MOVE | ABSOLUTE | VIRTUALDESK */));
        }

        public static void Button(int b, bool down)
        {
            if (down) buttons.Add(b); else buttons.Remove(b);
            uint f; int data = 0;
            switch (b)
            {
                case 0: f = down ? 0x0002u : 0x0004u; break;
                case 1: f = down ? 0x0008u : 0x0010u; break;
                case 2: f = down ? 0x0020u : 0x0040u; break;
                default: f = down ? 0x0080u : 0x0100u; data = b == 3 ? 1 : 2; break;   // XBUTTON1 back, XBUTTON2 forward
            }
            Send(MouseIn(0, 0, f, data));
        }

        public static void Wheel(int dx, int dy)
        {
            if (dy != 0) Send(MouseIn(0, 0, 0x0800, dy));
            if (dx != 0) Send(MouseIn(0, 0, 0x1000, -dx));
        }

        public static void Key(int hid, bool down)
        {
            if (DeskKeys.Scan(hid) is not int sc) return;
            if (down) keys.Add(hid); else keys.Remove(hid);
            uint f = 0x0008 /* SCANCODE */ | (down ? 0u : 0x0002u) | ((sc & 0xE000) != 0 ? 0x0001u : 0u);
            Send(new INPUT { type = 1, u = new InputUnion { ki = new KEYBDINPUT { wScan = (ushort)(sc & 0xFF), dwFlags = f, dwExtraInfo = Mark } } });
        }

        public static void ReleaseAll()
        {
            foreach (var k in keys.ToList()) Key(k, false);
            foreach (var b in buttons.ToList()) Button(b, false);
        }

        static INPUT MouseIn(int x, int y, uint f, int data = 0) =>
            new() { type = 0, u = new InputUnion { mi = new MOUSEINPUT { dx = x, dy = y, dwFlags = f, mouseData = data, dwExtraInfo = Mark } } };

        static void Send(INPUT i) => SendInput(1, new[] { i }, Marshal.SizeOf<INPUT>());

        [StructLayout(LayoutKind.Sequential)] public struct POINT { public int X, Y; }
        [DllImport("user32")] public static extern bool GetCursorPos(out POINT p);
        [StructLayout(LayoutKind.Sequential)] struct MOUSEINPUT { public int dx, dy; public int mouseData; public uint dwFlags, time; public IntPtr dwExtraInfo; }
        [StructLayout(LayoutKind.Sequential)] struct KEYBDINPUT { public ushort wVk, wScan; public uint dwFlags, time; public IntPtr dwExtraInfo; }
        [StructLayout(LayoutKind.Explicit)] struct InputUnion { [FieldOffset(0)] public MOUSEINPUT mi; [FieldOffset(0)] public KEYBDINPUT ki; }
        [StructLayout(LayoutKind.Sequential)] struct INPUT { public uint type; public InputUnion u; }
        [DllImport("user32", SetLastError = true)] static extern uint SendInput(uint n, INPUT[] inputs, int size);
    }
}

/// USB HID usage <-> PS/2 set-1 scan code (from Tether; 0xE0xx = extended), plus the ISO <> key.
static class DeskKeys
{
    static readonly Dictionary<int, int> toScan = new()
    {
        [0x04] = 0x1E, [0x05] = 0x30, [0x06] = 0x2E, [0x07] = 0x20, [0x08] = 0x12, [0x09] = 0x21, [0x0A] = 0x22, [0x0B] = 0x23, [0x0C] = 0x17, [0x0D] = 0x24,
        [0x0E] = 0x25, [0x0F] = 0x26, [0x10] = 0x32, [0x11] = 0x31, [0x12] = 0x18, [0x13] = 0x19, [0x14] = 0x10, [0x15] = 0x13, [0x16] = 0x1F, [0x17] = 0x14,
        [0x18] = 0x16, [0x19] = 0x2F, [0x1A] = 0x11, [0x1B] = 0x2D, [0x1C] = 0x15, [0x1D] = 0x2C, [0x1E] = 0x2, [0x1F] = 0x3, [0x20] = 0x4, [0x21] = 0x5,
        [0x22] = 0x6, [0x23] = 0x7, [0x24] = 0x8, [0x25] = 0x9, [0x26] = 0xA, [0x27] = 0xB, [0x28] = 0x1C, [0x29] = 0x1, [0x2A] = 0xE, [0x2B] = 0xF,
        [0x2C] = 0x39, [0x2D] = 0xC, [0x2E] = 0xD, [0x2F] = 0x1A, [0x30] = 0x1B, [0x31] = 0x2B, [0x33] = 0x27, [0x34] = 0x28, [0x35] = 0x29, [0x36] = 0x33,
        [0x37] = 0x34, [0x38] = 0x35, [0x39] = 0x3A, [0x3A] = 0x3B, [0x3B] = 0x3C, [0x3C] = 0x3D, [0x3D] = 0x3E, [0x3E] = 0x3F, [0x3F] = 0x40, [0x40] = 0x41,
        [0x41] = 0x42, [0x42] = 0x43, [0x43] = 0x44, [0x44] = 0x57, [0x45] = 0x58, [0x46] = 0xE037, [0x47] = 0x46, [0x49] = 0xE052, [0x4A] = 0xE047,
        [0x4B] = 0xE049, [0x4C] = 0xE053, [0x4D] = 0xE04F, [0x4E] = 0xE051, [0x4F] = 0xE04D, [0x50] = 0xE04B, [0x51] = 0xE050, [0x52] = 0xE048, [0x64] = 0x56,
        [0xE0] = 0x1D, [0xE1] = 0x2A, [0xE2] = 0x38, [0xE3] = 0xE05B, [0xE4] = 0xE01D, [0xE5] = 0x36, [0xE6] = 0xE038, [0xE7] = 0xE05C,
    };
    static readonly Dictionary<int, int> toHid = toScan.ToDictionary(kv => kv.Value, kv => kv.Key);
    public static int? Scan(int hid) => toScan.TryGetValue(hid, out var s) ? s : null;
    public static int? Hid(int scan) => toHid.TryGetValue(scan, out var h) ? h : null;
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
