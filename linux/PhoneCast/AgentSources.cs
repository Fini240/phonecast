using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace PhoneCast;

/// Claude Code, read-only: ~/.claude/projects/<slug>/<sessionId>.jsonl transcripts and the live-process registry
/// ~/.claude/sessions/<pid>.json (status busy/idle). *.key files are never opened.
static class ClaudeSource
{
    const int MaxSessions = 60, HeadBytes = 64 * 1024, TailBytes = 256 * 1024, HistoryMax = 8 * 1024 * 1024;
    const double MaxAgeDays = 30;
    static readonly string[] NonTerminal = { "mcp", "sdk-ts", "sdk-py" };
    static readonly Dictionary<string, string> LiveStatus = new()
    {
        ["busy"] = "working", ["working"] = "working", ["running"] = "working", ["idle"] = "idle",
        ["waiting"] = "needs_input", ["waiting_for_input"] = "needs_input", ["needs_input"] = "needs_input", ["permission"] = "needs_input",
    };

    public static string Home => Environment.GetEnvironmentVariable("CLAUDE_CONFIG_DIR") is { Length: > 0 } d ? d
        : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".claude");
    static string Projects => Path.Combine(Home, "projects");

    public sealed record Live(int Pid, string Status, string Cwd, string Entrypoint, double Updated);

    public static Dictionary<string, Live> LiveRegistry()
    {
        var outD = new Dictionary<string, Live>();
        var dir = Path.Combine(Home, "sessions");
        if (!Directory.Exists(dir)) return outD;
        foreach (var f in Directory.GetFiles(dir, "*.json"))
        {
            if (!int.TryParse(Path.GetFileNameWithoutExtension(f), out _)) continue;
            var o = ReadSmallJson(f);
            var sid = o?.Str("sessionId");
            if (sid == null || o.Int("pid") is not int pid || !Procs.Alive(pid)) continue;
            var upd = Iso.Parse(o["statusUpdatedAt"] ?? o["updatedAt"]) ?? 0;
            if (outD.TryGetValue(sid, out var prev) && prev.Updated > upd) continue;
            outD[sid] = new Live(pid, o.Str("status"), o.Str("cwd"), o.Str("entrypoint"), upd);
        }
        return outD;
    }

    public static JsonObject ReadSmallJson(string path)
    {
        if (FileStamp.Of(path) is not { Size: < 64 * 1024 }) return null;
        try { return JsonNode.Parse(File.ReadAllBytes(path)) as JsonObject; } catch { return null; }
    }

    /// Registry entry of one Claude process (managed panes).
    public static JsonObject Session(int pid)
    {
        var o = ReadSmallJson(Path.Combine(Home, "sessions", $"{pid}.json"));
        return o?.Int("pid") == pid ? o : null;
    }

    static Dictionary<string, string> pathIndex = new();

    public static string Transcript(string native)
    {
        if (string.IsNullOrEmpty(native) || native.Contains('/') || native.StartsWith('.')) return null;
        lock (pathIndex) if (pathIndex.TryGetValue(native, out var hit) && File.Exists(hit)) return hit;
        if (!Directory.Exists(Projects)) return null;
        foreach (var p in Directory.GetDirectories(Projects))
        {
            var c = Path.Combine(p, native + ".jsonl");
            if (File.Exists(c)) { lock (pathIndex) pathIndex[native] = c; return c; }
        }
        return null;
    }

    public static string TextOf(JsonNode content)
    {
        if (content is JsonValue v && v.TryGetValue<string>(out var s)) return s;
        if (content is JsonArray a)
            return string.Join("\n", a.Objs().Where(b => b.Str("type") == "text").Select(b => b.Str("text")).Where(t => !string.IsNullOrEmpty(t)));
        return "";
    }

    static readonly string[] noisePrefixes = { "<local-command-", "<command-", "<system-reminder>", "Caveat: ", "<bash-", "<task-notification" };
    static bool Noise(string t) { var s = t.TrimStart(); return noisePrefixes.Any(s.StartsWith); }

    sealed class Meta
    {
        public string Cwd, FirstPrompt, Model, CustomTitle, AiTitle, AgentName, Entrypoint, LastMessage;
        public double? LastTs;
        public bool SidechainOnly = true;
    }
    static readonly StampCache<Meta> metaCache = new();

    static Meta GetMeta(string path)
    {
        if (FileStamp.Of(path) is not FileStamp st) return null;
        return metaCache.Get(path, st, () =>
        {
            var m = new Meta();
            foreach (var e in Jsonl.Head(path, HeadBytes))
            {
                m.Cwd ??= e.Str("cwd");
                m.Entrypoint ??= e.Str("entrypoint");
                var t = e.Str("type");
                bool side = e.Bool("isSidechain");
                if ((t == "user" || t == "assistant") && !side) m.SidechainOnly = false;
                if (m.FirstPrompt == null && t == "user" && !e.Bool("isMeta") && !side)
                {
                    var txt = TextOf(e.Obj("message")?["content"]);
                    if (txt != "" && !Noise(txt)) m.FirstPrompt = AgentText.OneLine(txt, 80);
                }
            }
            foreach (var e in Jsonl.Tail(path, TailBytes).Item1)
            {
                var t = e.Str("type");
                if (e.Str("cwd") is string c) m.Cwd = c;
                switch (t)
                {
                    case "custom-title": m.CustomTitle = e.Str("customTitle") ?? m.CustomTitle; break;
                    case "ai-title": m.AiTitle = e.Str("aiTitle") ?? m.AiTitle; break;
                    case "agent-name": m.AgentName = e.Str("agentName") ?? m.AgentName; break;
                }
                if (!(t == "user" || t == "assistant") || e.Bool("isSidechain")) continue;
                m.SidechainOnly = false;
                if (Iso.Parse(e["timestamp"]) is double ts) m.LastTs = Math.Max(m.LastTs ?? 0, ts);
                var msg = e.Obj("message") ?? new JsonObject();
                if (t == "assistant" && msg.Str("model") is string mo && mo != "<synthetic>") m.Model = mo;
                var txt = TextOf(msg["content"]);
                if (txt != "" && !(t == "user" && (Noise(txt) || e.Bool("isMeta"))))
                    m.LastMessage = AgentText.OneLine(AgentText.Clean(txt), AgentText.LastMessage);
            }
            return m;
        });
    }

    static string Title(Meta m, string cwd)
    {
        foreach (var v in new[] { m.CustomTitle, m.AiTitle, m.FirstPrompt }) if (!string.IsNullOrEmpty(v)) return AgentText.OneLine(v, 80);
        if (m.AgentName != null && m.AgentName != "Chat session") return AgentText.Clip(m.AgentName, 80);
        var b = cwd == null ? "" : Path.GetFileName(cwd.TrimEnd('/'));
        return b == "" ? "Claude Code chat" : b;
    }

    public static List<AgentSession> Discover(Dictionary<string, Live> live)
    {
        var cutoff = DateTimeOffset.UtcNow.ToUnixTimeSeconds() - MaxAgeDays * 86400;
        var files = new List<(double, string)>();
        var index = new Dictionary<string, string>();
        if (Directory.Exists(Projects))
            foreach (var proj in Directory.GetDirectories(Projects))
                foreach (var f in Directory.GetFiles(proj, "*.jsonl"))
                {
                    if (FileStamp.Of(f) is not FileStamp st) continue;
                    var n = Path.GetFileNameWithoutExtension(f);
                    index[n] = f;
                    if (st.Mtime >= cutoff || live.ContainsKey(n)) files.Add((st.Mtime, f));
                }
        lock (pathIndex) pathIndex = index;
        files.Sort((a, b) =>
        {
            bool la = live.ContainsKey(Path.GetFileNameWithoutExtension(a.Item2)), lb = live.ContainsKey(Path.GetFileNameWithoutExtension(b.Item2));
            return la != lb ? (la ? -1 : 1) : b.Item1.CompareTo(a.Item1);
        });
        var outL = new List<AgentSession>();
        int history = 0;
        foreach (var (mtime, f) in files)
        {
            var native = Path.GetFileNameWithoutExtension(f);
            live.TryGetValue(native, out var le);
            if (le == null && history >= MaxSessions) continue;
            var m = GetMeta(f);
            if (m == null || m.SidechainOnly) continue;
            var ep = m.Entrypoint ?? "";
            if (NonTerminal.Any(ep.StartsWith) && le?.Entrypoint != "cli") continue;
            if (le == null) history++;
            var cwd = m.Cwd ?? le?.Cwd;
            string status = "offline", stage = "Not running · history only";
            if (le != null)
            {
                var raw = le.Status ?? "";
                status = LiveStatus.GetValueOrDefault(raw, "unknown");
                stage = status == "unknown" ? (raw == "" ? "Running" : $"Running · {raw}") : null;
            }
            outL.Add(new AgentSession
            {
                Id = "claude:" + native, Agent = "claude", NativeId = native, Title = Title(m, cwd), Cwd = cwd, Model = m.Model, Status = status, Stage = stage,
                UpdatedAt = m.LastTs ?? mtime, LastMessage = m.LastMessage, Live = le != null, CanResume = le == null, Transcript = f,
            });
        }
        var listed = outL.Select(s => s.NativeId).ToHashSet();
        foreach (var (sid, e) in live)
        {
            if (listed.Contains(sid) || NonTerminal.Any((e.Entrypoint ?? "").StartsWith)) continue;
            outL.Add(new AgentSession
            {
                Id = "claude:" + sid, Agent = "claude", NativeId = sid, Title = "New Claude Code chat", Cwd = e.Cwd,
                Status = LiveStatus.GetValueOrDefault(e.Status ?? "", "unknown"), UpdatedAt = e.Updated > 0 ? e.Updated : DateTimeOffset.UtcNow.ToUnixTimeSeconds(), Live = true,
            });
        }
        return outL;
    }

    public static (string title, string model, string cwd, string last, string path)? Lookup(string native)
    {
        var p = Transcript(native);
        if (p == null || GetMeta(p) is not Meta m) return null;
        return (Title(m, m.Cwd), m.Model, m.Cwd, m.LastMessage, p);
    }

    static string ToolSummary(string name, JsonNode input)
    {
        if (input is JsonObject d)
            foreach (var k in new[] { "command", "file_path", "path", "pattern", "url", "query", "description", "prompt" })
                if (d.Str(k) is { Length: > 0 } v) return $"{name}: {AgentText.OneLine(v, 300)}";
        return name;
    }

    public static List<AgentMessage> Messages(string path, string native, int limit, bool sidechain = false)
    {
        string u = path != null && path.EndsWith(".jsonl") && path.StartsWith(Projects) ? path : native != null ? Transcript(native) : null;
        if (u == null) return new();
        limit = Math.Clamp(limit, 1, 500);
        int budget = TailBytes * 4;
        while (true)
        {
            var (lines, atStart) = Jsonl.Tail(u, budget);
            var msgs = Parse(lines, sidechain);
            if (msgs.Count >= limit || atStart || budget >= HistoryMax) return msgs.Skip(Math.Max(0, msgs.Count - limit)).ToList();
            budget *= 4;
        }
    }

    public static List<AgentMessage> Parse(List<JsonObject> entries, bool sidechain = false)
    {
        var outL = new List<AgentMessage>();
        var toolNames = new Dictionary<string, string>();
        string Role(string t) => t.StartsWith("[Request interrupted by user") ? "system" : "user";
        foreach (var e in entries)
        {
            var t = e.Str("type");
            if (t != "user" && t != "assistant") continue;
            if (e.Bool("isSidechain") && !sidechain) continue;
            var msg = e.Obj("message") ?? new JsonObject();
            var ts = Iso.Parse(e["timestamp"]) ?? 0;
            var bas = e.Str("uuid") ?? outL.Count.ToString();
            var content = msg["content"];
            if (t == "user")
            {
                if (e.Bool("isMeta")) continue;
                if (content is JsonValue cv && cv.TryGetValue<string>(out var s))
                {
                    if (Noise(s)) continue;
                    var txt = AgentText.Clean(s);
                    if (txt != "") outL.Add(new AgentMessage(bas, Role(txt), txt, ts));
                    continue;
                }
                int i = -1;
                foreach (var b in (content as JsonArray).Objs())
                {
                    i++;
                    switch (b.Str("type"))
                    {
                        case "text":
                            var raw = b.Str("text") ?? "";
                            if (Noise(raw)) continue;
                            var txt = AgentText.Clean(raw);
                            if (txt != "") outL.Add(new AgentMessage($"{bas}:{i}", Role(txt), txt, ts));
                            break;
                        case "tool_result":
                            var res = b["content"];
                            var rt = res is JsonValue rv && rv.TryGetValue<string>(out var rs) ? rs : TextOf(res);
                            toolNames.TryGetValue(b.Str("tool_use_id") ?? "", out var name);
                            var prefix = b.Bool("is_error") ? "Error: " : "";
                            outL.Add(new AgentMessage($"{bas}:{i}", "tool", prefix + AgentText.Clean(rt, AgentText.MaxTool), ts, name));
                            break;
                        case "image":
                            outL.Add(new AgentMessage($"{bas}:{i}", "user", "[Image]", ts));
                            break;
                    }
                }
            }
            else
            {
                int i = -1;
                foreach (var b in (content as JsonArray).Objs())
                {
                    i++;
                    switch (b.Str("type"))
                    {
                        case "text":
                            var txt = AgentText.Clean(b["text"]);
                            if (txt != "") outL.Add(new AgentMessage($"{bas}:{i}", "assistant", txt, ts));
                            break;
                        case "tool_use":
                            var name = b.Str("name") ?? "tool";
                            toolNames[b.Str("id") ?? ""] = name;
                            outL.Add(new AgentMessage($"{bas}:{i}", "tool", AgentText.Clean(ToolSummary(name, b["input"]), AgentText.MaxTool), ts, name));
                            break;
                    }
                }
            }
        }
        return outL;
    }

    // ---- subagents: projects/<slug>/<parent>/subagents/agent-<id>.jsonl (+ .meta.json)

    sealed class Child { public string Task, Cwd, Model, Last, Pending; public double? LastTs; public bool Final; public double Mtime; }
    static readonly StampCache<Child> childCache = new();
    static readonly StampCache<Dictionary<string, (string, double?, string)>> notifyCache = new();
    static readonly Regex NotifyRe = new(@"<task-id>([A-Za-z0-9_-]+)</task-id>.*?<status>([a-z_]+)</status>(?:.*?<summary>(.*?)</summary>)?", RegexOptions.Singleline);

    static Dictionary<string, (string, double?, string)> Notifications(string parent)
    {
        if (FileStamp.Of(parent) is not FileStamp st) return new();
        return notifyCache.Get(parent, st, () =>
        {
            var found = new Dictionary<string, (string, double?, string)>();
            foreach (var rec in Jsonl.Tail(parent, 4 * 1024 * 1024).Item1)
            {
                var s = rec.ToJsonString();
                if (!s.Contains("<task-notification>")) continue;
                s = s.Replace("\\n", "\n").Replace("\\/", "/");
                var ts = Iso.Parse(rec["timestamp"]);
                foreach (Match m in NotifyRe.Matches(s))
                {
                    var aid = m.Groups[1].Value; var status = m.Groups[2].Value;
                    if (found.TryGetValue(aid, out var prev) && (prev.Item2 ?? 0) > (ts ?? 0)) continue;
                    var sum = m.Groups[3].Success ? AgentText.OneLine(m.Groups[3].Value.Replace("\\\"", "\""), 200) : null;
                    found[aid] = (status, ts, string.IsNullOrEmpty(sum) ? null : sum);
                }
            }
            return found;
        });
    }

    static Child ScanChild(string u, FileStamp st) => childCache.Get(u, st, () =>
    {
        var c = new Child { Mtime = st.Mtime };
        foreach (var e in Jsonl.Head(u, HeadBytes))
        {
            c.Cwd ??= e.Str("cwd");
            if (c.Task == null && e.Str("type") == "user")
            {
                var t = TextOf(e.Obj("message")?["content"]);
                if (t != "") c.Task = AgentText.Clip(AgentText.Clean(t), 600);
            }
            if (c.Task != null && c.Cwd != null) break;
        }
        var pending = new List<(string, string)>();
        foreach (var e in Jsonl.Tail(u, TailBytes).Item1)
        {
            var t = e.Str("type");
            if (t != "user" && t != "assistant") continue;
            if (Iso.Parse(e["timestamp"]) is double ts) c.LastTs = Math.Max(c.LastTs ?? 0, ts);
            if (e.Str("cwd") is string w) c.Cwd = w;
            var msg = e.Obj("message") ?? new JsonObject();
            var blocks = (msg["content"] as JsonArray).Objs().ToList();
            if (t == "assistant")
            {
                if (msg.Str("model") is string mo && mo != "<synthetic>") c.Model = mo;
                c.Final = msg.Str("stop_reason") == "end_turn";
                foreach (var b in blocks)
                {
                    if (b.Str("type") == "text" && b.Str("text") is string tx && tx.Trim() != "") c.Last = AgentText.OneLine(AgentText.Clean(tx), AgentText.LastMessage);
                    else if (b.Str("type") == "tool_use")
                        pending.Add((b.Str("id") ?? "", AgentText.OneLine(AgentText.Clean(ToolSummary(b.Str("name") ?? "tool", b["input"])), AgentText.LastMessage)));
                }
            }
            else
            {
                c.Final = false;
                foreach (var b in blocks.Where(b => b.Str("type") == "tool_result")) { var id = b.Str("tool_use_id") ?? ""; pending.RemoveAll(p => p.Item1 == id); }
            }
        }
        c.Pending = pending.Count > 0 ? pending[^1].Item2 : null;
        return c;
    });

    public static List<AgentSession> Children(List<AgentSession> parents, double now)
    {
        var outL = new List<AgentSession>();
        foreach (var p in parents.Where(p => p.Agent == "claude"))
        {
            if (p.Transcript is not string tp || !tp.EndsWith(".jsonl")) continue;
            var sub = Path.Combine(tp[..^6], "subagents");
            if (!Directory.Exists(sub)) continue;
            var files = Directory.GetFiles(sub, "agent-*.jsonl").Select(f => (f, st: FileStamp.Of(f))).Where(x => x.st != null)
                .OrderByDescending(x => x.st.Value.Mtime).Take(40).ToList();
            if (files.Count == 0) continue;
            var notifs = Notifications(tp);
            foreach (var (f, st0) in files)
            {
                var st = st0.Value;
                var aid = Path.GetFileNameWithoutExtension(f)["agent-".Length..];
                var info = ScanChild(f, st);
                var meta = ReadSmallJson(f[..^6] + ".meta.json") ?? new JsonObject();
                var last = info.LastTs ?? info.Mtime;
                string status, stage = null;
                if (notifs.TryGetValue(aid, out var n) && (n.Item2 ?? 0) >= last - 2)
                {
                    switch (n.Item1)
                    {
                        case "completed": status = "completed"; break;
                        case "failed": status = "error"; stage = n.Item3; break;
                        case "killed": case "stopped": status = "idle"; stage = "Stopped"; break;
                        default: status = "unknown"; stage = $"Reported {n.Item1}"; break;
                    }
                }
                else if (now - info.Mtime <= 90 && !info.Final) { status = "working"; stage = info.Pending; }
                else if (info.Final && info.Pending == null) status = "completed";
                else if (!p.Live) { status = "offline"; stage = "Stopped without a final report"; }
                else { status = "unknown"; stage = "No recent activity"; }
                var desc = meta.Str("description");
                outL.Add(new AgentSession
                {
                    Id = "claude-sub:" + aid, Agent = "claude", NativeId = aid, Title = AgentText.OneLine(desc ?? info.Task ?? "Subagent", 80), Cwd = info.Cwd ?? p.Cwd,
                    Model = info.Model, Status = status, Stage = stage, UpdatedAt = last, LastMessage = info.Last ?? info.Pending, Live = status == "working",
                    ParentId = p.Id, IsSubagent = true, AgentName = desc == null ? null : AgentText.Clip(desc, 80), AgentRole = meta.Str("agentType"), Task = info.Task, Transcript = f,
                });
            }
        }
        return outL;
    }
}

/// Codex CLI, read-only: rollout files ~/.codex/sessions/YYYY/MM/DD/rollout-…-<thread>.jsonl and the open files of
/// terminal Codex processes. (The Mac also reads Codex's sqlite state and app-server daemon; the rollouts carry what
/// the phone shows.) auth.json is never opened.
static class CodexSource
{
    const int MaxSessions = 60, TailBytes = 512 * 1024, HistoryMax = 16 * 1024 * 1024;
    const double MaxAgeDays = 30;
    static readonly Regex RolloutRe = new(@"rollout-[^/]*?([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\.jsonl$");
    static readonly string[] Injected = { "# AGENTS.md instructions", "<environment_context>", "<user_instructions>", "<permissions",
        "<turn_aborted>", "<user_shell_command>", "<collaboration_mode", "<skill>", "<subagent_notification" };

    public static string Home => Environment.GetEnvironmentVariable("CODEX_HOME") is { Length: > 0 } d ? d
        : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".codex");

    static bool IsInjected(string s) { var t = s.TrimStart(); return Injected.Any(t.StartsWith); }

    public static string ThreadFromFiles(int pid)
    {
        foreach (var f in Procs.OpenFiles(pid)) { var m = RolloutRe.Match(f); if (m.Success) return m.Groups[1].Value; }
        return null;
    }

    public static string Thread(IEnumerable<int> pids)
    {
        foreach (var p in pids) if (ThreadFromFiles(p) is string t) return t;
        return null;
    }

    static bool IsTui(string[] args)
    {
        var cmd = string.Join(" ", args);
        if (new[] { "app-server", "exec-server", "code-mode-host", "mcp-server" }.Any(cmd.Contains)) return false;
        if (args.Length == 0) return false;
        var exe = Path.GetFileName(args[0]);
        var rest = args.Skip(1).ToList();
        if (exe is "node" or "bun")
        {
            if (rest.Count == 0 || !(rest[0].EndsWith("/codex") || rest[0].EndsWith("/codex.js"))) return false;
            rest.RemoveAt(0);
        }
        else if (exe != "codex") return false;
        var sub = rest.FirstOrDefault() ?? "";
        return sub == "" || sub == "resume" || sub == "fork" || sub.StartsWith('-') || !sub.All(char.IsLetter);
    }

    /// threadId -> pid of terminal Codex processes.
    static Dictionary<string, int> LiveProcesses()
    {
        var rows = Procs.Rows();
        var tui = rows.Where(r => r.Tty && r.Comm is "codex" or "node" or "bun" && IsTui(Procs.Args(r.Pid))).ToList();
        var tuiPids = tui.Select(r => r.Pid).ToHashSet();
        var by = new Dictionary<string, int>();
        foreach (var r in tui.Where(r => !tuiPids.Contains(r.Ppid)))
            if (Thread(new[] { r.Pid }.Concat(rows.Where(x => x.Ppid == r.Pid).Select(x => x.Pid))) is string t) by[t] = r.Pid;
        return by;
    }

    public sealed class Activity { public bool? TurnOpen; public double? LastTs; public string Last, Model, State, Error, Doing, Cwd, FirstUser; public double Mtime; }
    static readonly StampCache<Activity> actCache = new();

    public static Activity GetActivity(string path)
    {
        if (FileStamp.Of(path) is not FileStamp st) return new Activity();
        return actCache.Get(path, st, () =>
        {
            var a = new Activity { Mtime = st.Mtime };
            foreach (var e in Jsonl.Head(path, 64 * 1024))
            {
                var pl = e.Obj("payload") ?? new JsonObject();
                if (e.Str("type") == "session_meta") a.Cwd ??= pl.Str("cwd");
                if (a.FirstUser == null && e.Str("type") == "event_msg" && pl.Str("type") == "user_message" && pl.Str("message") is string um && !IsInjected(um)) a.FirstUser = um;
                if (a.FirstUser == null && e.Str("type") == "response_item" && pl.Str("type") == "message" && pl.Str("role") == "user")
                { var t = ContentText(pl["content"]); if (t != "" && !IsInjected(t)) a.FirstUser = t; }
            }
            string last = null;
            foreach (var e in Jsonl.Tail(path, 128 * 1024).Item1)
            {
                var pl = e.Obj("payload") ?? new JsonObject();
                if (Iso.Parse(e["timestamp"]) is double ts) a.LastTs = ts;
                if (e.Str("type") == "turn_context" && pl.Str("model") is string m) a.Model = m;
                if (e.Str("type") == "turn_context" && pl.Str("cwd") is string c) a.Cwd = c;
                if (e.Str("type") != "event_msg") continue;
                switch (pl.Str("type"))
                {
                    case "task_started": a.TurnOpen = true; a.State = "open"; a.Error = null; break;
                    case "task_complete": a.TurnOpen = false; a.State = "complete"; last = pl.Str("last_agent_message") ?? last; break;
                    case "turn_aborted": a.TurnOpen = false; a.State = "aborted"; break;
                    case "error": a.State = "error"; a.Error = pl.Str("message"); break;
                    case "agent_message": last = pl.Str("message") ?? last; break;
                }
            }
            a.Last = last == null ? null : AgentText.OneLine(AgentText.Clean(last), AgentText.LastMessage);
            a.Error = a.Error == null ? null : AgentText.OneLine(AgentText.Clean(a.Error), 200);
            return a;
        });
    }

    static readonly Dictionary<string, string> rolloutIndex = new();

    static IEnumerable<string> Rollouts()
    {
        var dir = Path.Combine(Home, "sessions");
        if (!Directory.Exists(dir)) return Enumerable.Empty<string>();
        try { return Directory.EnumerateFiles(dir, "rollout-*.jsonl", SearchOption.AllDirectories); } catch { return Enumerable.Empty<string>(); }
    }

    public static string RolloutOf(string tid)
    {
        lock (rolloutIndex) if (rolloutIndex.TryGetValue(tid, out var p) && File.Exists(p)) return p;
        foreach (var f in Rollouts())
        {
            var m = RolloutRe.Match(f);
            if (m.Success && m.Groups[1].Value == tid) { lock (rolloutIndex) rolloutIndex[tid] = f; return f; }
        }
        return null;
    }

    static string Title(Activity a)
    {
        if (!string.IsNullOrWhiteSpace(a.FirstUser)) return AgentText.OneLine(a.FirstUser, 80);
        var b = a.Cwd == null ? "" : Path.GetFileName(a.Cwd.TrimEnd('/'));
        return b == "" ? "Codex chat" : b;
    }

    public static List<AgentSession> Discover()
    {
        var cutoff = DateTimeOffset.UtcNow.ToUnixTimeSeconds() - MaxAgeDays * 86400;
        var live = LiveProcesses();
        var files = new List<(double, string, string)>();
        foreach (var f in Rollouts())
        {
            var m = RolloutRe.Match(f);
            if (!m.Success || FileStamp.Of(f) is not FileStamp st) continue;
            var tid = m.Groups[1].Value;
            lock (rolloutIndex) rolloutIndex[tid] = f;
            if (st.Mtime >= cutoff || live.ContainsKey(tid)) files.Add((st.Mtime, f, tid));
        }
        files.Sort((a, b) => b.Item1.CompareTo(a.Item1));
        var outL = new List<AgentSession>();
        foreach (var (mtime, f, tid) in files)
        {
            bool isLive = live.ContainsKey(tid);
            if (!isLive && outL.Count(s => !s.Live) >= MaxSessions) continue;
            var a = GetActivity(f);
            string status, stage = null;
            if (isLive) { status = a.TurnOpen == true ? "working" : a.TurnOpen == false ? "idle" : "unknown"; if (a.TurnOpen == null) stage = "Running in a terminal"; }
            else { status = "offline"; stage = "Not running · history only"; }
            outL.Add(new AgentSession
            {
                Id = "codex:" + tid, Agent = "codex", NativeId = tid, Title = Title(a), Cwd = a.Cwd, Model = a.Model, Status = status, Stage = stage,
                UpdatedAt = a.LastTs ?? mtime, LastMessage = a.Last, Live = isLive, CanResume = !isLive, Transcript = f,
            });
        }
        return outL;
    }

    public static (string title, string model, string cwd, string last, string path)? Lookup(string native)
    {
        var p = RolloutOf(native);
        if (p == null) return null;
        var a = GetActivity(p);
        return (Title(a), a.Model, a.Cwd, a.Last, p);
    }

    public static List<AgentMessage> Messages(string path, string native, int limit)
    {
        var p = path != null && path.EndsWith(".jsonl") && path.StartsWith(Home) && File.Exists(path) ? path : native != null ? RolloutOf(native) : null;
        if (p == null) return new();
        limit = Math.Clamp(limit, 1, 500);
        int budget = TailBytes;
        while (true)
        {
            var (lines, atStart) = Jsonl.Tail(p, budget);
            var msgs = Parse(lines);
            if (msgs.Count >= limit || atStart || budget >= HistoryMax) return msgs.Skip(Math.Max(0, msgs.Count - limit)).ToList();
            budget *= 4;
        }
    }

    static string ContentText(JsonNode c)
    {
        if (c is JsonValue v && v.TryGetValue<string>(out var s)) return s;
        if (c is not JsonArray a) return "";
        return string.Join("\n", a.Objs().Where(b => (b.Str("type") ?? "").ToLowerInvariant() is "text" or "input_text" or "output_text")
            .Select(b => b.Str("text")).Where(t => !string.IsNullOrEmpty(t)));
    }

    public static List<AgentMessage> Parse(List<JsonObject> entries)
    {
        bool hasItems = entries.Any(e => e.Str("type") == "event_msg" && e.Obj("payload")?.Str("type") is "item_completed" or "user_message" or "agent_message");
        var outL = new List<AgentMessage>();
        var recent = new List<string>();
        void Emit(string id, string role, string text, double ts, string tool = null)
        {
            if (string.IsNullOrEmpty(text)) return;
            var key = role + "\u001f" + text;
            if (recent.Contains(key)) return;
            recent.Add(key); if (recent.Count > 12) recent.RemoveAt(0);
            outL.Add(new AgentMessage(id, role, text, ts, tool));
        }
        // forked children start with the parent's copied context: skip up to the child's own first task_started
        int ownStart = 0;
        var metas = Enumerable.Range(0, entries.Count).Where(i => entries[i].Str("type") == "session_meta").ToList();
        if (metas.Count > 0 && metas[0] == 0)
        {
            var own = entries[0].Obj("payload")?.Str("id");
            var foreign = metas.Where(i => entries[i].Obj("payload")?.Str("id") is string x && x != own).ToList();
            if (foreign.Count > 0)
            {
                int f = foreign[^1];
                ownStart = Enumerable.Range(f, entries.Count - f).FirstOrDefault(i => entries[i].Str("type") == "event_msg" && entries[i].Obj("payload")?.Str("type") == "task_started");
            }
        }
        for (int n = ownStart; n < entries.Count; n++)
        {
            var e = entries[n];
            var pl = e.Obj("payload") ?? new JsonObject();
            var ts = Iso.Parse(e["timestamp"]) ?? 0;
            string typ = e.Str("type"), pt = pl.Str("type");
            if (typ == "event_msg")
            {
                switch (pt)
                {
                    case "item_completed":
                        if (pl.Obj("item") is not JsonObject it) break;
                        var iid = it.Str("id") ?? n.ToString();
                        switch (it.Str("type"))
                        {
                            case "UserMessage": { var t = ContentText(it["content"]); if (!IsInjected(t)) Emit(iid, "user", AgentText.Clean(t), ts); break; }
                            case "AgentMessage": Emit(iid, "assistant", AgentText.Clean(ContentText(it["content"])), ts); break;
                            case "CommandExecution":
                                {
                                    var c = it["command"];
                                    var cmd = c is JsonArray ca ? string.Join(" ", ca.Select(x => x?.ToString())) : c?.ToString() ?? "";
                                    var code = it.Int("exit_code");
                                    Emit(iid, "tool", AgentText.Clean($"$ {cmd}" + (code is int cc && cc != 0 ? $" (exit {cc})" : ""), AgentText.MaxTool), ts, "shell");
                                    break;
                                }
                            case "FileChange":
                                {
                                    var names = (it.Obj("changes")?.Select(kv => Path.GetFileName(kv.Key)) ?? Enumerable.Empty<string>()).OrderBy(x => x).ToList();
                                    Emit(iid, "tool", AgentText.Clean("Edited " + string.Join(", ", names.Take(8)) + (names.Count > 8 ? " …" : ""), AgentText.MaxTool), ts, "apply_patch");
                                    break;
                                }
                            case "McpToolCall": { var name = $"{it.Str("server")}.{it.Str("tool")}"; Emit(iid, "tool", name, ts, name); break; }
                            case "SubAgentActivity": Emit(iid, "tool", $"Subagent {it.Str("agent_path") ?? it.Str("agent_thread_id") ?? "subagent"}", ts, "subagent"); break;
                            case "ContextCompaction": Emit(iid, "system", "Context compacted", ts); break;
                        }
                        break;
                    case "user_message": if (pl.Str("message") is string um && !IsInjected(um)) Emit($"um{n}", "user", AgentText.Clean(um), ts); break;
                    case "agent_message": if (pl.Str("message") is string am) Emit($"am{n}", "assistant", AgentText.Clean(am), ts); break;
                    case "turn_aborted": Emit($"ab{n}", "system", "Turn interrupted", ts); break;
                    case "error": Emit($"er{n}", "system", "Error: " + AgentText.Clean(pl["message"]?.ToString() ?? "unknown error", AgentText.MaxTool), ts); break;
                    case "task_complete": if (pl.Str("last_agent_message") is string lm) Emit($"tc{n}", "assistant", AgentText.Clean(lm), ts); break;
                }
            }
            else if (typ == "response_item" && pt == "message" && pl.Str("role") == "user" && hasItems)
            {
                var t = ContentText(pl["content"]);
                if (!IsInjected(t)) Emit(pl.Str("id") ?? $"ri{n}", "user", AgentText.Clean(t), ts);
            }
            else if (typ == "response_item" && !hasItems)
            {
                if (pt == "message" && pl.Str("role") is "user" or "assistant")
                {
                    var role = pl.Str("role");
                    var t = ContentText(pl["content"]);
                    if (role == "user" && IsInjected(t)) continue;
                    Emit(pl.Str("id") ?? $"ri{n}", role, AgentText.Clean(t), ts);
                }
                else if (pt is "function_call" or "custom_tool_call")
                {
                    var name = pl.Str("name") ?? "tool";
                    var arg = pt == "function_call" ? pl["arguments"] : pl["input"];
                    Emit(pl.Str("call_id") ?? n.ToString(), "tool", AgentText.Clean($"{name}: {arg?.ToString() ?? ""}", AgentText.MaxTool), ts, name);
                }
            }
        }
        return outL;
    }
}
