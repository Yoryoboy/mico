#!/usr/bin/env python3
"""mico-bridge: exposes the Android tablet microphone as a PipeWire source.

Transports:
  (default)     USB: `adb forward tcp:PORT tcp:PORT`, connect to 127.0.0.1
  --host ADDR   network: local IP (LAN) or Tailscale name/IP (e.g. my-tablet)

Network connections need the pairing token shown in the app. Pair once over USB
with `--pair` (saved to ~/.config/mico/config.json) or pass `--token`.

Then: raw PCM  ->  pw-cat (media.class=Audio/Source)  ->  "Mico (Tablet)".
The virtual source survives tablet disconnects, so apps keep it selected.
No third-party Python dependencies; needs `pw-cat` (and `adb` for USB/auto-launch).
"""

import argparse
import fcntl
import json
import os
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

PORT = 28200
ADB_TCP_PORT = 5555
RELAUNCH_EVERY = 30  # seconds between app (re)launch attempts while unreachable
ACTIVITY = "dev.mico/.MainActivity"
NODE_NAME = "mico"
NODE_DESC = "Mico (Tablet)"
HEADER = struct.Struct("<4sBBBBI")  # magic, version, channels, bits, reserved, rate
F_SETPIPE_SZ = 1031
CONFIG = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "mico" / "config.json"


class AuthError(Exception):
    pass


def log(msg):
    print(f"[mico] {msg}", flush=True)


# ---------------------------------------------------------------- config

def load_config():
    try:
        return json.loads(CONFIG.read_text())
    except (OSError, ValueError):
        return {}


def save_config(cfg):
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    tmp = CONFIG.with_suffix(".tmp")
    tmp.write_text(json.dumps(cfg, indent=2) + "\n")
    os.chmod(tmp, 0o600)
    tmp.replace(CONFIG)


# ---------------------------------------------------------------- adb

def has_adb():
    return shutil.which("adb") is not None


def adb(serial, *args, timeout=10):
    cmd = ["adb"] + (["-s", serial] if serial else []) + list(args)
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)


def adb_devices():
    """Serials of authorized adb devices (USB serials and host:port network ones)."""
    r = adb(None, "devices")
    return [line.split()[0] for line in r.stdout.splitlines()[1:]
            if line.strip().endswith("\tdevice") or line.split()[-1:] == ["device"]]


def resolve_ipv4(host):
    try:
        return {ai[4][0] for ai in socket.getaddrinfo(host, None, socket.AF_INET)}
    except OSError:
        return set()


def pick_device(serial, host=None):
    """adb serial of the tablet, or None. The same tablet may appear twice (USB + Wi-Fi)."""
    if not has_adb():
        return None
    devs = adb_devices()
    if serial:
        return serial if serial in devs else None
    if host:
        ips = resolve_ipv4(host)
        for d in devs:
            if d.rsplit(":", 1)[0] in ips:
                return d
    if not devs:
        if host:  # adb over the network may be enabled but not connected yet
            for ip in resolve_ipv4(host):
                r = adb(None, "connect", f"{ip}:{ADB_TCP_PORT}", timeout=5)
                if r.stdout.startswith("connected to") or "already connected" in r.stdout:
                    return f"{ip}:{ADB_TCP_PORT}"
        return None
    # Several entries are fine when they are all the same physical tablet.
    ids = {adb(d, "shell", "getprop", "ro.serialno").stdout.strip() for d in devs}
    if len(ids) == 1:
        usb = [d for d in devs if ":" not in d]
        return (usb or devs)[0]
    return None


def launch_app(serial):
    log(f"Abriendo la app en la tablet (adb {serial})...")
    adb(serial, "shell", "am", "start", "-n", ACTIVITY, "--ez", "autostart", "true")


def forward(serial, port):
    r = adb(serial, "forward", f"tcp:{port}", f"tcp:{port}")
    if r.returncode != 0:
        raise OSError(f"adb forward falló: {r.stderr.strip()}")


# ---------------------------------------------------------------- protocol

def hello(host, port, arg):
    s = socket.create_connection((host, port), timeout=3)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    s.sendall(f"MICO1 {arg}\n".encode())
    return s


def recv_exact(s, n):
    data = b""
    while len(data) < n:
        chunk = s.recv(n - len(data))
        if not chunk:
            return data
        data += chunk
    return data


def connect(host, port, token):
    s = hello(host, port, token or "-")
    data = recv_exact(s, HEADER.size)
    if data.startswith(b"ERR"):
        s.close()
        raise AuthError("token rechazado por la tablet")
    if len(data) < HEADER.size:
        # adb forward accepts even if nothing listens on the device; also a refused peer.
        s.close()
        raise ConnectionRefusedError("la app no respondió")
    magic, version, channels, bits, _, rate = HEADER.unpack(data)
    if magic != b"MICO" or version != 1 or bits != 16:
        s.close()
        raise ValueError(f"cabecera inválida: {data!r}")
    s.settimeout(2)
    return s, rate, channels


def pair(serial, port):
    serial = pick_device(serial)
    if not serial:
        sys.exit("No hay tablet autorizada por adb (o hay varias: usá --serial).")
    forward(serial, port)
    for attempt in range(2):
        try:
            s = hello("127.0.0.1", port, "PAIR")
            line = recv_exact(s, 64).decode(errors="replace").strip()
            s.close()
            if line.startswith("OK "):
                return line[3:]
        except OSError:
            pass
        if attempt == 0:
            launch_app(serial)
            time.sleep(3)
    sys.exit("No se pudo obtener el token. ¿La app Mico está abierta en la tablet?")


# ---------------------------------------------------------------- PipeWire

class Source:
    """A pw-cat process publishing stdin as a PipeWire Audio/Source node."""

    def __init__(self, rate, channels, latency_ms):
        self.rate, self.channels = rate, channels
        props = (
            f"{{ media.class=Audio/Source node.name={NODE_NAME} "
            f'node.description="{NODE_DESC}" media.role=Communication }}'
        )
        self.proc = subprocess.Popen(
            ["pw-cat", "--playback", "--raw", "--format", "s16",
             "--rate", str(rate), "--channels", str(channels),
             "--latency", f"{latency_ms}ms", "-P", props, "-"],
            stdin=subprocess.PIPE,
            start_new_session=True,  # Ctrl+C reaches only us; we close pw-cat cleanly
        )
        fd = self.proc.stdin.fileno()
        # Small, non-blocking pipe: when nobody records, the source is suspended and
        # pw-cat stops reading; we drop audio instead of accumulating latency.
        try:
            fcntl.fcntl(fd, F_SETPIPE_SZ, 4096)
        except OSError:
            pass
        os.set_blocking(fd, False)
        self.fd = fd
        log(f"Fuente virtual '{NODE_DESC}' creada ({rate} Hz, {channels} canal/es)")

    def alive(self):
        return self.proc.poll() is None

    def write(self, data):
        try:
            os.write(self.fd, data)  # <= PIPE_BUF: all or nothing
        except BlockingIOError:
            pass  # pipe full: drop this chunk

    def close(self):
        if self.alive():
            self.proc.terminate()
            try:
                self.proc.wait(2)
            except subprocess.TimeoutExpired:
                self.proc.kill()


# ---------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser(
        description="Usa el micrófono de la tablet Android como entrada de audio (PipeWire).")
    ap.add_argument("-H", "--host",
                    help="IP de LAN o nombre/IP Tailscale de la tablet (ej. my-tablet). Sin esto: USB/adb")
    ap.add_argument("-t", "--token", help="token de emparejamiento (por defecto, el guardado con --pair)")
    ap.add_argument("--pair", action="store_true",
                    help="obtiene el token por USB, lo guarda en ~/.config/mico y sale")
    ap.add_argument("-s", "--serial", help="serial adb de la tablet (si hay más de un dispositivo)")
    ap.add_argument("-p", "--port", type=int, default=PORT)
    ap.add_argument("--latency", type=int, default=20, help="latencia del nodo PipeWire en ms (default 20)")
    args = ap.parse_args()

    cfg = load_config()
    if args.pair:
        cfg["token"] = pair(args.serial, args.port)
        save_config(cfg)
        print(f"Emparejado. Token guardado en {CONFIG}")
        return 0
    # One bridge per PC: the tablet serves the newest client, so two bridges would
    # keep kicking each other out.
    lock_path = Path(os.environ.get("XDG_RUNTIME_DIR", "/tmp")) / "mico-bridge.lock"
    lock = open(lock_path, "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        sys.exit("Ya hay un mico-bridge corriendo en esta PC.")

    token = args.token or cfg.get("token")
    if args.host and not token:
        log("Aviso: sin token. Emparejá por USB con --pair o pasá --token (lo muestra la app).")

    stop = False

    def on_signal(*_):
        nonlocal stop
        stop = True

    signal.signal(signal.SIGINT, on_signal)
    signal.signal(signal.SIGTERM, on_signal)

    source = None
    last_launch = 0.0
    quiet = False  # avoid repeating the same waiting message every retry
    while not stop:
        try:
            if args.host:
                host = args.host
            else:
                serial = pick_device(args.serial)
                if not serial:
                    if not quiet:
                        log("Esperando la tablet por adb (¿conectada y autorizada? ¿varias? usá --serial)...")
                        quiet = True
                    time.sleep(2)
                    continue
                forward(serial, args.port)
                host = "127.0.0.1"
            try:
                sock, rate, channels = connect(host, args.port, token)
            except AuthError as e:
                log(f"{e}. Emparejá con --pair o revisá --token.")
                time.sleep(5)
                continue
            except (OSError, ValueError) as e:
                if not quiet:
                    log(f"Sin conexión con {host}:{args.port} ({e}); reintentando...")
                    quiet = True
                # The app is not running (killed, tablet rebooted): open it through adb,
                # over USB or Wi-Fi, so Android grants it the microphone again.
                if time.monotonic() - last_launch > RELAUNCH_EVERY:
                    last_launch = time.monotonic()
                    serial = pick_device(args.serial, args.host)
                    if serial:
                        launch_app(serial)
                time.sleep(2)
                continue
            quiet = False

            if source is None or not source.alive() or (source.rate, source.channels) != (rate, channels):
                if source:
                    source.close()
                source = Source(rate, channels, args.latency)
            log(f"Conectado a {host}: transmitiendo audio de la tablet")
            frame = 2 * channels
            pending = b""
            try:
                while not stop:
                    data = sock.recv(4000)  # + remainder stays <= PIPE_BUF (atomic writes)
                    if not data:
                        break
                    # Hand only whole frames to pw-cat so a dropped chunk never
                    # misaligns the sample stream.
                    pending += data
                    cut = len(pending) - len(pending) % frame
                    if cut:
                        source.write(pending[:cut])
                        pending = pending[cut:]
            except BrokenPipeError:
                log("pw-cat terminó; se recreará la fuente")
            except OSError as e:
                log(f"Conexión perdida: {e}")
            finally:
                sock.close()
            if not stop:
                log("Tablet desconectada; reintentando...")
                time.sleep(1)
        except subprocess.TimeoutExpired:
            log("adb no responde; reintentando...")
            time.sleep(2)

    if source:
        source.close()
    log("Fin.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
