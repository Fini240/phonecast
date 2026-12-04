using System.Runtime.InteropServices;
using System.Text;

namespace PhoneCast;

/// libc, uinput (virtual mouse and keyboard, no root: the user is in the "input" group), evdev (reading and grabbing
/// the real keyboard and mouse) and xkbcommon (which key types which character on this keyboard layout).
static unsafe class LNative
{
    [DllImport("libc", SetLastError = true)] public static extern int open(string path, int flags);
    [DllImport("libc", SetLastError = true)] public static extern int close(int fd);
    [DllImport("libc", SetLastError = true)] public static extern nint read(int fd, void* buf, nint n);
    [DllImport("libc", SetLastError = true)] public static extern nint write(int fd, void* buf, nint n);
    [DllImport("libc", SetLastError = true)] public static extern int ioctl(int fd, ulong req, nint arg);
    [DllImport("libc", SetLastError = true)] public static extern int ioctl(int fd, ulong req, void* arg);
    [DllImport("libc")] public static extern uint getuid();
    [DllImport("libc", SetLastError = true)] public static extern int poll(PollFd* fds, ulong n, int timeout);

    [StructLayout(LayoutKind.Sequential)] public struct PollFd { public int fd; public short events, revents; }

    public const int O_RDONLY = 0, O_WRONLY = 1, O_RDWR = 2, O_NONBLOCK = 0x800, O_CLOEXEC = 0x80000;

    // input_event on 64-bit: struct timeval (16 bytes) + u16 type + u16 code + s32 value
    [StructLayout(LayoutKind.Sequential)] public struct InputEvent { public long sec, usec; public ushort type, code; public int value; }
    public const ushort EV_SYN = 0, EV_KEY = 1, EV_REL = 2, EV_ABS = 3, EV_MSC = 4;
    public const ushort SYN_REPORT = 0, REL_X = 0, REL_Y = 1, REL_HWHEEL = 6, REL_WHEEL = 8, REL_WHEEL_HI_RES = 11, REL_HWHEEL_HI_RES = 12;
    public const ushort ABS_X = 0, ABS_Y = 1;
    public const ushort BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112, BTN_SIDE = 0x113, BTN_EXTRA = 0x114;

    // ioctl numbers: _IOW('U', n, int) = 0x40045500 | n; _IO('U', n) = 0x5500 | n
    const ulong UI_DEV_CREATE = 0x5501, UI_DEV_DESTROY = 0x5502, UI_DEV_SETUP = 0x405c5503, UI_ABS_SETUP = 0x401c5504;
    const ulong UI_SET_EVBIT = 0x40045564, UI_SET_KEYBIT = 0x40045565, UI_SET_RELBIT = 0x40045566, UI_SET_ABSBIT = 0x40045567, UI_SET_PROPBIT = 0x4004556e;
    public const ulong EVIOCGRAB = 0x40044590;
    public static ulong EVIOCGNAME(int len) => 0x80004506UL | ((ulong)len << 16);
    public static ulong EVIOCGBIT(int ev, int len) => 0x80004520UL | (ulong)ev | ((ulong)len << 16);

    [StructLayout(LayoutKind.Sequential)]
    struct UinputSetup { public ushort bustype, vendor, product, version; public fixed byte name[80]; public uint ff_effects_max; }
    [StructLayout(LayoutKind.Sequential)]
    struct UinputAbsSetup { public ushort code; public ushort pad; public int value, minimum, maximum, fuzz, flat, resolution; }

    /// A virtual input device. [keys]/[rels]: codes it can send; [absMax]: an absolute pointer 0..max on X and Y.
    public sealed class Uinput : IDisposable
    {
        public readonly int Fd;
        readonly object gate = new();
        public Uinput(string name, IEnumerable<int> keys, IEnumerable<int> rels = null, (int x, int y)? absMax = null)
        {
            Fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
            if (Fd < 0) throw new IOException($"can't open /dev/uinput (errno {Marshal.GetLastPInvokeError()}); is this user in the 'input' group?");
            ioctl(Fd, UI_SET_EVBIT, EV_KEY);
            foreach (var k in keys) ioctl(Fd, UI_SET_KEYBIT, k);
            if (rels != null) { ioctl(Fd, UI_SET_EVBIT, EV_REL); foreach (var r in rels) ioctl(Fd, UI_SET_RELBIT, r); }
            if (absMax is (int mx, int my))
            {
                ioctl(Fd, UI_SET_EVBIT, EV_ABS);
                ioctl(Fd, UI_SET_ABSBIT, ABS_X); ioctl(Fd, UI_SET_ABSBIT, ABS_Y);
                var ax = new UinputAbsSetup { code = ABS_X, maximum = mx };
                var ay = new UinputAbsSetup { code = ABS_Y, maximum = my };
                ioctl(Fd, UI_ABS_SETUP, &ax); ioctl(Fd, UI_ABS_SETUP, &ay);
            }
            var s = new UinputSetup { bustype = 0x06 /* BUS_VIRTUAL */, vendor = 0x5043, product = 0x4341, version = 1 };
            var nb = Encoding.ASCII.GetBytes(name);
            for (int i = 0; i < Math.Min(79, nb.Length); i++) s.name[i] = nb[i];
            if (ioctl(Fd, UI_DEV_SETUP, &s) < 0 || ioctl(Fd, UI_DEV_CREATE, 0) < 0)
                throw new IOException($"uinput setup failed (errno {Marshal.GetLastPInvokeError()})");
        }

        public void Emit(ushort type, ushort code, int value)
        {
            var e = new InputEvent { type = type, code = code, value = value };
            lock (gate) write(Fd, &e, sizeof(InputEvent));
        }
        public void Sync() => Emit(EV_SYN, SYN_REPORT, 0);
        public void Dispose() { try { ioctl(Fd, UI_DEV_DESTROY, 0); close(Fd); } catch { } }
    }

    /// The name of an evdev device.
    public static string DeviceName(int fd)
    {
        var b = stackalloc byte[256];
        int n = ioctl(fd, EVIOCGNAME(256), b);
        return n > 0 ? Encoding.UTF8.GetString(b, Math.Max(0, n - 1)).TrimEnd('\0') : "";
    }

    /// Whether an evdev device supports event type [ev] with code [code].
    public static bool HasBit(int fd, int ev, int code)
    {
        var b = stackalloc byte[96];
        int n = ioctl(fd, EVIOCGBIT(ev, 96), b);
        return n > code / 8 && (b[code / 8] & (1 << (code % 8))) != 0;
    }

    // ---------- xkbcommon: characters -> key codes for the current layout ----------

    [DllImport("libxkbcommon.so.0")] static extern IntPtr xkb_context_new(int flags);
    [DllImport("libxkbcommon.so.0")] static extern IntPtr xkb_keymap_new_from_names(IntPtr ctx, ref RuleNames names, int flags);
    [DllImport("libxkbcommon.so.0")] static extern IntPtr xkb_state_new(IntPtr keymap);
    [DllImport("libxkbcommon.so.0")] static extern void xkb_state_unref(IntPtr state);
    [DllImport("libxkbcommon.so.0")] static extern int xkb_state_update_mask(IntPtr state, uint depressed, uint latched, uint locked, uint dl, uint ll, uint lockedLayout);
    [DllImport("libxkbcommon.so.0")] static extern uint xkb_state_key_get_utf32(IntPtr state, uint key);
    [DllImport("libxkbcommon.so.0")] static extern uint xkb_keymap_mod_get_index(IntPtr keymap, string name);
    [StructLayout(LayoutKind.Sequential)] struct RuleNames { public IntPtr rules, model, layout, variant, options; }

    /// For each character the layout types: the evdev key code and the modifiers needed (1 shift, 2 AltGr).
    public static Dictionary<char, (int key, int mods)> CharMap(string layout, string variant)
    {
        var map = new Dictionary<char, (int, int)>();
        try
        {
            var ctx = xkb_context_new(0);
            var names = new RuleNames { layout = Marshal.StringToHGlobalAnsi(layout), variant = Marshal.StringToHGlobalAnsi(variant ?? "") };
            var km = xkb_keymap_new_from_names(ctx, ref names, 0);
            if (km == IntPtr.Zero) return map;
            uint shift = 1u << (int)xkb_keymap_mod_get_index(km, "Shift");
            uint altgr = 1u << (int)xkb_keymap_mod_get_index(km, "Mod5");
            foreach (var (mods, mask) in new[] { (0, 0u), (1, shift), (2, altgr), (3, shift | altgr) })
            {
                var st = xkb_state_new(km);
                xkb_state_update_mask(st, mask, 0, 0, 0, 0, 0);
                for (int code = 1; code < 128; code++)
                {
                    uint u = xkb_state_key_get_utf32(st, (uint)code + 8);   // xkb key codes = evdev + 8
                    if (u is > 0 and < 0xFFFF && !map.ContainsKey((char)u)) map[(char)u] = (code, mods);
                }
                xkb_state_unref(st);
            }
        }
        catch (Exception e) { App.Log("xkb: " + e.Message); }
        return map;
    }

    // ---------- key code tables ----------

    /// USB HID usage (keyboard page) -> evdev key code (the kernel's hid-input table).
    public static readonly int[] HidToEvdev = BuildHid();
    static int[] BuildHid()
    {
        var t = new int[256];
        int[] a = {
            0,0,0,0,30,48,46,32,18,33,34,35,23,36,37,38,50,49,24,25,16,19,31,20,22,47,17,45,21,44,2,3,
            4,5,6,7,8,9,10,11,28,1,14,15,57,12,13,26,27,43,43,39,40,41,51,52,53,58,59,60,61,62,63,64,
            65,66,67,68,87,88,99,70,119,110,102,104,111,107,109,106,105,108,103,69,98,55,74,78,96,79,80,81,75,76,77,71,
            72,73,82,83,86,127,116,117,183,184,185,186,187,188,189,190,191,192,193,194,134,138,130,132,128,129,131,137,133,135,136,113,
            115,114,0,0,0,121,0,89,93,124,92,94,95,0,0,0,122,123,90,91,85,0,0,0,0,0,0,0,111,0,0,0,
        };
        Array.Copy(a, t, a.Length);
        // modifiers 0xE0..0xE7: LCtrl LShift LAlt LMeta RCtrl RShift RAlt RMeta
        int[] mods = { 29, 42, 56, 125, 97, 54, 100, 126 };
        for (int i = 0; i < 8; i++) t[0xE0 + i] = mods[i];
        return t;
    }

    public static readonly Dictionary<int, int> EvdevToHid = BuildRev();
    static Dictionary<int, int> BuildRev()
    {
        var d = new Dictionary<int, int>();
        for (int h = 0; h < 256; h++) if (HidToEvdev[h] != 0 && !d.ContainsKey(HidToEvdev[h])) d[HidToEvdev[h]] = h;
        return d;
    }

    /// Mac virtual key code -> evdev key code (US positions).
    public static readonly Dictionary<int, int> MacToEvdev = new()
    {
        [0] = 30, [1] = 31, [2] = 32, [3] = 33, [4] = 35, [5] = 34, [6] = 44, [7] = 45, [8] = 46, [9] = 47, [11] = 48, [12] = 16, [13] = 17,
        [14] = 18, [15] = 19, [16] = 21, [17] = 20, [18] = 2, [19] = 3, [20] = 4, [21] = 5, [22] = 7, [23] = 6, [24] = 13, [25] = 10, [26] = 8,
        [27] = 12, [28] = 9, [29] = 11, [30] = 27, [31] = 24, [32] = 22, [33] = 26, [34] = 23, [35] = 25, [36] = 28, [37] = 38, [38] = 36,
        [39] = 40, [40] = 37, [41] = 39, [42] = 43, [43] = 51, [44] = 53, [45] = 49, [46] = 50, [47] = 52, [48] = 15, [49] = 57, [50] = 41,
        [51] = 14, [53] = 1, [76] = 96, [117] = 111, [123] = 105, [124] = 106, [125] = 108, [126] = 103, [115] = 102, [119] = 107,
        [116] = 104, [121] = 109, [122] = 59, [120] = 60, [99] = 61, [118] = 62, [96] = 63, [97] = 64, [98] = 65, [100] = 66,
        [101] = 67, [109] = 68, [103] = 87, [111] = 88,
    };

    /// The character a Mac key code stands for on a US keyboard (letters, digits, punctuation).
    public static readonly Dictionary<int, char> MacToChar = new()
    {
        [0] = 'a', [1] = 's', [2] = 'd', [3] = 'f', [4] = 'h', [5] = 'g', [6] = 'z', [7] = 'x', [8] = 'c', [9] = 'v', [11] = 'b', [12] = 'q',
        [13] = 'w', [14] = 'e', [15] = 'r', [16] = 'y', [17] = 't', [18] = '1', [19] = '2', [20] = '3', [21] = '4', [22] = '6', [23] = '5',
        [24] = '=', [25] = '9', [26] = '7', [27] = '-', [28] = '8', [29] = '0', [30] = ']', [31] = 'o', [32] = 'u', [33] = '[', [34] = 'i',
        [35] = 'p', [37] = 'l', [38] = 'j', [39] = '\'', [40] = 'k', [41] = ';', [42] = '\\', [43] = ',', [44] = '/', [45] = 'n', [46] = 'm',
        [47] = '.', [50] = '`',
    };

    public const int KEY_LEFTCTRL = 29, KEY_LEFTSHIFT = 42, KEY_LEFTALT = 56, KEY_LEFTMETA = 125, KEY_RIGHTALT = 100;
}
