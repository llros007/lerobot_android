# !/usr/bin/env python

# Copyright 2026 The HuggingFace Inc. team. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import logging
import threading
import time

from lerobot.motors import (
    Motor,
    MotorNormMode,
    SerialMotorsBus,
)
from lerobot.utils.decorators import check_if_already_connected, check_if_not_connected

from ..teleoperator import Teleoperator
from .config_so_leader import SOLeaderTeleopConfig

logger = logging.getLogger(__name__)

_HOMING_POSITION_DIAGRAM = r"""
       ╭─────┬────────────────────┬──────╮ ◉╲═════╗   ← moveable claw
       │     │      forearm       │  ▤▤  │╤══╲════╝
       ╰┬───┬┴────────────────────┴──────┴┴═══════╝
        │   │                                  ███
        │   │                                  ███  ← handle
        │   │                                  ███
        │   │   upper arm
        │   │
        │   │
        │   │
   ╭────┴───┴────╮
   │   base ◉    │
   ╰──┬───────┬──╯
  ╭───┴───────┴───╮
  │▓▓▓ C-clamp ▓▓▓│
  ╰───────────────╯
 ═══════════════════════════════════════════════════
                table edge
"""


class SOLeader(Teleoperator):
    """Generic SO leader base for SO-100/101/10X teleoperators."""

    config_class = SOLeaderTeleopConfig
    name = "so_leader"

    def __init__(self, config: SOLeaderTeleopConfig):
        super().__init__(config)
        self.config = config
        norm_mode_body = MotorNormMode.DEGREES if config.use_degrees else MotorNormMode.RANGE_M100_100
        self.bus = SerialMotorsBus(
            port=self.config.port,
            motors={
                "shoulder_pan": Motor(1, "sts3215", norm_mode_body),
                "shoulder_lift": Motor(2, "sts3215", norm_mode_body),
                "elbow_flex": Motor(3, "sts3215", norm_mode_body),
                "wrist_flex": Motor(4, "sts3215", norm_mode_body),
                "wrist_roll": Motor(5, "sts3215", norm_mode_body),
                "gripper": Motor(6, "sts3215", MotorNormMode.RANGE_0_100),
            },
            calibration=self.calibration,
        )
        self._poll_stop = threading.Event()
        self._poll_lock = threading.Lock()
        self._polled_action: dict[str, float] | None = None
        self._poll_thread: threading.Thread | None = None

    @property
    def action_features(self) -> dict[str, type]:
        return {f"{motor}.pos": float for motor in self.bus.motors}

    @property
    def feedback_features(self) -> dict[str, type]:
        return self.action_features

    @property
    def is_connected(self) -> bool:
        return self.bus.is_connected

    @check_if_already_connected
    def connect(self, calibrate: bool = True) -> None:
        self.bus.connect()
        if not self.is_calibrated and calibrate:
            logger.info(
                "Mismatch between calibration values in the motor and the calibration file or no calibration file found"
            )
            self.calibrate()

        self.configure()
        # Calibration reads raw ticks itself. The poll normalizes degrees and
        # cannot start until a calibration file exists.
        if self.calibration:
            self._start_action_poll()
        logger.info(f"{self} connected.")

    @property
    def is_calibrated(self) -> bool:
        return self.bus.is_calibrated

    def calibrate(self) -> None:
        if self._keep_calibration_file(self.bus):
            return

        print(_HOMING_POSITION_DIAGRAM)
        print("Video walkthrough: https://huggingface.co/docs/lerobot/main/en/so101#calibration-video")
        self.calibration = self.bus.record_calibration("position", full_turn_motors=["wrist_roll"])
        self.bus.write_calibration(self.calibration)
        self._save_calibration()
        print("Calibration saved to", self.calibration_fpath)

    def configure(self) -> None:
        self.bus.disable_torque()
        self.bus.configure_motors()
        self.bus.set_operating_mode("position")

    def enable_torque(self) -> None:
        self.bus.enable_torque()

    def disable_torque(self) -> None:
        self.bus.disable_torque()

    def setup_motors(self) -> None:
        self.bus.setup_motors()

    @check_if_not_connected
    def get_action(self) -> dict[str, float]:
        # USB sync_read occasionally waits out the packet timeout (~50 ms).
        # That single wait is what drops a 30 Hz tick to ~20 Hz. The poll
        # thread absorbs it; the control loop only copies the latest sample.
        with self._poll_lock:
            action = self._polled_action
        if action is None:
            action = self._read_action()
        return dict(action)

    def _read_action(self) -> dict[str, float]:
        action = self.bus.sync_read("Present_Position", num_retry=self.config.num_read_retries)
        return {f"{motor}.pos": val for motor, val in action.items()}

    def _start_action_poll(self) -> None:
        self._poll_stop.clear()
        self._polled_action = self._read_action()
        self._poll_thread = threading.Thread(target=self._poll_actions, name="so-leader-poll", daemon=True)
        self._poll_thread.start()

    def _poll_actions(self) -> None:
        while not self._poll_stop.is_set():
            start = time.perf_counter()
            try:
                action = self.bus.sync_read("Present_Position", num_retry=0)
                action = {f"{motor}.pos": val for motor, val in action.items()}
            except Exception:
                if self._poll_stop.is_set():
                    return
                self._poll_stop.wait(0.02)
                continue
            with self._poll_lock:
                self._polled_action = action
            delay = 0.005 - (time.perf_counter() - start)
            if delay > 0:
                self._poll_stop.wait(delay)

    def _stop_action_poll(self) -> None:
        self._poll_stop.set()
        thread = self._poll_thread
        self._poll_thread = None
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout=2)

    @check_if_not_connected
    def send_feedback(self, feedback: dict[str, float]) -> None:
        goals = {k.removesuffix(".pos"): v for k, v in feedback.items() if k.endswith(".pos")}
        if goals:
            self.bus.sync_write("Goal_Position", goals)

    @check_if_not_connected
    def disconnect(self) -> None:
        self._stop_action_poll()
        self.bus.disconnect()
        logger.info(f"{self} disconnected.")


SO100Leader = SOLeader
SO101Leader = SOLeader
