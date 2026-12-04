using System.Diagnostics;
using System.Text;

namespace PhoneCast;

/// Managed agent terminals: claude/codex started from the phone (or from a shell with the integration) run in their own
/// session on a private tmux server, so phone input lands in the same live TUI a terminal here shows. tmux is the
/// registry: each session carries @pc_id, @pc_agent, @pc_native. Input rules (learned on the Mac): only type when the
/// prompt is visible and no dialog/spinner shows; interrupt = one Escape and only while working or a dialog blocks
/// (never Ctrl-C, which quits idle Claude); text goes in as a bracketed paste and is submitted with one Enter.
sealed class AgentTmux
{
    public static readonly string Home = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".phonecast", "agents");
    public static readonly string Socket = Path.Combine(Home, "tmux.sock");
    public static readonly string Conf = Path.Combine(Home, "tmux.conf");

    // the same file the Mac writes on remote hosts, so both see the same server settings
    public const string TmuxConf = "# PhoneCast private tmux server (only managed Claude Code / Codex sessions)\n" +
        "set -g status off\nset -s escape-time 10\nset -g history-limit 20000\nset -g focus-events on\nset -g window-size latest\n" +
        "set -g aggressive-resize on\nset -g remain-on-exit off\nset -g destroy-unattached off\nset -g exit-empty on\nset -g set-titles on\n" +
        "set -g set-titles-string \"#{session_name}\"\nset -g mouse on\n\n";

    public static readonly string TmuxBin = new[] { "/usr/bin/tmux", "/usr/local/bin/tmux" }.FirstOrDefault(File.Exists);

    public sealed record Pane(string Tag, string PaneId, string Session, bool Dead, int Pid, bool Attached, double Activity, string Agent, string NativeHint, string Cwd, double Created)
    {
        public string Id => "t:" + Tag;
    }

    public AgentTmux()
    {
        try
        {
            Directory.CreateDirectory(Home);
            File.SetUnixFileMode(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".phonecast"), UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            File.SetUnixFileMode(Home, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            if (!File.Exists(Conf) || File.ReadAllText(Conf) != TmuxConf) { File.WriteAllText(Conf, TmuxConf); File.SetUnixFileMode(Conf, UnixFileMode.UserRead | UnixFileMode.UserWrite); }
        }
        catch (Exception e) { App.Log("agents: " + e.Message); }
    }

    /// Never handed to a new agent: tmux/session markers of whoever started PhoneCast. An inherited
    /// CLAUDE_CODE_CHILD_SESSION turns Claude's transcript saving off.
    static readonly HashSet<string> EnvDeny = new() { "TMUX", "TMUX_PANE", "PHONECAST_AGENT_ID", "AGENTDECK_SESSION_ID", "CLAUDECODE",
        "CLAUDE_CODE_ENTRYPOINT", "CLAUDE_CODE_CHILD_SESSION", "CLAUDE_CODE_SSE_PORT", "CLAUDE_CODE_SESSION_ID", "CLAUDE_AGENT_SDK_VERSION",
        "CLAUDE_CODE_EXECPATH", "CLAUDE_CODE_MESSAGING_SOCKET", "CLAUDE_CODE_MESSAGING_TOKEN", "CLAUDE_CODE_SESSION_ATTENDED", "CLAUDE_EFFORT",
        "CLAUDE_PID", "CODEX_SANDBOX", "CODEX_THREAD_ID", "PHONECAST_SELFTEST", "PHONECAST_PANE" };

    public string Tmux(IEnumerable<string> args, string input = null, bool check = true)
    {
        if (TmuxBin == null) throw new AgentFail("tmux is not installed (sudo pacman -S tmux)");
        var env = Environment.GetEnvironmentVariables().Cast<System.Collections.DictionaryEntry>()
            .Where(e => !EnvDeny.Contains((string)e.Key)).ToDictionary(e => (string)e.Key, e => (string)e.Value);
        if (!(env.GetValueOrDefault("LC_ALL") ?? env.GetValueOrDefault("LC_CTYPE") ?? env.GetValueOrDefault("LANG") ?? "").Contains("UTF-8", StringComparison.OrdinalIgnoreCase)) env["LC_CTYPE"] = "C.UTF-8";
        var (st, outp) = Tool.Run(TmuxBin, new[] { "-S", Socket, "-f", Conf }.Concat(args), input, env, 10000);
        if (check && st != 0) throw new AgentFail($"tmux {args.FirstOrDefault()} failed");
        return outp;
    }

    /// tmux 3.8 prints control characters in formats as '_', so the fields are split on a printable marker.
    const string Sep = "~|pc|~";

    /// All tagged panes (one list-panes).
    public List<Pane> Panes()
    {
        var outL = new List<Pane>();
        if (!File.Exists(Socket)) return outL;
        var fmt = string.Join(Sep, "#{@pc_id}", "#{@agentdeck_id}", "#{pane_id}", "#{session_name}", "#{pane_dead}", "#{pane_pid}", "#{session_attached}",
            "#{window_activity}", "#{@pc_agent}", "#{@pc_native}", "#{pane_current_path}", "#{session_created}", "#{pane_start_command}");
        string text;
        try { text = Tmux(new[] { "list-panes", "-a", "-F", fmt }, check: false); } catch { return outL; }
        foreach (var line in text.Split('\n', StringSplitOptions.RemoveEmptyEntries))
        {
            var p = line.Split(Sep);
            if (p.Length < 13) continue;
            var tag = p[0] != "" ? p[0] : p[1];
            if (tag == "") continue;
            var agent = p[8] != "" ? p[8] : (p[12].Contains("codex") ? "codex" : "claude");
            outL.Add(new Pane(tag, p[2], p[3], p[4] == "1", int.TryParse(p[5], out var pid) ? pid : 0, !(p[6] == "" || p[6] == "0"),
                double.TryParse(p[7], out var a) ? a : 0, agent, p[9] == "" ? null : p[9], p[10], double.TryParse(p[11], out var c) ? c : 0));
        }
        return outL;
    }

    public Pane Get(string id)
    {
        var p = Panes().FirstOrDefault(x => x.Id == id) ?? throw new AgentFail("This terminal has ended.");
        if (p.Dead) throw new AgentFail("The agent in this terminal has exited.");
        return p;
    }

    public string Capture(Pane p, int history = 0)
    {
        var a = new List<string> { "capture-pane", "-p", "-e", "-J", "-t", p.PaneId };
        if (history > 0) { a.Add("-S"); a.Add("-" + history); }
        try { return Tmux(a); } catch { return ""; }
    }

    public AgentScreen.State Observe(Pane p)
    {
        var st = AgentScreen.Parse(p.Agent, Capture(p));
        if (p.Agent == "claude" && !st.Working && st.Dialog == null && Registry(p)?.Str("status") == "busy")
        {
            // Claude draws no spinner while streaming text; its own process registry says "busy"
            st.Working = true;
            st.Activity ??= "Responding";
        }
        return st;
    }

    readonly Dictionary<string, int> regPid = new();

    /// ~/.claude/sessions/<pid>.json of the Claude process in this pane.
    public System.Text.Json.Nodes.JsonObject Registry(Pane p)
    {
        lock (regPid)
        {
            if (regPid.TryGetValue(p.PaneId, out var pid) && ClaudeSource.Session(pid) is { } e) return e;
            foreach (var x in new[] { p.Pid }.Concat(Procs.Descendants(p.Pid)))
                if (ClaudeSource.Session(x) is { } e2) { regPid[p.PaneId] = x; return e2; }
        }
        return null;
    }

    readonly Dictionary<string, (double, string)> codexAssoc = new();

    /// The native chat id this pane shows right now (follows /clear, /new and resume pickers).
    public string NativeId(Pane p)
    {
        if (p.Agent == "claude") return Registry(p)?.Str("sessionId") ?? p.NativeHint;
        var now = Environment.TickCount64 / 1000.0;
        lock (codexAssoc)
        {
            if (codexAssoc.TryGetValue(p.Id, out var c) && now - c.Item1 < 20 && c.Item2 != null) return c.Item2;
            var t = CodexSource.Thread(new[] { p.Pid }.Concat(Procs.Descendants(p.Pid)));
            codexAssoc[p.Id] = (now, t ?? (codexAssoc.TryGetValue(p.Id, out var o) ? o.Item2 : null));
            return t ?? codexAssoc[p.Id].Item2 ?? p.NativeHint;
        }
    }

    void Keys(Pane p, params string[] ks) { foreach (var k in ks) Tmux(new[] { "send-keys", "-t", p.PaneId, k }); }

    AgentScreen.State Wait(Pane p, double timeout, Func<AgentScreen.State, bool> ok, int intervalMs = 200)
    {
        var end = DateTime.UtcNow.AddSeconds(timeout);
        var st = Observe(p);
        while (!ok(st))
        {
            if (DateTime.UtcNow > end) throw new AgentFail("The terminal didn't reach the expected state in time.");
            Thread.Sleep(intervalMs);
            st = Observe(Get(p.Id));
        }
        return st;
    }

    void Paste(Pane p, string text)
    {
        var buf = "pc-" + Random.Shared.Next();
        Tmux(new[] { "load-buffer", "-b", buf, "-" }, text);
        Tmux(new[] { "paste-buffer", "-p", "-r", "-d", "-b", buf, "-t", p.PaneId });
    }

    public static readonly HashSet<string> KnownAgents = new() { "claude", "codex" };
    public static readonly string[] OtherAgents = { "gemini", "opencode", "kimi" };

    public void Send(string id, string text)
    {
        if (string.IsNullOrWhiteSpace(text)) throw new AgentFail("The message is empty.");
        if (text.Any(c => (c < 32 && c != '\n' && c != '\t') || c == 0x7f)) throw new AgentFail("The message contains control characters.");
        var p = Get(id);
        if (!KnownAgents.Contains(p.Agent))
        {
            if (Observe(p).Working) { Keys(p, "Escape"); Thread.Sleep(800); }
            Paste(p, text);
            Thread.Sleep(300);
            Keys(p, "Enter");
            return;
        }
        var st = Observe(p);
        bool interrupted = false;
        if (st.Dialog != null) { Keys(p, "Escape"); interrupted = true; st = Wait(p, 15, s => s.Dialog == null); }
        if (st.Working)
        {
            Keys(p, "Escape"); interrupted = true;
            st = Wait(p, 15, s => !s.Working || s.Dialog != null);
            if (st.Dialog != null) throw new AgentFail("A new question appeared after interrupting. Check the chat.");
        }
        st = Wait(p, 20, s => s.Ready);
        if (!string.IsNullOrEmpty(st.Draft)) ClearDraft(p, interrupted ? null : st.Draft);
        Paste(p, text);
        var first = text.Split('\n').Select(l => l.Trim()).FirstOrDefault(l => l != "") ?? "";
        if (first.Length > 20) first = first[..20];
        try
        {
            Wait(p, 4, s => !string.IsNullOrEmpty(s.Draft) && (first == "" || s.Draft.Contains(first) || s.Draft.Contains("Pasted text") || s.Draft.Contains("[Pasted") || s.Draft.Contains("[Image")), 120);
        }
        catch (AgentFail) { throw new AgentFail("The text didn't appear in the prompt; nothing was sent."); }
        Keys(p, "Enter");
        try { Wait(p, 6, s => s.Working || s.Dialog != null || (s.Draft ?? "x") == ""); }
        catch (AgentFail) { throw new AgentFail("Pasted, but the terminal didn't confirm it was sent. Check the chat before sending again."); }
    }

    void ClearDraft(Pane p, string saved)
    {
        if (saved != null)
        {
            var u = Path.Combine(Home, "cleared-drafts.txt");
            var old = File.Exists(u) ? File.ReadAllText(u) : "";
            var all = old + $"--- {DateTime.Now} {p.Id}\n{(saved.Length > 8000 ? saved[..8000] : saved)}\n";
            try { File.WriteAllText(u, all.Length > 60000 ? all[^60000..] : all); } catch { }
        }
        for (int i = 0; i < 80; i++)
        {
            Keys(p, "C-u");
            if (string.IsNullOrEmpty(Observe(p).Draft)) return;
            Keys(p, "BSpace");
            if (string.IsNullOrEmpty(Observe(p).Draft)) return;
        }
        throw new AgentFail("Couldn't clear the unsent text in the terminal prompt.");
    }

    public void Stop(string id)
    {
        var p = Get(id);
        var st = Observe(p);
        if (!st.Working && st.Dialog == null) return;      // never send keys to an idle TUI
        Keys(p, "Escape");
        Wait(p, 15, s => !s.Working && s.Dialog == null);
    }

    static readonly Dictionary<string, string> KeyMap = new()
    {
        ["up"] = "Up", ["down"] = "Down", ["enter"] = "Enter", ["escape"] = "Escape", ["tab"] = "Tab", ["left"] = "Left", ["right"] = "Right", ["btab"] = "BTab",
        ["backspace"] = "BSpace", ["ctrl-c"] = "C-c", ["ctrl-d"] = "C-d", ["pgup"] = "PPage", ["pgdn"] = "NPage",
    };

    public void Key(string id, string k)
    {
        if (!KeyMap.TryGetValue(k, out var t)) throw new AgentFail("Unsupported key.");
        Keys(Get(id), t);
    }

    public void Approve(string id, string approval, string choice)
    {
        var p = Get(id);
        var d = Observe(p).Dialog;
        if (d == null || d.ApprovalId != approval) throw new AgentFail("This question is no longer shown in the terminal.");
        var target = d.Options.FirstOrDefault(o => d.ChoiceId(o) == choice) ?? throw new AgentFail("That choice isn't offered any more.");
        if (target.Number is int n && n >= 1 && n <= 9) Keys(p, n.ToString());
        else
        {
            bool done = false;
            for (int i = 0; i < d.Options.Count + 2; i++)
            {
                var cur = Observe(p).Dialog;
                if (cur == null || cur.Fingerprint != d.Fingerprint) throw new AgentFail("The question changed while selecting.");
                if (cur.Cursor is not int c) throw new AgentFail("Can't see the selection cursor.");
                if (c == target.Index) { Keys(p, "Enter"); done = true; break; }
                Keys(p, c < target.Index ? "Down" : "Up");
                Thread.Sleep(150);
            }
            if (!done) throw new AgentFail("Couldn't move the selection to that choice.");
        }
        try { Wait(p, 5, s => s.Dialog == null || s.Dialog.Fingerprint != d.Fingerprint); }
        catch (AgentFail)
        {
            // the choice may have ended the agent ("No, exit"): a gone pane still means it was answered
            try { Get(id); } catch (AgentFail) { return; }
            throw new AgentFail("The terminal didn't accept the choice.");
        }
    }

    /// Types literal text into the pane (live terminal), optionally followed by Enter.
    public void Type(string id, string text, bool enter)
    {
        var p = Get(id);
        if (text != "") Tmux(new[] { "send-keys", "-t", p.PaneId, "-l", "--", text });
        if (enter) Keys(p, "Enter");
    }

    /// The pane with colours (live terminal), last `lines` lines plus the cursor position.
    public System.Text.Json.Nodes.JsonObject LiveView(string id, int lines = 120)
    {
        var p = Get(id);
        var text = Tmux(new[] { "capture-pane", "-p", "-e", "-t", p.PaneId, "-S", "-" + lines });
        var cur = new System.Text.Json.Nodes.JsonArray();
        try { foreach (var x in Tmux(new[] { "display-message", "-p", "-t", p.PaneId, "#{cursor_x} #{cursor_y} #{pane_width} #{pane_height}" }).Split(' ')) if (int.TryParse(x.Trim(), out var v)) cur.Add(v); } catch { }
        return new() { ["ansi"] = AgentText.Redact(text), ["cursor"] = cur };
    }

    public string Preview(string id)
    {
        var p = Get(id);
        var lines = AgentScreen.StripAnsi(Capture(p, 200)).Split('\n').Select(l => l.TrimEnd()).ToList();
        while (lines.Count > 0 && lines[^1] == "") lines.RemoveAt(lines.Count - 1);
        var s = AgentText.Redact(string.Join("\n", lines));
        return s.Length > 24000 ? s[^24000..] : s;
    }

    // ---- starting

    public static string Binary(string agent)
    {
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        foreach (var c in new[] { $"{home}/.local/bin/{agent}", $"/usr/local/bin/{agent}", $"/usr/bin/{agent}" }) if (File.Exists(c)) return c;
        if (LoginEnv().TryGetValue("PATH", out var path))
            foreach (var dir in path.Split(':', StringSplitOptions.RemoveEmptyEntries))
                if (File.Exists(Path.Combine(dir, agent))) return Path.Combine(dir, agent);
        return null;
    }

    static Dictionary<string, string> envCache;

    /// The user's login-shell environment (PATH etc.) for sessions started from the phone.
    public static Dictionary<string, string> LoginEnv()
    {
        lock (typeof(AgentTmux))
        {
            if (envCache != null) return envCache;
            var env = Environment.GetEnvironmentVariables().Cast<System.Collections.DictionaryEntry>().ToDictionary(e => (string)e.Key, e => (string)e.Value);
            var shell = env.GetValueOrDefault("SHELL") ?? "/bin/sh";
            var (st, outp) = Tool.Run(shell, new[] { "-l", "-c", "env -0" }, timeoutMs: 8000);
            if (st == 0)
            {
                var parsed = new Dictionary<string, string>();
                foreach (var item in outp.Split('\0'))
                {
                    int eq = item.IndexOf('=');
                    if (eq > 0) parsed[item[..eq]] = item[(eq + 1)..];
                }
                if (parsed.ContainsKey("PATH")) foreach (var (k, v) in parsed) env[k] = v;
            }
            return envCache = env;
        }
    }

    /// Start a new chat (or resume a native one) in a fresh managed pane. Returns the pane id ("t:<tag>").
    public string Start(string agent, string cwd, string model, string prompt, string resume = null, bool fork = false)
    {
        if (!KnownAgents.Contains(agent) && !OtherAgents.Contains(agent)) throw new AgentFail("Unknown agent.");
        if (!Directory.Exists(cwd)) throw new AgentFail("That folder doesn't exist.");
        var bin = Binary(agent) ?? throw new AgentFail($"{agent} isn't installed.");
        if (!fork && resume != null && Panes().FirstOrDefault(x => !x.Dead && x.Agent == agent && NativeId(x) == resume) is Pane live) return live.Id;
        var argv = new List<string> { bin };
        string native = null;
        prompt = string.IsNullOrWhiteSpace(prompt) ? null : prompt.Trim();
        if (agent == "claude")
        {
            if (resume != null && fork) argv.AddRange(new[] { "--resume", resume, "--fork-session" });
            else if (resume != null) { argv.AddRange(new[] { "--resume", resume }); native = resume; }
            else { native = Guid.NewGuid().ToString(); argv.AddRange(new[] { "--session-id", native }); }
            if (model != null && model != "default") argv.AddRange(new[] { "--model", model });
            if (prompt != null) argv.AddRange(new[] { "--", prompt });
        }
        else if (agent != "codex")
        {
            if (model != null && agent == "gemini") argv.AddRange(new[] { "--model", model });
            if (prompt != null) argv.AddRange(agent == "gemini" ? new[] { "--prompt-interactive", prompt } : new[] { prompt });
        }
        else
        {
            if (resume != null) argv.Add(fork ? "fork" : "resume");
            if (model != null) argv.AddRange(new[] { "--model", model });
            if (resume != null) { argv.Add(resume); native = resume; }
            if (prompt != null) { if (resume == null) argv.Add("--"); argv.Add(prompt); }
        }
        var tag = Convert.ToHexString(System.Security.Cryptography.RandomNumberGenerator.GetBytes(6)).ToLowerInvariant();
        var env = new Dictionary<string, string>(LoginEnv());
        foreach (var k in EnvDeny) env.Remove(k);
        env["PHONECAST_AGENT_ID"] = tag;
        var envArgs = new List<string>();
        foreach (var (k, v) in env) if (!k.Contains('=') && !k.Contains('\n') && !(v ?? "").Contains('\n')) { envArgs.Add("-e"); envArgs.Add($"{k}={v}"); }
        var name = "pc-" + tag;
        var pid = Tmux(new[] { "new-session", "-d", "-s", name, "-x", "160", "-y", "48", "-c", cwd }.Concat(envArgs).Concat(new[] { "-P", "-F", "#{pane_id}", "--" }).Concat(argv));
        if (!pid.StartsWith('%')) throw new AgentFail("tmux didn't start the session.");
        var opts = new List<string> { "set-option", "-t", name, "@pc_id", tag, ";", "set-option", "-t", name, "@pc_agent", agent };
        if (native != null) opts.AddRange(new[] { ";", "set-option", "-t", name, "@pc_native", native });
        Tmux(opts);
        return "t:" + tag;
    }

    /// A terminal window attached to the pane ("Open in terminal").
    public void OpenInTerminal(string id)
    {
        var p = Get(id);
        var attach = new[] { TmuxBin, "-S", Socket, "-f", Conf, "attach-session", "-t", p.Session };
        Terminal.Open(attach, $"{p.Agent} · {Path.GetFileName(p.Cwd)}");
    }
}

/// Opens a terminal emulator running a command: $TERMINAL, then the common ones (kitty first: CachyOS/Hyprland default).
static class Terminal
{
    public static void Open(string[] cmd, string title)
    {
        var term = Environment.GetEnvironmentVariable("TERMINAL");
        var cands = new List<(string, Func<string[]>)>();
        string[] With(params string[] pre) => pre.Concat(cmd).ToArray();
        if (!string.IsNullOrEmpty(term)) cands.Add((term, () => With("-e")));
        cands.Add(("kitty", () => With("--title", title, "--")));
        cands.Add(("foot", () => With("--title", title)));
        cands.Add(("alacritty", () => With("--title", title, "-e")));
        cands.Add(("wezterm", () => With("start", "--")));
        cands.Add(("ghostty", () => With("-e")));
        cands.Add(("konsole", () => With("-e")));
        cands.Add(("gnome-terminal", () => With("--")));
        cands.Add(("xdg-terminal-exec", () => cmd));
        foreach (var (bin, args) in cands)
        {
            var full = bin.Contains('/') ? bin : new[] { "/usr/bin", "/usr/local/bin" }.Select(d => Path.Combine(d, bin)).FirstOrDefault(File.Exists);
            if (full == null || !File.Exists(full)) continue;
            var psi = new ProcessStartInfo(full) { UseShellExecute = false };
            foreach (var a in args()) psi.ArgumentList.Add(a);
            psi.Environment.Remove("TMUX");
            Process.Start(psi);
            return;
        }
        throw new AgentFail("No terminal app found (kitty, foot, alacritty, konsole…).");
    }
}

/// Terminal integration for fish and bash (the Mac does zsh): interactive `claude` / `codex` open in a PhoneCast-managed
/// tmux pane, so the phone sees and answers them. Bypass once with PHONECAST_AGENTS_OFF=1 or `command claude`.
static class AgentShell
{
    const string Begin = "# >>> phonecast agents >>>", End = "# <<< phonecast agents <<<";
    static string HomeDir => Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
    static string FishFile => Path.Combine(HomeDir, ".config", "fish", "conf.d", "phonecast-agents.fish");
    static string Bashrc => Path.Combine(HomeDir, ".bashrc");
    static string BashScript => Path.Combine(AgentTmux.Home, "shell.bash");

    public static bool Installed() => File.Exists(FishFile) || (File.Exists(Bashrc) && File.ReadAllText(Bashrc).Contains(Begin));

    const string Fish = """
# PhoneCast agents: interactive claude/codex run in a managed tmux pane PhoneCast shows on the phone.
# Written by PhoneCast (Settings → Agents); remove there or delete this file. Bypass once: PHONECAST_AGENTS_OFF=1 claude
status is-interactive; or exit
function __pc_agent --argument-names agent
    set -l rest $argv[2..-1]
    set -l bin (command -s $agent); or begin; echo "phonecast: $agent not found" >&2; return 127; end
    if set -q PHONECAST_AGENTS_OFF; or set -q PHONECAST_AGENT_ID; or set -q TMUX; or not isatty stdin; or not isatty stdout; or not command -q tmux
        command $agent $rest; return
    end
    for a in $rest
        switch $a
            case -p --print '--print=*' -v --version -h --help -V
                command $agent $rest; return
        end
    end
    set -l first ""
    for a in $rest
        if not string match -q -- '-*' $a; set first $a; break; end
    end
    if test -n "$first"; and not contains -- $first resume fork
        if test $agent = codex; or contains -- $first agents attach auth doctor mcp plugin plugins setup-token update upgrade config migrate-installer install logs
            command $agent $rest; return
        end
    end
    set -l tag (od -An -N6 -tx1 /dev/urandom | string replace -a ' ' '' | string trim)
    set -l d $HOME/.phonecast/agents
    set -l t tmux -S $d/tmux.sock -f $d/tmux.conf
    set -l native ""
    if test $agent = claude
        set -l has 0
        for a in $rest
            if contains -- $a --resume -r --session-id --continue -c; set has 1; end
        end
        if test $has = 0
            set native (cat /proc/sys/kernel/random/uuid)
            set rest --session-id $native $rest
        end
    end
    env -u TMUX $t new-session -d -s pc-$tag -x (tput cols) -y (tput lines) -e PHONECAST_AGENT_ID=$tag -c $PWD -- $bin $rest; or begin; command $agent $rest; return; end
    env -u TMUX $t set-option -t pc-$tag @pc_id $tag \; set-option -t pc-$tag @pc_agent $agent
    test -n "$native"; and env -u TMUX $t set-option -t pc-$tag @pc_native $native
    env -u TMUX $t attach-session -t pc-$tag
end
function claude --wraps claude; __pc_agent claude $argv; end
function codex --wraps codex; __pc_agent codex $argv; end
function pa --description 'PhoneCast: attach a managed agent terminal, or pa notify "title" "body"'
    set -l d $HOME/.phonecast/agents
    if test "$argv[1]" = notify
        mkdir -p $d/notify
        printf '%s\n%s\n%s' "$PHONECAST_AGENT_ID" "$argv[2]" "$argv[3]" > $d/notify/(date +%s%N).txt
        return
    end
    set -l t tmux -S $d/tmux.sock -f $d/tmux.conf
    set -l s ($t list-sessions -F '#{session_name}' 2>/dev/null)
    test (count $s) -eq 0; and begin; echo "No PhoneCast agent terminals."; return 1; end
    if test (count $s) -eq 1; env -u TMUX $t attach-session -t $s[1]; return; end
    for i in (seq (count $s)); echo "$i) $s[$i]"; end
    read -P 'Attach which? ' n; and env -u TMUX $t attach-session -t $s[$n]
end
""";

    const string Bash = """
# PhoneCast agents (bash): interactive claude/codex in a managed tmux pane. Written by PhoneCast; edits are overwritten.
__pc_agent() {
  local agent=$1; shift
  local bin; bin=$(type -P "$agent") || { echo "phonecast: $agent not found" >&2; return 127; }
  if [[ -n $PHONECAST_AGENTS_OFF || -n $PHONECAST_AGENT_ID || -n $TMUX || ! -t 0 || ! -t 1 ]] || ! type -P tmux >/dev/null; then "$bin" "$@"; return; fi
  local a; for a in "$@"; do case $a in -p|--print|--print=*|-v|--version|-h|--help|-V) "$bin" "$@"; return;; esac; done
  local first=""; for a in "$@"; do [[ $a != -* ]] && { first=$a; break; }; done
  if [[ -n $first && $first != resume && $first != fork ]]; then
    case $first in agents|attach|auth|doctor|mcp|plugin|plugins|setup-token|update|upgrade|config|migrate-installer|install|logs) "$bin" "$@"; return;; esac
    [[ $agent == codex ]] && { "$bin" "$@"; return; }
  fi
  local tag; tag=$(od -An -N6 -tx1 /dev/urandom | tr -d ' \n')
  local d=$HOME/.phonecast/agents native=""
  local t=(tmux -S "$d/tmux.sock" -f "$d/tmux.conf")
  local args=("$@")
  if [[ $agent == claude ]]; then
    local has=0; for a in "$@"; do case $a in --resume|-r|--session-id|--continue|-c) has=1;; esac; done
    [[ $has == 0 ]] && { native=$(cat /proc/sys/kernel/random/uuid); args=(--session-id "$native" "$@"); }
  fi
  TMUX= "${t[@]}" new-session -d -s "pc-$tag" -x "$(tput cols)" -y "$(tput lines)" -e "PHONECAST_AGENT_ID=$tag" -c "$PWD" -- "$bin" "${args[@]}" || { "$bin" "$@"; return; }
  TMUX= "${t[@]}" set-option -t "pc-$tag" @pc_id "$tag" \; set-option -t "pc-$tag" @pc_agent "$agent"
  [[ -n $native ]] && TMUX= "${t[@]}" set-option -t "pc-$tag" @pc_native "$native"
  TMUX= "${t[@]}" attach-session -t "pc-$tag"
}
claude() { __pc_agent claude "$@"; }
codex() { __pc_agent codex "$@"; }
""";

    public static void Install()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(FishFile));
        File.WriteAllText(FishFile, Fish);
        Directory.CreateDirectory(AgentTmux.Home);
        File.WriteAllText(BashScript, Bash);
        var rc = File.Exists(Bashrc) ? File.ReadAllText(Bashrc) : "";
        if (!rc.Contains(Begin))
        {
            var backup = Bashrc + ".pre-phonecast-agents";
            if (File.Exists(Bashrc) && !File.Exists(backup)) File.Copy(Bashrc, backup);
            rc += (rc == "" || rc.EndsWith('\n') ? "" : "\n") + $"\n{Begin}\n# Added by PhoneCast (Agents). Remove in PhoneCast → Settings, or delete this block.\n[[ $- == *i* && -r \"$HOME/.phonecast/agents/shell.bash\" ]] && source \"$HOME/.phonecast/agents/shell.bash\"\n{End}\n";
            File.WriteAllText(Bashrc, rc);
        }
    }

    public static void Uninstall()
    {
        try { File.Delete(FishFile); } catch { }
        if (!File.Exists(Bashrc)) return;
        var rc = File.ReadAllText(Bashrc);
        int a = rc.IndexOf(Begin, StringComparison.Ordinal), b = rc.IndexOf(End, StringComparison.Ordinal);
        if (a < 0 || b < a) return;
        int endAt = b + End.Length;
        if (endAt < rc.Length && rc[endAt] == '\n') endAt++;
        if (a > 0 && rc[a - 1] == '\n' && a > 1 && rc[a - 2] == '\n') a--;
        File.WriteAllText(Bashrc, rc[..a] + rc[endAt..]);
    }

    /// Keeps the scripts current when PhoneCast updates.
    public static void Refresh()
    {
        try
        {
            if (File.Exists(FishFile) && File.ReadAllText(FishFile) != Fish) File.WriteAllText(FishFile, Fish);
            if (File.Exists(BashScript) && File.ReadAllText(BashScript) != Bash) File.WriteAllText(BashScript, Bash);
        }
        catch { }
    }
}
