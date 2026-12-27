[English](README.md) | **中文**

# lerobot_android

手机不需要 root，装上就能直接用。用手机自带的前置相机，把 USB 相机和舵机控制板接到手机的 USB OTG 上，就可以控制移动机器人。

![手机装在机器人上](media/phone-on-robot.gif)

手机装在机器人上，屏幕显示眼睛。从臂串口和腕部摄像头插在手机上。电脑把前置相机、腕部相机、手臂和底盘录在一起：

![录制的前置和腕部画面](media/record-base.gif)

## 这个项目能做什么

- 用电脑上的 SO-101 主臂遥操一条从臂。
- 手臂跟着主臂的同时，用键盘开差速底盘。
- 录一集数据：关节、`x.vel`、`theta.vel` 和手机摄像头，格式就是普通的 LeRobot 数据集。目前可以 720p、30 fps 录制，用两路 USB 摄像头。

## 怎么做的

手机 App 占着从臂的 USB 串口。手机上有一个 30 Hz 循环读舵机、写下最新目标，做法和 LeKiwi 的主机一样。电脑的舵机节拍里不再等一次 Wi-Fi 来回。电脑用 `host://<手机IP>` 连接手机（命令端口 9101，状态端口 9102）。摄像头是 8080 端口上的 MJPEG。主臂留在电脑上。

摄像头在手机上编成 JPEG，按 MJPEG 推流，不传原始像素。电脑在后台收流，控制循环只用最新一帧，所以某一帧来得慢也不会拖住 30 Hz 的手臂。第一次打开 USB 摄像头要几秒，套接字超时留到 15 秒。

串口如果放在电脑上、每拍都经 Wi-Fi 读一次再写一次，一拍就要等一个来回，循环会掉到 30 Hz 以下。现在读写留在手机上、紧挨着 USB。电脑只交换最新的目标和最新的状态，Wi-Fi 延迟不进舵机周期。

`lerobot/` 基于官方 [LeRobot](https://github.com/huggingface/lerobot) tag **v0.7.1**（提交 `059f344`），并加上了 XLeRobot、手机主机客户端和 MJPEG 相机。依赖与官方 `pyproject.toml` 相同，需要 **Python 3.12**。这个目录不带官方 Git 历史。`android/` 是手机端。

调试 APK 在 [`release/lerobot-android-debug.apk`](release/lerobot-android-debug.apk)。

## 为什么用手机

1. 手机自带高性能屏幕、摄像头、NPU、IMU、GNSS、5G、Wi-Fi、麦克风、扬声器、闪光灯、振动马达和指南针。这些不用再单独买、单独接线。
2. 所有内置传感器、音频收发、闪光灯、振动马达以及屏幕/机器人眼睛界面现已通过同一 8080 HTTP 桥接对外暴露，并可在 App 界面或 `POST /config` 按需开关各子系统。

## 传感器、音频、硬件控制与子系统开关

App 界面及 `GET`/`POST /config` 提供每个子系统的独立开关，未开启或无客户端访问时自动休眠以降低功耗：

| 子系统 | 接口 | 说明 |
| --- | --- | --- |
| 内置摄像头 | `GET /cam/<back\|front\|id>/mjpeg`、`.../snapshot`、`GET/POST /cam/config` | 支持在线调整分辨率、帧率、JPEG 质量、`jpeg`/`yuv`、AE 锁定和曝光补偿 |
| 全部传感器 | `GET /sensors/list`、`GET /sensors`、`GET /sensors/stream?hz=50&format=ndjson\|sse` | 自动枚举全部 `Sensor.TYPE_ALL` 硬件传感器、姿态解算、电池与温度遥测、可选 GNSS；按需启动并在空闲 30 秒后自动关闭 |
| 双向音频 | `GET /audio/mic.wav`、`GET /audio/mic.pcm`、`POST /audio/play`、`GET/POST /audio/volume`、`POST /audio/tts` | 按需采集麦克风 WAV/PCM 流，以及流式扬声器播放与 TTS |
| 硬件与屏幕 | `GET/POST /torch?on=1\|0`、`GET/POST /vibrate?ms=150`、`GET/POST /display`、`GET/POST /eyes` | 与 Camera2 协同的闪光灯控制（推流期间可用）、振动反馈、屏幕模式（`auto`/`dashboard`/`eyes`/`black`、视线与状态文案） |
| 子系统配置 | `GET/POST /config` | 持久化开关 `back_camera`、`front_camera`、`uvc`、`serial`、`sensors`、`audio`、`controls`、`location`、`start_on_boot` 及相机/传感器参数 |

Python 端提供了零外部依赖的客户端 `lerobot/src/lerobot/robots/so_follower/phone_bridge.py`（`PhoneBridgeClient`、`SensorStream`）。

## 待办

- [ ] 支持 ROS 2：发布摄像头、关节状态和底盘速度。

## 1. 电脑

```bash
conda create -n lerobot python=3.12 -y
conda activate lerobot
pip install -e "lerobot[feetech,core_scripts]"
```

`feetech` 是官方给飞特 STS 舵机用的硬件扩展，`core_scripts` 提供键盘和数据集录制，其余环境和官方包一致。

## 2. 手机

用 JDK 17 编译并安装 `android/`。手机打开 OTG，允许相机、通知和 USB 权限，然后打开后台转发服务。摄像头和串口共用一个 OTG 口时，用 USB Hub。

从臂的 USB 串口插在手机上。第一路串口由手机驱动（命令端口 9101，状态端口 9102）。多出来的串口仍是从 9000 起的原始 TCP，但 LeRobot 0.7.1 的电机总线只能打开真实串口，不能再直接连接它们。主臂插在电脑上，不插手机。

手机和电脑要在同一个局域网。App 上能看到手机 IP。打开 `http://<手机IP>:8080/info.json`，用里面的摄像头地址。每路相机都必须写 `width`、`height`、`fps`。`warmup_s: 10` 是为了盖住 USB 摄像头第一次打开较慢的情况。

## 3. 先标定一次

`host://` 不能做交互式标定。把从臂插到电脑上标定一次，再把这个 USB 转接插回手机。之后继续用同一个 `--robot.id`。`<主臂串口>` 是主臂在电脑上的设备，例如 `/dev/ttyACM0`。从臂标定用它插在电脑上时的串口。

```bash
lerobot-calibrate \
  --teleop.type=so101_leader \
  --teleop.port=<主臂串口> \
  --teleop.id=<主臂标定名>

lerobot-calibrate \
  --robot.type=xlerobot \
  --robot.port=<从臂在电脑上的串口> \
  --robot.id=<机器人标定名>
```

例如：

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

## 4. 单臂遥操

键盘和主臂由 LeRobot 自带的 `composite` 遥操作器组合。`w` / `s` 前进后退，`z` / `x` 左右转，`+` / `-` 加减速度，用 `--teleop.mapping.key_bindings` 可以改键。用手柄时安装 `gamepad` 依赖，并写 `--teleop.base.type=gamepad --teleop.base.use_gripper=false`。`<手机IP>` 用 App 上看到的地址。

```bash
conda activate lerobot
lerobot-teleoperate \
  --robot.type=xlerobot \
  --robot.port=host://<手机IP> \
  --robot.id=<机器人标定名> \
  --teleop.type=composite \
  --teleop.base.type=keyboard \
  --teleop.arm.type=so101_leader \
  --teleop.arm.port=<主臂串口> \
  --teleop.arm.id=<主臂标定名>
```

例如：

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

## 5. 录制一集

右方向键或 `n` 提前结束，左方向键或 `r` 重录，Esc 或 `q` 退出。两路相机都写 1280×720、30 fps。腕部地址换成 `info.json` 里的 UVC 项。

```bash
conda activate lerobot
lerobot-record \
  --robot.type=xlerobot \
  --robot.port=host://<手机IP> \
  --robot.id=<机器人标定名> \
  --teleop.type=composite \
  --teleop.base.type=keyboard \
  --teleop.arm.type=so101_leader \
  --teleop.arm.port=<主臂串口> \
  --teleop.arm.id=<主臂标定名> \
  --play_sounds=false \
  --robot.cameras="{ front: {type: mjpeg, url: http://<手机IP>:8080/cam/front/mjpeg, width: 1280, height: 720, fps: 30, warmup_s: 10}, wrist: {type: mjpeg, url: http://<手机IP>:8080/uvc/<UVC设备号>/mjpeg, width: 1280, height: 720, fps: 30, warmup_s: 10} }" \
  --dataset.repo_id=local/xlerobot_1ep \
  --dataset.root=<数据集目录> \
  --dataset.single_task="teleop demo" \
  --dataset.num_episodes=1 \
  --dataset.episode_time_s=30 \
  --dataset.reset_time_s=5 \
  --dataset.push_to_hub=false \
  --dataset.streaming_encoding=true \
  --dataset.encoder_threads=2
```

例如：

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
  --root <数据集目录> \
  --episode-index 0 \
  --display-compressed-images
```

例如：

```bash
lerobot-dataset-viz \
  --repo-id local/xlerobot_host_1ep \
  --root /home/fishros/workspace/ai/apps/lerobot_data/local/xlerobot_host_1ep \
  --episode-index 0 \
  --display-compressed-images
```

## 协议

本仓库使用 [Apache License 2.0](LICENSE)。`lerobot/` 仍保留上游 Hugging Face 的版权声明，同样是 Apache 2.0。
