using Avalonia;
using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;
using QRCoder;

namespace PhoneCast;

/// Small modal windows: questions, the pairing QR code, the connect form, the update pop-up.
static class Dialogs
{
    /// A dialog window with [body] and OK / Cancel; true on OK. UI thread.
    public static Task<bool> Ask(string title, Control body, string ok, string cancel = null, Window owner = null)
    {
        var tcs = new TaskCompletionSource<bool>();
        var w = new Window
        {
            Title = title, SizeToContent = SizeToContent.WidthAndHeight, CanResize = false, Background = Ui.B(Ui.CardBg),
            WindowStartupLocation = WindowStartupLocation.CenterOwner, ShowInTaskbar = false, MinWidth = 360,
        };
        Tray.SetFormIcon(w);
        bool result = false;
        var okB = Ui.Button(ok, () => { result = true; w.Close(); }, primary: true);
        okB.IsDefault = true;
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 14, 0, 0) };
        if (cancel != null || ok != tr("OK"))
        {
            var c = Ui.Button(cancel ?? tr("Cancel"), () => w.Close());
            c.IsCancel = true;
            buttons.Children.Add(c);
        }
        buttons.Children.Add(okB);
        w.Content = new StackPanel { Margin = new Thickness(20, 16), MaxWidth = 560, Children = { body, buttons } };
        w.KeyDown += (_, e) => { if (e.Key == Key.Escape) w.Close(); };
        w.Closed += (_, _) => tcs.TrySetResult(result);
        owner ??= Ui.ActiveWindow;
        if (owner != null && owner.IsVisible) w.ShowDialog(owner); else w.Show();
        w.Activate();
        return tcs.Task;
    }

    public static Task<bool> Ask(string title, string text, string ok, string cancel = null) =>
        Ask(title, new SelectableTextBlock { Text = text, TextWrapping = TextWrapping.Wrap, FontSize = Ui.Body, MaxWidth = 520, Foreground = Ui.B(Ui.Text) }, ok, cancel);

    public static Task<bool> Confirm(string text, string ok) => Ask("PhoneCast", text, ok, tr("Cancel"));

    /// From another thread (the mirror's): shows the question on the UI thread and waits for the answer.
    /// On the UI thread it can't wait: shows it and returns false.
    public static bool AskSync(string title, string text, string ok, string cancel)
    {
        if (Ui.OnUiThread) { _ = Ask(title, text, ok, cancel); return false; }
        var done = new ManualResetEventSlim();
        bool r = false;
        Ui.Post(async () => { try { r = await Ask(title, text, ok, cancel); } finally { done.Set(); } });
        done.Wait();
        return r;
    }

    /// Runs an async dialog on the UI thread from another thread and waits for it.
    public static T Wait<T>(Func<Task<T>> dialog)
    {
        if (Ui.OnUiThread) throw new InvalidOperationException("Dialogs.Wait on the UI thread");
        var done = new ManualResetEventSlim();
        T r = default;
        Ui.Post(async () => { try { r = await dialog(); } catch (Exception e) { App.Log("dialog: " + e); } finally { done.Set(); } });
        done.Wait();
        return r;
    }

    // ---------- pairing: this PC's QR code ----------

    public static Task<bool> Pair(string code)
    {
        using var gen = new QRCodeGenerator();
        using var data = gen.CreateQrCode(code, QRCodeGenerator.ECCLevel.M);
        var png = new PngByteQRCode(data).GetGraphic(8, new byte[] { 0, 0, 0 }, new byte[] { 255, 255, 255 }, true);
        using var ms = new MemoryStream(png);
        var body = Ui.Column(
            Ui.Label(tr("On the phone: open PhoneCast → Settings → Scan computer's QR code, and point the camera at this code. Then click Done. No PIN needed afterwards, and both sides check each other."), Ui.Body, null, 400),
            new Border { Background = Brushes.White, Padding = new Thickness(10), CornerRadius = new CornerRadius(8), Margin = new Thickness(0, 12), HorizontalAlignment = HorizontalAlignment.Center,
                Child = new Image { Source = new Avalonia.Media.Imaging.Bitmap(ms), Width = 320, Height = 320 } },
            Ui.Label(tr("Keep this code private: it works like a password for this PC."), Ui.Small, Ui.Sub, 400));
        return Ask(tr("Pair this PC with your phone"), body, tr("Done"), tr("Cancel"));
    }

    // ---------- connect: PIN / address / Tailscale / relay ----------

    public sealed record ConnectResult(string Service, string Host, string Pin, string Tailnet, bool Relay);
    const string ByIp = "IP address below";

    public static async Task<ConnectResult> Connect(List<string> found)
    {
        var items = found.Concat(new[] { tr(ByIp) }).ToList();
        var saved = Settings.Str("service");
        var phone = new ComboBox { ItemsSource = items, Width = 380, Margin = new Thickness(0, 2, 0, 6) };
        phone.SelectedIndex = saved != null && found.Contains(saved) ? found.IndexOf(saved) : found.Count > 0 && Settings.Str("host") == null ? 0 : items.Count - 1;
        TextBox Box(string ph, string v) => new() { Watermark = ph, Text = v ?? "", Width = 380, Margin = new Thickness(0, 2, 0, 6) };
        var host = Box(tr("e.g. 192.168.1.57 (shown in the phone app)"), Settings.Str("host"));
        var pin = Box(tr("6-digit PIN from the phone app (not needed after QR pairing)"), Settings.Str("pin"));
        var tail = Box(tr("optional, e.g. 100.64.0.10 — used when Wi-Fi can't reach it"), Settings.Str("tailnetHost"));
        var relay = Ui.Check(tr("Connect over the internet when the phone isn't on this Wi-Fi (PhoneCast relay, no Tailscale needed, end-to-end encrypted; link once on the same Wi-Fi first)"), Settings.Bool("relayOn", true), _ => { });
        var body = Ui.Column(
            Ui.Label(tr("Open PhoneCast on the phone and tap Start sharing. Phones on this Wi-Fi show up automatically; a phone plugged in by USB cable is used first. Easier and safer than the PIN: Pair with QR code."), Ui.Body, null, 400),
            Ui.Label(tr("Phone:")), phone, Ui.Label(tr("IP address:")), host, Ui.Label(tr("PIN:")), pin, Ui.Label(tr("Tailscale address of the phone:")), tail, relay);
        if (!await Ask(tr("Connect to your phone"), body, tr("Connect"), tr("Cancel"))) return null;
        var svc = phone.SelectedIndex >= 0 && phone.SelectedIndex < found.Count ? found[phone.SelectedIndex] : null;
        return new ConnectResult(svc, (host.Text ?? "").Trim(), (pin.Text ?? "").Trim(), (tail.Text ?? "").Trim(), relay.IsChecked == true);
    }
}
