using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace PhoneCast;

/// The agents brain on Linux (AgentHub.swift on the Mac): merges managed tmux panes with discovered Claude Code / Codex
/// chats, tracks status changes (completed / error / needs you), keeps the PC awake while agents work, answers the
/// phone (AGENT_REQ 80) and pushes updates to it (AGENT_EVENT 82). Polls every second while something works or the
/// phone watches a chat, every 4 s otherwise.
sealed class AgentHub
{
    public static readonly AgentHub Shared = new();
    public const byte Req = 80, Resp = 81, Event = 82;

    public bool Enabled
    {
        // off by default: the phone's Agents tab shows one computer, and that's usually the Mac
        get => Settings.Bool("agentsEnabled", false);
        set
        {
            Settings.Set("agentsEnabled", value);
            if (value)
            {
                // become the phone's agent host right away (the phone takes the computer that said hello last)
                if (Emit is { } e) { e(new JsonObject { ["e"] = "hello", ["installed"] = AgentShell.Installed(), ["enabled"] = true, ["tap"] = false }); PhoneConnected = true; }
                Kick();
            }
            else { PhoneConnected = false; SetAwake(false); }
        }
    }

    /// Where events for the phone go (set while the link is up).
    public Action<JsonObject> Emit;
    bool phoneConnected;
    public bool PhoneConnected
    {
        get => phoneConnected;
        set { phoneConnected = value; Work(() => { if (value) { lastSentDigest = ""; Poll(); } else watched = null; }); }
    }

    /// The desktop page listens: the list changed.
    public event Action Changed;

    public readonly AgentTmux Tmux = new();
    readonly object workGate = new();
    readonly Dictionary<string, object> locks = new();
    Thread timer;

    // state, only touched under workGate
    readonly Dictionary<string, (double activity, double at, AgentScreen.State state)> screens = new();
    readonly Dictionary<string, Track> tracks = new();
    bool baselineDone;
    string lastSentDigest = "";
    string watched;
    readonly List<string> sentIds = new();
    FileStamp? watchStamp;
    readonly Dictionary<string, double> lastAlert = new();
    Dictionary<string, JsonObject> lastAsks = new();
    readonly Dictionary<string, (string sig, double at)> lastChange = new();
    readonly HashSet<string> stuckAlerted = new();
    readonly Dictionary<string, DateTime> limitPlanned = new();
    public DateTime WebSeen = DateTime.MinValue;

    sealed class Track { public string Confirmed, LastDefinite, Pending; public double PendingSince; }

    volatile List<AgentSession> latest = new();
    public List<AgentSession> Latest => latest;
    public Dictionary<string, JsonObject> Asks { get { lock (workGate) return new(lastAsks); } }

    static double Now => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 1000.0;

    void Work(Action a) => ThreadPool.QueueUserWorkItem(_ => { lock (workGate) { try { a(); } catch (Exception e) { App.Log("agents: " + e); } } });

    public void Start()
    {
        if (timer != null) return;
        AgentShell.Refresh();
        timer = new Thread(() =>
        {
            int tick = 0;
            while (true)
            {
                Thread.Sleep(1000);
                // polls even with phone sharing off: the desktop Agents page uses the same list
                tick++;
                bool fast;
                lock (workGate) fast = watched != null || (DateTime.UtcNow - WebSeen).TotalSeconds < 10 || tracks.Values.Any(t => t.Confirmed is "working" or "needs_input");
                if (fast || tick % 4 == 0) lock (workGate) { try { Poll(); } catch (Exception e) { App.Log("agents: poll " + e.Message); } }
                try { DrainNotifySpool(); } catch { }
            }
        }) { IsBackground = true, Name = "agents", Priority = ThreadPriority.BelowNormal };
        timer.Start();
    }

    public void Kick() => Work(Poll);

    object Lock(string sid) { lock (locks) { if (!locks.TryGetValue(sid, out var l)) locks[sid] = l = new object(); return l; } }

    // ---- polling (under workGate)

    void Poll()
    {
        var now = Now;
        var panes = Tmux.Panes().Where(p => !p.Dead).ToList();
        var live = ClaudeSource.LiveRegistry();
        var discovered = ClaudeSource.Discover(live).Concat(CodexSource.Discover()).ToList();
        var tops = discovered.ToList();
        discovered.AddRange(ClaudeSource.Children(tops, now));

        // managed panes: re-capture only when tmux saw output, while busy, or every 8 s
        var managed = new List<AgentSession>();
        var newAsks = new Dictionary<string, JsonObject>();
        foreach (var p in panes)
        {
            screens.TryGetValue(p.Id, out var prev);
            bool hasPrev = prev.state != null;
            bool busy = !hasPrev || prev.state.Working || prev.state.Dialog != null;
            AgentScreen.State st;
            if (hasPrev && prev.activity == p.Activity && !busy && now - prev.at < 8) st = prev.state;
            else if (Monitor.TryEnter(Lock(p.Id))) { try { st = Tmux.Observe(p); } finally { Monitor.Exit(Lock(p.Id)); } screens[p.Id] = (p.Activity, now, st); }
            else st = prev.state ?? new AgentScreen.State();
            var native = Tmux.NativeId(p);
            var meta = native == null ? null : p.Agent == "claude" ? ClaudeSource.Lookup(native) : p.Agent == "codex" ? CodexSource.Lookup(native) : null;
            var dirName = string.IsNullOrEmpty(p.Cwd) ? p.Agent : Path.GetFileName(p.Cwd.TrimEnd('/'));
            var s = new AgentSession
            {
                Id = p.Id, Agent = p.Agent, NativeId = native, Title = meta?.title ?? (dirName == "" ? p.Agent : dirName), Cwd = p.Cwd, Model = meta?.model,
                Status = st.Status, Stage = st.Working ? st.Activity : st.Dialog?.Title, UpdatedAt = Math.Max(p.Activity, p.Created), Managed = true,
                LastMessage = meta?.last, Live = true, Attached = p.Attached, Transcript = meta?.path, Mode = st.Mode,
            };
            if (st.Dialog is { } d)
            {
                var choices = new JsonArray();
                foreach (var o in d.Options) choices.Add(new JsonObject { ["id"] = d.ChoiceId(o), ["label"] = AgentText.Clip(AgentText.Redact(o.Label), 300) });
                newAsks[p.Id] = new JsonObject { ["id"] = d.ApprovalId, ["title"] = AgentText.Clip(AgentText.Redact(d.Title), 300), ["detail"] = AgentText.Clip(AgentText.Redact(d.Detail), 4000), ["choices"] = choices };
                s.Stage = d.Title;
            }
            managed.Add(s);
        }
        foreach (var k in screens.Keys.Where(k => !panes.Any(p => p.Id == k)).ToList()) screens.Remove(k);

        // managed entries win; their discovered twin folds in (keeps transcript time/last message)
        var byNative = new Dictionary<string, int>();
        for (int i = 0; i < managed.Count; i++) if (managed[i].NativeId != null) byNative[managed[i].Agent + managed[i].NativeId] = i;
        var outL = new List<AgentSession>(managed);
        var alias = new Dictionary<string, string>();
        foreach (var d in discovered)
        {
            if (!d.IsSubagent && d.NativeId != null && byNative.TryGetValue(d.Agent + d.NativeId, out var i))
            {
                if (outL[i].Status == "unknown" && d.Status is "working" or "idle" or "needs_input") outL[i].Status = d.Status;
                outL[i].UpdatedAt = Math.Max(outL[i].UpdatedAt, d.UpdatedAt);
                outL[i].LastMessage ??= d.LastMessage;
                outL[i].Transcript ??= d.Transcript;
                alias[d.Id] = outL[i].Id;
            }
            else outL.Add(d);
        }
        foreach (var s in outL) if (s.ParentId != null && alias.TryGetValue(s.ParentId, out var a)) s.ParentId = a;
        outL.Sort((x, y) => y.UpdatedAt.CompareTo(x.UpdatedAt));

        // transitions -> alerts (first sight is a baseline; quiet idle after work is debounced 6 s)
        foreach (var s in outL.Where(s => !s.IsSubagent))
            if (ObserveTransition(s.Id, s.Status, now) is string kind && baselineDone) Alert(kind, s, newAsks.GetValueOrDefault(s.Id));
        foreach (var (sid, ask) in newAsks)
            if (baselineDone && lastAsks.GetValueOrDefault(sid)?.Str("id") != ask.Str("id") && outL.FirstOrDefault(x => x.Id == sid) is AgentSession s) Alert("input", s, ask);
        Recovery(outL, now);
        foreach (var k in tracks.Keys.Where(k => !outL.Any(s => s.Id == k)).ToList()) tracks.Remove(k);
        baselineDone = true;
        lastAsks = newAsks;
        latest = outL;
        SetAwake(outL.Any(s => !s.IsSubagent && s.Status == "working"));
        PushToPhone(outL, newAsks);
        try { Changed?.Invoke(); } catch { }
    }

    string ObserveTransition(string sid, string status, double now)
    {
        var definite = new HashSet<string> { "working", "idle", "needs_input", "completed", "error" };
        if (!tracks.TryGetValue(sid, out var t)) { tracks[sid] = new Track { Confirmed = status, LastDefinite = definite.Contains(status) ? status : null }; return null; }
        if (status == t.Confirmed) { t.Pending = null; return null; }
        if ((status == "idle" || status == "completed") && t.LastDefinite == "working")
        {
            if (t.Pending != status) { t.Pending = status; t.PendingSince = now; return null; }
            if (now - t.PendingSince < 6) return null;
        }
        var prev = t.LastDefinite;
        t.Confirmed = status; t.Pending = null;
        if (!definite.Contains(status)) return null;
        t.LastDefinite = status;
        if (status == prev) return null;
        if ((status == "idle" || status == "completed") && prev == "working") return "completed";
        if (status == "error") return "error";
        if (status == "needs_input") return "input";
        return null;
    }

    /// Stuck alerts (working but nothing changes) and continue-after-usage-limit.
    void Recovery(List<AgentSession> list, double now)
    {
        foreach (var s in list.Where(s => s.Managed && !s.IsSubagent))
        {
            var sig = $"{s.UpdatedAt}|{s.Stage}|{(s.Transcript != null ? FileStamp.Of(s.Transcript)?.Size ?? 0 : 0)}";
            bool changed = !lastChange.TryGetValue(s.Id, out var lc) || lc.sig != sig;
            if (changed) { lastChange[s.Id] = (sig, now); stuckAlerted.Remove(s.Id); }
            var quiet = now - lastChange[s.Id].at;
            if (s.Status == "working" && quiet > AgentRecovery.StuckMinutes * 60 && stuckAlerted.Add(s.Id))
            {
                var x = s.Copy(); x.LastMessage = $"No progress for {(int)(quiet / 60)} min ({s.Stage ?? "working"})";
                Alert("stuck", x, null);
            }
            if (s.Status == "working" || !changed) continue;
            string screen = "";
            if (screens.ContainsKey(s.Id)) try { var pv = Tmux.Preview(s.Id); screen = pv.Length > 1500 ? pv[^1500..] : pv; } catch { }
            var text = (s.LastMessage ?? "") + "\n" + screen;
            if (!text.Contains("limit", StringComparison.OrdinalIgnoreCase) || AgentLimits.ResetTime(text) is not DateTime at) continue;
            if (limitPlanned.TryGetValue(s.Id, out var planned) && planned == at) continue;
            limitPlanned[s.Id] = at;
            bool auto = AgentRecovery.AutoContinue(s.Id);
            var y = s.Copy();
            y.LastMessage = auto ? $"Usage limit reached. Continues by itself at {at:HH:mm}." : $"Usage limit reached; resets at {at:HH:mm}.";
            Alert("limit", y, null);
            if (auto)
            {
                var sid = s.Id; var title = s.Title;
                var delay = TimeSpan.FromSeconds(Math.Max(30, (at - DateTime.Now).TotalSeconds + 60));
                Task.Delay(delay).ContinueWith(_ =>
                {
                    lock (workGate) if (!limitPlanned.TryGetValue(sid, out var p2) || p2 != at) return;
                    lock (Lock(sid))
                        try { Tmux.Send(sid, "continue"); }
                        catch (Exception e) { Emit?.Invoke(new JsonObject { ["e"] = "alert", ["kind"] = "error", ["sid"] = sid, ["title"] = title, ["body"] = "Couldn't continue after the limit: " + e.Message }); }
                });
            }
        }
    }

    void Alert(string kind, AgentSession s, JsonObject ask)
    {
        var key = $"{s.Id}|{kind}|{ask?.Str("id")}";
        var now = Now;
        if (now - lastAlert.GetValueOrDefault(key) < (kind == "input" ? 30 : 10)) return;
        lastAlert[key] = now;
        if (lastAlert.Count > 300) foreach (var k in lastAlert.Where(x => now - x.Value > 3600).Select(x => x.Key).ToList()) lastAlert.Remove(k);
        var body = kind switch
        {
            "budget" => s.LastMessage ?? "Over budget",
            "completed" => s.LastMessage ?? "Finished",
            "error" => s.LastMessage ?? "The agent reported an error",
            "stuck" or "limit" => s.LastMessage ?? "",
            _ => ask?.Str("title") ?? s.Stage ?? "Waiting for you",
        };
        var o = new JsonObject { ["e"] = "alert", ["kind"] = kind, ["sid"] = s.Id, ["title"] = s.Title, ["body"] = AgentText.Clip(body, 600), ["agent"] = s.Agent, ["managed"] = s.Managed };
        if (ask != null) o["ask"] = ask.DeepClone();
        Emit?.Invoke(o);
        // and on this PC, when nobody looks at the phone
        if (kind is "input" or "error" or "limit" && Settings.Bool("agentBanners", true))
            Banners.Info($"{s.Title}", AgentText.Clip(body, 200), () => MainForm.Open("agents"));
    }

    // ---- phone

    void PushToPhone(List<AgentSession> list, Dictionary<string, JsonObject> asks)
    {
        if (!phoneConnected || Emit == null) return;
        var rows = ListRows(list, asks);
        var digest = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(rows.ToJsonString())));
        if (digest != lastSentDigest)
        {
            lastSentDigest = digest;
            Emit(new JsonObject { ["e"] = "sessions", ["list"] = rows, ["plan"] = new JsonObject() });
        }
        if (watched != null) PushWatched(watched, list);
    }

    /// Top-level chats + children of the listed ones; history beyond 80 stays here.
    public JsonArray ListRows(List<AgentSession> list, Dictionary<string, JsonObject> asks)
    {
        var rows = new JsonArray();
        var keep = new HashSet<string>();
        foreach (var s in list.Where(s => !s.IsSubagent))
        {
            if (rows.Count >= 80 && !s.Live) continue;
            var j = s.Json();
            if (asks.TryGetValue(s.Id, out var a)) j["ask"] = a.DeepClone();
            rows.Add(j); keep.Add(s.Id);
        }
        foreach (var s in list.Where(s => s.IsSubagent && keep.Contains(s.ParentId ?? ""))) rows.Add(s.Json());
        return rows;
    }

    void PushWatched(string sid, List<AgentSession> list, bool reset = false)
    {
        var s = list.FirstOrDefault(x => x.Id == sid);
        if (s == null) return;
        var st = s.Transcript != null ? FileStamp.Of(s.Transcript) : null;
        if (!reset && st == watchStamp) return;
        watchStamp = st;
        var msgs = Messages(s, reset ? 120 : 60);
        var fresh = reset ? msgs : msgs.Where(m => !sentIds.Contains(m.Id)).ToList();
        if (reset) sentIds.Clear();
        if (fresh.Count == 0 && !reset) return;
        sentIds.AddRange(fresh.Select(m => m.Id));
        if (sentIds.Count > 2000) sentIds.RemoveRange(0, sentIds.Count - 2000);
        var add = new JsonArray(); foreach (var m in fresh) add.Add(m.Json());
        Emit?.Invoke(new JsonObject { ["e"] = "msgs", ["sid"] = sid, ["reset"] = reset, ["add"] = add, ["more"] = reset && msgs.Count >= 120 });
    }

    public List<AgentMessage> Messages(AgentSession s, int limit) =>
        s.Agent == "claude" ? ClaudeSource.Messages(s.Transcript, s.NativeId, limit, s.IsSubagent)
        : s.Agent == "codex" ? CodexSource.Messages(s.Transcript, s.NativeId, limit) : new();

    static JsonArray Arr(IEnumerable<JsonNode> xs) { var a = new JsonArray(); foreach (var x in xs) a.Add(x); return a; }

    /// One AGENT_REQ: {id, m, p}. `reply` gets {id, ok, data | message}.
    public void Handle(JsonObject req, Action<JsonObject> reply)
    {
        var id = req["id"]?.DeepClone() ?? 0;
        var m = req.Str("m") ?? "";
        var p = req.Obj("p") ?? new JsonObject();
        void Ok(JsonNode data) => reply(new JsonObject { ["id"] = id.DeepClone(), ["ok"] = true, ["data"] = data });
        void Fail(string msg) => reply(new JsonObject { ["id"] = id.DeepClone(), ["ok"] = false, ["message"] = msg });
        var sid = p.Str("sid") ?? "";
        void Run(Func<JsonNode> body) => ThreadPool.QueueUserWorkItem(_ =>
        {
            try { Ok(body()); } catch (AgentFail e) { Fail(e.Message); } catch (Exception e) { App.Log("agents: " + m + ": " + e); Fail(e.Message); }
            Kick();
        });
        AgentSession Find() => latest.FirstOrDefault(s => s.Id == sid) ?? throw new AgentFail("Chat not found.");
        string CwdOf() => Find().Cwd ?? throw new AgentFail("Chat not found.");

        switch (m)
        {
            case "hello":
                Work(() => { lastSentDigest = ""; Poll(); });
                Ok(new JsonObject { ["installed"] = AgentShell.Installed(), ["enabled"] = Enabled, ["tap"] = false });
                break;
            case "list":
                WebSeen = DateTime.UtcNow;
                Ok(Enabled ? new JsonObject { ["list"] = ListRows(latest, Asks), ["plan"] = new JsonObject(), ["installed"] = AgentShell.Installed(), ["tap"] = false }
                           : new JsonObject { ["list"] = new JsonArray(), ["plan"] = new JsonObject() });
                break;
            case "messages":
                Run(() =>
                {
                    int n = Math.Clamp(p.Int("limit") ?? 150, 20, 500);
                    var msgs = Messages(Find(), n);
                    return new JsonObject { ["add"] = Arr(msgs.Select(x => (JsonNode)x.Json())), ["more"] = msgs.Count >= n };
                });
                break;
            case "watch":
                Work(() => { watched = sid == "" ? null : sid; watchStamp = null; if (sid != "") PushWatched(sid, latest, reset: true); });
                Ok(true);
                break;
            case "older":
                Run(() =>
                {
                    int n = Math.Min(500, (p.Int("have") ?? 120) + 150);
                    return new JsonObject { ["add"] = Arr(Messages(Find(), n).Select(x => (JsonNode)x.Json())), ["more"] = n < 500 };
                });
                break;
            case "terminal": Run(() => Tmux.Preview(sid)); break;
            case "send":
                Run(() =>
                {
                    var target = sid.StartsWith("t:") ? sid : Resume(sid);
                    lock (Lock(target))
                    {
                        var text = p.Str("text") ?? "";
                        var paths = SaveImages(p.Arr("images")?.Select(x => x?.ToString()).Where(x => x != null).ToList() ?? new());
                        if (paths.Count > 0) text += (text == "" ? "" : "\n\n") + string.Join("\n", paths.Select(x => "Attached image: " + x));
                        var files = new List<string>();
                        foreach (var f in p.Arr("files").Objs())
                        {
                            byte[] d;
                            try { d = Convert.FromBase64String(f.Str("b64") ?? ""); } catch { throw new AgentFail("A file couldn't be read."); }
                            if (d.Length >= 25 << 20) throw new AgentFail("A file couldn't be read.");
                            files.Add(AgentFiles.SaveUpload(f.Str("name") ?? "file", d));
                        }
                        if (files.Count > 0) text += (text == "" ? "" : "\n\n") + string.Join("\n", files.Select(x => "Attached file: " + x));
                        Tmux.Send(target, text);
                    }
                    return new JsonObject { ["sid"] = target };
                });
                break;
            case "stop": Run(() => { lock (Lock(sid)) Tmux.Stop(sid); return true; }); break;
            case "open": Run(() => { Tmux.OpenInTerminal(sid); return true; }); break;
            case "key": Run(() => { Tmux.Key(sid, p.Str("key") ?? ""); return true; }); break;
            case "approve": Run(() => { lock (Lock(sid)) Tmux.Approve(sid, p.Str("ask") ?? "", p.Str("choice") ?? ""); return true; }); break;
            case "resume": Run(() => new JsonObject { ["sid"] = Resume(sid) }); break;
            case "start":
                Run(() =>
                {
                    if (!string.IsNullOrEmpty(p.Str("host"))) throw new AgentFail("Agents on other machines are started from the Mac.");
                    var cwd = ExpandTilde(p.Str("cwd") ?? "~");
                    if (p.Bool("worktree")) cwd = AgentGit.Worktree(cwd);
                    var model = string.IsNullOrEmpty(p.Str("model")) ? null : p.Str("model");
                    return new JsonObject { ["sid"] = Tmux.Start(p.Str("agent") ?? "claude", cwd, model, p.Str("prompt")) };
                });
                break;
            case "changes": Run(() => AgentGit.Changes(CwdOf())); break;
            case "diff": Run(() => AgentGit.Diff(CwdOf(), p.Str("path") ?? "")); break;
            case "git": Run(() => AgentGit.Act(CwdOf(), p.Str("op") ?? "", p)); break;
            case "command":
                Run(() =>
                {
                    var cmd = (p.Str("text") ?? "").Trim();
                    if (!cmd.StartsWith('/') || cmd.Contains('\n')) throw new AgentFail("Not a command.");
                    lock (Lock(sid)) Tmux.Send(sid, cmd);
                    return true;
                });
                break;
            case "live": Run(() => Tmux.LiveView(sid, p.Int("lines") ?? 120)); break;
            case "type": Run(() => { Tmux.Type(sid, p.Str("text") ?? "", p.Bool("enter")); return true; }); break;
            case "files": Run(() => AgentFiles.List(CwdOf(), p.Str("path") ?? "")); break;
            case "file": Run(() => AgentFiles.Read(CwdOf(), p.Str("path") ?? "")); break;
            case "find": Run(() => new JsonObject { ["files"] = Arr(AgentFiles.Find(CwdOf(), p.Str("q") ?? "").Select(x => (JsonNode)x)) }); break;
            case "previews":
                Run(() =>
                {
                    var s = Find();
                    var text = string.Join("\n", Messages(s, 40).Select(x => x.Text));
                    if (s.Managed) try { var t = Tmux.Preview(sid); text += "\n" + (t.Length > 6000 ? t[^6000..] : t); } catch { }
                    return new JsonObject { ["ports"] = AgentPreview.Ports(text) };
                });
                break;
            case "preview": Run(() => new JsonObject { ["port"] = AgentPreview.Open(p.Int("port") ?? 0) }); break;
            case "fork":
                Run(() =>
                {
                    var s = Find();
                    if (s.NativeId == null || s.Cwd == null || s.IsSubagent) throw new AgentFail("This chat can't be forked.");
                    return new JsonObject { ["sid"] = Tmux.Start(s.Agent, s.Cwd, null, null, s.NativeId, fork: true) };
                });
                break;
            case "recovery":
                if (p.Obj("global") is JsonObject g) AgentRecovery.Set(g, null, null);
                if (p.Obj("chat") is JsonObject c) AgentRecovery.Set(null, sid, c);
                Ok(new JsonObject { ["global"] = AgentRecovery.Global.DeepClone(), ["continue"] = AgentRecovery.AutoContinue(sid), ["stuckMin"] = AgentRecovery.StuckMinutes });
                break;
            case "hosts":
                // other machines are the Mac's feature (it drives this PC over SSH); this PC lists none
                if (p["set"] != null) { Fail("Other machines are set up on the Mac."); break; }
                Ok(new JsonObject { ["hosts"] = new JsonArray() });
                break;
            case "agents":
                Run(() => new JsonObject { ["agents"] = Arr(new[] { "claude", "codex" }.Concat(AgentTmux.OtherAgents).Where(a => AgentTmux.Binary(a) != null).Select(a => (JsonNode)a)) });
                break;
            case "mode": Run(() => { Tmux.Key(sid, "btab"); return true; }); break;
            case "usage": Ok(new JsonObject()); break;
            case "budget": Ok(true); break;
            case "tap": Fail("Plan limits are read on the Mac."); break;
            case "models": Run(() => AgentModels.List(p.Bool("refresh"))); break;
            case "folders":
                {
                    var seen = new HashSet<string>(); var outF = new JsonArray();
                    foreach (var s in latest.Where(s => !s.IsSubagent && s.Cwd != null)) if (seen.Add(s.Cwd) && outF.Count < 25) outF.Add(s.Cwd);
                    Ok(new JsonObject { ["folders"] = outF, ["home"] = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile) });
                    break;
                }
            default: Fail("Unknown request."); break;
        }
    }

    static string ExpandTilde(string p) => p == "~" ? Environment.GetFolderPath(Environment.SpecialFolder.UserProfile)
        : p.StartsWith("~/") ? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), p[2..]) : p;

    /// Reopen a discovered chat once inside a managed pane (refuses chats still open in another terminal).
    public string Resume(string sid)
    {
        var s = latest.FirstOrDefault(x => x.Id == sid) ?? throw new AgentFail("Chat not found.");
        if (s.Managed) return s.Id;
        if (s.IsSubagent || s.NativeId == null || s.Cwd == null) throw new AgentFail("This chat can't be continued from here.");
        if (s.Live) throw new AgentFail("This chat is open in a terminal PhoneCast doesn't manage. Close it there (or turn on the terminal integration in PhoneCast → Agents) to reply from here.");
        return Tmux.Start(s.Agent, s.Cwd, null, null, s.NativeId);
    }

    static List<string> SaveImages(List<string> b64)
    {
        var outL = new List<string>();
        if (b64.Count == 0) return outL;
        var dir = Path.Combine(AgentTmux.Home, "uploads");
        Directory.CreateDirectory(dir);
        foreach (var f in Directory.GetFiles(dir)) try { if (File.GetLastWriteTimeUtc(f) < DateTime.UtcNow.AddDays(-7)) File.Delete(f); } catch { }
        foreach (var s in b64.Take(6))
        {
            byte[] d;
            try { d = Convert.FromBase64String(s); } catch { throw new AgentFail("A picture couldn't be read."); }
            if (d.Length >= 12 << 20) throw new AgentFail("A picture couldn't be read.");
            string ext = d.Length > 4 && d[0] == 0x89 && d[1] == 0x50 ? "png" : d.Length > 3 && d[0] == 0xff && d[1] == 0xd8 ? "jpg"
                : d.Length > 12 && Encoding.ASCII.GetString(d, 8, 4) == "WEBP" ? "webp" : throw new AgentFail("Only PNG, JPEG or WebP pictures.");
            var u = Path.Combine(dir, $"img_{Guid.NewGuid().ToString("N")[..12]}.{ext}");
            File.WriteAllBytes(u, d);
            File.SetUnixFileMode(u, UnixFileMode.UserRead | UnixFileMode.UserWrite);
            outL.Add(u);
        }
        return outL;
    }

    /// Agent-sent notifications (`pa notify "title" "body"` from inside a session).
    void DrainNotifySpool()
    {
        var dir = Path.Combine(AgentTmux.Home, "notify");
        if (!Directory.Exists(dir)) return;
        foreach (var f in Directory.GetFiles(dir).OrderBy(x => x))
        {
            try
            {
                var raw = File.ReadAllText(f);
                string tag, title, body;
                if (raw.TrimStart().StartsWith('{') && JsonNode.Parse(raw) is JsonObject o) { tag = o.Str("id") ?? ""; title = o.Str("title"); body = o.Str("body") ?? ""; }
                else { var l = raw.Split('\n', 3); tag = l[0]; title = l.Length > 1 ? l[1] : null; body = l.Length > 2 ? l[2] : ""; }
                var s = latest.FirstOrDefault(x => x.Id == "t:" + tag);
                Emit?.Invoke(new JsonObject
                {
                    ["e"] = "alert", ["kind"] = "note", ["sid"] = s?.Id ?? "", ["title"] = AgentText.Clip(string.IsNullOrEmpty(title) ? s?.Title ?? "Agent" : title, 200),
                    ["body"] = AgentText.Clip(AgentText.Redact(body), 600), ["agent"] = s?.Agent ?? "", ["managed"] = s?.Managed ?? false,
                });
            }
            catch { }
            finally { try { File.Delete(f); } catch { } }
        }
    }

    // ---- keep the PC awake while agents work (the screen may still turn off)

    Process inhibitor;
    void SetAwake(bool on)
    {
        if (on && (inhibitor == null || inhibitor.HasExited))
        {
            try
            {
                // ends by itself when PhoneCast does (killed, crashed or quit), like KeepAwake's
                var me = Environment.ProcessId;
                var psi = new ProcessStartInfo("systemd-inhibit") { UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true };
                foreach (var a in new[] { "--what=sleep:idle", "--mode=block", "--who=PhoneCast", "--why=AI agent working", "sh", "-c", $"while kill -0 {me} 2>/dev/null; do sleep 5; done" }) psi.ArgumentList.Add(a);
                inhibitor = Process.Start(psi);
                App.Log("agents: keeping the PC awake while agents work");
            }
            catch (Exception e) { App.Log("agents: inhibit " + e.Message); }
        }
        else if (!on && inhibitor != null)
        {
            try { if (!inhibitor.HasExited) inhibitor.Kill(); } catch { }
            inhibitor = null;
        }
    }
}

static class AgentLimits
{
    static readonly Regex Re = new(@"(?i)(?:limit|usage)[^\n]{0,80}?(?:resets?(?: at)?|try again at)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)?");

    public static DateTime? ResetTime(string text)
    {
        var ms = Re.Matches(text);
        if (ms.Count == 0) return null;
        var m = ms[^1];
        if (!int.TryParse(m.Groups[1].Value, out var h)) return null;
        int mi = int.TryParse(m.Groups[2].Value, out var x) ? x : 0;
        if (m.Groups[3].Success) { var ap = m.Groups[3].Value.ToLowerInvariant(); if (ap == "pm" && h < 12) h += 12; if (ap == "am" && h == 12) h = 0; }
        if (h >= 24 || mi >= 60) return null;
        var now = DateTime.Now;
        var d = now.Date.AddHours(h).AddMinutes(mi);
        if (d <= now.AddSeconds(-60)) d = d.AddDays(1);
        return d;
    }
}

/// {global: {continue, stuckMin}, chats: {sid: {continue}}} in ~/.phonecast/agents/recovery.json.
static class AgentRecovery
{
    static string File_ => Path.Combine(AgentTmux.Home, "recovery.json");
    static JsonObject cache;
    static JsonObject Load()
    {
        lock (typeof(AgentRecovery))
        {
            if (cache != null) return cache;
            try { cache = JsonNode.Parse(File.ReadAllText(File_)) as JsonObject; } catch { }
            return cache ??= new JsonObject();
        }
    }
    static void Save() { lock (typeof(AgentRecovery)) try { File.WriteAllText(File_, cache.ToJsonString()); } catch { } }
    public static JsonObject Global => Load().Obj("global") ?? new JsonObject();
    public static bool AutoContinue(string sid)
    {
        var c = Load().Obj("chats")?.Obj(sid);
        if (c != null && c["continue"] is JsonValue) return c.Bool("continue");
        return Global.Bool("continue");
    }
    public static int StuckMinutes => Global.Int("stuckMin") ?? 10;
    public static void Set(JsonObject g, string sid, JsonObject c)
    {
        var v = Load();
        lock (typeof(AgentRecovery))
        {
            if (g != null) { var cur = v.Obj("global") ?? new JsonObject(); foreach (var (k, x) in g) cur[k] = x?.DeepClone(); v["global"] = cur; }
            if (sid != null) { var chats = v.Obj("chats") ?? new JsonObject(); chats[sid] = c?.DeepClone(); v["chats"] = chats; }
        }
        Save();
    }
}

static class AgentGit
{
    public static string Run(string cwd, IEnumerable<string> args, int timeoutMs = 30000, string exe = "git")
    {
        var env = new Dictionary<string, string>(AgentTmux.LoginEnv()) { ["GIT_TERMINAL_PROMPT"] = "0", ["GIT_PAGER"] = "cat", ["LC_ALL"] = "C", ["GH_PROMPT_DISABLED"] = "1" };
        var full = exe == "git" ? new[] { "-C", cwd, "-c", "core.quotepath=off", "-c", "color.ui=false" }.Concat(args) : args;
        var bin = new[] { "/usr/bin/" + exe, "/usr/local/bin/" + exe }.FirstOrDefault(File.Exists) ?? throw new AgentFail($"{exe} isn't installed.");
        var (st, outp) = Tool.Run(bin, full, null, env, timeoutMs, exe == "git" ? null : cwd, stderrToo: true);
        if (st != 0) throw new AgentFail(AgentText.Clip(outp.Trim() == "" ? $"{exe} {args.FirstOrDefault()} failed" : outp.Trim(), 400));
        return outp;
    }

    static string TryRun(string cwd, params string[] args) { try { return Run(cwd, args); } catch { return null; } }

    /// Branch, upstream state and changed files with +/- counts (untracked files count as all-added).
    public static JsonObject Changes(string cwd)
    {
        if (TryRun(cwd, "rev-parse", "--is-inside-work-tree")?.StartsWith("true") != true) return new JsonObject { ["repo"] = false };
        var status = Run(cwd, new[] { "status", "--porcelain=v1", "-b", "-uall" });
        string branch = ""; int ahead = 0, behind = 0; bool upstream = false;
        var files = new List<JsonObject>();
        var counts = new Dictionary<string, (int, int)>();
        if (TryRun(cwd, "rev-parse", "--verify", "HEAD") != null)
            foreach (var l in Run(cwd, new[] { "diff", "HEAD", "--numstat" }).Split('\n', StringSplitOptions.RemoveEmptyEntries))
            {
                var pp = l.Split('\t', 3);
                if (pp.Length == 3) counts[pp[2]] = (int.TryParse(pp[0], out var a) ? a : 0, int.TryParse(pp[1], out var d) ? d : 0);
            }
        foreach (var line in status.Split('\n', StringSplitOptions.RemoveEmptyEntries))
        {
            if (line.StartsWith("## "))
            {
                var h = line[3..];
                branch = h.Split("...")[0].Split(' ')[0];
                if (h.Contains("...")) upstream = true;
                var ma = Regex.Match(h, @"ahead (\d+)"); if (ma.Success) ahead = int.Parse(ma.Groups[1].Value);
                var mb = Regex.Match(h, @"behind (\d+)"); if (mb.Success) behind = int.Parse(mb.Groups[1].Value);
                if (h.StartsWith("No commits yet on ")) branch = h["No commits yet on ".Length..];
                continue;
            }
            if (line.Length <= 3) continue;
            var code = line[..2];
            var path = line[3..];
            int r = path.IndexOf(" -> ", StringComparison.Ordinal); if (r >= 0) path = path[(r + 4)..];
            var (add, del) = counts.GetValueOrDefault(path);
            if (code == "??")
            {
                var full = Path.Combine(cwd, path);
                if (FileStamp.Of(full) is { Size: < 2_000_000 }) try { add = File.ReadAllText(full).Split('\n').Length; del = 0; } catch { }
            }
            var kind = code == "??" ? "new" : code.Contains('D') ? "deleted" : code.Contains('R') ? "renamed" : code.Contains('A') ? "added" : "modified";
            files.Add(new JsonObject { ["path"] = path, ["kind"] = kind, ["add"] = add, ["del"] = del });
        }
        var remote = TryRun(cwd, "remote")?.Split('\n', StringSplitOptions.RemoveEmptyEntries).FirstOrDefault() ?? "";
        var fa = new JsonArray(); foreach (var f in files.Take(300)) fa.Add(f);
        return new JsonObject { ["repo"] = true, ["branch"] = branch, ["ahead"] = ahead, ["behind"] = behind, ["upstream"] = upstream, ["remote"] = remote,
            ["files"] = fa, ["more"] = Math.Max(0, files.Count - 300), ["gh"] = File.Exists("/usr/bin/gh") || File.Exists("/usr/local/bin/gh") };
    }

    public static string Diff(string cwd, string path)
    {
        if (path == "" || path.StartsWith('/') || path.Split('/').Contains("..")) throw new AgentFail("Bad path.");
        var full = Path.Combine(cwd, path);
        string outp;
        if (TryRun(cwd, "ls-files", "--error-unmatch", "--", path) != null) outp = TryRun(cwd, "diff", "HEAD", "--", path) ?? Run(cwd, new[] { "diff", "--", path });
        else
        {
            if (FileStamp.Of(full) is not { Size: < 2_000_000 }) return "(binary or large file)";
            string t; try { t = File.ReadAllText(full); } catch { return "(binary or large file)"; }
            outp = "+++ " + path + "\n" + string.Join("\n", t.Split('\n').Select(l => "+" + l));
        }
        var s = AgentText.Redact(outp);
        return s.Length > 200_000 ? s[..200_000] : s;
    }

    public static string Act(string cwd, string op, JsonObject p)
    {
        switch (op)
        {
            case "commit":
                var msg = (p.Str("message") ?? "").Trim();
                if (msg == "") throw new AgentFail("The commit message is empty.");
                Run(cwd, new[] { "add", "-A" });
                Run(cwd, new[] { "commit", "-m", msg });
                return Run(cwd, new[] { "log", "-1", "--format=%h %s" }).Trim();
            case "push":
                var branch = Run(cwd, new[] { "rev-parse", "--abbrev-ref", "HEAD" }).Trim();
                bool hasUp = TryRun(cwd, "rev-parse", "--abbrev-ref", "@{u}") != null;
                Run(cwd, hasUp ? new[] { "push" } : new[] { "push", "-u", "origin", branch }, 120000);
                return "Pushed " + branch;
            case "pr":
                var args = new List<string> { "pr", "create", "--fill" };
                if (p.Str("title") is { Length: > 0 } t) args = new() { "pr", "create", "--title", t, "--body", p.Str("body") ?? "" };
                if (p.Bool("draft")) args.Add("--draft");
                var o = Run(cwd, args, 60000, "gh").Trim();
                return o.Split('\n').Last();
            case "pull":
                Run(cwd, new[] { "pull", "--ff-only" }, 120000);
                return "Up to date";
            default: throw new AgentFail("Unknown git action.");
        }
    }

    /// A new chat in its own git worktree next to the repository (<repo>-worktrees/<branch>).
    public static string Worktree(string cwd)
    {
        var top = TryRun(cwd, "rev-parse", "--show-toplevel")?.Trim();
        if (string.IsNullOrEmpty(top)) throw new AgentFail($"{cwd} isn't a git repository, so it can't get its own worktree.");
        var branch = "agent/" + DateTime.Now.ToString("MMdd-HHmmss");
        var bas = top + "-worktrees";
        Directory.CreateDirectory(bas);
        var path = bas + "/" + branch.Replace('/', '-');
        Run(top, new[] { "worktree", "add", "-b", branch, path, "HEAD" }, 60000);
        return path;
    }
}

static class AgentFiles
{
    static readonly HashSet<string> Hidden = new() { ".git", "node_modules", ".build", "build", ".gradle", "__pycache__", ".venv", ".idea", "target", "bin", "obj" };

    /// Resolves `rel` inside `root`; refuses anything that leaves it (.., symlinks out).
    static string Resolve(string root, string rel)
    {
        string Real(string p) { try { return new FileInfo(p).ResolveLinkTarget(true)?.FullName ?? Path.GetFullPath(p); } catch { return Path.GetFullPath(p); } }
        var bas = Real(Path.GetFullPath(root)).TrimEnd('/');
        var u = Real(Path.GetFullPath(rel == "" ? bas : Path.Combine(bas, rel))).TrimEnd('/');
        if (u != bas && !u.StartsWith(bas + "/")) throw new AgentFail("Outside the project folder.");
        return u;
    }

    public static JsonObject List(string root, string rel)
    {
        var u = Resolve(root, rel);
        var items = new List<(bool dir, string name, JsonObject o)>();
        foreach (var e in new DirectoryInfo(u).EnumerateFileSystemInfos())
        {
            bool dir = e is DirectoryInfo;
            items.Add((dir, e.Name, new JsonObject { ["name"] = e.Name, ["dir"] = dir, ["size"] = dir ? 0 : ((FileInfo)e).Length, ["dim"] = Hidden.Contains(e.Name) }));
        }
        var arr = new JsonArray();
        foreach (var i in items.OrderBy(i => i.dir ? 0 : 1).ThenBy(i => i.name, StringComparer.OrdinalIgnoreCase).Take(500)) arr.Add(i.o);
        return new JsonObject { ["path"] = rel, ["items"] = arr };
    }

    public static JsonObject Read(string root, string rel)
    {
        var u = Resolve(root, rel);
        if (FileStamp.Of(u) is not FileStamp st) throw new AgentFail("File not found.");
        using var f = File.OpenRead(u);
        var buf = new byte[Math.Min(400_000, st.Size)];
        int n = 0, r;
        while (n < buf.Length && (r = f.Read(buf, n, buf.Length - n)) > 0) n += r;
        if (buf.Take(Math.Min(8000, n)).Contains((byte)0)) return new JsonObject { ["binary"] = true, ["size"] = st.Size };
        return new JsonObject { ["text"] = AgentText.Redact(Encoding.UTF8.GetString(buf, 0, n)), ["size"] = st.Size, ["cut"] = st.Size > n };
    }

    static readonly Dictionary<string, (double, List<string>)> indexCache = new();

    /// Fuzzy file search for @ suggestions: git ls-files when it's a repo, else a bounded walk.
    public static List<string> Find(string root, string q)
    {
        List<string> files = null;
        lock (indexCache) if (indexCache.TryGetValue(root, out var c) && DateTimeOffset.UtcNow.ToUnixTimeSeconds() - c.Item1 < 60) files = c.Item2;
        if (files == null)
        {
            try { files = AgentGit.Run(root, new[] { "ls-files", "-co", "--exclude-standard" }, 8000).Split('\n', StringSplitOptions.RemoveEmptyEntries).ToList(); }
            catch
            {
                files = new();
                var stack = new Stack<string>(); stack.Push(root);
                while (stack.Count > 0 && files.Count < 20000)
                {
                    var d = stack.Pop();
                    try
                    {
                        foreach (var e in new DirectoryInfo(d).EnumerateFileSystemInfos())
                        {
                            if (e.Name.StartsWith('.') || Hidden.Contains(e.Name)) continue;
                            if (e is DirectoryInfo) stack.Push(e.FullName); else files.Add(Path.GetRelativePath(root, e.FullName));
                        }
                    }
                    catch { }
                }
            }
            lock (indexCache) indexCache[root] = (DateTimeOffset.UtcNow.ToUnixTimeSeconds(), files);
        }
        var ql = q.ToLowerInvariant();
        if (ql == "") return files.Take(30).ToList();
        int? Score(string f)
        {
            var fl = f.ToLowerInvariant(); var name = Path.GetFileName(fl);
            if (name.StartsWith(ql)) return 0;
            if (name.Contains(ql)) return 1;
            if (fl.Contains(ql)) return 2;
            int i = 0;
            foreach (var ch in ql) { int r = fl.IndexOf(ch, i); if (r < 0) return null; i = r + 1; }
            return 3;
        }
        return files.Select(f => (s: Score(f), f)).Where(x => x.s != null).OrderBy(x => x.s).ThenBy(x => x.f.Length).Take(30).Select(x => x.f).ToList();
    }

    /// Saves an uploaded file (any type) under uploads/ with its own name; returns the path.
    public static string SaveUpload(string name, byte[] data)
    {
        var dir = Path.Combine(AgentTmux.Home, "uploads", Guid.NewGuid().ToString("N")[..8]);
        Directory.CreateDirectory(dir);
        var clean = Path.GetFileName(name).Replace('/', '_');
        if (clean == "" || clean.StartsWith('.')) clean = "file" + clean;
        var u = Path.Combine(dir, clean);
        File.WriteAllBytes(u, data);
        File.SetUnixFileMode(u, UnixFileMode.UserRead | UnixFileMode.UserWrite);
        return u;
    }
}

/// Dev-server previews: forwards a port on this PC's network address to 127.0.0.1:<port>, so a server the agent started
/// on localhost opens on the phone. Only private / Tailscale addresses may connect; closes after an hour without use.
static class AgentPreview
{
    static readonly Regex UrlRe = new(@"https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\]):(\d{2,5})(/[^\s""'<>)\]]*)?");
    static readonly Dictionary<int, (TcpListener l, int pub, DateTime used)> open = new();

    public static JsonArray Ports(string text)
    {
        var seen = new HashSet<int>(); var outA = new JsonArray();
        foreach (var m in UrlRe.Matches(text).Reverse())
        {
            var port = int.TryParse(m.Groups[1].Value, out var p) ? p : 80;
            if (seen.Add(port) && outA.Count < 5) outA.Add(new JsonObject { ["port"] = port, ["path"] = m.Groups[2].Success ? m.Groups[2].Value : "/", ["url"] = m.Value });
        }
        return outA;
    }

    static bool Allowed(IPAddress a)
    {
        if (a.IsIPv4MappedToIPv6) a = a.MapToIPv4();
        var b = a.GetAddressBytes();
        if (b.Length != 4) return a.IsIPv6LinkLocal || IPAddress.IsLoopback(a);
        return b[0] == 10 || b[0] == 127 || (b[0] == 192 && b[1] == 168) || (b[0] == 172 && b[1] >= 16 && b[1] < 32) || (b[0] == 100 && b[1] >= 64 && b[1] < 128);
    }

    public static int Open(int port)
    {
        if (port <= 0 || port > 65535) throw new AgentFail("Bad port.");
        lock (open)
        {
            if (open.TryGetValue(port, out var o)) { open[port] = (o.l, o.pub, DateTime.UtcNow); return o.pub; }
            var l = new TcpListener(IPAddress.Any, 0);
            l.Start();
            int pub = ((IPEndPoint)l.LocalEndpoint).Port;
            open[port] = (l, pub, DateTime.UtcNow);
            new Thread(() => Serve(port, l)) { IsBackground = true, Name = "preview-" + port }.Start();
            App.Log($"agents: preview :{pub} -> 127.0.0.1:{port}");
            return pub;
        }
    }

    static void Serve(int port, TcpListener l)
    {
        var idle = new System.Threading.Timer(_ =>
        {
            lock (open) if (open.TryGetValue(port, out var o) && DateTime.UtcNow - o.used > TimeSpan.FromHours(1)) { open.Remove(port); try { l.Stop(); } catch { } }
        }, null, 60000, 60000);
        while (true)
        {
            TcpClient c;
            try { c = l.AcceptTcpClient(); } catch { idle.Dispose(); return; }
            if (!Allowed(((IPEndPoint)c.Client.RemoteEndPoint).Address)) { c.Close(); continue; }
            lock (open) if (open.TryGetValue(port, out var o)) open[port] = (o.l, o.pub, DateTime.UtcNow);
            _ = Task.Run(async () =>
            {
                using var a = c;
                using var b = new TcpClient();
                try
                {
                    await b.ConnectAsync(IPAddress.Loopback, port);
                    var sa = a.GetStream(); var sb = b.GetStream();
                    await Task.WhenAny(sa.CopyToAsync(sb), sb.CopyToAsync(sa));
                }
                catch { }
            });
        }
    }
}

/// The models each agent offers, asked live from the CLIs (cached 10 min, and on disk for when discovery fails).
static class AgentModels
{
    static string CacheFile => Path.Combine(AgentTmux.Home, "models.json");
    static (double at, JsonObject v)? memory;

    public static JsonObject List(bool refresh)
    {
        lock (typeof(AgentModels))
        {
            if (!refresh && memory is { } m && DateTimeOffset.UtcNow.ToUnixTimeSeconds() - m.at < 600) return (JsonObject)m.v.DeepClone();
            var results = new Dictionary<string, JsonObject>();
            Parallel.ForEach(new[] { "claude", "codex" }, a => { var r = Discover(a); lock (results) results[a] = r; });
            JsonObject cache;
            try { cache = JsonNode.Parse(File.ReadAllText(CacheFile)) as JsonObject ?? new(); } catch { cache = new(); }
            var agents = new JsonArray();
            foreach (var a in new[] { "claude", "codex" })
            {
                var e = results.GetValueOrDefault(a) ?? new JsonObject { ["id"] = a, ["available"] = false, ["models"] = new JsonArray(), ["error"] = "discovery did not finish" };
                if (e.Arr("models") is { Count: > 0 } ms && e.Str("source") == "live") cache[a] = ms.DeepClone();
                else if (cache.Arr(a) is JsonArray cm) { e["models"] = cm.DeepClone(); e["source"] = "cache"; }
                agents.Add(e);
            }
            try { File.WriteAllText(CacheFile, cache.ToJsonString()); } catch { }
            var v = new JsonObject { ["agents"] = agents };
            memory = (DateTimeOffset.UtcNow.ToUnixTimeSeconds(), v);
            return (JsonObject)v.DeepClone();
        }
    }

    static JsonObject Discover(string agent)
    {
        var e = new JsonObject { ["id"] = agent, ["available"] = false, ["models"] = new JsonArray() };
        var bin = AgentTmux.Binary(agent);
        if (bin == null) { e["error"] = $"{agent} CLI not found"; return e; }
        e["available"] = true;
        try { e["models"] = agent == "claude" ? Claude(bin) : Codex(bin); e["source"] = "live"; }
        catch (Exception x) { e["error"] = "live discovery failed: " + x.Message; }
        return e;
    }

    /// Talks newline-delimited JSON to a subprocess until `until` returns a value.
    static JsonArray Converse(string bin, string[] args, JsonObject[] first, Func<JsonObject, Action<JsonObject>, JsonArray> until)
    {
        var dir = Path.Combine(Path.GetTempPath(), "phonecast-models-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        var psi = new ProcessStartInfo(bin) { RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false, WorkingDirectory = dir };
        foreach (var a in args) psi.ArgumentList.Add(a);
        psi.Environment.Clear();
        foreach (var (k, v) in AgentTmux.LoginEnv()) if (k is not ("TMUX" or "TMUX_PANE" or "CLAUDECODE" or "CLAUDE_CODE_ENTRYPOINT" or "PHONECAST_AGENT_ID")) psi.Environment[k] = v;
        using var p = Process.Start(psi);
        p.ErrorDataReceived += (_, _) => { };
        p.BeginErrorReadLine();
        void Send(JsonObject o) { try { p.StandardInput.WriteLine(o.ToJsonString()); p.StandardInput.Flush(); } catch { } }
        try
        {
            foreach (var o in first) Send(o);
            var deadline = DateTime.UtcNow.AddSeconds(45);
            while (DateTime.UtcNow < deadline)
            {
                var t = p.StandardOutput.ReadLineAsync();
                if (!t.Wait(deadline - DateTime.UtcNow)) break;
                var line = t.Result;
                if (line == null) throw new Exception(Path.GetFileName(bin) + " exited early");
                JsonObject msg;
                try { msg = JsonNode.Parse(line) as JsonObject; } catch { continue; }
                if (msg != null && until(msg, Send) is JsonArray r) return r;
            }
            throw new Exception("timed out");
        }
        finally
        {
            try { p.StandardInput.Close(); } catch { }
            if (!p.WaitForExit(5000)) try { p.Kill(true); } catch { }
            try { Directory.Delete(dir, true); } catch { }
        }
    }

    static JsonArray Claude(string bin)
    {
        var raw = Converse(bin, new[] { "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose", "--setting-sources", "local", "--strict-mcp-config", "--no-session-persistence" },
            new[] { new JsonObject { ["type"] = "control_request", ["request_id"] = "pc-init", ["request"] = new JsonObject { ["subtype"] = "initialize" } } },
            (m, _) =>
            {
                if (m.Str("type") != "control_response" || m.Obj("response") is not JsonObject r) return null;
                if (r.Str("subtype") == "error") throw new Exception(r["error"]?.ToString() ?? "initialize failed");
                return r.Obj("response")?.Arr("models") ?? throw new Exception("no model list");
            });
        var outA = new JsonArray();
        foreach (var x in raw.Objs())
        {
            if (x.Str("value") is not string v) continue;
            var desc = x.Str("description");
            if (x.Str("resolvedModel") is string rm && rm != v) desc = desc != null ? $"{desc} · {rm}" : rm;
            outA.Add(new JsonObject { ["id"] = v, ["label"] = x.Str("displayName") ?? v, ["desc"] = desc ?? "", ["default"] = v == "default" });
        }
        return outA;
    }

    static JsonArray Codex(string bin)
    {
        var models = new List<JsonObject>();
        int page = 0;
        Converse(bin, new[] { "app-server" },
            new[] { new JsonObject { ["id"] = 1, ["method"] = "initialize", ["params"] = new JsonObject { ["clientInfo"] = new JsonObject { ["name"] = "phonecast", ["title"] = "PhoneCast", ["version"] = "1" } } } },
            (m, send) =>
            {
                if (m["method"] != null && m["id"] != null) { send(new JsonObject { ["id"] = m["id"].DeepClone(), ["error"] = new JsonObject { ["code"] = -32601, ["message"] = "unsupported" } }); return null; }
                if (m.Int("id") is not int id) return null;
                if (m["error"] != null) throw new Exception(m["error"].ToJsonString());
                var res = m.Obj("result") ?? new JsonObject();
                if (id == 1)
                {
                    send(new JsonObject { ["method"] = "initialized" });
                    send(new JsonObject { ["id"] = 2, ["method"] = "model/list", ["params"] = new JsonObject() });
                    return null;
                }
                models.AddRange(res.Arr("data").Objs().Select(x => (JsonObject)x.DeepClone()));
                page++;
                if (res.Str("nextCursor") is string c && page < 20) { send(new JsonObject { ["id"] = 2 + page, ["method"] = "model/list", ["params"] = new JsonObject { ["cursor"] = c } }); return null; }
                return new JsonArray();
            });
        var outA = new JsonArray();
        foreach (var x in models)
        {
            if ((x.Str("model") ?? x.Str("id")) is not string id || x.Bool("hidden")) continue;
            outA.Add(new JsonObject { ["id"] = id, ["label"] = x.Str("displayName") ?? id, ["desc"] = x.Str("description") ?? "", ["default"] = x.Bool("isDefault") });
        }
        return outA;
    }
}
