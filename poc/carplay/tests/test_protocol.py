"""Local protocol tests. No USB, Bluetooth, ADB, or physical devices are used."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import socket
import struct
import subprocess
import threading
import time
import types
import unittest

ROOT = Path(__file__).resolve().parents[3]
POC = ROOT / "poc/carplay"
OUT = ROOT / "build/carplay-poc/protocol-tests"
BC = ROOT / "build/carplay-poc/deps/bcprov-jdk18on-1.87.jar"
CLASSPATH = os.pathsep.join([str(OUT), str(BC)])


def load_reference():
    spec = importlib.util.spec_from_file_location("reference_receiver", POC / "third_party/orangecar_receiver_sim.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def openssl_tool():
    found = os.environ.get("OPENSSL") or shutil.which("openssl")
    if found:
        return found
    # Nix installations may keep an existing tool out of PATH. No downloads.
    for path in Path("/nix/store").glob("*-openssl-*/bin/openssl"):
        try:
            with path.open("rb") as stream:
                header = stream.read(20)
            if header[:6] == b"\x7fELF\x02\x01" and header[18:20] == b"\x3e\x00":
                return str(path)
        except OSError:
            continue
    return None


def annex_b_units(data):
    return [unit.rstrip(b"\0") for unit in re.split(b"\0\0(?:\0)?\x01", data) if unit]


def make_fixture():
    fixture = OUT / "fixture"
    fixture.mkdir(exist_ok=True)
    source = fixture / "source.h264"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=800x480:rate=10",
                    "-frames:v", "10", "-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p",
                    "-x264-params", "aud=1:keyint=10:scenecut=0", "-f", "h264", "-y", str(source)],
                   check=True, timeout=30)
    config, frames, current = [], [], []
    for unit in annex_b_units(source.read_bytes()):
        kind = unit[0] & 31
        if kind in [7, 8]:
            config.append(unit)
            continue
        if kind == 9 and current:
            frames.append(current)
            current = []
        current.append(unit)
    if current:
        frames.append(current)
    prefix = b"\0\0\0\1"
    (fixture / "config.h264").write_bytes(b"".join(prefix + unit for unit in config))
    for n, units in enumerate(frames):
        (fixture / f"frame-{n:03d}.h264").write_bytes(b"".join(prefix + unit for unit in units))
    return fixture


class ProtocolTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        OUT.mkdir(parents=True, exist_ok=True)
        sources = sorted((ROOT / "carplay/src/main/java").rglob("*.java"))
        sources = [path for path in sources if path.name not in {"MainActivity.java", "WirelessCarPlay.java"}]
        sources += sorted((POC / "tests").glob("*.java"))
        if not BC.exists():
            raise RuntimeError("Run poc/carplay/tools/build.py --fetch --prepare-only to fetch pinned pairing dependency")
        subprocess.run(["javac", "--release", "8", "-Xlint:all,-options", "-cp", str(BC), "-d", str(OUT), *map(str, sources)], check=True)

    def test_pure_java_protocol(self):
        for source in sorted((POC / "tests").glob("*Test.java")):
            package = re.search(r"^package\s+([\w.]+);", source.read_text(), re.MULTILINE)
            name = (package.group(1) + "." if package else "") + source.stem
            with self.subTest(name=name):
                subprocess.run(["java", "-cp", CLASSPATH, name], check=True, timeout=30)

    @unittest.skipUnless(shutil.which("ffmpeg") and openssl_tool(), "ffmpeg and OpenSSL needed for video round trip")
    def test_network_session_against_independent_receiver(self):
        (OUT / "session-proof.json").unlink(missing_ok=True)
        fixture = make_fixture()
        receiver = load_reference()
        wire = bytearray()
        failures = []
        screen_ids = []
        event_replies = []
        count = 40

        class RecordingConnection:
            def __init__(self, connection): self.connection = connection
            def recv(self, size):
                data = self.connection.recv(size)
                wire.extend(data)
                return data
            def __getattr__(self, name): return getattr(self.connection, name)

        class RecordingListener:
            def __init__(self, listener): self.listener = listener
            def accept(self):
                connection, address = self.listener.accept()
                self.listener.close()
                return RecordingConnection(connection), address
            def __getattr__(self, name): return getattr(self.listener, name)

        original_channel = receiver.ScreenChannel

        class RecordedChannel(original_channel):
            def __init__(self, listener): super().__init__(RecordingListener(listener))

        receiver.ScreenChannel = RecordedChannel

        class VideoOnlySession(receiver.Session):
            # Exercise the event channel without claiming the upstream simulator's
            # audio/telephony survival suite. All control and screen handling is
            # the unchanged, independently written receiver implementation.
            def _car_borrows_audio(self):
                try:
                    # Real receivers can withhold all input until this command.
                    header = bytearray()
                    while not header.endswith(b"\r\n\r\n"):
                        chunk = self.event_conn.recv(1)
                        if not chunk or len(header) >= 32768:
                            raise AssertionError("Missing/bounded HID input-enable request")
                        header.extend(chunk)
                    lines = header.decode("ascii").split("\r\n")
                    fields = dict(line.split(": ", 1) for line in lines[1:] if ": " in line)
                    size = int(fields["Content-Length"])
                    body = bytearray()
                    while len(body) < size:
                        body.extend(self.event_conn.recv(size - len(body)))
                    command = plistlib.loads(body)
                    if command != {"type": "hidSetInputMode", "params": {"uuid": "poc-touch", "hidInputMode": 0}}:
                        raise AssertionError("Incorrect HID input-enable request")
                    self.event_conn.sendall(("RTSP/1.0 200 OK\r\nCSeq: " + fields["CSeq"] + "\r\nContent-Length: 0\r\n\r\n").encode())
                    time.sleep(0.8)
                    for report in [struct.pack("<BHH", 1, 400, 240), struct.pack("<BHH", 0, 400, 240)]:
                        event_replies.append(self.send_event_command({"type": "hidSendReport", "uuid": "poc-touch", "hidReport": report}))
                    event_replies.append(self.send_event_command({"type": "forceKeyFrame"}))
                except Exception as error:
                    failures.append(error)

            def handle(self, method, uri, headers, body):
                if method == "GET" and uri.startswith("/info"):
                    info = receiver.info_plist(800, 480)
                    info["hidDevices"] = [{"uuid": "poc-touch", "hidDescriptor": bytes.fromhex(
                        "050d0904a101094215002501750195018102750795018103050109300931150026ff7f751095028102c0")}]
                    receiver.STATS.requests.append("GET /info")
                    self.respond(headers.get("cseq", "0"), info)
                    return
                if body.startswith(b"bplist00"):
                    message = plistlib.loads(body)
                    for stream in message.get("streams", []):
                        if method == "SETUP" and stream.get("type") == 110:
                            screen_ids.append(stream["streamConnectionID"])
                return super().handle(method, uri, headers, body)

        args = types.SimpleNamespace(width=800, height=480, jaguar_audio_trap=True,
                                     trap_teardown_secs=2.3, expect_handback=False,
                                     request_ui_after=3, audio_setup_delay=0)
        server = socket.socket()
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        server.settimeout(10)
        port = server.getsockname()[1]
        sessions = []

        def serve():
            try:
                connection, _ = server.accept()
                connection.settimeout(10)
                session = VideoOnlySession(connection, args)
                sessions.append(session)
                session.serve()
            except Exception as error:
                failures.append(error)

        worker = threading.Thread(target=serve, daemon=True)
        worker.start()
        try:
            result = subprocess.run(["java", "-cp", CLASSPATH, "app.gearslip.carplay.SessionSmoke",
                                     str(port), str(fixture), str(count)], text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=25)
            (OUT / "session-stdout.txt").write_text(result.stdout)
            (OUT / "session-stderr.txt").write_text(result.stderr)
            self.assertEqual(result.returncode, 0, result.stderr)
            worker.join(3)
            self.assertFalse(worker.is_alive(), "Control session failed to shut down")
            self.assertEqual(failures, [])
            self.assertIn("touches=2 keyframes=1", result.stdout)
            self.assertEqual(len(event_replies), 3)
            self.assertEqual(receiver.STATS.frames, count)
            self.assertEqual(receiver.STATS.audio_setups, [])
            self.assertFalse(receiver.STATS.audio_trap_fired)
            self.assertEqual(receiver.STATS.main_audio_entity, receiver.ENTITY_ACCESSORY)
            self.assertGreaterEqual(receiver.STATS.requests.count("POST /feedback"), 2)
            self.assertTrue(any(request.startswith("TEARDOWN ") for request in receiver.STATS.requests))
            self.assertEqual(len(screen_ids), 1)
            decoded_frames = self.verify_video(wire, screen_ids[0], fixture)
            self.assertEqual(decoded_frames, count)
            report = {"physical_devices": "excluded", "receiver": "pinned independent OrangeCar receiver, video-only event fixture",
                      "frames_received": count, "frames_decrypted_and_decoded": decoded_frames,
                      "touch_events": 2, "keyframe_requests": 1,
                      "feedback_requests": receiver.STATS.requests.count("POST /feedback"),
                      "head_unit_compatibility": "not established; USB/iAP2 and pairing not exercised"}
            (OUT / "session-proof.json").write_text(json.dumps(report, indent=2) + "\n")
        finally:
            server.close()
            for session in sessions:
                session.dead = True
                if session.screen: session.screen.stop.set()
                for candidate in [session.conn, session.event_conn, session._event_sock, session._ka_sock]:
                    if candidate:
                        try: candidate.close()
                        except OSError: pass

    def verify_video(self, wire, stream_id, fixture):
        encrypted = bytearray()
        config = None
        at, frame_count, heartbeats = 0, 0, 0
        while at < len(wire):
            self.assertGreaterEqual(len(wire) - at, 128)
            size, = struct.unpack_from("<I", wire, at)
            opcode = wire[at + 4]
            header = wire[at:at + 128]
            payload = wire[at + 128:at + 128 + size]
            self.assertEqual(len(payload), size)
            if opcode == 0:
                encrypted.extend(payload)
                frame_count += 1
            elif opcode == 1:
                self.assertIsNone(config)
                self.assertEqual(struct.unpack_from("<ff", header, 16), (800.0, 480.0))
                config = bytes(payload)
            elif opcode == 5:
                self.assertEqual(plistlib.loads(payload), {})
                heartbeats += 1
            else:
                self.fail("Unexpected screen opcode " + str(opcode))
            at += 128 + size
        self.assertIsNotNone(config)
        self.assertGreaterEqual(heartbeats, 2)
        key = hashlib.sha512(("AirPlayStreamKey" + str(stream_id)).encode() + bytes(16)).digest()[:16]
        iv = hashlib.sha512(("AirPlayStreamIV" + str(stream_id)).encode() + bytes(16)).digest()[:16]
        decrypted = subprocess.run([openssl_tool(), "enc", "-d", "-aes-128-ctr", "-K", key.hex(), "-iv", iv.hex()],
                                   input=encrypted, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout
        annex_b = bytearray((fixture / "config.h264").read_bytes())
        recovered_units = []
        at = 0
        while at < len(decrypted):
            size, = struct.unpack_from("!I", decrypted, at)
            self.assertGreater(size, 0)
            self.assertLessEqual(at + 4 + size, len(decrypted))
            recovered_units.append(decrypted[at + 4:at + 4 + size])
            annex_b.extend(b"\0\0\0\1" + decrypted[at + 4:at + 4 + size])
            at += 4 + size
        source_frames = sorted(fixture.glob("frame-*.h264"))
        expected_units = []
        for n in range(frame_count):
            expected_units.extend(annex_b_units(source_frames[n % len(source_frames)].read_bytes()))
        self.assertEqual(recovered_units, expected_units, "Decrypted NALs differ from the independent encoder fixture")
        decoder = subprocess.run(["ffmpeg", "-v", "error", "-f", "h264", "-i", "pipe:0", "-f", "rawvideo",
                                  "-pix_fmt", "yuv420p", "pipe:1"], input=annex_b, stdout=subprocess.PIPE,
                                 stderr=subprocess.PIPE, check=True, timeout=20)
        decoded = decoder.stdout
        (OUT / "received.h264").write_bytes(annex_b)
        self.assertEqual(decoder.stderr, b"", "Decoder reported errors")
        self.assertEqual(len(decoded), frame_count * 800 * 480 * 3 // 2)
        one_frame = 800 * 480 * 3 // 2
        self.assertNotEqual(decoded[:one_frame], decoded[one_frame:one_frame * 2], "Expected animated video fixture")
        return frame_count


if __name__ == "__main__":
    unittest.main(verbosity=2)
