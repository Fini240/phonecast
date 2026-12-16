using System.Collections.Concurrent;
using System.IO.Compression;
using System.Text;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// A fake link: records what FileTransfer sends; [OnSend] can react (play the phone).
sealed class FakeLink : ITransferLink
{
    public readonly ConcurrentQueue<(byte type, byte[] p)> Sent = new();
    public volatile bool Closed;
    public bool Ack;
    public Action<byte, byte[]> OnSend = (_, _) => { };
    /// Every Send call, also those into a closed link (which HubLink drops silently).
    public int Attempts;
    public void Send(byte type, byte[] p) { Interlocked.Increment(ref Attempts); if (Closed) return; Sent.Enqueue((type, p)); OnSend(type, p); }
    public bool IsClosed => Closed;
    public bool FileAck => Ack;
    public List<(byte type, byte[] p)> Of(byte t) => Sent.Where(x => x.type == t).ToList();
    public static JsonObject J(byte[] p) => JsonNode.Parse(Encoding.UTF8.GetString(p)) as JsonObject;
}

/// A fake transfers list. [Deferred]: calls queue up like Ui.Post and run on Pump() (the UI thread being late).
sealed class FakeSink : ITransferSink
{
    int next;
    public bool Deferred;
    readonly ConcurrentQueue<Action> q = new();
    public readonly ConcurrentQueue<string> Events = new();
    public int NewId() => Interlocked.Increment(ref next);
    void Do(Action a) { if (Deferred) q.Enqueue(a); else a(); }
    public void Add(int id, string name, bool outgoing, long size) => Do(() => Events.Enqueue($"add {id} {name}"));
    public void Progress(int id, double f) => Do(() => Events.Enqueue($"progress {id}"));
    public void Finish(int id, string path) => Do(() => Events.Enqueue($"finish {id} {path}"));
    public void Fail(int id) => Do(() => Events.Enqueue($"fail {id}"));
    public void Pump() { while (q.TryDequeue(out var a)) a(); }
    public List<string> Ev(string kind) => Events.Where(e => e.StartsWith(kind + " ")).ToList();
}

static class Program
{
    static string root;
    static int fails;

    static byte[] U32(int v) => new[] { (byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v };
    static byte[] Data(int id, byte[] b) => U32(id).Concat(b).ToArray();
    static byte[] Begin(JsonObject o) => Encoding.UTF8.GetBytes(o.ToJsonString());

    static (FileTransfer ft, FakeSink sink, string dl) New(out List<(string path, string kind, int tid)> arrived)
    {
        var dir = Path.Combine(root, Guid.NewGuid().ToString("N"));
        var dl = Path.Combine(dir, "Downloads"); Directory.CreateDirectory(dl);
        var sink = new FakeSink();
        var got = new List<(string, string, int)>();
        var ft = new FileTransfer(sink, () => dl, Path.Combine(dir, "temp")) { Log = s => Console.WriteLine("      " + s) };
        ft.OnArrived = (p, k, t, _) => { lock (got) got.Add((p, k, t)); };
        arrived = got;
        return (ft, sink, dl);
    }

    static void Check(bool ok, string what) { if (!ok) throw new Exception("expected: " + what); }

    static void Test(string name, Action a)
    {
        try { a(); Console.WriteLine("PASS " + name); }
        catch (Exception e) { fails++; Console.WriteLine("FAIL " + name + ": " + e.Message); }
    }

    static string MakeFile(string dir, string name, int bytes, byte fill = 7)
    {
        Directory.CreateDirectory(dir);
        var p = Path.Combine(dir, name);
        File.WriteAllBytes(p, Enumerable.Repeat(fill, bytes).ToArray());
        return p;
    }

    static int Main()
    {
        root = Path.Combine(Path.GetTempPath(), "phonecast-transfer-tests-" + Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(root);

        // ---------------- receiving ----------------

        Test("short file (3 of 100 bytes) is rejected, partial deleted, phone told", () =>
        {
            var (ft, sink, dl) = New(out var arrived);
            var link = new FakeLink { Ack = true };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 5, ["name"] = "a.bin", ["size"] = 100 }));
            ft.Handle(link, FilePacket.Data, Data(5, new byte[] { 1, 2, 3 }));
            ft.Handle(link, FilePacket.End, U32(5));
            Check(Directory.GetFiles(dl).Length == 0, "no file left in Downloads");
            Check(arrived.Count == 0, "nothing reported as arrived");
            Check(sink.Ev("fail").Count == 1 && sink.Ev("finish").Count == 0, "transfer failed, not finished");
            var r = link.Of(FilePacket.Result);
            Check(r.Count == 1 && (bool)FakeLink.J(r[0].p)["ok"] == false && (int)FakeLink.J(r[0].p)["got"] == 3 && (int)FakeLink.J(r[0].p)["id"] == 5, "FileResult ok=false got=3 id=5");
        });

        Test("extra bytes are rejected at once (FileStop + FileResult), later FileEnd ignored", () =>
        {
            var (ft, sink, dl) = New(out var arrived);
            var link = new FakeLink { Ack = true };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 6, ["name"] = "b.bin", ["size"] = 3 }));
            ft.Handle(link, FilePacket.Data, Data(6, new byte[] { 1, 2 }));
            ft.Handle(link, FilePacket.Data, Data(6, new byte[] { 3, 4, 5 }));
            Check(ft.IncomingCount == 0, "aborted right away");
            ft.Handle(link, FilePacket.End, U32(6));
            Check(Directory.GetFiles(dl).Length == 0, "partial deleted");
            Check(arrived.Count == 0 && sink.Ev("finish").Count == 0 && sink.Ev("fail").Count == 1, "failed once, never finished");
            Check(link.Of(FilePacket.Stop).Count == 1 && link.Of(FilePacket.Result).Count == 1, "FileStop and FileResult sent");
        });

        Test("exact size is accepted and confirmed", () =>
        {
            var (ft, sink, dl) = New(out var arrived);
            var link = new FakeLink { Ack = true };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 7, ["name"] = "c.txt", ["size"] = 5 }));
            ft.Handle(link, FilePacket.Data, Data(7, Encoding.ASCII.GetBytes("hel")));
            ft.Handle(link, FilePacket.Data, Data(7, Encoding.ASCII.GetBytes("lo")));
            ft.Handle(link, FilePacket.End, U32(7));
            Check(File.ReadAllText(Path.Combine(dl, "c.txt")) == "hello", "file content");
            var r = FakeLink.J(link.Of(FilePacket.Result).Single().p);
            Check((bool)r["ok"] && (int)r["got"] == 5, "FileResult ok got=5");
            Check(arrived.Count == 1, "arrived once");
        });

        Test("old phone (no fileAck): failures send no FileStop/FileResult", () =>
        {
            var (ft, sink, dl) = New(out _);
            var link = new FakeLink { Ack = false };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 8, ["name"] = "d.bin", ["size"] = 100 }));
            ft.Handle(link, FilePacket.Data, Data(8, new byte[] { 1 }));
            ft.Handle(link, FilePacket.End, U32(8));
            Check(link.Sent.IsEmpty, "nothing sent to an old phone");
            Check(sink.Ev("fail").Count == 1, "failed");
        });

        Test("small file: FileEnd before the UI ran → the right transfer id finishes", () =>
        {
            var (ft, sink, dl) = New(out var arrived);
            sink.Deferred = true; // the UI thread hasn't run anything yet
            var link = new FakeLink();
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 9, ["name"] = "tiny.txt", ["size"] = 2 }));
            ft.Handle(link, FilePacket.Data, Data(9, new byte[] { 65, 66 }));
            ft.Handle(link, FilePacket.End, U32(9));
            Check(arrived.Count == 1 && arrived[0].tid != 0, "arrived with a non-zero transfer id");
            sink.Pump();
            var add = sink.Ev("add").Single().Split(' ')[1];
            var fin = sink.Ev("finish").Single().Split(' ')[1];
            Check(add == fin && add == arrived[0].tid.ToString(), $"finish id {fin} == added id {add}");
        });

        Test("idle incoming file times out after 60 s (injectable clock)", () =>
        {
            var (ft, sink, dl) = New(out _);
            double t = 1000; ft.Now = () => t;
            var link = new FakeLink { Ack = true };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 10, ["name"] = "slow.bin", ["size"] = 10 }));
            ft.Handle(link, FilePacket.Data, Data(10, new byte[] { 1 }));
            t += 59; ft.Tick(link);
            Check(ft.IncomingCount == 1, "still alive at 59 s");
            t += 2; ft.Tick(link);
            Check(ft.IncomingCount == 0 && Directory.GetFiles(dl).Length == 0, "aborted and deleted at 61 s");
            Check(sink.Ev("fail").Count == 1 && link.Of(FilePacket.Stop).Count == 1 && link.Of(FilePacket.Result).Count == 1, "failed + FileStop + FileResult");
        });

        Test("link closed aborts incoming files", () =>
        {
            var (ft, sink, dl) = New(out _);
            var link = new FakeLink { Ack = true };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 11, ["name"] = "x.bin", ["size"] = 10 }));
            ft.Handle(link, FilePacket.Data, Data(11, new byte[] { 1 }));
            link.Closed = true;
            ft.LinkClosed();
            Check(ft.IncomingCount == 0 && Directory.GetFiles(dl).Length == 0 && sink.Ev("fail").Count == 1, "aborted, deleted, failed");
        });

        Test("phone's FileCancel deletes the partial file", () =>
        {
            var (ft, sink, dl) = New(out _);
            var link = new FakeLink { Ack = true };
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 12, ["name"] = "y.bin", ["size"] = 10 }));
            ft.Handle(link, FilePacket.Data, Data(12, new byte[] { 1 }));
            ft.Handle(link, FilePacket.Cancel, U32(12));
            Check(Directory.GetFiles(dl).Length == 0 && sink.Ev("fail").Count == 1 && link.Sent.IsEmpty, "deleted, failed, nothing answered");
        });

        Test("incoming temp files (clipimg / not kept) get unique folders and are cleaned", () =>
        {
            var (ft, sink, dl) = New(out var arrived);
            var link = new FakeLink();
            string fetched = null;
            ft.Want(77, keep: false, then: p => fetched = p);
            ft.OnArrived = (p, k, t, then) => { lock (arrived) arrived.Add((p, k, t)); then?.Invoke(p); };
            foreach (var id in new[] { 20, 21 })
                ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = id, ["name"] = "clip.png", ["size"] = 1, ["kind"] = "clipimg" }));
            ft.Handle(link, FilePacket.Begin, Begin(new JsonObject { ["id"] = 22, ["name"] = "clip.png", ["size"] = 1, ["req"] = 77 }));
            foreach (var id in new[] { 20, 21, 22 }) { ft.Handle(link, FilePacket.Data, Data(id, new byte[] { (byte)id })); ft.Handle(link, FilePacket.End, U32(id)); }
            Check(arrived.Count == 3, "three arrived");
            var dirs = arrived.Select(a => Path.GetDirectoryName(a.path)).Distinct().ToList();
            Check(dirs.Count == 3 && dirs.All(d => Path.GetDirectoryName(d) == ft.TempRoot), "each in its own folder under the temp root");
            Check(arrived.All(a => Path.GetFileName(a.path) == "clip.png"), "file name kept");
            Check(fetched == arrived[2].path && Directory.GetFiles(dl).Length == 0, "not-kept fetch went to temp and its callback");
            Check(arrived[0].tid == 0 && sink.Ev("add").Count == 1, "clipimg makes no transfer row");
            foreach (var a in arrived.Take(2)) ft.DeleteTemp(a.path);
            Check(Directory.GetDirectories(ft.TempRoot).Length == 1, "clip folders removed after use");
            var aborted = new FakeLink { Ack = true };
            ft.Handle(aborted, FilePacket.Begin, Begin(new JsonObject { ["id"] = 23, ["name"] = "clip.png", ["size"] = 9, ["kind"] = "clipimg" }));
            ft.Handle(aborted, FilePacket.End, U32(23));
            Check(Directory.GetDirectories(ft.TempRoot).Length == 1, "a failed temp file leaves no folder");
        });

        // ---------------- sending ----------------

        Test("batch of 3 paths: each finishes with its own original path (folder too)", () =>
        {
            var (ft, sink, _) = New(out _);
            var src = Path.Combine(root, "batch-" + Guid.NewGuid().ToString("N")[..6]);
            var a = MakeFile(src, "one.txt", 10);
            var b = MakeFile(src, "two.txt", 20);
            var folder = Path.Combine(src, "three"); MakeFile(folder, "inner.txt", 5);
            var link = new FakeLink();
            int ok = ft.SendNow(link, new[] { a, b, folder });
            Check(ok == 3, "3 sent");
            var fin = sink.Ev("finish").Select(e => e.Split(' ', 3)[2]).ToList();
            Check(fin.SequenceEqual(new[] { a, b, folder }), "finish paths: " + string.Join(", ", fin));
            var names = link.Of(FilePacket.Begin).Select(x => (string)FakeLink.J(x.p)["name"]).ToList();
            Check(names.SequenceEqual(new[] { "one.txt", "two.txt", "three.zip" }), "names: " + string.Join(", ", names));
        });

        Test("folders zip into a unique temp folder per transfer (same name twice at once), cleaned after", () =>
        {
            var (ft, sink, _) = New(out _);
            var src = Path.Combine(root, "zip-" + Guid.NewGuid().ToString("N")[..6]);
            var f1 = Path.Combine(src, "x", "same"); MakeFile(f1, "first.txt", 3);
            var f2 = Path.Combine(src, "y", "same" + Path.DirectorySeparatorChar); MakeFile(f2, "second.txt", 4);
            var link = new FakeLink();
            var gate = new Barrier(2);
            var seen = new ConcurrentBag<string>();
            link.OnSend = (t, p) =>
            {
                if (t != FilePacket.Begin) return;
                gate.SignalAndWait(5000); // both zips exist now
                foreach (var d in Directory.GetDirectories(ft.TempRoot)) foreach (var z in Directory.GetFiles(d)) seen.Add(z);
                Check(gate.SignalAndWait(5000), "both scans finished before either sender can clean up");
            };
            var t1 = new Thread(() => ft.SendNow(link, new[] { f1 })); var t2 = new Thread(() => ft.SendNow(link, new[] { f2 }));
            t1.Start(); t2.Start(); t1.Join(); t2.Join();
            var zips = seen.Distinct().ToList();
            Check(zips.Count == 2 && zips.All(z => Path.GetFileName(z) == "same.zip"), "two different same.zip files: " + string.Join(", ", zips));
            // each id's bytes are its own folder's zip
            var bytes = new Dictionary<int, List<byte>>();
            foreach (var (t, p) in link.Sent.Where(x => x.type == FilePacket.Data))
            {
                int id = p[0] << 24 | p[1] << 16 | p[2] << 8 | p[3];
                if (!bytes.TryGetValue(id, out var l)) bytes[id] = l = new();
                l.AddRange(p.Skip(4));
            }
            var entries = bytes.Values.Select(l => { using var za = new ZipArchive(new MemoryStream(l.ToArray())); return string.Join(",", za.Entries.Select(e => e.FullName)); }).OrderBy(x => x).ToList();
            Check(entries.SequenceEqual(new[] { "same/first.txt", "same/second.txt" }), "zip contents: " + string.Join(" | ", entries));
            Check(Directory.GetDirectories(ft.TempRoot).Length == 0, "temp folders deleted");
            Check(sink.Ev("finish").Count == 2, "both finished");
        });

        Test("FileStop from the phone stops the sender (FileCancel, failed, no FileEnd)", () =>
        {
            var (ft, sink, _) = New(out _);
            ft.ChunkSize = 10;
            var file = MakeFile(Path.Combine(root, "stop"), "big.bin", 1000);
            var link = new FakeLink { Ack = true };
            int data = 0;
            link.OnSend = (t, p) =>
            {
                if (t == FilePacket.Data && ++data == 2) ft.Handle(link, FilePacket.Stop, p.Take(4).ToArray());
            };
            int ok = ft.SendNow(link, new[] { file });
            Check(ok == 0, "not sent");
            Check(link.Of(FilePacket.Cancel).Count == 1 && link.Of(FilePacket.End).Count == 0, "FileCancel, no FileEnd");
            Check(link.Of(FilePacket.Data).Count < 5, "stopped early (" + link.Of(FilePacket.Data).Count + " chunks)");
            Check(sink.Ev("fail").Count == 1 && sink.Ev("finish").Count == 0, "failed");
            Check(ft.OutgoingCount == 0, "forgotten");
        });

        Test("no FileResult → result timeout → failed (timeout injectable)", () =>
        {
            var (ft, sink, _) = New(out _);
            ft.ResultTimeout = 0.3;
            var file = MakeFile(Path.Combine(root, "noack"), "f.bin", 50);
            var link = new FakeLink { Ack = true };
            var sw = System.Diagnostics.Stopwatch.StartNew();
            int ok = ft.SendNow(link, new[] { file });
            Check(ok == 0 && sink.Ev("fail").Count == 1 && sink.Ev("finish").Count == 0, "failed after the timeout");
            Check(sw.Elapsed.TotalSeconds < 5, "didn't wait the real 60 s");
            Check(link.Of(FilePacket.End).Count == 1 && link.Of(FilePacket.Cancel).Count == 0, "FileEnd was sent, no cancel after it");
        });

        Test("FileResult ok → finished; FileResult ok=false → failed", () =>
        {
            foreach (var accept in new[] { true, false })
            {
                var (ft, sink, _) = New(out _);
                var file = MakeFile(Path.Combine(root, "ack" + accept), "f.bin", 50);
                var link = new FakeLink { Ack = true };
                long got = 0;
                link.OnSend = (t, p) =>
                {
                    if (t == FilePacket.Data) got += p.Length - 4;
                    if (t == FilePacket.End) ThreadPool.QueueUserWorkItem(_ => ft.Handle(link, FilePacket.Result,
                        Begin(new JsonObject { ["id"] = p[0] << 24 | p[1] << 16 | p[2] << 8 | p[3], ["ok"] = accept, ["got"] = got })));
                };
                int ok = ft.SendNow(link, new[] { file });
                Check(ok == (accept ? 1 : 0) && sink.Ev(accept ? "finish" : "fail").Count == 1, $"accept={accept}");
            }
        });

        Test("old phone (no fileAck): sent without waiting for a result", () =>
        {
            var (ft, sink, _) = New(out _);
            var file = MakeFile(Path.Combine(root, "old"), "f.bin", 50);
            var link = new FakeLink { Ack = false };
            Check(ft.SendNow(link, new[] { file }) == 1 && sink.Ev("finish").Count == 1, "finished");
        });

        Test("link lost while sending → failed, not reported as sent", () =>
        {
            var (ft, sink, _) = New(out _);
            ft.ChunkSize = 10;
            var file = MakeFile(Path.Combine(root, "lost"), "f.bin", 1000);
            var link = new FakeLink();
            int data = 0;
            link.OnSend = (t, p) => { if (t == FilePacket.Data && ++data == 3) link.Closed = true; };
            Check(ft.SendNow(link, new[] { file }) == 0 && sink.Ev("fail").Count == 1 && sink.Ev("finish").Count == 0, "failed");
            Check(link.Attempts < 6, $"stopped at once, not read to the end into the dead link ({link.Attempts} sends)");
        });

        Test("link closed while waiting for FileResult → failed fast", () =>
        {
            var (ft, sink, _) = New(out _);
            ft.ResultTimeout = 30;
            var file = MakeFile(Path.Combine(root, "lostack"), "f.bin", 10);
            var link = new FakeLink { Ack = true };
            link.OnSend = (t, p) => { if (t == FilePacket.End) ThreadPool.QueueUserWorkItem(_ => { Thread.Sleep(100); link.Closed = true; ft.LinkClosed(); }); };
            var sw = System.Diagnostics.Stopwatch.StartNew();
            Check(ft.SendNow(link, new[] { file }) == 0 && sw.Elapsed.TotalSeconds < 5 && sink.Ev("fail").Count == 1, "failed quickly");
        });

        Test("bytes sent == announced size, even if the file grows meanwhile", () =>
        {
            var (ft, sink, _) = New(out _);
            ft.ChunkSize = 10;
            var file = MakeFile(Path.Combine(root, "grow"), "g.bin", 30);
            var link = new FakeLink();
            bool grown = false;
            link.OnSend = (t, p) => { if (t == FilePacket.Begin && !grown) { grown = true; using var fs = new FileStream(file, FileMode.Append, FileAccess.Write, FileShare.ReadWrite); fs.Write(new byte[25]); } };
            ft.SendNow(link, new[] { file });
            long announced = (long)FakeLink.J(link.Of(FilePacket.Begin).Single().p)["size"];
            long sent = link.Of(FilePacket.Data).Sum(x => (long)x.p.Length - 4);
            Check(announced == 30 && sent == 30, $"announced {announced}, sent {sent}");
        });

        Test("clip temp file sent with deleteAfter is removed with its folder", () =>
        {
            var (ft, sink, _) = New(out _);
            var tmp = Path.Combine(ft.NewTempDir(), "phonecast-clip.png");
            File.WriteAllBytes(tmp, new byte[] { 1, 2, 3 });
            var link = new FakeLink();
            Check(ft.SendNow(link, new[] { tmp }, clip: true, deleteAfter: true) == 1, "sent");
            Check(!File.Exists(tmp) && Directory.GetDirectories(ft.TempRoot).Length == 0, "temp gone");
            Check(sink.Events.IsEmpty, "clip makes no transfer row");
        });

        try { Directory.Delete(root, true); } catch { }
        Console.WriteLine(fails == 0 ? "ALL PASSED" : $"{fails} FAILED");
        return fails == 0 ? 0 : 1;
    }
}
