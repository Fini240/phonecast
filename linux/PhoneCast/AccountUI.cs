using Avalonia;
using Avalonia.Controls;
using Avalonia.Layout;
using Avalonia.Threading;

namespace PhoneCast;

/// The PhoneCast account window: sign in, see your devices, pair a phone through the account.
sealed class AccountUI : Window
{
    static AccountUI instance;

    /// Opens (or focuses) the account window. UI thread.
    public static void Open()
    {
        if (instance != null) { instance.Activate(); return; }
        instance = new AccountUI();
        instance.Show();
    }

    readonly StackPanel root = new() { Margin = new Thickness(20), Spacing = 4, MinWidth = 440, MaxWidth = 560 };
    readonly DispatcherTimer timer = new() { Interval = TimeSpan.FromSeconds(5) };
    AccountClient.Listing last;
    CancellationTokenSource signIn;
    string signCode, status = "";
    bool refreshing, asking, closed;

    AccountUI()
    {
        Title = "PhoneCast account";
        SizeToContent = SizeToContent.WidthAndHeight; CanResize = false;
        Background = Ui.B(Ui.CardBg);
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        Tray.SetFormIcon(this);
        Content = root;
        timer.Tick += (_, _) => _ = Refresh();
        Opened += (_, _) => { if (AccountClient.SignedIn) { timer.Start(); _ = Refresh(); } };
        Closed += (_, _) => { closed = true; timer.Stop(); signIn?.Cancel(); AccountClient.Changed -= OnChanged; instance = null; };
        AccountClient.Changed += OnChanged;
        Build();
    }

    void OnChanged() => Ui.Post(() => { if (closed) return; last = null; if (AccountClient.SignedIn) { timer.Start(); _ = Refresh(); } else timer.Stop(); Build(); });

    void Say(string s) { status = s; Build(); }

    async Task Refresh()
    {
        if (refreshing || asking || closed || !AccountClient.SignedIn) return;
        refreshing = true;
        var me = AccountClient.MyId;
        try
        {
            var l = await AccountClient.ListAsync();
            if (closed || l == null || me != AccountClient.MyId) return;
            last = l; if (status.StartsWith("Could not")) status = "";
            Build();
            foreach (var a in await AccountClient.CheckAnswersAsync(l)) await Confirm(a);
        }
        catch (Exception e) { if (!closed && AccountClient.SignedIn) Say(AccountClient.Friendly(e)); }
        finally { refreshing = false; }
    }

    async Task Confirm(AccountClient.PairAnswer a)
    {
        asking = true;
        bool ok;
        try
        {
            ok = await Dialogs.Ask(tr("Pair phone"), string.Format(tr("{0} answered. Does it show the code {1}? Only continue if the codes match exactly."), a.Phone.Name, a.Code), tr("Codes match"), tr("Cancel"));
        }
        finally { asking = false; }
        await AccountClient.FinishPairAsync(a, ok);
        Say(ok ? string.Format(tr("{0} is paired."), a.Phone.Name) : tr("Pairing cancelled."));
    }

    async void StartSignIn()
    {
        signIn = new CancellationTokenSource(); signCode = null; status = "";
        Build();
        try
        {
            await AccountClient.SignInAsync(c => Ui.Post(() => { signCode = c; Build(); }), signIn.Token);
            status = "";
        }
        catch (OperationCanceledException) { status = ""; }
        catch (Exception e) { status = AccountClient.Friendly(e); }
        signIn = null; signCode = null;
        if (!closed) Build();
    }

    async void Pair(AccountClient.Device phone)
    {
        try
        {
            var qr = Store.Shared.Link?.PairCode();
            var code = await AccountClient.RequestPairAsync(phone, qr);
            Say(string.Format(tr("Request sent. On {0}, approve it if it shows the code {1}."), phone.Name, code));
        }
        catch (Exception e) { Say(AccountClient.Friendly(e)); }
    }

    void Build()
    {
        if (closed) return;
        root.Children.Clear();
        root.Children.Add(Ui.Label(tr("PhoneCast account"), Ui.H1));
        if (signIn != null)
        {
            root.Children.Add(Ui.Label(signCode == null ? tr("Contacting the account server…") : tr("Finish signing in in your browser. It should show this code:"), Ui.Body, null, 480));
            if (signCode != null) root.Children.Add(Ui.Label(signCode, Ui.H1, Ui.Accent));
            root.Children.Add(Ui.Button(tr("Cancel"), () => signIn?.Cancel()));
        }
        else if (!AccountClient.SignedIn)
        {
            root.Children.Add(Ui.Label(tr("Sign in to find your phones on any network and pair them without scanning a QR code."), Ui.Body, null, 480));
            root.Children.Add(Ui.Button(tr("Sign in with Google"), StartSignIn, true));
        }
        else
        {
            root.Children.Add(Ui.Label(tr("Signed in as ") + AccountClient.Email, Ui.Body, Ui.Sub));
            root.Children.Add(Ui.Label(tr("Your devices"), Ui.H2));
            if (last == null) root.Children.Add(Ui.Label(tr("Loading…"), Ui.Body, Ui.Sub));
            else
            {
                foreach (var d in last.Devices.OrderBy(d => d.Kind != "android").ThenBy(d => d.Name))
                {
                    bool self = d.Id == AccountClient.MyId, phone = d.Kind == "android";
                    var row = Ui.Row(Ui.Label(d.Name + (self ? tr(" (this computer)") : "") + "  ·  " + d.Kind + (AccountClient.IsOnline(d) ? "" : tr("  ·  offline")), Ui.Body, self ? Ui.Sub : null));
                    if (phone)
                    {
                        var code = AccountClient.PendingCode(d.Id);
                        row.Children.Add(code == null ? Ui.Button(tr("Pair"), () => Pair(d)) : Ui.Button(tr("Waiting… ") + code, () => { AccountClient.CancelPending(d.Id); Say(tr("Pairing cancelled.")); }));
                    }
                    root.Children.Add(row);
                }
                if (!last.Devices.Any(d => d.Kind == "android")) root.Children.Add(Ui.Label(tr("No phone yet: sign in to the same account in the PhoneCast app."), Ui.Small, Ui.Sub, 480));
            }
            root.Children.Add(Ui.Row(Ui.Button(tr("Refresh"), () => _ = Refresh()), Ui.Button(tr("Sign out"), async () =>
            {
                if (await Dialogs.Ask("PhoneCast", tr("Sign out of the account on this computer? Phones you already paired stay paired until you remove them."), tr("Sign out"), tr("Cancel")))
                    await AccountClient.SignOutAsync();
            })));
        }
        if (status != "") root.Children.Add(Ui.Label(status, Ui.Body, Ui.Orange, 480));
    }
}
