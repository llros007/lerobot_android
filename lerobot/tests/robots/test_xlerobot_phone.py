"""XLerobot through a fake phone: its 30 Hz servo host and its MJPEG camera."""

import io
import json
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
from PIL import Image

pytest.importorskip("rustypot")

from lerobot.cameras.mjpeg import MjpegCameraConfig
from lerobot.configs.dataset import DatasetRecordConfig
from lerobot.datasets.lerobot_dataset import LeRobotDataset
from lerobot.motors import MotorCalibration
from lerobot.processor import KeyboardToBaseActionProcessorStep
from lerobot.robots.bi_xlerobot import BiXLerobot, BiXLerobotConfig
from lerobot.robots.so_follower import phone_host
from lerobot.robots.xlerobot import XLerobot, XLerobotConfig
from lerobot.scripts import lerobot_record
from lerobot.teleoperators import Teleoperator, TeleoperatorConfig
from lerobot.teleoperators.composite import CompositeTeleoperator
from lerobot.teleoperators.keyboard import KeyboardTeleopConfig

MOTORS = ("shoulder_pan", "shoulder_lift", "elbow_flex", "wrist_flex", "wrist_roll", "gripper")
CALIBRATION = {
    **{f"arm_{name}": MotorCalibration(i + 1, 0, 0, 1000, 3000) for i, name in enumerate(MOTORS)},
    "base_left_wheel": MotorCalibration(7, 0, 0, 0, 4095),
    "base_right_wheel": MotorCalibration(8, 0, 0, 0, 4095),
}


class FakePhone:
    """Sends the positions it was last told, and wheel speeds as registers: the sign is bit 15."""

    def __init__(self):
        self.pos, self.vel, self.received = [2000] * 6, [0, 0], []
        self._closing = threading.Event()
        self._sockets = [socket.create_server(("127.0.0.1", 0)) for _ in range(2)]
        self.cmd_port, self.obs_port = (s.getsockname()[1] for s in self._sockets)
        phone = self

        class Camera(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):  # noqa: N802
                self.send_response(200)
                self.end_headers()
                shade = 0
                while not phone._closing.is_set():
                    shade = (shade + 8) % 256
                    jpeg = io.BytesIO()
                    Image.new("RGB", (64, 48), (shade, 0, 0)).save(jpeg, "JPEG")
                    data = jpeg.getvalue()
                    try:
                        self.wfile.write(
                            b"--frame\r\nContent-Length: %d\r\n\r\n" % len(data) + data + b"\r\n"
                        )
                    except OSError:
                        return
                    time.sleep(1 / 60)

        self._http = ThreadingHTTPServer(("127.0.0.1", 0), Camera)
        self._http.daemon_threads = True
        self.url = f"http://127.0.0.1:{self._http.server_port}/cam/front/mjpeg"
        for target in (self._http.serve_forever, self._commands, self._observations):
            threading.Thread(target=target, daemon=True).start()

    def _commands(self):
        while not self._closing.is_set():
            try:
                connection, _ = self._sockets[0].accept()
            except OSError:
                return
            with connection, connection.makefile() as lines:
                for line in lines:
                    message = json.loads(line)
                    self.received.append(message)
                    self.pos = message.get("pos", self.pos)
                    self.vel = message.get("vel", self.vel)

    def _observations(self):
        while not self._closing.is_set():
            try:
                connection, _ = self._sockets[1].accept()
            except OSError:
                return
            with connection:
                while not self._closing.is_set():
                    try:
                        connection.sendall((json.dumps({"pos": self.pos, "vel": self.vel}) + "\n").encode())
                    except OSError:
                        break
                    time.sleep(1 / 60)

    def close(self):
        self._closing.set()
        self._http.shutdown()
        self._http.server_close()
        for server in self._sockets:
            server.close()


@pytest.fixture
def phone(monkeypatch):
    fake = FakePhone()
    init = phone_host.PhoneHostBus.__init__

    def on_test_ports(self, *args, **kwargs):
        init(self, *args, **kwargs)
        self.cmd_port, self.obs_port = fake.cmd_port, fake.obs_port

    monkeypatch.setattr(phone_host.PhoneHostBus, "__init__", on_test_ports)
    yield fake
    fake.close()


@pytest.fixture
def config(phone, tmp_path):
    (tmp_path / "test.json").write_text(json.dumps({k: vars(v) for k, v in CALIBRATION.items()}))
    camera = MjpegCameraConfig(url=phone.url, width=64, height=48, fps=30, warmup_s=5)
    return XLerobotConfig(
        id="test", port="host://127.0.0.1", calibration_dir=tmp_path, cameras={"front": camera}
    )


def wait_for(condition, timeout_s=2.0):
    deadline = time.monotonic() + timeout_s
    while not condition() and time.monotonic() < deadline:
        time.sleep(0.01)
    return condition()


def test_arm_and_wheels_through_the_phone(phone, config):
    robot = XLerobot(config)
    robot.connect()
    try:
        # As a leader sends it, without the arm prefix. 2000 is the middle of the calibrated range.
        joints = {f"{name}.pos": 0.0 for name in MOTORS}
        sent = robot.send_action({**joints, "x.vel": 0.1, "theta.vel": 0.0})
        assert sent["arm_shoulder_pan.pos"] == 0.0
        assert wait_for(lambda: any(phone.vel))
        left, right = phone.vel
        assert left & 0x8000 and not right & 0x8000  # the wheels are mounted opposite to each other
        assert left & 0x7FFF == right
        assert wait_for(lambda: robot.get_observation()["x.vel"] == pytest.approx(0.1, abs=0.001))
        observation = robot.get_observation()
        assert observation["theta.vel"] == pytest.approx(0.0, abs=0.1)
        assert observation["arm_shoulder_pan.pos"] == pytest.approx(0.0, abs=0.1)
        assert observation["front"][:2] == b"\xff\xd8"
    finally:
        robot.disconnect()
    assert wait_for(lambda: phone.received[-1] == {"torque": 0})
    assert phone.vel == [0, 0]


def test_raw_tcp_ports_are_refused(config):
    config.port = "socket://127.0.0.1:9000"
    with pytest.raises(ValueError, match="host://"):
        XLerobot(config)


class FakeDevice(Teleoperator):
    """A leader arm in the middle, or a keyboard with W held down."""

    config_class = TeleoperatorConfig

    def __init__(self, name, action):
        self.name, self.id, self._action, self._connected = name, "fake", action, False

    action_features = property(lambda self: dict.fromkeys(self._action, float))
    feedback_features = property(lambda self: {})
    is_connected = property(lambda self: self._connected)
    is_calibrated = True

    def connect(self, calibrate=True):
        self._connected = True

    def disconnect(self):
        self._connected = False

    def calibrate(self): ...

    def configure(self): ...

    def send_feedback(self, feedback): ...

    def get_action(self):
        return dict(self._action)


def test_record_with_a_leader_and_a_keyboard(phone, config, tmp_path, monkeypatch):
    """The JPEG frames of the phone go to the dataset without decoding, and become MP4 during the reset."""
    teleop = CompositeTeleoperator(
        [
            (FakeDevice("keyboard", {"w": None}), ""),
            (FakeDevice("so_leader", {f"{name}.pos": 0.0 for name in MOTORS}), "arm_"),
        ],
        mapping=KeyboardToBaseActionProcessorStep(),
    )
    monkeypatch.setattr(lerobot_record, "make_teleoperator_from_config", lambda *args, **kwargs: teleop)
    dataset = DatasetRecordConfig(
        repo_id="test/phone",
        root=tmp_path / "dataset",
        single_task="drive",
        fps=30,
        num_episodes=2,
        episode_time_s=1,
        reset_time_s=1,
        push_to_hub=False,
        streaming_encoding=True,
    )
    lerobot_record.record(
        lerobot_record.RecordConfig(
            robot=config, teleop=KeyboardTeleopConfig(), dataset=dataset, play_sounds=False
        )
    )

    recorded = LeRobotDataset(dataset.repo_id, root=dataset.root)
    assert recorded.num_episodes == 2
    assert recorded.num_frames >= 40
    for index in (0, recorded.num_frames - 1):
        assert recorded[index]["observation.images.front"].shape == (3, 48, 64)
    names = recorded.meta.features["action"]["names"]
    action = dict(zip(names, recorded[recorded.num_frames - 1]["action"].tolist(), strict=True))
    assert action["x.vel"] == pytest.approx(0.1)
    assert action["arm_wrist_roll.pos"] == 0.0
    assert phone.vel == [0, 0]


def test_calibration_leaves_the_wheels_at_the_whole_encoder(tmp_path, monkeypatch):
    robot = XLerobot(XLerobotConfig(id="new", port="/dev/null", calibration_dir=tmp_path))
    arm = {name: motor for name, motor in CALIBRATION.items() if name.startswith("arm_")}
    written = []
    monkeypatch.setattr(robot.bus, "record_calibration", lambda *args, **kwargs: dict(arm))
    monkeypatch.setattr(robot.bus, "write_calibration", written.append)
    robot.calibrate()
    assert robot.calibration == CALIBRATION
    assert written == [CALIBRATION]
    assert (
        XLerobot(XLerobotConfig(id="new", port="/dev/null", calibration_dir=tmp_path)).calibration
        == CALIBRATION
    )


def test_two_arms_refuse_the_phone(tmp_path):
    ports = {"port1": "/dev/null", "port2": "/dev/null"}
    robot = BiXLerobot(BiXLerobotConfig(id="two", calibration_dir=tmp_path, **ports))
    assert {
        "left_arm_gripper.pos",
        "right_arm_gripper.pos",
        "x.vel",
        "theta.vel",
    } <= robot.action_features.keys()
    with pytest.raises(ValueError, match="one servo bus"):
        BiXLerobot(
            BiXLerobotConfig(id="two", calibration_dir=tmp_path, **ports | {"port2": "host://127.0.0.1"})
        )
