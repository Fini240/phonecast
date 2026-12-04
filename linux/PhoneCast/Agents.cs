using System.Text.Json.Nodes;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;

namespace PhoneCast;

/// Agents on this PC: the Claude Code / Codex chats the phone's Agents tab shows (AgentHub), here too. Pick a chat to
/// read it, answer its questions, send a message, stop it or open its terminal; start a new one in any folder.
sealed class AgentsSection : Section
{
    readonly RowList list = new() { CornerRadius = new CornerRadius(10, 0, 0, 10) };
    readonly BubbleList bubbles = new();
    readonly TextBox compose = Ui.Input(tr("Message to the agent"), multiline: true);
    readonly TextBlock title = Ui.Label("", Ui.H2), sub = Ui.Label("", Ui.Small, Ui.Sub);
    readonly StackPanel askBox = new() { Spacing = 6, Margin = new Thickness(14, 0, 14, 8) };
    readonly StackPanel actions = new() { Orientation = Orientation.Horizontal, Spacing = 6 };
    readonly DockPanel right = new() { Background = Ui.B(Ui.CardBg) };
    readonly Border rightHost = new() { Background = Ui.B(Ui.CardBg), CornerRadius = new CornerRadius(0, 10, 10, 0), BorderBrush = Ui.B(Ui.Line), BorderThickness = new Thickness(0, 1, 1, 1), ClipToBounds = true };
    readonly Grid split = new() { ColumnDefinitions = new ColumnDefinitions("320,1,*") };
    readonly Control pick, empty;
    readonly CheckBox history;
    string open;
    string openStamp;
    bool hooked;

    static AgentHub H => AgentHub.Shared;

    public AgentsSection()
    {
        history = Ui.Check(tr("Show history"), Settings.Bool("agentsHistory", false), on => { Settings.Set("agentsHistory", on); Refresh(); });
        Header(tr("Agents"), Ui.Button(tr("New chat"), NewChat, primary: true, glyph: Glyph.Add), history);
        AddHost();
        pick = Ui.Placeholder(Glyph.Agent, tr("Agents"), tr("Your Claude Code and Codex chats on this PC. Pick one to read it and reply; the phone's Agents tab shows the same chats."));
        empty = Ui.Placeholder(Glyph.Agent, tr("No agent chats yet"),
            tr("Start Claude Code or Codex here (New chat), or turn on the terminal integration in Settings so claude/codex typed in a terminal can be answered from the phone."),
            tr("New chat"), NewChat);

        var top = new StackPanel { Margin = new Thickness(14, 10, 14, 6), Spacing = 2, Children = { title, sub, actions } };
        actions.Margin = new Thickness(0, 6, 0, 0);
        var bottom = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto"), Margin = new Thickness(10) };
        compose.Height = 64;
        compose.KeyDown += (_, e) => { if (e.Key == Key.Enter && (e.KeyModifiers & KeyModifiers.Shift) == 0) { e.Handled = true; Send(); } };
        var send = Ui.Button(tr("Send"), Send, primary: true, glyph: Glyph.Send);
        send.VerticalAlignment = VerticalAlignment.Bottom;
        Grid.SetColumn(send, 1);
        bottom.Children.Add(compose); bottom.Children.Add(send);
        DockPanel.SetDock(top, Avalonia.Controls.Dock.Top); DockPanel.SetDock(askBox, Avalonia.Controls.Dock.Top); DockPanel.SetDock(bottom, Avalonia.Controls.Dock.Bottom);
        right.Children.Add(top); right.Children.Add(askBox); right.Children.Add(bottom); right.Children.Add(bubbles);
        rightHost.Child = pick;

        split.Children.Add(list);
        var splitter = new GridSplitter { Background = Ui.B(Ui.Line) };
        Grid.SetColumn(splitter, 1); split.Children.Add(splitter);
        Grid.SetColumn(rightHost, 2); split.Children.Add(rightHost);
        list.Picked += r => Open(((AgentSession)r.Tag).Id);
        list.Menu += r =>
        {
            var s = (AgentSession)r.Tag;
            var items = new List<(string, Action)>();
            if (s.Managed) items.Add((tr("Open in terminal"), () => Do(() => H.Tmux.OpenInTerminal(s.Id))));
            if (s.CanResume) items.Add((tr("Continue here"), () => Do(() => { var t = H.Resume(s.Id); Ui.Post(() => Open(t)); })));
            if (s.Cwd != null) items.Add((tr("Open the folder"), () => Ui.Shell(s.Cwd)));
            if (s.NativeId != null && !s.IsSubagent) items.Add((tr("Fork this chat"), () => Do(() => { var t = H.Tmux.Start(s.Agent, s.Cwd, null, null, s.NativeId, fork: true); Ui.Post(() => Open(t)); })));
            return Ui.Menu(items.ToArray());
        };
    }

    public override void Shown()
    {
        if (!hooked) { hooked = true; H.Changed += () => Ui.Post(Refresh); }
        H.Kick();
        Refresh();
    }

    static (string glyph, Color color, string text) Look(AgentSession s) => s.Status switch
    {
        "working" => (Glyph.Refresh, Ui.Accent, s.Stage ?? tr("Working")),
        "needs_input" => (Glyph.Warning, Ui.Orange, s.Stage ?? tr("Needs you")),
        "error" => (Glyph.Warning, Ui.Red, tr("Error")),
        "idle" or "completed" => (Glyph.Check, Ui.Green, tr("Ready")),
        "offline" => (Glyph.Doc, Ui.Sub, tr("History")),
        _ => (Glyph.Agent, Ui.Sub, s.Stage ?? tr("Running")),
    };

    void Refresh()
    {
        var all = H.Latest;
        bool hist = Settings.Bool("agentsHistory", false);
        var shown = all.Where(s => !s.IsSubagent && (hist || s.Live || s.Managed || s.Id == open)).ToList();
        var rows = new List<Row>();
        foreach (var s in shown)
        {
            var (g, c, text) = Look(s);
            var place = s.Cwd == null ? "" : " · " + Path.GetFileName(s.Cwd.TrimEnd('/'));
            rows.Add(new Row
            {
                Key = s.Id, Glyph = g, GlyphColor = c, Title = s.Title, Sub = $"{(s.Agent == "codex" ? "Codex" : "Claude")} · {text}{place}",
                Right = Ui.Ago(DateTimeOffset.FromUnixTimeMilliseconds((long)(s.UpdatedAt * 1000)).LocalDateTime), Bold = s.Status is "needs_input" or "working", Tag = s,
            });
        }
        list.SetRows(rows);
        if (rows.Count == 0) { Host.Content = empty; return; }
        Host.Content = split;
        if (open != null) ShowOpen();
    }

    void Open(string id)
    {
        open = id; openStamp = null;
        ShowOpen();
    }

    void ShowOpen()
    {
        var s = H.Latest.FirstOrDefault(x => x.Id == open);
        if (s == null) { rightHost.Child = pick; return; }
        rightHost.Child = right;
        title.Text = s.Title;
        var (_, c, text) = Look(s);
        sub.Text = $"{(s.Agent == "codex" ? "Codex" : "Claude Code")}{(s.Model != null ? " · " + s.Model : "")} · {text}{(s.Cwd != null ? " · " + s.Cwd : "")}";
        sub.Foreground = Ui.B(s.Status == "needs_input" ? Ui.Orange : Ui.Sub);

        actions.Children.Clear();
        if (s.Managed)
        {
            if (s.Status is "working" or "needs_input") actions.Children.Add(Ui.Button(tr("Stop"), () => Do(() => H.Tmux.Stop(s.Id)), glyph: Glyph.Cancel));
            actions.Children.Add(Ui.Button(tr("Open in terminal"), () => Do(() => H.Tmux.OpenInTerminal(s.Id)), glyph: Glyph.Keyboard));
            if (s.Agent == "claude") actions.Children.Add(Ui.Button(tr("Mode: {0}", s.Mode ?? "default"), () => Do(() => H.Tmux.Key(s.Id, "btab"))));
        }
        else if (s.CanResume) actions.Children.Add(Ui.Button(tr("Continue here"), () => Do(() => { var t = H.Resume(s.Id); Ui.Post(() => Open(t)); }), glyph: Glyph.Play));
        else if (s.Live) actions.Children.Add(Ui.Label(tr("Open in a terminal PhoneCast doesn't manage: read-only here."), Ui.Small, Ui.Sub));

        askBox.Children.Clear();
        if (H.Asks.TryGetValue(s.Id, out var ask))
        {
            var card = new StackPanel { Spacing = 6 };
            card.Children.Add(Ui.Label(ask.Str("title") ?? tr("The agent asks"), Ui.Body, null, 0, bold: true));
            if (ask.Str("detail") is { Length: > 0 } d)
                card.Children.Add(new ScrollViewer { MaxHeight = 160, Content = new SelectableTextBlock { Text = d, TextWrapping = TextWrapping.Wrap, FontSize = Ui.Small, Foreground = Ui.B(Ui.Sub) } });
            var choices = new WrapPanel();
            foreach (var ch in ask.Arr("choices").Objs())
            {
                var cid = ch.Str("id"); var aid = ask.Str("id");
                var b = Ui.Button(ch.Str("label") ?? cid, () => Do(() => H.Tmux.Approve(s.Id, aid, cid)));
                b.Margin = new Thickness(0, 0, 6, 6);
                choices.Children.Add(b);
            }
            card.Children.Add(choices);
            askBox.Children.Add(new Border { Background = Ui.B(Color.FromArgb(40, Ui.Orange.R, Ui.Orange.G, Ui.Orange.B)), CornerRadius = new CornerRadius(10), Padding = new Thickness(12), Child = card });
        }
        compose.IsEnabled = s.Managed || s.CanResume;

        var stamp = $"{s.Id}|{(s.Transcript != null ? FileStamp.Of(s.Transcript)?.Size : 0)}";
        if (stamp == openStamp) return;
        openStamp = stamp;
        var snap = s;
        ThreadPool.QueueUserWorkItem(_ =>
        {
            var msgs = H.Messages(snap, 150);
            var rows = msgs.Select(m => new JsonObject
            {
                ["date"] = (long)(m.Ts * 1000), ["mine"] = m.Role == "user",
                ["text"] = m.Role == "tool" ? "⚙ " + m.Text : m.Role == "system" ? "· " + m.Text + " ·" : m.Text,
            }).ToList();
            Ui.Post(() => { if (open == snap.Id) bubbles.SetMessages(rows); });
        });
    }

    void Send()
    {
        var s = H.Latest.FirstOrDefault(x => x.Id == open);
        var text = compose.Text?.Trim() ?? "";
        if (s == null || text == "") return;
        compose.Text = "";
        Do(() =>
        {
            var target = s.Id.StartsWith("t:") ? s.Id : H.Resume(s.Id);
            H.Tmux.Send(target, text);
            if (target != s.Id) Ui.Post(() => Open(target));
        }, onFail: () => Ui.Post(() => { if (string.IsNullOrEmpty(compose.Text)) compose.Text = text; }));
    }

    /// Runs an agent action off the UI thread; a failure shows as a dialog.
    static void Do(Action a, Action onFail = null) => ThreadPool.QueueUserWorkItem(_ =>
    {
        try { a(); }
        catch (Exception e)
        {
            onFail?.Invoke();
            var msg = e is AgentFail ? e.Message : e.ToString();
            Ui.Post(() => _ = Dialogs.Ask(tr("Agents"), msg, tr("OK")));
        }
        H.Kick();
    });

    async void NewChat()
    {
        var agents = new[] { "claude", "codex" }.Concat(AgentTmux.OtherAgents).Where(a => AgentTmux.Binary(a) != null).ToList();
        if (agents.Count == 0) { await Dialogs.Ask(tr("Agents"), tr("Neither Claude Code nor Codex is installed on this PC."), tr("OK")); return; }
        int agent = 0;
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var folders = H.Latest.Where(s => !s.IsSubagent && s.Cwd != null).Select(s => s.Cwd).Distinct().Take(25).ToList();
        if (!folders.Contains(home)) folders.Add(home);
        var folder = new AutoCompleteBox { ItemsSource = folders, Text = folders[0], FilterMode = AutoCompleteFilterMode.Contains, MinimumPrefixLength = 0, Width = 420 };
        var browse = Ui.Button(tr("Choose…"), async () =>
        {
            var top = TopLevel.GetTopLevel(this);
            if (top == null) return;
            var r = await top.StorageProvider.OpenFolderPickerAsync(new Avalonia.Platform.Storage.FolderPickerOpenOptions { Title = tr("Folder for the agent") });
            if (r.Count > 0 && r[0].Path is { IsAbsoluteUri: true, IsFile: true } pu) folder.Text = pu.LocalPath;
        });
        var prompt = Ui.Input(tr("First message (optional)"), multiline: true);
        prompt.Height = 90; prompt.Width = 420;
        bool worktree = false;
        var body = Ui.Column(
            Ui.Label(tr("Agent"), Ui.Small, Ui.Sub), Ui.Combo(agents.Select(a => a switch { "claude" => "Claude Code", "codex" => "Codex", _ => a }), 0, i => agent = i),
            Ui.Label(tr("Folder"), Ui.Small, Ui.Sub), Ui.Row(folder, browse),
            Ui.Check(tr("In its own git worktree (a new branch next to the project)"), false, on => worktree = on),
            Ui.Label(tr("Message"), Ui.Small, Ui.Sub), prompt);
        if (!await Dialogs.Ask(tr("New chat"), body, tr("Start"), tr("Cancel"))) return;
        var a = agents[agent]; var cwd = (folder.Text ?? "").Trim(); var pr = prompt.Text; var wt = worktree;
        if (cwd.StartsWith("~")) cwd = home + cwd[1..];
        Do(() =>
        {
            if (wt) cwd = AgentGit.Worktree(cwd);
            var id = H.Tmux.Start(a, cwd, null, pr);
            H.Kick();
            Thread.Sleep(1500);
            Ui.Post(() => Open(id));
        });
    }
}
