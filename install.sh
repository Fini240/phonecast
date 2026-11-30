#!/bin/sh
# PhoneCast for Mac, in one line:
#   curl -fsSL https://raw.githubusercontent.com/Fini240/phonecast/main/install.sh | sh
# Downloads the newest release, puts PhoneCast in Applications and opens it. A download made this way isn't
# marked as "from the internet", so macOS doesn't block the app (it isn't notarized by Apple).
set -e
URL="https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast-mac-arm64.zip"
DIR="${PHONECAST_DIR:-/Applications}"
if [ "$(uname -m)" != "arm64" ]; then echo "PhoneCast needs a Mac with Apple Silicon (M1 or newer)."; exit 1; fi
# Applications not writable (standard user): the own Applications folder instead
if [ ! -w "$DIR" ]; then DIR="$HOME/Applications"; mkdir -p "$DIR"; fi
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
echo "Downloading PhoneCast…"
curl -fL --progress-bar "$URL" -o "$TMP/PhoneCast.zip"
ditto -x -k "$TMP/PhoneCast.zip" "$TMP"
[ -d "$TMP/PhoneCast.app" ] || { echo "The download doesn't contain PhoneCast.app."; exit 1; }
if [ -z "$PHONECAST_NO_OPEN" ]; then osascript -e 'quit app "PhoneCast"' >/dev/null 2>&1 || true; fi
rm -rf "$DIR/PhoneCast.app"
mv "$TMP/PhoneCast.app" "$DIR/"
xattr -dr com.apple.quarantine "$DIR/PhoneCast.app" 2>/dev/null || true
echo "PhoneCast is installed in $DIR."
if [ -z "$PHONECAST_NO_OPEN" ]; then echo "Opening it: the setup assistant takes you through the rest."; open "$DIR/PhoneCast.app"; fi
