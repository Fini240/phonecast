# PhoneCast

Connects an Android phone and a Mac, similar to LinkMyDroid or Phone Link:

- **Mirror** the phone on the Mac and control it with mouse and keyboard (USB cable or Wi-Fi, with sound),
  and **control the Mac from the phone**.
- **Notifications** from the phone as Mac banners, with reply, clear and open-on-phone.
- **Messages (SMS, and MMS pictures), calls, contacts, photos, phone files and apps** in one Mac window.
- **Files** both ways (folders as .zip), **clipboard** both ways, text and pictures (copy on the phone lands on
  the Mac by itself), and links (a link shared from the phone opens in the Mac's browser).
- **Monitor**: battery, heat and link latency of the phone and the Mac, plus your other machines.
- **Now playing**: the phone's music or video with play/pause and skip, in the menu bar and on Overview.
- **Find my phone**: rings the phone at full volume, even on silent, or shows where it is in Maps.
- **Browser tab to the phone**: the page open in Safari, Chrome, Arc, Brave or Edge opens on the phone (menu bar,
  Overview, or from the phone's Mac tab).
- **Mac Shortcuts on the phone**: your Shortcuts from the Mac's Shortcuts app as buttons on the phone's Mac tab.
- **Stay awake with lid closed**: keeps a MacBook reachable from the phone with the lid shut (`pmset disablesleep`, one password prompt to allow just that command). Turns itself off on low battery, after the chosen time, when the Mac gets too hot, and if PhoneCast quits or crashes. Switch it from the menu bar, Settings or the phone's Mac tab; ☕︎ in the menu bar while it's on.
- **Continue the phone's website on the Mac**: the Overview shows which website the phone's browser has open (Chrome, Samsung Internet, Firefox, Edge, Brave…), with **Open on Mac** (⇧⌘O) and a menu bar item. Read from the address bar by the Mouse & keyboard Accessibility service; only the address, only to the paired Mac. When the address bar shows only the domain (Samsung Internet), PhoneCast takes the full address from the link you tapped to get there, or from a link on the previous page whose text matches the new page title. Pages opened from another app (no tap in the browser) fall back to the domain.
- **Drop an app on the mirror**: an `.apk` dropped on the phone's picture opens Android's installer.
- **Dim while shown**: the phone goes dark while the Mac shows it (battery, heat, privacy); the Mac's picture stays bright.
- **Phone in Finder**: the phone's storage as a drive in Finder (Files → Open in Finder, or the menu bar).
- **Share menu**: Share → **PhoneCast** in Finder (or any app's Share menu) sends files to the phone's Downloads; a shared web link opens on the phone. Turn it on under System Settings → General → Login Items & Extensions → Sharing if it doesn't show.
- **Phone in a browser**: notifications and text messages at `http://<Mac>:27190/phone` (iPad, school laptop).
- **Advanced (USB debugging)**: phone apps in their own Mac windows, the phone's camera in a window, the phone's
  microphone on the Mac, and the phone's screen really off while mirrored (uses scrcpy, see below).
- **Game controllers**: an Xbox, PlayStation or Switch Pro controller on the Mac plays phone games.
- **New screenshots** on the phone land on the Mac (Downloads and clipboard) by themselves.
- **Record the mirror** to a video (⇧⌘R or the record button under the mirror), saved in Movies/PhoneCast.
- **Phone as trackpad & keyboard** for the Mac, without video (saves battery).
- **Do Not Disturb**: when the phone is on Do Not Disturb, the Mac stays quiet too; switch it from the menu bar.
- **Lock the Mac when the phone leaves** (optional, only when nobody is using the Mac).
- **Updates in the app**: "Install update" on the Mac and the phone, Help → Check for updates on Windows.
- **AI agents**: your Claude Code and Codex chats on the Mac in an Agents tab on the phone (and an
  Agents page on the Mac): reply (it interrupts a running turn, like typing in the terminal), send photos,
  stop, answer permission questions, start new chats with the models your CLIs offer, and get notified when
  an agent is done, fails or needs you, with reply and approve right in the notification.
- **Linux too** (0.15, x86-64; built and tested on CachyOS with Hyprland, should run on other Wayland/X11 desktops): everything the Windows app
  does, plus the **Agents** page (Claude Code and Codex, like on the Mac) and **Shortcuts** (scripts on the
  phone's PC tab). See [Linux](#linux).
- **Windows too**: since 0.10 the Windows app does what the Mac app does: the full PhoneCast window (messages,
  calls, contacts, photos, files, apps), the mirror with recording and game controllers, the phone controlling the
  PC, stay awake, continue the phone's website, browser tab to the phone, the phone as a drive in File Explorer,
  Send to → PhoneCast, phone in a browser and Advanced (scrcpy). Not on Windows: the AI agents page and Mac
  Shortcuts. See [windows/README.md](windows/README.md). The phone can be linked to a Mac and a PC at the same
  time: Home shows a card for each, the Mac tab controls the Mac and the PC tab the Windows PC. With both linked the clipboard is shared: copy on the Mac, paste on the PC (and the other way round), text and pictures, passed along by the phone. **Shared keyboard & mouse**: push the pointer over the screen edge that faces the other computer and the keyboard and mouse work that one (Mac → PC and PC → Mac), like Tether built in. The Mac and the PC talk directly on your network (TCP 27196, encrypted with a key only the phone hands out); ⌘ and Ctrl swap places. Arrange it like macOS's Displays settings, on the Mac or the PC (Settings → Shared keyboard & mouse): the PC's real monitors and the Mac on one canvas, drag the Mac against any monitor edge (left, right, above, below) and the pointer crosses exactly there, both ways. Switching rules like Synergy/ShareMouse/Mouse Without Borders (Settings → Switching and speed, on the Mac): switch delay, double-tap the edge, dead corners, only while holding Ctrl, dim the unused computer, mouse and scroll speed both ways, scroll direction turned round per side (the PC wheel on the Mac is by default); Ctrl+Alt+J / ⌃⌥J jumps to the other computer, Ctrl+Alt+L / ⌃⌥L locks the pointer to its screen. Moves are bundled to 250 a second, a ping shows the latency, and a link that stays silent for 5 s lets go of every key. Optional on the Mac: switch off AWDL (AirDrop's radio) while the PC is connected, which stops the Mac's periodic Wi-Fi lag spikes.
- **Meta Quest 3 too** (since 0.13): a headset app (`PhoneCast-Quest.apk`) puts the phone's screen, the Mac's and the PC's screens and the PhoneCast sections in panels around you. See [Meta Quest](#meta-quest).
- **English and German**: the apps follow the device's language.
- **The app icon shows the link**: the little phone's screen is lit while the phone and the computer are
  connected, dark when not (Mac Dock and menu bar, Android home screen, Windows taskbar).

No developer options or USB debugging needed.

**Needs:** a Mac with Apple Silicon and an Android 11+ phone. The release was built and tested on macOS 27.3. Older versions down to macOS 14 are untested and may fail; if so, try building from source.

> **Tested on one setup only:** a Galaxy Z Fold7 (Android 17) with a MacBook on Apple Silicon. Other
> phones should work, but expect rough edges. Please open an issue if something breaks.

## Get started

1. **Install it on your computer** with one line (it downloads the newest version, installs it and opens it):
   - **Mac** (Apple Silicon): open Terminal and paste

         curl -fsSL https://raw.githubusercontent.com/Fini240/phonecast/main/install.sh | sh

   - **Windows** (64-bit): open PowerShell and paste

         irm https://raw.githubusercontent.com/Fini240/phonecast/main/install.ps1 | iex

   - **Linux** (x86-64): open a terminal and paste the same line as on the Mac

         curl -fsSL https://raw.githubusercontent.com/Fini240/phonecast/main/install.sh | sh

2. **Follow the setup assistant** that opens: it shows a QR code that downloads the phone app, then a second
   one that pairs the phone (in the phone app: **Pair a computer**), and checks off the permissions as you allow
   them on the computer and the phone.
3. **Done.** A short tour shows the rest. Updates arrive by themselves: every app tells you when a new version
   is out and installs it with one click.

## Install

The one-line installers above are the easy way. By hand, from the [latest release](https://github.com/Fini240/phonecast/releases/latest):

**Mac:**
1. Unzip `PhoneCast-mac-arm64.zip` and move `PhoneCast.app` to Applications.
2. The app isn't notarized by Apple, so macOS blocks a downloaded copy at first. Allow it once in Terminal
   (the one-line installer doesn't need this):

       xattr -dr com.apple.quarantine /Applications/PhoneCast.app

**Windows (x64):** unzip `PhoneCast-windows-x64.zip` anywhere and start `PhoneCast.exe` (if SmartScreen says
"Windows protected your PC": More info → Run anyway). See [windows/README.md](windows/README.md) for the cable
(USB tethering) and the Ctrl shortcuts.

**Linux (x86-64):** unpack `PhoneCast-linux-x64.tar.gz` (for example to `~/.local/share/phonecast/app`) and start
`phonecast`. It needs SDL2, FFmpeg and libusb from your distribution (`sudo pacman -S --needed sdl2 ffmpeg libusb tmux`).
The one-line installer also adds the udev rule for the USB cable. See [Linux](#linux).

**Meta Quest (optional):** sideload `PhoneCast-Quest.apk`, see [Meta Quest](#meta-quest).

**Phone:**
1. Scan the QR code in the computer's setup assistant, or open
   `https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast.apk` on the phone, and open the download. Android will ask you to allow installing from that app.
   If **Google Play Protect** says "App blocked to protect your device" (with only a "Got it" button):
   Android blocks apps from outside the Play Store that ask for Accessibility access, which PhoneCast
   needs for mouse and keyboard. To install anyway, open the **Play Store** → your profile picture →
   **Play Protect** → ⚙️ → turn off **Scan apps with Play Protect**, install the APK, then turn scanning
   back on. Or install from a computer with USB debugging: `adb install PhoneCast.apk`.
2. Open PhoneCast and tap **Start sharing**. If the dialog offers it, choose **Share entire screen**.

## Phones and accounts

PhoneCast works without an account. Google sign-in is optional and currently in testing.
On Android open **Settings → PhoneCast account**. On Mac open **Settings → Account**.
On Windows or Linux use **Account** next to the phone picker.

1. Choose **Sign in with Google** on both devices. Compare each browser code with the app that opened it. Only approve a login you started.
2. Keep Settings open on the phone. On the computer select the phone and choose **Pair**.
3. Compare the second code on the phone and computer before approving on each. A matching account by itself grants no phone access.

You can also add another phone with QR pairing. The desktop remembers several phones and connects to one at a time. Switching restarts the desktop app. Finish transfers first. Use **Forget** to remove a local phone profile and remove the computer under **Paired computers** on Android. Signing out of Google leaves existing pairings intact. Account discovery works separately from the internet relay allowlist described below.

**Send later.** When disconnected, use **Send files later** on Android or share a file to PhoneCast and choose a QR-paired computer. Android keeps a private copy for up to 24 hours of delivery attempts (8 files, 100 MB each, 200 MB total). Review or cancel under **Settings → Computers → Queued files**. Expired copies are removed on the next queue check. On desktop, confirm the prompt when sending regular files offline. Keep the app open and the files unchanged until that same phone reconnects. Desktop queues are in memory and disappear on quit or switching phones.

**Account data.** The sign-in service checks Google identity and uses a hash of the account identifier to group device names, public keys, platform, last activity and hashed sessions. The browser requests no Drive, Contacts, Calendar or Photos permission. Pairing messages are encrypted between devices and expire after ten minutes. Up to 16 registrations are kept per account, with inactive devices removed after 90 days. You can rename devices, set a group and review the last 20 account events (sign-ins, sign-outs and revocations since the upgrade). Signing out another session removes account access. Remove its local pairing separately to stop phone access. Android can share battery level, charging state and network type while viewing account settings. This is off by default. Other devices see samples for up to a minute and switching it off clears the last sample once the server receives the update. Android can back up video resolution, bitrate and selected agent preferences with a restore preview. The backup is removed when the last account registration is removed. Keep QR and pairing codes private.

**Charging.** Check This phone on Android or Overview on the Mac. Watts measure estimated net power into the battery after phone use. A negative value means the phone is draining despite being plugged in. Time to full uses Android's estimate when available, otherwise a rough estimate from current and charge remaining. Unsupported readings are omitted. Mac Settings offers optional low and charged alerts and a section to open on connect.

**Sharing.** Android Settings offers optional local history for the last 50 transfers. Turning it off deletes the list. Use Send files for the system file picker or, on Android 13 and later, the photo picker. Available cloud providers depend on your device.

**[Guest sharing](https://phonecast-relay.fini240.workers.dev/share)** works between browsers without signing in. Select one file up to 64 MiB, share the link privately and keep both pages open. The first receiver to accept claims the link. Verify the recipient separately before clicking Send. The link expires after ten minutes. The relay holds encrypted connection details temporarily. The file travels directly over WebRTC and the receiver checks its SHA-256. Peers can see each other's network addresses. Some networks block direct connections.

See [future features and test priorities](ROADMAP.md).

## Connect

- **USB cable:** plug the phone into the Mac with a data cable and open PhoneCast on the Mac. Allow
  PhoneCast on the phone when it asks about the USB accessory.
- **Pair once with a QR code (recommended):** the Mac (PhoneCast → Settings) or Windows PC (Device →
  Pair with QR code, Ctrl+P) shows a QR code; on the phone open PhoneCast → Settings → **Scan computer's
  QR code**. No PIN afterwards: on every connection the computer and the phone prove to each other that
  they know the code's secret, so nobody can pretend to be either of them. Remove computers in the
  phone's Settings.
- **Wi-Fi:** put both on the same trusted network, open PhoneCast on the Mac, pick the phone, and (if
  you didn't pair with the QR code) enter the PIN shown in the phone app.
- **Other networks:** the phone gets a new IP on every Wi-Fi, so the Mac doesn't rely on the saved one: it
  tries the phone it finds on the current network first, then the saved IP, then the optional Tailscale
  address, and last the **internet relay**.
- **Away from home (no Tailscale needed):** when the phone isn't on the computer's network (school Wi-Fi
  that keeps devices apart, mobile data, two different places), the Mac or PC first tries the phone's public
  IPv6 addresses directly (it tests them in the background, so a blocked one costs nothing; most mobile
  networks block them), then the **PhoneCast relay**: a small Cloudflare Worker in [`relay/`](relay/) that both
  apps dial out to and that only passes bytes along. Pair once at home first: the relay room and the tunnel
  keys come from the key the phone hands over when linking. Every tunnel is encrypted end to end
  (AES-256-GCM, a fresh key per connection), on top of the link's TLS, so the relay sees neither the picture
  nor the link and can't log in. Over the internet the mirror switches to a lighter picture by itself
  (8 Mbit/s, 1600 px; `defaults write de.finn.phonecast.mac remoteBitrate 16` / `remoteResolution` to
  change it); Wi-Fi and the cable keep your settings and stay the low-latency way. When the phone shows up on
  the same Wi-Fi again, the link moves back to it by itself. The phone reconnects to the relay as soon as
  its screen turns on or it changes networks. On by default; switch it off in the phone's Settings
  ("Reachable away from home"), the Mac's Settings ("Away from home") or the PC's Connect dialog.
- **Own relay / who may use it:** the relay only serves the phones on its list. `relay/allow.sh` adds the
  room of the phone paired with this Mac (run it again after "New PIN" on the phone and one Wi-Fi
  connection); `relay/allow.sh --open` lets anyone use it. To run your own: `cd relay && npx wrangler deploy`,
  then `defaults write de.finn.phonecast.mac relayURL wss://…` (or `relayURL` in the PC's settings.json); the
  phone learns the address from the computer the next time they link.

## The PhoneCast window

The Mac app opens a window with a sidebar and keeps running in the menu bar (phone battery next to the
icon) after you close it. Turn on **Open PhoneCast at login** in Settings so it's always connected.

| Section | What it does |
|---|---|
| Overview | Phone and Mac battery, heat, CPU, memory, link latency; now playing; **Find phone**; other machines (edit the list in Settings) |
| Mirror | Asks the phone to share its screen and opens the mirror window |
| Notifications | History of phone notifications; reply, clear, open on phone; right-click to silence an app. New ones arrive as real macOS / Windows notifications (Notification Centre, Action Center, Focus) with Reply, Open on phone and Clear; PhoneCast's own banners stay as the fallback |
| Messages | SMS conversations: read, reply, start new ones. WhatsApp/Signal/RCS chats are answered from Notifications |
| Calls | Call log, dial a number, answer/decline incoming calls (the call itself stays on the phone) |
| Contacts | Search, call, text |
| Photos | Photo and video grid; click for Quick Look, ⌘-click to select, save to Downloads, or drag a photo straight into a Finder folder, Mail or a chat (HEIC arrives as JPEG); new and deleted photos show up by themselves while the pane is open |
| Files | Browse the phone's storage, Quick Look, download (folders as .zip), drop files to upload, delete |
| Apps | Opens an app on the phone and shows it in the mirror |
| Transfers | Drop files to send; list of everything sent and received |
| Settings | Pairing, banners, sound, quiet hours, per-app banners, clipboard, devices, Mac permissions |

**On the phone** (PhoneCast app → *Phone features on the Mac*): allow messages, calls, contacts and photos,
"All files access" for the file browser, and notification access. Sideloaded apps may first need
App info → ⋮ → **Allow restricted settings**.

- **Quick Settings tiles:** *Cast to Mac* (one tap to mirror; the Mac opens the window by itself) and
  *Clipboard to Mac*.
- **Copy on the phone → Mac clipboard automatically** (like LinkMyDroid): Android only lets the app in
  front read the clipboard, so when the Accessibility service sees a copy ("Copy" button, "Copied" toast,
  the clipboard preview), an invisible PhoneCast screen comes to the front for a moment, reads it and closes.
  Passwords marked sensitive are skipped. Turn it off in the phone app.
- **Share → "PhoneCast to Mac"** from any app: files go to `~/Downloads/PhoneCast`, web links open in the
  Mac's browser, other text goes to the Mac's clipboard.
- **New screenshots** go to the Mac by themselves (`~/Downloads/PhoneCast` and the clipboard, ready to paste).
  Turn it off in the phone app → Settings.
- **Menu bar:** what the phone is playing with ⏮ ⏯ ⏭, and **Ring phone** to find it (it rings on silent too;
  stop it from the Mac or the phone's notification; it stops by itself after a minute).
- **Control the Mac from this phone:** tap = click, drag = drag, long press or two-finger tap = right click,
  two fingers = scroll; the top bar has a keyboard, Esc, Tab, arrows and ⌘ ⌥ ⌃ ⇧. The Mac needs
  **Screen Recording** and **Accessibility** for PhoneCast (Settings shows both).

Banners are PhoneCast's own (top right), so reply and Answer/Decline work without macOS notification
permission. Mute them all, per app, or during quiet hours.

### The bar under the mirror

Back, Home, Recents, notifications, quick settings, volume, mute, lock, flashlight, open an app, send files,
send clipboard, typing mode, mouse aiming, key map, stats, screenshot to the Desktop and full screen. In a
narrow window the less used buttons move into **⋯** (which always lists everything, plus power menu,
split screen, phone screenshot, screen shape and quality). Full screen hides the bar.

## Mouse and keyboard

1. In the phone app, tap **Turn on mouse & keyboard** and enable PhoneCast in Accessibility settings.
2. If Android says "Restricted setting": App info → ⋮ → **Allow restricted settings**, then try again.

Normal controls: click or drag to touch, two-finger scroll to swipe, pinch on the trackpad to zoom,
right-click or Esc for Back, middle-click for Home. Typing goes into the focused text field.
**⌘[ / ⌘]** turn the picture (an app stuck in portrait, a video on its side) without turning the phone.

### Games

1. **⌘E** opens the key map. Click a button on the phone screen, then press the key or mouse button for it.
   - Movement: click the middle of the joystick, then press W (scroll to resize).
   - Mouse look: ⌃-click the area you drag to look around.
   - ⌫ over a marker deletes it. Esc finishes.
   - **⌥M** records a **macro**: click the spots in order, then press the key that taps them one after another.
   - **⌥T** over a marker makes it a **turbo** key: while held it taps 8 times a second, ⌥T again 15, then off.
   - **Game → Export / Import key map** saves the map as a `.phonecast-keys.json` file to share or keep; an
     imported map keeps your own mouse speed. Positions are fractions of the screen, so check them with ⌘E.
   - **Game → MOBA mode**: holding the right mouse button walks toward the cursor (needs a movement joystick).
2. **⌘G** starts mouse aiming, which captures the mouse. Esc leaves it. **⌘+ / ⌘−** change the speed.
3. For aiming without mouse acceleration, allow PhoneCast under System Settings → Privacy & Security →
   **Input Monitoring**, then reopen the app. Without it, PhoneCast falls back to accelerated mouse movement.

**Game controller** (Xbox, PlayStation, Switch Pro, any MFi controller connected to the Mac): the left stick
is the movement joystick (half a push = walk), the right stick looks around (needs the look area), and
buttons, triggers and the d-pad are bound like keys: in the key map (⌘E) click a spot, then press the
controller button (purple markers). With a spot picked, pushing a stick sets the joystick or the look area
there. The controller works while PhoneCast is the front app.

## Fitting your screen

- **⌘F** is full screen and covers the whole display, including the area around the notch.
- **⌘0** fits the window to the phone.

### Phone screen shape (optional)

The aspect-ratio toolbar button (also under Quality) changes the phone's screen shape to fit your Mac.
Android only allows this with a system permission, which has to be granted once from a computer. This
needs USB debugging for that one step and the [Android platform tools](https://developer.android.com/tools/releases/platform-tools):

    adb shell pm grant de.finn.phonecast android.permission.WRITE_SECURE_SETTINGS

It's a powerful permission, so skip this if you don't need the feature. "Phone's normal shape" in the
same menu undoes the change. Without the Mac, the phone app's **Screen shape** section has
**Back to normal shape** (for when you unplug) and **Fit the Mac again**. To remove the shape change from a computer: `adb shell wm size reset`.

**Sharpness:** the same menu can render the phone at more pixels than its screen has (Sharp = 2560 px wide, Sharpest = 3200 px), so the picture isn't blurry on a Retina display. Android allows up to 2× the panel. More pixels means more GPU work and heat; games may still draw their 3D world at a lower resolution (Fortnite: *3D Resolution* in its graphics settings).

## Phone in Finder

Files → **Open in Finder** (or the menu bar) mounts the phone's storage as a drive: copy, rename, delete and open
files as on any disk. The phone runs a small WebDAV server only while a computer uses it (it stops after 30 minutes
without use) with a new random password each time; it needs "All files access". The files go unencrypted over
your network, so use it at home or over Tailscale. Finder's hidden `._` files never land on the phone.

## Universal IR remote (Mac and Android)

PhoneCast includes 8,888 offline remote profiles from [Flipper-IRDB](https://github.com/Lucaslhm/Flipper-IRDB) (CC0) plus the original Epson projector pad. Profiles include TVs, set-top boxes, air conditioners, projectors, streaming boxes, DVD players, receivers, lights and fans. A profile is a set of recorded or encoded commands. Multiple sets may work with the same device, some have only a few buttons, and AC controls can represent complete temperature and mode settings.

### Mac

Open **PhoneCast → IR remote** in the sidebar. For local control, plug the blaster into the Mac, choose **Mac USB** and click **Reconnect**. Search by model or pick a device type, try **Menu**, then use the star to save a working profile. Favorites and the last profile stay on the Mac. No phone pairing is required.

PhoneCast uses the existing com.finn.ir-remote background helper on Macs where it is installed. Otherwise it tries to claim the USB interface directly. Some OCRustar variants are reserved by the macOS CDC driver and require the separately installed helper. The Mac app does not install a privileged service or start a network listener for IR.

For an Android-hosted blaster, follow the Android steps below and choose **Mac USB → Android phone…** on the Mac. Paste the private IR link with Tailscale connected. The link stays in memory until you switch back to Mac USB or quit PhoneCast. Choose Reconnect to retry or paste a fresh link if sharing was restarted.

### Android

1. Install the [latest Android APK](https://github.com/Fini240/phonecast/releases/latest/download/PhoneCast.apk) on an Android 11+ phone with USB host support. Plug in the USB-C OCRustar and point it at the appliance's IR receiver.
2. Open **Home → IR remote → Check USB**, allow access and check again if prompted. Look for D226 or D552. Search by brand or model, or select a device type. **More brands** includes profiles without a known category. Try a reversible button like **Menu** before saving a match with **☆ Save**. Favorites stay on each phone or browser. The original **Epson projector** stays under **My remotes**. USB acknowledgement cannot confirm a device reacted.
3. For use away from home, connect the host and controller to the same Tailscale network. Allow connections to the host on TCP 8794. Tap **Tailscale → Start private remote → Copy private link** and transfer the whole link privately to your phone or Mac. Use PhoneCast on Mac or open the link in a browser with Tailscale connected. Keep Tailscale connected when using the link. No desktop update or PhoneCast account is required.
4. **Stop private remote** revokes the link. Restart sharing after a reboot or VPN disconnect. Android battery restrictions can interrupt access. For extended use, check that the host can charge while using USB OTG.

The page uses HTTP inside the VPN and a per-session key in the URL fragment. Anyone with the link and network access can send commands from the entire remote library. Do not expose the port publicly. Only use a trusted Tailscale VPN on the host. PhoneCast detects the VPN by its 100.64.0.0/10 address.

The generated index and per-model compressed pulse tables are bundled in the Android assets. To rebuild with a local Flipper-IRDB checkout, run `python3 -B tools/ir/pack.py /path/to/Flipper-IRDB` at the repository root. The importer skips unsupported signals and excludes the dedicated heater, fireplace and ceiling lift directories.

Experimental support targets USB 045C:0195, 045C:02AA and 045C:0134 with a recognized [ElkSmart handshake](https://github.com/iodn/android-ir-blaster/blob/master/android/app/src/main/kotlin/org/nslabs/irblaster/usb/ElkSmartUsbProtocolFormatter.kt). The [OCRustar encoder](https://github.com/deadboy18/Ocrustar-USB-IR/blob/main/ocrustar.py) provided reference packets. The [Epson EB-series](https://github.com/Lucaslhm/Flipper-IRDB/blob/main/Projectors/Epson/Epson_EB-Series.ir) and [EMP822H](https://github.com/Lucaslhm/Flipper-IRDB/blob/main/Projectors/Epson/Epson_EMP822H.ir) NECext codes may vary by model. Physical compatibility remains unverified.

## Phone in a browser

`http://<the Mac's address>:27190/phone` (the ☎ button on the Agents page) shows the phone's notifications (reply,
open on the phone, dismiss) and text messages (read, answer, start new ones) on any device, with the same sign-in
code as the Agents page.

## Advanced (USB debugging)

Some things Android only allows a computer's debugger: PhoneCast does them with
[scrcpy](https://github.com/Genymobile/scrcpy) (`brew install scrcpy`) when USB debugging or Wireless debugging is on.
Settings → **Advanced** shows whether it's ready and pairs Wireless debugging without a cable.

- **App windows**: Apps → right-click an app → *Open in its own window*. Each app gets its own virtual screen
  (tall, wide or the phone's own shape, in Settings); closing the window puts the app back on the phone.
- **Phone camera** (back or front) in a window: share that window in a call or capture it in OBS.
- **Phone microphone on the Mac**: played on the Mac's speakers (route it through BlackHole to record it).
- **Screen off while mirrored**: the phone's panel goes dark while PhoneCast keeps showing it.

The normal features never need USB debugging.

## PC menu (streaming a dual-boot PC)

The Mac app can open Moonlight streams of a PC that runs Sunshine on Linux and Windows (dual boot).
Nothing is built in; set the PC up in Terminal, and the menu (named after the PC) appears:

    defaults write de.finn.phonecast.mac pcName "my-pc"
    defaults write de.finn.phonecast.mac pcLinuxAddress 100.64.0.20
    defaults write de.finn.phonecast.mac pcWindowsAddress 100.64.0.21
    defaults write de.finn.phonecast.mac homeNetworkPrefix "192.168.1."   # optional

`pcName` is the Sunshine name without " (Linux)" / " (Windows)". Use Tailscale addresses so it also works
away from home. Sunshine streams only one monitor, so each OS runs a second Sunshine for monitor 2: it
shows up in Moonlight as its own PC, "<pcName> (<OS>) Monitor 2", on port 48089. The menu offers
Monitor 1, Monitor 2 or both side by side, and says which OS is running if you pick the other one.
`pc-stream/linux-monitor2.sh` sets up the Linux side. On a phone, use the Moonlight app and pick the
"Monitor 2" PC for the second screen. Needs Moonlight in /Applications, paired with each host.
When `homeNetworkPrefix` is set and the Mac isn't on that network, the menu streams at 1080p60 with
15 Mbit/s: over a phone hotspot that measured ~45 ms and no lost frames, while full quality
(~34 Mbit/s) gave 200 ms and lost over half the frames. On the phone's Moonlight, set about
15–20 Mbit/s when you're on mobile data.

## Agents (Claude Code and Codex)

The Mac app watches the Claude Code and Codex chats on the Mac (read-only: their transcripts in
`~/.claude` and `~/.codex`, and Codex's local status socket) and shows them on the phone's **Agents** tab,
with subagents grouped under their chat. Everything goes over the PhoneCast link, so it works wherever the
link works (Wi-Fi, the internet relay, Tailscale); there is no push service.

To answer a chat from the phone, it has to run in a terminal PhoneCast can type into. Turn on
**Agents → Terminal integration** on the Mac: it adds a small block to `~/.zshrc`, and from then on
`claude` and `codex` in a new terminal open inside a private tmux session
(`~/.phonecast/agents/tmux.sock`, needs `brew install tmux`). The terminal looks and works as before;
the phone sees the same session. Other commands (`claude -p`, `codex exec`, `--version`…) are untouched.
Bypass once with `PHONECAST_AGENTS_OFF=1 claude` or `command claude`.

- **Reply**: waits until the prompt is ready; if the agent is working, it presses Esc once to stop the
  current turn first (never Ctrl-C), then pastes your text and confirms it was sent.
- **Finished chats** are reopened on the Mac (`claude --resume` / `codex resume`) when you reply.
- **Questions** (permissions, trust folder…) show as buttons in the chat and in the notification.
- **Voice**: the microphone button dictates (when the message field is empty). **Read answers aloud** per chat
  (⋯ in the chat), or **Read finished answers aloud** for all chats (⋯ in the Agents list) for hands-free use.
- **Changes**: the ⇅ button shows what the agent changed in the chat's git repository, with a diff per file,
  and Commit, Push, Pull and Create pull request (needs the GitHub CLI `gh` on the Mac), or "Let the agent commit".
- **Commands** (the / button): switch model and effort, cycle Claude's permission mode (the chip under the title:
  ask before edits → auto-accept edits → plan mode), compact, clear, `/usage`, `/context`, or any other command.
- **Usage**: context used, tokens in and out, and, after turning on **Cost & plan limits** (⋯ in the Agents list),
  the chat's cost and your 5-hour / 7-day plan limits. PhoneCast wraps your Claude statusline for this; it keeps
  showing the same thing, and `~/.claude/settings.json` is backed up first. Codex reports its limits by itself.
  Tap the line for details and a **budget** per chat (dollars or tokens), with a notification or an automatic stop.
- **Usage left**: the top of the Agents tab shows how much of each plan window is left (Claude's 5 hours and
  7 days, Codex's limit) and when it resets; the widget shows Claude's 5-hour figure too. With several Claude
  accounts, each gets its own block, labelled with the chats that use it (chats of one account share its weekly
  reset time). Each chat's own usage line always shows the limits of the account that chat runs on.
- **Live terminal**: the terminal button shows the agent's screen with its colours, live; what you type there goes
  in as keystrokes, with keys for arrows, Enter, Esc, Tab, Backspace and Ctrl-C.
- **Files**: browse and read the project's files (⋯ → Files); type `@` in a message for file suggestions; attach any
  file (not just photos), it lands on the Mac and the agent gets its path.
- **Own worktree**: a new chat can start in its own git worktree (a new `agent/…` branch in
  `<repo>-worktrees/`), so several agents can work on one project without touching the same files.
- **Fork** a chat (a copy that continues on its own), **rename** a Claude chat, **share** a chat as Markdown.
- **Recovery**: when a chat stops at a usage limit, PhoneCast can send "continue" a minute after the limit resets
  (all chats or per chat), and it tells you when an agent seems stuck (no progress for 10 minutes, adjustable).
- **Offline**: messages written while the Mac is away wait on the phone and go out when it's back.
- **More agents**: Gemini CLI, OpenCode and Kimi run the same way (started from the phone or a terminal: `gemini`,
  `opencode`); their chat is the live terminal.
- **Dev servers**: ⋯ → Open dev server opens a server the agent started on the Mac (localhost) in the phone's browser.
  PhoneCast forwards just that port, only to your phone, for an hour.
- **Other machines**: add SSH targets (`user@host`, key login from the Mac, tmux and the agent installed there) in
  ⋯ → Other machines on the phone or the server button on the Mac. New chats can then start there; they show in
  the same list and open in the live terminal.
  While an agent there works, PhoneCast keeps that machine from going to sleep (Linux: `systemd-inhibit`; your
  user may need a polkit rule allowing `org.freedesktop.login1.inhibit-block-sleep` over SSH).
- **Live status**: an ongoing notification while agents work (Android 16 shows it as a live update), an **Agents**
  Quick Settings tile and a home-screen **widget**.
- **`pa`** in a terminal lists the running sessions and attaches to one; `pa notify "title" "text"` from
  inside a session sends a phone notification.
- While an agent works, the Mac doesn't go to sleep (the display still may).

Chats started outside the integration (another terminal, an IDE) are shown read-only.

### Agents on Linux

Turn it on in PhoneCast → Settings → Agents (**Show this PC's agents on the phone**; off by default, because the
phone's Agents tab shows one computer at a time: with it on, the PC's chats replace the Mac's until you turn it off
and reconnect the Mac). The Linux app then hosts the phone's Agents tab the same way: Claude Code and Codex chats on the PC (from
`~/.claude` and `~/.codex`), questions as buttons, reply, stop, start new chats (optionally in their own git
worktree), resume finished ones, the live terminal, files, changes with commit/push/pull request, previews of
dev servers, and alerts when a chat finishes, fails, hits the usage limit or needs you. It also has its own
**Agents** page in the PhoneCast window. The terminal integration (PhoneCast → Settings → Agents) adds
`~/.config/fish/conf.d/phonecast-agents.fish` for fish and a block in `~/.bashrc` for bash; it needs `tmux`.
"Open in terminal" uses `$TERMINAL`, else kitty, foot, alacritty, wezterm, ghostty, konsole or gnome-terminal.
While an agent works, PhoneCast holds a `systemd-inhibit` sleep lock (the screen can still turn off).

### Agents in a browser (iPad, school laptop, any computer)

No app needed: the Mac serves the same Agents screens on port 27190. Open `http://<the Mac's address>:27190`
(shown at the top of the Mac's Agents page) on a device on the same Wi-Fi or on Tailscale and sign in once with
the 6-digit code shown there (also in `~/.phonecast/agents/web-code`). Everything works there too: replies,
questions, live terminal, changes and git, files, commands, usage and budgets, new chats, other machines. The Mac's
own Agents page is the same view. Only home-network and Tailscale addresses are served; wrong codes lock sign-in
for five minutes; "Sign out all browsers" on the Mac revokes every sign-in.

## Meta Quest

`PhoneCast-Quest.apk` is a Horizon OS app for the Meta Quest 3 (also 3S, Pro and 2). It links to the phone like
the Mac and the PC do, and every part opens as its own panel, so you can put them around you and resize them.

**Install:** sideload it, as there is no Store listing. Turn on developer mode for the headset in the Meta Horizon phone app
(it needs a free developer account), connect the headset with a USB cable and run
`adb install PhoneCast-Quest.apk`, or use SideQuest. It then shows under Apps → Unknown sources.

**Pair:** open PhoneCast → Settings on the headset and type the phone's 6-digit PIN (phone: Settings → PIN).
The phone is found by itself on the same Wi-Fi; type its address only if it isn't (a Tailscale address works too).
The headset remembers the phone's certificate, so only that phone is accepted afterwards. QR pairing isn't offered,
because the phone can't see a code shown inside the headset.

**What it does:**

| PhoneCast feature | On the Quest |
|---|---|
| Mirror with sound, touch, keyboard | ✓ own panel: point and pinch/trigger to touch (every pointer is passed on, so two-hand pinches should work as multi-touch), thumbstick scrolls, any Bluetooth keyboard types, Back/Home/Recents/notifications/quick settings/volume/lock in the bar |
| Record the mirror, screenshots | ✓ Movies/PhoneCast and Pictures/PhoneCast on the headset |
| Control the Mac / the PC | ✓ the Mac's or PC's screen as a big panel, through the phone (the phone needs 0.13). Pointer = mouse, hold = right-click, thumbstick = scroll, keyboard with ⌘⌥⌃⇧ / Ctrl Alt Win, media keys, screenshot, lock. **0.14:** like Meta's Virtual Display, the headset's own pointer disappears over the picture and only the computer's pointer shows. The Mac leaves it out of the video and sends its position and shape (arrow, text beam, hand…) separately, so the headset draws it right where you point, without the video's delay (Mac and phone 0.14; the PC still draws its pointer into the video) |
| **Headset view on the Mac** | **0.14:** Overview → "Show my view on the Mac" (or the Mac's menu → Show headset view, then tap the notification in the headset). Horizon asks for consent each time; the view goes through the phone (0.14) into a Mac window, H.264 at 1920×1080. Closing the window stops it. Videos with copy protection may show black |
| Notifications with reply / clear / open on phone | ✓ as headset notifications and in a list; optionally read aloud |
| Messages, calls, contacts, photos, files, apps | ✓ each also as a pop-out panel; apps open on the phone and show in the phone panel |
| Files and clipboard both ways | ✓ files land in the headset's Downloads/PhoneCast; text copied in the headset goes to the phone when you come back to PhoneCast |
| Now playing, find my phone, Do Not Disturb, continue the phone's website | ✓ (the website opens in the headset's browser) |
| Incoming calls | ✓ answer / decline from a headset notification (the call itself stays on the phone) |
| Updates in the app | ✓ Settings → Check for updates |
| **Workspace** | **new:** one button opens the phone, the Mac (or PC) and Messages side by side |
| **Cinema mode** | **new:** the mirror without bars, for videos; Back twice to leave |
| QR pairing, USB cable, UDP video, internet relay | — Wi-Fi/Tailscale with the PIN only |
| AI agents, Mac Shortcuts, game controller key maps, phone in a browser/Finder | — not in the headset app |
| English and German | English only for now |

The phone encodes its screen once for all viewers, so opening the phone's screen on the Quest while a Mac also shows it
switches both to the size the last one asked for.

Tested on a Quest 3 (Horizon OS, Android 14): the Mac's screen in the headset is typically one or two frames
(16–30 ms) behind the real Mac screen seen through passthrough, with rare spikes to ~100 ms; the phone's screen runs
at up to 60 fps. Horizon shows a limited number of panels side by side (three here): opening another hides one, and a
hidden PhoneCast panel pauses its picture until you bring it back. Opening a panel that is already open brings it
forward instead of making a second one. Untested so far: whether Horizon really hides its own pointer over the
computer's screen and the drawn pointer end to end, the headset view on the Mac on a real headset (both 0.14; the
relays were tested with an emulated phone), hand-tracking multi-touch, the in-app update on Horizon OS,
and the PC's screen (only the Mac's).

The Quest is a viewer: it takes no part in the shared keyboard & mouse between the Mac and the PC, and the phone's
Home shows it with just Send files and Clipboard.

## Linux

The Linux app (`linux/`, C# .NET 8 + Avalonia + SDL2 + FFmpeg; it shares the Windows app's link, video and
phone code) is one self-contained program in `~/.local/share/phonecast/app`. Settings and the log are in
`~/.local/share/PhoneCast/`; it starts in the tray (StatusNotifierItem: Waybar, Quickshell, KDE, GNOME with the
AppIndicator extension) and, if you leave it on, at login (`~/.config/autostart/phonecast.desktop`). The phone
shows it on its **PC** tab as "Linux PC"; one Mac and one PC (Windows or Linux) can be linked at the same time.

- **Mirror**: SDL2 window with the same bar, menus, key maps and game mode as on Windows. Decoding on the CPU by
  default; VA-API under Quality → Decoding. On Hyprland, PhoneCast sets its own window rules (floating mirror and
  dialogs), for both the Lua config (0.57+) and the classic one.
- **Finding the phone**: mDNS on the local network. A firewall must let the phone's answers in (ufw:
  `sudo ufw allow proto udp from any port 5353`; the installer does this when ufw is on). For the shared keyboard
  with the Mac and the phone-in-browser page, also allow TCP 27196 and 27190 from your network.
- **Cable**: talks to the phone directly over USB (Android Open Accessory, like the Mac). Needs the udev rule the
  installer writes (`/etc/udev/rules.d/70-phonecast.rules`); USB tethering works too.
- **The phone controlling this PC**: picture from `gpu-screen-recorder`, input through `/dev/uinput` (be in the
  `input` group).
- **Shared keyboard & mouse with the Mac**: reads the keyboard and mouse with evdev (the `input` group again).
  Dimming the computer you're not using doesn't work on Wayland.
- **Phone in Files**: GVfs/WebDAV in your file manager. Notifications are desktop notifications with actions.
- **Stay awake**: a `systemd-inhibit` lock (sleep, idle and lid switch) that ends when PhoneCast quits.
- **Shortcuts**: executable files in `~/.config/phonecast/shortcuts` show up as buttons on the phone's PC tab
  (the phone app 0.15 or newer shows them for a PC).
- **Agents**: see [Agents on Linux](#agents-on-linux).

**Tested so far** (04.12.2026): the app, tray, window, mirror window and Hyprland rules on CachyOS; the Agents
backend against real Claude Code chats (list, start, questions, transcript, alerts) with a headless self-test
(`phonecast --agents-selftest`). QR pairing and the phone link work with a real phone (0.15.2). **Not yet tried:** mirroring, the cable, the
phone controlling the PC, and an agent reply round trip.
- **Updates**: checks at start and every 6 hours (also Settings → Check for updates): downloads the new tarball and swaps it in.

Not on Linux (yet): Agents in a browser (the `:27190` page), plan limits / cost and budgets for agents,
agents on other machines, and Codex subagents. Those stay Mac features.

## Before you use it

- **Online games:** using a mouse and keyboard through injected touches may break a game's rules, and
  anti-cheat systems could flag it. **Your account could be penalised or banned.** This is untested,
  so use it at your own risk and check the game's terms first.
- **Encryption:** the link (notifications, messages, files, clipboard, Mac control) uses TLS 1.3 with a
  key that stays in the phone's keystore. With QR pairing the Mac checks that key by itself (both sides
  prove the code's secret, bound to that key); with the PIN, compare the key shown in the phone app and in
  the Mac's Settings once. Failed QR logins don't use up the PIN tries. The mirror proves itself with a 256-bit key it received
  over that link, so the PIN isn't sent in the clear, and 5 wrong PINs lock both for 5 minutes.
  **The mirror's video and touches are not encrypted**, to keep game latency as low as possible: on the
  cable that's local anyway. Through the internet relay everything is encrypted end to end (see above).
- **Wi-Fi (mirror):** someone on the same network could watch the unencrypted picture while you share.
  Use networks you trust (or the cable / Tailscale) and stop sharing when you're done.
- **Permissions & Play Protect:** the phone features ask for messages, calls, contacts, photos and all-files
  access. Together with Accessibility that makes Google Play Protect even stricter about a sideloaded APK
  (see Install). Only allow the features you use. The Mac keeps the PIN and keys in its app settings.
- **PC page:** only appears once you enter a Hermes dashboard address in
  Settings; it shows that PC's stats and passes on wake / sleep / boot / lights requests to the dashboard.
  Since 0.3.1 it also has the dashboard's own Chat, Builder and Studio pages as tabs (phone and Mac), drawn
  in PhoneCast's colours. They need a dashboard with the `?embed=` views (hermes-dashboard 5eaabc3 or newer).
- **Accessibility access:** this permission lets PhoneCast tap and type on your phone, so only install
  builds you trust.

## Troubleshooting

**Touches stop working until a reboot:** Android can get stuck thinking a finger is still down. Rebooting
clears it. With USB debugging on, you can also read the stuck IDs and clear them with the included tool:

    adb shell dumpsys input | grep -A1 "Filter verifier"
    adb push tools/unstick/unstick.dex /data/local/tmp/
    adb shell CLASSPATH=/data/local/tmp/unstick.dex app_process / Unstick <ids>

**Reinstalled the app and input stopped:** turn its Accessibility service off and on again.

**Wi-Fi video over UDP:** on Wi-Fi the video goes over UDP like Moonlight/Parsec: lost pieces are rebuilt from repair data or re-sent within one round trip instead of stalling the whole stream (TCP). The title shows "Wi-Fi UDP" when it's active. It falls back to TCP by itself if UDP is blocked (firewall) or the network is very lossy. Taps, keys and audio stay on the reliable connection. The cable doesn't need it.

**Key maps per screen layout:** each phone screen size (inner/cover screen, shape, sharpness) keeps its own key map. A new layout starts from a copy of the last one; fix it with ⌘E by dragging the markers.

**Stats overlay:** ⌘O (View menu) shows FPS, delay, battery temperature/power, CPU/GPU temperature (on phones that allow reading it, e.g. Galaxy Z Fold7) and the phone's heat level in the top-left corner while you play. The game's own FPS can't be read without root.

**Lag:** the title bar shows FPS, delay and skipped video, and gaps are logged in
`~/Library/Logs/PhoneCast-lag.log`. A hot phone can also lower the frame rate.

## Build from source

Needs Xcode command line tools, [Homebrew](https://brew.sh) `libusb`, and Android Studio or a JDK with the Android SDK.

    brew install libusb
    mac/build.sh            # installs /Applications/PhoneCast.app (NO_INSTALL=1 only builds)

    cd android
    JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleRelease
    # android/app/build/outputs/apk/release/app-release.apk, signed with your debug key

    ./gradlew :quest:assembleRelease   # the Meta Quest app: quest/build/outputs/apk/release/quest-release.apk

Gradle 8.14 needs a JDK 17–21 (Android Studio's newest bundled JDK is too new; e.g. `brew install openjdk@21`).

An APK you build yourself has a different signature from the release, so uninstall the old one first.

## How it works

- `android/`: Kotlin phone app. Screen via MediaProjection and hardware H.264, audio via
  AudioPlaybackCapture, TCP on port 27183, Bonjour `_phonecast._tcp`, cable via Android Open Accessory.
  Touches come from an Accessibility service using continued-stroke gestures.
- The link (notifications, messages, files, monitor, Mac control) is a second, always-on TCP connection
  on port 27185 (`_phonecasthub._tcp`, same PIN): `HubService`, `NotifListener` and `Features` on the
  phone, `Hub.swift`/`Store.swift` on the Mac. It runs over Wi-Fi or Tailscale, not the cable.
- `mac/`: Swift/AppKit + SwiftUI app without an Xcode project. Uses VideoToolbox, ScreenCaptureKit, AVAudioEngine, libusb and raw HID mouse input.
- `tools/`: `touchtest.py` drives the input service over TCP, `unstick` clears stuck pointers.

## License

MIT, see [LICENSE](LICENSE). Third-party: the Mac app statically links
[libusb](https://libusb.info) (LGPL-2.1, rebuild against your own copy with `mac/build.sh`), and the phone app
uses [AndroidHiddenApiBypass](https://github.com/LSPosed/AndroidHiddenApiBypass) (Apache-2.0).
