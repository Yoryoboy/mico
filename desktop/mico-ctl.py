#!/usr/bin/env python3
"""mico-ctl: controls the tablet microphone from the PC.

  mico-ctl.py                  show the current state
  mico-ctl.py mute|unmute      silence the microphone on the tablet (nothing leaves it)
  mico-ctl.py toggle-mute
  mico-ctl.py gain 6           tablet gain in dB (-30..30); "gain +3" / "gain -3" adjust it
  mico-ctl.py gain =-3         absolute negative value
  mico-ctl.py ns on|off|toggle    Android noise suppression
  mico-ctl.py agc on|off|toggle   Android automatic gain control
  mico-ctl.py aec on|off|toggle   Android echo cancellation

Uses the same transport as mico-bridge: USB/adb by default, --host for LAN/Tailscale
(with the token saved by `mico-bridge.py --pair`). It opens its own control connection,
so the audio stream keeps running. Settings persist on the tablet.
"""

import argparse
import importlib.util
import socket
import subprocess
import sys
from pathlib import Path

_spec = importlib.util.spec_from_file_location("mico_bridge", Path(__file__).with_name("mico-bridge.py"))
bridge = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(bridge)

BOOL_KEYS = ("ns", "agc", "aec")
LABELS = {"ns": "Supresión de ruido", "agc": "Ganancia automática", "aec": "Cancelación de eco"}


class CtlError(Exception):
    pass


def to_request(action, value):
    """CLI action -> protocol line (without newline), or None for a plain GET."""
    if action is None or action == "status":
        return None
    if action in ("mute", "unmute", "toggle-mute"):
        if value is not None:
            raise CtlError(f"'{action}' no lleva valor")
        return "SET mute " + {"mute": "1", "unmute": "0", "toggle-mute": "toggle"}[action]
    if action in BOOL_KEYS:
        if value not in ("on", "off", "toggle"):
            raise CtlError(f"uso: {action} on|off|toggle")
        return f"SET {action} {value}"
    if action == "gain":
        if value is None:
            raise CtlError("uso: gain <dB> | gain +N | gain -N | gain =N")
        if value.startswith("="):
            n, verb = value[1:], "SET"
        elif value[:1] in "+-":
            n, verb = value, "STEP"
        else:
            n, verb = value, "SET"
        try:
            int(n)
        except ValueError:
            raise CtlError(f"ganancia inválida: {value}") from None
        return f"{verb} gain {n}"
    raise CtlError(f"acción desconocida: {action}")


def parse_state(line):
    if not line.startswith("STATE "):
        raise CtlError(line[4:] if line.startswith("ERR ") else f"respuesta inesperada: {line!r}")
    try:
        state = {k: int(v) for k, v in (kv.split("=", 1) for kv in line.split()[1:])}
    except ValueError:
        raise CtlError(f"respuesta inesperada: {line!r}") from None
    missing = {"mute", "gain", *BOOL_KEYS} - state.keys()
    if missing:
        raise CtlError(f"respuesta incompleta (falta {', '.join(sorted(missing))}): {line!r}")
    return state


def format_state(st):
    gain = st["gain"]
    lines = [
        f"Micrófono:  {'SILENCIADO' if st['mute'] else 'activo'}",
        f"Ganancia:   {'+' if gain > 0 else ''}{gain} dB",
    ]
    for k in BOOL_KEYS:
        status = ("sí" if st[k] else "no") if st.get(f"has_{k}") else "no disponible en esta tablet"
        lines.append(f"{LABELS[k] + ':':<21}{status}")
    return "\n".join(lines)


class Session:
    def __init__(self, sock):
        self.sock = sock
        self.reader = sock.makefile("rb")

    def read_line(self):
        # Bounded and binary: an old app answers with the audio header and raw PCM.
        line = self.reader.readline(512)
        if not line:
            raise CtlError("la tablet cerró la conexión")
        return line.rstrip(b"\n").decode("utf-8", errors="replace")

    def request(self, line):
        self.sock.sendall((line + "\n").encode())
        return parse_state(self.read_line())

    def close(self):
        try:
            self.sock.sendall(b"QUIT\n")
        except OSError:
            pass
        self.sock.close()


def open_session(host, port, token):
    try:
        s = socket.create_connection((host, port), timeout=3)
    except OSError as e:
        raise CtlError(f"sin conexión con {host}:{port} ({e}). ¿Está abierta la app?") from None
    s.sendall(f"MICO1 CTRL {token or '-'}\n".encode())
    sess = Session(s)
    try:
        first = sess.read_line()
    except (OSError, CtlError):
        s.close()
        raise CtlError("la app no respondió. ¿Está abierta en la tablet?") from None
    if first.startswith("MICO"):
        s.close()
        raise CtlError("la app de la tablet no soporta control: instalá la versión nueva")
    if first == "ERR token":
        s.close()
        raise CtlError("token rechazado. Emparejá con `mico-bridge.py --pair` o pasá --token "
                       "(si la app de la tablet es anterior al control, actualizala)")
    try:
        return sess, parse_state(first)
    except CtlError:
        s.close()
        raise


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="Controla el micrófono de la tablet (silencio, ganancia, efectos de Android).",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="acciones: status, mute, unmute, toggle-mute, gain <dB|+N|-N|=N>, "
               "ns|agc|aec on|off|toggle")
    ap.add_argument("action", nargs="?", help="acción (sin acción: muestra el estado)")
    ap.add_argument("value", nargs="?", help="valor de la acción")
    ap.add_argument("-H", "--host", help="IP de LAN, nombre/IP Tailscale de la tablet o `lan` "
                                          "(la busca en la red local por mDNS). Sin esto: USB/adb")
    ap.add_argument("-t", "--token", help="token de emparejamiento (por defecto, el guardado con --pair)")
    ap.add_argument("-s", "--serial", help="serial adb de la tablet (si hay más de un dispositivo)")
    ap.add_argument("-p", "--port", type=int, default=bridge.PORT)
    # "gain -3" must reach `value`, not be parsed as an option.
    args, rest = ap.parse_known_args(argv)
    if rest and args.action == "gain" and args.value is None and len(rest) == 1:
        args.value = rest[0]
    elif rest:
        ap.error(f"argumentos no reconocidos: {' '.join(rest)}")

    try:
        request = to_request(args.action, args.value)
        token = args.token or bridge.load_config().get("token")
        if args.host == bridge.LAN:
            try:
                hosts = bridge.discover_lan()
            except bridge.DiscoveryError as e:
                raise CtlError(str(e)) from None
            if not hosts:
                raise CtlError("no se encontró la tablet en la red local (mDNS). ¿App abierta? ¿Misma red?")
        elif args.host:
            hosts = [args.host]
        else:
            serial = bridge.pick_device(args.serial)
            if not serial:
                raise CtlError("no hay tablet autorizada por adb (o hay varias: usá --serial, o --host)")
            bridge.forward(serial, args.port)
            hosts = ["127.0.0.1"]
        # Several tablets may announce Mico: the first one accepting the token wins.
        for i, host in enumerate(hosts):
            try:
                sess, state = open_session(host, args.port, token)
                break
            except CtlError:
                if i == len(hosts) - 1:
                    raise
        try:
            if request:
                state = sess.request(request)
        finally:
            sess.close()
    except CtlError as e:
        print(f"mico-ctl: {e}", file=sys.stderr)
        return 1
    except (OSError, subprocess.TimeoutExpired) as e:
        print(f"mico-ctl: {e}", file=sys.stderr)
        return 1
    print(format_state(state))
    return 0


if __name__ == "__main__":
    sys.exit(main())
