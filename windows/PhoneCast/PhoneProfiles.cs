using System.Diagnostics;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace PhoneCast;

/// One remembered phone. Everything that belongs to a single phone (pairing state, key maps, downloads, caches,
/// notification icons) hangs off its id; only one phone is active in a running PhoneCast.
sealed class ProfileInfo
{
    public string id { get; set; } = "";
    public string name { get; set; } = "Phone";
    /// The user typed this name: don't overwrite it with the name the phone reports.
    public bool nameSet { get; set; }
    /// The account device id when this phone came from the account (PhoneProfiles.ActivateAccountPhone).
    public string accountId { get; set; }
    /// The first phone (migrated from the single-phone versions) keeps Downloads\PhoneCast; others get a sub-folder.
    public bool first { get; set; }
    public string folder { get; set; }
}

/// Multiple remembered phones, one active at a time (Windows + Linux; shared file).
///
/// Layout under the settings folder:  profiles.json (list, active id)  and  phones/&lt;id&gt;/settings.json (per-phone keys,
/// see IsPhoneKey). Everything else in settings.json (window size, update prefs, the PC's QR identity pairId/pairKey…) is shared.
/// Switching phones relaunches PhoneCast (the old process quits, the new one waits for it): all in-memory state
/// (notifications, photos, threads, icons) is gone, so nothing can leak from one phone to the next.
/// Does not touch Settings in its own static init (Settings reads this class while it initialises).
static class PhoneProfiles
{
    sealed class Doc
    {
        public bool migrated { get; set; }
        public string active { get; set; }
        public List<ProfileInfo> profiles { get; set; } = new();
        /// Profile folders to delete on the next start (a forgotten phone that was still active).
        public List<string> purge { get; set; } = new();
    }

    public static readonly string BaseDir = Environment.GetEnvironmentVariable("PHONECAST_SETTINGS_DIR") is string d && d != ""
        ? d : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "PhoneCast");
    static string ListFile => Path.Combine(BaseDir, "profiles.json");
    static string PhoneDir(string id) => Path.Combine(BaseDir, "phones", id);
    static string PhoneFile(string id) => Path.Combine(PhoneDir(id), "settings.json");

    static readonly object gate = new();
    static Doc doc;
    static readonly JsonSerializerOptions Pretty = new() { WriteIndented = true };

    /// Fired (UI thread) when the list or a name changed: refresh pickers.
    public static event Action Changed;
    /// Platform hook run just before PhoneCast relaunches for another phone (Windows: clear the phone's toasts).
    public static Action OnLeaving;

    static PhoneProfiles() { Init(); }

    // ---------- which keys belong to one phone ----------

    /// Per-phone settings keys: the pairing (pin/QR state, pinned phone key, relay key), the address, the key maps,
    /// app names/mutes and the phone's screen shape. Everything else is a preference of this PC and is shared.
    public static bool IsPhoneKey(string k) => k switch
    {
        "phoneKey" or "mirrorKey" or "pin" or "qrPaired" or "host" or "service" or "tailnetHost" or "lookSens"
            or "appNames" or "mutedApps" or "advancedSerial" or "setupSeen" or "lastShapeTag" or "shapeLong" or "keymap" => true,
        _ => k.StartsWith("keymap."),
    };

    // ---------- startup ----------

    static void Init()
    {
        lock (gate)
        {
            doc = ReadDoc();
            bool dirty = false;
            if (doc == null)
            {
                // first start with phone profiles: the old single-phone settings become the first phone (copied, not moved,
                // so an older PhoneCast still finds its file)
                doc = new Doc { migrated = true };
                var p = new ProfileInfo { id = NewId(), first = true };
                try
                {
                    var old = Path.Combine(BaseDir, "settings.json");
                    if (File.Exists(old)) { Directory.CreateDirectory(PhoneDir(p.id)); File.Copy(old, PhoneFile(p.id), true); }
                }
                catch { }
                doc.profiles.Add(p); doc.active = p.id; dirty = true;
            }
            // a relaunched PhoneCast must not delete anything while its predecessor can still write there: WaitForPredecessor cleans up
            if (!Environment.GetCommandLineArgs().Contains("--switch-wait")) dirty |= Cleanup();
            var want = Environment.GetEnvironmentVariable("PHONECAST_PROFILE");
            if (!string.IsNullOrEmpty(want) && doc.profiles.Any(x => x.id == want)) doc.active = want;
            if (doc.profiles.Count == 0) { var p = new ProfileInfo { id = NewId() }; doc.profiles.Add(p); doc.active = p.id; dirty = true; }
            if (!doc.profiles.Any(x => x.id == doc.active)) { doc.active = doc.profiles[0].id; dirty = true; }
            if (dirty) WriteDoc();
            try { Directory.CreateDirectory(PhoneDir(doc.active)); } catch { }
        }
    }

    /// Delete forgotten phones' folders and phones that were added but never paired. True when the list changed.
    static bool Cleanup()
    {
        bool dirty = false;
        foreach (var id in doc.purge.ToList())
        {
            if (id == doc.active) continue;   // never delete the phone we are running on
            try { if (Directory.Exists(PhoneDir(id))) Directory.Delete(PhoneDir(id), true); } catch { }
            dirty = true;
        }
        if (doc.purge.Count > 0) { doc.purge.Clear(); dirty = true; }
        // a phone that was added but never paired (the user backed out) goes away when it isn't the active one
        foreach (var p in doc.profiles.Where(x => x.id != doc.active && !x.first && x.accountId == null && !Paired(x.id)).ToList())
        {
            doc.profiles.Remove(p); try { Directory.Delete(PhoneDir(p.id), true); } catch { } dirty = true;
        }
        return dirty;
    }

    /// profiles.json, or null when there is none. A damaged one is kept as profiles.json.bad (the pairings of every phone
    /// live in phones/, so it must never be silently replaced); an interrupted write (.tmp) is used when it is intact.
    static Doc ReadDoc()
    {
        foreach (var f in new[] { ListFile, ListFile + ".tmp" })
        {
            if (!File.Exists(f)) continue;
            try
            {
                var d = JsonSerializer.Deserialize<Doc>(File.ReadAllText(f));
                if (d?.profiles == null || d.profiles.Count == 0 || d.profiles.Any(x => !ValidId(x?.id)) || d.profiles.Select(x => x.id).Distinct().Count() != d.profiles.Count)
                    throw new InvalidDataException("bad profile list");
                d.purge ??= new();
                d.purge.RemoveAll(id => !ValidId(id) || d.profiles.Any(p => p.id == id));
                foreach (var x in d.profiles) x.name ??= "Phone";
                return d;
            }
            catch { if (f == ListFile) { try { File.Copy(f, f + ".bad", true); } catch { } } }
        }
        return null;
    }

    static void WriteDoc()
    {
        try
        {
            Directory.CreateDirectory(BaseDir);
            File.WriteAllText(ListFile + ".tmp", JsonSerializer.Serialize(doc, Pretty));
            File.Move(ListFile + ".tmp", ListFile, true);
        }
        catch { }
    }

    static bool ValidId(string id) => id is { Length: 8 } && id.All(char.IsAsciiHexDigit) && id == id.ToLowerInvariant();
    static string NewId() => Convert.ToHexString(System.Security.Cryptography.RandomNumberGenerator.GetBytes(4)).ToLowerInvariant();

    static JsonObject ReadPhone(string id)
    {
        try { return JsonNode.Parse(File.ReadAllText(PhoneFile(id))) as JsonObject ?? new JsonObject(); } catch { return new JsonObject(); }
    }

    static void WritePhone(string id, JsonObject o)
    {
        try
        {
            Directory.CreateDirectory(PhoneDir(id));
            File.WriteAllText(PhoneFile(id) + ".tmp", o.ToJsonString(Pretty));
            File.Move(PhoneFile(id) + ".tmp", PhoneFile(id), true);
        }
        catch { }
    }

    /// A phone was linked on this profile (a pinned key, a PIN, or a QR code that was scanned).
    static bool Paired(string id)
    {
        var o = ReadPhone(id);
        return !string.IsNullOrEmpty((string)o["phoneKey"]) || !string.IsNullOrEmpty((string)o["pin"]) || (o["qrPaired"]?.GetValueKind() == JsonValueKind.True);
    }

    // ---------- read ----------

    public static string ActiveId { get { lock (gate) return doc.active; } }
    /// The settings file of the active phone (Settings.cs).
    public static string ActiveFile => PhoneFile(ActiveId);
    public static ProfileInfo Active { get { lock (gate) return doc.profiles.First(x => x.id == doc.active); } }
    public static List<ProfileInfo> All { get { lock (gate) return doc.profiles.ToList(); } }
    public static bool Multiple { get { lock (gate) return doc.profiles.Count > 1; } }

    /// This phone's own sub-folder of Downloads\PhoneCast ("" for the first phone: its files stay where they were).
    public static string DownloadsSub
    {
        get
        {
            lock (gate)
            {
                var p = doc.profiles.First(x => x.id == doc.active);
                if (p.first) return "";
                if (string.IsNullOrEmpty(p.folder))
                {
                    var safe = string.Concat(p.name.Where(c => !Path.GetInvalidFileNameChars().Contains(c))).Trim();
                    p.folder = (safe == "" ? "Phone" : safe) + " (" + p.id[..4] + ")";
                    WriteDoc();
                }
                return p.folder;
            }
        }
    }

    /// A temp/cache folder under [parent] that only this phone uses.
    public static string ScopedDir(string parent) => Path.Combine(parent, ActiveId);

    /// Another remembered phone already has this key pinned: a new/unpaired profile must not adopt it (Hub.cs).
    public static bool KeyUsedByOther(string fingerprint)
    {
        if (string.IsNullOrEmpty(fingerprint)) return false;
        List<string> others;
        lock (gate) others = doc.profiles.Where(x => x.id != doc.active).Select(x => x.id).ToList();
        return others.Any(id => (string)ReadPhone(id)["phoneKey"] == fingerprint);
    }

    /// The PC's QR pairing code ("phonecast:pair?v=1&id=…&k=…&n=…"). The same for every profile: the identity (pairId/pairKey)
    /// is shared, so account pairing and the phones' QR scans work whichever phone is active.
    public static string PairPayload => Store.Shared.Link?.PairCode();

    // ---------- change ----------

    static void Notify() { if (Changed != null) Ui.Post(() => { try { Changed?.Invoke(); } catch { } }); }

    /// The phone reported its name: use it for the profile unless the user named it.
    public static void NoteName(string name)
    {
        if (string.IsNullOrWhiteSpace(name)) return;
        lock (gate)
        {
            var p = doc.profiles.First(x => x.id == doc.active);
            if (p.nameSet || p.name == name) return;
            p.name = name; WriteDoc();
        }
        Notify();
    }

    public static void Rename(string id, string name)
    {
        name = (name ?? "").Trim();
        if (name == "") return;
        lock (gate)
        {
            if (doc.profiles.FirstOrDefault(x => x.id == id) is not ProfileInfo p) return;
            p.name = name; p.nameSet = true; WriteDoc();
        }
        Notify();
    }

    /// A new, empty phone (not paired yet) and relaunch into it: the setup assistant shows the QR code / PIN.
    public static void AddAndSwitch()
    {
        string id;
        lock (gate)
        {
            id = NewId();
            doc.profiles.Add(new ProfileInfo { id = id, name = tr("New phone") });
            WriteDoc();
        }
        Switch(id);
    }

    /// Make [id] the active phone: relaunches PhoneCast (no-op for the active one).
    public static void Switch(string id)
    {
        string prev;
        lock (gate)
        {
            if (doc.profiles.All(x => x.id != id) || doc.active == id) return;
            prev = doc.active; doc.active = id; WriteDoc();
        }
        // could not start the new PhoneCast: stay on the phone this process runs as (the next start must match it)
        if (!Relaunch()) lock (gate) { doc.active = prev; WriteDoc(); }
    }

    /// Forget one phone (its pairing, key maps and settings). The active one: PhoneCast relaunches on another phone
    /// (or a fresh empty one) and the folder is removed once this process has exited. Downloads already received stay.
    public static void Forget(string id)
    {
        ProfileInfo removed = null;
        lock (gate)
        {
            if (doc.profiles.FirstOrDefault(x => x.id == id) is not ProfileInfo p) return;
            doc.profiles.Remove(p);
            if (doc.active == id)
            {
                doc.purge.Add(id);
                if (doc.profiles.Count == 0) doc.profiles.Add(new ProfileInfo { id = NewId() });
                doc.active = doc.profiles[0].id;
                removed = p;
            }
            else { try { Directory.Delete(PhoneDir(id), true); } catch { } }
            WriteDoc();
        }
        if (removed != null)
        {
            if (Relaunch()) return;
            lock (gate)
            {
                doc.purge.Remove(id);
                doc.profiles.Add(removed);
                doc.active = id;
                WriteDoc();
            }
        }
        Notify();
    }

    /// For the account (see AccountUI): remember the account phone [id] with its key material and make it the active phone.
    /// [phoneKey] = the phone's certificate fingerprint (pinned like a first pairing), [mirrorKey] = the relay room/key,
    /// [id] = the account device id (the same phone again finds its profile), [name] = shown in the picker.
    /// QR login is switched on: the PC's shared QR identity (pairId/pairKey, PairPayload) is what the phone verifies.
    /// Any thread. Relaunches PhoneCast when another phone was active.
    public static void ActivateAccountPhone(string id, string name, string mirrorKey, string phoneKey)
    {
        if (string.IsNullOrEmpty(id) && string.IsNullOrEmpty(phoneKey)) return;
        string target; bool active;
        lock (gate)
        {
            var p = doc.profiles.FirstOrDefault(x => !string.IsNullOrEmpty(phoneKey) && (string)ReadPhone(x.id)["phoneKey"] == phoneKey)
                 ?? doc.profiles.FirstOrDefault(x => !string.IsNullOrEmpty(id) && x.accountId == id);
            if (p == null)
            {
                // the empty profile the user just added (still unpaired and active) is taken over instead of leaving it behind
                var cur = doc.profiles.First(x => x.id == doc.active);
                p = cur.accountId == null && !Paired(cur.id) ? cur : null;   // (a fresh install's empty first phone too)
                if (p == null) { p = new ProfileInfo { id = NewId() }; doc.profiles.Add(p); }
            }
            if (!string.IsNullOrEmpty(id)) p.accountId = id;
            if (!string.IsNullOrWhiteSpace(name) && !p.nameSet) { p.name = name.Trim(); p.nameSet = true; }
            target = p.id; active = doc.active == p.id;
            WriteDoc();
        }
        if (active)
        {
            if (!string.IsNullOrEmpty(phoneKey)) Settings.Set("phoneKey", phoneKey);
            if (!string.IsNullOrEmpty(mirrorKey)) Settings.Set("mirrorKey", mirrorKey);
            Settings.Set("qrPaired", true);
            Notify();
            return;
        }
        var o = ReadPhone(target);
        if (!string.IsNullOrEmpty(phoneKey)) o["phoneKey"] = phoneKey;
        if (!string.IsNullOrEmpty(mirrorKey)) o["mirrorKey"] = mirrorKey;
        o["qrPaired"] = true;
        WritePhone(target, o);
        Switch(target);
    }

    // ---------- relaunch ----------

    /// Quit this PhoneCast and start it again; the new one waits for this process to be gone (single-instance lock).
    static bool Relaunch()
    {
        try { OnLeaving?.Invoke(); } catch { }
        try
        {
            var exe = Environment.ProcessPath;
            var psi = new ProcessStartInfo { UseShellExecute = false };
            if (exe != null && Path.GetFileNameWithoutExtension(exe) == "dotnet")
            {
                psi.FileName = exe;
                psi.ArgumentList.Add(Environment.GetCommandLineArgs()[0]);
            }
            else psi.FileName = exe ?? Environment.GetCommandLineArgs()[0];
            psi.ArgumentList.Add("--switch-wait");
            psi.ArgumentList.Add(Environment.ProcessId.ToString());
            psi.Environment.Remove("PHONECAST_PROFILE");
            Process.Start(psi);
        }
        catch (Exception e) { App.Log("profiles: relaunch failed: " + e.Message); Notify(); return false; }
        try { Store.Shared.Link?.Quit(); } catch { }
        // the clean shutdown normally ends the process; don't hang if it doesn't
        Task.Delay(8000).ContinueWith(_ => Environment.Exit(0));
        return true;
    }

    /// Program.Main, before Single.Claim: a relaunch started by Relaunch() waits until the old process has exited.
    public static void WaitForPredecessor(string[] args)
    {
        var i = Array.IndexOf(args, "--switch-wait");
        if (i < 0 || i + 1 >= args.Length || !int.TryParse(args[i + 1], out var pid)) return;
        try { using var p = Process.GetProcessById(pid); p.WaitForExit(15000); } catch { }
        lock (gate) { if (Cleanup()) WriteDoc(); }
    }

    static string tr(string s) => L10n.tr(s);
}
