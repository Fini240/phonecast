using System.Text.Json.Nodes;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;

namespace PhoneCast;

/// Key/value rows inside a card (Battery 80 %, Heat cool, …).
sealed class KvTable : Grid
{
    readonly Dictionary<string, (TextBlock k, TextBlock v)> rows = new();
    public KvTable() { ColumnDefinitions = new ColumnDefinitions("Auto,*"); Margin = new Thickness(0, 2, 0, 6); }
    public void Set(string key, string value, Color? color = null)
    {
        if (!rows.TryGetValue(key, out var r))
        {
            r = (Ui.Label(tr(key), Ui.Body, Ui.Sub), Ui.Label("", Ui.Body));
            r.k.Margin = new Thickness(0, 2, 18, 2);
            rows[key] = r;
            RowDefinitions.Add(new RowDefinition(GridLength.Auto));
            SetRow(r.k, RowDefinitions.Count - 1); SetRow(r.v, RowDefinitions.Count - 1); SetColumn(r.v, 1);
            Children.Add(r.k); Children.Add(r.v);
        }
        r.v.Text = value ?? "—";
        r.v.Foreground = Ui.B(color ?? Ui.Text);
        r.k.IsVisible = r.v.IsVisible = value != null;
    }
}

// =====================================================================

sealed class OverviewSection : Section
{
    readonly WrapPanel flow = new() { Orientation = Orientation.Horizontal };
    readonly KvTable phone = new(), pc = new();
    readonly Border phoneCard, mediaCard, pcCard, devicesCard, webCard, awakeCard;
    readonly TextBlock webUrl = Ui.Label("", Ui.Body, null, 300), webSub = Ui.Label("", Ui.Small, Ui.Sub, 300), awakeText = Ui.Label("", Ui.Small, Ui.Sub, 280);
    readonly Button webOpen, ringBtn, mirrorBtn, playBtn;
    readonly TextBlock phoneTitle = Ui.Label("", Ui.H2);
    readonly CheckBox dnd;
    readonly Image art = new() { Width = 72, Height = 72, Margin = new Thickness(0, 0, 12, 0), Stretch = Stretch.Uniform };
    readonly TextBlock mediaTitle = Ui.Label("", Ui.Body, null, 260, bold: true), mediaSub = Ui.Label("", Ui.Small, Ui.Sub, 260);
    readonly RowList devices = new() { Compact = true, Width = 320 };
    bool updatingDnd;

    public OverviewSection()
    {
        Header(tr("Overview"));
        Children.Add(new ScrollViewer { Content = flow });

        StackPanel b;
        (phoneCard, b) = Ui.Card(null, null, 320);
        b.Children.Add(Ui.Row(Ui.Icon(Glyph.Phone, 18), phoneTitle));
        b.Children.Add(phone);
        mirrorBtn = Ui.Button(tr("Mirror"), () => S.Link.Mirror(), primary: true);
        ringBtn = Ui.Button(tr("Find phone"), () => S.Ring(!S.Ringing));
        b.Children.Add(Ui.Row(mirrorBtn, ringBtn));
        dnd = Ui.Check(tr("Do Not Disturb on the phone"), false, on => { if (!updatingDnd) S.SetPhoneDnd(on); });
        b.Children.Add(dnd);

        (mediaCard, b) = Ui.Card(tr("Now playing"), Glyph.Music);
        playBtn = Ui.Button("", () => S.MediaCmd("toggle"), glyph: Glyph.Play);
        var mediaText = Ui.Column(mediaTitle, mediaSub, Ui.Row(Ui.Button("", () => S.MediaCmd("prev"), glyph: Glyph.Prev), playBtn, Ui.Button("", () => S.MediaCmd("next"), glyph: Glyph.Next)));
        b.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Children = { art, mediaText } });

        (pcCard, b) = Ui.Card(Environment.MachineName, Glyph.Pc, 280);
        b.Children.Add(pc);

        (devicesCard, b) = Ui.Card(tr("Devices"), Glyph.Network);
        b.Children.Add(devices);
        b.Children.Add(Ui.Label(tr("Time to open a connection, every 5 s. Edit the list in Settings."), Ui.Small, Ui.Sub, 320));

        (webCard, b) = Ui.Card(tr("Website on the phone"), Glyph.Globe, 320);
        b.Children.Add(webUrl); b.Children.Add(webSub);
        webOpen = Ui.Button(tr("Open on PC"), () => S.OpenPhoneWeb(), primary: true);
        b.Children.Add(webOpen);

        (awakeCard, b) = Ui.Card(tr("Stay awake"), Glyph.Power, 320);
        b.Children.Add(awakeText);
        b.Children.Add(Ui.Row(
            Ui.Button(tr("1 h"), () => KeepAwake.Shared.Enable(60)), Ui.Button(tr("2 h"), () => KeepAwake.Shared.Enable(120)),
            Ui.Button(tr("8 h"), () => KeepAwake.Shared.Enable(480)),
            Ui.Button(tr("Until off"), () => KeepAwake.Shared.Enable(0)), Ui.Button(tr("Off"), () => KeepAwake.Shared.Disable(null))));

        foreach (var c in new[] { phoneCard, webCard, mediaCard, pcCard, awakeCard, devicesCard }) flow.Children.Add(c);
        Refresh2();
    }

    public override void Shown() => Refresh2();
    public override void Changed(string what) { if (what is "status" or "media" or "pc" or "devices" or "settings") Refresh2(); }

    static readonly string[] Thermal = { "cool", "light", "moderate", "severe", "critical", "emergency", "shutdown" };

    void Refresh2()
    {
        var st = S.Status;
        phoneTitle.Text = S.Connected ? S.PhoneName : tr("Phone not connected");
        if (S.Connected)
        {
            phone.Set("Battery", (int?)st["battery"] is int bt ? $"{bt} %" + (((bool?)st["charging"] ?? false) ? tr(" · charging") : "") : null,
                (int?)st["battery"] is int b2 && b2 <= 15 ? Ui.Red : null);
            phone.Set("Charging", Store.ChargeText(st));
            phone.Set("Battery temperature", st["batteryTemp"] is JsonNode t ? $"{(double)t:0.0} °C" : null, st["batteryTemp"] is JsonNode t2 && (double)t2 >= 42 ? Ui.Orange : null);
            int th = (int?)st["thermal"] ?? -1;
            phone.Set("Heat", th >= 0 ? tr(Thermal[Math.Clamp(th, 0, 6)]) : null, th >= 3 ? Ui.Red : th >= 2 ? Ui.Orange : null);
            var net = (string)st["net"];
            phone.Set("Network", net == null ? null : net + ((int?)st["rssi"] is int rs ? $" ({rs} dBm)" : ""));
            phone.Set("Free storage", st["freeGB"] is JsonNode f ? $"{(double)f:0.0} GB" : null);
            phone.Set("Link", S.Rtt >= 0 ? $"{S.Rtt:0} ms" : tr("connected"));
        }
        else
        {
            foreach (var k in new[] { "Battery", "Charging", "Battery temperature", "Heat", "Network", "Free storage" }) phone.Set(k, null);
            phone.Set("Link", S.LinkState);
        }
        mirrorBtn.IsEnabled = ringBtn.IsEnabled = dnd.IsEnabled = S.Connected;
        mirrorBtn.Content = S.Link?.MirrorConnected == true ? tr("Show mirror") : tr("Mirror");
        ringBtn.Content = S.Ringing ? tr("Stop ringing") : tr("Find phone");
        updatingDnd = true; dnd.IsChecked = S.PhoneDnd; updatingDnd = false;

        mediaCard.IsVisible = S.Media != null;
        if (S.Media is JsonObject m)
        {
            mediaTitle.Text = (string)m["title"];
            mediaSub.Text = string.Join(" · ", new[] { (string)m["artist"], (string)m["app"] }.Where(x => !string.IsNullOrEmpty(x)));
            art.Source = S.Art?.Av; art.IsVisible = S.Art?.Av != null;
            playBtn.Content = Ui.Icon(((bool?)m["playing"] ?? false) ? Glyph.Pause : Glyph.Play, 18, Ui.Text);
        }

        if (S.Pc is PcStats.Sample p)
        {
            pc.Set("Battery", p.Battery is int pb ? $"{pb} %" + (p.Charging ? tr(" · on power") : "") : tr("none (on power)"));
            pc.Set("CPU", p.Cpu is int c ? $"{c} %" : null, p.Cpu >= 90 ? Ui.Orange : null);
            pc.Set("Memory", p.Mem is int mm ? $"{mm} %" : null, p.Mem >= 90 ? Ui.Orange : null);
            pc.Set("Uptime", p.Uptime);
        }

        if (S.PhoneWeb is Store.PhoneWebInfo w)
        {
            webUrl.Text = w.Short.Length > 70 ? w.Short[..70] + "…" : w.Short;
            webSub.Text = w.Front ? tr("Open on the phone now · {0}", w.App) : $"{w.App} · {Ui.Ago(w.At)}";
            webOpen.IsVisible = true;
        }
        else
        {
            webUrl.Text = !S.Connected ? tr("Phone not connected") : S.PhoneControl ? tr("No website open on the phone right now")
                : tr("Allow “Mouse & keyboard” on the phone to see its open website");
            webSub.Text = tr("Ctrl+Shift+O opens it here");
            webOpen.IsVisible = false;
        }
        var ka = KeepAwake.Shared;
        awakeText.Text = ka.On ? tr("On · {0}", ka.Summary) : tr("Off. While on, this PC doesn't sleep (a laptop not even with the lid closed), so the phone can reach it.");
        awakeText.Foreground = Ui.B(ka.On ? Ui.Orange : Ui.Sub);

        devicesCard.IsVisible = S.Devices.Count > 0;
        devices.SetRows(S.Devices.Select(d => new Row
        {
            Key = d.name, Title = d.name, Glyph = Glyph.Network, GlyphColor = d.ms != null ? Ui.Green : Ui.Sub,
            Right = d.ms is double ms ? $"{ms:0} ms" : tr("offline"), RightColor = d.ms != null ? Ui.Green : Ui.Sub,
        }));
        devices.Height = Math.Max(1, S.Devices.Count) * 40 + 4;
    }
}

// =====================================================================

sealed class MirrorSection : Section
{
    public MirrorSection() { AddHost(); }
    public override void Shown() => Build();
    public override void Changed(string what) { if (what is "status" or "recording" or "pc") Build(); }

    void Build()
    {
        if (!S.Connected) { Host.Content = StateFor("mirror", "Mirror", ""); return; }
        bool up = S.Link.MirrorConnected;
        var title = up ? tr("The mirror is open") : S.PhoneCasting ? tr("The phone is sharing its screen") : tr("Mirror the phone");
        var text = up
            ? tr("Click or drag to touch, the wheel scrolls, right-click is Back. Ctrl+E edits the key map, Ctrl+G is mouse aiming, Ctrl+Shift+R records.")
            : tr("Shows the phone's screen in its own window, with sound. Control it with the mouse, keyboard or a game controller. The phone asks once to share its screen.");
        if (S.GamepadName != null) text += "\n\n" + tr("Controller: {0}", S.GamepadName);
        var ph = Ui.Placeholder(Glyph.Mirror, title, text, up ? tr("Show mirror") : tr("Mirror"), () => S.Link.Mirror());
        if (!up) { Host.Content = ph; return; }
        var dock = new DockPanel();
        var bar = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right };
        bar.Children.Add(Ui.Button(S.Link.Recording ? tr("Stop recording") : tr("Record the mirror"), () => S.Link.ToggleRecording(), primary: S.Link.Recording));
        bar.Children.Add(Ui.Button(tr("Open recordings"), () => Ui.Shell(Recorder.Folder)));
        DockPanel.SetDock(bar, Avalonia.Controls.Dock.Bottom);
        dock.Children.Add(bar);
        dock.Children.Add(ph);
        Host.Content = dock;
    }
}

// =====================================================================

sealed class NotificationsSection : Section
{
    readonly RowList list = new();
    readonly CheckBox mute;
    readonly TextBlock quiet = Ui.Label("", Ui.Small, Ui.Orange);
    readonly Border detail;
    readonly StackPanel detailBody;
    Store.Notif shown;
    bool setting;

    public NotificationsSection()
    {
        mute = Ui.Check(tr("Mute all"), S.MuteAll, on => { if (!setting) S.MuteAll = on; });
        mute.Margin = new Thickness(0, 0, 12, 0);
        quiet.Margin = new Thickness(0, 0, 12, 0);
        Header(tr("Notifications"), quiet, mute, Ui.Button(tr("Clear all"), () => S.ClearAll()));
        (detail, detailBody) = Ui.Card();
        detail.Margin = new Thickness(0, 10, 0, 0);
        detail.IsVisible = false;
        Bottom(detail);
        AddHost();
        list.Picked += ShowDetail2;
        list.Activated += ShowDetail2;
        list.Menu += r => MenuFor((Store.Notif)r.Tag);
        Refresh2();
    }

    void ShowDetail2(Row r) => ShowDetail((Store.Notif)r.Tag);

    public override void Shown() => Refresh2();
    public override void Changed(string what) { if (what is "notifications" or "status" or "settings") Refresh2(); }

    void Refresh2()
    {
        setting = true; mute.IsChecked = S.MuteAll; setting = false;
        quiet.Text = S.MuteAll ? "" : S.FollowPhoneDnd && S.PhoneDnd ? tr("Do Not Disturb") : S.QuietNow ? tr("Quiet hours") : "";
        if (S.Notifs.Count == 0)
        {
            Host.Content = S.Connected
                ? Ui.Placeholder(Glyph.Bell, tr("No notifications"), tr("New notifications from the phone show up here and as banners. Allow notification access in the PhoneCast app on the phone."))
                : StateFor("notifications", "notifications", "notification access");
            detail.IsVisible = false;
            return;
        }
        var muted = S.MutedApps;
        list.SetRows(S.Notifs.Select(n => new Row
        {
            Key = n.Key, Icon = S.Icons.GetValueOrDefault(n.Pkg), Glyph = Glyph.Bell, Title = $"{n.App} · {n.Title}", Sub = n.Text,
            Right = Ui.Ago(n.When) + (muted.Contains(n.Pkg) ? " 🔕" : ""), Tag = n,
        }));
        Host.Content = list;
        if (detail.IsVisible && shown != null && !S.Notifs.Contains(shown)) detail.IsVisible = false;
    }

    void ShowDetail(Store.Notif n)
    {
        shown = n;
        detailBody.Children.Clear();
        detailBody.Children.Add(Ui.Label($"{n.App} · {n.When:t}", Ui.Small, Ui.Sub));
        detailBody.Children.Add(Ui.Label(n.Title, Ui.Body, null, 900, bold: true));
        detailBody.Children.Add(new SelectableTextBlock { Text = n.Text, TextWrapping = TextWrapping.Wrap, FontSize = Ui.Body, Foreground = Ui.B(Ui.Text), MaxHeight = 220 });
        var row = Ui.Row();
        if (n.CanReply)
        {
            var box = Ui.Input(tr("Reply…"));
            box.Width = 320;
            void Send() { if ((box.Text ?? "").Trim() == "") return; S.ReplyTo(n, box.Text.Trim()); box.Text = ""; Banners.Info(tr("Reply sent"), n.Title); }
            box.KeyDown += (_, e) => { if (e.Key == Key.Enter) { e.Handled = true; Send(); } };
            row.Children.Add(box);
            row.Children.Add(Ui.Button(tr("Send"), Send, primary: true));
            Avalonia.Threading.Dispatcher.UIThread.Post(() => box.Focus());
        }
        row.Children.Add(Ui.Button(tr("Open on phone"), () => S.Open(n)));
        row.Children.Add(Ui.Button(tr("Clear"), () => { S.Dismiss(n); detail.IsVisible = false; }));
        detailBody.Children.Add(row);
        detail.IsVisible = true;
    }

    ContextMenu MenuFor(Store.Notif n)
    {
        bool muted = S.MutedApps.Contains(n.Pkg);
        var items = new List<(string, Action)>();
        if (n.CanReply) items.Add((tr("Reply…"), () => ShowDetail(n)));
        items.Add((tr("Open on phone"), () => S.Open(n)));
        items.Add((tr("Clear"), () => S.Dismiss(n)));
        items.Add(("-", null));
        items.Add((muted ? tr("Show banners from {0}", n.App) : tr("No banners from {0}", n.App), () => { S.SetAppMuted(n.Pkg, !muted); Refresh2(); }));
        items.Add((tr("Copy text"), () => PcClip.Set(n.Title + "\n" + n.Text)));
        return Ui.Menu(items.ToArray());
    }
}

/// The desktop clipboard from the UI (wl-copy; ClipboardSync recognises its own copies).
static class PcClip
{
    public static void Set(string text) { try { ClipboardSync.FromPhone(text); } catch { } }
}

// =====================================================================

sealed class MessagesSection : Section
{
    readonly RowList threads = new() { CornerRadius = new CornerRadius(10, 0, 0, 10) };
    readonly BubbleList bubbles = new();
    readonly TextBox compose = Ui.Input(tr("Text message"), multiline: true);
    readonly TextBlock convTitle = Ui.Label("", Ui.H2), convSub = Ui.Label("", Ui.Small, Ui.Sub);
    readonly Grid split = new() { ColumnDefinitions = new ColumnDefinitions("300,1,*") };
    readonly DockPanel right = new() { Background = Ui.B(Ui.CardBg) };
    readonly Border rightHost = new() { Background = Ui.B(Ui.CardBg), CornerRadius = new CornerRadius(0, 10, 10, 0), BorderBrush = Ui.B(Ui.Line), BorderThickness = new Thickness(0, 1, 1, 1), ClipToBounds = true };
    readonly Control pick;
    long? open;
    string openAddress;
    static string pendingTo;

    /// Open Messages with a new message to [number] (from Contacts or Calls).
    public static void ComposeTo(string number) { pendingTo = number; MainForm.Open("messages"); }

    public MessagesSection()
    {
        Header(tr("Messages"), Ui.Button(tr("New message"), () => NewMessage(null), primary: true), Ui.Button(tr("Refresh"), () => S.LoadThreads()));
        AddHost();
        pick = Ui.Placeholder(Glyph.Message, tr("Messages"), tr("SMS from the phone. Pick a conversation or start a new one.\nChats in WhatsApp, Signal or RCS are answered from Notifications."));

        var top = new StackPanel { Margin = new Thickness(14, 10, 14, 8), Children = { convTitle, convSub } };
        var bottom = new Grid { ColumnDefinitions = new ColumnDefinitions("*,Auto"), Margin = new Thickness(10) };
        compose.Height = 60;
        compose.KeyDown += (_, e) => { if (e.Key == Key.Enter && (e.KeyModifiers & KeyModifiers.Shift) == 0) { e.Handled = true; Send(); } };
        var send = Ui.Button(tr("Send"), Send, primary: true);
        send.VerticalAlignment = VerticalAlignment.Bottom;
        Grid.SetColumn(send, 1);
        bottom.Children.Add(compose); bottom.Children.Add(send);
        bubbles.PictureClick += o => S.Link.FetchFile("photo.get", new JsonObject { ["uri"] = (string)o["image"] }, false, Ui.Shell);
        DockPanel.SetDock(top, Avalonia.Controls.Dock.Top); DockPanel.SetDock(bottom, Avalonia.Controls.Dock.Bottom);
        right.Children.Add(top); right.Children.Add(bottom); right.Children.Add(bubbles);
        rightHost.Child = pick;

        split.Children.Add(threads);
        var splitter = new GridSplitter { Background = Ui.B(Ui.Line) };
        Grid.SetColumn(splitter, 1); split.Children.Add(splitter);
        Grid.SetColumn(rightHost, 2); split.Children.Add(rightHost);

        threads.Picked += r => OpenThread((JsonObject)r.Tag);
        threads.Menu += r =>
        {
            var o = (JsonObject)r.Tag;
            return Ui.Menu((tr("Call"), () => S.Dial((string)o["address"])), (tr("Copy number"), () => PcClip.Set((string)o["address"])));
        };
    }

    public override void Shown()
    {
        Refresh2();
        if (S.Connected && S.Threads.Count == 0) S.LoadThreads();
        if (pendingTo != null) { var to = pendingTo; pendingTo = null; Avalonia.Threading.Dispatcher.UIThread.Post(() => NewMessage(to)); }
    }

    public override void Changed(string what)
    {
        if (what is "messages" or "status" or "contacts") Refresh2();
        if (what == "thread" && open is long id && S.Messages.TryGetValue(id, out var list)) bubbles.SetMessages(list);
    }

    void Refresh2()
    {
        var state = S.Threads.Count == 0 ? StateFor("messages", "messages", "SMS") : null;
        if (state == null && S.Threads.Count == 0)
            state = S.Loading.Contains("messages") ? Ui.Placeholder(Glyph.Message, tr("Loading…"), "") : Ui.Placeholder(Glyph.Message, tr("No messages"), tr("SMS conversations on the phone show up here."), tr("New message"), () => NewMessage(null));
        if (state != null) { Host.Content = state; return; }
        Host.Content = split;
        threads.SetRows(S.Threads.Select(t =>
        {
            var name = (string)t["name"];
            var addr = (string)t["address"] ?? "";
            int unread = (int?)t["unread"] ?? 0;
            return new Row
            {
                Key = ((long?)t["thread"] ?? 0).ToString(), Glyph = Glyph.Contact, Title = string.IsNullOrEmpty(name) ? addr : name,
                Sub = (((bool?)t["mine"] ?? false) ? tr("You: ") : "") + (string)t["snippet"], Right = Ui.Ago(Ui.FromMs((long?)t["date"] ?? 0)),
                Badge = unread, Bold = unread > 0, Tag = t,
            };
        }));
    }

    void OpenThread(JsonObject t)
    {
        long id = (long?)t["thread"] ?? 0;
        open = id;
        openAddress = (string)t["address"];
        var name = (string)t["name"];
        convTitle.Text = string.IsNullOrEmpty(name) ? openAddress : name;
        convSub.Text = string.IsNullOrEmpty(name) ? "" : openAddress;
        rightHost.Child = right;
        bubbles.SetMessages(S.Messages.GetValueOrDefault(id));
        S.LoadThread(id);
        compose.Focus();
    }

    void Send()
    {
        var text = (compose.Text ?? "").Trim();
        if (text == "" || openAddress == null) return;
        S.SendSms(openAddress, text, open);
        compose.Text = "";
    }

    async void NewMessage(string to)
    {
        if (S.Contacts.Count == 0) S.LoadContacts();
        var map = new Dictionary<string, string>();
        foreach (var c in S.Contacts)
            if (c["numbers"] is JsonArray nums)
                foreach (var n in nums.OfType<JsonObject>())
                    map.TryAdd($"{(string)c["name"]} ({(string)n["n"]})", (string)n["n"]);
        var toBox = new AutoCompleteBox { ItemsSource = map.Keys.ToList(), Text = to ?? "", Width = 400, FilterMode = AutoCompleteFilterMode.ContainsOrdinal, Watermark = tr("To (number or contact)") };
        var text = Ui.Input(tr("Message"), multiline: true);
        text.Width = 400; text.Height = 110;
        var body = Ui.Column(Ui.Label(tr("To (number or contact)")), toBox, Ui.Label(tr("Message")), text);
        if (!await Dialogs.Ask(tr("New message"), body, tr("Send"))) return;
        var number = map.GetValueOrDefault((toBox.Text ?? "").Trim()) ?? (toBox.Text ?? "").Trim();
        if (number == "" || (text.Text ?? "").Trim() == "") return;
        S.SendSms(number, text.Text.Trim(), null);
        Banners.Info(tr("Message sent"), number);
    }
}

// =====================================================================

sealed class CallsSection : Section
{
    readonly RowList list = new();
    readonly Border current;
    readonly StackPanel currentBody;
    readonly TextBox dial = Ui.Input(tr("Number"));

    public CallsSection()
    {
        dial.Width = 180;
        dial.KeyDown += (_, e) => { if (e.Key == Key.Enter) { e.Handled = true; Dial(); } };
        Header(tr("Calls"), dial, Ui.Button(tr("Call"), Dial, primary: true), Ui.Button(tr("Refresh"), () => S.LoadCalls()));
        (current, currentBody) = Ui.Card(tr("Current call"), Glyph.Phone);
        current.IsVisible = false;
        DockPanel.SetDock(current, Avalonia.Controls.Dock.Top);
        Children.Add(current);
        AddHost();
        list.Activated += r => S.Dial((string)((JsonObject)r.Tag)["number"]);
        list.Menu += r =>
        {
            var num = (string)((JsonObject)r.Tag)["number"];
            return Ui.Menu((tr("Call {0}", num), () => S.Dial(num)), (tr("Send a message"), () => MessagesSection.ComposeTo(num)), (tr("Copy number"), () => PcClip.Set(num)));
        };
    }

    void Dial()
    {
        var n = (dial.Text ?? "").Trim();
        if (n == "") return;
        S.Dial(n);
        dial.Text = "";
    }

    public override void Shown() { Refresh2(); if (S.Connected && S.Calls.Count == 0) S.LoadCalls(); }
    public override void Changed(string what) { if (what is "calls" or "status" or "call") Refresh2(); }

    void Refresh2()
    {
        current.IsVisible = S.Call != null;
        if (S.Call is Dictionary<string, string> c)
        {
            while (currentBody.Children.Count > 1) currentBody.Children.RemoveAt(1);
            var who = c.GetValueOrDefault("name") is string nm && nm != "" ? nm : c.GetValueOrDefault("number") ?? tr("Unknown");
            bool ringing = c.GetValueOrDefault("state") == "ringing";
            currentBody.Children.Add(Ui.Label(ringing ? tr("{0} is calling", who) : tr("On a call with {0}", who), Ui.Body, bold: true));
            var row = Ui.Row();
            if (ringing) { var a = Ui.Button(tr("Answer"), () => S.Answer()); a.Background = Ui.B(Ui.Green); a.Foreground = Brushes.White; row.Children.Add(a); }
            var d = Ui.Button(ringing ? tr("Decline") : tr("End"), () => S.HangUp()); d.Background = Ui.B(Ui.Red); d.Foreground = Brushes.White;
            row.Children.Add(d);
            currentBody.Children.Add(row);
            currentBody.Children.Add(Ui.Label(tr("Calls are placed and answered on the phone; talk with the phone or its headset."), Ui.Small, Ui.Sub));
        }
        var state = S.Calls.Count == 0 ? StateFor("calls", "calls", "the call log") : null;
        if (state == null && S.Calls.Count == 0) state = Ui.Placeholder(Glyph.Phone, S.Loading.Contains("calls") ? tr("Loading…") : tr("No calls"), "");
        if (state != null) { Host.Content = state; return; }
        list.SetRows(S.Calls.Select((o, i) =>
        {
            var type = (string)o["type"];
            var name = (string)o["name"];
            var num = (string)o["number"] ?? "";
            long dur = (long?)o["duration"] ?? 0;
            var (glyph, color, label) = type switch
            {
                "in" => (Glyph.CallIn, Ui.Green, tr("Incoming")),
                "out" => (Glyph.CallOut, Ui.Accent, tr("Outgoing")),
                "missed" => (Glyph.CallMissed, Ui.Red, tr("Missed")),
                "rejected" => (Glyph.CallEnd, Ui.Orange, tr("Declined")),
                _ => (Glyph.Phone, Ui.Sub, tr("Call")),
            };
            return new Row
            {
                Key = i + num, Glyph = glyph, GlyphColor = color, Title = string.IsNullOrEmpty(name) ? num : name,
                Sub = label + (dur > 0 ? $" · {dur / 60}:{dur % 60:00}" : "") + (string.IsNullOrEmpty(name) ? "" : " · " + num),
                Right = Ui.Ago(Ui.FromMs((long?)o["date"] ?? 0)), RightColor = type == "missed" ? Ui.Red : null, Tag = o,
            };
        }));
        Host.Content = list;
    }
}
