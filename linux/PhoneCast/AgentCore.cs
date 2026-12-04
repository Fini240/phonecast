using System.Diagnostics;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace PhoneCast;

// The agents feature on Linux: a port of the Mac's AgentHub/AgentTmux/AgentScreen/ClaudeSource (Swift) so the phone's
// Agents tab works with Claude Code and Codex on this PC. Same tmux server layout (~/.phonecast/agents/tmux.sock with
// @pc_id/@pc_agent/@pc_native), so chats the Mac drives over SSH and chats started here are the same chats.

/// One chat (top-level or subagent) as the phone sees it.
sealed class AgentSession
{
    public string Id, Agent, NativeId, Title, Cwd, Model, Status, Stage, LastMessage, ParentId, AgentName, AgentRole, Task, Transcript, Mode, OverBudget;
    public double UpdatedAt;
    public bool Managed, Live, CanResume, IsSubagent, Attached;
    public JsonObject Usage;

    public AgentSession Copy() => (AgentSession)MemberwiseClone();

    public JsonObject Json()
    {
        var o = new JsonObject { ["id"] = Id, ["agent"] = Agent, ["title"] = Title, ["status"] = Status, ["updatedAt"] = (long)(UpdatedAt * 1000),
            ["managed"] = Managed, ["live"] = Live, ["canResume"] = CanResume };
        void S(string k, string v) { if (v != null) o[k] = v; }
        S("nativeId", NativeId); S("cwd", Cwd); S("model", Model); S("stage", Stage); S("last", LastMessage); S("parent", ParentId);
        if (IsSubagent) o["sub"] = true;
        S("name", AgentName); S("role", AgentRole); S("task", Task);
        if (Attached) o["attached"] = true;
        S("mode", Mode);
        if (Usage != null) o["usage"] = Usage.DeepClone();
        S("over", OverBudget);
        return o;
    }
}

sealed record AgentMessage(string Id, string Role, string Text, double Ts, string Tool = null)
{
    public JsonObject Json()
    {
        var o = new JsonObject { ["id"] = Id, ["r"] = Role, ["t"] = Text, ["ts"] = (long)(Ts * 1000) };
        if (Tool != null) o["tool"] = Tool;
        return o;
    }
}

sealed class AgentFail : Exception { public AgentFail(string m) : base(m) { } }

static class AgentText
{
    public const int MaxMessage = 8000, MaxTool = 1500, LastMessage = 240;

    static readonly (Regex, string)[] redactions =
    {
        (new Regex(@"-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)"), "[redacted private key]"),
        (new Regex(@"\b(sk-(?:ant-|proj-)?[A-Za-z0-9_\-]{16,})"), "[redacted]"),
        (new Regex(@"\b(gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})"), "[redacted]"),
        (new Regex(@"\b(xox[abposr]-[A-Za-z0-9-]{10,})"), "[redacted]"),
        (new Regex(@"\bAKIA[0-9A-Z]{16}\b"), "[redacted]"),
        (new Regex(@"\bAIza[0-9A-Za-z_\-]{30,}"), "[redacted]"),
        (new Regex(@"\b(ya29\.[0-9A-Za-z_\-]{20,})"), "[redacted]"),
        (new Regex(@"\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{5,}"), "[redacted jwt]"),
        (new Regex(@"(?i)\b(bearer)\s+[A-Za-z0-9._\-+/=]{16,}"), "$1 [redacted]"),
        (new Regex(@"(?i)\b([A-Z0-9_]*(?:api[_-]?key|secret|token|passwd|password|private[_-]?key|auth)[A-Z0-9_]*)(\s*[=:]\s*)(['""]?)[^\s'""]{8,}\3"), "$1$2$3[redacted]$3"),
    };

    public static string Redact(string s)
    {
        foreach (var (r, w) in redactions) s = r.Replace(s, w);
        return s;
    }

    public static string Clip(string s, int n)
    {
        if (s == null) return null;
        var si = new StringInfo(s);
        if (si.LengthInTextElements <= n) return s;
        return si.SubstringByTextElements(0, Math.Max(0, n - 1)).Trim() + "…";
    }

    public static string Clean(object v, int limit = MaxMessage)
    {
        if (v is JsonNode jn && jn.GetValueKind() == JsonValueKind.String) v = jn.GetValue<string>();
        if (v is not string s) return "";
        return Clip(Redact(s.Replace("\r\n", "\n")).Trim(), limit);
    }

    public static string OneLine(string s, int n) => Clip(string.Join(" ", (s ?? "").Split((char[])null, StringSplitOptions.RemoveEmptyEntries)), n);
}

/// JSON helpers over JsonNode (the Swift code works on [String: Any]).
static class J
{
    public static string Str(this JsonNode n, string k) => n is JsonObject o && o[k] is JsonValue v && v.GetValueKind() == JsonValueKind.String ? v.GetValue<string>() : null;
    public static bool Bool(this JsonNode n, string k) => n is JsonObject o && o[k] is JsonValue v && v.GetValueKind() == JsonValueKind.True;
    public static bool IsFalse(this JsonNode n, string k) => n is JsonObject o && o[k] is JsonValue v && v.GetValueKind() == JsonValueKind.False;
    public static int? Int(this JsonNode n, string k) => n is JsonObject o && o[k] is JsonValue v && v.GetValueKind() == JsonValueKind.Number && v.TryGetValue<double>(out var d) ? (int)d : null;
    public static double? Num(this JsonNode n, string k) => n is JsonObject o && o[k] is JsonValue v && v.GetValueKind() == JsonValueKind.Number && v.TryGetValue<double>(out var d) ? d : null;
    public static JsonObject Obj(this JsonNode n, string k) => n is JsonObject o ? o[k] as JsonObject : null;
    public static JsonArray Arr(this JsonNode n, string k) => n is JsonObject o ? o[k] as JsonArray : null;
    public static IEnumerable<JsonObject> Objs(this JsonArray a) => a == null ? Enumerable.Empty<JsonObject>() : a.OfType<JsonObject>();
}

static class Iso
{
    /// ISO string, epoch seconds or epoch ms → epoch seconds.
    public static double? Parse(JsonNode v)
    {
        if (v is not JsonValue jv) return null;
        if (jv.GetValueKind() == JsonValueKind.Number && jv.TryGetValue<double>(out var d)) return d > 1e11 ? d / 1000 : d;
        if (jv.GetValueKind() == JsonValueKind.String && DateTimeOffset.TryParse(jv.GetValue<string>(), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var t))
            return t.ToUnixTimeMilliseconds() / 1000.0;
        return null;
    }
}

readonly record struct FileStamp(double Mtime, long Size)
{
    public static FileStamp? Of(string path)
    {
        try
        {
            var fi = new FileInfo(path);
            if (!fi.Exists) return null;
            return new FileStamp(new DateTimeOffset(fi.LastWriteTimeUtc).ToUnixTimeMilliseconds() / 1000.0, fi.Length);
        }
        catch { return null; }
    }
}

/// Memo keyed by path, valid while the file's mtime/size don't change.
sealed class StampCache<V>
{
    readonly Dictionary<string, (FileStamp, V)> data = new();
    public V Get(string path, FileStamp st, Func<V> make)
    {
        lock (data) if (data.TryGetValue(path, out var hit) && hit.Item1 == st) return hit.Item2;
        var v = make();
        lock (data) { if (data.Count > 600) data.Clear(); data[path] = (st, v); }
        return v;
    }
}

static class Jsonl
{
    static JsonObject Obj(ReadOnlySpan<byte> line)
    {
        if (line.Length < 2) return null;
        try { return JsonNode.Parse(line) as JsonObject; } catch { return null; }
    }

    static List<JsonObject> Split(byte[] d, int n, bool dropFirst, bool dropLast)
    {
        var outL = new List<JsonObject>();
        var parts = new List<(int, int)>();
        int s = 0;
        for (int i = 0; i < n; i++) if (d[i] == 10) { parts.Add((s, i - s)); s = i + 1; }
        parts.Add((s, n - s));
        if (dropFirst && parts.Count > 0) parts.RemoveAt(0);
        if (dropLast && parts.Count > 0) parts.RemoveAt(parts.Count - 1);
        foreach (var (a, l) in parts) if (Obj(d.AsSpan(a, l)) is JsonObject o) outL.Add(o);
        return outL;
    }

    /// First lines of a file (last, possibly cut line dropped).
    public static List<JsonObject> Head(string path, int maxBytes)
    {
        try
        {
            using var f = File.OpenRead(path);
            var buf = new byte[maxBytes];
            int n = 0, r;
            while (n < maxBytes && (r = f.Read(buf, n, maxBytes - n)) > 0) n += r;
            return Split(buf, n, false, n == maxBytes);
        }
        catch { return new(); }
    }

    /// Last lines of a file and whether the start was reached (first partial line dropped).
    public static (List<JsonObject>, bool) Tail(string path, int maxBytes)
    {
        try
        {
            using var f = File.OpenRead(path);
            long size = f.Length, start = Math.Max(0, size - maxBytes);
            f.Seek(start, SeekOrigin.Begin);
            var buf = new byte[size - start];
            int n = 0, r;
            while (n < buf.Length && (r = f.Read(buf, n, buf.Length - n)) > 0) n += r;
            return (Split(buf, n, start > 0, false), start == 0);
        }
        catch { return (new(), true); }
    }
}

/// The process table from /proc.
static class Procs
{
    public sealed record Row(int Pid, int Ppid, bool Tty, string Comm);
    static (long at, List<Row> rows) cache = (0, new());

    public static List<Row> Rows()
    {
        lock (typeof(Procs))
        {
            if (Environment.TickCount64 - cache.at < 1000) return cache.rows;
            var outL = new List<Row>();
            foreach (var d in Directory.EnumerateDirectories("/proc"))
            {
                if (!int.TryParse(Path.GetFileName(d), out var pid)) continue;
                try
                {
                    var stat = File.ReadAllText(d + "/stat");
                    int l = stat.IndexOf('('), r = stat.LastIndexOf(')');
                    var comm = stat[(l + 1)..r];
                    var f = stat[(r + 2)..].Split(' ');
                    outL.Add(new Row(pid, int.Parse(f[1]), f[4] != "0", comm));
                }
                catch { }
            }
            cache = (Environment.TickCount64, outL);
            return outL;
        }
    }

    public static List<int> Descendants(int root)
    {
        var kids = new Dictionary<int, List<int>>();
        foreach (var r in Rows()) { if (!kids.TryGetValue(r.Ppid, out var l)) kids[r.Ppid] = l = new(); l.Add(r.Pid); }
        var outL = new List<int>(); var stack = new Stack<int>(); stack.Push(root); var seen = new HashSet<int>();
        while (stack.Count > 0)
            if (kids.TryGetValue(stack.Pop(), out var cs))
                foreach (var c in cs) if (seen.Add(c)) { outL.Add(c); stack.Push(c); }
        return outL;
    }

    public static string[] Args(int pid)
    {
        try { return File.ReadAllText($"/proc/{pid}/cmdline").Split('\0', StringSplitOptions.RemoveEmptyEntries); } catch { return Array.Empty<string>(); }
    }

    public static bool Alive(int pid) => pid > 0 && Directory.Exists($"/proc/{pid}");

    public static IEnumerable<string> OpenFiles(int pid)
    {
        string[] fds;
        try { fds = Directory.GetFiles($"/proc/{pid}/fd"); } catch { yield break; }
        foreach (var fd in fds)
        {
            string t = null;
            try { t = new FileInfo(fd).LinkTarget; } catch { }
            if (t != null && t.StartsWith('/')) yield return t;
        }
    }

    public static string Cwd(int pid) { try { return new DirectoryInfo($"/proc/{pid}/cwd").LinkTarget; } catch { return null; } }
}

static class Tool
{
    /// Run a program and wait (bounded). Exit status (-1 = couldn't start / timed out) and stdout.
    public static (int, string) Run(string exe, IEnumerable<string> args, string input = null, IDictionary<string, string> env = null, int timeoutMs = 10000, string cwd = null, bool stderrToo = false)
    {
        try
        {
            var psi = new ProcessStartInfo(exe) { RedirectStandardOutput = true, RedirectStandardError = true, RedirectStandardInput = input != null, UseShellExecute = false };
            foreach (var a in args) psi.ArgumentList.Add(a);
            if (cwd != null) psi.WorkingDirectory = cwd;
            if (env != null) { psi.Environment.Clear(); foreach (var (k, v) in env) psi.Environment[k] = v; }
            using var p = Process.Start(psi);
            if (input != null) { p.StandardInput.Write(input); p.StandardInput.Close(); }
            var o = p.StandardOutput.ReadToEndAsync();
            var e = p.StandardError.ReadToEndAsync();
            if (!p.WaitForExit(timeoutMs)) { try { p.Kill(true); } catch { } return (-1, ""); }
            p.WaitForExit();
            return (p.ExitCode, stderrToo && p.ExitCode != 0 && e.Result.Trim() != "" ? e.Result : o.Result);
        }
        catch { return (-1, ""); }
    }
}

/// What a native agent TUI (Claude Code / Codex) shows, read from one `tmux capture-pane -e -J`: a selection dialog,
/// the working spinner, the prompt box and its draft. Unknown layouts give "unknown" rather than a guess.
static class AgentScreen
{
    static Regex R(string p) => new(p, RegexOptions.CultureInvariant);
    /// Anchored at a position (Swift's .anchored with a start offset).
    static Regex RA(string p) => new(@"\G(?:" + p + ")", RegexOptions.CultureInvariant);

    public static readonly Regex Ansi = R(@"\x1b\[[0-9;:?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[@-Z\\-_]");
    static readonly Regex AnsiAt = RA(@"\x1b\[[0-9;:?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[@-Z\\-_]");
    static readonly Regex Separator = R(@"^\s*[─━╌┄-]{12,}\s*$");
    static readonly Regex Footer = R(@"(?i)(enter to (confirm|select|continue)|esc to (cancel|go back|exit)|press enter to confirm|↑/↓ to (navigate|select)|\(esc\)\s*$|to navigate · enter)");
    static readonly Regex Numbered = R(@"^(?<indent>\s*)(?<cur>[❯›>▶]\s*)?(?<num>\d{1,2})[.)]\s+(?<label>\S.*?)\s*$");
    static readonly Regex CursorRe = R(@"^(?<indent>\s*)(?<cur>[❯›>▶])\s+(?<label>\S.*?)\s*$");
    static readonly Regex ClaudeSpinner = R(@"^\s*\S\s+(?<verb>[A-Z][A-Za-z'\-]{2,30})…(?:\s*\((?<info>[^)]*)\))?");
    static readonly Regex CodexWorking = R(@"^\s*\S?\s*(?<verb>Working|Thinking|Running|Compacting[a-z ]*)\b.*?\((?<info>[^)]*)\)");
    static readonly Regex EscInterrupt = R(@"(?i)\besc to interrupt\b");
    static readonly Regex EscCancel = R(@"(?i)\b(esc to cancel|press esc to (stop|cancel)|ctrl\+c to (stop|cancel))\b");
    static readonly Regex ClaudePrompt = R("^❯[  ](?<text>.*)$|^❯$");
    static readonly Regex CodexPrompt = R("^›[  ](?<text>.*)$|^›$");
    static readonly Regex ClaudePlaceholder = R(@"^(Try "".*""|Press up to edit queued messages)$");
    static readonly Regex PromptLine = R("^\\s*[❯›][  ]\\S");
    static readonly Regex Dashed = R(@"^\s*[╌┄]{8,}\s*$");
    static readonly Regex CodexFooter = R(@"(?i)(context \d+% left|\? for shortcuts|tab to queue|for agents)");
    static readonly Regex ModeRe = R(@"(?:⏵⏵|⏸|⏵)\s+([a-z][a-z ]+?)\s+on\b");
    static readonly Regex SgrAt = RA(@"\x1b\[([0-9;:]*)m");

    public sealed record Option(int Index, string Label, int? Number);

    public sealed record Dialog(string Title, string Detail, List<Option> Options, int? Cursor, string Fingerprint)
    {
        public string ApprovalId => "ap_" + Fingerprint[..16];
        public string ChoiceId(Option o) => (o.Number ?? (o.Index + 1)).ToString();
    }

    public sealed class State
    {
        public bool Working, InputVisible;
        public string Activity, Draft, Mode;
        public Dialog Dialog;
        public string Status => Dialog != null ? "needs_input" : Working ? "working" : InputVisible ? "idle" : "unknown";
        public bool Ready => Dialog == null && !Working && InputVisible;
    }

    public static string StripAnsi(string s) => Ansi.Replace(s, "");
    static bool Blank(string s) => string.IsNullOrWhiteSpace(s);
    static string Squash(string s) => string.Join(" ", s.Split((char[])null, StringSplitOptions.RemoveEmptyEntries));
    static string G(Match m, string name) => m.Groups[name].Success ? m.Groups[name].Value : null;

    public static State Parse(string agent, string styled)
    {
        var styledLines = styled.Replace("\r", "").Split('\n');
        var lines = styledLines.Select(l => StripAnsi(l).TrimEnd()).ToList();
        while (lines.Count > 0 && Blank(lines[^1])) lines.RemoveAt(lines.Count - 1);
        var st = new State { Dialog = FindDialog(agent, lines) };
        if (agent != "claude" && agent != "codex")
        {
            var tail = lines.Skip(Math.Max(0, lines.Count - 15)).ToList();
            var ln = tail.LastOrDefault(l => EscInterrupt.IsMatch(l) || EscCancel.IsMatch(l));
            if (ln != null && st.Dialog == null) { st.Working = true; st.Activity = Prefix(ln.Trim(), 120); }
            st.InputVisible = st.Dialog == null && !st.Working;
            return st;
        }
        var (visible, draft, top) = agent == "claude" ? ClaudeInput(lines, styledLines) : CodexInput(lines, styledLines);
        if (st.Dialog != null) { visible = false; draft = null; }
        st.InputVisible = visible; st.Draft = draft;
        if (agent == "claude" && visible)
        {
            st.Mode = "default";
            foreach (var l in lines.Skip(Math.Max(0, lines.Count - 6))) { var m = ModeRe.Match(l); if (m.Success) { st.Mode = m.Groups[1].Value; break; } }
        }
        int end = top ?? lines.Count;
        int from = Math.Max(0, end - 14), to = Math.Max(0, Math.Min(end, lines.Count));
        for (int i = to - 1; i >= from; i--)
        {
            var ln = lines[i];
            if (agent == "claude")
            {
                var m = ClaudeSpinner.Match(ln);
                if (m.Success)
                {
                    st.Working = true;
                    var info = (G(m, "info") ?? "").Trim();
                    st.Activity = info == "" ? $"{G(m, "verb")}…" : $"{G(m, "verb")}… ({info})";
                    break;
                }
            }
            else if (CodexWorking.IsMatch(ln)) { st.Working = true; st.Activity = Prefix(ln.Trim(), 120); break; }
            if (EscInterrupt.IsMatch(ln)) { st.Working = true; st.Activity = Prefix(ln.Trim(), 120); break; }
        }
        return st;
    }

    static string Prefix(string s, int n) => s.Length <= n ? s : s[..n];

    static string Fingerprint(string agent, string title, string detail, IEnumerable<string> labels)
    {
        var norm = string.Join("\u001f", new[] { agent, Squash(title), Squash(detail) }.Concat(labels.Select(Squash)));
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(norm))).ToLowerInvariant();
    }

    static int LeadingSpaces(string s) => s.TakeWhile(c => c == ' ' || c == '\t').Count();

    static bool Aligned(string line, int col)
    {
        if (line.Length <= col) return false;
        if (line.Length - line.Trim().Length == col && LeadingSpaces(line) == col) return true;
        var m = CursorRe.Match(line);
        return m.Success && m.Groups["label"].Index == col;
    }

    public static Dialog FindDialog(string agent, List<string> lines)
    {
        int windowStart = Math.Max(0, lines.Count - 45);
        int footerIdx = -1;
        for (int x = lines.Count - 1; x >= windowStart; x--) if (Footer.IsMatch(lines[x])) { footerIdx = x; break; }
        // Some Claude prompts ("Make auto mode your default permission mode?") draw no "Enter to confirm" footer: then the
        // options must be the last thing on screen, one with the ❯ cursor, under a title ending in "?" (checked below).
        bool noFooter = footerIdx < 0;
        if (noFooter)
        {
            int last = lines.Count - 1;
            while (last >= windowStart && Blank(lines[last])) last--;
            if (last < windowStart || agent != "claude") return null;
            bool cursorNearEnd = false;
            for (int x = last; x >= Math.Max(windowStart, last - 6); x--) if (CursorRe.IsMatch(lines[x]) && !Numbered.IsMatch(lines[x])) { cursorNearEnd = true; break; }
            if (!cursorNearEnd) return null;
            footerIdx = last + 1;
        }
        int j = footerIdx - 1;
        while (j >= windowStart && Blank(lines[j])) j--;
        int blockEnd = j;
        var raw = new List<(int, string)>();
        bool isNumbered = false;
        var cont = new List<string>();
        int k = blockEnd;
        while (k >= windowStart && k >= blockEnd - 30)
        {
            var ln = lines[k];
            var m = Numbered.Match(ln);
            if (m.Success)
            {
                isNumbered = true;
                cont.Reverse();
                raw.Add((k, string.Join(" ", new[] { G(m, "label") }.Concat(cont))));
                cont = new(); k--; continue;
            }
            if (isNumbered)
            {
                if (!Blank(ln) && !Separator.IsMatch(ln) && !CursorRe.IsMatch(ln) && ln.StartsWith("    ")) { cont.Add(ln.Trim()); k--; continue; }
                break;
            }
            if (!Blank(ln) && ln.StartsWith("     ") && raw.Count == 0) { cont.Add(ln.Trim()); k--; continue; }
            break;
        }
        var options = new List<Option>();
        int? cursor = null;
        int startIdx = 0;
        if (isNumbered && raw.Count > 0)
        {
            raw.Reverse();
            startIdx = raw[0].Item1;
            for (int pos = 0; pos < raw.Count; pos++)
            {
                var (li, label) = raw[pos];
                var m = Numbered.Match(lines[li]);
                if (m.Success && !string.IsNullOrEmpty(G(m, "cur"))) cursor = pos;
                options.Add(new Option(pos, label, m.Success && int.TryParse(G(m, "num"), out var nn) ? nn : null));
            }
        }
        else
        {
            int? curLine = null;
            for (int i = blockEnd; i >= Math.Max(windowStart, blockEnd - 15); i--) if (i >= 0 && CursorRe.IsMatch(lines[i])) { curLine = i; break; }
            if (curLine is not int cl) return null;
            var cm0 = CursorRe.Match(lines[cl]);
            int col = cm0.Groups["label"].Index;
            int s = cl;
            while (s - 1 >= windowStart && !Blank(lines[s - 1]) && Aligned(lines[s - 1], col)) s--;
            startIdx = s;
            int e = cl;
            while (e + 1 <= blockEnd && !Blank(lines[e + 1]) && Aligned(lines[e + 1], col)) e++;
            for (int li = s, pos = 0; li <= e; li++, pos++)
            {
                var text = lines[li];
                var label = text.Trim();
                if (li == cl) { var cm = CursorRe.Match(text); if (cm.Success) { cursor = pos; label = G(cm, "label"); } }
                options.Add(new Option(pos, label, null));
            }
            if (options.Count < 2) return null;
        }
        if (options.Count == 0) return null;
        int t = startIdx - 1;
        while (t >= windowStart && Blank(lines[t])) t--;
        int titleIdx = t;
        bool cut = false;
        var between = new List<string>();
        int q = t, seen = 0;
        bool found = false;
        while (q >= windowStart && seen < 8 && !Separator.IsMatch(lines[q]))
        {
            var s = lines[q].Trim();
            if (s != "")
            {
                if (s.EndsWith('?')) { titleIdx = q; found = true; break; }
                if (s.Contains("? ")) { titleIdx = q; cut = true; found = true; break; }
                between.Add(s); seen++;
            }
            q--;
        }
        if (!found) { if (noFooter) return null; between = new(); }
        var title = (titleIdx < windowStart || titleIdx < 0 || Separator.IsMatch(lines[titleIdx])) ? "" : lines[titleIdx].Trim();
        var detailLines = new List<string>(between);
        if (cut && title != "")
        {
            int r = title.IndexOf("? ", StringComparison.Ordinal);
            if (r >= 0)
            {
                var rest = title[(r + 2)..].Trim();
                if (rest != "") detailLines.Add(rest);
                title = title[..(r + 1)];
            }
        }
        int d = titleIdx - 1;
        while (d >= windowStart && d >= 0 && detailLines.Count < 14)
        {
            if (PromptLine.IsMatch(lines[d])) break;
            if (!Separator.IsMatch(lines[d]) && !Dashed.IsMatch(lines[d])) detailLines.Add(lines[d].Trim());
            d--;
        }
        detailLines.Reverse();
        var detail = string.Join("\n", detailLines.Where(x => x != ""));
        var fp = Fingerprint(agent, title, detail, options.Select(o => o.Label));
        return new Dialog(title == "" ? "Choose an option" : title, detail, options, cursor, fp);
    }

    static (bool, string, int?) ClaudeInput(List<string> lines, string[] styled)
    {
        for (int i = lines.Count - 1; i > Math.Max(-1, lines.Count - 40); i--)
        {
            var m = ClaudePrompt.Match(lines[i]);
            if (!m.Success) continue;
            if (i == 0 || !Separator.IsMatch(lines[i - 1])) continue;
            var parts = new List<string> { G(m, "text") ?? "" };
            int j = i + 1;
            while (j < lines.Count && !Separator.IsMatch(lines[j])) { parts.Add(lines[j].StartsWith("  ") ? lines[j][2..] : lines[j]); j++; }
            var draft = string.Join("\n", parts).Trim();
            if (ClaudePlaceholder.IsMatch(draft)) draft = "";
            else if (draft != "" && i < styled.Length && StartsDim(styled[i], "❯")) draft = "";
            return (true, draft, i - 1);
        }
        return (false, null, null);
    }

    static (bool, string, int?) CodexInput(List<string> lines, string[] styled)
    {
        for (int i = lines.Count - 1; i > Math.Max(-1, lines.Count - 25); i--)
        {
            var m = CodexPrompt.Match(lines[i]);
            if (!m.Success) continue;
            var parts = new List<string> { G(m, "text") ?? "" };
            int j = i + 1;
            while (j < lines.Count && !Blank(lines[j]) && !CodexFooter.IsMatch(lines[j]) && lines[j].StartsWith("  ")) { parts.Add(lines[j][2..]); j++; }
            var draft = string.Join("\n", parts).Trim();
            if (i < styled.Length && draft != "" && CodexPlaceholder(styled[i])) draft = "";
            else if (draft == "Ask Codex to do anything" && !(i < styled.Length && styled[i].Contains('\u001b'))) draft = "";
            return (true, draft, i);
        }
        return (false, null, null);
    }

    /// True when the first visible character after `marker` is drawn dim (SGR 2).
    public static bool StartsDim(string line, string marker)
    {
        int r = line.IndexOf(marker, StringComparison.Ordinal);
        if (r < 0) return false;
        var rest = line[(r + marker.Length)..];
        bool dim = false;
        int k = 0;
        while (k < rest.Length)
        {
            var m = SgrAt.Match(rest, k);
            if (m.Success)
            {
                var ps = m.Groups[1].Value.Split(';').SelectMany(x => x.Split(':')).ToArray();
                for (int n = 0; n < ps.Length; n++)
                {
                    var v = ps[n];
                    if (v == "" || v == "0" || v == "22") dim = false;
                    else if (v == "2") dim = true;
                    else if (v is "38" or "48" or "58") n += (n + 1 < ps.Length && ps[n + 1] == "5") ? 2 : 4;
                }
                k = m.Index + m.Length; continue;
            }
            var a = AnsiAt.Match(rest, k);
            if (a.Success) { k = a.Index + a.Length; continue; }
            var c = rest[k];
            if (c == ' ' || c == ' ' || c == '\t') { k++; continue; }
            return dim;
        }
        return false;
    }

    static readonly Regex CodexPrefix = R("^(\\x1b\\[[0-9;]*m)*›(\\x1b\\[[0-9;]*m)*[  ]");
    static readonly Regex CodexDimOnly = R(@"^(\x1b\[[0-9;]*m)*\x1b\[2m[^\x1b]*(\x1b\[[0-9;]*m)*\s*$");
    /// Codex draws the empty-composer placeholder dim.
    static bool CodexPlaceholder(string line) => CodexDimOnly.IsMatch(CodexPrefix.Replace(line, ""));
}
