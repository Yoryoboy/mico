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

- `android/` — Kotlin app, no dependencies. Foreground service (`MicService`) that
  streams the microphone to one client; the mic is only opened while streaming.
- `desktop/mico-bridge.py` — Python 3, no third-party packages. Receives the audio,
  decodes Opus with the system libopus (`ctypes`), and publishes it as a PipeWire
  `Audio/Source` node with `pw-cat`. Tests: `python3 -m unittest discover -s desktop`.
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

## Security

- Accepted peers: loopback, private LAN ranges, link-local, Tailscale. Public IPs are refused.
- Network peers must present the pairing token (compared in constant time).
- UDP audio goes only to the IP of the authenticated TCP client, and only after a
  keepalive carrying that session's random id.
- On plain LAN, audio and token travel **unencrypted**. Tailscale encrypts the link (WireGuard).
