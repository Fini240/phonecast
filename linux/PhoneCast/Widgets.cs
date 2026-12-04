using System.Text.Json.Nodes;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Controls.Templates;
using Avalonia.Input;
using Avalonia.Layout;
using Avalonia.Media;

namespace PhoneCast;

/// One line of a list (notifications, threads, calls, contacts, files, transfers, devices).
sealed class Row
{
    public string Key;
    public System.Drawing.Image Icon;
    public string Glyph;
    public Color? GlyphColor;
    public string Title, Sub, Right;
    public Color? RightColor;
    public int Badge;
    public bool Bold;
    public double? Progress;
    public object Tag;
}

/// A scrolling list of rows (virtualised): click picks, double-click activates, right-click asks for a menu.
sealed class RowList : ListBox
{
    public event Action<Row> Activated;
    public event Func<Row, ContextMenu> Menu;
    public event Action<Row> Picked;
    public bool Compact;
    bool setting;

    protected override Type StyleKeyOverride => typeof(ListBox);

    public RowList()
    {
        Background = Ui.B(Ui.CardBg);
        CornerRadius = new CornerRadius(10);
        BorderBrush = Ui.B(Ui.Line); BorderThickness = new Thickness(1);
        ItemTemplate = new FuncDataTemplate<Row>((r, _) => r == null ? new TextBlock() : Build(r));
        SelectionChanged += (_, _) => { if (!setting && SelectedItem is Row r) Picked?.Invoke(r); };
        DoubleTapped += (_, e) => { if (SelectedItem is Row r) Activated?.Invoke(r); };
        KeyDown += (_, e) => { if (e.Key == Key.Enter && SelectedItem is Row r) Activated?.Invoke(r); };
    }

    public Row Current => SelectedItem as Row;

    public void SetRows(IEnumerable<Row> rows)
    {
        var key = (SelectedItem as Row)?.Key;
        var list = rows.ToList();
        setting = true;
        ItemsSource = list;
        if (key != null) SelectedItem = list.FirstOrDefault(r => r.Key == key);
        setting = false;
    }

    Control Build(Row r)
    {
        var g = new Grid { ColumnDefinitions = new ColumnDefinitions("Auto,*,Auto"), Margin = new Thickness(4, Compact ? 2 : 4), Background = Brushes.Transparent };
        Control icon;
        if (r.Icon?.Av is Avalonia.Media.Imaging.Bitmap bmp) icon = new Image { Source = bmp, Width = 28, Height = 28, Margin = new Thickness(0, 0, 12, 0) };
        else { var t = Ui.Icon(r.Glyph ?? PhoneCast.Glyph.Doc, 22, r.GlyphColor ?? Ui.Accent); t.Margin = new Thickness(2, 0, 12, 0); t.Width = 28; t.TextAlignment = TextAlignment.Center; icon = t; }
        g.Children.Add(icon);
        var mid = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        var title = new TextBlock { Text = r.Title ?? "", FontSize = Ui.Body, Foreground = Ui.B(Ui.Text), TextTrimming = TextTrimming.CharacterEllipsis, FontWeight = r.Bold ? FontWeight.SemiBold : FontWeight.Normal };
        mid.Children.Add(title);
        if (!string.IsNullOrEmpty(r.Sub) && !Compact)
            mid.Children.Add(new TextBlock { Text = r.Sub.Replace('\n', ' '), FontSize = Ui.Small, Foreground = Ui.B(Ui.Sub), TextTrimming = TextTrimming.CharacterEllipsis });
        if (r.Progress is double p)
            mid.Children.Add(new ProgressBar { Value = p * 100, Maximum = 100, Height = 4, MinHeight = 4, Margin = new Thickness(0, 4, 12, 0) });
        Grid.SetColumn(mid, 1);
        g.Children.Add(mid);
        var right = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(8, 0, 4, 0) };
        if (!string.IsNullOrEmpty(r.Right)) right.Children.Add(new TextBlock { Text = r.Right, FontSize = Ui.Small, Foreground = Ui.B(r.RightColor ?? Ui.Sub), VerticalAlignment = VerticalAlignment.Center });
        if (r.Badge > 0)
            right.Children.Add(new Border
            {
                Background = Ui.B(Ui.Accent), CornerRadius = new CornerRadius(9), MinWidth = 20, Height = 18, Margin = new Thickness(8, 0, 0, 0), Padding = new Thickness(6, 0),
                Child = new TextBlock { Text = r.Badge > 99 ? "99+" : r.Badge.ToString(), FontSize = 11, Foreground = Brushes.White, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center },
            });
        Grid.SetColumn(right, 2);
        g.Children.Add(right);
        g.ContextRequested += (_, e) =>
        {
            SelectedItem = r;
            if (Menu?.Invoke(r) is ContextMenu m) { m.PlacementTarget = g; m.Open(g); }
            e.Handled = true;
        };
        return g;
    }
}

/// Text message bubbles (yours on the right), dates between days, MMS pictures as thumbnails you can click.
sealed class BubbleList : ScrollViewer
{
    readonly StackPanel stack = new() { Margin = new Thickness(12, 8), Spacing = 4 };
    readonly Dictionary<long, System.Drawing.Image> thumbs = new();
    public event Action<JsonObject> PictureClick;

    public BubbleList()
    {
        Content = stack;
        Background = Ui.B(Ui.CardBg);
        HorizontalScrollBarVisibility = Avalonia.Controls.Primitives.ScrollBarVisibility.Disabled;
    }

    public void SetMessages(List<JsonObject> m)
    {
        stack.Children.Clear();
        m ??= new();
        DateTime? last = null;
        foreach (var o in m)
        {
            var d = Ui.FromMs((long?)o["date"] ?? 0);
            if (last == null || d.Date != last.Value.Date || (d - last.Value).TotalHours > 1)
            {
                var dl = Ui.Label(d.Date == DateTime.Today ? d.ToString("t") : d.ToString("g"), Ui.Small, Ui.Sub);
                dl.HorizontalAlignment = HorizontalAlignment.Center; dl.Margin = new Thickness(0, 8, 0, 2);
                stack.Children.Add(dl);
            }
            last = d;
            bool mine = (bool?)o["mine"] ?? false;
            var col = new StackPanel { HorizontalAlignment = mine ? HorizontalAlignment.Right : HorizontalAlignment.Left, Spacing = 2 };
            long id = (long?)o["id"] ?? 0;
            if (!thumbs.TryGetValue(id, out var img)) thumbs[id] = img = Ui.FromBase64((string)o["thumb"]);
            if (img?.Av != null)
            {
                var pic = new Image { Source = img.Av, MaxWidth = 220, Cursor = new Cursor(StandardCursorType.Hand) };
                var obj = o;
                pic.PointerPressed += (_, _) => { if (obj["image"] != null) PictureClick?.Invoke(obj); };
                col.Children.Add(new Border { CornerRadius = new CornerRadius(10), ClipToBounds = true, Child = pic });
            }
            else if (o["image"] != null)
            {
                var obj = o;
                col.Children.Add(Ui.Button(tr("Picture"), () => PictureClick?.Invoke(obj), glyph: Glyph.Photo));
            }
            var text = (string)o["text"] ?? "";
            if (text != "")
            {
                var bg = mine ? Ui.Mine : Ui.Theirs;
                col.Children.Add(new Border
                {
                    Background = Ui.B(bg), Opacity = (bool?)o["sending"] == true ? 0.6 : 1, CornerRadius = new CornerRadius(14), Padding = new Thickness(12, 7),
                    MaxWidth = 460,
                    Child = new SelectableTextBlock { Text = text, TextWrapping = TextWrapping.Wrap, FontSize = Ui.Body, Foreground = mine ? Brushes.White : Ui.B(Ui.Text) },
                });
            }
            stack.Children.Add(col);
        }
        Avalonia.Threading.Dispatcher.UIThread.Post(ScrollToEnd, Avalonia.Threading.DispatcherPriority.Background);
    }
}
