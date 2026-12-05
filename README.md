<p align="center"><img src="branding/mico-icon.svg" width="128" alt="Mico logo"></p>

# Mico

Use an Android tablet's microphone as a regular audio input on Linux (PipeWire / KDE).
The tablet shows up as the input device **"Mico (Tablet)"**.

```
Tablet (Kotlin app)                             Linux
AudioRecord 48 kHz mono ──Opus/UDP 28200──► mico-bridge ──► pw-cat ──► "Mico (Tablet)" source
foreground service       ──PCM/TCP (USB)──►  (USB via adb, LAN, or Tailscale)
```

Over the network the audio is Opus at ~32 kbps (raw PCM is 768 kbps) in UDP datagrams:
when the link hiccups, a few packets are lost and the decoder conceals them, instead of
TCP retransmissions piling up delay. Over USB it stays lossless PCM over TCP.

## Layout

- `android/` — Kotlin app, no library dependencies. Foreground service (`MicService`)
  that streams the microphone to one client; the mic is only opened while streaming.
  Noise suppression is [RNNoise](https://github.com/xiph/rnnoise), vendored in
  `android/app/src/main/cpp/rnnoise/` and built with the NDK (see below); its model
  ships as the binary asset `assets/rnnoise/little.rnn` (see that folder's README).
- `desktop/mico-bridge.py` — Python 3, no third-party packages. Receives the audio,
  decodes Opus with the system libopus (`ctypes`), and publishes it as a PipeWire
  `Audio/Source` node with `pw-cat`. Tests: `python3 -m unittest discover -s desktop`.
- `branding/` — logo (a monkey whose ear is a sound wave). `generate.py` writes the
  SVGs and the Android launcher/notification vector drawables from one geometry;
  rerun it with `python3 branding/generate.py` after changing the logo.
- `desktop/mico-ctl.py` — controls the tablet microphone from the PC (mute, gain,
  noise suppression, Android automatic gain control / echo cancellation).

## Build and install the app

The app includes a native library (RNNoise), so the build needs the Android NDK and
CMake from the Android SDK, once:

```sh
sdkmanager "ndk;27.2.12479018" "cmake;3.22.1"
```

```sh
cd android
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Mico** on the tablet once and grant microphone and notification permissions.

## The app screen

Everything can be controlled from the tablet itself (dark theme, plain Android views,
no libraries):

- **Mute**: the big round button. While muted the button turns red, nothing leaves the
  tablet, and the level meter shows the mic input in grey (with a warning if you talk).
- **Gain**: drag the dial (-30..+30 dB), use **+** / **−** for 1 dB steps, or **0 dB**
  to reset. TalkBack and a keyboard can adjust it too (arrows, Page Up/Down, Home/End).
- **Effects**: noise suppression, automatic gain control and echo cancellation. An
  effect never set shows **Según Android**; one the tablet lacks shows **No disponible**.
  Noise suppression is RNNoise running on the tablet itself (not an Android effect), so it
  works the same on every tablet; it shows **No disponible** only if its native library
  failed to load.
- **Level meter and saturation**: 24 segments with the level actually sent to the PC
  (after the gain), a peak marker, and a **Saturación** lamp (the dial arc turns red too)
  that stays on 1.5 s after the last clipped sample.
- **Conexión**: start/stop the service, the battery exemption (only when missing), the
  pairing token (with Copiar), the port, and the LAN/Tailscale IPs.
- **One-third mode**: in split screen next to another app (e.g. Moonlight) a narrow
  window gets a compact layout; landscape and portrait have their own.

The PC commands (`mico-ctl.py`) still work; a change made from the PC shows up live on
the screen with a short notice ("Desde la PC: …"). Animations follow the system
"remove animations" setting.

## Run the bridge

```sh
# USB (adb). Starts the app on the tablet automatically if needed.
desktop/mico-bridge.py

# Pair once over USB: saves the token to ~/.config/mico/config.json
desktop/mico-bridge.py --pair

# Local network or Tailscale (needs the token: --pair or --token)
desktop/mico-bridge.py --host 192.168.1.50
desktop/mico-bridge.py --host my-tablet           # Tailscale MagicDNS name
desktop/mico-bridge.py --host lan                 # find it on the local network (mDNS)
desktop/mico-bridge.py --host lan --host my-tablet   # local network first, else Tailscale
```

`--host` can repeat; every connection attempt tries the hosts in order. `lan` finds the
tablet on the local network: while running, the app announces itself over mDNS as
`_mico._tcp` (`avahi-browse -rt _mico._tcp` lists it), so its DHCP address may change
freely. Discovery needs `avahi-browse` (avahi) on the PC and a network that lets
multicast through (most home Wi-Fi does; some guest/"AP isolation" networks don't).
If several tablets announce Mico, the one accepting the saved token wins.

Then pick **Mico (Tablet)** as the input in KDE (System Settings → Sound) or in any app.
Volume and mute work like any other input (`pactl set-source-volume mico 150%`).

Only one bridge can run per PC (the tablet serves the newest client, so two bridges
would keep kicking each other out).

When the app is not reachable (killed, tablet rebooted) the bridge opens it through adb
every 30 s, over USB or adb over Wi-Fi (`adb tcpip 5555` once, then
`adb connect <tablet-ip>:5555`). With `--host`, the adb device matching that host is used.

### Run the bridge as a service

A systemd user unit starts the bridge at login and restarts it if it ever exits.
The bridge itself already waits and reconnects while the tablet is off or unreachable.

```sh
mkdir -p ~/.local/bin ~/.config/mico ~/.config/systemd/user
ln -sf "$PWD/desktop/mico-bridge.py" ~/.local/bin/mico-bridge
echo 'MICO_ARGS=--host lan --host my-tablet' > ~/.config/mico/bridge.env   # omit for USB/adb
cp desktop/mico-bridge.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now mico-bridge

journalctl --user -u mico-bridge -f    # logs
```

With `--host`, pair once first (`--pair`) so the bridge has the token.
Stop any bridge you started by hand first: only one can run per PC.

## Control the tablet from the PC

`mico-ctl.py` opens its own control connection (USB by default, `--host` for
LAN/Tailscale, or `--host lan` to find the tablet by mDNS, with the same token),
so the audio stream keeps running:

```sh
desktop/mico-ctl.py                 # show the current state
desktop/mico-ctl.py mute            # silence the mic on the tablet: no audio leaves it
desktop/mico-ctl.py unmute
desktop/mico-ctl.py toggle-mute     # handy for a KDE global shortcut
desktop/mico-ctl.py gain 6          # tablet gain in dB, -30..30
desktop/mico-ctl.py gain +3         # relative (+N / -N), clamped to the range
desktop/mico-ctl.py gain =-6        # absolute negative value
desktop/mico-ctl.py ns on           # noise suppression (RNNoise)   (on|off|toggle)
desktop/mico-ctl.py agc on          # Android automatic gain control
desktop/mico-ctl.py aec on          # Android acoustic echo cancellation
desktop/mico-ctl.py --host my-tablet mute
```

- Settings persist on the tablet (they survive reconnects and restarts) and the app
  screen shows them live; the same settings can be changed from the app.
- The tablet gain is applied before the audio leaves it; the PipeWire source volume
  (`pactl set-source-volume mico ...`) still works on top of it.
- Effects not offered by the tablet show as "no disponible en esta tablet".
  An effect you never set keeps Android's default for the microphone; once you set it
  (on or off), the tablet follows your setting on every stream.
  Turning on echo cancellation switches the tablet to its voice-call capture mode (the
  only path where many tablets, e.g. Qualcomm ones, actually run it), so the sound may
  change a little; with it off it goes back to the normal microphone. The stream keeps
  running across the switch.
- Noise suppression runs [RNNoise](https://github.com/xiph/rnnoise) (Xiph.Org,
  BSD-3-Clause; the license is in `android/app/src/main/cpp/rnnoise/COPYING`) on the
  tablet, on every 10 ms of audio before the gain, so the PC receives already cleaned
  audio. It keeps voices and removes steady sounds (fans, hum, hiss), and adds about
  20 ms of delay while on. Turning it on or off applies live, without reconnecting.
  The network weights are the app's `assets/rnnoise/little.rnn` (about 0.8 MB, loaded
  at runtime, not compiled in); if that asset cannot be read, `has_ns` is 0 and the
  switch shows "No disponible", with the stream otherwise unaffected.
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

- Tap **Permitir uso en segundo plano** in the app's **Conexión** panel once, or run
  `adb shell dumpsys deviceidle whitelist +dev.mico`.
- If Android silences the mic (another app took it) the notification says so.
- If Android refuses to restart the service without the app on screen, a
  "Mico se detuvo" notification appears; tap it to reactivate.
- Android does not allow a microphone service to start at boot: open the app once
  after a reboot, or let the bridge open it through adb.

Options: `--serial` (several adb devices), `--port` (default 28200),
`--latency` (PipeWire node latency in ms, default 20), `--token`,
`--codec auto|opus|pcm` (auto: Opus over the network, PCM over USB),
`--transport auto|udp|tcp` (auto: UDP over the network, TCP over USB; `udp` needs `--host`),
`--bitrate` (Opus kbps, default 32).

If no UDP audio arrives (e.g. a firewall drops it), the bridge says so, uses TCP and
tries UDP again at the first reconnect after 60 s. Each session ends with a line like
`Sesión: 775 paquetes, 0 perdidos (0 ocultados), 0 tardíos`.
The bridge speaks only protocol v2: update the app together with the bridge.
The tablet encodes Opus with the platform encoder (Android 10+); older tablets fall
back to PCM automatically.

## Tests

```sh
python3 -m unittest discover -s desktop
python3 -m unittest discover -s desktop/tests
cd android && JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew testDebugUnitTest
android/app/src/main/cpp/test/run.sh   # RNNoise on the PC with cc: noise drops, voice stays
```

## Protocol (v2)

TCP and UDP both use port 28200 on the tablet. The TCP connection is the control
channel and lives as long as the session.

1. Client sends `MICO2 <token|-> <opus|pcm> <udp|tcp> <kbps>\n`. Over loopback (USB) the
   token is not required. `MICO1 PAIR\n` over loopback returns `OK <token>\n`.
2. Server replies `OK <codec> <transport> <rate> <channels> <session>\n`, where
   `session` is 16 hex chars (8 random bytes). The codec may differ from the request
   (PCM when the tablet has no Opus encoder). Bad token: `ERR token\n`; malformed
   hello: `ERR proto\n`; then it closes.
3. `tcp`: packets follow on the same socket as `u16 LE length | u32 LE seq | payload`
   (`length` counts seq + payload).
4. `udp`: the client sends `"MICOU" + session` (13 bytes) to UDP 28200 about once per
   second, from the same IP as the TCP connection. The server sends each packet to the
   address of the latest valid keepalive as `session[0..4] | u32 LE seq | payload`.
   The server ends the session when the TCP socket closes or keepalives stop for 5 s.
5. Payload: one Opus packet (20 ms), or 10 ms of little-endian s16 PCM.
   The client plays packets in `seq` order without waiting: late ones are dropped and
   gaps of up to 5 packets are concealed (Opus PLC, or silence for PCM).

Protocol v1 (`MICO1 <token>\n`, then a 12-byte header and raw PCM over TCP) is still
served for older bridges.

Control session, on the same port and with the same peer/token rules:

1. Client sends `MICO1 CTRL <token>\n` (token `-` over loopback). It does not replace
   the streaming client. At most 4 control sessions; extra ones get `ERR busy`.
2. Server replies with the state line:
   `STATE mute=0 gain=0 ns=0 agc=0 aec=0 has_ns=1 has_agc=1 has_aec=1`
   (`has_*`: whether the tablet offers that effect; `has_ns` is whether the RNNoise
   library and its model loaded).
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
- UDP audio goes only to the IP of the authenticated TCP client, and only after a
  keepalive carrying that session's random id.
- On plain LAN, audio and token travel **unencrypted**. Tailscale encrypts the link (WireGuard).
