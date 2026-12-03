"""Tests for mico-ctl against a fake tablet control server (no device needed)."""

import contextlib
import importlib.util
import io
import socket
import threading
import unittest
from pathlib import Path

_spec = importlib.util.spec_from_file_location("mico_ctl", Path(__file__).parent.parent / "mico-ctl.py")
ctl = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ctl)

STATE0 = "STATE mute=0 gain=0 ns=0 agc=0 aec=0 has_ns=1 has_agc=1 has_aec=0"


class FakeTablet:
    """Accepts one connection, records received lines, answers with scripted replies."""

    def __init__(self, greeting, replies=(), raw=None):
        self.raw = raw
        self.srv = socket.socket()
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(1)
        self.port = self.srv.getsockname()[1]
        self.greeting, self.replies, self.received = greeting, list(replies), []
        self.thread = threading.Thread(target=self.serve, daemon=True)
        self.thread.start()

    def serve(self):
        conn, _ = self.srv.accept()
        f = conn.makefile("r")
        self.received.append(f.readline().rstrip("\n"))
        if self.raw is not None:  # old app: binary header + PCM, never a text line
            conn.sendall(self.raw)
            conn.recv(1)  # hold the socket until the client gives up
            conn.close()
            return
        conn.sendall((self.greeting + "\n").encode())
        for line in f:
            self.received.append(line.rstrip("\n"))
            if line.strip() == "QUIT":
                break
            conn.sendall((self.replies.pop(0) + "\n").encode())
        conn.close()
        self.srv.close()


def run(*argv):
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = ctl.main(list(argv))
    return code, out.getvalue(), err.getvalue()


class ToRequest(unittest.TestCase):
    def test_actions(self):
        self.assertIsNone(ctl.to_request(None, None))
        self.assertIsNone(ctl.to_request("status", None))
        self.assertEqual(ctl.to_request("mute", None), "SET mute 1")
        self.assertEqual(ctl.to_request("unmute", None), "SET mute 0")
        self.assertEqual(ctl.to_request("toggle-mute", None), "SET mute toggle")
        self.assertEqual(ctl.to_request("ns", "on"), "SET ns on")
        self.assertEqual(ctl.to_request("agc", "off"), "SET agc off")
        self.assertEqual(ctl.to_request("aec", "toggle"), "SET aec toggle")
        self.assertEqual(ctl.to_request("gain", "6"), "SET gain 6")
        self.assertEqual(ctl.to_request("gain", "+3"), "STEP gain +3")
        self.assertEqual(ctl.to_request("gain", "-3"), "STEP gain -3")
        self.assertEqual(ctl.to_request("gain", "=-3"), "SET gain -3")

    def test_invalid(self):
        for action, value in [("ns", "yes"), ("ns", None), ("gain", None), ("gain", "loud"),
                              ("mute", "1"), ("volume", "3")]:
            with self.assertRaises(ctl.CtlError, msg=(action, value)):
                ctl.to_request(action, value)


class EndToEnd(unittest.TestCase):
    def test_status(self):
        t = FakeTablet(STATE0)
        code, out, err = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "tok")
        t.thread.join(2)
        self.assertEqual((code, err), (0, ""))
        self.assertEqual(t.received, ["MICO1 CTRL tok", "QUIT"])
        self.assertIn("Micrófono:  activo", out)
        self.assertIn("Ganancia:   0 dB", out)
        self.assertIn("no disponible en esta tablet", out)  # aec unavailable

    def test_negative_gain_step_and_reply(self):
        t = FakeTablet(STATE0, [STATE0.replace("gain=0", "gain=-3")])
        code, out, err = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "tok", "gain", "-3")
        t.thread.join(2)
        self.assertEqual((code, err), (0, ""))
        self.assertEqual(t.received, ["MICO1 CTRL tok", "STEP gain -3", "QUIT"])
        self.assertIn("Ganancia:   -3 dB", out)

    def test_mute(self):
        t = FakeTablet(STATE0, [STATE0.replace("mute=0", "mute=1")])
        code, out, _ = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "tok", "mute")
        t.thread.join(2)
        self.assertEqual(code, 0)
        self.assertEqual(t.received[1], "SET mute 1")
        self.assertIn("SILENCIADO", out)

    def test_server_error_is_reported(self):
        t = FakeTablet(STATE0, ["ERR ganancia fuera de rango (-30..30): 40"])
        code, out, err = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "tok", "gain", "40")
        t.thread.join(2)
        self.assertEqual((code, out), (1, ""))
        self.assertEqual(err, "mico-ctl: ganancia fuera de rango (-30..30): 40\n")

    def test_malformed_state_is_an_error_not_a_traceback(self):
        for bad in ["STATE mute=x gain=0", "STATE mute", "STATE mute=0 gain=0"]:
            t = FakeTablet(bad)
            code, out, err = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "tok")
            self.assertEqual((code, out), (1, ""), bad)
            self.assertTrue(err.startswith("mico-ctl: respuesta"), err)

    def test_bad_token(self):
        t = FakeTablet("ERR token")
        code, out, err = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "bad")
        self.assertEqual((code, out), (1, ""))
        self.assertIn("token rechazado", err)

    def test_old_app_streams_audio(self):
        t = FakeTablet(None, raw=b"MICO\x01\x01\x10\x00\x80\xbb\x00\x00" + bytes([0x80, 0xff, 0x0a]) * 50)
        code, _, err = run("--host", "127.0.0.1", "-p", str(t.port), "-t", "tok")
        self.assertEqual(code, 1)
        self.assertIn("no soporta control", err)

    def test_invalid_action_does_not_connect(self):
        code, out, err = run("--host", "127.0.0.1", "-p", "1", "ns", "yes")
        self.assertEqual((code, out), (1, ""))
        self.assertEqual(err, "mico-ctl: uso: ns on|off|toggle\n")


if __name__ == "__main__":
    unittest.main()
