# Version History / 版本记录

## 2026.12.13 version 1.0.0

**USB摄像头AI探鱼（UsbAiFindFish）首个正式版 / First public release for HUAWEI AppGallery**

1. 应用名称更新为「USB摄像头AI探鱼」，包名 `com.ayf.demo`，versionCode 1 / versionName 1.0.0。
2. **删除全部 OCR 功能**：移除 RapidOCR/ONNXRuntime 相关 C++/Kotlin/Java 代码、识别模型（.onnx）、库（libonnxruntime.so）、HUD OCR 开关与结果弹窗、识别设置中的 OCR 开关，以及遗留的 text_det.mnn 与量化脚本（已备份至本地 `_res_backup/ocr`，不再随包发布）。
3. 保留核心能力：USB UVC 探鱼摄像头即插即用、手机前后置切换、双模型（fishm_640 21 种淡水鱼 / yolo26m_640 80 类）、识别自动告警录像、运动检测自动录像、水深估算、拍照/录像/连拍、HUD 状态栏、特效与变焦。
4. 上架合规清理：移除 READ_LOGS 权限声明；新增发布签名配置（keystore.properties，gitignore）；新增华为应用市场上架手册 `docs/HUAWEI_APPGALLERY_RELEASE.md`。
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
