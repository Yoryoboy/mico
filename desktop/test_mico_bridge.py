"""Tests for mico-bridge's v2 protocol, sequencing and Opus decoding.

Run: python3 -m unittest discover -s desktop
"""

import ctypes
import importlib.util
import math
import socket
import struct
import threading
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("bridge", Path(__file__).with_name("mico-bridge.py"))
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)

OPUS = bridge.load_opus()


def opus_encoder(rate=48000, channels=1):
    """A real libopus encoder, standing in for the tablet's MediaCodec."""
    OPUS.opus_encoder_create.argtypes = [ctypes.c_int32, ctypes.c_int, ctypes.c_int,
                                         ctypes.POINTER(ctypes.c_int)]
    OPUS.opus_encoder_create.restype = ctypes.c_void_p
    OPUS.opus_encode.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_int16), ctypes.c_int,
                                 ctypes.c_char_p, ctypes.c_int32]
    OPUS.opus_encode.restype = ctypes.c_int32
    err = ctypes.c_int()
    enc = OPUS.opus_encoder_create(rate, channels, 2048, ctypes.byref(err))  # VOIP
    assert err.value == 0

    def encode(samples):
        pcm = (ctypes.c_int16 * len(samples))(*samples)
        out = ctypes.create_string_buffer(4000)
        n = OPUS.opus_encode(enc, pcm, len(samples) // channels, out, len(out))
        assert n > 0
        return out.raw[:n]

    return encode


def sine(n, freq=440, rate=48000):
    return [int(8000 * math.sin(2 * math.pi * freq * i / rate)) for i in range(n)]


class FakeDecoder:
    def decode(self, packet):
        return b"D" + packet

    def conceal(self):
        return b"C"


class SequencerTest(unittest.TestCase):
    def feed(self, seqr, *seqs):
        out = []
        for s in seqs:
            out += seqr.feed(s, bytes([s & 0xFF]))
        return out

    def test_in_order(self):
        seqr = bridge.Sequencer(FakeDecoder())
        self.assertEqual(self.feed(seqr, 7, 8, 9), [b"D\x07", b"D\x08", b"D\x09"])
        self.assertEqual((seqr.received, seqr.concealed, seqr.dropped), (3, 0, 0))

    def test_short_gap_is_concealed(self):
        seqr = bridge.Sequencer(FakeDecoder())
        self.assertEqual(self.feed(seqr, 1, 4), [b"D\x01", b"C", b"C", b"D\x04"])
        self.assertEqual((seqr.lost, seqr.concealed), (2, 2))

    def test_late_and_duplicate_packets_are_dropped(self):
        seqr = bridge.Sequencer(FakeDecoder())
        self.assertEqual(self.feed(seqr, 5, 6, 3, 6, 7), [b"D\x05", b"D\x06", b"D\x07"])
        self.assertEqual(seqr.dropped, 2)

    def test_long_gap_resyncs_without_concealing(self):
        seqr = bridge.Sequencer(FakeDecoder(), max_gap=5)
        self.assertEqual(self.feed(seqr, 1, 100, 101), [b"D\x01", b"D\x64", b"D\x65"])
        self.assertEqual((seqr.lost, seqr.concealed), (98, 0))  # still counted as lost
        self.assertEqual(seqr.summary(), "3 paquetes, 98 perdidos (0 ocultados), 0 tardíos")

    def test_late_after_resync_dropped(self):
        seqr = bridge.Sequencer(FakeDecoder(), max_gap=5)
        outs = [seqr.feed(s, bytes([s])) for s in (0, 2, 1, 9, 3, 10)]
        self.assertEqual(outs, [[b"D\x00"], [b"C", b"D\x02"], [], [b"D\x09"], [], [b"D\x0a"]])
        self.assertEqual((seqr.dropped, seqr.lost), (2, 7))

    def test_sequence_wraps_around(self):
        seqr = bridge.Sequencer(FakeDecoder())
        self.assertEqual(len(self.feed(seqr, 0xFFFFFFFF, 0, 1)), 3)
        self.assertEqual(seqr.dropped, 0)


class FramingTest(unittest.TestCase):
    def test_kotlin_le_framing_negative_seq(self):
        # Kotlin writes seq as a signed Int; past 2^31 it is negative on the wire.
        self.assertEqual(bridge.TCP_FRAME.unpack(struct.pack("<hi", 84, -2)), (84, 0xFFFFFFFE))


class PcmDecoderTest(unittest.TestCase):
    def test_conceal_is_silence_of_last_length(self):
        d = bridge.PcmDecoder(channels=1)
        self.assertEqual(d.decode(b"\x01\x02\x03\x04\x05"), b"\x01\x02\x03\x04")  # whole frames
        self.assertEqual(d.conceal(), bytes(4))


@unittest.skipIf(OPUS is None, "libopus not installed")
class OpusDecoderTest(unittest.TestCase):
    def test_roundtrip_and_concealment(self):
        encode = opus_encoder()
        dec = bridge.OpusDecoder(48000, 1)
        try:
            pcm = dec.decode(encode(sine(960)))
            self.assertEqual(len(pcm), 960 * 2)  # 20 ms, mono s16
            again = dec.decode(encode(sine(960)))
            samples = struct.unpack(f"<{len(again) // 2}h", again)
            self.assertGreater(max(abs(x) for x in samples), 2000)  # real audio, not silence
            self.assertEqual(len(dec.conceal()), 960 * 2)
            self.assertEqual(dec.decode(b"\xff\xff\xff"), b"")  # corrupt packet skipped
        finally:
            dec.close()


class FakeTablet:
    """Speaks the tablet side of protocol v2 on 127.0.0.1 (TCP + UDP on one port)."""

    SESSION = bytes.fromhex("0123456789abcdef")

    def __init__(self, reply, transport="udp", audio=None):
        # audio: seqs to send over UDP once the bridge says hello; None = UDP blocked.
        self.reply, self.transport, self.audio = reply, transport, audio
        self.done = threading.Event()
        self.tcp = socket.socket()
        self.tcp.bind(("127.0.0.1", 0))
        self.tcp.listen(1)
        self.port = self.tcp.getsockname()[1]
        self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.udp.bind(("127.0.0.1", self.port))
        self.hello_line = None
        self.udp_hello = None
        self.thread = threading.Thread(target=self.serve, daemon=True)
        self.thread.start()

    def serve(self):
        conn, _ = self.tcp.accept()
        with conn:
            self.hello_line = bridge.recv_line(conn)
            conn.sendall(self.reply)
            if not self.reply.startswith(b"OK"):
                return
            if self.transport == "tcp":
                for seq in (0, 1, 2):
                    payload = bytes([seq]) * 4
                    conn.sendall(bridge.TCP_FRAME.pack(4 + len(payload), seq) + payload)
                return
            if self.audio is None or self.reply != OK_UDP:
                conn.recv(1)  # no UDP audio: wait for the bridge to give up
                return
            self.udp.settimeout(3)
            self.udp_hello, addr = self.udp.recvfrom(64)
            tag = self.SESSION[:4]
            self.udp.sendto(b"XXXX" + struct.pack("<I", 9) + b"stray", addr)  # other session
            for seq in self.audio:
                self.udp.sendto(tag + struct.pack("<I", seq) + bytes([seq]), addr)
            # Hang up only once the bridge got the audio, so the test is deterministic.
            self.done.wait(3)

    def close(self):
        self.thread.join(5)
        self.tcp.close()
        self.udp.close()


OK_UDP = b"OK opus udp 48000 1 0123456789abcdef\n"


class ProtocolTest(unittest.TestCase):
    def test_connect_negotiates_and_sends_hello(self):
        tab = FakeTablet(OK_UDP)
        s = bridge.connect("127.0.0.1", tab.port, "tok", "opus", "udp", 32)
        s.sock.close()
        tab.close()
        self.assertEqual(tab.hello_line, "MICO2 tok opus udp 32")
        self.assertEqual((s.codec, s.transport, s.rate, s.channels, s.session),
                         ("opus", "udp", 48000, 1, FakeTablet.SESSION))

    def test_bad_token_raises_auth_error(self):
        tab = FakeTablet(b"ERR token\n")
        with self.assertRaises(bridge.AuthError):
            bridge.connect("127.0.0.1", tab.port, "bad", "opus", "udp", 32)
        tab.close()

    def test_silent_hangup_is_connection_refused(self):
        tab = FakeTablet(b"")
        with self.assertRaises(ConnectionRefusedError):
            bridge.connect("127.0.0.1", tab.port, None, "pcm", "tcp", 32)
        tab.close()
        self.assertEqual(tab.hello_line, "MICO2 - pcm tcp 32")

    def test_garbage_reply_is_rejected(self):
        tab = FakeTablet(b"OK opus carrier-pigeon 48000 1 00\n")
        with self.assertRaises(ValueError):
            bridge.connect("127.0.0.1", tab.port, "t", "opus", "udp", 32)
        tab.close()

    def test_tcp_framed_packets(self):
        tab = FakeTablet(b"OK pcm tcp 48000 1 0123456789abcdef\n", transport="tcp")
        s = bridge.connect("127.0.0.1", tab.port, "t", "pcm", "tcp", 32)
        got = []
        reason = bridge.pump_tcp(s, lambda seq, p: got.append((seq, p)), lambda: False)
        s.sock.close()
        tab.close()
        self.assertEqual(reason, "closed")
        self.assertEqual(got, [(0, b"\x00" * 4), (1, b"\x01" * 4), (2, b"\x02" * 4)])

    def test_udp_audio_until_tablet_hangs_up(self):
        tab = FakeTablet(OK_UDP, audio=(0, 1, 3))
        s = bridge.connect("127.0.0.1", tab.port, "t", "opus", "udp", 32)
        got = []

        def on_packet(seq, payload):
            got.append((seq, payload))
            if len(got) == 3:
                tab.done.set()

        reason = bridge.pump_udp(s, tab.port, on_packet, lambda: False)
        s.sock.close()
        tab.close()
        self.assertEqual(tab.udp_hello, b"MICOU" + FakeTablet.SESSION)
        self.assertEqual(got, [(0, b"\x00"), (1, b"\x01"), (3, b"\x03")])  # stray ignored
        self.assertEqual(reason, "closed")

    def test_udp_blocked_is_reported(self):
        tab = FakeTablet(OK_UDP)
        s = bridge.connect("127.0.0.1", tab.port, "t", "opus", "udp", 32)
        reason = bridge.pump_udp(s, tab.port, lambda *a: None, lambda: False, timeout=0.5)
        s.sock.close()
        tab.close()
        self.assertEqual(reason, "no_udp")



AVAHI = (
    "+;enp5s0;IPv4;Mico\\032SM-P613;_mico._tcp;local\n"
    "=;enp5s0;IPv6;Mico\\032SM-P613;_mico._tcp;local;tab.local;fe80::1;28200;\n"
    "=;enp5s0;IPv4;Mico\\032SM-P613;_mico._tcp;local;tab.local;192.168.50.196;28200;\n"
    "=;wlan0;IPv4;Mico\\032SM-P613;_mico._tcp;local;tab.local;192.168.50.196;28200;\n"
    "=;enp5s0;IPv4;Otro;_http._tcp;local;x.local;192.168.50.9;80;\n"
    "=;enp5s0;IPv4;Mico\\032Otra;_mico._tcp;local;b.local;192.168.50.77;28200;\n"
)


class DiscoveryTest(unittest.TestCase):
    def test_parse_avahi_keeps_resolved_ipv4_mico_services_once(self):
        self.assertEqual(bridge.parse_avahi(AVAHI), ["192.168.50.196", "192.168.50.77"])

    def test_parse_avahi_empty(self):
        self.assertEqual(bridge.parse_avahi(""), [])

    def test_lan_expands_to_discovered_addresses_in_order(self):
        got = bridge.candidates(["lan", "sm-p613"], discover=lambda: ["192.168.50.196"])
        self.assertEqual(got, ["192.168.50.196", "sm-p613"])

    def test_lan_without_discovery_falls_through(self):
        self.assertEqual(bridge.candidates(["lan", "sm-p613"], discover=lambda: []), ["sm-p613"])

    def test_plain_hosts_unchanged_and_deduplicated(self):
        got = bridge.candidates(["10.0.0.5", "lan", "10.0.0.5"], discover=lambda: ["10.0.0.5"])
        self.assertEqual(got, ["10.0.0.5"])


    def test_discovery_failure_is_reported_and_skipped(self):
        def broken():
            raise bridge.DiscoveryError("sin avahi")
        seen = []
        got = bridge.candidates(["lan", "sm-p613"], discover=broken, on_error=seen.append)
        self.assertEqual(got, ["sm-p613"])
        self.assertEqual([str(e) for e in seen], ["sin avahi"])

    def test_discovery_failure_raises_without_handler(self):
        def broken():
            raise bridge.DiscoveryError("sin avahi")
        with self.assertRaises(bridge.DiscoveryError):
            bridge.candidates(["lan"], discover=broken)


class FallbackTest(unittest.TestCase):
    def dead_port(self):
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
        s.close()
        return port

    def test_first_reachable_host_wins(self):
        tab = FakeTablet(b"OK pcm tcp 48000 1 0123456789abcdef\n", transport="tcp")
        # A name that does not resolve comes first, so the bridge must move on.
        host, s = bridge.connect_any(["no-such-host.invalid", "127.0.0.1"], tab.port,
                                     "tok", "pcm", "tcp", 32)
        s.sock.close()
        tab.close()
        self.assertEqual(host, "127.0.0.1")

    def test_all_unreachable_raises_last_error(self):
        with self.assertRaises(OSError):
            bridge.connect_any(["127.0.0.1"], self.dead_port(), "t", "pcm", "tcp", 32)

    def test_wrong_tablet_token_tries_next_then_auth_error(self):
        tab = FakeTablet(b"ERR token\n")
        with self.assertRaises(bridge.AuthError):
            bridge.connect_any(["127.0.0.1"], tab.port, "bad", "opus", "udp", 32)
        tab.close()

    def test_token_rejection_survives_a_later_dead_host(self):
        tab = FakeTablet(b"ERR token\n")
        with self.assertRaises(bridge.AuthError):
            bridge.connect_any(["127.0.0.1", "no-such-host.invalid"], tab.port,
                               "bad", "opus", "udp", 32)
        tab.close()

    def test_later_accepting_host_wins_over_token_rejection(self):
        bad = FakeTablet(b"ERR token\n")
        good = FakeTablet(b"OK pcm tcp 48000 1 0123456789abcdef\n", transport="tcp")
        # Both fakes listen on 127.0.0.1; tell them apart through per-host ports.
        ports = {"a": bad.port, "b": good.port}
        real = bridge.connect
        bridge.connect = lambda h, _p, *a: real("127.0.0.1", ports[h], *a)
        try:
            host, s = bridge.connect_any(["a", "b"], 0, "tok", "pcm", "tcp", 32)
        finally:
            bridge.connect = real
        s.sock.close()
        bad.close()
        good.close()
        self.assertEqual(host, "b")

    def test_no_candidates_is_oserror(self):
        with self.assertRaises(OSError):
            bridge.connect_any([], 1, "t", "pcm", "tcp", 32)


if __name__ == "__main__":
    unittest.main()
