# Version History / 版本记录

## 2026.12.23 version 1.0.3

1. 版本号升级：versionCode 4 / versionName 1.0.3。
2. **鱼种模型升级为 fishn_640（27 类）**：替换原 fishm_640（21 类），新增四川华鳊、宽鳍鱲、岩原鲤、沙塘鳢、白甲鱼与通用类目「鱼」；类别顺序与鸿蒙版完全一致（assets/fishn_640.txt），识别弹窗类别勾选、HUD 统计随之更新；
3. **通用模型升级为 yolo26n_640（n 版）**：替换原 yolo26m_640，80 类不变，模型体积由 78 MB 降到 9.3 MB，低端机首帧加载更快、内存占用更低；鱼种模型体积由 36 MB 降到 9.2 MB；
4. **多条鱼同类多标签抑制**：不同类别仅在几乎同框（IoU > 0.75）时互相抑制，同类仍按 IoU + IoM 包含关系去重，避免一条鱼同时出现多个鱼种名；
5. **距离估算适配 27 类**：目标距离表补齐新增鱼种常见体长（含「鱼」通用类按 25 cm 估算），识别框「类别 置信度 距离cm」标注更贴合实际；
6. **实时性对齐鸿蒙版**：每个 anchor 只取 top-1 类别分（无多帧投票、无鱼类后处理），单帧直出，画面框刷新更快；
7. **修复默认模型失效导致识别不工作**：启动/开相机时校验保存的模型是否真实存在于 assets，旧版本残留的 fishm_640 / yolo26m_640 等已删除模型名会自动回落到可用模型并纠正设置；模型加载失败时再自动换另一个内置模型重试，成功后持久化（界面不再显示 yolom 一类无效模型名）；
8. **识别类名默认改为不勾选**：类别勾选只读取该模型的保存值，从未保存过或保存值失效时默认一个都不选，不再自动全选；assets 类别读取失败（仅 4 个兜底 COCO 类）时不回写设置，避免覆盖用户已保存的选择；
9. **输入尺寸（320 / 640）保留但修正语义**：只切换推理输入分辨率并重新加载当前模型，不再拼出 fishn_320 / yolo26n_320 这类不存在的模型名（原来切 320 必然失败）；选择结果持久化，640 为默认；
10. **兼容「摄像头经 USB 网卡/扩展坞接入」**：参考鸿蒙 UsbDeviceScanner 的设备判定，USB 层统一排除 ASIX（0x0B95）与 CDC（class=2 / class=10）网卡类设备——USBMonitor 设备列表、attach/connect 广播、libausbc 回调与摄像头枚举全部过滤；同时修正 USBMonitor 过滤器「只比对 subclass」的万能匹配缺陷（改为 class 也必须一致），并优先选择设备类本身为 VIDEO 的摄像头，避免同一扩展坞上的网卡抢占授权/打开流程导致摄像头打不开画面；应用清单的 device-filter 同步移除 CDC class=2 条目，不再被系统当作网卡默认应用拉起；
11. 应用名统一为「AI探鱼」，README 模型表 / 目录说明同步更新；
12. 其余功能与隐私合规策略不变。

---

## 2026.12.16 version 1.0.2

1. 版本号升级：versionCode 3 / versionName 1.0.2。
2. **曲面纠正（广角/环视镜头畸变矫正）**：画面调节弹窗新增「曲面纠正」开关与矫正强度滑条（0~100%），实时矫正 USB 广角/探鱼镜头的桶形畸变，仅对 USB 摄像头生效；设置持久化并在重开相机后恢复；
3. **物体距离估算**：按目标像素尺寸与镜头视场角 FOV（60°~170° 可调）估算目标距离，识别框直接标注「类别 置信度 距离cm」；拍照与录像成片同步叠加时间 + 识别框（含距离），与预览画面保持一致；可在画面调节弹窗中开关，默认开启；
4. **HUD「画面」胶囊状态提示**：画面增强 / 曲面纠正开启时胶囊高亮并显示「画面·增强」「画面·纠正」，直观查看当前画质状态；
5. **USB 摄像头接入提速**：
   - 插入 OTG 后监听系统 USB Host 接入信号，早于摄像头完整枚举立即显示「[1/4] 正在连接 USB 摄像头…」，10 秒内未发现摄像头自动回落「未连接」；
   - 热插拔轮询间隔缩短至 150ms 且立即首检，USB 接入广播即时触发检测；已授权设备跳过多余的授权提示阶段；
   - 拔出时立即推黑清残帧并显示「未连接」，不再残留最后一帧画面；
   - USB 打开/关闭串行化并支持最多 3 次自动重试，提升热插拔与切换稳定性；
6. **OTG 扩展坞/USB 网卡忽略**：全链路忽略 AX88179A 等 USB 网卡等非摄像头设备（USB 广播、USBMonitor 与相机回调统一过滤，界面不出现网卡提示词），不干扰探鱼摄像头连接流程，非摄像头接入时仍即时检测摄像头；
7. **USB 插入唤起优化**：插入摄像头由主界面（singleTask）直接接收并复用现有界面，不再经过启动页闪屏；冷启动且隐私政策未同意时仍先走合规同意弹窗；启动页跳转等待由 800ms 缩短为 300ms；
8. **USB 首次打开画面比例修复**：修复首次打开 USB 画面被裁切放大的问题（画面比例同步时机修正，等比适配屏幕）；
9. 其余功能与隐私合规策略不变。

---

## 2026.12.15 version 1.0.1

1. 版本号升级：versionCode 2 / versionName 1.0.1。
2. **USB 摄像头拔插稳定性增强**：USBMonitor/CameraFragment 去重、移除 CDC class=2 宽泛设备匹配、重编 native 库（UVCCamera/UVCPreview）；插入 USB 摄像头时若界面存活直接复用不重复闪屏，Activity 重建不再叠加双 Fragment；
3. **变焦信息行**：变焦滑条下方常驻显示当前倍率、摄像头名称与支持最大分辨率；
4. 加载过渡占位保留原 `loading.gif` 动图（不替换为正式图标）；
5. 其余功能不变。

---

## 2026.12.14 参数实时保存与界面恢复（对齐鸿蒙）/ Real-time settings persistence (HarmonyOS parity)

1. **识别设置实时保存**：置信度滑条拖动即时下发并生效、松手立即落盘；类别勾选/全选/清空即时持久化——关闭弹窗不再丢失（原实现仅点“确定”时保存）；
2. **拍摄模式持久化**：截图/录像模式切换即时写入设置（`capture_mode`），启动时回填中央按钮与底部 tab，重启保持上次模式（水平/水深/录音为瞬态入口，不覆盖用户偏好）；
3. **界面恢复统一入口**：initData 恢复全部设置（开关/模型/置信度/类别/运动灵敏度/自动记录时长/水深参数/变焦/透明度/旋转角度）并回填 UI 与 native，与鸿蒙 SettingsStore“启动加载 → 全量回填 → 同步 native”一致；
4. 其余功能不变。

---

## 2026.12.14 旋转状态持久化与特效清理 / Rotation persistence & effects cleanup

1. **水平按钮角度修正**：旋转索引改为“当前已应用的角度”（原实现先应用后自增，导致按钮文字与画面方向恒差 90°）；点击循环切换 水平(0°) → 竖直(90°) → 倒转(180°) → 反向(270°)；
2. **旋转状态持久化**：当前角度写入设置数据（`route_angle_index`，脏数据自动归一化）；USB 相机每次打开会被渲染管线重置为默认方向，打开后按保存值自动重新应用；手机源重开预览同样按保存值恢复；拍照/录像合成同步使用该角度，画面与按钮文字始终一致；
3. **移除画面特效模块**：删除黑白滤镜、放大动画、颤抖特效的应用层代码（特效选择弹窗与特效恢复逻辑）、libausbc 特效类与 GL 放大调试通道，以及对应弹窗布局与封面图资源；README 功能描述同步更新；
4. 其余功能不变。

---

## 2026.12.14 变焦全面对齐鸿蒙 / Full zoom parity with HarmonyOS

1. **双指捏合变焦**：预览区支持双指捏合缩放（起点倍率 × 手势比例），与底部变焦滑条双向联动，手势结束自动保存；
2. **变焦路由对齐鸿蒙**：USB 源走原生管线中心裁剪（预览/拍照/录像/识别全部生效，录像帧编码前应用变焦，成片与预览一致）；手机源改用 Camera2 `SCALER_CROP_REGION` 硬件裁剪变焦（取代原 TextureView 视觉缩放，照片/录像/识别帧全部真正变焦）；
3. **变焦上限自适应**：USB 源默认 4x（对齐鸿蒙）；手机源按设备能力（`SCALER_AVAILABLE_MAX_DIGITAL_ZOOM`）动态设定滑条上限，切换摄像头/重开自动恢复上次倍率；
4. **录像中停止确认**：手动/自动录像进行中点击中央按钮停止录像（USB 走 `captureVideoStop`，手机走连拍停止）；
5. 变焦滑条开启平滑模式（支持 0.1 级微调），移除无意义的刻度文字；
6. **手动录像不限时**：手机源手动开始的录像只由用户再点中央按钮停止（原会套用“自动记录时长”上限，默认 10 秒即自动截断）；运动/识别触发的自动录像仍按设置时长自动结束。

---

## 2026.12.14 水深模型与交互更新 / Depth model & interaction update

1. **水深探测移植鸿蒙积分模型**：原生层重写为「入水确认 → 下沉积分 → 触底判定」状态机（参考鸿蒙版 yuv_pipeline.cpp）：下沉速度随摄像头重量与水的浑浊度变化，并随深度持续减速，触底后锁定显示、离水自动复位，读数明显更稳定；
2. **水深参数设置**：长按底部「水深」按钮弹出参数窗，可设水的浑浊度（清澈/微浑/浑浊）与摄像头重量（5~200 g），设置持久化并即时下发原生层；
3. **HUD 显示当前识别模型**：状态栏 YOLO 标签直接显示当前模型名（如 fishm、yolo26m，去掉 _640 后缀），长按该标签快速打开识别设置，与鸿蒙版行为一致；
4. **截图按钮循环切换**：底部「截图」标签单击在 截图 ↔ 录像 模式间循环，中央按钮文字随模式联动显示「截图」或「录像」；
5. **拍照快门音效**：拍照时播放系统相机咔嚓音效（USB 摄像头与手机源均生效）；
6. **自动录像触发更及时**：运动/识别触发自动录像的冷却时间由 15 秒缩短为 5 秒，触发间隔不再过长（录像进行中仍不会重复触发）。

---

## 2026.12.14 录像与相册预览修复 / Recording & gallery fixes

1. **手机源录像时长修复**：`ImageSequenceToMp4Encoder` 的 PTS 改用真实经过时间，成片时长与实际录制一致（原实现按“帧序号 ÷ 固定 10fps”推算，合成丢帧时视频被严重压缩，如设置 10 秒实际只存 2~3 秒）；
2. **连拍帧调度优化**：改为“上一帧合成/编码完成才拍下一帧”，消除 burst 线程任务堆积（原每 100ms 无条件入队，慢机上成片丢帧且停止后迟迟不落盘）；
3. **手机源自动录像遵循设置时长**：运动/识别触发的自动录像原固定 3 秒，现统一按用户设置的“自动记录时长”（默认 10 秒）；
4. **录制中点击中央按钮改为停止录像**：自动触发的录像进行中，中央按钮仍处于拍照态，原会边录像边拍照产生多余照片；
5. **相册缩略图查询适配分区存储**：改为 MediaStore.Files 按 DATE_ADDED 倒序返回对应媒体集合的 content Uri（原 DATA 文件路径列在 Android 10+ 不可靠）；
6. **点相册缩略图直达系统相册**：照片直接打开；视频/失败时直接拉起系统相册 App 主界面（三星 Android 16 实测对视频 content Uri 会弹“打开方式”选择框甚至无相册入口）；
7. 录像成功提示改为“视频已保存（约 N 秒）”，与成片时长一致。

---

## 2026.12.13 version 1.0.0

**AI探鱼（UsbAiFindFish）首个正式版 / First public release**

1. 应用名称更新为「AI探鱼」，包名 `com.ayf.demo`，versionCode 1 / versionName 1.0.0。
2. **精简功能范围**：聚焦探鱼核心场景，移除与核心功能无关的文本识别模块及其原生依赖（已备份至本地，不再随包发布）。
3. 保留核心能力：USB UVC 探鱼摄像头即插即用、手机前后置切换、双模型（fishm_640 21 种淡水鱼 / yolo26m_640 80 类）、识别自动告警录像、运动检测自动录像、水深估算、拍照/录像/连拍、HUD 状态栏、特效与变焦。
4. 合规清理：移除 READ_LOGS 权限声明；新增发布签名配置（keystore.properties，gitignore）。
5. APK 仅打包 arm64-v8a 原生库，去除与引擎不一致的旧 armeabi-v7a 预编译产物。
6. README 重写为 UsbAiFindFish 项目说明（中英双语），工程初始化 Git 仓库并配置远端 UsbAiFindFish。
7. **隐私合规（参考鸿蒙版 v3.0.1）**：新增首启《隐私政策》同意弹窗（不同意则退出，同意后才申请权限）；Bugly 崩溃上报改为同意后才初始化；新增中英双语隐私政策 `docs/PRIVACY.md`；README 补充完整权限说明与隐私合规章节；发布签名改用 `D:\aifish.keystore`（alias=ayfai）。

---

## 历史记录（AUSBC 引擎，已归档）/ Legacy AUSBC engine changelog

#### 2020.01.15 version 2.3.2

1. Support adding time overlay(attention: overlay only support armeabi-v7a & arm64-v8a);
2. Support recording device mic;
3. Update to androidx and update commonLibVersion from 2.14.2 to 4.1.1;
4. Fix saving files failed.

#### 2020.04.14 version 2.3.4

1. Fix pull version 2.3.2 failed.
2. Fix android 9.0 sometimes can not preview.
3. Fix pull out crash 1.
4. Update to all so files to new.

#### 2021.03.16 version 2.3.5

1. Fix stop preview crash.
2. Open UVCCamera NDK Library project [UVCCameraLib](https://github.com/jiangdongguo/UVCCameraLib)

#### 2021.04.08 version 2.3.6

1. Fix pull out crash 2.

#### 2021.11.17 version 2.3.7

1. Fix download common library failed, and use aar instead.

#### 2022.01.28 version 2.3.8

1. Detect multiple cameras.

#### 2022.07.01 version 3.0

1. Refactor the project with kotlin;
2. Support effects with OpenGL ES 2.0;
3. Support capture photo、viedo and audio;
4. Support rotate camera view;
5. Support show camera offscreen;
6. Support versionTarget>=29;
7. Fix call StopPreview() crash (may have others, please tell me);
8. Fix open some device failed, resolution or not uvc device as usual；
9. Fix acquire  common library failed, see `libuvc/libusbcommon_v4.1.1.aar`;
10. Merge NDK project into main project, see `libuvc` module.

#### 2022.07.12 version 3.1.2

1. Import usb common library instead of aar;
2. Fix “pthread_mutex_lock called on a destroyed mutex” when call stop preview
3. Fix jitpack.io build error;

#### 2022.07.13 version 3.1.7

1. Cancel supporting x86 & x86_64, If you need it, please downloading the project and build it;
2. Release version 3.1.7 and support depend on it directly;

#### 2022.07.15 version 3.1.8

1. fix a native memory leak when repeat open close camera;

#### 2022.07.25 version 3.2.0

1. fix part equipment recording image flower;
2. Support opening multi-road camera;

#### 2022.08.25 version 3.2.7

1. fix some device open failed or anr when close-open camera or hot plug;
2. fix multi-road camera update resolution failed;
3. support camera configures, like zoom/sharpness etc.
4. fix Android S+ crash;
