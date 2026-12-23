# 隐私政策 / Privacy Policy

**应用名称 / App**: AI探鱼（UsbAiFindFish）
**应用包名 / Package**: com.ayf.demo
**生效日期 / Effective Date**: 2026-12-23
**开发者 / Developer**: AnDouDou188188
**联系方式 / Contact**: 18881810008
**在线版网页 / Web version**: https://andoudou188188.github.io/UsbAiFindFish/privacy.html

---

## 中文版

### 一、总则

本应用是一款以 USB 水下探鱼摄像头（UVC）为核心的智能探鱼工具：接入 USB 探鱼器或手机摄像头取景，使用设备本地的 AI 模型识别鱼类与水面目标，并支持拍照、录像、运动检测、水深估算等功能。

我们深知个人信息对您的重要性，本应用遵循「最小必要」原则处理信息：**不注册账号、不收集身份信息、不追踪用户、全部 AI 推理在设备本地完成，拍摄内容不会上传或分享给任何第三方。**

首次启动时，应用会先弹出《隐私政策与权限说明》弹窗；**在您点击「同意并继续」之前，应用不会申请任何系统权限，也不会初始化崩溃日志上报等任何联网能力**。如您不同意，应用将直接退出。

### 二、我们申请的系统权限及用途

| 权限 | 用途 | 申请时机 |
|---|---|---|
| 相机（CAMERA） | 手机前后置摄像头实时预览、拍照与录像 | 同意隐私政策后、进入相机功能时 |
| 麦克风（RECORD_AUDIO） | 录像时同步录制环境声音 | 同意隐私政策后、进入相机功能时 |
| 存储（读/写外部存储，仅 Android 9 及以下） | 将拍摄的照片与录像保存到系统相册、读取最近媒体缩略图（Android 10 及以上通过系统媒体库保存，无需此权限） | 同意隐私政策后、进入相机功能时（仅低版本） |
| 网络（INTERNET / 网络状态） | 仅用于崩溃日志上报（问题诊断），无业务联网、无广告、无用户追踪 | 同意隐私政策后 |
| 保持唤醒（WAKE_LOCK） | 使用过程中保持屏幕常亮 | 使用时 |

说明：USB 探鱼摄像头通过系统 USB 授权访问（插入设备时由系统弹出授权对话框），**不需要相机权限**。

### 三、我们如何处理信息

1. **相机画面与音频**：仅在您的设备本地内存中用于实时预览、AI 识别与编码，不会上传服务器，也不会被开发者获取。
2. **照片与录像**：仅在您主动拍照/录像（或开启自动录像功能）时生成，并保存到您设备的系统相册，由您自行管理与删除。
3. **AI 识别结果**：类别、数量、置信度等仅为实时显示，必要时随文件写入本地，不上传。
4. **崩溃日志（Bugly SDK）**：为定位闪退问题，应用在您同意隐私政策后初始化腾讯 Bugly 崩溃上报 SDK。该 SDK 可能收集：设备型号、操作系统版本、应用版本、崩溃堆栈与发生时间等诊断信息，**不包含您的拍摄画面、录音或文件内容**。详见[腾讯 Bugly SDK 隐私政策](https://privacy.qq.com/document/preview/fc748b3d96224fdb825ea79e132c1a56)。
5. **应用内设置**：识别设置、录像设置、HUD 透明度等偏好仅保存在设备本地。

### 四、信息的存储、共享与披露

- 本应用不设服务器，不收集、不存储您的个人信息至开发者可访问的任何位置。
- 我们不会向任何第三方出售、出租或共享您的个人信息；法律法规另有规定的除外。

### 五、您的权利

- 您可随时在系统设置中撤回相机、麦克风、存储等权限，撤回后对应功能将不可用。
- 您可随时删除系统相册中的照片与录像。
- 卸载应用即可清除应用产生的全部本地数据（设置、同意记录等）。

### 六、未成年人保护

本应用不面向未成年人单独提供服务，也不收集任何年龄或身份信息。如监护人发现未成年人未经同意使用本应用，请通过下方联系方式与我们联系。

### 七、本政策的更新

如本政策发生重大变更，我们将在应用更新说明与本页面中同步告知。若您继续使用本应用，即视为您接受更新后的政策。

### 八、联系我们

如对本隐私政策有任何疑问、意见或建议，请通过以下方式联系开发者：

- 电话：18881810008
- GitHub Issues: https://github.com/AnDouDou188188/UsbAiFindFish/issues

---

## English Version

### 1. Overview

UsbAiFindFish is an Android fishing tool built around USB underwater fishing cameras (UVC): it renders the USB fish-finder feed or the phone cameras, runs on-device AI models to detect fish and water-surface objects, and supports photo capture, video recording, motion detection and water-depth estimation.

We follow a data-minimization principle: **no account, no identity collection, no user tracking; all AI inference runs locally on your device, and your captures are never uploaded or shared with any third party.**

On first launch a "Privacy Policy & Permissions" dialog is shown before anything else. **Until you tap "Agree and continue", the app requests no system permissions and starts no network capability (including crash reporting).** If you decline, the app exits immediately.

### 2. Permissions We Request

| Permission | Purpose | When |
|---|---|---|
| Camera (CAMERA) | Real-time preview, photo and video capture with the phone front/rear cameras | After consent, when entering the camera feature |
| Microphone (RECORD_AUDIO) | Recording ambient audio with videos | After consent, when entering the camera feature |
| Storage (read/write, Android 9 and below only) | Saving photos/videos to the system gallery and reading the recent-media thumbnail (on Android 10+ media is saved via MediaStore and no storage permission is needed) | After consent, when entering the camera feature (legacy devices only) |
| Network (INTERNET / network state) | Crash report upload only (diagnostics); no business networking, no ads, no tracking | After consent |
| Wake lock (WAKE_LOCK) | Keeping the screen on during use | While in use |

Note: USB fishing cameras are accessed through the system USB authorization dialog when plugged in — **no camera permission is needed for them**.

### 3. How Information Is Processed

1. **Camera frames & audio** are used in local memory only for preview, AI detection and encoding; they are never uploaded or accessible to the developer.
2. **Photos & videos** are created only when you capture (or when auto-recording triggers) and are saved to your device gallery, managed and deleted by you.
3. **Detection results** (class, count, confidence) are displayed in real time and, when necessary, written into local files; they are never uploaded.
4. **Crash logs (Bugly SDK)** — after you consent, the app initializes Tencent Bugly crash reporting so crashes can be diagnosed. It may collect device model, OS version, app version, crash stack traces and timestamps — **never your camera frames, audio or file contents**. See the [Bugly privacy policy](https://privacy.qq.com/document/preview/fc748b3d96224fdb825ea79e132c1a56).
5. **Preferences** (detection/recording settings, HUD opacity, etc.) are stored locally on the device only.

### 4. Storage, Sharing & Disclosure

The app has no backend server and does not collect or store your personal information anywhere the developer can access. We never sell, rent or share your personal information with third parties, except as required by law.

### 5. Your Rights

- Revoke camera/microphone/storage permissions at any time in system settings; the related features will become unavailable.
- Delete captured photos and videos in the system gallery at any time.
- Uninstalling the app clears all local app data (settings, consent record, etc.).

### 6. Minors

The app does not target minors specifically and collects no age or identity information. Guardians may contact us using the details below.

### 7. Policy Updates

Material changes will be announced in the app release notes and on this page. Continued use of the app constitutes acceptance of the updated policy.

### 8. Contact

- Phone: 18881810008
- GitHub Issues: https://github.com/AnDouDou188188/UsbAiFindFish/issues
