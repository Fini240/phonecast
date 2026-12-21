#!/bin/sh
# PhoneCast for Mac or Linux, in one line:
#   curl -fsSL https://raw.githubusercontent.com/Fini240/phonecast/main/install.sh | sh
# Downloads the newest release, puts PhoneCast in Applications and opens it. A download made this way isn't
# marked as "from the internet", so macOS doesn't block the app (it isn't notarized by Apple).
set -e

# ---------- Linux (x86-64): ~/.local/share/phonecast/app, `phonecast` in ~/.local/bin, cable access via udev
if [ "$(uname -s)" = "Linux" ]; then
  if [ "$(uname -m)" != "x86_64" ]; then echo "Pockdoor for Linux needs an x86-64 PC."; exit 1; fi
  URL="https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast-linux-x64.tar.gz"
  APP="${XDG_DATA_HOME:-$HOME/.local/share}/phonecast/app"
  TMP=$(mktemp -d)
  trap 'rm -rf "$TMP"' EXIT
  echo "Downloading Pockdoor…"
  curl -fL --progress-bar "$URL" -o "$TMP/pc.tar.gz"
  mkdir -p "$TMP/x" && tar xzf "$TMP/pc.tar.gz" -C "$TMP/x" --strip-components=1
  [ -x "$TMP/x/phonecast" ] || { echo "The download doesn't contain Pockdoor."; exit 1; }
  pkill -x phonecast 2>/dev/null && sleep 1 || true
  rm -rf "$APP" && mkdir -p "$(dirname "$APP")" && mv "$TMP/x" "$APP"
  mkdir -p "$HOME/.local/bin" && ln -sf "$APP/phonecast" "$HOME/.local/bin/phonecast"
  echo "Pockdoor is installed in $APP (command: phonecast)."

  # what it needs from the system (SDL2 window, FFmpeg decoding, libusb for the cable, tmux for Agents)
  missing=""
  for lib in libSDL2-2.0.so.0 libavcodec.so libusb-1.0.so.0; do
    ldconfig -p 2>/dev/null | grep -q "$lib" || missing="$missing $lib"
  done
  command -v tmux >/dev/null || missing="$missing tmux"
  if [ -n "$missing" ]; then
    echo "Missing:$missing"
    if command -v pacman >/dev/null; then echo "  Install them with: sudo pacman -S --needed sdl2 ffmpeg libusb tmux"
    elif command -v apt-get >/dev/null; then echo "  Install them with: sudo apt install libsdl2-2.0-0 ffmpeg libusb-1.0-0 tmux"
    elif command -v dnf >/dev/null; then echo "  Install them with: sudo dnf install SDL2 ffmpeg-free libusb1 tmux"; fi
  fi

  # the USB cable mode talks to the phone directly: let the logged-in user open Android phones (Open Accessory)
  RULE=/etc/udev/rules.d/70-phonecast.rules
  if [ ! -f "$RULE" ] && [ -z "$PHONECAST_NO_UDEV" ]; then
    echo "For the USB cable mode Pockdoor needs a udev rule (asks for your password once; Ctrl+C skips it)."
    if printf '%s\n' \
      '# Pockdoor: the logged-in user may open Android phones over USB (cable mode / Android Open Accessory)' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="04e8", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="2717", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="22b8", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="2a70", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="0fce", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="12d1", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="22d9", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ATTR{idVendor}=="2d95", TAG+="uaccess"' \
      'SUBSYSTEM=="usb", ENV{ID_USB_INTERFACES}=="*:ff4201:*", TAG+="uaccess"' \
      | sudo tee "$RULE" >/dev/null; then
      sudo udevadm control --reload-rules && sudo udevadm trigger --subsystem-match=usb || true
      echo "Cable access set up (replug the phone if it's connected)."
    else
      echo "Skipped: Pockdoor still works over Wi-Fi and Tailscale; the cable can be set up later by running this again."
    fi
  fi
  # a firewall (ufw) drops the phone's mDNS answers, so PhoneCast can't find the phone on Wi-Fi
  if command -v ufw >/dev/null && systemctl is-active -q ufw 2>/dev/null && [ -z "$PHONECAST_NO_FIREWALL" ]; then
    echo "ufw is on: allowing the phone's mDNS answers (UDP from port 5353) so Pockdoor can find it."
    sudo ufw allow proto udp from any port 5353 comment "Pockdoor: mDNS answers (find the phone)" >/dev/null \
      || echo "Skipped. Without it, enter the phone's address by hand (Connect dialog) or use the relay/Tailscale."
  fi
  if [ -z "$PHONECAST_NO_OPEN" ]; then
    echo "Opening it: the setup assistant takes you through the rest."
    (setsid "$APP/phonecast" >/dev/null 2>&1 &) || true
  fi
  exit 0
fi

URL="https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast-mac-arm64.zip"
DIR="${PHONECAST_DIR:-/Applications}"
if [ "$(uname -m)" != "arm64" ]; then echo "Pockdoor needs a Mac with Apple Silicon (M1 or newer)."; exit 1; fi
# Applications not writable (standard user): the own Applications folder instead
if [ ! -w "$DIR" ]; then DIR="$HOME/Applications"; mkdir -p "$DIR"; fi
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
echo "Downloading Pockdoor…"
curl -fL --progress-bar "$URL" -o "$TMP/PhoneCast.zip"
ditto -x -k "$TMP/PhoneCast.zip" "$TMP"
[ -d "$TMP/PhoneCast.app" ] || { echo "The download doesn't contain PhoneCast.app."; exit 1; }
if [ -z "$PHONECAST_NO_OPEN" ]; then osascript -e 'quit app id "de.finn.phonecast.mac"' >/dev/null 2>&1 || true; fi
rm -rf "$DIR/PhoneCast.app"
mv "$TMP/PhoneCast.app" "$DIR/"
xattr -dr com.apple.quarantine "$DIR/PhoneCast.app" 2>/dev/null || true
echo "Pockdoor is installed in $DIR."
if [ -z "$PHONECAST_NO_OPEN" ]; then echo "Opening it: the setup assistant takes you through the rest."; open "$DIR/PhoneCast.app"; fi
