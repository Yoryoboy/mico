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
- `desktop/mico-ctl.py` — controls the tablet microphone from the PC (mute, gain,
  Android noise suppression / automatic gain control / echo cancellation).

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

## Control the tablet from the PC

`mico-ctl.py` opens its own control connection (USB by default, `--host` for
LAN/Tailscale with the same token), so the audio stream keeps running:

```sh
desktop/mico-ctl.py                 # show the current state
desktop/mico-ctl.py mute            # silence the mic on the tablet: no audio leaves it
desktop/mico-ctl.py unmute
desktop/mico-ctl.py toggle-mute     # handy for a KDE global shortcut
desktop/mico-ctl.py gain 6          # tablet gain in dB, -30..30
desktop/mico-ctl.py gain +3         # relative (+N / -N), clamped to the range
desktop/mico-ctl.py gain =-6        # absolute negative value
desktop/mico-ctl.py ns on           # Android noise suppression     (on|off|toggle)
desktop/mico-ctl.py agc on          # Android automatic gain control
desktop/mico-ctl.py aec on          # Android acoustic echo cancellation
desktop/mico-ctl.py --host my-tablet mute
```

- Settings persist on the tablet (they survive reconnects and restarts) and the app
  screen shows them.
- The tablet gain is applied before the audio leaves it; the PipeWire source volume
  (`pactl set-source-volume mico ...`) still works on top of it.
- Effects not offered by the tablet show as "no disponible en esta tablet".
  An effect you never set keeps Android's default for the microphone; once you set it
  (on or off), the tablet follows your setting on every stream.
  Echo cancellation only removes what the tablet itself plays (e.g. Moonlight audio
  on its speaker).
- Exit code 1 and a message on stderr on errors (bad value, tablet unreachable,
  rejected token, app too old).
- Update the tablet app first: an app without control support takes the control
  request for an audio client, so over USB it briefly cuts the bridge's audio (the bridge
  reconnects) and over the network it answers with a token error.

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

## Tests

```sh
python3 -m unittest discover -s desktop/tests
cd android && JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew testDebugUnitTest
```

## Protocol (v1)

1. Client sends `MICO1 <token>\n`. Over loopback (USB) the token is not required.
   `MICO1 PAIR\n` over loopback returns `OK <token>\n`.
2. Server replies with a 12-byte header: `"MICO"`, u8 version, u8 channels, u8 bits,
   u8 reserved, u32 LE sample rate; then raw little-endian PCM.
3. Bad token: server replies `ERR token\n` and closes.

Control session, on the same port and with the same peer/token rules:

1. Client sends `MICO1 CTRL <token>\n` (token `-` over loopback). It does not replace
   the streaming client. At most 4 control sessions; extra ones get `ERR busy`.
2. Server replies with the state line:
   `STATE mute=0 gain=0 ns=0 agc=0 aec=0 has_ns=1 has_agc=1 has_aec=1`
   (`has_*`: whether the tablet offers that Android effect).
3. Requests, one line each, answered with the new `STATE` line or `ERR <reason>`
   (settings unchanged on error):
   - `GET`
   - `SET mute|ns|agc|aec 1|0|on|off|true|false|toggle`
   - `SET gain <dB>` (-30..30)
   - `STEP gain <±dB>` (any integer, clamped to -30..30)
   - `QUIT` closes the session (also closed after 10 minutes idle).

## Security

- Accepted peers: loopback, private LAN ranges, link-local, Tailscale. Public IPs are refused.
- Network peers must present the pairing token (compared in constant time).
- Loopback peers (USB via `adb forward`) need no token, for streaming or control. Any
  app on the tablet can reach loopback too, but it could already ask for the token with
  `MICO1 PAIR`, so requiring it there would add no protection.
- On plain LAN, audio and token travel **unencrypted**. Tailscale encrypts the link (WireGuard).
