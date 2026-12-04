using System.Runtime.InteropServices;

namespace PhoneCast;

/// The few SDL calls only the Linux mirror needs (window icon from pixels, clipping under the drawn menu bar).
static unsafe partial class Sdl
{
    [DllImport("SDL2")] public static extern IntPtr SDL_CreateRGBSurfaceWithFormatFrom(IntPtr pixels, int w, int h, int depth, int pitch, uint format);
    [DllImport("SDL2")] public static extern void SDL_SetWindowIcon(IntPtr win, IntPtr surface);
    [DllImport("SDL2")] public static extern void SDL_FreeSurface(IntPtr surface);
    [DllImport("SDL2")] public static extern int SDL_RenderSetClipRect(IntPtr ren, Rect* r);
    [DllImport("SDL2")] static extern IntPtr SDL_GetCurrentVideoDriver();
    public static string VideoDriver() => Marshal.PtrToStringUTF8(SDL_GetCurrentVideoDriver()) ?? "?";
}
