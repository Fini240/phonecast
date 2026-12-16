using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// The link's file packets (HubLink uses the same numbers). Same on the phone, the Mac, Windows and Linux.
static class FilePacket
{
    /// FileBegin json {id,name,size,req,kind?,dir?,clip?}; FileData u32 BE id + bytes; FileEnd u32 id;
    /// FileCancel u32 id (sender → receiver: abort); FileStop u32 id (receiver → sender: stop sending your [id]);
    /// FileResult json {id (the sender's), ok, got, error?} (receiver → sender, after FileEnd or a receiver-side failure).
    public const byte Begin = 20, Data = 21, End = 22, Cancel = 23, Stop = 24, Result = 25;
}

/// The connection a transfer runs over (HubLink). [FileAck]: the phone answers with FileStop/FileResult.
interface ITransferLink
{
    void Send(byte type, byte[] payload);
    bool IsClosed { get; }
    bool FileAck { get; }
}

/// The transfers list in the window. [NewId] is synchronous and thread-safe (any thread); the others may be
/// posted to the UI thread, in call order (App: Store.Shared via Ui.Post).
interface ITransferSink
{
    int NewId();
    void Add(int id, string name, bool outgoing, long size);
    void Progress(int id, double fraction);
    void Finish(int id, string path);
    void Fail(int id);
}

/// Files both ways over the phone link, shared by the Windows and Linux apps (no UI code here):
/// receiving (FileBegin/Data/End/Cancel → a file in Downloads or temp, checked against its size), sending
/// (folders zipped into a per-transfer temp folder), FileStop/FileResult when the phone supports them,
/// idle and result timeouts, and failing everything in flight when the link closes.
sealed class FileTransfer
{
    readonly ITransferSink sink;
    readonly Func<string> downloadsDir;
    /// Temp root (…/PhoneCast); every transfer gets its own subfolder in it.
    public readonly string TempRoot;
    public Action<string> Log = _ => { };
    /// An incoming file is complete: (path, kind, transfer id or 0, the FetchFile callback or null). Any thread.
    public Action<string, string, int, Action<string>> OnArrived = (_, _, _, _) => { };
    /// A file reached the phone (confirmed when the phone supports fileAck): (name, dir, clip). Any thread.
    public Action<string, string, bool> OnSent = (_, _, _) => { };
    /// Seconds without data before an incoming file is given up.
    public double IdleTimeout = 60;
    /// Seconds to wait for the phone's FileResult after FileEnd.
    public double ResultTimeout = 60;
    public Func<double> Now = () => Stopwatch.GetTimestamp() / (double)Stopwatch.Frequency;
    public int ChunkSize = 256 * 1024;

    public FileTransfer(ITransferSink sink, Func<string> downloadsDir, string tempRoot)
    {
        this.sink = sink; this.downloadsDir = downloadsDir; TempRoot = tempRoot;
    }

    static int U32(byte[] p) => p[0] << 24 | p[1] << 16 | p[2] << 8 | p[3];
    static byte[] U32(int v) => new[] { (byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v };

    /// A fresh, empty folder under TempRoot for one transfer.
    public string NewTempDir()
    {
        var d = Path.Combine(TempRoot, Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(d);
        return d;
    }

    static void DeleteDir(string d) { if (d != null) try { Directory.Delete(d, true); } catch { } }

    /// Deletes a temp file and, when it sits in its own folder under TempRoot (NewTempDir), that folder.
    public void DeleteTemp(string path)
    {
        try { File.Delete(path); } catch { }
        var d = Path.GetDirectoryName(path);
        if (d != null && Path.GetDirectoryName(d) is string parent
            && Path.GetFullPath(parent).TrimEnd(Path.DirectorySeparatorChar) == Path.GetFullPath(TempRoot).TrimEnd(Path.DirectorySeparatorChar))
            DeleteDir(d);
    }

    /// Removes per-transfer temp folders older than [maxAgeHours] (left over from a crash, or kept for a FetchFile callback).
    public void SweepTemp(double maxAgeHours = 24)
    {
        try
        {
            if (!Directory.Exists(TempRoot)) return;
            foreach (var d in Directory.GetDirectories(TempRoot))
                if ((DateTime.UtcNow - Directory.GetLastWriteTimeUtc(d)).TotalHours > maxAgeHours) DeleteDir(d);
        }
        catch { }
    }

    /// Handles a file packet (any thread); false = not a file packet.
    public bool Handle(ITransferLink link, byte type, byte[] p)
    {
        switch (type)
        {
            case FilePacket.Begin: OnBegin(link, p); return true;
            case FilePacket.Data: OnData(link, p); return true;
            case FilePacket.End: OnEnd(link, p); return true;
            case FilePacket.Cancel: OnCancel(p); return true;
            case FilePacket.Stop: OnStop(p); return true;
            case FilePacket.Result: OnResult(p); return true;
        }
        return false;
    }

    // =====================================================================
    // receiving

    sealed class Incoming
    {
        public FileStream Fs; public string Path, Name, Kind, TempDir; public long Size, Got; public int Id, Req, Transfer, LastPct = -1;
        public double LastAt;
    }
    readonly object inLock = new();
    readonly Dictionary<int, Incoming> incoming = new();
    readonly ConcurrentDictionary<int, (Action<string> then, bool keep)> wanted = new();

    /// FetchFile: the file the phone sends with this [req] goes to [then] (keep = Downloads, else a temp folder).
    public void Want(int req, bool keep, Action<string> then) => wanted[req] = (then, keep);
    public void Unwant(int req) => wanted.TryRemove(req, out _);

    public int IncomingCount { get { lock (inLock) return incoming.Count; } }

    public static string SafeName(string n)
    {
        foreach (var c in Path.GetInvalidFileNameChars().Concat(new[] { '/', '\\', ':' })) n = n.Replace(c, '_');
        n = n.Trim().TrimStart('.');
        return n == "" ? "file" : n;
    }

    public static string Unique(string path)
    {
        if (!File.Exists(path)) return path;
        var dir = Path.GetDirectoryName(path); var b = Path.GetFileNameWithoutExtension(path); var e = Path.GetExtension(path);
        for (int i = 2; ; i++) { var p = Path.Combine(dir, $"{b} {i}{e}"); if (!File.Exists(p)) return p; }
    }

    static JsonObject Json(byte[] p) { try { return JsonNode.Parse(Encoding.UTF8.GetString(p)) as JsonObject; } catch { return null; } }

    void OnBegin(ITransferLink link, byte[] p)
    {
        if (Json(p) is not JsonObject o) return;
        int id = (int?)o["id"] ?? 0;
        var name = SafeName((string)o["name"] ?? "file");
        int req = (int?)o["req"] ?? 0;
        long size = (long?)o["size"] ?? -1;
        // unrequested files say what they are for: "clipimg" (a copied picture), "screenshot" (new on the phone)
        var kind = (string)o["kind"];
        bool temp = kind == "clipimg" || (req != 0 && wanted.TryGetValue(req, out var w) && !w.keep);
        lock (inLock) if (incoming.Remove(id, out var old)) Abort(link, old, "begun again", stop: false);
        int tid = kind != "clipimg" ? sink.NewId() : 0;
        if (tid != 0) sink.Add(tid, name, false, size);
        string tempDir = null, path = null;
        try
        {
            string dir;
            if (temp) dir = tempDir = NewTempDir();
            else { dir = downloadsDir(); Directory.CreateDirectory(dir); }
            path = Unique(Path.Combine(dir, name));
            var f = new Incoming { Fs = File.Create(path), Id = id, Path = path, Name = name, Kind = kind, TempDir = tempDir, Size = size, Req = req, Transfer = tid, LastAt = Now() };
            lock (inLock) incoming[id] = f;
        }
        catch (Exception e)
        {
            Log("link: file " + e.Message);
            DeleteDir(tempDir);
            if (tid != 0) sink.Fail(tid);
            if (req != 0) Unwant(req);
            Refuse(link, id, 0, e.Message, stop: true);
        }
    }

    void OnData(ITransferLink link, byte[] p)
    {
        if (p.Length < 4) return;
        int id = U32(p);
        Incoming f;
        lock (inLock)
        {
            if (!incoming.TryGetValue(id, out f)) return;
            int n = p.Length - 4;
            if (f.Size >= 0 && f.Got + n > f.Size)
            {
                incoming.Remove(id);
                Abort(link, f, $"more data than announced ({f.Got + n} > {f.Size} bytes)", stop: true);
                return;
            }
            try { f.Fs.Write(p, 4, n); }
            catch (Exception e)
            {
                incoming.Remove(id);
                Abort(link, f, "write: " + e.Message, stop: true);
                return;
            }
            f.Got += n;
            f.LastAt = Now();
        }
        if (f.Size > 0 && f.Transfer != 0)
        {
            int pct = (int)(f.Got * 100 / f.Size);
            if (pct != f.LastPct) { f.LastPct = pct; sink.Progress(f.Transfer, pct / 100.0); }
        }
    }

    void OnEnd(ITransferLink link, byte[] p)
    {
        if (p.Length < 4) return;
        int id = U32(p);
        Incoming f;
        lock (inLock) if (!incoming.Remove(id, out f)) return;
        if (f.Size >= 0 && f.Got != f.Size) { Abort(link, f, $"incomplete ({f.Got} of {f.Size} bytes)", stop: false); return; }
        try { f.Fs.Flush(true); f.Fs.Dispose(); }
        catch (Exception e) { Abort(link, f, "close: " + e.Message, stop: false); return; }
        if (link.FileAck) link.Send(FilePacket.Result, Encoding.UTF8.GetBytes(new JsonObject { ["id"] = id, ["ok"] = true, ["got"] = f.Got }.ToJsonString()));
        Action<string> then = null;
        if (f.Req != 0 && wanted.TryRemove(f.Req, out var w)) then = w.then;
        Log($"link: received {f.Path} ({f.Got} bytes)");
        if (f.Transfer != 0) sink.Finish(f.Transfer, f.Path);
        OnArrived(f.Path, f.Kind, f.Transfer, then);
    }

    void OnCancel(byte[] p)
    {
        if (p.Length < 4) return;
        Incoming f;
        lock (inLock) if (!incoming.Remove(U32(p), out f)) return;
        // the sender gave up: nothing to answer
        Abort(null, f, "cancelled by the phone", stop: false);
    }

    /// Gives up an incoming file: partial file deleted, transfer failed, and (if the phone supports it) told why.
    void Abort(ITransferLink link, Incoming f, string why, bool stop)
    {
        Log($"link: receiving {f.Name} failed: {why}");
        try { f.Fs.Dispose(); } catch { }
        try { File.Delete(f.Path); } catch { }
        DeleteDir(f.TempDir);
        if (f.Transfer != 0) sink.Fail(f.Transfer);
        if (f.Req != 0) Unwant(f.Req);
        if (link != null) Refuse(link, f.Id, f.Got, why, stop);
    }

    void Refuse(ITransferLink link, int id, long got, string why, bool stop)
    {
        if (link == null || !link.FileAck || link.IsClosed) return;
        if (stop) link.Send(FilePacket.Stop, U32(id));
        link.Send(FilePacket.Result, Encoding.UTF8.GetBytes(new JsonObject { ["id"] = id, ["ok"] = false, ["got"] = got, ["error"] = why }.ToJsonString()));
    }

    /// Call every few seconds: gives up incoming files that got no data for IdleTimeout seconds.
    public void Tick(ITransferLink link)
    {
        double now = Now();
        List<Incoming> stale;
        lock (inLock)
        {
            stale = incoming.Values.Where(f => now - f.LastAt > IdleTimeout).ToList();
            foreach (var f in stale) incoming.Remove(f.Id);
        }
        foreach (var f in stale) Abort(link, f, $"no data for {IdleTimeout:0} s", stop: true);
    }

    /// The link is gone: every incoming file is aborted and every outgoing one fails.
    public void LinkClosed()
    {
        List<Incoming> all;
        lock (inLock) { all = incoming.Values.ToList(); incoming.Clear(); }
        foreach (var f in all) Abort(null, f, "the link closed", stop: false);
        foreach (var o in outgoing.Values) o.Abort("the link closed");
    }

    // =====================================================================
    // sending

    sealed class Outgoing
    {
        public int Id;
        public volatile string StopReason;
        public readonly ManualResetEventSlim Signal = new();
        public JsonObject Result;
        public void Abort(string why) { StopReason ??= why; Signal.Set(); }
    }
    readonly ConcurrentDictionary<int, Outgoing> outgoing = new();
    int nextFileId;

    public int OutgoingCount => outgoing.Count;

    void OnStop(byte[] p)
    {
        if (p.Length < 4) return;
        if (outgoing.TryGetValue(U32(p), out var o)) o.Abort("the phone stopped it");
    }

    void OnResult(byte[] p)
    {
        if (Json(p) is not JsonObject r || (int?)r["id"] is not int id || !outgoing.TryGetValue(id, out var o)) return;
        o.Result = r;
        o.Signal.Set();
    }

    /// Sends [paths] (folders zipped) one after another on a background thread.
    public void Send(ITransferLink link, string[] paths, string dir = null, bool clip = false, bool deleteAfter = false) =>
        new Thread(() => SendNow(link, paths, dir, clip, deleteAfter)) { IsBackground = true, Name = "hub-send" }.Start();

    /// Sends [paths] on the calling thread; [deleteAfter] = the files are temporary (their folder is removed).
    /// Returns how many arrived.
    public int SendNow(ITransferLink link, string[] paths, string dir = null, bool clip = false, bool deleteAfter = false)
    {
        int ok = 0;
        foreach (var original in paths)
        {
            if (SendOne(link, original, dir, clip)) ok++;
            if (deleteAfter) DeleteTemp(original);
        }
        return ok;
    }

    bool SendOne(ITransferLink link, string original, string dir, bool clip)
    {
        var o = new Outgoing { Id = Interlocked.Increment(ref nextFileId) };
        outgoing[o.Id] = o;
        string zipDir = null; int tid = 0; bool begun = false, ended = false;
        var name = Path.GetFileName(Path.TrimEndingDirectorySeparator(original));
        try
        {
            var path = original;
            if (Directory.Exists(path))
            {
                // its own temp folder per transfer, the name the phone sees stays "<folder>.zip"
                zipDir = NewTempDir();
                path = Path.Combine(zipDir, SafeName(name) + ".zip");
                System.IO.Compression.ZipFile.CreateFromDirectory(original, path, System.IO.Compression.CompressionLevel.Fastest, true);
            }
            var fi = new FileInfo(path);
            name = fi.Name;
            long size = fi.Length;
            if (!clip) { tid = sink.NewId(); sink.Add(tid, name, true, size); }
            if (link.IsClosed) throw new IOException("the link closed");
            var begin = new JsonObject { ["id"] = o.Id, ["name"] = name, ["size"] = size };
            if (clip) begin["clip"] = true;
            if (!string.IsNullOrEmpty(dir)) begin["dir"] = dir;
            using (var fs = fi.OpenRead())
            {
                link.Send(FilePacket.Begin, Encoding.UTF8.GetBytes(begin.ToJsonString()));
                begun = true;
                var buf = new byte[ChunkSize + 4];
                Buffer.BlockCopy(U32(o.Id), 0, buf, 0, 4);
                long sent = 0; int lastPct = -1;
                while (sent < size)
                {
                    if (o.StopReason != null) throw new IOException(o.StopReason);
                    // never more than announced: a file that grows meanwhile is cut at its size
                    int n = fs.Read(buf, 4, (int)Math.Min(ChunkSize, size - sent));
                    if (n <= 0) throw new IOException($"the file got shorter while sending ({sent} of {size} bytes)");
                    link.Send(FilePacket.Data, buf.AsSpan(0, n + 4).ToArray());
                    if (link.IsClosed) throw new IOException("the link closed");
                    sent += n;
                    int pct = size > 0 ? (int)(sent * 100 / size) : 100;
                    if (tid != 0 && pct != lastPct) { lastPct = pct; sink.Progress(tid, pct / 100.0); }
                }
            }
            if (o.StopReason != null) throw new IOException(o.StopReason);
            link.Send(FilePacket.End, U32(o.Id));
            ended = true;
            if (link.IsClosed) throw new IOException("the link closed");
            if (link.FileAck)
            {
                // only a confirmed file counts as sent
                var until = Now() + ResultTimeout;
                while (!o.Signal.Wait(TimeSpan.FromSeconds(Math.Clamp(until - Now(), 0, 1))))
                {
                    if (link.IsClosed) throw new IOException("the link closed");
                    if (Now() >= until) throw new IOException($"the phone didn't confirm the file in {ResultTimeout:0} s");
                }
                var r = o.Result;
                if (r == null) throw new IOException(o.StopReason ?? "no answer");
                if (!((bool?)r["ok"] ?? false)) throw new IOException("the phone refused it: " + ((string)r["error"] ?? "?"));
                if ((long?)r["got"] is long got && got != size) throw new IOException($"the phone got {got} of {size} bytes");
            }
            Log($"link: sent {original} ({size} bytes)");
            if (tid != 0) sink.Finish(tid, original);
            OnSent(name, dir, clip);
            return true;
        }
        catch (Exception e)
        {
            Log($"link: send {name} failed: {e.Message}");
            if (begun && !ended && !link.IsClosed) link.Send(FilePacket.Cancel, U32(o.Id));
            if (tid != 0) sink.Fail(tid);
            return false;
        }
        finally
        {
            outgoing.TryRemove(o.Id, out _);
            DeleteDir(zipDir);
        }
    }
}
