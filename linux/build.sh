#!/bin/bash
# Builds PhoneCast for Linux (x64) from macOS/Linux/Windows with the .NET 8+ SDK. Self-contained: the PC needs no .NET.
# Uses the distribution's FFmpeg, SDL2 (sdl2-compat), libusb, gpu-screen-recorder, wl-clipboard (see install.sh).
# Output: linux/out/phonecast/ and linux/out/PhoneCast-linux-x64.tar.gz.
set -euo pipefail
cd "$(dirname "$0")"
DOTNET=${DOTNET:-$(command -v dotnet || echo ~/.dotnet/dotnet)}
rm -rf out
"$DOTNET" publish PhoneCast -c Release -r linux-x64 --self-contained true \
  -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true \
  -p:DebugType=none -o out/phonecast -v q
cp install.sh out/phonecast/ 2>/dev/null || true
chmod +x out/phonecast/phonecast out/phonecast/install.sh 2>/dev/null || true
COPYFILE_DISABLE=1 tar --no-xattrs --no-mac-metadata -C out -czf out/PhoneCast-linux-x64.tar.gz phonecast
echo "built: $(pwd)/out/PhoneCast-linux-x64.tar.gz ($(du -h out/PhoneCast-linux-x64.tar.gz | cut -f1))"
