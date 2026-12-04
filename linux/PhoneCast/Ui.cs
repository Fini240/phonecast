global using static PhoneCast.L10n;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Controls.ApplicationLifetimes;
using Avalonia.Controls.Primitives;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;
using Avalonia.Styling;
using Avalonia.Threading;

namespace PhoneCast;

/// The PhoneCast window, dialogs and tray icon live on their own UI thread (Avalonia); the mirror's SDL loop runs on the
/// main thread. Everything the UI shows is owned by this thread: other threads hand work over with Ui.Post.
static class Ui
{
    public static int ThreadId { get; private set; }
    static volatile bool ready;
    public static Avalonia.Application AvApp { get; private set; }

    public static void Start(Action started)
    {
        var go = new ManualResetEventSlim();
        var t = new Thread(() =>
        {
            ThreadId = Environment.CurrentManagedThreadId;
            AppBuilder.Configure<AvaloniaApp>()
                .UsePlatformDetect()
                .With(new X11PlatformOptions { EnableIme = true, WmClass = "phonecast" })
                .AfterSetup(b => { AvApp = b.Instance; ready = true; go.Set(); try { started(); } catch (Exception e) { App.Log("ui: " + e); } })
                .StartWithClassicDesktopLifetime(Array.Empty<string>(), ShutdownMode.OnExplicitShutdown);
        }) { IsBackground = true, Name = "ui" };
        t.Start();
        go.Wait(15000);
    }

    public static void Post(Action a)
    {
        if (!ready) return;
        Dispatcher.UIThread.Post(() => { try { a(); } catch (Exception e) { App.Log("ui: " + e); } });
    }

    public static bool OnUiThread => Dispatcher.UIThread.CheckAccess();

    /// Runs [f] on the UI thread and waits for its answer (from another thread).
    public static T Invoke<T>(Func<T> f) => OnUiThread ? f() : Dispatcher.UIThread.Invoke(f);

    // ---------- theme (follows the desktop's dark/light preference) ----------

    public static readonly bool Dark = ReadDark();
    static bool ReadDark()
    {
        try
        {
            var o = Hypr.Run("gsettings", "get org.gnome.desktop.interface color-scheme", 2000);
            if (o != null) return o.Contains("dark");
            var gtk = Hypr.Run("gsettings", "get org.gnome.desktop.interface gtk-theme", 2000);
            if (gtk != null) return gtk.ToLowerInvariant().Contains("dark");
        }
        catch { }
        return true;
    }

    static Color C(byte r, byte g, byte b) => Color.FromRgb(r, g, b);
    public static readonly Color Bg = Dark ? C(28, 28, 30) : C(243, 243, 243);
    public static readonly Color Side = Dark ? C(22, 22, 24) : C(235, 235, 235);
    public static readonly Color CardBg = Dark ? C(40, 40, 43) : Colors.White;
    public static readonly Color Hover = Dark ? C(52, 52, 56) : C(229, 229, 229);
    public static readonly Color Selected = Dark ? C(58, 58, 64) : C(220, 228, 240);
    public static readonly Color Line = Dark ? C(58, 58, 62) : C(222, 222, 222);
    public static readonly Color Text = Dark ? C(240, 240, 240) : C(26, 26, 26);
    public static readonly Color Sub = Dark ? C(165, 165, 170) : C(96, 96, 96);
    public static readonly Color Accent = Dark ? C(96, 165, 250) : C(0, 95, 184);
    public static readonly Color Green = C(48, 180, 100);
    public static readonly Color Orange = C(235, 150, 20);
    public static readonly Color Red = C(225, 70, 70);
    public static readonly Color Mine = Dark ? C(0, 95, 184) : C(0, 103, 192);
    public static readonly Color Theirs = Dark ? C(56, 56, 60) : C(232, 232, 232);
    public static IBrush B(Color c) => new SolidColorBrush(c);

    public static readonly FontFamily Icons = new("avares://phonecast/Assets#Material Icons");
    public const double Body = 13.5, Small = 12, H1 = 24, H2 = 15.5;

    // ---------- small widgets ----------

    public static TextBlock Label(string text, double size = Body, Color? color = null, double maxWidth = 0, bool bold = false)
    {
        var l = new TextBlock { Text = text, FontSize = size, Foreground = B(color ?? Text), TextWrapping = maxWidth > 0 ? TextWrapping.Wrap : TextWrapping.NoWrap, Margin = new Thickness(0, 2), VerticalAlignment = VerticalAlignment.Center };
        if (maxWidth > 0) l.MaxWidth = maxWidth;
        if (bold || size >= H2) l.FontWeight = FontWeight.SemiBold;
        return l;
    }

    public static TextBlock Icon(string glyph, double size = 18, Color? color = null) =>
        new() { Text = glyph, FontFamily = Icons, FontSize = size, Foreground = B(color ?? Accent), VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 8, 0) };

    public static Button Button(string text, Action click, bool primary = false, string glyph = null)
    {
        var b = new Button
        {
            Content = glyph != null && string.IsNullOrEmpty(text) ? Icon(glyph, 18, primary ? Colors.White : Text) : text,
            Margin = new Thickness(0, 4, 8, 4), Padding = new Thickness(12, 5), CornerRadius = new CornerRadius(6), FontSize = Body,
            Cursor = new Cursor(StandardCursorType.Hand),
        };
        if (glyph != null && !string.IsNullOrEmpty(text))
            b.Content = new StackPanel { Orientation = Orientation.Horizontal, Children = { Icon(glyph, 16, primary ? Colors.White : Accent), new TextBlock { Text = text, VerticalAlignment = VerticalAlignment.Center } } };
        if (primary) b.Classes.Add("accent");
        if (click != null) b.Click += (_, _) => { try { click(); } catch (Exception e) { App.Log("ui click: " + e); } };
        return b;
    }

    public static void SetText(Button b, string text) { if (b.Content is string || b.Content == null) b.Content = text; }

    public static CheckBox Check(string text, bool on, Action<bool> changed)
    {
        var c = new CheckBox { Content = new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, MaxWidth = 520 }, IsChecked = on, Margin = new Thickness(0, 2), FontSize = Body };
        c.IsCheckedChanged += (_, _) => changed(c.IsChecked == true);
        return c;
    }

    public static TextBox Input(string placeholder = "", bool multiline = false)
    {
        var t = new TextBox { Watermark = placeholder, FontSize = Body, AcceptsReturn = multiline, TextWrapping = multiline ? TextWrapping.Wrap : TextWrapping.NoWrap, Margin = new Thickness(0, 4, 8, 4), MinWidth = 120 };
        return t;
    }

    public static ComboBox Combo(IEnumerable<string> items, int selected, Action<int> changed)
    {
        var c = new ComboBox { ItemsSource = items.ToList(), SelectedIndex = selected, Margin = new Thickness(0, 4, 8, 4), FontSize = Body, MinWidth = 90 };
        c.SelectionChanged += (_, _) => { if (c.SelectedIndex >= 0) changed(c.SelectedIndex); };
        return c;
    }

    public static WrapPanel Row(params Control[] items)
    {
        var p = new WrapPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 2) };
        foreach (var i in items) if (i != null) p.Children.Add(i);
        return p;
    }

    public static StackPanel Column(params Control[] items)
    {
        var p = new StackPanel { Orientation = Orientation.Vertical };
        foreach (var i in items) if (i != null) p.Children.Add(i);
        return p;
    }

    /// A rounded block with an optional title: the building block of Overview and Settings.
    public static (Border card, StackPanel body) Card(string title = null, string glyph = null, double width = 0)
    {
        var body = new StackPanel { Orientation = Orientation.Vertical, Spacing = 2 };
        if (title != null)
        {
            var row = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 0, 0, 6) };
            if (glyph != null) row.Children.Add(Icon(glyph, 18));
            row.Children.Add(Label(title, H2));
            body.Children.Add(row);
        }
        var b = new Border
        {
            Background = B(CardBg), BorderBrush = B(Line), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(10),
            Padding = new Thickness(16, 12), Margin = new Thickness(0, 0, 12, 12), Child = body,
        };
        if (width > 0) b.Width = width;
        return (b, body);
    }

    /// Centred icon + title + text (+ button) for empty, not-connected and permission states.
    public static Control Placeholder(string glyph, string title, string text, string action = null, Action onAction = null)
    {
        var p = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center, Spacing = 6, MaxWidth = 460 };
        var g = Icon(glyph, 44, Sub); g.HorizontalAlignment = HorizontalAlignment.Center; g.Margin = new Thickness(0, 0, 0, 6);
        p.Children.Add(g);
        var t = Label(title, H2); t.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(t);
        if (!string.IsNullOrEmpty(text)) { var s = Label(text, Body, Sub, 440); s.TextAlignment = TextAlignment.Center; s.HorizontalAlignment = HorizontalAlignment.Center; p.Children.Add(s); }
        if (action != null) { var b = Button(action, onAction, primary: true); b.HorizontalAlignment = HorizontalAlignment.Center; b.Margin = new Thickness(0, 10, 0, 0); p.Children.Add(b); }
        return p;
    }

    public static ContextMenu Menu(params (string text, Action a)[] items)
    {
        var m = new ContextMenu();
        var list = new List<Control>();
        foreach (var (text, a) in items)
        {
            if (text == "-") { list.Add(new Separator()); continue; }
            var mi = new MenuItem { Header = text };
            mi.Click += (_, _) => { try { a(); } catch (Exception e) { App.Log("menu: " + e); } };
            list.Add(mi);
        }
        m.ItemsSource = list;
        return m;
    }

    public static System.Drawing.Image FromBase64(string b64)
    {
        if (string.IsNullOrEmpty(b64)) return null;
        try { return new System.Drawing.Image(Convert.FromBase64String(b64)); } catch { return null; }
    }

    public static string Ago(DateTime t)
    {
        var d = DateTime.Now - t;
        if (d.TotalMinutes < 1) return tr("now");
        if (d.TotalHours < 1) return tr("{0} min", (int)d.TotalMinutes);
        if (t.Date == DateTime.Today) return t.ToString("t");
        if (t.Date == DateTime.Today.AddDays(-1)) return tr("Yesterday");
        if (d.TotalDays < 7) return t.ToString("ddd");
        return t.ToString("d");
    }

    public static DateTime FromMs(long ms) => DateTimeOffset.FromUnixTimeMilliseconds(ms).LocalDateTime;

    public static string Size(long b) => b < 1024 ? $"{b} B" : b < 1 << 20 ? $"{b / 1024.0:0} KB" : b < 1L << 30 ? $"{b / 1048576.0:0.0} MB" : $"{b / 1073741824.0:0.00} GB";

    /// Opens a file, folder or link with the desktop's default app.
    public static void Shell(string target)
    {
        if (string.IsNullOrEmpty(target)) return;
        Hypr.Spawn("xdg-open", target);
    }

    /// Shows a file in the file manager, selected (FileManager1 over D-Bus), else opens its folder.
    public static void Reveal(string path)
    {
        var uri = new Uri(path).AbsoluteUri;
        if (Hypr.Run("gdbus", $"call --session --dest org.freedesktop.FileManager1 --object-path /org/freedesktop/FileManager1 --method org.freedesktop.FileManager1.ShowItems \"['{uri}']\" \"\"", 3000) == null)
            Shell(Path.GetDirectoryName(path));
    }

    public static Avalonia.Controls.Window ActiveWindow => (AvApp?.ApplicationLifetime as IClassicDesktopStyleApplicationLifetime)?.Windows.FirstOrDefault(w => w.IsActive) ?? MainForm.Instance;
}

sealed class AvaloniaApp : Avalonia.Application
{
    public override void Initialize()
    {
        RequestedThemeVariant = Ui.Dark ? ThemeVariant.Dark : ThemeVariant.Light;
        Styles.Add(new Avalonia.Themes.Fluent.FluentTheme());
        Name = "PhoneCast";
    }
}

/// Material Icons code points used across the window.
static class Glyph
{
    public const string Home = "", Mirror = "", Bell = "", Message = "", Phone = "", Contact = "",
        Photo = "", Folder = "", Apps = "", Transfer = "", Settings = "", Battery = "",
        Pc = "", Network = "", Music = "", Play = "", Pause = "", Next = "", Prev = "",
        Ring = "", Moon = "", Doc = "", Video = "", Up = "", Download = "", Delete = "",
        Refresh = "", Send = "", Add = "", Search = "", Cancel = "", Check = "", Warning = "",
        Lock = "", Globe = "", Power = "", Disconnected = "", Record = "", Gamepad = "", Keyboard = "",
        CallIn = "", CallOut = "", CallMissed = "", CallEnd = "", Agent = "", Script = "";
}
