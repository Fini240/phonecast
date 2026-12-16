using System.Drawing;
using System.Windows.Forms;

namespace PhoneCast;

/// The PhoneCast account window: sign in, see your devices, pair a phone through the account.
sealed class AccountUI : Form
{
    static AccountUI instance;

    /// Opens (or focuses) the account window. UI thread.
    public static void Open()
    {
        if (instance != null && !instance.IsDisposed) { instance.Activate(); return; }
        instance = new AccountUI();
        instance.Show();
    }

    readonly FlowLayoutPanel root = new() { FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoSize = true, Padding = new Padding(18), BackColor = Color.Transparent };
    readonly System.Windows.Forms.Timer timer = new() { Interval = 5000 };
    AccountClient.Listing last;
    CancellationTokenSource signIn;
    string signCode, status = "";
    bool refreshing, asking;

    AccountUI()
    {
        Text = "PhoneCast account";
        StartPosition = FormStartPosition.CenterScreen;
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoSize = true; AutoSizeMode = AutoSizeMode.GrowAndShrink;
        MaximizeBox = false; FormBorderStyle = FormBorderStyle.FixedDialog;
        MinimumSize = new Size(460, 0);
        BackColor = Ui.Bg; ForeColor = Ui.Text; Font = Ui.Body;
        Ui.Chrome(this);
        Tray.SetFormIcon(this);
        Controls.Add(root);
        timer.Tick += (_, _) => _ = Refresh();
        FormClosed += (_, _) => { timer.Stop(); signIn?.Cancel(); AccountClient.Changed -= OnChanged; };
        AccountClient.Changed += OnChanged;
        Build();
        if (AccountClient.SignedIn) { timer.Start(); Shown += (_, _) => _ = Refresh(); }
    }

    void OnChanged() => Ui.Post(() => { if (IsDisposed) return; last = null; if (AccountClient.SignedIn) { timer.Start(); _ = Refresh(); } else timer.Stop(); Build(); });

    void Say(string s) { status = s; Build(); }

    async Task Refresh()
    {
        if (refreshing || asking || IsDisposed || !Visible || !AccountClient.SignedIn) return;
        refreshing = true;
        var me = AccountClient.MyId;
        try
        {
            var l = await AccountClient.ListAsync();
            if (IsDisposed || l == null || me != AccountClient.MyId) return;
            last = l; if (status.StartsWith("Could not")) status = "";
            Build();
            foreach (var a in await AccountClient.CheckAnswersAsync(l)) await Confirm(a);
        }
        catch (Exception e) { if (!IsDisposed && AccountClient.SignedIn) Say(AccountClient.Friendly(e)); }
        finally { refreshing = false; }
    }

    async Task Confirm(AccountClient.PairAnswer a)
    {
        asking = true;
        bool ok;
        try
        {
            ok = MessageBox.Show(this, string.Format(tr("{0} answered. Does it show the code {1}? Only continue if the codes match exactly."), a.Phone.Name, a.Code), "PhoneCast",
                MessageBoxButtons.YesNo, MessageBoxIcon.Question) == DialogResult.Yes;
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
        if (!IsDisposed) Build();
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
        if (IsDisposed) return;
        SuspendLayout();
        root.Controls.Clear();
        root.Controls.Add(Ui.Label(tr("PhoneCast account"), Ui.H1));
        if (signIn != null)
        {
            root.Controls.Add(Ui.Label(signCode == null ? tr("Contacting the account server…") : tr("Finish signing in in your browser. It should show this code:"), null, null, 420));
            if (signCode != null) root.Controls.Add(Ui.Label(signCode, Ui.H1, Ui.Accent));
            root.Controls.Add(Ui.Button(tr("Cancel"), () => signIn?.Cancel()));
        }
        else if (!AccountClient.SignedIn)
        {
            root.Controls.Add(Ui.Label(tr("Sign in to find your phones on any network and pair them without scanning a QR code."), null, null, 420));
            root.Controls.Add(Ui.Button(tr("Sign in with Google"), StartSignIn, true));
        }
        else
        {
            root.Controls.Add(Ui.Label(tr("Signed in as ") + AccountClient.Email, null, Ui.Sub));
            root.Controls.Add(Ui.Label(tr("Your devices"), Ui.H2));
            if (last == null) root.Controls.Add(Ui.Label(tr("Loading…"), null, Ui.Sub));
            else
            {
                foreach (var d in last.Devices.OrderBy(d => d.Kind != "android").ThenBy(d => d.Name))
                {
                    bool self = d.Id == AccountClient.MyId, phone = d.Kind == "android";
                    var row = Ui.Row(Ui.Label(d.Name + (self ? tr(" (this computer)") : "") + "  ·  " + d.Kind + (AccountClient.IsOnline(d) ? "" : tr("  ·  offline")), null, self ? Ui.Sub : null));
                    if (phone)
                    {
                        var code = AccountClient.PendingCode(d.Id);
                        row.Controls.Add(code == null ? Ui.Button(tr("Pair"), () => Pair(d)) : Ui.Button(tr("Waiting… ") + code, () => { AccountClient.CancelPending(d.Id); Say(tr("Pairing cancelled.")); }));
                    }
                    root.Controls.Add(row);
                }
                if (!last.Devices.Any(d => d.Kind == "android")) root.Controls.Add(Ui.Label(tr("No phone yet: sign in to the same account in the PhoneCast app."), Ui.Small, Ui.Sub, 420));
            }
            root.Controls.Add(Ui.Row(Ui.Button(tr("Refresh"), () => _ = Refresh()), Ui.Button(tr("Sign out"), async () =>
            {
                if (MessageBox.Show(this, tr("Sign out of the account on this computer? Phones you already paired stay paired until you remove them."), "PhoneCast", MessageBoxButtons.OKCancel) == DialogResult.OK)
                    await AccountClient.SignOutAsync();
            })));
        }
        if (status != "") root.Controls.Add(Ui.Label(status, null, Ui.Orange, 420));
        ResumeLayout(true);
    }
}
