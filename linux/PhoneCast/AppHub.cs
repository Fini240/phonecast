using System.Collections.Concurrent;
using System.Drawing;
using System.Text;
using System.Text.Json.Nodes;
using System.Windows.Forms;

namespace PhoneCast;

/// The phone link on Windows: connection (every 3 s while not linked), packets from the phone handed
/// to the window's Store on the UI thread, requests with answers, files both ways with progress, and
/// the phone controlling this PC (PcScreen). App is the IPhoneLink the window talks to.
sealed partial class App : IPhoneLink
{
    volatile HubLink hub;
    volatile bool hubUp;
    bool hubConnecting;
    int hubIndex;
    double hubRetryAt;
    bool hubQrRejected, autoMirrorDone;
    double noPhoneLogged = -1000;
    PcScreen screen;

    readonly ConcurrentDictionary<int, Action<Reply>> pendingReq = new();
    int nextReq = 1;

    // files both ways (FileTransfer.cs, shared with the other platform)
    FileTransfer files;
    FileTransfer Files => LazyInitializer.EnsureInitialized(ref files, () =>
    {
        var f = new FileTransfer(new StoreTransfers(), () => DownloadsDir, PhoneProfiles.ScopedDir(Path.Combine(Path.GetTempPath(), "PhoneCast")))
            { Log = Log, OnArrived = FileArrived, OnSent = FileSent };
        f.SweepTemp();
        return f;
    });

    public static string DownloadsDir
    {
        get
        {
            var d = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "PhoneCast", PhoneProfiles.DownloadsSub);   // each phone has its own folder (the first keeps the plain one)
            Directory.CreateDirectory(d);
            return d;
        }
    }

    // ---------- connection (main thread) ----------

    void HubTick()
    {
        if (hubUp && hub is HubLink fl) Files.Tick(fl);   // incoming files that stopped getting data
        if (hubUp || hubConnecting || Now < hubRetryAt || LoginPin == null) return;
        var c = WifiCandidates();
        if (c.Count == 0)
        {
            if (Now - noPhoneLogged > 60) { noPhoneLogged = Now; Log("link: no phone found yet (mDNS: is PhoneCast open on the phone, same network? a firewall must let mDNS answers in: UDP from port 5353)"); }
            return;
        }
        if (hubIndex >= c.Count) hubIndex = 0;
        var host = c[hubIndex].host;
        int hubPort = HubLink.Port;
        if (c[hubIndex].label == Relay.Label)
        {
            if (Relay.LocalPort(HubLink.Port) is not int rp) { hubIndex++; return; }
            hubPort = rp;
        }
        hubConnecting = true;
        var (pid, pkey) = PairIdentity();
        var h = new HubLink(host, hubPort);
        hub = h;
        h.OnLogin = (ok, why) => Post(() =>
        {
            if (hub != h) return;
            hubConnecting = false;
            if (ok)
            {
                hubUp = true; hubIndex = 0; autoMirrorDone = false;
                Log($"link: connected to {h.PhoneName} via {host}{(h.UsedQr ? " (QR pairing, phone verified)" : "")}");
                h.SendJson(HubLink.Status, new JsonObject { ["name"] = Environment.MachineName, ["os"] = "windows", ["platform"] = "linux" });
                // Agents: this PC hosts Claude Code / Codex chats for the phone's Agents tab
                var ah = AgentHub.Shared;
                ah.Emit = o => { if (hub == h) h.SendJson(AgentHub.Event, o); };
                if (ah.Enabled)
                {
                    h.SendJson(AgentHub.Event, new JsonObject { ["e"] = "hello", ["installed"] = AgentShell.Installed(), ["enabled"] = true, ["tap"] = false });
                    ah.PhoneConnected = true;
                }
                var name = h.PhoneName;
                Ui.Post(() => { Store.Shared.SetConnected(true, name); AutoLock.Changed(true); });
                DeliverOutbox(h);
            }
            else
            {
                Log($"link: refused ({why})");
                if (why == "qr") hubQrRejected = true;
                if (why == "key") Banners.Info(tr("A different phone answered"), tr("PhoneCast didn't link: its key isn't the one paired with this PC."));
                hubRetryAt = Now + (why == "locked" ? 60 : 10);
            }
        });
        h.OnClosed = why => Post(() =>
        {
            if (hub != h) return;
            if (hubUp) Log($"link: closed ({why})");
            bool wasUp = hubUp;
            hubUp = false; hubConnecting = false; hub = null;
            AgentHub.Shared.Emit = null; AgentHub.Shared.PhoneConnected = false;
            screen?.Stop();
            Files.LinkClosed();
            foreach (var (id, done) in pendingReq.ToArray()) if (pendingReq.TryRemove(id, out _)) Ui.Post(() => done(new Reply(false, null, tr("The phone disconnected."), false)));
            if (!wasUp) hubIndex++;
            hubRetryAt = Now + (wasUp ? 2 : 3);
            if (wasUp) Ui.Post(() => { Store.Shared.SetConnected(false, null); AutoLock.Changed(false); });
        });
        h.OnPacket = (t, p) =>
        {
            // the phone controlling this PC: straight from the network thread (lowest delay)
            if (t == HubLink.Input) { if (Settings.Bool("allowControl", true)) PcInput.Handle(p); return; }
            // files: on the network thread too, so a slow disk slows the phone down instead of queueing chunks in memory
            if (t >= HubLink.FileBegin && t <= HubLink.FileResult) { if (hub == h) Files.Handle(h, t, p); return; }
            // agent requests answer on their own threads (a send can wait seconds for the terminal)
            if (t == AgentHub.Req)
            {
                if (Json(p) is JsonObject rq && AgentHub.Shared.Enabled) AgentHub.Shared.Handle(rq, r => { if (hub == h) h.SendJson(AgentHub.Resp, r); });
                return;
            }
            Post(() => { if (hub == h) HubPacket(t, p); });
        };
        h.Start(new Login(Settings.Str("pin") ?? "", pid, pkey, UseQr: Settings.Bool("qrPaired") && !hubQrRejected));
    }

    // ---------- packets from the phone (main thread) ----------

    static JsonObject Json(byte[] p) { try { return JsonNode.Parse(Encoding.UTF8.GetString(p)) as JsonObject; } catch { return null; } }

    void HubPacket(byte t, byte[] p)
    {
        switch (t)
        {
            case HubLink.Status:
                if (Json(p) is JsonObject st)
                {
                    Ui.Post(() => Store.Shared.ApplyStatus(st));
                    // the phone was already sharing when we linked: show it, like after "Cast"
                    if (!autoMirrorDone && ((bool?)st["casting"] ?? false) && stateText != "Connected" && !mirrorDismissed)
                    { autoMirrorDone = true; StartMirror(request: false); }
                    autoMirrorDone = true;
                }
                break;
            case HubLink.Pong:
                if (p.Length == 8)
                {
                    double ms = (Environment.TickCount64 - BitConverter.ToInt64(p)) * 1.0;
                    Ui.Post(() => { var s = Store.Shared; s.Rtt = s.Rtt < 0 ? ms : s.Rtt * 0.7 + ms * 0.3; });
                }
                break;
            case HubLink.Notif:
                if (Json(p) is JsonObject n) Ui.Post(() => Store.Shared.AddNotification(n));
                break;
            case HubLink.NotifGone:
                { var key = Encoding.UTF8.GetString(p); Ui.Post(() => Store.Shared.RemoveNotification(key)); break; }
            case HubLink.Clip:
                {
                    var text = Encoding.UTF8.GetString(p);
                    var phone = hub?.PhoneName ?? "phone";
                    Ui.Post(() =>
                    {
                        ClipboardSync.FromPhone(text);
                        Banners.Info(tr("Copied from {0}", phone), text.Length > 80 ? text[..80] + "…" : text);
                    });
                    break;
                }
            case HubLink.Resp:
                {
                    if (Json(p) is not JsonObject o || (int?)o["id"] is not int id || !pendingReq.TryRemove(id, out var done)) break;
                    bool ok = (bool?)o["ok"] ?? false;
                    var r = new Reply(ok, o["data"]?.DeepClone(), (string)o["message"] ?? tr("Failed"), (string)o["error"] == "permission");
                    Ui.Post(() => done(r));
                    break;
                }
            case HubLink.Event:
                {
                    if (Json(p) is not JsonObject o) break;
                    switch ((string)o["e"])
                    {
                        case "media": Ui.Post(() => { Store.Shared.SetMedia(o); Tray.Update(); }); break;
                        case "ring": { bool on = (bool?)o["on"] ?? false; Ui.Post(() => { Store.Shared.Ringing = on; Store.Shared.Fire("media"); }); break; }
                        case "call": Ui.Post(() => Store.Shared.CallEvent(o)); break;
                        case "open":
                            {
                                var url = (string)o["url"] ?? "";
                                // only web links (the phone's "share to PhoneCast"), never other schemes or files
                                if (Uri.TryCreate(url, UriKind.Absolute, out var u) && (u.Scheme == "http" || u.Scheme == "https"))
                                {
                                    Ui.Shell(u.AbsoluteUri);
                                    Banners.Info(tr("Opened a link from {0}", hub?.PhoneName ?? "phone"), u.Host);
                                }
                                break;
                            }
                    }
                    break;
                }
            case HubLink.CastReady:
                Ui.Post(() => { Store.Shared.PhoneCasting = true; Store.Shared.Fire("status"); });
                // the phone started sharing: show it (if this PC asked, or nobody closed the mirror on purpose)
                if (stateText != "Connected" && LoginPin != null && (castAsked || !mirrorDismissed)) StartMirror(request: false);
                castAsked = false;
                break;
            case HubLink.CastStopped:
                Ui.Post(() => { Store.Shared.PhoneCasting = false; Store.Shared.Fire("status"); });
                break;
            case HubLink.ScreenStart:
                {
                    int longSide = p.Length >= 2 ? p[0] << 8 | p[1] : 1920, mbps = p.Length >= 3 ? p[2] : 16;
                    if (!Settings.Bool("allowControl", true)) { hub?.Send(HubLink.ScreenDenied, Encoding.UTF8.GetBytes(tr("This PC doesn't allow control from the phone (PhoneCast → Settings on the PC)."))); break; }
                    screen ??= new PcScreen((ty, data) => hub?.Send(ty, data), (ty, data, max) => hub?.SendVideo(ty, data, max) ?? false);
                    screen.Start(longSide, mbps);
                    break;
                }
            case HubLink.ScreenStop: screen?.Stop(); break;
            case HubLink.ScreenKey: screen?.ForceKeyframe(); break;
            case HubLink.MacAction: if (Settings.Bool("allowControl", true)) PcInput.Action(Encoding.UTF8.GetString(p), path => SendFiles(new[] { path }), url => Request("url.open", new JsonObject { ["url"] = url }, _ => { })); break;
        }
    }

    void FileArrived(string path, string kind, int tid, Action<string> then)
    {
        var phone = hub?.PhoneName ?? "phone";
        Ui.Post(() =>
        {
            if (then != null) { then(path); return; }
            if (kind == "clipimg")
            {
                try { using var img = Image.FromFile(path); ClipboardSync.FromPhone(img); Banners.Info(tr("Picture copied from {0}", phone), tr("Paste it anywhere (Ctrl+V).")); }
                catch (Exception e) { Log("link: clip picture " + e.Message); }
                Files.DeleteTemp(path);
            }
            else if (kind == "screenshot")
            {
                // a new screenshot on the phone: also on the clipboard, ready to paste
                try { using var img = Image.FromFile(path); ClipboardSync.FromPhone(img, path); } catch (Exception e) { Log("link: screenshot clip " + e.Message); }
                Banners.File(path, phone + " · " + tr("screenshot, copied"));
            }
            else Banners.File(path, phone);
        });
    }

    void FileSent(string name, string dir, bool clip) => Ui.Post(() =>
    {
        if (clip) Banners.Info(tr("Picture copied to the phone"), tr("Paste it there."));
        else Banners.Info(tr("Sent to the phone: {0}", name), string.IsNullOrEmpty(dir) ? tr("In the phone's Downloads/PhoneCast") : dir);
    });

    // =====================================================================
    // IPhoneLink (any thread)

    public void Request(string m, JsonObject p, Action<Reply> done, double timeout = 30)
    {
        var h = hub;
        if (h == null || !hubUp) { Ui.Post(() => done(new Reply(false, null, tr("The phone isn't connected."), false))); return; }
        int id = Interlocked.Increment(ref nextReq);
        pendingReq[id] = done;
        h.SendJson(HubLink.Req, new JsonObject { ["id"] = id, ["m"] = m, ["p"] = p ?? new JsonObject() });
        _ = Task.Delay(TimeSpan.FromSeconds(timeout)).ContinueWith(_ =>
        {
            if (pendingReq.TryRemove(id, out var d)) Ui.Post(() => d(new Reply(false, null, tr("The phone didn't answer."), false)));
        });
    }

    /// "Show the phone on a map": its position in the browser (OpenStreetMap).
    public void LocatePhone()
    {
        Banners.Info(tr("Locating the phone…"), tr("This can take up to 20 seconds."));
        Request("phone.locate", new JsonObject(), r =>
        {
            if (!r.Ok) { Banners.Info(tr("Couldn't locate the phone"), r.Permission
                ? tr("On the phone: PhoneCast → Settings → Allow location (Allow all the time).") : r.Error); return; }
            var d = r.Data as JsonObject;
            double lat = (double?)d?["lat"] ?? 0, lon = (double?)d?["lon"] ?? 0;
            var inv = System.Globalization.CultureInfo.InvariantCulture;
            OpenUrl($"https://www.openstreetmap.org/?mlat={lat.ToString(inv)}&mlon={lon.ToString(inv)}#map=17/{lat.ToString(inv)}/{lon.ToString(inv)}");
        }, 30);
    }

    public static void OpenUrl(string url)
    {
        try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true }); } catch { }
    }

    void ExportMap()
    {
        if (mode == Mode.Game) SetMode(Mode.Normal);
        var file = Dialogs.Wait(() => MainForm.SaveFile(tr("Export key map"), $"Key map {KeyMap.Layout}.phonecast-keys.json", "json"));
        if (file == null) return;
        var game = Path.GetFileNameWithoutExtension(Path.GetFileNameWithoutExtension(file));
        File.WriteAllText(file, map.Export(game));
    }

    void ImportMap()
    {
        if (mode == Mode.Game) SetMode(Mode.Normal);
        var files = Dialogs.Wait(() => MainForm.PickFiles(tr("Import key map"), multiple: false));
        if (files == null) return;
        var m = KeyMap.Import(File.ReadAllText(files[0]));
        if (m == null) { MessageBox.Show(tr("That file isn't a PhoneCast key map."), "PhoneCast"); return; }
        m.sens = map.sens;   // keep your own mouse speed
        map = m; map.Save(); overlayDirty = true;
    }

    public void SendStatus(JsonObject o) { if (hubUp) hub?.SendJson(HubLink.Status, o); }

    public void FetchFile(string m, JsonObject p, bool keep, Action<string> then)
    {
        int req = Interlocked.Increment(ref nextReq);
        Files.Want(req, keep, then);
        p["req"] = req;
        Request(m, p, r =>
        {
            if (!r.Ok) { Files.Unwant(req); Banners.Info(tr("Couldn't get it from the phone"), r.Permission ? tr("Allow this in the PhoneCast app on the phone.") : r.Error); }
        });
    }

    public void NotifAction(string key, string action, string text = "") =>
        hub?.SendJson(HubLink.NotifAction, new JsonObject { ["key"] = key, ["action"] = action, ["text"] = text });

    public void SendClipText(string text) => hub?.Send(HubLink.Clip, Encoding.UTF8.GetBytes(text));

    public void SendClipImage(Image img)
    {
        // its own temp folder, removed once sent
        var tmp = Path.Combine(Files.NewTempDir(), "phonecast-clip.png");
        try { img.Save(tmp); } catch (Exception e) { Log("clip png: " + e.Message); return; }
        SendFiles(new[] { tmp }, clip: true, deleteAfter: true);
    }

    void IPhoneLink.SendFiles(string[] paths, string dir) => SendFiles(paths, dir);

    /// Files (folders zipped) to the phone's Downloads/PhoneCast or [dir]; [clip] = a picture for its clipboard.
    void SendFiles(string[] paths, string dir = null, bool clip = false, bool deleteAfter = false)
    {
        var h = hub;
        if (h == null || !hubUp)
        {
            // regular files for the default folder only (no clips, temp files or custom phone paths): offer to send when the phone is back
            if (!clip && !deleteAfter && string.IsNullOrEmpty(dir) && QueueOffline(paths)) return;
            Banners.Info(tr("The phone isn't linked"), tr("Open PhoneCast on the phone; the link connects by itself."));
            if (deleteAfter) foreach (var x in paths) Files.DeleteTemp(x);
            return;
        }
        Files.Send(h, paths, dir, clip, deleteAfter);
    }

    readonly Outbox outbox = new();

    /// Phone offline: after an explicit yes, keeps the files (path + size + time, not a copy) for the pinned phone.
    /// False = nothing could be queued, the caller shows the usual "not linked" notice.
    bool QueueOffline(string[] paths)
    {
        var key = Settings.Str("phoneKey");
        if (key == null) return false;
        outbox.Excluded = p => p.StartsWith(Files.TempRoot, StringComparison.Ordinal);
        var items = outbox.Prepare(paths, out var rejected);
        if (items.Count == 0) return false;
        var names = string.Join("\n", items.Take(5).Select(i => "• " + i.Name)) + (items.Count > 5 ? "\n…" : "");
        var text = tr("The phone isn't linked. Send these {0} file(s) when the same phone reconnects?", items.Count) + "\n\n" + names
            + "\n\n" + tr("Only if they're unchanged by then; they stay on this PC until then.")
            + (rejected > 0 ? "\n" + tr("{0} other item(s) can't be queued (folders, links, too big or too many).", rejected) : "");
        Ui.Post(async () =>
        {
            if (!await Dialogs.Confirm(text, tr("Send later"))) return;
            int kept = outbox.Add(key, items);
            if (kept > 0) Banners.Info(tr("Waiting for the phone"), tr("{0} file(s) will be sent when it reconnects.", kept));
        });
        return true;
    }

    /// Right after the pinned phone logged in: sends what was queued for it, skipping files that changed.
    void DeliverOutbox(HubLink h)
    {
        var ready = outbox.Take(Settings.Str("phoneKey"), out var skipped);
        if (ready.Count > 0) { Banners.Info(tr("Sending queued files"), tr("{0} file(s) to {1}", ready.Count, h.PhoneName)); Files.Send(h, ready.ToArray()); }
        if (skipped > 0) Banners.Info(tr("Queued files skipped"), tr("{0} file(s) changed, vanished or waited too long.", skipped));
    }

    /// The mirror window: show it if connected, else ask the phone to share and connect when it does.
    public void Mirror() => Post(() =>
    {
        mirrorDismissed = false;
        if (stateText == "Connected") { ShowMirrorWindow(); return; }
        StartMirror(request: true);
    });

    bool mirrorShown, mirrorDismissed, castAsked;

    void StartMirror(bool request)
    {
        if (LoginPin == null) { Ui.Post(() => MainForm.Open("settings")); return; }
        if (request && hubUp) { castAsked = true; hub?.Send(HubLink.CastRequest, Array.Empty<byte>()); }
        SetMessage(tr("Waiting for the phone…\nAllow screen sharing on the phone (Start sharing)."));
        ShowMirrorWindow();
        wantConnected = true; wifiIndex = 0;
        ConnectSaved();
    }

    void ShowMirrorWindow()
    {
        if (!mirrorShown) { mirrorShown = true; Sdl.SDL_ShowWindow(win); WindowIcon(iconConnected); }
        Sdl.SDL_RaiseWindow(win);
        if (Hypr.Available) Hypr.Dispatch("focuswindow class:phonecast-mirror", "hl.dsp.focus({ window = \"class:phonecast-mirror\" })");
    }

    /// The mirror window's close button: hide it and stop the mirror (PhoneCast keeps running).
    void HideMirrorWindow()
    {
        mirrorDismissed = true;
        if (mode != Mode.Normal) SetMode(Mode.Normal);
        if (Recorder.Shared.Recording) Recorder.Shared.Stop();
        if (fullscreen) ToggleFullScreen();
        SaveWindow();
        Sdl.SDL_HideWindow(win);
        mirrorShown = false;
        Disconnect();
        Ui.Post(() => Store.Shared.Fire("status"));
    }

    public bool MirrorConnected => stateText == "Connected";
    public bool Recording => Recorder.Shared.Recording;
    public void ToggleRecording() => Post(ToggleRecord);
    void IPhoneLink.ShowPairing() => Post(ShowPairing);
    void IPhoneLink.BeginQrPairing() => Post(() =>
    {
        Settings.Set("qrPaired", true);
        qrRejected = false; hubQrRejected = false; wifiIndex = 0;
        ConnectSaved();
    });
    void IPhoneLink.ShowConnect() => Post(() => ShowConnect());
    string IPhoneLink.PairCode() => PairCode();
    public void ForgetPhoneKey() { Settings.Remove("phoneKey"); outbox.Clear(); Post(() => { hub?.Close(); hubRetryAt = 0; }); }
    public void NewPairCode()
    {
        Settings.Remove("pairId"); Settings.Remove("pairKey"); Settings.Set("qrPaired", false);
        Post(ShowPairing);
    }
    public void Quit() => Post(() => { var q = new Sdl.Event { type = Sdl.QUIT }; Sdl.SDL_PushEvent(ref q); });

    // ---------- the mirror window's menu / shortcuts ----------

    void SendClipboard() => Ui.Post(ClipboardSync.SendNow);
    void SendFilesDialog() => Ui.Post(() => MainForm.PickFiles(tr("Send files to the phone"))
        .ContinueWith(t => { if (t.Result is string[] f) Post(() => SendFiles(f)); }));
    void RingPhone() => Ui.Post(() => Store.Shared.Ring(!Store.Shared.Ringing));
    void MediaCmd(string a) => Ui.Post(() => Store.Shared.MediaCmd(a));

    void HubShutdown()
    {
        screen?.Stop();
        KeepAwake.Shared.StopOnQuit();
        Advanced.StopAll();
        hub?.Close();
        MainForm.Quitting = true;
        var done = new ManualResetEventSlim();
        Ui.Post(() => { Tray.Stop(); done.Set(); });
        done.Wait(1000);
    }
}
