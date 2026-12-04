using System.Diagnostics;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// "Stay awake" (the Linux twin of the Mac's LidAwake and Windows' KeepAwake): the PC doesn't go to sleep, and a
/// laptop's lid does nothing, so the phone can still reach it. A systemd-logind block inhibitor (sleep, idle and the
/// lid switch) held by a child process: it ends with PhoneCast, even after a crash, so nothing is left changed. Scripts
/// that suspend with plain `systemctl suspend` respect it too. Off on battery at or below 20 %, after the chosen time,
/// and when PhoneCast quits.
sealed class KeepAwake
{
    public static readonly KeepAwake Shared = new();

    public bool On { get; private set; }
    public DateTime? Until { get; private set; }
    public string Note { get; private set; } = "";
    public int MinBattery => Settings.Int("keepAwakeMinBattery", 20);
    public event Action Changed;

    Process inhibitor;
    System.Threading.Timer timer;

    public void Start() => timer = new System.Threading.Timer(_ => Check(), null, 15000, 15000);

    /// "off", or minutes ("0" = until turned off). Any thread.
    public void Action(string a)
    {
        if (a == "off") Disable(null);
        else if (int.TryParse(a, out var min)) Enable(min);
    }

    public void Enable(int minutes)
    {
        lock (this)
        {
            Until = minutes > 0 ? DateTime.Now.AddMinutes(minutes) : null;
            Note = "";
            if (!On)
            {
                try
                {
                    // the inhibitor lives as long as this child; PR_SET_PDEATHSIG isn't reachable from .NET, so the
                    // child watches our pid and exits when PhoneCast is gone
                    int me = Environment.ProcessId;
                    var psi = new ProcessStartInfo("systemd-inhibit")
                    {
                        UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true,
                    };
                    foreach (var a in new[] { "--what=sleep:idle:handle-lid-switch", "--who=PhoneCast", "--why=Stay awake (reachable from the phone)",
                        "--mode=block", "sh", "-c", $"while kill -0 {me} 2>/dev/null; do sleep 5; done" }) psi.ArgumentList.Add(a);
                    inhibitor = Process.Start(psi);
                    On = true;
                }
                catch (Exception e) { App.Log("keepawake: " + e.Message); Note = e.Message; }
            }
        }
        App.Log($"keepawake: {(On ? "on" : "FAILED")} {(minutes > 0 ? minutes + " min" : "until off")}");
        Fire();
    }

    public void Disable(string reason)
    {
        lock (this)
        {
            if (!On) return;
            On = false; Until = null;
            Note = reason ?? "";
            try { if (inhibitor is { HasExited: false }) inhibitor.Kill(true); } catch { }
            inhibitor = null;
        }
        App.Log("keepawake: off" + (reason != null ? " (" + reason + ")" : ""));
        if (reason != null) Banners.Info(tr("The PC can sleep again"), reason);
        Fire();
    }

    public void StopOnQuit() { if (On) Disable(null); }

    void Check()
    {
        if (!On) return;
        if (inhibitor is { HasExited: true }) { lock (this) On = false; Note = tr("The system ended it."); Fire(); return; }
        if (Until is DateTime u && DateTime.Now >= u) { Disable(tr("The time you chose is up.")); return; }
        var p = PcStats.Power();
        if (p.battery is int b && !p.ac && b <= MinBattery) Disable(tr("The battery is at {0} %.", b));
    }

    void Fire() => Ui.Post(() => { Changed?.Invoke(); Store.Shared.Fire("pc"); });

    public string Summary => !On ? tr("Off") : Until is DateTime u ? tr("Until {0:t}", u) : tr("Until you turn it off");

    public JsonObject StatusForPhone() => new()
    {
        ["on"] = On, ["ready"] = true, ["min"] = MinBattery,
        ["until"] = Until is DateTime u ? new DateTimeOffset(u).ToUnixTimeSeconds() : 0,
        ["note"] = Note,
    };
}
