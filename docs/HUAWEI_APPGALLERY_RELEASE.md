# 华为应用市场发布手册 / HUAWEI AppGallery Release Guide

> 本文件用于华为应用市场（AppGallery Connect）上架操作对照。截图与商店文案由发布者另行准备。

## 一、应用基本信息（与工程配置保持一致）

| 项目 | 值 |
|---|---|
| 应用名称 | USB摄像头AI探鱼 |
| 应用包名 | com.ayf.demo |
| 版本名称 versionName | 1.0.0 |
| 版本号 versionCode | 1 |
| 支持设备 | Android 8.0（API 24）及以上 |
| CPU 架构 | arm64-v8a |
| 应用分类建议 | 工具 / 拍摄美化 / 生活 |
| GitHub 仓库 | https://github.com/AnDouDou188188/UsbAiFindFish |

> 工程内对应位置：`build.gradle`（根）`ext { versionCode / versionNameString }`；`app/build.gradle` `applicationId`；`app/src/main/res/values/strings.xml` `app_name`。

## 二、华为 OAuth 2.0 客户端凭据

在 AGC「我的项目 → 项目设置 → 常规 → 应用 → OAuth 2.0 客户端 ID」中配置：

- **Client ID**：`120265683421d16fabc31c55d651b93c45307a709fdd9fa7c3078c05c530207decd46b837`
- **Client Secret**：见本地文件 `docs/oauth_credentials.local.md`（已 gitignore，严禁提交到公开仓库）

说明：本应用的 OAuth 凭据仅用于华为账号/AGC 平台侧配置（如后续接入华为账号登录或 GameCenter/推送等开放能力），当前 1.0.0 版本代码**未集成 HMS SDK，无需在代码中引用**；凭据请妥善保管。参考实现：鸿蒙版 HmFish（D:\HmUsbFish）同样仅在 AGC 后台保存该凭据。

## 三、签名配置（上架必须使用自己的密钥签名）

1. 签名文件：`D:\aifish.keystore`（2026-12-13 新建，alias=`ayfai`，**不要提交到 GitHub**）。
   - 证书 SHA-256 指纹：`71:AC:12:34:E2:65:3D:17:08:B5:75:9F:B8:B7:43:F0:97:D5:3C:51:EB:2C:85:BD:91:99:44:79:03:AF:68:1D`
   - 证书 SHA-1 指纹：`16:26:CF:AA:BF:6B:06:50:B5:11:FD:A8:CA:3B:7A:11:85:BE:FC:94`
2. 仓库根目录 `keystore.properties`（已 gitignore，当前已配置好）：

   ```properties
   storeFile=D:/aifish.keystore
   storePassword=******（见本地文件）
   keyAlias=ayfai
   keyPassword=******（见本地文件）
   ```

3. 构建签名包：

   ```
   gradlew.bat :app:assembleRelease
   ```

   产物：`app/build/outputs/apk/release/app-release.apk`（已签名，已验证）。另存一份便于上传的副本：`app/release/UsbAiFindFish_v1.0.0.apk`。

4. AGC 上传时如提示"签名不一致"，需确保后续升级版本使用同一 keystore；首次上传后可在 AGC「证书指纹」中核对 SHA-256（与上方一致）。
   ⚠️ **务必备份 `D:\aifish.keystore` 与 `keystore.properties`**：丢失后无法对已上架应用发布升级版本。

## 四、AGC 上架操作清单

1. 注册华为开发者账号并完成实名认证。
2. AGC 创建应用：应用名称「USB摄像头AI探鱼」，包名 `com.ayf.demo`，选择"Android"平台。
3. 填写应用信息：
   - 应用介绍/一句话简介/分类/标签；
   - 隐私政策 URL（必须可公网访问，内容需覆盖：相机、麦克风、存储权限用途，Bugly 崩溃日志收集说明，无生物识别信息）。**完整隐私政策文件已备好：`docs/PRIVACY.md`（中英双语）**，可托管到 GitHub Pages 或使用仓库文件链接；
   - 应用内已实现合规弹窗：首启先弹《隐私政策与权限说明》（不同意则退出，同意后才申请权限/才初始化 Bugly，“查看隐私政策”按钮打开 `strings.xml` 中 `privacy_policy_url` 指向的链接）；
   - 应用内包含的权限逐项说明（见下）。
4. 上传 APK（`app-release.apk`），等待系统检测版本号/包名/签名。
5. 上传素材（以 AGC 页面实时要求为准）：
   - 应用图标 216×216 PNG；
   - 手机截图 3–8 张（建议竖版 1080×1920 及以上）；
   - 可选宣传视频/特性图。
6. 提交审核。审核常见关注点：
   - 权限描述与实际用途一致（见下）；
   - 隐私政策首屏可及；
   - USB 摄像头类应用需在描述中说明"需外接 UVC OTG 摄像头，手机摄像头可正常使用"。

## 五、权限与隐私说明（可直接用于 AGC 权限描述）

| 权限 | 用途描述 |
|---|---|
| CAMERA | 使用手机前后摄像头预览、拍照与录像 |
| RECORD_AUDIO | 录像时同时采集环境声音 |
| READ/WRITE_EXTERNAL_STORAGE（仅 Android 9 及以下，maxSdkVersion 限制） | 低版本将拍摄的照片与录像保存到相册；Android 10+ 通过 MediaStore 写入系统相册，无需存储权限；读取最近一张媒体缩略图仅限本应用自己生成的文件 |
| WAKE_LOCK | 录像过程中保持屏幕常亮 |
| INTERNET / ACCESS_NETWORK_STATE / ACCESS_WIFI_STATE | 仅用于腾讯 Bugly 崩溃日志上报（崩溃诊断），不做业务联网与用户追踪 |
| USB Host（feature，非权限） | 通过系统 USB 授权访问外接 UVC 探鱼摄像头 |

隐私要点：应用不含 OCR、人脸识别、语音识别等能力；不收集生物识别信息；全部 AI 推理在设备本地完成，不上传拍摄内容。**首次启动先弹《隐私政策》同意弹窗，同意前不申请任何权限、不初始化任何敏感能力（Bugly 崩溃上报仅在同意后初始化），不同意则退出应用**；USB/UVC 摄像头走系统 USB 授权，无需相机权限。

## 六、上架前待办（发布者自查）

- [x] 填写 `keystore.properties` 并成功产出**已签名** release apk（aifish.keystore / ayfai，已验证签名）
- [x] 首启《隐私政策》同意弹窗已实现（同意前不申请权限、不初始化 Bugly；不同意退出；含“查看隐私政策”入口）
- [x] 准备隐私政策文件 `docs/PRIVACY.md`（中英双语，发布到 GitHub 后链接可用）
- [ ] 将隐私政策托管到公网（GitHub Pages 等）并在 AGC 填写 URL
- [ ] 补充商店截图（用户自备）并放入 `docs/screenshots/`（README 预览用）
- [x] 评估 targetSdkVersion：已从 27 升级至 **34**（compileSdk 34 / AGP 7.4.2 / Gradle 7.5），存储链路已适配分区存储（应用私有目录 + MediaStore 导出），消除 Android 14+/16 的"专为旧版 Android 打造"警告
- [x] 确认 Bugly 隐私合规（已改为首启隐私弹窗同意后才初始化崩溃上报）
