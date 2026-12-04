using System.Diagnostics;

namespace PhoneCast;

/// Shows this PC's screen on the phone (the phone's PC tab → "Open the PC's screen"). Linux lets no app read the
/// screen by itself, so GPU Screen Recorder (gpu-screen-recorder: KMS capture with its small privileged helper, H.264
/// on the graphics card through VAAPI/NVENC) writes a raw Annex B stream that we cut into frames and send over the hub
/// as SCREEN_FORMAT / SCREEN_CONFIG (SPS+PPS) / SCREEN_FRAME (u8 keyframe + Annex B), like the Mac and Windows apps.
sealed class PcScreen
{
    readonly Action<byte, byte[]> send;
    readonly Func<byte, byte[], int, bool> sendVideo;
    volatile bool running;
    Process proc;
    Thread thread;
    int generation;

    /// The monitor being shown (PcInput maps the phone's touches onto it).
    public static volatile Hypr.Monitor ShownMonitor;

    public PcScreen(Action<byte, byte[]> send, Func<byte, byte[], int, bool> sendVideo) { this.send = send; this.sendVideo = sendVideo; }

    public bool Active => running;

    public void Start(int longSide, int mbps)
    {
        Stop();
        running = true;
        int gen = ++generation;
        thread = new Thread(() =>
        {
            try { Run(gen, Math.Max(640, longSide), Math.Clamp(mbps, 2, 60)); }
            catch (Exception e)
            {
                App.Log("pcscreen: " + e);
                if (gen == generation) Deny(tr("Couldn't show the PC's screen: {0}", e.Message));
            }
        }) { IsBackground = true, Name = "pcscreen", Priority = ThreadPriority.AboveNormal };
        thread.Start();
    }

    public void Stop()
    {
        generation++;
        running = false;
        try { if (proc is { HasExited: false }) proc.Kill(true); } catch { }
        thread?.Join(1500);
        thread = null; proc = null;
        ShownMonitor = null;
    }

    /// The encoder makes a keyframe every second by itself; until then frames after a gap are dropped (in Run).
    public void ForceKeyframe() { }

    void Deny(string why) { running = false; send(HubLink.ScreenDenied, System.Text.Encoding.UTF8.GetBytes(why)); }

    /// Which monitor to show: the one picked in Settings, else the one with the mouse.
    public static Hypr.Monitor Pick() => Hypr.ByName(Settings.Str("screenMonitor") ?? "") ?? Hypr.Focused;

    void Run(int gen, int longSide, int mbps)
    {
        if (!Hypr.Has("gpu-screen-recorder"))
        {
            Deny(tr("Install GPU Screen Recorder (the package gpu-screen-recorder) so PhoneCast can show this PC's screen."));
            return;
        }
        var mon = Pick();
        ShownMonitor = mon;
        int sw = mon.PixelW, sh = mon.PixelH;
        double s = Math.Min(1.0, (double)longSide / Math.Max(sw, sh));
        int w = (int)(sw * s) & ~1, h = (int)(sh * s) & ~1;
        var args = $"-w {mon.Name} -c h264 -k h264 -f 60 -fm cfr -bm cbr -q {mbps * 1000} -tune performance -keyint 1 -cursor yes -s {w}x{h} -o /dev/stdout";
        App.Log($"pcscreen: {mon.Name} {sw}x{sh} -> {w}x{h} at {mbps} Mbit/s (gpu-screen-recorder {args})");
        var psi = new ProcessStartInfo("gpu-screen-recorder", args) { RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false };
        var p = Process.Start(psi);
        proc = p;
        var errTail = new Queue<string>();
        p.ErrorDataReceived += (_, e) => { if (e.Data == null) return; lock (errTail) { errTail.Enqueue(e.Data); if (errTail.Count > 6) errTail.Dequeue(); } };
        p.BeginErrorReadLine();

        var fmt = new byte[8];
        fmt[0] = (byte)(w >> 24); fmt[1] = (byte)(w >> 16); fmt[2] = (byte)(w >> 8); fmt[3] = (byte)w;
        fmt[4] = (byte)(h >> 24); fmt[5] = (byte)(h >> 16); fmt[6] = (byte)(h >> 8); fmt[7] = (byte)h;
        send(HubLink.ScreenFormat, fmt);

        var stdout = p.StandardOutput.BaseStream;
        var parser = new AnnexB();
        byte[] lastConfig = null;
        bool waitKey = true;   // start (and restart after a dropped frame) at a keyframe
        int frames = 0;
        var buf = new byte[1 << 16];
        try
        {
            while (running && gen == generation)
            {
                int n = stdout.Read(buf, 0, buf.Length);
                if (n <= 0) break;
                foreach (var au in parser.Push(buf.AsSpan(0, n)))
                {
                    var (config, body, key) = Split(au);
                    if (config.Length > 0 && (lastConfig == null || !config.AsSpan().SequenceEqual(lastConfig)))
                    {
                        lastConfig = config;
                        send(HubLink.ScreenConfig, config);
                    }
                    if (body.Length == 0) continue;
                    if (waitKey && !key) continue;
                    waitKey = false;
                    var outp = new byte[body.Length + 1];
                    outp[0] = (byte)(key ? 1 : 0);
                    body.CopyTo(outp, 1);
                    frames++;
                    // network behind: skip this frame and pick up again at the next keyframe (at most a second)
                    if (!sendVideo(HubLink.ScreenFrame, outp, key ? 6 : 3)) waitKey = true;
                }
            }
        }
        finally
        {
            try { if (!p.HasExited) p.Kill(true); } catch { }
            App.Log($"pcscreen: stopped after {frames} frames");
        }
        if (running && gen == generation)
        {
            string why; lock (errTail) why = string.Join(" ", errTail.Where(l => l.Contains("error", StringComparison.OrdinalIgnoreCase)));
            App.Log("pcscreen: gpu-screen-recorder ended: " + string.Join(" | ", errTail));
            Deny(tr("Couldn't show the PC's screen: {0}", string.IsNullOrEmpty(why) ? tr("the screen recorder stopped") : why));
        }
    }

    /// Cuts a raw H.264 stream into access units (one frame each, with the SPS/PPS/SEI that lead it).
    sealed class AnnexB
    {
        readonly List<byte> pending = new();
        readonly List<byte> au = new();
        bool auHasSlice;

        public List<byte[]> Push(ReadOnlySpan<byte> data)
        {
            var done = new List<byte[]>();
            foreach (var b in data) pending.Add(b);
            // complete NAL units are the ones followed by another start code
            int start = FindStart(pending, 0);
            if (start < 0) { if (pending.Count > 8 << 20) pending.Clear(); return done; }
            while (true)
            {
                int scLen = pending[start + 2] == 1 ? 3 : 4;
                int next = FindStart(pending, start + scLen);
                if (next < 0) break;
                var nal = pending.GetRange(start + scLen, next - start - scLen);
                AddNal(nal, done);
                start = next;
            }
            pending.RemoveRange(0, start);
            return done;
        }

        void AddNal(List<byte> nal, List<byte[]> done)
        {
            if (nal.Count == 0) return;
            int type = nal[0] & 0x1f;
            bool slice = type == 1 || type == 5;
            bool firstMb = slice && nal.Count > 1 && (nal[1] & 0x80) != 0;   // first_mb_in_slice == 0
            bool startsNew = type is 9 or 7 or 8 or 6 || (slice && firstMb);
            if (startsNew && auHasSlice) { done.Add(au.ToArray()); au.Clear(); auHasSlice = false; }
            au.AddRange(new byte[] { 0, 0, 0, 1 });
            au.AddRange(nal);
            if (slice) auHasSlice = true;
        }

        static int FindStart(List<byte> d, int from)
        {
            for (int i = Math.Max(0, from); i + 3 < d.Count; i++)
            {
                if (d[i] != 0 || d[i + 1] != 0) continue;
                if (d[i + 2] == 1) return i;
                if (d[i + 2] == 0 && d[i + 3] == 1) return i;
            }
            return -1;
        }
    }

    /// Annex B access unit -> (SPS+PPS with start codes, the other NAL units, has an IDR slice).
    static (byte[] config, byte[] body, bool key) Split(ReadOnlySpan<byte> d)
    {
        var cfg = new List<byte>(); var body = new List<byte>(d.Length); bool key = false;
        int i = 0, start = -1;
        void Flush(ReadOnlySpan<byte> all, int from, int to)
        {
            if (from < 0 || to <= from) return;
            int type = all[from] & 0x1f;
            var nal = all[from..to];
            var target = type == 7 || type == 8 ? cfg : body;
            if (type == 5) key = true;
            if (type == 9) return;
            target.AddRange(new byte[] { 0, 0, 0, 1 });
            foreach (var b in nal) target.Add(b);
        }
        while (i + 3 <= d.Length)
        {
            int sc = d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 ? 3 : (i + 4 <= d.Length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1 ? 4 : 0);
            if (sc > 0) { Flush(d, start, i); i += sc; start = i; }
            else i++;
        }
        Flush(d, start, d.Length);
        return (cfg.ToArray(), body.ToArray(), key);
    }
}
