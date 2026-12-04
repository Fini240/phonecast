using System.Text.Json.Nodes;

namespace PhoneCast;

/// `phonecast --agents-selftest [--start <dir>]`: drives AgentHub the way the phone does (AGENT_REQ JSON) and prints
/// every reply, so the Agents backend can be checked on a PC without a phone.
static class AgentSelfTest
{
    public static void Run(string[] args)
    {
        int pi = Array.IndexOf(args, "--parse");
        if (pi >= 0)
        {
            var st0 = AgentScreen.Parse(args[pi + 2], File.ReadAllText(args[pi + 1]));
            Console.WriteLine($"PARSE working={st0.Working} ready={st0.Ready} input={st0.InputVisible} draft=[{st0.Draft}] status={st0.Status} dialog={(st0.Dialog == null ? "none" : st0.Dialog.Title + " :: " + st0.Dialog.Detail.Replace("\n", " / ") + " :: " + string.Join(" / ", st0.Dialog.Options.Select(o => o.Label)) + " cursor=" + st0.Dialog.Cursor)}");
            return;
        }
        App.LogTap = s => Console.WriteLine("LOG " + Clip(s));
        var h = AgentHub.Shared;
        var events = new List<JsonObject>();
        h.Emit = o => { lock (events) events.Add(o); Console.WriteLine("EVENT " + Clip(o.ToJsonString())); };
        int n = 0;
        JsonObject Req(string m, JsonObject p = null, int waitMs = 60000)
        {
            var done = new ManualResetEventSlim();
            JsonObject r = null;
            h.Handle(new JsonObject { ["id"] = ++n, ["m"] = m, ["p"] = p ?? new JsonObject() }, x => { r = x; done.Set(); });
            done.Wait(waitMs);
            Console.WriteLine($"{m} -> {Clip(r?.ToJsonString() ?? "(no reply)")}");
            return r;
        }
        void Poll() { var d = new ManualResetEventSlim(); h.Kick(); Thread.Sleep(1500); }
        h.Start();
        h.PhoneConnected = true;
        Thread.Sleep(2500);
        Req("hello");
        var list = Req("list");
        var rows = list?.Obj("data")?.Arr("list")?.Objs().ToList() ?? new();
        Console.WriteLine($"LIST {rows.Count} chats: " + string.Join(" | ", rows.Take(8).Select(r => $"{r.Str("agent")} {r.Str("status")} {r.Str("title")}")));
        if (rows.FirstOrDefault() is JsonObject first)
        {
            Req("messages", new JsonObject { ["sid"] = first.Str("id"), ["limit"] = 20 });
            Req("changes", new JsonObject { ["sid"] = first.Str("id") });
            Req("files", new JsonObject { ["sid"] = first.Str("id"), ["path"] = "" });
        }
        Req("agents");
        Req("folders");
        int si = Array.IndexOf(args, "--start");
        if (si < 0 || si + 1 >= args.Length) return;
        var dir = args[si + 1];
        var st = Req("start", new JsonObject { ["agent"] = args.Contains("--codex") ? "codex" : "claude", ["cwd"] = dir, ["prompt"] = args.Contains("--noprompt") ? null : "Reply with exactly the word PINEAPPLE and nothing else." });
        var sid = st?.Obj("data")?.Str("sid");
        if (sid == null) return;
        Thread.Sleep(2000);
        Console.WriteLine($"PANES {h.Tmux.Panes().Count} sock={File.Exists(AgentTmux.Socket)} bin={AgentTmux.TmuxBin}");
        Console.WriteLine("RAW " + h.Tmux.Tmux(new[] { "list-panes", "-a", "-F", "#{@pc_id}|#{pane_id}" }, check: false));
        Req("watch", new JsonObject { ["sid"] = sid });
        for (int i = 0; i < 20; i++)
        {
            Thread.Sleep(1000);
            if (h.Asks.TryGetValue(sid, out var ask))
            {
                // only the folder-trust question; never a generic "Yes" (that could change the user's agent settings)
                bool trustQ = (ask.Str("title") ?? "").Contains("trust", StringComparison.OrdinalIgnoreCase) || (ask.Str("detail") ?? "").Contains("trust", StringComparison.OrdinalIgnoreCase);
                var yes = !trustQ ? null : ask.Arr("choices").Objs().FirstOrDefault(c => { var l = c.Str("label") ?? ""; return (l.Contains("trust", StringComparison.OrdinalIgnoreCase) || l.Contains("this folder", StringComparison.OrdinalIgnoreCase)) && !l.StartsWith("No"); });
                Console.WriteLine("ASK: " + ask.Str("title") + " -> answering " + yes?.Str("label"));
                if (yes != null) Req("approve", new JsonObject { ["sid"] = sid, ["ask"] = ask.Str("id"), ["choice"] = yes.Str("id") });
                break;
            }
        }
        string Status() => h.Latest.FirstOrDefault(s => s.Id == sid)?.Status ?? "?";
        for (int i = 0; i < 60 && !Seen("PINEAPPLE\""); i++) { Thread.Sleep(1000); if (i % 5 == 0) Console.WriteLine($"  t={i}s status={Status()}"); }
        Console.WriteLine("FIRST REPLY SEEN: " + Seen("PINEAPPLE\""));
        Thread.Sleep(3000);
        Req("send", new JsonObject { ["sid"] = sid, ["text"] = "Now reply with exactly the word MANGO." });
        for (int i = 0; i < 60 && !Seen("MANGO\""); i++) Thread.Sleep(1000);
        Console.WriteLine("SECOND REPLY SEEN: " + Seen("MANGO\""));
        Req("terminal", new JsonObject { ["sid"] = sid });
        Req("live", new JsonObject { ["sid"] = sid, ["lines"] = 10 });
        Req("send", new JsonObject { ["sid"] = sid, ["text"] = "Count slowly from 1 to 200, one number per line." });
        Thread.Sleep(4000);
        Console.WriteLine("status while counting: " + Status());
        Req("stop", new JsonObject { ["sid"] = sid });
        Poll();
        Console.WriteLine("status after stop: " + Status());
        if (args.Contains("--keep")) return;
        try { h.Tmux.Tmux(new[] { "kill-session", "-t", "pc-" + sid[2..] }); Console.WriteLine("killed test session"); } catch (Exception e) { Console.WriteLine(e.Message); }

        bool Seen(string w) { lock (events) return events.Any(e => e.Str("e") == "msgs" && e.ToJsonString().Contains(w)); }
    }

    static string Clip(string s) => s.Length > 600 ? s[..600] + "…" : s;
}
