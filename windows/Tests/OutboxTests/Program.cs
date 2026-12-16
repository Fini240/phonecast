using PhoneCast;

int fails = 0;
void Check(bool ok, string what) { Console.WriteLine((ok ? "ok   " : "FAIL ") + what); if (!ok) fails++; }

var dir = Path.Combine(Path.GetTempPath(), "outbox-test-" + Guid.NewGuid().ToString("N"));
Directory.CreateDirectory(dir);
string F(string n, string text = "hello") { var p = Path.Combine(dir, n); File.WriteAllText(p, text); return p; }
try
{
    var o = new Outbox();
    var a = F("a.txt");
    var items = o.Prepare(new[] { a, dir, Path.Combine(dir, "missing") }, out var rej);
    Check(items.Count == 1 && rej == 2, "folders and missing files are refused");

    Check(o.Add("K1", items) == 1 && o.Count == 1, "confirmed file is queued");
    var ready = o.Take("K1", out var sk);
    Check(ready.Count == 1 && sk == 0 && o.Count == 0, "same phone gets it, queue emptied");

    o.Add("K1", o.Prepare(new[] { a }, out _));
    ready = o.Take("K2", out sk);
    Check(ready.Count == 0 && sk == 1 && o.Count == 0, "other phone gets nothing, queue dropped");
    Check(o.Take("K1", out _).Count == 0, "no second delivery");

    o.Add("K1", o.Prepare(new[] { a }, out _));
    File.WriteAllText(a, "changed content");
    ready = o.Take("K1", out sk);
    Check(ready.Count == 0 && sk == 1, "size change skips the file");

    var b = F("b.txt", "12345");
    o.Add("K1", o.Prepare(new[] { b }, out _));
    File.SetLastWriteTimeUtc(b, DateTime.UtcNow.AddMinutes(-7));
    Check(o.Take("K1", out sk).Count == 0 && sk == 1, "mtime change (same size) skips the file");

    var c = F("c.txt");
    o.Add("K1", o.Prepare(new[] { c }, out _));
    File.Delete(c);
    Check(o.Take("K1", out sk).Count == 0 && sk == 1, "deleted file skipped");

    var clock = DateTime.UtcNow; o.Now = () => clock;
    var d = F("d.txt");
    o.Add("K1", o.Prepare(new[] { d }, out _));
    clock += o.Ttl + TimeSpan.FromMinutes(1);
    Check(o.Take("K1", out sk).Count == 0 && sk == 1, "expired queue not delivered");

    o.Excluded = p => p.StartsWith(dir);
    Check(o.Prepare(new[] { d }, out rej).Count == 0 && rej == 1, "excluded (temp) paths refused");
    o.Excluded = _ => false;

    Check(o.Add(null, o.Prepare(new[] { d }, out _)) == 0 && o.Add("", o.Prepare(new[] { d }, out _)) == 0, "no pinned key, no queue");

    var many = Enumerable.Range(0, Outbox.MaxFiles + 5).Select(i => F($"m{i}.txt")).ToArray();
    var pr = o.Prepare(many, out rej);
    Check(pr.Count == Outbox.MaxFiles && rej == 5, "file count is bounded");
    o.Add("K1", pr);
    Check(o.Prepare(new[] { d }, out _).Count == 0, "full queue takes no more");
    o.Clear();
    Check(o.Count == 0, "clear empties the queue");

    var big = Path.Combine(dir, "big.bin");
    using (var fs = File.Create(big)) fs.SetLength(Outbox.MaxFileBytes + 1);
    Check(o.Prepare(new[] { big }, out _).Count == 0, "oversized file refused");
    File.Delete(big);

    if (!OperatingSystem.IsWindows())
    {
        var link = Path.Combine(dir, "link.txt");
        File.CreateSymbolicLink(link, F("target.txt"));
        Check(o.Prepare(new[] { link }, out _).Count == 0, "symlink refused");
    }
}
finally { try { Directory.Delete(dir, true); } catch { } }
Console.WriteLine(fails == 0 ? "all passed" : fails + " failed");
return fails == 0 ? 0 : 1;
