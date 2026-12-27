"""Unit tests for PhoneBridgeClient against a lightweight local HTTP stub."""

from __future__ import annotations

import importlib.util
import json
import pathlib
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

_MODULE_PATH = (
    pathlib.Path(__file__).resolve().parents[1]
    / "src/lerobot/robots/so_follower/phone_bridge.py"
)
_SPEC = importlib.util.spec_from_file_location("phone_bridge", _MODULE_PATH)
assert _SPEC and _SPEC.loader
_MOD = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(_MOD)
PhoneBridgeClient = _MOD.PhoneBridgeClient


class _MockBridgeHandler(BaseHTTPRequestHandler):
    last_post: dict = {}

    def log_message(self, format: str, *args) -> None:
        return

    def _send_json(self, payload: dict, code: int = 200) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        query = {k: v[0] for k, v in parse_qs(parsed.query).items()}
        if parsed.path == "/sensors":
            self._send_json({"ok": True, "orientation_deg": {"roll": 1.5, "pitch": -2.0}, "query": query})
        elif parsed.path == "/sensors/stream":
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson")
            self.end_headers()
            for i in range(3):
                line = (json.dumps({"seq": i, "hz": int(query.get("hz", "50"))}) + "\n").encode("utf-8")
                self.wfile.write(line)
                self.wfile.flush()
        elif parsed.path == "/torch":
            self._send_json({"ok": True, "torch_on": query.get("on") == "1"})
        elif parsed.path == "/display":
            self._send_json({"mode": query.get("mode", "auto"), "text": query.get("text")})
        else:
            self._send_json({"error": "not_found"}, code=404)

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length)
        if parsed.path == "/config":
            data = json.loads(body.decode("utf-8"))
            type(self).last_post = data
            self._send_json({"ok": True, **data})
        elif parsed.path == "/audio/play":
            self._send_json({"ok": True, "bytes_played": len(body)})
        else:
            self._send_json({"error": "not_found"}, code=404)


class PhoneBridgeClientTest(unittest.TestCase):
    def setUp(self) -> None:
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), _MockBridgeHandler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.client = PhoneBridgeClient(f"http://127.0.0.1:{self.port}")

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def test_sensors_and_stream(self) -> None:
        snap = self.client.read_sensors(rate=50)
        self.assertEqual(snap["orientation_deg"]["roll"], 1.5)
        frames = list(self.client.iter_sensors(hz=25))
        self.assertEqual(len(frames), 3)
        self.assertEqual(frames[2]["hz"], 25)

    def test_config_and_controls(self) -> None:
        cfg = self.client.set_config(uvc=False, serial=False, sensors=True)
        self.assertFalse(cfg["uvc"])
        self.assertTrue(cfg["sensors"])
        self.assertTrue(self.client.torch(True)["torch_on"])
        disp = self.client.display(mode="eyes", text="ready")
        self.assertEqual(disp["mode"], "eyes")
        self.assertEqual(disp["text"], "ready")

    def test_play_audio(self) -> None:
        res = self.client.play_audio(b"\x00\x01" * 100, rate=16000)
        self.assertTrue(res["ok"])
        self.assertEqual(res["bytes_played"], 200)


if __name__ == "__main__":
    unittest.main()
