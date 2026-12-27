"""HTTP client for the extended LeNeo Android Device Bridge endpoints.

Uses only the Python standard library so it works both inside LeRobot
and standalone on edge hosts (e.g., Raspberry Pi over USB Ethernet or LAN).
"""

from __future__ import annotations

import json
import threading
import time
import urllib.parse
import urllib.request
from collections.abc import Iterator
from typing import Any


class PhoneBridgeClient:
    """Client for sensors, audio, hardware controls, and runtime toggles on port 8080."""

    def __init__(self, base_url: str, timeout: float = 5.0) -> None:
        if "://" not in base_url:
            base_url = f"http://{base_url}:8080" if ":" not in base_url else f"http://{base_url}"
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout

    def _url(self, path: str, params: dict[str, Any] | None = None) -> str:
        clean_params = {
            k: ("1" if v is True else "0" if v is False else str(v))
            for k, v in (params or {}).items()
            if v is not None
        }
        if not clean_params:
            return f"{self.base_url}{path}"
        return f"{self.base_url}{path}?{urllib.parse.urlencode(clean_params)}"

    def _request_json(
        self,
        path: str,
        *,
        method: str = "GET",
        params: dict[str, Any] | None = None,
        json_body: dict[str, Any] | None = None,
        timeout: float | None = None,
    ) -> dict[str, Any]:
        url = self._url(path, params)
        data = None
        headers: dict[str, str] = {}
        if json_body is not None:
            data = json.dumps(json_body).encode("utf-8")
            headers["Content-Type"] = "application/json"
            if method == "GET":
                method = "POST"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        with urllib.request.urlopen(req, timeout=timeout or self.timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))

    # --- Discovery & runtime toggles ---

    def info(self) -> dict[str, Any]:
        return self._request_json("/info.json")

    def get_config(self) -> dict[str, Any]:
        return self._request_json("/config")

    def set_config(self, **kwargs: Any) -> dict[str, Any]:
        """Update feature toggles or camera/sensor defaults via POST /config."""
        return self._request_json("/config", method="POST", json_body=kwargs)

    def camera_config(self, **kwargs: Any) -> dict[str, Any]:
        """Read or update built-in camera settings (width, height, fps, quality, format, ae_lock, ev, persist)."""
        if not kwargs:
            return self._request_json("/cam/config")
        return self._request_json("/cam/config", method="POST", json_body=kwargs)

    def snapshot(self, camera: str = "back", timeout: float = 8.0) -> bytes:
        url = self._url(f"/cam/{camera}/snapshot")
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            return resp.read()

    # --- Sensors ---

    def list_sensors(self) -> dict[str, Any]:
        return self._request_json("/sensors/list")

    def read_sensors(
        self,
        *,
        rate: int | None = None,
        include_raw: bool = True,
        location: bool | None = None,
    ) -> dict[str, Any]:
        return self._request_json(
            "/sensors",
            params={"rate": rate, "include_raw": include_raw, "location": location},
        )

    def iter_sensors(
        self,
        *,
        hz: int = 50,
        rate: int | None = None,
        include_raw: bool = True,
        location: bool | None = None,
        timeout: float = 10.0,
    ) -> Iterator[dict[str, Any]]:
        """Yield live NDJSON sensor frames from /sensors/stream."""
        url = self._url(
            "/sensors/stream",
            {
                "hz": hz,
                "rate": rate,
                "include_raw": include_raw,
                "location": location,
                "format": "ndjson",
            },
        )
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            for raw_line in resp:
                line = raw_line.strip()
                if line:
                    yield json.loads(line.decode("utf-8"))

    # --- Hardware controls ---

    def torch(self, on: bool | str | None = None, *, camera: str | None = None) -> dict[str, Any]:
        return self._request_json("/torch", params={"on": on, "camera": camera})

    def vibrate(
        self,
        *,
        ms: int = 200,
        amp: int = -1,
        pattern: list[int] | None = None,
        stop: bool = False,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {"stop": True} if stop else {"ms": ms, "amp": amp}
        if pattern:
            params["pattern"] = ",".join(str(x) for x in pattern)
        return self._request_json("/vibrate", params=params)

    def display(
        self,
        *,
        mode: str | None = None,
        brightness: float | None = None,
        keep_screen_on: bool | None = None,
        text: str | None = None,
        clear_text: bool = False,
        gaze_x: float | None = None,
        gaze_y: float | None = None,
        clear_gaze: bool = False,
        blink: bool = False,
    ) -> dict[str, Any]:
        params: dict[str, Any] = {
            "mode": mode,
            "brightness": brightness,
            "keep_screen_on": keep_screen_on,
            "text": text,
            "clear_text": True if clear_text else None,
            "gaze_x": gaze_x,
            "gaze_y": gaze_y,
            "clear_gaze": True if clear_gaze else None,
            "blink": True if blink else None,
        }
        return self._request_json("/display", params=params)

    # --- Audio ---

    def volume(self, pct: int | None = None) -> dict[str, Any]:
        return self._request_json("/audio/volume", params={"level": pct})

    def speak(
        self,
        text: str,
        *,
        lang: str | None = None,
        rate: float = 1.0,
        pitch: float = 1.0,
        queue: bool = False,
    ) -> dict[str, Any]:
        return self._request_json(
            "/audio/tts",
            method="POST",
            json_body={
                "text": text,
                "lang": lang,
                "rate": rate,
                "pitch": pitch,
                "queue": queue,
            },
        )

    def play_audio(
        self,
        audio_bytes: bytes,
        *,
        rate: int = 16_000,
        channels: int = 1,
        timeout: float = 30.0,
    ) -> dict[str, Any]:
        """Play WAV (auto-detected) or raw 16-bit signed LE PCM on the phone speaker."""
        url = self._url("/audio/play", {"rate": rate, "channels": channels})
        req = urllib.request.Request(
            url,
            data=audio_bytes,
            headers={"Content-Type": "application/octet-stream"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def read_mic_chunk(
        self,
        num_bytes: int,
        *,
        wav: bool = True,
        rate: int = 16_000,
        channels: int = 1,
        source: str = "mic",
        timeout: float = 10.0,
    ) -> bytes:
        path = "/audio/mic.wav" if wav else "/audio/mic.pcm"
        url = self._url(path, {"rate": rate, "channels": channels, "source": source})
        buf = bytearray()
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            while len(buf) < num_bytes:
                chunk = resp.read(min(4096, num_bytes - len(buf)))
                if not chunk:
                    break
                buf.extend(chunk)
        return bytes(buf)


class SensorStream:
    """Background NDJSON sensor reader keeping only the newest frame for control loops."""

    def __init__(self, client: PhoneBridgeClient, *, hz: int = 50) -> None:
        self._client = client
        self._hz = hz
        self._lock = threading.Lock()
        self._latest: dict[str, Any] | None = None
        self._stamp = 0.0
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="phone-sensor-stream", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def latest(self) -> tuple[dict[str, Any] | None, float]:
        with self._lock:
            age = (time.monotonic() - self._stamp) if self._stamp > 0 else float("inf")
            return self._latest, age

    def _run(self) -> None:
        while not self._stop.is_set():
            try:
                for sample in self._client.iter_sensors(hz=self._hz):
                    if self._stop.is_set():
                        return
                    with self._lock:
                        self._latest = sample
                        self._stamp = time.monotonic()
            except Exception:
                if self._stop.is_set():
                    return
                time.sleep(0.25)
