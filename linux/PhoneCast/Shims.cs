// Linux stand-ins for the few Windows-only types the shared files (../../windows/PhoneCast) name, so they
// compile unchanged: System.Drawing.Image/Bitmap (a decoded picture, held as encoded bytes + an Avalonia
// bitmap made on demand) and a UI-thread System.Windows.Forms.Timer.
using Avalonia.Threading;

namespace System.Drawing
{
    public class Image : IDisposable
    {
        public byte[] Bytes { get; protected set; }
        Avalonia.Media.Imaging.Bitmap av;
        public int Width { get; protected set; }
        public int Height { get; protected set; }
        protected Image() { }
        public Image(byte[] encoded)
        {
            Bytes = encoded;
            using var ms = new MemoryStream(encoded);
            av = new Avalonia.Media.Imaging.Bitmap(ms);
            Width = av.PixelSize.Width; Height = av.PixelSize.Height;
        }
        public Avalonia.Media.Imaging.Bitmap Av
        {
            get
            {
                if (av == null && Bytes != null) { using var ms = new MemoryStream(Bytes); av = new Avalonia.Media.Imaging.Bitmap(ms); }
                return av;
            }
        }
        public static Image FromFile(string path) => new(File.ReadAllBytes(path));
        public static Image FromStream(Stream s) { using var ms = new MemoryStream(); s.CopyTo(ms); return new Image(ms.ToArray()); }
        /// PNG bytes (the phone takes PNG or JPEG).
        public byte[] Png()
        {
            if (Bytes != null && Bytes.Length > 8 && Bytes[0] == 0x89 && Bytes[1] == 0x50) return Bytes;
            using var ms = new MemoryStream(); Av.Save(ms); return ms.ToArray();
        }
        public void Save(string path) => File.WriteAllBytes(path, Png());
        public void Dispose() { }
    }
    public class Bitmap : Image
    {
        public Bitmap(Image src) : base(src.Png()) { }
        public Bitmap(byte[] encoded) : base(encoded) { }
    }
}

namespace System.Windows.Forms
{
    public interface IWin32Window { IntPtr Handle { get; } }

    /// WinForms' Timer: Tick on the UI thread.
    public sealed class Timer : IDisposable
    {
        DispatcherTimer t;
        public int Interval { get; set; } = 100;
        public event EventHandler Tick;
        public void Start()
        {
            Dispatcher.UIThread.Post(() =>
            {
                t ??= new DispatcherTimer();
                t.Interval = TimeSpan.FromMilliseconds(Math.Max(1, Interval));
                t.Tick -= OnTick; t.Tick += OnTick;
                t.Start();
            });
        }
        void OnTick(object s, EventArgs e) => Tick?.Invoke(this, e);
        public void Stop() => Dispatcher.UIThread.Post(() => t?.Stop());
        public bool Enabled { get => t?.IsEnabled ?? false; set { if (value) Start(); else Stop(); } }
        public void Dispose() => Stop();
    }
}

namespace System.Windows.Forms
{
    public enum DialogResult { None, OK, Cancel, Abort, Retry, Ignore, Yes, No }
    public enum MessageBoxButtons { OK, OKCancel, AbortRetryIgnore, YesNoCancel, YesNo, RetryCancel }
    public enum MessageBoxIcon { None = 0, Error = 16, Question = 32, Warning = 48, Information = 64 }

    /// WinForms' MessageBox on Avalonia: from the mirror's thread it waits for the answer like a modal box;
    /// on the UI thread it can't wait, so it shows the box and answers OK/Yes/No-at-once (only used for notes there).
    public static class MessageBox
    {
        public static DialogResult Show(string text, string caption = "PhoneCast", MessageBoxButtons b = MessageBoxButtons.OK, MessageBoxIcon i = MessageBoxIcon.None) => Show(null, text, caption, b, i);
        public static DialogResult Show(IWin32Window owner, string text, string caption = "PhoneCast", MessageBoxButtons b = MessageBoxButtons.OK, MessageBoxIcon i = MessageBoxIcon.None)
        {
            var (ok, cancel) = b switch
            {
                MessageBoxButtons.YesNo or MessageBoxButtons.YesNoCancel => (PhoneCast.L10n.tr("Yes"), PhoneCast.L10n.tr("No")),
                MessageBoxButtons.OKCancel or MessageBoxButtons.RetryCancel => (PhoneCast.L10n.tr("OK"), PhoneCast.L10n.tr("Cancel")),
                _ => (PhoneCast.L10n.tr("OK"), (string)null),
            };
            bool yes = PhoneCast.Dialogs.AskSync(caption, text, ok, cancel);
            if (b is MessageBoxButtons.YesNo or MessageBoxButtons.YesNoCancel) return yes ? DialogResult.Yes : DialogResult.No;
            return yes ? DialogResult.OK : DialogResult.Cancel;
        }
    }
}
