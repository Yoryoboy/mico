#!/usr/bin/env python3
"""mico-bridge: exposes the Android tablet microphone as a PipeWire source.

Transports:
  (default)     USB: `adb forward tcp:PORT tcp:PORT`, connect to 127.0.0.1
  --host ADDR   network: local IP (LAN) or Tailscale name/IP (e.g. my-tablet)
  --host lan    network: find the tablet on the local network (mDNS, _mico._tcp)
                --host can repeat; each attempt tries them in order, e.g.
                `--host lan --host my-tablet` = local network first, Tailscale else.

Network connections need the pairing token shown in the app. Pair once over USB
with `--pair` (saved to ~/.config/mico/config.json) or pass `--token`.

Audio: over the network, Opus (~32 kbps) in UDP datagrams, so a flaky link loses a
few packets (concealed by the decoder) instead of piling up latency like TCP does.
Over USB, lossless PCM in a TCP stream (adb forward carries only TCP).

Then: PCM  ->  pw-cat (media.class=Audio/Source)  ->  "Mico (Tablet)".
The virtual source survives tablet disconnects, so apps keep it selected.
No third-party Python dependencies; needs `pw-cat`, libopus (for Opus; ships with
PipeWire on most distros) and `adb` for USB/auto-launch.
"""

import argparse
import ctypes
import ctypes.util
import fcntl
import json
import os
import select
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
TCP_FRAME = struct.Struct("<HI")  # length (of seq + payload), seq
UDP_HEADER = struct.Struct("<4sI")  # session tag, seq
UDP_HELLO = b"MICOU"
HELLO_EVERY = 1.0  # seconds between UDP keepalives (the tablet gives up after 5 s)
AUDIO_TIMEOUT = 3.0  # seconds without audio before reconnecting
MAX_GAP = 5  # lost packets concealed by the decoder; a longer gap just resyncs
UDP_RETRY = 60  # seconds on TCP before trying UDP again after it failed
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


# ---------------------------------------------------------------- discovery

MDNS_TYPE = "_mico._tcp"
LAN = "lan"


def parse_avahi(out):
    """IPv4 addresses of resolved Mico services in `avahi-browse -rpt` output, once each."""
    addrs = []
    for line in out.splitlines():
        f = line.split(";")
        if len(f) >= 9 and f[0] == "=" and f[2] == "IPv4" and f[4] == MDNS_TYPE:
            if f[7] not in addrs:
                addrs.append(f[7])
    return addrs


class DiscoveryError(OSError):
    pass


def discover_lan():
    """Tablets announcing Mico on the local network, or [] when none is announced.
    Raises DiscoveryError when discovery itself cannot run (no avahi, daemon down)."""
    if not shutil.which("avahi-browse"):
        raise DiscoveryError("`--host lan` necesita avahi-browse (paquete avahi)")
    try:
        r = subprocess.run(["avahi-browse", "-rpt", MDNS_TYPE],
                           capture_output=True, text=True, timeout=5)
    except subprocess.TimeoutExpired as e:
        out = e.stdout or b""
        return parse_avahi(out.decode(errors="replace") if isinstance(out, bytes) else out)
    except OSError as e:
        raise DiscoveryError(f"avahi-browse falló: {e}") from None
    if r.returncode != 0 and not r.stdout:
        raise DiscoveryError("avahi-browse falló (¿está corriendo avahi-daemon?): "
                             + (r.stderr.strip() or f"código {r.returncode}"))
    return parse_avahi(r.stdout)


def candidates(hosts, discover=discover_lan, on_error=None):
    """Hosts to try, in order: `lan` expands to the tablets found by mDNS. When
    discovery cannot run, `on_error` gets the error (if given) and `lan` adds nothing."""
    out = []
    for h in hosts:
        found = [h]
        if h == LAN:
            try:
                found = discover()
            except DiscoveryError as e:
                if on_error is None:
                    raise
                on_error(e)
                found = []
        for c in found:
            if c not in out:
                out.append(c)
    return out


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


# ---------------------------------------------------------------- codecs

def load_opus():
    """libopus through ctypes, or None when it is not installed."""
    name = ctypes.util.find_library("opus") or "libopus.so.0"
    try:
        lib = ctypes.CDLL(name)
    except OSError:
        return None
    lib.opus_decoder_create.argtypes = [ctypes.c_int32, ctypes.c_int, ctypes.POINTER(ctypes.c_int)]
    lib.opus_decoder_create.restype = ctypes.c_void_p
    lib.opus_decode.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int32,
                                ctypes.POINTER(ctypes.c_int16), ctypes.c_int, ctypes.c_int]
    lib.opus_decode.restype = ctypes.c_int
    lib.opus_decoder_destroy.argtypes = [ctypes.c_void_p]
    lib.opus_decoder_destroy.restype = None
    return lib


class OpusDecoder:
    """Opus packet -> s16 PCM. `conceal()` synthesizes a lost packet (PLC)."""

    MAX_FRAME = 5760  # samples per channel in a 120 ms packet at 48 kHz

    def __init__(self, rate, channels, lib=None):
        self.lib = lib or load_opus()
        if self.lib is None:
            raise OSError("libopus no está instalada")
        self.channels = channels
        err = ctypes.c_int()
        self.dec = self.lib.opus_decoder_create(rate, channels, ctypes.byref(err))
        if err.value != 0 or not self.dec:
            raise OSError(f"opus_decoder_create falló ({err.value})")
        self.buf = (ctypes.c_int16 * (self.MAX_FRAME * channels))()
        self.last = rate // 50  # assume 20 ms until the first packet says otherwise

    def _run(self, data, frame):
        n = self.lib.opus_decode(self.dec, data, len(data) if data else 0, self.buf, frame, 0)
        if n < 0:
            return b""  # corrupt packet: skip it
        return ctypes.string_at(self.buf, n * 2 * self.channels), n

    def decode(self, packet):
        out = self._run(packet, self.MAX_FRAME)
        if not out:
            return b""
        pcm, self.last = out
        return pcm

    def conceal(self):
        out = self._run(None, self.last)
        return out[0] if out else b""

    def close(self):
        if self.dec:
            self.lib.opus_decoder_destroy(self.dec)
            self.dec = None


class PcmDecoder:
    """Raw s16 PCM payloads; a lost packet becomes silence of the same length."""

    def __init__(self, channels):
        self.frame = 2 * channels
        self.last = 0

    def decode(self, packet):
        packet = packet[:len(packet) - len(packet) % self.frame]
        self.last = len(packet)
        return packet

    def conceal(self):
        return bytes(self.last)

    def close(self):
        pass


class Sequencer:
    """Turns numbered packets into PCM in order, never waiting for a missing one.

    Late or duplicate packets are dropped: audio stays as close to real time as the
    link allows. A short gap is concealed by the decoder; a long one just resyncs.
    """

    def __init__(self, decoder, max_gap=MAX_GAP):
        self.decoder = decoder
        self.max_gap = max_gap
        self.expected = None
        self.received = self.lost = self.concealed = self.dropped = 0

    def feed(self, seq, payload):
        out = []
        if self.expected is not None:
            ahead = (seq - self.expected) & 0xFFFFFFFF
            if ahead >= 0x80000000:  # behind what we already played
                self.dropped += 1
                return out
            self.lost += ahead
            if ahead <= self.max_gap:
                for _ in range(ahead):
                    out.append(self.decoder.conceal())
                self.concealed += ahead
        self.expected = (seq + 1) & 0xFFFFFFFF
        self.received += 1
        out.append(self.decoder.decode(payload))
        return [pcm for pcm in out if pcm]

    def summary(self):
        return (f"{self.received} paquetes, {self.lost} perdidos "
                f"({self.concealed} ocultados), {self.dropped} tardíos")


# ---------------------------------------------------------------- protocol

class Stream:
    """An accepted v2 session: the TCP control socket plus the negotiated format."""

    def __init__(self, sock, codec, transport, rate, channels, session):
        self.sock, self.codec, self.transport = sock, codec, transport
        self.rate, self.channels, self.session = rate, channels, session


def hello(host, port, arg, version="MICO2"):
    s = socket.create_connection((host, port), timeout=3)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    s.sendall(f"{version} {arg}\n".encode())
    return s


def recv_exact(s, n):
    data = b""
    while len(data) < n:
        chunk = s.recv(n - len(data))
        if not chunk:
            return data
        data += chunk
    return data


def recv_line(s, limit=128):
    """One reply line, read byte by byte so the stream after it stays in the socket."""
    data = b""
    while len(data) < limit:
        c = s.recv(1)
        if not c or c == b"\n":
            break
        data += c
    return data.decode(errors="replace").strip()


def connect(host, port, token, codec, transport, kbps):
    s = hello(host, port, f"{token or '-'} {codec} {transport} {kbps}")
    try:
        line = recv_line(s)
        if line.startswith("ERR token"):
            raise AuthError("token rechazado por la tablet")
        if not line:
            # adb forward accepts even if nothing listens on the device; also a refused
            # peer, or an app too old for protocol v2.
            raise ConnectionRefusedError("la app no respondió (¿app desactualizada?)")
        parts = line.split()
        if len(parts) != 6 or parts[0] != "OK" or parts[1] not in ("opus", "pcm") \
                or parts[2] not in ("udp", "tcp"):
            raise ValueError(f"respuesta inválida: {line!r}")
        session = bytes.fromhex(parts[5])
        if len(session) != 8:
            raise ValueError(f"sesión inválida: {line!r}")
        s.settimeout(2)
        return Stream(s, parts[1], parts[2], int(parts[3]), int(parts[4]), session)
    except BaseException:
        s.close()
        raise


def pump_tcp(stream, on_packet, stop):
    """Reads framed packets from the control socket until it closes or stalls."""
    while not stop():
        head = recv_exact(stream.sock, TCP_FRAME.size)
        if len(head) < TCP_FRAME.size:
            return "closed"
        length, seq = TCP_FRAME.unpack(head)
        payload = recv_exact(stream.sock, length - 4)
        if len(payload) < length - 4:
            return "closed"
        on_packet(seq, payload)
    return "stopped"


def pump_udp(stream, port, on_packet, stop, timeout=AUDIO_TIMEOUT):
    """Receives audio datagrams; keeps telling the tablet where to send them.

    Returns "no_udp" when no datagram ever arrived (UDP blocked on the way),
    "silent" when they stopped arriving, "closed" when the tablet hung up.
    """
    peer = stream.sock.getpeername()
    u = socket.socket(stream.sock.family, socket.SOCK_DGRAM)
    try:
        u.connect((peer[0], port))
        hello_pkt = UDP_HELLO + stream.session
        tag = stream.session[:4]
        last_hello = 0.0
        last_audio = time.monotonic()
        got_audio = False
        while not stop():
            now = time.monotonic()
            if now - last_hello >= HELLO_EVERY:
                last_hello = now
                try:
                    u.send(hello_pkt)
                except OSError:
                    pass  # network down for now; keep trying
            if now - last_audio > timeout:
                return "silent" if got_audio else "no_udp"
            ready, _, _ = select.select([u, stream.sock], [], [], 0.2)
            if stream.sock in ready:
                try:
                    if not stream.sock.recv(64):
                        return "closed"
                except OSError:
                    return "closed"
            if u in ready:
                try:
                    pkt = u.recv(4096)
                except OSError:
                    continue  # e.g. ICMP port unreachable from an earlier hello
                if len(pkt) < UDP_HEADER.size:
                    continue
                pkt_tag, seq = UDP_HEADER.unpack_from(pkt)
                if pkt_tag != tag:
                    continue
                last_audio = time.monotonic()
                got_audio = True
                on_packet(seq, pkt[UDP_HEADER.size:])
        return "stopped"
    finally:
        u.close()


def pair(serial, port):
    serial = pick_device(serial)
    if not serial:
        sys.exit("No hay tablet autorizada por adb (o hay varias: usá --serial).")
    forward(serial, port)
    for attempt in range(2):
        try:
            s = hello("127.0.0.1", port, "PAIR", version="MICO1")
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


def connect_any(hosts, port, token, codec, transport, kbps):
    """(host, stream) of the first host that accepts us. A token rejection only wins
    when no host accepts: another tablet on the LAN may announce Mico too."""
    error = OSError("no hay tablet a la vista (¿app abierta? ¿misma red?)")
    for h in hosts:
        try:
            return h, connect(h, port, token, codec, transport, kbps)
        except AuthError as e:
            error = e
        except (OSError, ValueError) as e:
            if not isinstance(error, AuthError):
                error = e
    raise error


# ---------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser(
        description="Usa el micrófono de la tablet Android como entrada de audio (PipeWire).")
    ap.add_argument("-H", "--host", action="append",
                    help="IP de LAN, nombre/IP Tailscale (ej. my-tablet) o `lan` (busca la tablet en la "
                         "red local por mDNS). Se puede repetir: se prueban en orden. Sin esto: USB/adb")
    ap.add_argument("-t", "--token", help="token de emparejamiento (por defecto, el guardado con --pair)")
    ap.add_argument("--pair", action="store_true",
                    help="obtiene el token por USB, lo guarda en ~/.config/mico y sale")
    ap.add_argument("-s", "--serial", help="serial adb de la tablet (si hay más de un dispositivo)")
    ap.add_argument("-p", "--port", type=int, default=PORT)
    ap.add_argument("--latency", type=int, default=20, help="latencia del nodo PipeWire en ms (default 20)")
    ap.add_argument("--codec", choices=("auto", "opus", "pcm"), default="auto",
                    help="auto: Opus por red, PCM sin compresión por USB")
    ap.add_argument("--transport", choices=("auto", "udp", "tcp"), default="auto",
                    help="auto: UDP por red (cae a TCP si UDP no pasa), TCP por USB")
    ap.add_argument("--bitrate", type=int, default=32, help="bitrate Opus en kbps (default 32)")
    args = ap.parse_args()
    if not 6 <= args.bitrate <= 256:
        ap.error("--bitrate debe estar entre 6 y 256 kbps")
    if args.transport == "udp" and not args.host:
        ap.error("--transport udp necesita --host (adb forward sólo lleva TCP)")
    opus = load_opus()
    if args.codec == "opus" and opus is None:
        ap.error("--codec opus necesita libopus (paquete opus)")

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
    warned = set()

    def warn_discovery(e):
        if str(e) not in warned:  # once per distinct cause, the loop retries every 2 s
            warned.add(str(e))
            log(f"Aviso: {e}")

    def on_signal(*_):
        nonlocal stop
        stop = True

    signal.signal(signal.SIGINT, on_signal)
    signal.signal(signal.SIGTERM, on_signal)

    if args.host and args.codec == "auto" and opus is None:
        log("Aviso: libopus no está instalada; se usará PCM sin compresión.")
    codec = args.codec if args.codec != "auto" else ("opus" if args.host and opus else "pcm")
    transport = args.transport if args.transport != "auto" else ("udp" if args.host else "tcp")
    udp_off_until = 0.0  # after UDP failed in auto mode, use TCP until this time

    source = None
    last_launch = 0.0
    quiet = False  # avoid repeating the same waiting message every retry
    while not stop:
        try:
            if args.host:
                hosts = candidates(args.host, on_error=warn_discovery)
            else:
                serial = pick_device(args.serial)
                if not serial:
                    if not quiet:
                        log("Esperando la tablet por adb (¿conectada y autorizada? ¿varias? usá --serial)...")
                        quiet = True
                    time.sleep(2)
                    continue
                forward(serial, args.port)
                hosts = ["127.0.0.1"]
            try:
                use = "tcp" if time.monotonic() < udp_off_until else transport
                host, stream = connect_any(hosts, args.port, token, codec, use, args.bitrate)
            except AuthError as e:
                log(f"{e}. Emparejá con --pair o revisá --token.")
                time.sleep(5)
                continue
            except (OSError, ValueError) as e:
                if not quiet:
                    log(f"Sin conexión con {', '.join(hosts) or ' / '.join(args.host)}:{args.port} "
                        f"({e}); reintentando...")
                    quiet = True
                # The app is not running (killed, tablet rebooted): open it through adb,
                # over USB or Wi-Fi, so Android grants it the microphone again.
                if time.monotonic() - last_launch > RELAUNCH_EVERY:
                    last_launch = time.monotonic()
                    serial = None
                    # A stopped app announces nothing, so `lan` alone resolves to no
                    # host: fall back to the only adb device (USB or Wi-Fi).
                    for h in (hosts if args.host and hosts else [None]):
                        serial = pick_device(args.serial, h)
                        if serial:
                            break
                    if serial:
                        launch_app(serial)
                time.sleep(2)
                continue
            quiet = False

            fmt = (stream.rate, stream.channels)
            if source is None or not source.alive() or (source.rate, source.channels) != fmt:
                if source:
                    source.close()
                source = Source(stream.rate, stream.channels, args.latency)
            if stream.codec == "opus":
                decoder = OpusDecoder(stream.rate, stream.channels, opus)
                label = f"Opus {args.bitrate} kbps"
            else:
                decoder = PcmDecoder(stream.channels)
                label = "PCM"
            seqr = Sequencer(decoder)

            def on_packet(seq, payload):
                for pcm in seqr.feed(seq, payload):
                    source.write(pcm)

            log(f"Conectado a {host}: audio {label} por {stream.transport.upper()}")
            reason = "closed"
            try:
                if stream.transport == "udp":
                    reason = pump_udp(stream, args.port, on_packet, lambda: stop)
                else:
                    reason = pump_tcp(stream, on_packet, lambda: stop)
            except BrokenPipeError:
                log("pw-cat terminó; se recreará la fuente")
            except OSError as e:
                log(f"Conexión perdida: {e}")
            finally:
                stream.sock.close()
                decoder.close()
            if seqr.received:
                log(f"Sesión: {seqr.summary()}")
            if reason == "no_udp" and args.transport == "auto":
                log(f"No llega audio por UDP (¿firewall?); se usa TCP y se reintenta UDP al reconectar pasados {UDP_RETRY} s.")
                udp_off_until = time.monotonic() + UDP_RETRY
            elif reason == "silent":
                log("Se cortó el audio por UDP; reconectando...")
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
