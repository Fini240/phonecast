using System.Diagnostics;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace PhoneCast;

/// PhoneCast account (protocol v1): sign in through the browser, list your devices, and hand a PC's pairing
/// QR to a phone through the worker, end-to-end encrypted. Shared by the Windows and Linux apps (no UI here).
/// Everything runs on the thread pool; the UI calls the async methods and gets its own thread back.
static class AccountClient
{
    public const string BaseUrl = "https://phonecast-relay.fini240.workers.dev/account/";

    /// Seen = last contact with the account (not proof of being offline). Battery/Charging/Network only when the device opted in.
    public sealed record Device(string Id, string Name, string Kind, string Pub, long Seen, int? Battery = null, bool? Charging = null, string Network = null, string Group = "", long Joined = 0);
    public sealed record Msg(string From, string Box);
    /// Kind: joined | revoked | logout. Id only identifies this computer; it is never shown.
    public sealed record Event(string Kind, string Name, string Id, long At);
    public sealed record Listing(List<Device> Devices, List<Msg> Messages, List<Event> Events = null);
    /// A phone's reply, decrypted and validated; the user still has to confirm [Code].
    public sealed record PairAnswer(Device Phone, string PhoneKey, string MirrorKey, string Code);

    public sealed class AccountException : Exception
    {
        public int Status { get; }
        public AccountException(string m, int status = 0) : base(m) { Status = status; }
    }

    sealed class Session { public string Token, Id, Email, Priv, Pub; public long EventsSeen; }

    static readonly HttpClient http = new() { Timeout = TimeSpan.FromSeconds(15) };
    static readonly SemaphoreSlim gate = new(1, 1);          // one authenticated request at a time
    static readonly Regex Hex32 = new("^[0-9a-f]{32}$", RegexOptions.Compiled);
    static readonly Regex Hex64 = new("^[0-9a-fA-F]{64}$", RegexOptions.Compiled);
    static readonly Dictionary<string, (string Request, string Code, string Name)> pending = new();   // by phone id, memory only
    static readonly object sync = new();
    static Session session;
    static int generation;       // bumped on sign in/out: results from an older one are dropped
    static bool loaded;

    /// Fires (any thread) when signing in or out happened, also after a 401.
    public static event Action Changed;

    public static bool SignedIn { get { Load(); return session != null; } }
    public static string Email { get { Load(); return session?.Email; } }
    public static string MyId { get { Load(); return session?.Id; } }

    // ---------- storage (user-only file next to the settings; secrets are never logged) ----------

    static string FilePath => Path.Combine(Settings.LogDir, "account.json");

    static void Load()
    {
        lock (sync)
        {
            if (loaded) return;
            loaded = true;
            try
            {
                if (!File.Exists(FilePath)) return;
                var bytes = File.ReadAllBytes(FilePath);
#if WINDOWS
                bytes = ProtectedData.Unprotect(bytes, null, DataProtectionScope.CurrentUser);
#endif
                var s = JsonSerializer.Deserialize<Dictionary<string, string>>(bytes);
                if (s != null && s.TryGetValue("token", out var t) && s.TryGetValue("id", out var id) && Hex32.IsMatch(id ?? "") && !string.IsNullOrEmpty(t)
                    && s.TryGetValue("priv", out var pr) && s.TryGetValue("pub", out var pu))
                    session = new Session { Token = t, Id = id, Email = s.GetValueOrDefault("email") ?? "", Priv = pr, Pub = pu, EventsSeen = long.TryParse(s.GetValueOrDefault("events"), out var es) ? es : 0 };
            }
            catch (Exception e) { App.Log("account: could not read the saved sign-in (" + e.GetType().Name + ")"); }
        }
    }

    static void Save()
    {
        try
        {
            var p = FilePath;
            if (session == null) { if (File.Exists(p)) File.Delete(p); return; }
            var tmp = p + ".tmp";
            var bytes = JsonSerializer.SerializeToUtf8Bytes(new Dictionary<string, string>
                { ["token"] = session.Token, ["id"] = session.Id, ["email"] = session.Email, ["priv"] = session.Priv, ["pub"] = session.Pub, ["events"] = session.EventsSeen.ToString() });
            var options = new FileStreamOptions { Mode = FileMode.CreateNew, Access = FileAccess.Write };
#if WINDOWS
            bytes = ProtectedData.Protect(bytes, null, DataProtectionScope.CurrentUser);
#else
            options.UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
#endif
            File.Delete(tmp);
            using (var stream = new FileStream(tmp, options)) stream.Write(bytes);
            File.Move(tmp, p, true);
        }
        catch (Exception e) { App.Log("account: could not save the sign-in (" + e.GetType().Name + ")"); }
    }

    static void Clear()
    {
        lock (sync) { session = null; generation++; pending.Clear(); loaded = true; Save(); }
        try { Changed?.Invoke(); } catch { }
    }

    // ---------- HTTP ----------

    static async Task<JsonNode> Post(string path, JsonObject body, string token, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, BaseUrl + path) { Content = new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json") };
        if (token != null) req.Headers.TryAddWithoutValidation("Authorization", "Bearer " + token);
        try
        {
            using var res = await http.SendAsync(req, ct).ConfigureAwait(false);
            var text = await res.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            JsonNode n = null;
            try { n = JsonNode.Parse(text); } catch { }
            if (!res.IsSuccessStatusCode)
                throw new AccountException((n as JsonObject)?["error"]?.GetValue<string>() ?? ("HTTP " + (int)res.StatusCode), (int)res.StatusCode);
            return n ?? new JsonObject();
        }
        catch (TaskCanceledException) when (!ct.IsCancellationRequested) { throw new AccountException("The account server did not answer in time."); }
        catch (HttpRequestException) { throw new AccountException("Could not reach the account server."); }
    }

    /// An authenticated call, serialized; 401 signs out locally. Returns null if the session changed meanwhile.
    static async Task<JsonNode> Auth(string path, JsonObject body)
    {
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            Session s; int gen;
            lock (sync) { Load(); s = session; gen = generation; }
            if (s == null) throw new AccountException("Not signed in.", 401);
            JsonNode r;
            try { r = await Post(path, body, s.Token).ConfigureAwait(false); }
            catch (AccountException e) when (e.Status == 401) { if (gen == generation) Clear(); throw; }
            lock (sync) { if (gen != generation) return null; }
            return r;
        }
        finally { gate.Release(); }
    }

    // ---------- sign in ----------

    static string DeviceName()
    {
        var n = (Environment.MachineName ?? "").Trim();
        if (n == "") n = OperatingSystem.IsWindows() ? "Windows PC" : "Linux PC";
        return n.Length > 64 ? n[..64] : n;
    }

    static string Kind => OperatingSystem.IsWindows() ? "windows" : "linux";

    /// Opens the browser and waits for approval (up to 5 minutes). [showCode] gets the code to compare with the
    /// browser's page. Throws OperationCanceledException when cancelled, AccountException otherwise.
    public static async Task SignInAsync(Action<string> showCode, CancellationToken ct)
    {
        var secret = Convert.ToHexString(RandomNumberGenerator.GetBytes(32)).ToLowerInvariant();
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var pu = key.ExportParameters(false);
        var pub = Convert.ToBase64String(new byte[] { 4 }.Concat(Pad(pu.Q.X)).Concat(Pad(pu.Q.Y)).ToArray());
        var priv = Convert.ToBase64String(key.ExportPkcs8PrivateKey());
        var r = await Post("start", new JsonObject { ["secret"] = secret, ["name"] = DeviceName(), ["kind"] = Kind, ["pub"] = pub }, null, ct).ConfigureAwait(false);
        var url = (string)r["url"]; var code = (string)r["code"];
        if (string.IsNullOrEmpty(url) || !url.StartsWith(BaseUrl, StringComparison.Ordinal) || string.IsNullOrEmpty(code))
            throw new AccountException("The account server sent an unexpected answer.");
        showCode(code);
        OpenBrowser(url);
        var until = DateTime.UtcNow.AddMinutes(5);
        while (true)
        {
            await Task.Delay(3000, ct).ConfigureAwait(false);
            if (DateTime.UtcNow > until) throw new AccountException("Sign-in timed out. Please try again.");
            var p = await Post("poll", new JsonObject { ["secret"] = secret }, null, ct).ConfigureAwait(false);
            if ((bool?)p["pending"] == true) continue;
            var token = (string)p["token"]; var id = (string)p["id"];
            if (string.IsNullOrEmpty(token) || id == null || !Hex32.IsMatch(id)) throw new AccountException("The account server sent an unexpected answer.");
            lock (sync) { session = new Session { Token = token, Id = id, Email = (string)p["email"] ?? "", Priv = priv, Pub = pub }; generation++; pending.Clear(); loaded = true; Save(); }
            try { Changed?.Invoke(); } catch { }
            return;
        }
    }

    static byte[] Pad(byte[] b) => b.Length >= 32 ? b : new byte[32 - b.Length].Concat(b).ToArray();

    static void OpenBrowser(string url)
    {
        try
        {
            if (OperatingSystem.IsWindows()) Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
            else { var psi = new ProcessStartInfo("xdg-open") { UseShellExecute = false }; psi.ArgumentList.Add(url); Process.Start(psi); }
        }
        catch (Exception) { throw new AccountException("Could not open the browser. Open the sign-in page manually."); }
    }

    /// "Sign out": removes this computer from the account. Phones you already paired stay paired until you remove them.
    public static async Task SignOutAsync()
    {
        try { await Auth("logout", new JsonObject()).ConfigureAwait(false); } catch (AccountException) { }
        Clear();
    }

    // ---------- devices and mailbox ----------

    static long? Num(JsonNode n) { try { return n is JsonValue v && v.TryGetValue<double>(out var x) ? (long)x : null; } catch { return null; } }
    static string Str(JsonNode n, int max) { try { var t = ((string)n)?.Trim(); return t == null ? null : t.Length > max ? t[..max] : t; } catch { return null; } }

    public static async Task<Listing> ListAsync()
    {
        var r = await Auth("list", new JsonObject()).ConfigureAwait(false);
        if (r == null) return null;
        var devs = new List<Device>(); var msgs = new List<Msg>(); var evs = new List<Event>();
        foreach (var d in r["devices"] as JsonArray ?? new JsonArray())
        {
            var id = Str(d?["id"], 64);
            if (id == null || !Hex32.IsMatch(id)) continue;
            var bat = Num(d["battery"]); bool? charging = null;
            if (bat is not (>= 0 and <= 100)) bat = null;
            else if (d["charging"] is JsonValue cv && cv.TryGetValue<bool>(out var c)) charging = c;
            var net = Str(d["network"], 16);
            devs.Add(new Device(id, Str(d["name"], 64) ?? "?", Str(d["kind"], 16) ?? "", Str(d["pub"], 200) ?? "", Num(d["seen"]) ?? 0,
                (int?)bat, charging, net is "wifi" or "cellular" or "ethernet" or "other" ? net : null, Str(d["group"], 24) ?? "", Num(d["joined"]) ?? 0));
        }
        foreach (var m in r["messages"] as JsonArray ?? new JsonArray())
            if ((string)m?["from"] is string f && (string)m["box"] is string b) msgs.Add(new Msg(f, b));
        foreach (var e in r["events"] as JsonArray ?? new JsonArray())
        {
            var k = Str(e?["kind"], 16); var at = Num(e?["at"]);
            if (k is "joined" or "revoked" or "logout" && at != null) evs.Add(new Event(k, Str(e["name"], 64) ?? "?", Str(e["id"], 64) ?? "", at.Value));
        }
        evs = evs.OrderByDescending(e => e.At).Take(20).ToList();
        // First look at the activity: everything up to now counts as seen; only later events are "new".
        lock (sync) if (session != null && session.EventsSeen == 0) { session.EventsSeen = evs.Count > 0 ? evs[0].At : DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(); Save(); }
        return new Listing(devs, msgs, evs);
    }

    /// Edits a device: [name] (1..64) and/or [group] (max 24, "" removes it); null leaves a field alone. False if the session changed.
    public static async Task<bool> EditAsync(string id, string name, string group)
    {
        var body = new JsonObject { ["id"] = id };
        if (name != null) { name = name.Trim(); if (name == "") throw new AccountException("Please enter a name."); body["name"] = name.Length > 64 ? name[..64] : name; }
        if (group != null) { group = group.Trim(); body["group"] = group.Length > 24 ? group[..24] : group; }
        return await Auth("manage", body).ConfigureAwait(false) != null;
    }

    /// Signs another device out of the account (never this computer). Does not unpair it or stop existing links.
    public static async Task<bool> RevokeAsync(string id)
    {
        if (id == MyId) throw new AccountException("Use Sign out to remove this computer.");
        return await Auth("manage", new JsonObject { ["id"] = id, ["revoke"] = true }).ConfigureAwait(false) != null;
    }

    /// Devices in display order (ungrouped first, then by group, phones before computers). Header is set on the first device of a group.
    public static IEnumerable<(string Header, Device Device)> Arrange(Listing l)
    {
        string prev = "";
        foreach (var d in l.Devices.OrderBy(d => d.Group == "" ? 0 : 1).ThenBy(d => d.Group, StringComparer.OrdinalIgnoreCase).ThenBy(d => d.Kind != "android").ThenBy(d => d.Name, StringComparer.OrdinalIgnoreCase))
        {
            yield return (d.Group != "" && !d.Group.Equals(prev, StringComparison.OrdinalIgnoreCase) ? d.Group : null, d);
            prev = d.Group;
        }
    }

    public static string RevokeWarning(string name) =>
        tr("Sign {0} out of your account? It has to sign in again to use the account. This does not unpair it and does not stop links that already exist.", name);

    public static bool IsPaired(Device d) => PhoneProfiles.All.Any(p => p.accountId == d.Id);

    /// Events from other devices after the last time the activity was opened.
    public static int NewEvents(Listing l) { lock (sync) { var seen = session?.EventsSeen ?? 0; return l?.Events?.Count(e => e.At > seen && e.Id != session?.Id) ?? 0; } }
    public static long EventsSeen { get { lock (sync) return session?.EventsSeen ?? 0; } }
    public static void MarkEventsSeen(Listing l)
    {
        lock (sync) if (session != null && l?.Events is { Count: > 0 } e && e[0].At > session.EventsSeen) { session.EventsSeen = e[0].At; Save(); }
    }
    public static bool IsNew(Event e, long since) => e.At > since && e.Id != MyId;

    public static string EventText(Event e) => (e.Kind switch
    {
        "joined" => tr("{0} signed in", e.Name),
        "revoked" => tr("{0} was signed out remotely", e.Name),
        _ => tr("{0} signed out", e.Name),
    }) + "  ·  " + Ago(e.At);

    static string Ago(long ms)
    {
        if (ms <= 0) return "?";
        var s = (DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - ms) / 1000;
        if (s < 90) return tr("just now");
        if (s < 3600) return tr("{0} min ago", s / 60);
        if (s < 86400) return tr("{0} h ago", s / 3600);
        return DateTimeOffset.FromUnixTimeMilliseconds(ms).ToLocalTime().ToString("d MMM yyyy");
    }

    /// One compact line: last account contact, then whatever the device chose to share.
    public static string Details(Device d)
    {
        var p = new List<string> { IsOnline(d) ? tr("active now") : tr("last contact {0}", Ago(d.Seen)) };
        if (d.Battery is int b) p.Add(b + "%" + (d.Charging == true ? tr(" charging") : ""));
        if (d.Network != null) p.Add(d.Network switch { "wifi" => "Wi-Fi", "cellular" => tr("mobile data"), "ethernet" => "Ethernet", _ => tr("other network") });
        if (d.Joined > 0) p.Add(tr("added {0}", Ago(d.Joined)));
        return string.Join("  ·  ", p);
    }

    public static bool IsOnline(Device d) => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - d.Seen < 90_000;

    // ---------- pairing a phone with this computer ----------

    static byte[] PairKey(Device phone)
    {
        var me = session ?? throw new AccountException("Not signed in.", 401);
        byte[] peer = Convert.FromBase64String(phone.Pub);
        if (peer.Length != 65 || peer[0] != 4) throw new AccountException("That phone's key is invalid.");
        using var mine = ECDiffieHellman.Create();
        mine.ImportPkcs8PrivateKey(Convert.FromBase64String(me.Priv), out _);
        using var theirs = ECDiffieHellman.Create(new ECParameters { Curve = ECCurve.NamedCurves.nistP256, Q = new ECPoint { X = peer[1..33], Y = peer[33..65] } });
        var raw = Pad(mine.DeriveRawSecretAgreement(theirs.PublicKey));
        return SHA256.HashData(raw.Concat(Encoding.UTF8.GetBytes("phonecast-v1:" + me.Id + ":" + phone.Id)).ToArray());
    }

    static string CodeOf(byte[] k) => Convert.ToHexString(SHA256.HashData(k))[..8];

    static string Seal(byte[] k, string json)
    {
        var nonce = RandomNumberGenerator.GetBytes(12); var pt = Encoding.UTF8.GetBytes(json);
        var ct = new byte[pt.Length]; var tag = new byte[16];
        using var g = new AesGcm(k, 16);
        g.Encrypt(nonce, pt, ct, tag);
        return Convert.ToBase64String(nonce.Concat(ct).Concat(tag).ToArray());
    }

    static string Open(byte[] k, string box)
    {
        var b = Convert.FromBase64String(box);
        if (b.Length < 28) throw new CryptographicException();
        var pt = new byte[b.Length - 28];
        using var g = new AesGcm(k, 16);
        g.Decrypt(b.AsSpan(0, 12), b.AsSpan(12, pt.Length), b.AsSpan(12 + pt.Length, 16), pt);
        return Encoding.UTF8.GetString(pt);
    }

    /// The code to compare for a request in progress (null if none).
    public static string PendingCode(string phoneId) { lock (sync) return pending.TryGetValue(phoneId, out var p) ? p.Code : null; }
    public static bool HasPending(string phoneId) => PendingCode(phoneId) != null;
    public static void CancelPending(string phoneId) { lock (sync) pending.Remove(phoneId); }

    /// Sends this computer's pairing QR string to [phone]. Returns the code both sides must show.
    public static async Task<string> RequestPairAsync(Device phone, string qr)
    {
        if (!phone.Kind.Equals("android", StringComparison.Ordinal)) throw new AccountException("Only phones can be paired.");
        if (string.IsNullOrEmpty(qr) || !qr.StartsWith("phonecast:pair?", StringComparison.Ordinal)) throw new AccountException("No pairing code available yet.");
        byte[] k; lock (sync) k = PairKey(phone);
        var request = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();
        var box = Seal(k, new JsonObject { ["qr"] = qr, ["request"] = request }.ToJsonString());
        var code = CodeOf(k);
        lock (sync) pending[phone.Id] = (request, code, phone.Name);
        try { if (await Auth("send", new JsonObject { ["to"] = phone.Id, ["box"] = box }).ConfigureAwait(false) == null) CancelPending(phone.Id); }
        catch { CancelPending(phone.Id); throw; }
        return code;
    }

    /// Looks through the mailbox for phones' replies to requests made in this run. Bad messages from a phone we
    /// asked are dismissed; everything else stays untouched.
    public static async Task<List<PairAnswer>> CheckAnswersAsync(Listing l)
    {
        var res = new List<PairAnswer>();
        foreach (var m in l.Messages)
        {
            (string Request, string Code, string Name) want;
            lock (sync) { if (!pending.TryGetValue(m.From, out want)) continue; }
            var phone = l.Devices.FirstOrDefault(d => d.Id == m.From && d.Kind == "android");
            if (phone == null) continue;
            try
            {
                byte[] k; lock (sync) k = PairKey(phone);
                var o = JsonNode.Parse(Open(k, m.Box)) as JsonObject;
                var pk = (string)o?["phoneKey"]; var mk = (string)o?["mirrorKey"];
                if ((string)o?["request"] != want.Request || pk == null || !Hex64.IsMatch(pk) || string.IsNullOrEmpty(mk) || !Hex64.IsMatch(mk))
                    throw new FormatException();
                res.Add(new PairAnswer(phone, pk.ToUpperInvariant(), mk, CodeOf(k)));
            }
            catch (Exception e) when (e is not AccountException)
            {
                try { await Auth("dismiss", new JsonObject { ["from"] = m.From }).ConfigureAwait(false); } catch (AccountException) { }
                CancelPending(m.From);
            }
        }
        return res;
    }

    /// The user compared the codes: activate the phone (or not), then clear the mailbox entry.
    public static async Task FinishPairAsync(PairAnswer a, bool accept)
    {
        lock (sync) pending.Remove(a.Phone.Id);
        if (accept) PhoneProfiles.ActivateAccountPhone(a.Phone.Id, a.Phone.Name, a.MirrorKey, a.PhoneKey);
        try { await Auth("dismiss", new JsonObject { ["from"] = a.Phone.Id }).ConfigureAwait(false); } catch (AccountException) { }
    }

    public static string Friendly(Exception e) => e is AccountException a ? a.Message : e is OperationCanceledException ? "Cancelled." : "Something went wrong.";
}
