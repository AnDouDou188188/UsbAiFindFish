# UsbAiFindFish — AI探鱼 / USB AI Fishing Camera (Android)

![Version](https://img.shields.io/badge/version-1.0.3-blue) ![Platform](https://img.shields.io/badge/platform-Android%208.0%2B-green) ![Offline](https://img.shields.io/badge/inference-100%25%20on--device-orange)

> **v1.0.3 正式版 / Official release**：以 **USB 水下探鱼摄像头（UVC）为核心**的 Android 智能探鱼应用——内嵌 libuvc 直开摄像头，系统 USB 授权后即插即用，拔出/插入自动切换，手机前后置摄像头同一界面无缝切换；内置**自训练 27 类淡水鱼识别模型 fishn_640（9.2 MB）** 与 **YOLO26n 80 类通用模型（9.3 MB）**（水鸟、船只、风筝等水面目标在探鱼语境下同样计入识别与计数，视为鱼群活动信号）；识别到目标**自动告警录像**（提示音 + 录像自动存相册）；另含运动检测自动录像、水深估算、拍照/录像/连拍成片、鸿蒙式三行可折叠 HUD 状态栏（透明度可调）、滑杆与双指捏合变焦、预览四向旋转等实用功能。全部推理在设备本地完成（NCNN + OpenCV，arm64-v8a），无需联网，不依赖云端 · **首启动合规**：先弹《隐私政策》同意弹窗，同意后才申请权限、才初始化崩溃上报（Bugly），不同意则退出应用；USB 摄像头走系统 USB 授权，无需相机权限。
>
> **v1.0.3 official release**: an Android fishing app **built around USB underwater fishing cameras (UVC)** — the bundled libuvc opens UVC fish finders directly: plug-and-play after system USB authorization, automatic switching on (un)plug, phone front/rear cameras in the same UI; bundled with a **self-trained 27-class freshwater-fish model fishn_640 (9.2 MB)** and the **YOLO26n 80-class general model (9.3 MB)** (water-surface objects like birds, boats and kites also count toward detection in the fish-finding context, treated as fish-activity signals); **auto alarm recording** on detection (alert sound + video saved to the gallery); plus motion-triggered recording, water-depth estimation, photo/video/burst capture, a collapsible HarmonyOS-style three-row HUD with adjustable opacity, slider & pinch zoom and four-way preview rotation. All inference runs locally on the device (NCNN + OpenCV, arm64-v8a) — no network, no cloud · **compliant first launch**: a privacy-policy consent dialog appears before anything else — permissions and crash reporting (Bugly) start only after consent, declining exits the app; USB cameras use USB authorization and need no camera permission.

<img src="docs/icon_216.png" width="128" alt="AI探鱼 · UsbAiFindFish" />

**中文**

UsbAiFindFish（AI探鱼）是一款**以 USB 水下探鱼摄像头（UVC）为核心**的 Android 智能探鱼应用：USB 探鱼器即插即用（系统 USB 授权后自动打开画面，插入/拔出自动切换，冷启动检测到在位同样自动打开），配合自训练 **27 类淡水鱼识别模型 fishn_640** 与 **YOLO26n 80 类通用模型**（探鱼场景下水鸟、船只、风筝等水面目标同样计入识别与计数，视为鱼群活动信号），识别到目标可**自动告警录像**（提示音 + 录像存相册）。手机前后置摄像头统一接入同一界面，并提供运动检测自动录像、水深估算、拍照/录像/连拍、鸿蒙式三行可折叠 HUD 信息栏、滑杆与双指捏合变焦、预览四向旋转等实用功能。全部推理在设备本地完成，无需联网，不依赖云端。首次启动先弹《隐私政策》同意弹窗，未同意前不申请任何权限、不启动任何敏感能力。

**English**

UsbAiFindFish is an Android fishing app **built around USB underwater fishing cameras (UVC)**: plug-and-play fish finders (the feed opens right after system USB authorization, auto-switching on plug/unplug and at cold start when present), paired with a **self-trained 27-class freshwater-fish model fishn_640** and the **YOLO26n 80-class general model** (water-surface objects like birds, boats and kites also count toward detection and counting in the fish-finding context, treated as fish-activity signals), plus **auto alarm recording** on detection (alert sound + video saved to the gallery). The phone's front/rear cameras live in the same UI, alongside motion-triggered recording, water-depth estimation, photo/video/burst capture, a collapsible three-row HUD, slider & pinch zoom and four-way preview rotation. All inference runs locally on the device; no network or cloud service is required. On first launch a privacy-policy consent dialog appears before anything else; no permission and no sensitive capability starts before consent.

---

## 功能总览 / Feature Overview

| 功能 / Feature | 说明 / Description |
|---|---|
| USB 水下探鱼摄像头 / USB underwater camera | **核心功能**：内嵌 libuvc 直开 UVC 摄像头（探鱼器），系统 USB 授权后即插即用；插入/拔出自动切换画面与相机，手机前后置摄像头同一界面无缝切换 / **Core feature**: the bundled libuvc opens UVC fish-finder cameras directly; plug-and-play after system USB authorization; automatic switching on (un)plug, phone front/rear cameras switch seamlessly in the same UI |
| AI 目标检测 / AI object detection | 双模型可切换：自训练 fishn_640（27 类淡水鱼：鲫鱼、草鱼、鲢鱼、鳙鱼、青鱼、鲶鱼、黑鱼、黄颡鱼、罗非鱼、中华倒刺鲃、四川华鳊、宽鳍鱲、岩原鲤、江团、沙塘鳢、溪石斑、白甲鱼、翘嘴、马口鱼、泥鳅、白条、虾虎鱼、食蚊鱼、鳑鲏、麦穗鱼、鲤鱼、鱼）与 YOLO26n（80 类）；探鱼场景下水鸟、船只、风筝等水面目标同样计入识别与计数（鱼群活动信号）；识别框 + 计数标签 / Switchable dual models: self-trained fishn_640 (27 freshwater classes) and YOLO26n (80 classes); in the fish-finding context, water-surface objects like birds, boats and kites also count toward detection and counting (fish-activity signals); boxes + count labels |
| 自动告警录像 / Auto alarm recording | 勾选关注类别后，画面中出现该类别自动触发提示音并录像存相册；冷却时间防连续触发；录像时长可设置 / Selected categories trigger an alert sound and a gallery-saved recording automatically; a cooldown prevents bursts; recording duration is configurable |
| 识别设置 / Detection settings | 模型切换（fishn_640 / yolo26n_640）、置信度阈值（3%~95%）、类别勾选（全选/清空）、触发录像类别配置 / Model switch (fishn_640 / yolo26n_640), confidence threshold (3%–95%), category checkboxes (select-all/clear), auto-record category config |
| 运动检测 / Motion detection | 灵敏度可调；画面运动超阈值时 HUD 标红并自动录像 / Adjustable sensitivity; the HUD highlights and can auto-record when motion exceeds the threshold |
| 水深估算 / Depth estimation | 入水→触底过程估算水深（水体特征 + 浑浊度等参数） / Estimates depth during the descent (water features + turbidity parameters) |
| 拍照与录像 / Capture & recording | 拍照、录像、连拍帧序列合成 MP4；成片自动叠加时间与识别框（含距离估算）；快门音跟随系统媒体音量；最近媒体缩略图即拍即显 / Photos, videos, burst frames encoded into MP4; captures are stamped with time and detection boxes (incl. distance estimates); the shutter sound follows the system media volume; the recent-media thumbnail updates instantly |
| 相册入口 / Gallery | 点击缩略图直接查看最近拍摄成果（内置最近媒体预览） / Tap the thumbnail to review the latest captures (built-in recent-media preview) |
| 画面调节 / Picture settings | 点击 HUD「画面」胶囊打开：图像增强（关/标准）、曲面纠正（USB 广角/环视镜头畸变矫正，强度可调）、物体距离估算（识别框标注距离 cm，FOV 可调）、识别框显隐、亮度/锐度/对比度/饱和度滑条与水下推荐值一键恢复，拖动即时生效并持久化；「画面」胶囊在有增强/纠正开启时高亮并提示「画面·增强」「画面·纠正」 / Opened from the HUD Picture pill: image enhancement (off/standard), barrel-distortion correction (for wide/fisheye USB lenses, strength adjustable), object distance estimation (distance in cm on detection boxes, FOV adjustable), detection-box visibility, brightness/sharpness/contrast/saturation sliders and a one-tap underwater recommended preset; applies live and persists; the Picture pill highlights and shows 'Enhanced'/'Corrected' state when active |
| HUD 状态栏 / HUD | 鸿蒙式三行可折叠布局：首行常显「HUD ▾」折叠徽标 + 透明度滑条（小圆点 thumb）；第二行摄像头源胶囊（USB/后置/前置）整行均分；第三行 YOLO 模型 chip（名称前不带 ✓/✗ 符号）与「画面」胶囊各占半行；点徽标折叠仅留首行；展开时展示识别统计、运动/水深行与消息提示；透明度持久化 / HarmonyOS-style three-row collapsible layout: a persistent first row with the "HUD ▾" fold badge and an opacity slider; an evenly distributed camera-source pill row (USB/rear/front); a third row splitting the YOLO model chip (no ✓/✗ prefix) and the Picture pill; tapping the badge collapses to the first row; detection stats, motion/depth rows and messages show when expanded; opacity persists |
| 变焦与画面旋转 / Zoom & rotation | 滑杆变焦 + 双指捏合变焦（USB 原生中心裁剪 / 手机 Camera2 硬件裁剪）；预览四向旋转（水平/竖直/倒转/反向），旋转状态持久化，重启与重开相机自动恢复一致 / Slider and pinch zoom (native center-crop on USB, Camera2 hardware crop on phone); four-way preview rotation (landscape/portrait/inverted/reversed), persisted and restored across restarts and camera reopen |
| 折叠屏与窗口切换 / Foldable & window switching | 折叠/展开（Activity 重建）后自动恢复原相机源并重新授权连接——USB 走 USBMonitor 回放、手机摄像头恢复前后置，不重复打开相机，切回前台画面不中断 / After a fold/unfold (activity recreation) the previous camera source is restored and re-authorized automatically — USB via USBMonitor replay, phone front/rear restored — without opening the camera twice and without interrupting the feed on return |
| 隐私合规 / Privacy compliance | 首启《隐私政策》同意弹窗（不同意即退出）；同意后才申请相机/麦克风/存储权限；Bugly 崩溃上报在同意后才初始化；无账号、无追踪 / Privacy-policy consent dialog on first launch (declining exits); camera/mic/storage requested only after consent; Bugly crash reporting initialized only after consent; no account, no tracking |
| 完全离线 / Fully offline | 全部推理在设备本地完成（NCNN + OpenCV，arm64-v8a）；无需网络 / All inference is on-device (NCNN + OpenCV, arm64-v8a); no network needed |

---

## AI 能力详解 / AI Capabilities in Depth

### 内置模型 / Bundled Models

| 模型 / Model | 格式 / Format | 大小 / Size | 用途 / Purpose |
|---|---|---|---|
| fishn_640 | NCNN | 9.2 MB | 淡水鱼检测，27 类（鲫鱼、草鱼、鲢鱼、鳙鱼、青鱼、鲶鱼、黑鱼、黄颡鱼、罗非鱼、中华倒刺鲃、四川华鳊、宽鳍鱲、岩原鲤、江团、沙塘鳢、溪石斑、白甲鱼、翘嘴、马口鱼、泥鳅、白条、虾虎鱼、食蚊鱼、鳑鲏、麦穗鱼、鲤鱼、鱼）/ Freshwater-fish detection, 27 classes |
| yolo26n_640 | NCNN | 9.3 MB | 通用目标检测，80 类（人/车/动物/日用品等，COCO 类别）/ General object detection, 80 classes (people, vehicles, animals, everyday items — COCO) |

### 目标检测流水线 / Object-Detection Pipeline

**中文** 视频帧经色彩转换后进入 C++ 检测线程：letterbox 缩放到 640×640 → NCNN 前向 → NMS 去重 → 坐标逆映射回原图。识别结果以半透明彩框 + "类别 ×N" 计数标签叠加在预览上；HUD 显示实时统计。置信度阈值（3%~95%）可在"识别设置"中调节；勾选特定类别后，画面中出现该类别会自动触发录像并保存到相册。长期运行采用"永远处理最新帧"的跳帧策略，避免排队积压；识别结果变化签名去重，静止场景零额外刷新。

**English** Frames are color-converted and fed to the native detection thread: letterbox to 640×640 → NCNN forward pass → NMS → inverse mapping back to the frame. Results are drawn as translucent colored boxes with "class ×N" count labels; the HUD shows live statistics. The confidence threshold (3%–95%) is adjustable in Detection Settings; selected categories can trigger automatic recording to the gallery. An always-newest-frame skipping policy avoids backlog during long sessions, and result-change signatures dedupe refreshes so static scenes cost nothing extra.

### 性能设计 / Performance Design

**中文** 全部视觉处理在 C++ 层完成（libuvc 取流、色彩转换、NCNN 推理、OpenCV 辅助），Kotlin 层只负责 UI 与状态。检测在独立工作线程运行；预览渲染与推理节奏解耦，推理慢只影响框的刷新率，不影响画面流畅度。图像增强（去噪/锐化）采用单趟并行像素处理，多线程拷贝输出 Surface。

**English** All vision processing happens in C++ (libuvc capture, color conversion, NCNN inference, OpenCV helpers); the Kotlin layer only handles UI and state. Detection runs on a dedicated worker thread; preview rendering is decoupled from inference — slow inference only lowers the box refresh rate, never the on-screen smoothness. Image enhancement (denoise/sharpen) uses single-pass parallel pixel processing and multi-threaded output-surface copying.

---

## 运行截图与演示视频 / Screenshots & Demo Video

> 以下为 **Android 真机 + USB 水下探鱼摄像头** 实拍，已按应用市场规范裁切为 **450×800（9:16）** 并去除系统状态栏与底部导航栏；HUD 显示的当前模型为 **fishn（27 类）**。介绍视频为 **1080×1920（9:16，63 秒）**。
> Real-device captures with a USB underwater fish-finder camera, cropped to **450×800 (9:16)** with the system status bar and navigation bar removed; the HUD shows the **fishn (27 classes)** model. The intro video is **1080×1920 (9:16, 63 s)**.

| USB 探鱼主界面 / USB main screen | 画面调节 · 色彩 / Picture · color | 画面调节 · 镜头（曲面纠正）/ Picture · lens |
|---|---|---|
| ![USB main screen](docs/store/screenshots/01_main_usb_detect.jpg) | ![Picture color](docs/store/screenshots/02_picture_color.jpg) | ![Picture lens](docs/store/screenshots/03_picture_lens.jpg) |

| 识别设置（fishn_640 · 27 类）/ Detection settings | 运动检测 / Motion detection |
|---|---|
| ![Detection settings](docs/store/screenshots/04_detect_settings.jpg) | ![Motion detection](docs/store/screenshots/05_motion_detect.jpg) |

**演示视频 / Demo video**：[docs/store/video/ai_fish_finder_intro_1080x1920.mp4](docs/store/video/ai_fish_finder_intro_1080x1920.mp4) —— 1080×1920（9:16），63 秒，USB 摄像头接入 → 实时画面 → 识别设置 / 画面调节 → 运动检测与自动录像，全流程真机实录 / 1080×1920 (9:16), 63 s full on-device walkthrough: USB camera → live view → detection & picture settings → motion detection and auto recording.

---

## 安装 / Install

**中文**

1. 从 [Releases](https://github.com/AnDouDou188188/UsbAiFindFish/releases) 下载最新的 `UsbAiFindFish_v1.0.3.apk`（已签名）。
2. 将 apk 发送到手机，用系统文件管理器点击安装（需允许"安装未知来源应用"）；或连接电脑后执行：
   ```
   adb install -r UsbAiFindFish_v1.0.3.apk
   ```
3. 系统要求：Android 8.0（API 24）及以上，arm64-v8a 设备。
4. 首次使用：启动后先阅读并同意《隐私政策》→ 授予相机/麦克风权限（Android 9 及以下另需存储权限；Android 10+ 通过系统媒体库保存，无需存储权限）→ 插入 USB 摄像头，在系统对话框中允许 USB 访问。

**English**

1. Download the latest signed `UsbAiFindFish_v1.0.3.apk` from [Releases](https://github.com/AnDouDou188188/UsbAiFindFish/releases).
2. Send the apk to the phone and install it from the file manager ("install from unknown sources" must be allowed); or with a computer attached:
   ```
   adb install -r UsbAiFindFish_v1.0.3.apk
   ```
3. Requires Android 8.0 (API 24) or later, arm64-v8a devices.
4. First use: accept the privacy policy → grant camera/microphone permissions (storage permission additionally on Android 9 and below; on Android 10+ media is saved via MediaStore with no storage permission needed) → plug in the USB camera and allow USB access in the system dialog.

---

## 从源码构建 / Build from Source

**中文**

1. 安装 Android Studio（Quail 及以上）与 JDK 15（如 Amazon Corretto 15），SDK Platform 34 + NDK 27.0.12077973（compileSdk/targetSdk 34，AGP 7.4.2 / Gradle 7.5）。
2. 克隆本仓库，在 `local.properties` 中配置 `sdk.dir`/`ndk.dir`。
3. 配置签名（可选，发布用）：在根目录新建 `keystore.properties`（已 gitignore，勿提交）：
   ```
   storeFile=D:/path/to/aifish.keystore
   storePassword=******
   keyAlias=ayfai
   keyPassword=******
   ```
4. 命令行构建（Windows 需先设置 `JAVA_HOME`）：
   ```
   gradlew.bat :app:assembleRelease
   ```
   产物位于 `app/build/outputs/apk/release/`。调试包：`gradlew.bat :app:assembleDebug`。

**English**

1. Install Android Studio (Quail or newer) and JDK 15 (e.g. Amazon Corretto 15), SDK Platform 34 + NDK 27.0.12077973 (compileSdk/targetSdk 34, AGP 7.4.2 / Gradle 7.5).
2. Clone this repo and set `sdk.dir`/`ndk.dir` in `local.properties`.
3. Optional signing for release: create `keystore.properties` in the repo root (gitignored, never commit):
   ```
   storeFile=D:/path/to/aifish.keystore
   storePassword=******
   keyAlias=ayfai
   keyPassword=******
   ```
4. Build from the command line (set `JAVA_HOME` first on Windows):
   ```
   gradlew.bat :app:assembleRelease
   ```
   The artifact lands in `app/build/outputs/apk/release/`. Debug builds: `gradlew.bat :app:assembleDebug`.

---

## 发布新版本 / Release Process

**中文**

1. 升版本号：根 `build.gradle` 中 `versionCode`（+1）与 `versionNameString`（如 `1.0.1`）。
2. 构建签名包：`gradlew.bat :app:assembleRelease`。
3. 在 GitHub 创建 Release，tag 采用 `vX.Y.Z` 格式（如 `v1.0.1`，与 versionName 一致）。
4. 上传签名 apk 作为附件（如 `UsbAiFindFish_v1.0.1.apk`）。

**English**

1. Bump `versionCode` (+1) and `versionNameString` (e.g. `1.0.1`) in the root `build.gradle`.
2. Build the signed package: `gradlew.bat :app:assembleRelease`.
3. Create a GitHub Release with a `vX.Y.Z` tag (e.g. `v1.0.1`, matching the versionName).
4. Attach the signed apk (e.g. `UsbAiFindFish_v1.0.1.apk`).

---

## 项目结构 / Project Structure

```
app/src/main/
├── java/com/ayf/demo/
│   ├── SplashActivity.kt      # 启动页：首启《隐私政策》同意弹窗
│   ├── MainActivity.kt        # 宿主 Activity：进入相机功能时申请运行时权限
│   ├── DemoFragment.kt        # 主页面：预览、HUD、识别、拍照/录像、自动记录
│   ├── DemoApplication.kt     # Application：UVCCamera 资产注入、Bugly（同意后初始化）
│   └── PrivacyConsent.kt      # 隐私同意标记（SharedPreferences）
├── res/                       # 布局、字符串（隐私弹窗文案）、主题
└── AndroidManifest.xml        # 权限声明（camera/audio/storage/network/wakelock + USB host feature）
libausbc/                      # 相机框架：多路相机、GL 渲染、编码、拍照录像、HUD 组件
libuvc/src/main/
├── jni/UVCCamera/             # libuvc 引擎 + NCNN YOLO + OpenCV（C++ 视觉层）
│   ├── UVCPreview.cpp         # 预览、检测线程、绘制叠加、变焦/增强
│   ├── yolo.cpp               # NCNN 目标检测（letterbox + NMS）
│   └── Android.mk
└── assets/                    # 内置模型（fishn_640 27 类 / yolo26n_640 80 类）+ 水印字体
libnative/                     # 原生辅助库（aar）
indicatorseekbar/              # 滑杆控件
docs/                          # 隐私政策、真机截图与图标
```

---

## 权限说明 / Permissions

| 权限 / Permission | 用途 / Purpose |
|---|---|
| android.permission.CAMERA | 手机前后置摄像头预览、拍照与录像（USB 摄像头走 USB 授权，无需相机权限）/ Phone camera preview, photo & video capture (USB cameras use USB authorization — no camera permission needed) |
| android.permission.RECORD_AUDIO | 录像时同步采集环境声音 / Audio for recordings |
| android.permission.WRITE_EXTERNAL_STORAGE（仅 Android 9 及以下，maxSdkVersion=28） | 低版本保存照片/录像到相册 / Saving photos & videos to the gallery on legacy devices |
| android.permission.READ_EXTERNAL_STORAGE（maxSdkVersion=32，仅读取本应用自己生成的最近媒体） | 首页最近媒体缩略图预览 / Recent-media thumbnail preview (own files only) |
| android.permission.WAKE_LOCK | 使用过程中保持屏幕唤醒 / Keeping the screen awake during use |
| android.permission.INTERNET / ACCESS_NETWORK_STATE / ACCESS_WIFI_STATE | 仅用于腾讯 Bugly 崩溃日志上报（崩溃诊断），不做业务联网与用户追踪 / Tencent Bugly crash reporting only (diagnostics); no business networking, no user tracking |
| android.hardware.usb.host (feature) | UVC USB 摄像头接入；required=false 以便无 OTG 设备也可安装 / UVC USB cameras; required=false so devices without OTG can still install |

> **隐私合规 / Privacy compliance**：首次启动先弹《隐私政策》同意弹窗，**同意前不申请任何权限、不初始化任何敏感能力（含 Bugly 崩溃上报）**，不同意则退出应用；同意后进入相机功能时才申请相机/麦克风权限（仅 Android 9 及以下额外申请存储权限；Android 10+ 拍照录像通过 MediaStore 写入系统相册，无需任何存储权限）；USB/UVC 摄像头走系统 USB 授权，即插即用。
> / On first launch a privacy-policy consent dialog appears before anything else; **no permission is requested and no sensitive capability (including Bugly crash reporting) starts before consent**, and declining exits the app. Camera/microphone permissions are requested only when entering the camera feature after consent (storage permission additionally on Android 9 and below only; on Android 10+ photos/videos are saved to the gallery via MediaStore with no storage permission); USB/UVC cameras use system USB authorization — plug and play.

全部 AI 推理离线完成。完整隐私政策见 [docs/PRIVACY.md](docs/PRIVACY.md)。/ All AI inference is done offline. Full privacy policy: [docs/PRIVACY.md](docs/PRIVACY.md).

---

## 许可与致谢 / License & Credits

本项目仅供学习交流使用，内置模型版权归各自所有者。/ This project is for learning purposes; bundled models belong to their respective owners.

- USB 相机引擎参考 [AndroidUSBCamera (AUSBC)](https://github.com/jiangdongguo/AndroidUSBCamera)（libuvc / libausbc 模块）。
- NCNN: [Tencent/ncnn](https://github.com/Tencent/ncnn)；OpenCV: [opencv/opencv](https://github.com/opencv/opencv)。
- 鸿蒙版姊妹项目 / HarmonyOS sibling project: [HmFish](https://github.com/AnDouDou188188/HmFish)。
