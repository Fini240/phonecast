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
    bool refreshing, asking, again, showActivity;
    int rev;                              // bumped after every change: a list that started earlier is stale and dropped
    string editId, editName, editGroup;   // device being edited (kept across rebuilds)
    long activitySince;                   // events after this are highlighted as new while the activity is open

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

    void OnChanged() => Ui.Post(() => { if (IsDisposed) return; last = null; rev++; editId = null; showActivity = false; if (AccountClient.SignedIn) { timer.Start(); _ = Refresh(); } else timer.Stop(); Build(); });

    void Say(string s) { status = s; Build(); }

    async Task Refresh(bool force = false)
    {
        if (asking || IsDisposed || !Visible || !AccountClient.SignedIn) return;
        if (refreshing) { if (force) again = true; return; }
        refreshing = true;
        var me = AccountClient.MyId;
        try
        {
            do
            {
                again = false;
                var r0 = rev;
                var l = await AccountClient.ListAsync();
                if (IsDisposed || l == null || me != AccountClient.MyId) return;
                if (r0 != rev) { again = true; continue; }   // something changed meanwhile: this answer is stale
                last = l; if (status.StartsWith("Could not")) status = "";
                if (showActivity) AccountClient.MarkEventsSeen(l);
                if (editId == null) Build();                 // don't wipe a half-typed edit
                foreach (var a in await AccountClient.CheckAnswersAsync(l)) await Confirm(a);
            } while (again);
        }
        catch (Exception e) { if (!IsDisposed && AccountClient.SignedIn) Say(AccountClient.Friendly(e)); }
        finally { refreshing = false; }
    }

    /// Runs a device change, then reloads (dropping any list that was already on its way).
    async void Change(Func<Task<bool>> act, string done)
    {
        try
        {
            if (!await act()) return;
            rev++; editId = null; status = done;
        }
        catch (Exception e) { status = AccountClient.Friendly(e); }
        if (IsDisposed) return;
        Build();
        _ = Refresh(true);
    }

    void StartEdit(AccountClient.Device d) { editId = d.Id; editName = d.Name; editGroup = d.Group; Build(); }

    void ToggleActivity()
    {
        showActivity = !showActivity;
        if (showActivity) { activitySince = AccountClient.EventsSeen; AccountClient.MarkEventsSeen(last); }
        Build();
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
        root.Controls.Add(Ui.Button(tr("Send a file by guest link…"), () => {
            try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("https://phonecast-relay.fini240.workers.dev/share") { UseShellExecute = true }); }
            catch { }
        }));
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
                foreach (var (header, d) in AccountClient.Arrange(last))
                {
                    if (header != null) root.Controls.Add(Ui.Label(header, Ui.Small, Ui.Sub));
                    bool self = d.Id == AccountClient.MyId, phone = d.Kind == "android", paired = phone && AccountClient.IsPaired(d);
                    var row = Ui.Row(Ui.Label(d.Name + (self ? tr(" (this computer)") : "") + "  ·  " + d.Kind + (paired ? tr("  ·  paired") : ""), null, self ? Ui.Sub : null));
                    if (phone)
                    {
                        var code = AccountClient.PendingCode(d.Id);
                        row.Controls.Add(code == null ? Ui.Button(paired ? tr("Pair again") : tr("Pair"), () => Pair(d)) : Ui.Button(tr("Waiting… ") + code, () => { AccountClient.CancelPending(d.Id); Say(tr("Pairing cancelled.")); }));
                    }
                    if (editId != d.Id) row.Controls.Add(Ui.Button(tr("Edit"), () => StartEdit(d)));
                    if (!self) row.Controls.Add(Ui.Button(tr("Sign out device"), () =>
                    {
                        if (MessageBox.Show(this, AccountClient.RevokeWarning(d.Name), "PhoneCast", MessageBoxButtons.OKCancel) == DialogResult.OK)
                            Change(() => AccountClient.RevokeAsync(d.Id), string.Format(tr("{0} was signed out of the account."), d.Name));
                    }));
                    root.Controls.Add(row);
                    root.Controls.Add(Ui.Label(AccountClient.Details(d), Ui.Small, Ui.Sub, 420));
                    if (editId == d.Id)
                    {
                        var name = Ui.Input(tr("Name")); name.Text = editName; name.MaxLength = 64; name.Width = 170;
                        var group = Ui.Input(tr("Group")); group.Text = editGroup; group.MaxLength = 24; group.Width = 110;
                        name.TextChanged += (_, _) => editName = name.Text;
                        group.TextChanged += (_, _) => editGroup = group.Text;
                        root.Controls.Add(Ui.Row(name, group,
                            Ui.Button(tr("Save"), () => Change(() => AccountClient.EditAsync(d.Id, editName, editGroup), tr("Saved.")), true),
                            Ui.Button(tr("Cancel"), () => { editId = null; Build(); })));
                    }
                }
                if (!last.Devices.Any(d => d.Kind == "android")) root.Controls.Add(Ui.Label(tr("No phone yet: sign in to the same account in the PhoneCast app."), Ui.Small, Ui.Sub, 420));
                int fresh = AccountClient.NewEvents(last);
                root.Controls.Add(Ui.Row(Ui.Button((showActivity ? "▾ " : "▸ ") + tr("Activity") + (!showActivity && fresh > 0 ? " (" + fresh + tr(" new") + ")" : ""), ToggleActivity)));
                if (showActivity)
                {
                    if (last.Events == null || last.Events.Count == 0) root.Controls.Add(Ui.Label(tr("No recent activity."), Ui.Small, Ui.Sub));
                    else foreach (var e in last.Events)
                    {
                        bool isNew = AccountClient.IsNew(e, activitySince);
                        root.Controls.Add(Ui.Label(AccountClient.EventText(e) + (isNew ? tr("  ·  new") : ""), Ui.Small, isNew ? Ui.Accent : Ui.Sub, 420));
                    }
                }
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
