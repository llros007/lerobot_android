**English** | [中文](README.zh-CN.md)

# lerobot_android

The phone does not need root and can be used as it is. It uses the phone's built-in front camera. A USB camera and the servo control board plug straight into the phone over USB OTG to control a mobile robot.

![Phone mounted on the robot](media/phone-on-robot.gif)

The phone sits on the robot and shows the eyes. The follower serial adapter and the wrist camera plug into the phone. The PC records the front camera, the wrist camera, the arm, and the base together:

![Recorded front and wrist views](media/record-base.gif)

## What it does

- Teleoperate one arm from an SO-101 leader on the PC.
- Drive the differential-drive base from the keyboard while the arm follows the leader.
- Record one episode: joint positions, `x.vel`, `theta.vel`, and the phone cameras, in the normal LeRobot dataset format. Recording at 720p and 30 fps works now, using two USB cameras.

## How it works

The phone app owns the follower USB serial port. A 30 Hz loop on the phone reads the servos and writes the latest goal, the same pattern as a LeKiwi host. The PC does not wait for a Wi-Fi round trip inside that servo tick. It talks to the phone with `host://<phone-ip>` (commands on port 9101, state on port 9102). Cameras are MJPEG over HTTP on port 8080. The leader arm stays on the PC.

The phone encodes each camera frame as JPEG and streams MJPEG, instead of sending raw pixels. The PC reads that stream in the background and the control loop uses only the newest frame, so a late frame does not stall the 30 Hz arm loop. The socket timeout is 15 seconds because the first open of a USB camera takes a few seconds.

Putting the serial link on the PC means every tick reads and writes across Wi-Fi. Each tick waits for a round trip, and the loop falls below 30 Hz. The read and write now stay on the phone, next to USB. The PC only exchanges the newest goal and the newest state, so Wi-Fi delay sits outside the servo period.

`lerobot/` is the [Hugging Face LeRobot](https://github.com/huggingface/lerobot) tree at tag **v0.7.1** (commit `059f344`), plus the XLeRobot robot, the phone host client, and an MJPEG camera. Dependencies match the upstream `pyproject.toml`. Python **3.12** is required. This folder does not include the upstream Git history. `android/` is the phone app.

A debug APK is in [`release/lerobot-android-debug.apk`](release/lerobot-android-debug.apk).

## Why a phone

1. The phone already has a screen, cameras, an NPU, an IMU, GNSS, 5G, Wi-Fi, microphone, speaker, flashlight, vibrator, and a compass. Those parts do not have to be bought and wired one by one.
2. All built-in sensors, audio I/O, flashlight, haptics, and screen/eyes HUD can now be exposed over the same port `8080` HTTP bridge, with per-subsystem toggle switches in the app UI and via `POST /config`.

## Phone sensors, audio, hardware controls & subsystem toggles

Every subsystem has a toggle switch in the phone app (and at `GET`/`POST /config`) so unused hardware stays idle (0% CPU/power):

| Subsystem | Endpoints | Notes |
| --- | --- | --- |
| Built-in cameras | `GET /cam/<back\|front\|id>/mjpeg`, `.../snapshot`, `GET/POST /cam/config` | Configurable `width`, `height`, `fps`, `quality`, `format` (`jpeg` / `yuv`), `ae_lock`, `exposure_comp` |
| All Android sensors | `GET /sensors/list`, `GET /sensors`, `GET /sensors/stream?hz=50&format=ndjson\|sse` | Dynamic discovery (`TYPE_ALL`: accel, gyro, mag, orientation, light, proximity, pressure, etc.), derived roll/pitch/yaw, battery & thermal telemetry, opt-in GNSS; demand-driven with 30 s idle auto-off |
| Audio I/O | `GET /audio/mic.wav`, `GET /audio/mic.pcm`, `POST /audio/play`, `GET/POST /audio/volume`, `POST /audio/tts` | On-demand `AudioRecord` mic stream (PCM/WAV) and streaming `AudioTrack` speaker playback |
| Hardware controls | `GET/POST /torch?on=1\|0`, `GET/POST /vibrate?ms=150`, `GET/POST /display`, `GET/POST /eyes` | Coordinated Camera2 torch (works even while streaming), haptics, and display mode (`auto` / `dashboard` / `eyes` / `black`, gaze, status text, brightness) |
| Config & toggles | `GET/POST /config` | Persist and toggle `back_camera`, `front_camera`, `uvc`, `serial`, `sensors`, `audio`, `controls`, `location`, `start_on_boot`, camera & sensor settings |

A zero-dependency Python client (`PhoneBridgeClient`, `SensorStream`) is provided in `lerobot/src/lerobot/robots/so_follower/phone_bridge.py`:

```python
from lerobot.robots.so_follower.phone_bridge import PhoneBridgeClient

phone = PhoneBridgeClient("http://<phone-ip>:8080")
print(phone.read_sensors()["derived"])
phone.torch(True)
phone.display(mode="eyes", text="Ready", blink=True)
```

## To do

- [ ] ROS 2: publish the cameras, joint state, and base velocity.

## 1. Computer

```bash
conda create -n lerobot python=3.12 -y
conda activate lerobot
pip install -e "lerobot[feetech,core_scripts]"
```

`feetech` is the hardware extra upstream uses for Feetech STS servos, and `core_scripts` brings the keyboard and dataset recording. The rest of the environment matches the official package.

## 2. Phone

Build and install `android/` (JDK 17). On the phone, turn on OTG, allow camera, notification, and USB permission, then start the foreground bridge service. If the camera and the serial adapter share one OTG port, use a USB hub.

The follower arm's USB serial adapter plugs into the phone. The first serial port is driven on the phone (command port 9101, state port 9102). Extra serial adapters stay raw TCP from port 9000, but LeRobot 0.7.1 can no longer open them: its motor bus needs a real serial port. The leader arm plugs into the computer, not the phone.

The phone and the computer must be on the same LAN. The app shows the phone IP. Open `http://<phone-ip>:8080/info.json` and copy the camera URLs from there. `width`, `height`, and `fps` are required on every camera. `warmup_s: 10` covers a slow first open of a USB camera.

## 3. Calibrate once

`host://` cannot run interactive calibration. Plug the follower into the computer once, calibrate it, then move that USB adapter back to the phone. Use the same `--robot.id` afterwards. `<leader-port>` is the leader device on the computer, such as `/dev/ttyACM0`. The follower port is the device node it gets while plugged into the computer.

```bash
lerobot-calibrate \
  --teleop.type=so101_leader \
  --teleop.port=<leader-port> \
  --teleop.id=<leader-id>

lerobot-calibrate \
  --robot.type=xlerobot \
  --robot.port=<follower-port-on-pc> \
  --robot.id=<robot-id>
```

Example:

```bash
lerobot-calibrate \
  --teleop.type=so101_leader \
  --teleop.port=/dev/ttyACM1 \
  --teleop.id=7vw_leader_arm

lerobot-calibrate \
  --robot.type=xlerobot \
  --robot.port=/dev/ttyACM0 \
  --robot.id=xlerobot_single
```

## 4. Teleoperate one arm

The keyboard and the leader arm are combined by LeRobot's own `composite` teleoperator. `w` / `s` drive forward and back, `z` / `x` turn left and right, `+` / `-` raise and lower speed. `--teleop.mapping.key_bindings` changes the keys. For a gamepad, install the `gamepad` extra and use `--teleop.base.type=gamepad --teleop.base.use_gripper=false`. `<phone-ip>` is the address shown in the app.

```bash
conda activate lerobot
lerobot-teleoperate \
  --robot.type=xlerobot \
  --robot.port=host://<phone-ip> \
  --robot.id=<robot-id> \
  --teleop.type=composite \
  --teleop.base.type=keyboard \
  --teleop.arm.type=so101_leader \
  --teleop.arm.port=<leader-port> \
  --teleop.arm.id=<leader-id>
```

Example:

```bash
conda activate lerobot
lerobot-teleoperate \
  --robot.type=xlerobot \
  --robot.port=host://192.168.124.10 \
  --robot.id=xlerobot_single \
  --teleop.type=composite \
  --teleop.base.type=keyboard \
  --teleop.arm.type=so101_leader \
  --teleop.arm.port=/dev/ttyACM1 \
  --teleop.arm.id=7vw_leader_arm
```

## 5. Record one episode

Right arrow or `n` ends the episode early, Left or `r` re-records, Esc or `q` quits. Set both cameras to 1280×720 at 30 fps. Use the wrist URL from `info.json`.

```bash
conda activate lerobot
lerobot-record \
  --robot.type=xlerobot \
  --robot.port=host://<phone-ip> \
  --robot.id=<robot-id> \
  --teleop.type=composite \
  --teleop.base.type=keyboard \
  --teleop.arm.type=so101_leader \
  --teleop.arm.port=<leader-port> \
  --teleop.arm.id=<leader-id> \
  --play_sounds=false \
  --robot.cameras="{ front: {type: mjpeg, url: http://<phone-ip>:8080/cam/front/mjpeg, width: 1280, height: 720, fps: 30, warmup_s: 10}, wrist: {type: mjpeg, url: http://<phone-ip>:8080/uvc/<uvc-id>/mjpeg, width: 1280, height: 720, fps: 30, warmup_s: 10} }" \
  --dataset.repo_id=local/xlerobot_1ep \
  --dataset.root=<dataset-dir> \
  --dataset.single_task="teleop demo" \
  --dataset.num_episodes=1 \
  --dataset.episode_time_s=30 \
  --dataset.reset_time_s=5 \
  --dataset.push_to_hub=false \
  --dataset.streaming_encoding=true \
  --dataset.encoder_threads=2
```

Example:

```bash
conda activate lerobot
lerobot-record \
  --robot.type=xlerobot \
  --robot.port=host://192.168.124.10 \
  --robot.id=xlerobot_single \
  --teleop.type=composite \
  --teleop.base.type=keyboard \
  --teleop.arm.type=so101_leader \
  --teleop.arm.port=/dev/ttyACM1 \
  --teleop.arm.id=7vw_leader_arm \
  --play_sounds=false \
  --robot.cameras="{ front: {type: mjpeg, url: http://192.168.124.10:8080/cam/front/mjpeg, width: 1280, height: 720, fps: 30, warmup_s: 10}, wrist: {type: mjpeg, url: http://192.168.124.10:8080/uvc/2004/mjpeg, width: 1280, height: 720, fps: 30, warmup_s: 10} }" \
  --dataset.repo_id=local/xlerobot_host_1ep \
  --dataset.root=/home/fishros/workspace/ai/apps/lerobot_data/local/xlerobot_host_1ep \
  --dataset.single_task="teleop demo" \
  --dataset.num_episodes=1 \
  --dataset.episode_time_s=30 \
  --dataset.reset_time_s=5 \
  --dataset.push_to_hub=false \
  --dataset.streaming_encoding=true \
  --dataset.encoder_threads=2
```

```bash
lerobot-dataset-viz \
  --repo-id local/xlerobot_1ep \
  --root <dataset-dir> \
  --episode-index 0 \
  --display-compressed-images
```

Example:

```bash
lerobot-dataset-viz \
  --repo-id local/xlerobot_host_1ep \
  --root /home/fishros/workspace/ai/apps/lerobot_data/local/xlerobot_host_1ep \
  --episode-index 0 \
  --display-compressed-images
```

## License

This repository is under the [Apache License 2.0](LICENSE). `lerobot/` keeps the upstream Hugging Face copyright notices, also Apache 2.0.
