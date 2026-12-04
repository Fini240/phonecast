using System.Runtime.InteropServices;
using FFmpeg.AutoGen;

namespace PhoneCast;

sealed partial class App
{
    public static string Version => typeof(App).Assembly.GetName().Version is { } v ? $"{v.Major}.{v.Minor}.{v.Build}" : "0";
}

/// FFmpeg on Linux: the distribution's libraries (/usr/lib). FFmpeg.AutoGen asks for exact sonames
/// (libavcodec.so.62 …); a newer FFmpeg has higher numbers, so load whichever version is installed.
static class FfmpegLinux
{
    public static void Setup()
    {
        foreach (var lib in ffmpeg.LibraryVersionMap.Keys.ToList())
        {
            int want = ffmpeg.LibraryVersionMap[lib];
            foreach (var v in Enumerable.Range(want, 6).Concat(Enumerable.Range(Math.Max(0, want - 3), 3)))
                if (File.Exists(Path.Combine(ffmpeg.RootPath, $"lib{lib}.so.{v}")))
                {
                    if (v != want) App.Log($"ffmpeg: using lib{lib}.so.{v} (bindings want {want})");
                    ffmpeg.LibraryVersionMap[lib] = v;
                    break;
                }
        }
    }
}
