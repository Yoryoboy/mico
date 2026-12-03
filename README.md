<p align="center"><img src="branding/mico-icon.svg" width="128" alt="Mico logo"></p>

# Mico

Use an Android tablet's microphone as a regular audio input on Linux (PipeWire / KDE).
The tablet shows up as the input device **"Mico (Tablet)"**.

```
Tablet (Kotlin app)                        Linux
AudioRecord 48 kHz mono s16 ──TCP 28200──► mico-bridge ──► pw-cat ──► "Mico (Tablet)" source
foreground service                         (USB via adb, LAN, or Tailscale)
```

## Layout

- `android/` — Kotlin app, no dependencies. Foreground service (`MicService`) that
  streams the microphone to one client; the mic is only opened while streaming.
- `desktop/mico-bridge.py` — Python 3, no dependencies. Receives PCM and publishes it
  as a PipeWire `Audio/Source` node with `pw-cat`.
- `branding/` — logo (a monkey whose ear is a sound wave). `generate.py` writes the
  SVGs and the Android launcher/notification vector drawables from one geometry;
  rerun it with `python3 branding/generate.py` after changing the logo.

## Build and install the app

```sh
cd android
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Mico** on the tablet once and grant microphone and notification permissions.
The screen shows the pairing token, the port, and the tablet's LAN/Tailscale IPs.

## Run the bridge

```sh
# USB (adb). Starts the app on the tablet automatically if needed.
desktop/mico-bridge.py

# Pair once over USB: saves the token to ~/.config/mico/config.json
desktop/mico-bridge.py --pair

# Local network or Tailscale (needs the token: --pair or --token)
desktop/mico-bridge.py --host 192.168.1.50 
desktop/mico-bridge.py --host my-tablet           # Tailscale MagicDNS name
```

Then pick **Mico (Tablet)** as the input in KDE (System Settings → Sound) or in any app.
Volume and mute work like any other input (`pactl set-source-volume mico 150%`).

Only one bridge can run per PC (the tablet serves the newest client, so two bridges
would keep kicking each other out).

When the app is not reachable (killed, tablet rebooted) the bridge opens it through adb
every 30 s, over USB or adb over Wi-Fi (`adb tcpip 5555` once, then
`adb connect <tablet-ip>:5555`). With `--host`, the adb device matching that host is used.

## Running in the background

The app streams while another app (e.g. Moonlight for Sunshine) is in front: it runs as
a microphone foreground service (persistent notification).

- Tap **Permitir uso en segundo plano (batería)** in the app once, or run
  `adb shell dumpsys deviceidle whitelist +dev.mico`.
- If Android silences the mic (another app took it) the notification says so.
- If Android refuses to restart the service without the app on screen, a
  "Mico se detuvo" notification appears; tap it to reactivate.
- Android does not allow a microphone service to start at boot: open the app once
  after a reboot, or let the bridge open it through adb.

Options: `--serial` (several adb devices), `--port` (default 28200),
`--latency` (PipeWire node latency in ms, default 20), `--token`.

## Protocol (v1)

1. Client sends `MICO1 <token>\n`. Over loopback (USB) the token is not required.
   `MICO1 PAIR\n` over loopback returns `OK <token>\n`.
2. Server replies with a 12-byte header: `"MICO"`, u8 version, u8 channels, u8 bits,
   u8 reserved, u32 LE sample rate; then raw little-endian PCM.
3. Bad token: server replies `ERR token\n` and closes.

## Security

- Accepted peers: loopback, private LAN ranges, link-local, Tailscale. Public IPs are refused.
- Network peers must present the pairing token (compared in constant time).
- On plain LAN, audio and token travel **unencrypted**. Tailscale encrypts the link (WireGuard).
