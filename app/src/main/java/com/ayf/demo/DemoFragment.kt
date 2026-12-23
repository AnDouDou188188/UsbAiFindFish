package com.ayf.demo

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.children
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.list.listItemsSingleChoice
import com.ayf.ausbc.MultiCameraClient
import com.ayf.ausbc.base.CameraFragment
import com.ayf.ausbc.callback.ICameraStateCallBack
import com.ayf.ausbc.callback.ICaptureCallBack
import com.ayf.ausbc.camera.CameraUVC
import com.ayf.ausbc.camera.ImageSequenceToMp4Encoder
import com.ayf.ausbc.camera.PhoneCameraController
import com.ayf.ausbc.render.env.RotateType
import com.ayf.ausbc.utils.CameraUtils
import com.ayf.ausbc.utils.Logger
import com.ayf.ausbc.utils.MediaUtils
import com.ayf.ausbc.utils.Utils
import com.ayf.ausbc.utils.bus.BusKey
import com.ayf.ausbc.utils.bus.EventBus
import com.ayf.ausbc.widget.AspectRatioTextureView
import com.ayf.ausbc.widget.CaptureMediaView
import com.ayf.ausbc.widget.DetectionOverlayView
import com.ayf.ausbc.widget.IAspectRatio
import com.ayf.ausbc.widget.PreviewImageView
import com.ayf.ausbc.widget.TipView
import com.ayf.demo.databinding.FragmentDemoBinding
import com.ayf.uvc.UVCCamera
import com.ayf.utils.imageloader.ILoader
import com.ayf.utils.imageloader.ImageLoaders
import com.warkiz.widget.IndicatorSeekBar
import com.warkiz.widget.OnSeekChangeListener
import com.warkiz.widget.SeekParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Timer
import java.util.TimerTask

class DemoFragment : CameraFragment(), View.OnClickListener, CaptureMediaView.OnViewClickListener {

    enum class CameraSource(val label: String) {
        USB("USB"),
        PHONE_BACK("后置"),
        PHONE_FRONT("前置")
    }

    private var mSource = CameraSource.USB
    private var mPhoneCamera: PhoneCameraController? = null
    private var mPhonePreviewTv: TextureView? = null
    private var mPhoneOverlay: DetectionOverlayView? = null
    private val mPhoneRefreshHandler = Handler(Looper.getMainLooper())
    private var mPhoneRefreshRunnable: Runnable? = null

    private var mPhoneCapture: PhoneCameraCaptureHelper? = null

    // ★ 对齐鸿蒙变焦：双指捏合手势（起点倍率 × 手势比例）+ 共享的缩放手势识别器
    private var mPinchStartZoom = 1.0f
    // ★ 当前实际生效的变焦倍率（捏合/滑条统一入口写入，手势结束据此持久化）
    private var mCurrentZoom = 1.0f
    // ★ 变焦日志节流：记录上次已打印的倍率（避免拖滑条时刷屏）
    private var mLastLoggedZoom = 1.0f
    private var mScaleDetector: android.view.ScaleGestureDetector? = null

    private var mPhoneBurstRunning = false
    private var mPhoneBurstCount = 0
    private var mPhoneBurstRunnable: Runnable? = null
    private var mPhoneBurstMaxMs = 10_000L
    // ★ 帧忙标志：上一帧尚未完成合成/编码时跳过本拍（@Volatile 跨 burst 线程可见），
    //   避免任务在 burst 线程无限堆积——堆积会导致成片丢帧、停止后迟迟不落盘
    @Volatile private var mPhoneBurstBusy = false
    // ★ 本次连拍录像的起点（毫秒），停止时用于计算真实录制秒数
    private var mPhoneBurstStartMs = 0L
    private var mPhoneEncoder: ImageSequenceToMp4Encoder? = null
    private var mPhoneMp4TmpPath: String? = null
    private var mPhoneEncW = 0
    private var mPhoneEncH = 0
    // ★ 连拍采集/编码专用后台线程（避免主线程做全分辨率截图 + 叠加 + NV12 转换）
    private var mPhoneBurstThread: HandlerThread? = null
    private var mPhoneBurstHandler: Handler? = null

    private var mSavedUsbDevice: UsbDevice? = null

    /**
     * ★ USB 摄像头插入广播监听器（与 USBMonitor 解耦的独立监听）。
     *
     * 为什么需要：切到手机相机源时，closeUsbCamera() → unRegisterMultiCamera() 会
     * 注销 USBMonitor（含它的 BroadcastReceiver）。此后插入摄像头，App 收不到任何
     * 系统通知 —— 不弹授权、不提示、不切源，用户感知为「插上没反应」。
     * 日志里 23:48:25.329 unRegister → 23:48:27.942 设备接入正是这个组合。
     *
     * 职责边界：本监听只做「发现设备」——当前已在 USB 源就交给 USBMonitor 走完整
     * 授权/打开流程，否则提示并自动切到 USB 源。真正的打开仍由 USBMonitor 驱动。
     */
    private var mUsbAttachReceiver: BroadcastReceiver? = null

    // ★ USB 打开流程进行中标志（防重入）：折叠屏折叠/展开切换会重建 Activity，
    //   mSavedUsbDevice 不持久化（重建后为 null）；用本标志区分"正在打开"与"确实没连"，
    //   onResume 恢复逻辑据此避免打断注册回放/授权弹窗流程（防止重复开相机导致连接错乱/黑屏）
    private var mUsbOpening = false

    // ★ USB 接入进度阶段（onUsbProgress 回调写入，用于展示 [1/4]..[4/4] 进度并防止陈旧定时器覆盖文案）
    private var mUsbStage = USB_STAGE_IDLE

    // ★ USB 热插拔即时轮询（150ms，仅 USB 源前台运行）：
    //   不依赖系统广播/USBMonitor 的 2s 轮询，做到「一插入立即提示、一拔出立即全黑」
    private var mUsbPollLastNode: String? = null
    private var mUsbPollFoundAt = 0L
    private var mUsbPollOpenTriedAt = 0L

    // ★ USB 打开失败后的有限次自动退避重试（避免一次接口占用/打开失败就永久停在“打开失败”）
    private var mUsbAutoRetryCount = 0
    private var mLastCameraErrorAt = 0L
    private val mUsbAutoRetryRunnable = Runnable { performUsbAutoRetry() }

    // ★ 由 USB 摄像头插入唤起（系统 USB_DEVICE_ATTACHED / MainActivity.onNewIntent）时置位：
    //   页面恢复/渲染就绪后主动切到 USB 源并打开画面
    private var mPendingUsbWake = false
    // ★ 唤醒请求因 USBMonitor 刚注册（等待回放 attach）被暂缓时的重试任务
    private val mUsbWakeRetryRunnable = Runnable {
        if (isAdded && !isDetached && mIsResumed && mPendingUsbWake) {
            processUsbWakeRequest()
        }
    }
    private val mUsbPollRunnable = object : Runnable {
        override fun run() {
            try { pollUsbHotPlug() } catch (t: Throwable) { Logger.w(TAG, "pollUsbHotPlug failed", t) }
            mMainHandler.postDelayed(this, USB_POLL_INTERVAL_MS)
        }
    }

    // ★ OTG Host 接入早期提示的超时回落：仅插入非摄像头 OTG 设备时避免常驻「正在连接…」
    private val mUsbEarlyHintTimeout = Runnable {
        if (!isAdded || isDetached) return@Runnable
        if (mSource != CameraSource.USB) return@Runnable
        if (mUsbStage == USB_STAGE_FOUND && findLiveUvcDevice() == null) {
            Logger.i(TAG, "usb early hint timeout, no camera enumerated, restore disconnected")
            mUsbStage = USB_STAGE_IDLE
            showLoading("未连接\n请插入 USB 摄像头")
        }
    }

    // ★ 最近一条媒体（照片/视频）的 content Uri：点相册缩略图时直达系统图库对应条目
    @Volatile private var mLastMediaUri: Uri? = null

    private var isCapturingVideoOrAudio: Boolean = false
    private var mRecTimer: Timer? = null
    private var mRecSeconds = 0
    private var mRecMinute = 0
    private var mRecHours = 0
    // ★ 水平旋转状态：当前已应用的角度索引（0=0°,1=90°,2=180°,3=270°），持久化在设置数据中
    private var mRateCnt = 0

    private val mDetectHandler = Handler(Looper.getMainLooper())
    private var mDetectRunnable: Runnable? = null

    // ★ 改为手动管理：避免 stopDetectionLoop/onDestroyView 被 lazy 被动触发启动新线程后又立即弃用
    private var mDetectWorkerThread: HandlerThread? = null
    private var mDetectWorkerHandler: Handler? = null

    /**
     * 获取（必要时创建）检测工作线程的 Handler。
     * 识别/帧处理等耗时任务都投递到该线程，避免阻塞主线程造成预览卡顿。
     */
    private fun ensureDetectWorker(): Handler {
        mDetectWorkerHandler?.let { return it }
        val thread = HandlerThread("DetectWorker").apply { start() }
        mDetectWorkerThread = thread
        return Handler(thread.looper).also { mDetectWorkerHandler = it }
    }

    private var mAutoRecordEnabled = false
    private var mRecognizeEnabled = false
    private var mMotionEnabled = false
    private var mDepthEnabled = false

    @Volatile private var mLoadedModelName: String = ""
    @Volatile private var mInputSize: Int = 640

    private var mMediaContentObserver: ContentObserver? = null
    private val mRefreshRecentMediaRunnable = Runnable {
        if (!isAdded || isDetached) return@Runnable
        showRecentMedia()
    }

    /**
     * 当前模型的全部识别类别。
     * ★ 旧实现只读 native getClassNames()：进程刚启动/相机未打开时 native 还没加载模型，
     *   g_class_names 为空 → 回退 FALLBACK_CLASSES（飞盘/风筝/雨伞/鸟 4 个 COCO 类），
     *   与当前模型（fishn_640 27 类 / yolo26n_640 80 类）完全不符，弹窗里也看不到真正的类名。
     *   现在与本地设置的当前模型同源：native 已加载同名模型时用 native 列表（与识别输出
     *   label 严格对齐），否则直接读 assets/{model}.txt（与 native initYolo 的类别来源相同）。
     */
    private val ALL_RECOGNIZE_CLASSES: List<String>
        get() = currentModelClasses()

    /** assets/{model}.txt 类别列表缓存（避免每次打开弹窗重复读 assets） */
    private val mClassListCache = mutableMapOf<String, List<String>>()

    /** 当前类别列表是否只是 FALLBACK_CLASSES 兜底（此时不允许回写用户勾选，避免覆盖已保存选择） */
    private var mClassListIsFallback = false

    private val mSelectedClasses = mutableSetOf<String>()

    private var mMotionThreshold = 0.35f
    private var mRecognizeConfidence = 0.05f
    private var mAutoRecordDurationMs = 10_000L

    // ★ 自动记录触发冷却：从 15s 缩短为 5s——录像过程中本身不会再触发，
    //   原 15s 与录像时长叠加后两次触发间隔过长（用户反馈）
    private val AUTO_RECORD_COOLDOWN_MS = 5_000L
    private var mLastAutoRecordTime = 0L

    private var mDepthMaxCm = 500f
    // ★ 水深模型参数（对齐鸿蒙 SetDepthParams）：摄像头重量(g)/浑浊度(0清澈 1微浑 2浑浊)
    private var mDepthWeightG = 30f
    private var mDepthTurbidity = 1

    // ★ 画面调节参数（对齐鸿蒙 PictureSheet 默认值）：
    //   增强模式 0关/1标准；亮度/对比度/饱和度 -50~50；锐度 0~100；识别框默认显示
    private var mPicEnhanceMode = 0
    private var mPicBrightness = 0
    private var mPicContrast = 0
    private var mPicSaturation = 0
    private var mPicSharpness = 0
    private var mDrawBoxesEnabled = true

    // ★ 曲面纠正（USB 广角/环视镜头桶形畸变矫正）：默认关闭，强度 0..1
    private var mFisheyeEnabled = false
    private var mFisheyeStrength = 0.35f
    // ★ 物体距离估算：默认开启；镜头视场角 FOV（度）
    private var mDistanceEnabled = true
    private var mDistFovDeg = 120f
    // ★ 去水增强（水下自适应）：默认开启，自动检测水域并去除蓝绿偏色/浑浊雾化
    private var mWaterRemoveEnabled = true
    // ★ 去水强度档位：0=柔和 1=标准 2=强 3=极致
    private var mWaterRemoveLevel = 1

    // ★ 拍照快门“咔嚓”音效（MediaPlayer 播放系统 camera_click，USAGE_MEDIA → 跟随系统媒体音量）
    private var mShutterPlayer: MediaPlayer? = null
    // ★ 系统音效文件缺失时的兜底（ToneGenerator 走 STREAM_MUSIC，同样跟随媒体音量）
    private var mShutterTone: ToneGenerator? = null
    // ★ 快门音初始化已尝试且失败（避免每次拍照重复探测系统文件）
    private var mShutterPlayerFailed = false

    private var mAutoRecordTimer: Timer? = null
    private var mAlarmPlayer: MediaPlayer? = null

    private var mRenderHandled = false
    private var mTipUntil = 0L
    private var mIsResumed = false

    private val settingsPrefs by lazy {
        val ctx = context?.applicationContext
            ?: activity?.applicationContext
            ?: requireContext().applicationContext
        ctx.getSharedPreferences("demo_settings", Context.MODE_PRIVATE)
    }

    private val mCameraModeTabMap = mapOf(
        CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO to R.id.recordVideoModeTv,
        CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC to R.id.takePictureModeTv,
        CaptureMediaView.CaptureMode.MODE_CAPTURE_AUDIO to R.id.recordAudioModeTv,
        CaptureMediaView.CaptureMode.MODE_MUTIL_CAMERA to R.id.mutilBtn,
        CaptureMediaView.CaptureMode.MODE_ROUTE_CAMERA to R.id.routeCameraBtn
    )

    private val mTakePictureTipView: TipView by lazy {
        mViewBinding.takePictureTipViewStub.inflate() as TipView
    }

    private val mMainHandler: Handler by lazy {
        Handler(Looper.getMainLooper()) {
            when (it.what) {
                WHAT_START_TIMER -> {
                    if (!isViewAlive()) return@Handler true
                    mViewBinding.recStateIv.visibility =
                        if (mRecSeconds % 2 != 0) View.VISIBLE else View.INVISIBLE
                    mViewBinding.recTimeTv.text = calculateTime(mRecSeconds, mRecMinute)
                }
                WHAT_STOP_TIMER -> {
                    if (!isViewAlive()) return@Handler true
                    mViewBinding.modeSwitchLayout.visibility = View.VISIBLE
                    mViewBinding.albumPreviewIv.visibility = View.VISIBLE
                    mViewBinding.lensFacingBtn1.visibility = View.VISIBLE
                    mViewBinding.recTimerLayout.visibility = View.GONE
                    mViewBinding.recTimeTv.text = calculateTime(0, 0)
                }
            }
            true
        }
    }

    private var mCameraMode = CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC
    private lateinit var mViewBinding: FragmentDemoBinding

    private data class DetectionSnapshot(
        val motionLevel: Float,
        val depthCm: Float,
        val isWater: Boolean,
        val waterConf: Float,
        val waterTurb: Float,
        val rawDetections: String
    )

    /**
     * 判断视图是否仍可安全访问（已附着且未销毁、ViewBinding 已初始化）。
     * 异步回调（拍照/录像/网络/线程）操作 UI 前必须先调用本方法。
     */
    private fun isViewAlive(): Boolean {
        return isAdded && !isDetached && ::mViewBinding.isInitialized
    }

    /**
     * 安全获取字符串资源：Fragment 未附着时返回兜底文案，避免抛异常崩溃。
     *
     * @param resId 字符串资源 ID
     * @param fallback 取不到资源时的兜底文本
     */
    private fun safeString(resId: Int, fallback: String = ""): String {
        return try {
            if (isAdded && !isDetached) getString(resId) else fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    /** 当前摄像头源标签（用于 HUD 提示前缀，如“[USB]”） */
    private fun camTag(): String = "[${mSource.label}]"

    /**
     * 根据模型文件名推断 YOLO 输入尺寸（模型名以 _320/_640 结尾）。
     * 输入尺寸需与模型训练尺寸一致，否则精度会明显下降。
     */
    private fun inferInputSize(modelName: String): Int = when {
        modelName.endsWith("_640") -> 640
        modelName.endsWith("_320") -> 320
        else -> 640
    }

    /**
     * 读取当前应使用的推理输入尺寸：
     *   优先用用户保存的尺寸（识别设置里选的 320/640），无保存值或非法值时才按模型名推断。
     *   内置模型均为 640 训练，320 只是降分辨率提速档，不改变模型文件。
     */
    private fun resolveInputSize(modelName: String): Int {
        val saved = settingsPrefs.getInt(KEY_INPUT_SIZE, 0)
        return if (saved == 320 || saved == 640) saved else inferInputSize(modelName)
    }

    /**
     * 在顶部 HUD 上显示一条短提示（带摄像头源前缀，2.5 秒后自动消失）。
     *
     * @param msg 提示内容
     * @param isError true=红色错误提示，false=绿色成功提示
     * @param durationMs 显示时长（毫秒）
     */
    private fun showTip(msg: String, isError: Boolean = false, durationMs: Long = 2500L) {
        if (!isViewAlive()) return
        mTipUntil = System.currentTimeMillis() + durationMs
        val hud = mViewBinding.statusHudView
        hud.messageColor = if (isError) COLOR_ERROR else COLOR_OK
        hud.message = "${camTag()} $msg"
    }

    /**
     * 显示全屏加载态（GIF 壳 + HUD 提示），用于相机打开/模型切换等耗时流程。
     *
     * @param tip 加载文案，空串时使用默认“加载中…”
     */
    private fun showLoading(tip: String = "") {
        if (!isViewAlive()) return
        mViewBinding.uvcLogoIv.visibility = View.VISIBLE
        mTipUntil = Long.MAX_VALUE
        val hud = mViewBinding.statusHudView
        hud.messageColor = COLOR_NEUTRAL
        hud.message = "${camTag()} ${tip.ifEmpty { "加载中…" }}"
    }

    /** 隐藏加载态（与 [showLoading] 配对调用） */
    private fun hideLoading() {
        if (!isViewAlive()) return
        mViewBinding.uvcLogoIv.visibility = View.GONE
        mTipUntil = 0L
    }
    /**
     * 初始化视图：绑定点击事件、注册媒体库监听、初始化 HUD/按钮状态。
     * 由 CameraFragment 生命周期回调，仅执行一次。
     */
    override fun initView() {
        super.initView()
        mViewBinding.lensFacingBtn1.setOnClickListener(this)
        mViewBinding.albumPreviewIv.setOnClickListener(this)
        mViewBinding.captureBtn.setOnViewClickListener(this)
        mViewBinding.albumPreviewIv.setTheme(PreviewImageView.Theme.DARK)


        switchLayoutClick()

        mViewBinding.captureBtn.setCaptureMode(mCameraMode)
        updateAllButtonUI()
        updateSourceButtonUI()
        // ★ HUD「画面」胶囊状态初值（增强 / 曲面纠正开关）
        updatePictureChipStatus()
        // ★ 变焦信息行初值（对齐鸿蒙：未打开前先显示上次保存的变焦倍率）
        updateZoomValue(settingsPrefs.getFloat(KEY_ZOOM_SCALE, 1.0f))

        registerMediaObserver()
        // ★ USB 插入感知：与 USBMonitor 解耦，保证任何源下插摄像头都有响应（见字段注释）
        registerUsbAttachWatcher()

        // ============================================================
        // ★ 新增：HUD 摄像头胶囊点击回调（切换摄像头源）
        //   StatusHudView.onTouchEvent 里会判断点击位置：
        //     - 在摄像头胶囊上   → 触发 onSourceSelected（不触发 onClickListener）
        //     - 在 HUD 其它区域 → 走 super.onTouchEvent → 触发 onClickListener
        // ============================================================
        mViewBinding.statusHudView.onSourceSelected = { index ->
            val src = CameraSource.values().getOrNull(index)
            if (src != null && src != mSource) {
                applySource(src, force = false)
            }
        }

        // ★ HUD YOLO toggle → 联动"识别"按钮（同一个开关）
        mViewBinding.statusHudView.onYoloToggle = {
            if (isViewAlive()) {
                toggleRecognize()
            }
        }
        // ★ HUD YOLO chip 长按 → 识别设置弹窗（对齐鸿蒙 TopHudView 长按交互）
        mViewBinding.statusHudView.onYoloLongPress = {
            showRecognizeSettingsDialog()
        }
        // ★ HUD"画面"胶囊 → 画面调节弹窗（对齐鸿蒙 TopHudView 画面徽标）
        mViewBinding.statusHudView.onShowPictureSettings = {
            showPictureSettingsDialog()
        }

        // ★ HUD 透明度持久化：先绑回调（用户拖动时立即保存），后读上次设置
        // ★ HUD 透明度持久化：先绑回调（拖动时立即保存），再恢复上次设置
        mViewBinding.statusHudView.onCardAlphaChanged = { alpha ->
            settingsPrefs.edit().putFloat(KEY_HUD_ALPHA, alpha).apply()
        }
        mViewBinding.statusHudView.cardAlpha = settingsPrefs.getFloat(
            KEY_HUD_ALPHA,
            com.ayf.ausbc.widget.StatusHudView.DEFAULT_CARD_ALPHA
        )


        // ★ 对齐鸿蒙：预览区双指捏合变焦（USB=native 管线中心裁剪，手机=Camera2 硬件裁剪）
        //   ScaleGestureDetector 需挂在预览容器上；单指事件不消费，不影响其他交互
        val scaleDetector = android.view.ScaleGestureDetector(
            requireContext(),
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: android.view.ScaleGestureDetector): Boolean {
                    // 手势起点记录当前生效倍率（与滑条/上次会话一致）
                    mPinchStartZoom = mCurrentZoom.coerceIn(1.0f, currentZoomMax())
                    return true
                }
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val target = mPinchStartZoom * detector.scaleFactor
                    applyZoom(target, persist = false)
                    return true
                }
                override fun onScaleEnd(detector: android.view.ScaleGestureDetector) {
                    // 手势结束持久化最终倍率（对齐鸿蒙：捏合结束保存设置）
                    applyZoom(mCurrentZoom, persist = true)
                }
            })
        mScaleDetector = scaleDetector
        mViewBinding.cameraViewContainer.setOnTouchListener { _, event ->
            // 全部事件交给手势识别器（单指无副作用），返回 false 保持事件继续下发，
            // 确保双指松开时 onScaleEnd 能正常收尾
            scaleDetector.onTouchEvent(event)
            false
        }

        showLoading("")
    }
    /**
     * 初始化数据：读取本地设置、恢复上次摄像头源/模型/开关状态，
     * 并按需自动打开对应摄像头。
     */
    override fun initData() {
        try { UVCCamera.setAssetManager(requireContext().assets) } catch (_: Throwable) {}

        loadAllSettings()

        val srcOrd = settingsPrefs.getInt(KEY_CAMERA_SOURCE, CameraSource.USB.ordinal)
        mSource = CameraSource.values().getOrElse(srcOrd) { CameraSource.USB }
        // ★ 由 USB 摄像头插入唤起（冷启动/后台被系统拉起）：无论上次停留哪个源，都强制切回 USB
        val fromUsbAttach = arguments?.getBoolean(MainActivity.EXTRA_FROM_USB_ATTACH, false) == true
        if (fromUsbAttach) {
            if (mSource != CameraSource.USB) {
                mSource = CameraSource.USB
                settingsPrefs.edit().putInt(KEY_CAMERA_SOURCE, CameraSource.USB.ordinal).apply()
            }
            mPendingUsbWake = true
            resetUsbRetryState()
        }
        updateSourceButtonUI()
        updateStatusHud()

        if (mSource == CameraSource.USB) {
            // ★ 立即显示「正在连接 USB 摄像头…」：旧实现要等 findLiveUvcDevice() 非空才展示，
            //   而冷启动瞬间系统设备枚举可能尚未完成（实测启动后近 300ms 才可见），
            //   HUD 会停在泛化的「加载中…」上，用户感觉连接提示出现很慢。
            //   现在无条件先进 [1/4] 阶段，无设备时由超时/就绪回调修正为「未连接」。
            if (!isCameraOpened() && !isCameraOpening()) {
                mUsbStage = USB_STAGE_FOUND
                showLoading(usbStageText(USB_STAGE_FOUND))
            }
            // ★ 标记 USB 打开流程进行中：USBMonitor.register 会对已插设备回放 attach 事件
            //   （折叠屏 Activity 重建后的自动恢复通道），回放完成前 onResume 不再重复触发
            mUsbOpening = true
            try { registerMultiCamera() } catch (e: Throwable) {
                mUsbOpening = false
                Logger.e(TAG, "registerMultiCamera failed", e)
            }
            // ★ 兜底复位：监听器已在册时 registerMultiCamera 会直接返回，USBMonitor 也就
            //   不会再回放 attach（它只对新设备回放），mUsbOpening 会永远停在 true，
            //   导致 onResume 的恢复分支永远跳过。这里在超时后强制复位，由 onResume 接手。
            // ★ 3000→1500：冷启动立即回放 attach 后仍无进展时更快主动接管
            mMainHandler.postDelayed({
                if (mUsbOpening && !isCameraOpened() && !isCameraOpening()) {
                    Logger.i(TAG, "usbOpening flag timeout, reset to allow resume recovery")
                    mUsbOpening = false
                    // ★ 未被 USBMonitor 回放接管的 USB 唤醒请求：复位后立即主动打开
                    if (mPendingUsbWake && mRenderHandled && mIsResumed) {
                        processUsbWakeRequest()
                    } else if (mSource == CameraSource.USB && mIsResumed) {
                        if (findLiveUvcDevice() != null) {
                            // ★ 设备在线但回放/广播均未推进打开：复位后立即主动补走打开流程
                            tryAutoOpenUsb()
                        } else if (mUsbStage <= USB_STAGE_FOUND) {
                            // ★ 无设备：把 initData 立即展示的 [1/4] 占位修正为未连接
                            mUsbStage = USB_STAGE_IDLE
                            showLoading("未连接\n请插入 USB 摄像头")
                        }
                    }
                }
            }, 1500L)
        }

        super.initData()
        // ★ 界面恢复（对齐鸿蒙）：把已持久化的拍摄模式回填到中央按钮与底部 tab
        updateCameraModeSwitchUI()
        updateAllButtonUI()
        mRenderHandled = false

        EventBus.with<Boolean>(BusKey.KEY_RENDER_READY).observe(this, { ready ->
            if (!ready) return@observe
            if (mRenderHandled) return@observe
            if (!isViewAlive()) return@observe
            mRenderHandled = true
            onRenderReady()
        })

        mMainHandler.postDelayed({
            if (!mRenderHandled && isAdded && !isDetached) {
                mRenderHandled = true
                onRenderReady()
            }
        }, 2000L)
    }

    /**
     * 页面恢复：置前台标记并刷新 HUD。
     *
     * ★ USB 源不在 resume 时重开相机（重要）：旧实现只要「未打开且无进行中流程」就
     *   applySource(mSource, force = true) —— 而 force 会先 closeUsbCamera()（内部
     *   unRegisterMultiCamera 注销监听）再 openUsbCamera()（重新 registerMultiCamera），
     *   等于每一次 resume 都把整个 USB 会话重建一遍。而 USB 授权弹窗、系统对话框、
     *   切后台回来都会触发 resume，于是形成：
     *     resume → 建 USBMonitor → 申请权限弹窗 → Activity pause/resume → 再建……
     *   日志里反复出现的 USBMonitor:Constructor + unRegister + destroy 就是这个循环，
     *   用户感知为「界面重复进入、图标无法识别」。
     *   现在：USB 的恢复完全交给 attach 广播驱动（onAttachDev → requestPermission →
     *   onConnectDev → openCamera）；这里只幂等地确保监听在册（已注册则直接返回）。
     */
    override fun onResume() {
        super.onResume()
        mIsResumed = true
        // ★ USB 源启动热插拔即时轮询（前台运行）
        if (mSource == CameraSource.USB) startUsbHotPlugPoll()
        if (!mRenderHandled || !isAdded || isDetached) return
        mMainHandler.postDelayed({
            if (!isAdded || isDetached || !mIsResumed) return@postDelayed
            // ★ 被 USB 插入唤起（冷启动/后台 onNewIntent）：优先处理，切到 USB 源并打开画面
            if (mPendingUsbWake) {
                processUsbWakeRequest()
                return@postDelayed
            }
            when (mSource) {
                CameraSource.USB -> {
                    if (isCameraOpened() || isCameraOpening() || mUsbOpening) return@postDelayed
                    // 幂等：已注册时 registerMultiCamera 内部会直接返回，不会新建监听器
                    try {
                        registerMultiCamera()
                    } catch (_: Throwable) {
                    }
                    if (pickLiveUsbCamera() == null) {
                        // 真的没设备：只提示，不主动重开
                        showLoading("未连接\n请插入 USB 摄像头")
                    } else {
                        // 设备在线却没画面（监听已注册不会回放 attach）：主动走一次打开流程。
                        // doOpenUsbManual 内部有 isCameraOpened/isCameraOpening 双重保护，
                        // 不会拆掉正在建立的会话。
                        doOpenUsbManual(0)
                    }
                }
                else -> {
                    if (mPhoneCamera == null || !(mPhoneCamera?.isPreviewing ?: false)) {
                        applySource(mSource, force = true)
                    }
                }
            }
            // ★ 500→100：渲染就绪后尽快恢复打开流程/未连接提示，减少启动等待
        }, 100L)
    }

    /**
     * 页面暂停：清除前台标记，避免后台继续刷新 HUD/检测 UI。
     */
    override fun onPause() {
        super.onPause()
        mIsResumed = false
        stopUsbHotPlugPoll()
    }

    /**
     * 注册媒体库内容观察者：拍照/录像落库后自动刷新左下角最近媒体缩略图。
     */
    private fun registerMediaObserver() {
        if (mMediaContentObserver != null) return

        mMediaContentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                mMainHandler.removeCallbacks(mRefreshRecentMediaRunnable)
                mMainHandler.postDelayed(mRefreshRecentMediaRunnable, REFRESH_DEBOUNCE_MS)
            }
        }

        try {
            val resolver = context?.contentResolver ?: return
            val observer = mMediaContentObserver ?: return
            resolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer
            )
            resolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer
            )
            resolver.registerContentObserver(
                MediaStore.Files.getContentUri("external"), true, observer
            )
        } catch (_: Throwable) {}
    }

    /** 注销媒体库监听，避免泄漏（与 [registerMediaObserver] 配对） */
    private fun unregisterMediaObserver() {
        try {
            mMediaContentObserver?.let {
                context?.contentResolver?.unregisterContentObserver(it)
            }
        } catch (_: Throwable) {
        } finally {
            mMediaContentObserver = null
        }
        try { mMainHandler.removeCallbacks(mRefreshRecentMediaRunnable) } catch (_: Throwable) {}
    }

    /**
     * 注册 USB 摄像头插入广播（幂等，已注册则跳过）。
     *
     * 与 USBMonitor 内部的 BroadcastReceiver 互不影响：本监听不关心授权和设备节点，
     * 只解决「监听器被注销后插设备完全无感知」这个缺口。
     *
     * ★ Android 14（targetSdk 34）要求动态注册时显式声明导出性：
     *   系统广播不受 RECEIVER_NOT_EXPORTED 影响，仍能正常接收。
     */
    private fun registerUsbAttachWatcher() {
        if (mUsbAttachReceiver != null) return
        val ctx = context ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val data = intent ?: return
                val action = data.action ?: return
                // ★ OTG 接入早期提示：系统枚举扩展坞/转接器上的摄像头可能滞后数秒
                //   （实测带 AX88179A 网卡的 OTG 扩展坞从插入到 UVC 设备上报约 4.7s），
                //   收到 Host 接入信号就立刻显示「正在连接 USB 摄像头…」，不让用户干等
                if (action == ACTION_USB_STATE) {
                    if (data.getBooleanExtra(EXTRA_USB_HOST_CONNECTED, false)) {
                        onUsbHostConnectedEarly()
                    }
                    return
                }
                if (action == ACTION_SAMSUNG_OTG_CABLE) {
                    if ("On".equals(data.getStringExtra(EXTRA_SAMSUNG_OTG_CONNECT), ignoreCase = true)) {
                        onUsbHostConnectedEarly()
                    }
                    return
                }
                // ★ 同时监听拔出广播：收到即同步推全黑（见 handleUsbDetachBroadcast）
                if (action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                    handleUsbDetachBroadcast(usbDeviceFrom(data))
                    return
                }
                if (action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
                if (!isAdded || isDetached) return
                val device = usbDeviceFrom(data)
                // ★ OTG 转接/扩展坞等非摄像头设备（典型：AX88179A USB 网卡 003/003）：
                //   必须在任何摄像头流程前尽早忽略，避免日志误导与无谓处理；
                //   同时立即触发一次热插拔轮询，确保与网卡先后枚举的 USB 摄像头被马上识别
                if (device == null || !CameraUtils.isUsbCamera(device)) {
                    if (device != null) handleNonCameraUsbAttach(device)
                    mMainHandler.post {
                        if (isAdded && !isDetached && mSource == CameraSource.USB) pollUsbHotPlug()
                    }
                    return
                }
                Logger.i(TAG, "usb attach broadcast: ${device.deviceName} (${device.vendorId}/${device.productId}) source=$mSource")
                // ★ 已确认是 UVC 摄像头（非摄像头已在上面尽早分流）：
                //   扩展牵里的 ASIX 网卡（0x0B95:0x1790）等非视频设备不得再触发「检测到 USB 摄像头」
                //   或自动切源，否则在手机源下会反复跳源/闪烁。
                // ★ 已在 USB 源：立即提示「检测到 USB 摄像头」并延时推进打开（与热插拔轮询共用入口），
                //   不再依赖 USBMonitor 2 秒轮询，解决「重新插入要等很久才显示 USB 连接提示」
                if (mSource == CameraSource.USB) {
                    // ★ 广播 onReceive 已在主线程，直接执行（旧实现再 post 一次多排一轮消息队列）
                    // ★ 不要求前台（mIsResumed）：插入瞬间界面可能正处于 SplashActivity/
                    //   权限弹窗的切换过渡，丢弃会把「正在连接 USB 摄像头…」提示吞掉；
                    //   onUsbPluggedIn 只更新提示与时间戳，不触发打开动作，后台执行无副作用
                    val live = findLiveUvcDevice() ?: device
                    mUsbPollLastNode = live.deviceName
                    resetUsbRetryState()
                    onUsbPluggedIn(live)
                    return
                }
                mMainHandler.post {
                    if (!isAdded || isDetached || !mIsResumed) return@post
                    if (isCapturingVideoOrAudio) {
                        showTip("检测到 USB 摄像头，结束录像后可切换", isError = true, durationMs = 3500L)
                        return@post
                    }
                    showTip("检测到 USB 摄像头，正在切换")
                    applySource(CameraSource.USB, force = false)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            // ★ 仅用于 OTG 接入早期提示（摄像头枚举完成前的过渡信号）
            addAction(ACTION_USB_STATE)
            addAction(ACTION_SAMSUNG_OTG_CABLE)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
            mUsbAttachReceiver = receiver
        } catch (t: Throwable) {
            Logger.w(TAG, "register usb attach watcher failed", t)
        }
    }

    /**
     * ★ 处理非摄像头 USB 设备接入（典型：OTG 扩展坞/转接器上的 USB 网卡，如 AX88179A）：
     *   只记录明确的忽略日志，绝不进入授权/打开/连接进度流程；
     *   HUD 不做任何提示，避免干扰真正的 USB 摄像头连接过程。
     */
    private fun handleNonCameraUsbAttach(device: UsbDevice) {
        if (CameraUtils.isUsbNetworkDevice(device)) {
            val label = CameraUtils.usbDeviceDisplayName(device)
            Logger.i(TAG, "usb attach ignored (usb network device): ${device.deviceName} (${device.vendorId}/${device.productId}) label=$label source=$mSource")
        } else {
            Logger.i(TAG, "usb attach ignored (non-camera): ${device.deviceName} (${device.vendorId}/${device.productId}) source=$mSource")
        }
    }

    /**
     * ★ OTG Host 接入早期提示（紧接物理插入，早于摄像头枚举）：
     *   Android 枚举 OTG 扩展坞上的下级设备存在数秒滞后，若等 ACTION_USB_DEVICE_ATTACHED
     *   到达才刷 HUD，用户会觉得「插了半天才显示正在连接」。这里在 Host 接入信号到达时
     *   立刻展示「[1/4] 正在连接 USB 摄像头…」，摄像头真正接入后由正常流程无缝接管。
     */
    private fun onUsbHostConnectedEarly() {
        if (!isAdded || isDetached) return
        if (mSource != CameraSource.USB) return
        // 已有摄像头在线 / 已在请求授权或打开流程：交给正常流程推进，不重复刷提示
        if (findLiveUvcDevice() != null) return
        if (mUsbStage == USB_STAGE_REQUEST || mUsbStage == USB_STAGE_CONNECT ||
            mUsbStage == USB_STAGE_OPENING) return
        Logger.i(TAG, "usb host connected (early hint): show connecting prompt before camera enumeration")
        mUsbStage = USB_STAGE_FOUND
        showLoading(usbStageText(USB_STAGE_FOUND))
        // ★ 超时回落：仅插了非摄像头 OTG 设备（充电线/键鼠等）时避免一直停在「正在连接…」
        mMainHandler.removeCallbacks(mUsbEarlyHintTimeout)
        mMainHandler.postDelayed(mUsbEarlyHintTimeout, USB_EARLY_HINT_TIMEOUT_MS)
    }

    /**
     * ★ 处理系统 USB 拔出广播（ACTION_USB_DEVICE_DETACHED，主线程同步执行）：
     *   旧实现只监听插入广播，拔出只能等 USBMonitor 回调链（UsbControlBlock.close →
     *   onDisconnect → 主线程 post → DemoFragment 再 post）或 350ms 轮询兜底，画面消失慢半拍。
     *   现在在收到广播的第一时间直接推全黑并更新提示。
     */
    private fun handleUsbDetachBroadcast(device: UsbDevice?) {
        if (!isAdded || isDetached) return
        // ★ 非摄像头设备（如 OTG 网卡）拔出：仅记录忽略日志，
        //   绝不触碰摄像头轮询状态/画面/HUD，避免干扰摄像头识别或预览
        if (device != null && !CameraUtils.isUsbCamera(device)) {
            if (CameraUtils.isUsbNetworkDevice(device)) {
                val label = CameraUtils.usbDeviceDisplayName(device)
                Logger.i(TAG, "usb detach ignored (usb network device): ${device.deviceName} (${device.vendorId}/${device.productId}) label=$label source=$mSource")
            } else {
                Logger.i(TAG, "usb detach ignored (non-camera): ${device.deviceName} (${device.vendorId}/${device.productId}) source=$mSource")
            }
            return
        }
        Logger.i(TAG, "usb detach broadcast: ${device?.deviceName} (${device?.vendorId}/${device?.productId}) source=$mSource")
        if (mSource != CameraSource.USB) return
        // ★ 多 UVC 摄像头保护：拔出的不是当前正在预览的设备且仍有在线设备时不打断当前画面
        val curNode = mSavedUsbDevice?.deviceName
        if (device != null && curNode != null && device.deviceName != curNode &&
            findLiveUvcDevice() != null) return
        clearUsbWakePending()
        resetUsbRetryState()
        mUsbPollLastNode = null
        mUsbPollFoundAt = 0L
        mUsbOpening = false
        mUsbStage = USB_STAGE_IDLE
        // ★ 先同步推全黑 + 未连接文案（不调用 isCameraOpened()/getCurrentCamera()，
        //   避免 future.get 阻塞主线程），关闭残留会话放到下一轮消息执行
        blackoutPreview()
        showLoading("未连接\n请插入 USB 摄像头")
        mMainHandler.post {
            if (!isAdded || isDetached || mSource != CameraSource.USB) return@post
            try { closeCamera() } catch (_: Throwable) {}
        }
    }

    /** 注销 USB 插入广播（与 [registerUsbAttachWatcher] 配对） */
    private fun unregisterUsbAttachWatcher() {
        val receiver = mUsbAttachReceiver ?: return
        mUsbAttachReceiver = null
        try {
            context?.unregisterReceiver(receiver)
        } catch (_: Throwable) {
        }
    }

    /** 兼容 API 33 前后两种 getParcelableExtra 签名 */
    private fun usbDeviceFrom(intent: Intent): UsbDevice? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * GL 渲染环境就绪回调：非 USB 源延迟重开相机，并恢复 HUD 就绪提示。
     * 注意：必须在 EGL 初始化成功后才能操作 RenderManager。
     */
    private fun onRenderReady() {
        if (!isViewAlive()) return

        if (mPendingUsbWake) {
            processUsbWakeRequest()
            return
        }
        if (mSource != CameraSource.USB) {
            mMainHandler.postDelayed({
                if (isAdded && !isDetached) applySource(mSource, force = true)
            }, 600L)
        } else {
            val hud = mViewBinding.statusHudView
            val liveDev = findLiveUvcDevice() ?: pickLiveUsbCamera()
            if ((mUsbStage == USB_STAGE_IDLE || mUsbStage == USB_STAGE_FOUND) && liveDev == null) {
                // ★ 无设备（含 initData 先展示的 [1/4] 占位）：明确提示未连接
                mUsbStage = USB_STAGE_IDLE
                showLoading("未连接\n请插入 USB 摄像头")
            } else if (hud.message.isNullOrEmpty() || hud.message?.contains("加载中") == true) {
                hud.messageColor = COLOR_NEUTRAL
                hud.message = "${camTag()} 就绪"
            }
        }
    }

    /**
     * 相机状态回调（打开/关闭/错误等）：分发到对应的 UI 处理函数。
     * 来自 SDK 内部线程，所有 UI 操作需保证在主线程。
     */
    override fun onCameraState(
        self: MultiCameraClient.ICamera,
        code: ICameraStateCallBack.State,
        msg: String?
    ) {
        when (code) {
            ICameraStateCallBack.State.OPENED -> handleCameraOpened()
            ICameraStateCallBack.State.CLOSED -> handleCameraClosed()
            ICameraStateCallBack.State.ERROR -> handleCameraError(msg)
        }
    }

    /** 清空相机状态缓存（关闭相机时调用，避免 HUD 残留旧状态） */
    private fun clearAllCameraState() {
        stopDetectionLoop()
        stopPhoneRefreshLoop()
        // ★ 相机已关闭/出错：清空变焦信息行的摄像头名称与分辨率，避免残留上一台设备信息
        clearCameraInfo()
        try { UVCCamera.clearDetections() } catch (_: Throwable) {}
        mPhoneOverlay?.apply {
            recognizeEnabled = false
            depthEnabled = false
            refresh()
        }
        if (::mViewBinding.isInitialized) {
            mViewBinding.statusHudView.apply {
                motionEnabled = false
                depthEnabled = false
                // ★ 保留 YOLO 的真实开关（反映用户偏好），只清"数据"不碰"开关"
                yoloData = ""
                message = null
            }
        }
    }

    /** 清除相机预览容器内的所有 View（切换摄像头源前调用） */
    private fun clearAllCameraViews() {
        if (!::mViewBinding.isInitialized) return
        val container = mViewBinding.cameraViewContainer
        val toRemove = arrayListOf<View>()
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v is TextureView || v is DetectionOverlayView
                || v is SurfaceView || v is IAspectRatio) {
                toRemove.add(v)
            }
        }
        toRemove.forEach { container.removeView(it) }
    }

    /**
     * USB 接入进度回调（来自 USBMonitor/CameraFragment，可能在工作线程）：
     * 转为主线程展示明显的分阶段进度提示 [1/4]..[4/4]，失败阶段（断开/拒绝）给出红色提示。
     *
     * @param stage USB_STAGE_* 阶段常量
     * @param msg 阶段/失败说明
     */
    override fun onUsbProgress(stage: Int, msg: String) {
        Logger.i(TAG, "onUsbProgress: stage=$stage msg=$msg")
        // ★ 拔出/失败在主线程同步刷新画面：旧实现无条件再 post 一次到主线程，
        //   回调本身已在主线程时仍多排一轮消息队列，黑屏延迟一帧以上
        if (stage == USB_STAGE_FAILED && Looper.myLooper() == Looper.getMainLooper()) {
            handleUsbProgressOnMain(stage, msg)
            return
        }
        mMainHandler.post { handleUsbProgressOnMain(stage, msg) }
    }

    /** USB 接入进度主线程处理体（见 [onUsbProgress]） */
    private fun handleUsbProgressOnMain(stage: Int, msg: String) {
        if (!isAdded || isDetached) return
        if (mSource != CameraSource.USB) return
        // ★ 已出画面时只拦截中途阶段的文案覆盖；FOUND（新设备接入）与 FAILED（拔出/拒绝）必须放行，
        //   否则拔插后旧会话残留 isCameraOpened=true 会把新设备的「检测到 USB 摄像头」提示吞掉
        if (stage != USB_STAGE_FAILED && stage != USB_STAGE_FOUND && isCameraOpened()) return
        if (stage == USB_STAGE_FOUND) {
            // ★ 收到 FOUND 说明 attach 已到达：打开流程由后续回调/轮询推进，复位 mUsbOpening
            mUsbOpening = false
        }
        if (stage == USB_STAGE_FOUND && isCameraOpened()) {
            val live = findLiveUvcDevice()
            val curNode = mSavedUsbDevice?.deviceName
            // 已出画面的就是当前在线设备：忽略重复 FOUND
            if (live != null && curNode == live.deviceName) return
            // 旧会话与新插设备节点不一致：关闭陈旧会话，交给轮询/后续回调重新打开
            Logger.i(TAG, "onUsbProgress FOUND with stale session ($curNode vs ${live?.deviceName})")
            try { closeCamera() } catch (_: Throwable) {}
            blackoutPreview()
        }
        mUsbStage = stage
        // 打开流程已推进（授权/连接/等待画面）：清理尚未消费的唤醒标记
        if (stage == USB_STAGE_REQUEST || stage == USB_STAGE_CONNECT || stage == USB_STAGE_OPENING) {
            clearUsbWakePending()
        }
        when (stage) {
            USB_STAGE_FOUND, USB_STAGE_REQUEST, USB_STAGE_CONNECT, USB_STAGE_OPENING -> {
                showLoading(usbStageText(stage))
            }
            USB_STAGE_FAILED -> {
                // ★ 拔出/失败：先推全黑画面，避免残留最后一帧
                blackoutPreview()
                showTip(msg.ifEmpty { "USB 连接异常" }, isError = true, durationMs = 3500L)
                // ★ 断开类失败直接判定未连接：拔出瞬间 UsbManager.deviceList 可能尚未移除，
                //   旧实现用 findLiveUvcDevice()==null 判断会误显示「连接异常」
                val disconnected = msg.contains("断开") || msg.contains("拔出")
                if (disconnected || findLiveUvcDevice() == null) {
                    showLoading("未连接\n请插入 USB 摄像头")
                } else {
                    showLoading("USB 摄像头连接异常\n${msg.ifEmpty { "请重新插拔摄像头后重试" }}")
                }
            }
        }
    }

    /**
     * 生成 USB 接入分阶段进度文案（[1/4]..[4/4]）。
     *
     * @param stage 当前阶段（USB_STAGE_*）
     * @param extraHint 追加到末尾的附加提示（如长时间无响应提示）
     */
    private fun usbStageText(stage: Int, extraHint: String = ""): String {
        val stageLine = when (stage) {
            USB_STAGE_FOUND -> "[1/4] 正在连接 USB 摄像头…"
            USB_STAGE_REQUEST -> "[2/4] 正在请求 USB 授权…\n如弹出系统窗口请点「允许」"
            USB_STAGE_CONNECT -> "[3/4] 授权已通过，正在打开设备…"
            USB_STAGE_OPENING -> "[4/4] 设备已打开，正在等待画面输出…"
            else -> "[1/4] 等待 USB 摄像头接入…\n请插入摄像头"
        }
        return if (extraHint.isEmpty()) "USB 接入进度\n$stageLine"
        else "USB 接入进度\n$stageLine\n$extraHint"
    }

    /**
     * ★ 推送全黑画面：隐藏预览容器内的预览/叠加视图并把容器背景置黑，
     *   解决 USB 拔出/关闭后 TextureView 残留最后一帧的问题。
     *   下次 handleCameraOpened 会恢复子视图可见与透明背景。
     */
    private fun blackoutPreview() {
        if (!isViewAlive()) return
        val container = mViewBinding.cameraViewContainer
        container.setBackgroundColor(Color.BLACK)
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v is TextureView || v is SurfaceView || v is IAspectRatio || v is DetectionOverlayView) {
                v.visibility = View.INVISIBLE
            }
        }
    }

    /** ★ 同步「画面」胶囊的简要状态提示（是否开启增强 / 曲面纠正 / 去水） */
    private fun updatePictureChipStatus() {
        if (!isViewAlive()) return
        mViewBinding.statusHudView.apply {
            pictureEnhanceOn = mPicEnhanceMode == 1
            pictureFisheyeOn = mFisheyeEnabled
            pictureWaterRemoveOn = mWaterRemoveEnabled
        }
    }

    /**
     * 直接枚举系统 UsbManager 查找在线 UVC 摄像头（不依赖 USBMonitor 是否注册）。
     *
     * ★ 兼容「摄像头经 USB 网卡/扩展坞接入」：先排除网卡等 CDC/ASIX 设备，
     *   再优先选设备类本身就是 VIDEO 的摄像头；只有都不可用时才接受
     *   default_device_filter.xml 白名单命中的复合设备，避免网卡抢占。
     */
    private fun findLiveUvcDevice(): UsbDevice? = try {
        val usbManager = context?.getSystemService(Context.USB_SERVICE) as? UsbManager
        val all = usbManager?.deviceList?.values?.toList() ?: emptyList()
        val cameras = all.filter { CameraUtils.isUsbCamera(it) && !CameraUtils.isUsbNetworkDevice(it) }
        cameras.firstOrNull { it.deviceClass == UsbConstants.USB_CLASS_VIDEO } ?: cameras.firstOrNull()
    } catch (_: Throwable) {
        null
    }

    /** 启动 USB 热插拔即时轮询（幂等） */
    private fun startUsbHotPlugPoll() {
        mMainHandler.removeCallbacks(mUsbPollRunnable)
        // ★ 立即执行首次轮询：旧实现要等一个间隔（350ms）才首次检查，冷启动/切源白白拖一拍
        mMainHandler.post(mUsbPollRunnable)
    }

    /** 停止 USB 热插拔即时轮询 */
    private fun stopUsbHotPlugPoll() {
        mMainHandler.removeCallbacks(mUsbPollRunnable)
    }

    /**
     * USB 热插拔即时轮询（仅 USB 源前台运行时执行，150ms 一次）。
     *
     * 为什么需要：系统 ATTACHED/DETACHED 广播可能延迟或丢失，USBMonitor 自身轮询间隔长达 2s，
     * 导致「插上要等很久才提示」「拔出后画面残留」。这里直接枚举 UsbManager 设备：
     *   - 发现新的 UVC 节点 → 立即提示并延时推进打开；
     *   - 设备消失 → 立即推全黑画面 + 未连接提示，并关闭残留旧会话；
     *   - 旧会话节点与在线节点不一致 → 关闭陈旧会话重新打开。
     */
    private fun pollUsbHotPlug() {
        if (!isAdded || isDetached || !mIsResumed) return
        if (mSource != CameraSource.USB) {
            mUsbPollLastNode = null
            return
        }
        val live = findLiveUvcDevice()
        val node = live?.deviceName
        val prev = mUsbPollLastNode
        if (node != prev) {
            Logger.i(TAG, "usb hotplug poll: node $prev -> $node")
            mUsbPollLastNode = node
            if (live != null) {
                resetUsbRetryState()
                onUsbPluggedIn(live)
            } else {
                onUsbUnplugged()
            }
            return
        }
        // 节点未变：之前发现的设备还没推进打开（等提示短暂展示），到点自动推进
        if (live != null && mUsbPollFoundAt > 0L && mUsbAutoRetryCount == 0
            && SystemClock.elapsedRealtime() - mUsbPollFoundAt >= USB_POLL_OPEN_DELAY_MS) {
            if (!isCameraOpened() && !isCameraOpening() && !mUsbOpening) {
                tryAutoOpenUsb()
            }
        }
    }

    /**
     * 轮询/广播发现 UVC 设备在线（新插入或切回 USB 源后首次发现）：
     * 立即提示「检测到 USB 摄像头」，并标记延时点自动推进打开。
     */
    private fun onUsbPluggedIn(device: UsbDevice) {
        if (isCameraOpened() || isCameraOpening()) {
            // 已出画面/打开中：仅当当前会话不是这台设备（拔出后旧会话残留）才重置重开
            val curNode = try {
                mSavedUsbDevice?.deviceName ?: getCurrentCamera()?.getUsbDevice()?.deviceName
            } catch (_: Throwable) { null }
            if (curNode != null && curNode != device.deviceName) {
                Logger.i(TAG, "usb hotplug: stale session $curNode vs live ${device.deviceName}, reset")
                try { closeCamera() } catch (_: Throwable) {}
                blackoutPreview()
                if (mUsbStage <= USB_STAGE_FOUND) {
                    mUsbStage = USB_STAGE_FOUND
                    showLoading(usbStageText(USB_STAGE_FOUND))
                }
                mUsbPollFoundAt = SystemClock.elapsedRealtime()
            }
            return
        }
        // 未打开：立即显示接入提示（不等 USBMonitor 的 2 秒轮询）
        if (mUsbStage <= USB_STAGE_FOUND) {
            mUsbStage = USB_STAGE_FOUND
            showLoading(usbStageText(USB_STAGE_FOUND))
        }
        mUsbPollFoundAt = SystemClock.elapsedRealtime()
    }

    /** 设备从 USB 拔出（轮询先于系统广播发现）：立即推全黑，关闭残留旧会话 */
    private fun onUsbUnplugged() {
        Logger.i(TAG, "usb hotplug: camera unplugged, push black frame + reset")
        clearUsbWakePending()
        resetUsbRetryState()
        mUsbOpening = false
        blackoutPreview()
        mUsbPollFoundAt = 0L
        if (isCameraOpened() || isCameraOpening()) {
            // ★ 关闭残留的旧会话：否则重插后 isCameraOpened() 仍为 true，
            //   会拦截新设备的接入提示并让打开流程直接跳过
            try { closeCamera() } catch (_: Throwable) {}
        }
        if (mUsbStage != USB_STAGE_FAILED) {
            mUsbStage = USB_STAGE_IDLE
            showLoading("未连接\n请插入 USB 摄像头")
        }
    }

    /** 复位 USB 自动重试状态（新设备接入 / 拔出 / 打开成功时调用） */
    private fun resetUsbRetryState() {
        mUsbAutoRetryCount = 0
        mLastCameraErrorAt = 0L
        try { mMainHandler.removeCallbacks(mUsbAutoRetryRunnable) } catch (_: Throwable) {}
    }

    /**
     * ★ USB 打开失败后的退避重试：仅在 USB 源、前台运行且设备仍在线时执行有限次重开。
     *   每次都走 switchCamera（内部先 closeCamera 再重新申请权限/连接），
     *   覆盖拔插/切源后接口瞬时占用（BUSY）或一次 open 失败后再也无人驱动的场景。
     */
    private fun performUsbAutoRetry() {
        if (!isAdded || isDetached || !mIsResumed) return
        if (mSource != CameraSource.USB) return
        if (isCameraOpened() || isCameraOpening() || mUsbOpening) return
        val device = findLiveUvcDevice() ?: pickLiveUsbCamera()
        if (device == null) {
            mUsbStage = USB_STAGE_IDLE
            showLoading("未连接\n请插入 USB 摄像头")
            return
        }
        Logger.i(TAG, "usb auto retry $mUsbAutoRetryCount/$USB_MAX_AUTO_RETRY node=${device.deviceName}")
        mUsbStage = USB_STAGE_FOUND
        showLoading(usbStageText(USB_STAGE_FOUND, "正在自动重试（$mUsbAutoRetryCount/$USB_MAX_AUTO_RETRY）…"))
        ensureCameraViewAttached()
        try { registerMultiCamera() } catch (_: Throwable) {}
        try {
            switchCamera(device)
        } catch (t: Throwable) {
            Logger.w(TAG, "usb auto retry switchCamera failed", t)
        }
    }

    /**
     * ★ 主界面收到 USB 摄像头插入唤起（MainActivity.onNewIntent）时调用：
     *   只置位标记并在前台/渲染就绪时处理，不重建 Fragment/Activity，避免界面闪烁或重复入栈。
     */
    fun onUsbAttachWake() {
        mPendingUsbWake = true
        if (isAdded && !isDetached && mIsResumed && mRenderHandled && isViewAlive()) {
            mMainHandler.post {
                if (isAdded && !isDetached && mIsResumed && mPendingUsbWake) {
                    processUsbWakeRequest()
                }
            }
        }
    }

    /**
     * 处理 USB 插入唤起：非 USB 源时自动切到 USB（内部会重建监听与打开流程）；
     * 已是 USB 源且未打开时立即补走一次打开流程。录像中不打断，只提示。
     */
    private fun processUsbWakeRequest() {
        if (!isAdded || isDetached || !mIsResumed) return
        if (isCapturingVideoOrAudio) {
            clearUsbWakePending()
            showTip("检测到 USB 摄像头，结束录像后可切换", isError = true, durationMs = 3500L)
            return
        }
        Logger.i(TAG, "processUsbWakeRequest source=$mSource opened=${isCameraOpened()} opening=${isCameraOpening()} usbOpening=$mUsbOpening stage=$mUsbStage")
        if (mSource != CameraSource.USB) {
            clearUsbWakePending()
            resetUsbRetryState()
            showTip("检测到 USB 摄像头，正在切换")
            applySource(CameraSource.USB, force = false)
            return
        }
        ensureCameraViewAttached()
        try { registerMultiCamera() } catch (_: Throwable) {}
        mUsbPollLastNode = null
        // 已被 USBMonitor 打开流程接管或已有画面：唤醒完成
        if (isCameraOpened() || isCameraOpening() || mUsbStage >= USB_STAGE_REQUEST) {
            clearUsbWakePending()
            return
        }
        // ★ 立即显示「正在连接 USB 摄像头…」：即使还要等 USBMonitor 回放（mUsbOpening）
        //   或后续兜底计时，界面也必须第一时间给出明确的连接中提示
        if (mUsbStage < USB_STAGE_FOUND) {
            mUsbStage = USB_STAGE_FOUND
            showLoading(usbStageText(USB_STAGE_FOUND))
        }
        // ★ USBMonitor 刚注册（initData 置 mUsbOpening=true，等待回放已插入设备的 attach）：
        //   不能把唤醒请求直接丢弃（回放未到达时界面会停在等待），保留标记短等后再查；
        //   若兜底复位后仍未接管，会由超时回调/本重试主动打开
        if (mUsbOpening) {
            Logger.i(TAG, "processUsbWakeRequest deferred, waiting usb monitor replay")
            try {
                mMainHandler.removeCallbacks(mUsbWakeRetryRunnable)
                mMainHandler.postDelayed(mUsbWakeRetryRunnable, 300L)
            } catch (_: Throwable) {}
            return
        }
        clearUsbWakePending()
        resetUsbRetryState()
        if (findLiveUvcDevice() == null && pickLiveUsbCamera() == null) {
            mUsbStage = USB_STAGE_IDLE
            showLoading("未连接\n请插入 USB 摄像头")
            return
        }
        if (mUsbStage < USB_STAGE_FOUND) {
            mUsbStage = USB_STAGE_FOUND
            showLoading(usbStageText(USB_STAGE_FOUND))
        }
        doOpenUsbManual(0)
    }

    /** 清理 USB 插入唤醒标记（打开流程已接管/完成/断开时调用） */
    private fun clearUsbWakePending() {
        mPendingUsbWake = false
        try { mMainHandler.removeCallbacks(mUsbWakeRetryRunnable) } catch (_: Throwable) {}
    }

    /** 自动推进 USB 打开流程（仅在尚未进入授权/连接/打开阶段时触发，限频） */
    private fun tryAutoOpenUsb() {
        if (mUsbStage != USB_STAGE_IDLE && mUsbStage != USB_STAGE_FOUND && mUsbStage != USB_STAGE_FAILED) return
        val now = SystemClock.elapsedRealtime()
        if (now - mUsbPollOpenTriedAt < USB_POLL_OPEN_GAP_MS) return
        mUsbPollOpenTriedAt = now
        mUsbPollFoundAt = 0L
        // 幂等：确保 USB 监听在册
        try { registerMultiCamera() } catch (_: Throwable) {}
        if (mUsbStage == USB_STAGE_IDLE || mUsbStage == USB_STAGE_FAILED) {
            mUsbStage = USB_STAGE_FOUND
            showLoading(usbStageText(USB_STAGE_FOUND))
        }
        doOpenUsbManual(0)
    }

    /**
     * 处理相机错误：隐藏加载态并在 HUD 上报错，便于用户定位（如 USB 被占用）。
     *
     * @param msg SDK 返回的错误信息
     */
    private fun handleCameraError(msg: String?) {
        mUsbOpening = false
        mUsbStage = USB_STAGE_IDLE
        clearUsbWakePending()
        mLastCameraErrorAt = SystemClock.elapsedRealtime()
        clearAllCameraState()
        // ★ 出错/断开：推全黑画面，避免残留最后一帧
        blackoutPreview()
        stopAlarm()
        updateStatusHud()
        // ★ USB 源且设备仍在线：有限次退避自动重开，避免一次 claim 接口失败/瞬时占用后
        //   界面永久停在“打开失败”，直到用户拔插才能恢复
        val live = if (mSource == CameraSource.USB) (findLiveUvcDevice() ?: pickLiveUsbCamera()) else null
        if (live != null && mUsbAutoRetryCount < USB_MAX_AUTO_RETRY && isAdded && !isDetached) {
            mUsbAutoRetryCount++
            val delay = when (mUsbAutoRetryCount) {
                1 -> 800L
                2 -> 1500L
                else -> 2500L
            }
            showLoading("连接异常，正在自动重试（$mUsbAutoRetryCount/$USB_MAX_AUTO_RETRY）…")
            showTip("打开错误: ${msg ?: "未知"}，正在重试", isError = true, durationMs = 2500L)
            mMainHandler.removeCallbacks(mUsbAutoRetryRunnable)
            mMainHandler.postDelayed(mUsbAutoRetryRunnable, delay)
        } else {
            if (mSource == CameraSource.USB) showLoading("打开失败\n${msg ?: "未知错误"}")
            showTip("打开错误: ${msg ?: "未知"}", isError = true, durationMs = 3500L)
        }
    }

    /**
     * 相机已关闭：重置 YOLO/按钮状态，恢复“未连接”占位壳。
     */
    private fun handleCameraClosed() {
        mUsbOpening = false
        // ★ 打开失败后 closeCamera 的异步收尾会紧跟一个 CLOSED 事件：
        //   此时不要清掉错误/自动重试提示，否则界面会被瞬间覆盖成“未连接”
        val suppressUi = mSource == CameraSource.USB &&
            SystemClock.elapsedRealtime() - mLastCameraErrorAt < 2500L
        if (!suppressUi) {
            mUsbStage = USB_STAGE_IDLE
        }
        // ★ USB 拔出/关闭时若正在录像：底层 muxer 已在 closeCameraInternal→releaseEncodeProcessor
        //   中释放，但 DemoFragment 侧的录制 UI 状态（isCapturingVideoOrAudio/计时器/按钮）
        //   不会收到 onComplete 回调，会永久卡在“录制中”，导致重插后无法再次录像。
        //   这里主动复位录制 UI（不触碰已释放的 native 句柄）。
        if (isCapturingVideoOrAudio) {
            isCapturingVideoOrAudio = false
            stopMediaTimer()
            if (isViewAlive()) {
                mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                mViewBinding.modeSwitchLayout.visibility = View.VISIBLE
                mViewBinding.albumPreviewIv.visibility = View.VISIBLE
                mViewBinding.lensFacingBtn1.visibility = View.VISIBLE
                mViewBinding.recTimerLayout.visibility = View.GONE
            }
        }
        clearAllCameraState()
        // ★ 关闭/拔出：推全黑画面，避免残留最后一帧
        blackoutPreview()
        stopAlarm()
        updateStatusHud()
        if (!suppressUi) {
            if (mSource == CameraSource.USB) showLoading("未连接\n请插入 USB 摄像头")
            showTip(safeString(R.string.coledsuccess, "已关闭"), isError = true)
        } else {
            Logger.i(TAG, "handleCameraClosed UI suppressed (recent camera error, auto retry pending)")
        }
    }

    /**
     * 相机已打开：隐藏加载态、加载识别模型、启动检测循环并刷新按钮 UI。
     */
    @SuppressLint("NewApi")
    private fun handleCameraOpened() {
        mUsbOpening = false
        mUsbStage = USB_STAGE_IDLE
        clearUsbWakePending()
        resetUsbRetryState()
        try {
            val dev = getCurrentCamera()?.getUsbDevice()
            if (dev != null) {
                mSavedUsbDevice = dev
                Logger.i(TAG, "USB device saved: ${dev.deviceName}")
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "getUsbDevice failed", e)
        }

        if (!isViewAlive()) return

        hideLoading()

        val container = mViewBinding.cameraViewContainer
        container.setBackgroundColor(Color.TRANSPARENT)
        container.children.forEach { it.visibility = View.VISIBLE }

        val modelName = resolveCurrentModel()
        mInputSize = resolveInputSize(modelName)
        settingsPrefs.edit().putInt(KEY_INPUT_SIZE, mInputSize).apply()
        try { UVCCamera.setInputSize(mInputSize) } catch (_: Throwable) {}
        Logger.i(TAG, "handleCameraOpened: model=$modelName inputSize=$mInputSize")

        UVCCamera.setRecognizeEnabled(mRecognizeEnabled)
        UVCCamera.setRecognizeConfidence(mRecognizeConfidence)
        UVCCamera.setMotionThreshold(mMotionThreshold)
        UVCCamera.setMotionEnabled(mMotionEnabled)
        UVCCamera.setDepthMaxCm(mDepthMaxCm)
        UVCCamera.setDepthEnabled(mDepthEnabled)

        // ★ 恢复画面调节参数到 native 管线（增强模式/四参数/识别框开关）
        applyPictureSettings()

        // ★ 对齐鸿蒙：USB 源变焦上限默认 4x（与鸿蒙 USB 分支一致）
        mViewBinding.brightnessSb.setMax(4f)
        mViewBinding.brightnessSb.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                applyZoom(seekParams.progressFloat, persist = false)
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) {
                applyZoom(seekBar.getProgressFloat(), persist = true)
            }
        })

        val lastZoom = settingsPrefs.getFloat(KEY_ZOOM_SCALE, 1.0f)
        // ★ 不能只靠 setProgress 的 onSeeking 回调恢复变焦：IndicatorSeekBar 仅在新旧
        //   进度不同时才回调；滑条值恰好等于保存倍率时（例如手机源改过倍率再切回 USB）
        //   会跳过 applyZoom → native g_zoom_scale 残留上一次会话的倍率，画面被中心
        //   裁剪（看起来被拉近）。这里无条件显式下发一次，applyZoom 内部会同步滑条。
        applyZoom(lastZoom.coerceIn(1.0f, 4f), persist = false)
        Logger.i(TAG, "handleCameraOpened: restore zoom=${mCurrentZoom} prefs=$lastZoom fisheye=$mFisheyeEnabled/$mFisheyeStrength")

        updateAllButtonUI()
        ensureYoloLoaded()
        startDetectionLoop()
        // ★ 对齐鸿蒙 cameraInfo：刷新变焦气泡 + 摄像头名称 + 分辨率（当前/最大）
        updateZoomValue(mCurrentZoom)
        updateCameraInfo()
        showTip(safeString(R.string.openedsuccess, "已打开"))

        // ★ 恢复水平旋转：USB 相机每次打开时 RenderManager 的旋转会被重置为默认值，
        //   这里按已保存的角度索引在渲染稳定后重新应用，保证重启/重连后画面方向不乱
        if (mSource == CameraSource.USB) {
            mMainHandler.postDelayed({
                if (isAdded && !isDetached) {
                    (getCurrentCamera() as? CameraUVC)?.setRotateType(angleToRotateType(mRateCnt))
                }
            }, ROTATE_RESTORE_DELAY_MS)
        }
    }

    /**
     * 确保 YOLO 模型已加载（幂等）：模型名/输入尺寸变化时才重新 initYolo，
     * 避免重复加载导致内存上涨与卡顿。
     */
    private fun ensureYoloLoaded() {
        val modelName = resolveCurrentModel()

        val inferredSize = resolveInputSize(modelName)
        if (inferredSize != mInputSize) {
            mInputSize = inferredSize
            settingsPrefs.edit().putInt(KEY_INPUT_SIZE, inferredSize).apply()
        }
        try { UVCCamera.setInputSize(mInputSize) } catch (_: Throwable) {}
        Logger.i(TAG, "ensureYoloLoaded: model=$modelName inputSize=$mInputSize")

        if (modelName == mLoadedModelName && UVCCamera.getCurrentModel() == modelName) {
            val classes = try { UVCCamera.getClassNames().toList() } catch (_: Throwable) { emptyList() }
            if (classes.isNotEmpty()) {
                // ★ 已选类别以保存值为准；没有保存值 → 默认一个都不选
                mSelectedClasses.clear()
                mSelectedClasses.addAll(resolveSelectedClasses(modelName, classes))
                saveSelectedClasses(modelName)
            }
            return
        }

        Thread {
            var loadedName = modelName
            var ok = try { UVCCamera.initYolo(modelName) }
            catch (t: Throwable) { Logger.e(TAG, "initYolo failed", t); false }

            // ★ 兜底：保存的模型文件缺失/损坏时，换 assets 中另一个可用模型再试一次，
            //   成功后纠正本地设置，避免界面一直显示旧模型名且识别完全不工作。
            if (!ok) {
                val models = availableModels()
                val fallback = models.firstOrNull { it != modelName }
                if (fallback != null) {
                    val size = resolveInputSize(fallback)
                    try {
                        UVCCamera.setInputSize(size)
                        ok = UVCCamera.initYolo(fallback)
                    } catch (t: Throwable) { Logger.e(TAG, "initYolo fallback failed", t); ok = false }
                    if (ok) {
                        loadedName = fallback
                        mInputSize = size
                        settingsPrefs.edit()
                            .putString(KEY_CURRENT_MODEL, fallback)
                            .putInt(KEY_INPUT_SIZE, size)
                            .apply()
                        Logger.w(TAG, "initYolo '$modelName' failed, fallback to '$fallback'")
                    } else {
                        try { UVCCamera.setInputSize(resolveInputSize(modelName)) } catch (_: Throwable) {}
                    }
                }
            }

            mMainHandler.post {
                if (!isAdded || isDetached) return@post
                if (ok) {
                    mLoadedModelName = loadedName
                    val classes = try { UVCCamera.getClassNames().toList() }
                    catch (_: Throwable) { emptyList() }
                    if (classes.isNotEmpty()) {
                        // ★ 已选类别以保存值为准；没有保存值 → 默认一个都不选
                        mSelectedClasses.clear()
                        mSelectedClasses.addAll(resolveSelectedClasses(loadedName, classes))
                        saveSelectedClasses(loadedName)
                    }
                    updateAllButtonUI()
                    if (loadedName != modelName) {
                        showTip("模型 $modelName 不可用，已回落到 $loadedName", isError = true, durationMs = 4000L)
                    }
                } else {
                    showTip("YOLO 加载失败: $modelName", isError = true, durationMs = 3500L)
                }
            }
        }.start()
    }

    /**
     * 启动检测循环：按固定间隔把当前帧的识别/运动/水深结果刷新到 HUD 与识别框。
     * 仅在页面可见且相机已打开时运行。
     */
    private fun startDetectionLoop() {
        stopDetectionLoop()
        val worker = ensureDetectWorker()
        mDetectRunnable = object : Runnable {
            override fun run() {
                worker.post {
                    if (!isAdded || isDetached) return@post
                    val snapshot = try {
                        DetectionSnapshot(
                            motionLevel = UVCCamera.getMotionLevel(),
                            depthCm = UVCCamera.getDepthCm(),
                            isWater = UVCCamera.isWater(),
                            waterConf = UVCCamera.getWaterConfidence(),
                            waterTurb = UVCCamera.getWaterTurbidity(),
                            rawDetections = UVCCamera.getDetections() ?: ""
                        )
                    } catch (t: Throwable) {
                        Logger.e(TAG, "collect snapshot failed", t)
                        return@post
                    }
                    mMainHandler.post {
                        if (!isAdded || isDetached) return@post
                        applyDetections(snapshot)
                    }
                }
                mDetectHandler.postDelayed(this, 250L)
            }
        }
        mDetectHandler.post(mDetectRunnable!!)
    }

    /** 停止检测循环（页面销毁/相机关闭时调用） */
    private fun stopDetectionLoop() {
        mDetectRunnable?.let { mDetectHandler.removeCallbacks(it) }
        mDetectRunnable = null
        mDetectWorkerHandler?.removeCallbacksAndMessages(null)
    }
    /**
     * 应用一次检测快照：刷新 HUD 的识别列表/运动强度/水深/水质信息，
     * 并在开启自动录像时判断是否触发阈值。
     *
     * @param snapshot 后台线程采集的一帧检测结果
     */
    private fun applyDetections(snapshot: DetectionSnapshot) {
        if (!isViewAlive()) return

        // ---- 收集 YOLO 命中类别（用于触发自动记录）----
        val hitClasses = mutableListOf<String>()
        if (mRecognizeEnabled) {
            val raw = snapshot.rawDetections
            if (raw.isNotEmpty()) {
                raw.split("\n").forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) return@forEach
                    val label = trimmed.substringBefore(" x").trim()
                    if (label.isNotEmpty() && label in mSelectedClasses) {
                        hitClasses.add(label)
                    }
                }
            }
        }

        // ---- 更新 HUD 结构化数据 ----
        val hud = mViewBinding.statusHudView

        // 摄像头源
        // 摄像头源
        hud.cameraSources = CameraSource.values().map { it.label }
        hud.currentSourceIndex = mSource.ordinal

        // YOLO
        hud.yoloEnabled = mRecognizeEnabled
        hud.yoloData = snapshot.rawDetections

        // 消息到点自动清空（showTip / showLoading 设置的 message）
        if (System.currentTimeMillis() >= mTipUntil && hud.message != null) {
            hud.message = null
        }

        // 运动 / 水深（原有开关同步）
        hud.motionEnabled = mMotionEnabled
        hud.depthEnabled = mDepthEnabled
        hud.threshold = mMotionThreshold

        // ---- 自动记录触发：YOLO 命中类别 ----
        if (hitClasses.isNotEmpty() && mAutoRecordEnabled && !isCapturingVideoOrAudio) {
            val now = System.currentTimeMillis()
            if (now - mLastAutoRecordTime >= AUTO_RECORD_COOLDOWN_MS) {
                mLastAutoRecordTime = now
                playAlarm()
                autoRecord("识别到 ${hitClasses.joinToString(",")}")
            }
        }

        // ---- 自动记录触发：运动检测 ----
        if (mMotionEnabled && mAutoRecordEnabled) {
            if (snapshot.motionLevel >= mMotionThreshold) {
                val now = System.currentTimeMillis()
                if (now - mLastAutoRecordTime >= AUTO_RECORD_COOLDOWN_MS
                    && !isCapturingVideoOrAudio
                    && (mSource != CameraSource.USB || isCameraOpened())) {
                    mLastAutoRecordTime = now
                    playAlarm()
                    autoRecord("运动检测 ${(snapshot.motionLevel * 100).toInt()}%")
                }
            }
        }

        if (mSource != CameraSource.USB) mPhoneOverlay?.refresh()
        if (mDepthEnabled) updateDepthButtonUI()
        if (mMotionEnabled) updateMotionButtonUI()
        updateCaptureViewUI(snapshot.depthCm, snapshot.motionLevel)
    }
    /** 刷新 HUD 上摄像头胶囊组的选中态（USB/后置/前置） */
    private fun updateSourceButtonUI() {
        if (!isViewAlive()) return
        mViewBinding.statusHudView.apply {
            cameraSources = CameraSource.values().map { it.label }
            currentSourceIndex = mSource.ordinal
        }
    }

    /** 把当前开关/模型/状态同步到顶部 HUD（YOLO/运动/水深/透明度等） */
    private fun updateStatusHud() {
        if (!isViewAlive()) return
        val hud = mViewBinding.statusHudView
        hud.threshold = mMotionThreshold
        hud.motionEnabled = mMotionEnabled
        hud.depthEnabled = mDepthEnabled
        hud.cameraSources = CameraSource.values().map { it.label }
        hud.currentSourceIndex = mSource.ordinal
        // ★ 始终同步 YOLO 的真实开关状态
        hud.yoloEnabled = mRecognizeEnabled
        // ★ HUD YOLO chip 显示当前模型名（对齐鸿蒙 realModelName：去分辨率后缀）
        hud.yoloModelName = currentModelBaseName()
        // ★ 「画面」胶囊简要提示增强 / 曲面纠正开关状态
        updatePictureChipStatus()
    }

    /**
     * 用户当前选择的 YOLO 模型全名（含分辨率后缀，如 yolo26n_640）。
     *
     * ★ 以本地设置为准，而不是 native 的 getCurrentModel()：
     *   native 的 g_current_model 初始值是旧默认名 yolov26n_320（assets 中并不存在），
     *   在模型尚未加载完成前 HUD / 设置弹窗会把它当“当前模型”显示；
     *   模型选择器又因这个名字不在列表里而默认选中第一项 fishn_640，
     *   表现为「HUD 显示 yolov26n，点开实际是 fishn_640」的错乱。
     *   本地设置只在模型切换成功后才写入，始终等于“实际应生效的模型”。
     */
    private fun currentModelName(): String {
        return resolveCurrentModel()
    }

    /** assets 下真实存在的模型（native 扫描 assets 目录里的 .param 文件，按名称排序） */
    private fun availableModels(): List<String> =
        try { UVCCamera.listModels()?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }

    /**
     * 读取当前应生效的模型名，并保证它在 assets 里真实存在：
     *   保存值（旧版本可能保存的是已删除的 fishm_640 / yolo26m_640）不在模型列表里时，
     *   回落到 DEFAULT_MODEL；默认模型也不存在则取列表第一个，并立即纠正本地设置，
     *   避免每次启动都用不存在的模型名 initYolo 必然失败（界面显示 yolom / 识别全无）。
     */
    private fun resolveCurrentModel(): String {
        val saved = settingsPrefs.getString(KEY_CURRENT_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        val models = availableModels()
        if (models.isEmpty() || models.contains(saved)) return saved
        val fallback = if (models.contains(DEFAULT_MODEL)) DEFAULT_MODEL else models.first()
        settingsPrefs.edit()
            .putString(KEY_CURRENT_MODEL, fallback)
            .putInt(KEY_INPUT_SIZE, resolveInputSize(fallback))
            .apply()
        Logger.w(TAG, "saved model '$saved' not found in assets, fallback to '$fallback'")
        return fallback
    }

    /** 当前 YOLO 模型基础名（去掉 _640/_320 后缀，如 yolo26n_640 → yolo26n） */
    private fun currentModelBaseName(): String {
        return currentModelName().removeSuffix("_640").removeSuffix("_320")
    }

    /**
     * 解析当前模型（本地设置 currentModelName()）的完整类别列表：
     *   1) native 已加载同名模型 → 直接用 native getClassNames()（与识别结果 label 对齐）；
     *   2) 否则从 assets/{model}.txt 逐行读取并缓存（与 native initYolo 读取的类别文件一致）。
     */
    private fun currentModelClasses(): List<String> {
        val model = currentModelName()
        val nativeModel = try { UVCCamera.getCurrentModel() } catch (_: Throwable) { "" }
        if (nativeModel == model) {
            val names = try { UVCCamera.getClassNames()?.toList() } catch (_: Throwable) { null }
            if (!names.isNullOrEmpty()) {
                mClassListIsFallback = false
                return names
            }
        }
        mClassListCache[model]?.let {
            mClassListIsFallback = false
            return it
        }
        val fromAssets = try {
            context?.assets?.open("${model}.txt")?.bufferedReader()?.use { reader ->
                reader.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            } ?: emptyList()
        } catch (t: Throwable) {
            Logger.w(TAG, "read classes for $model from assets failed", t)
            emptyList()
        }
        if (fromAssets.isNotEmpty()) {
            mClassListCache[model] = fromAssets
            mClassListIsFallback = false
            return fromAssets
        }
        mClassListIsFallback = true
        return FALLBACK_CLASSES
    }

    /**
     * 当前源的变焦上限（对齐鸿蒙）：
     * USB 摄像头无参数默认 4x；手机按 Camera2 设备能力（SCALER_AVAILABLE_MAX_DIGITAL_ZOOM）。
     */
    private fun currentZoomMax(): Float {
        return if (mSource == CameraSource.USB) 4.0f
        else (mPhoneCamera?.getMaxZoom() ?: 4.0f).coerceIn(1.0f, 10.0f)
    }

    /**
     * 应用变焦（对齐鸿蒙路由）：
     * USB 走原生管线中心裁剪（预览/拍照/录像/识别全部生效）；
     * 手机走 Camera2 SCALER_CROP_REGION 硬件裁剪；并同步底部滑条。
     *
     * @param scale 目标倍率（超出上限自动钳制）
     * @param persist true=写入设置（拖动/捏合结束时）
     */
    private fun applyZoom(scale: Float, persist: Boolean) {
        val v = scale.coerceIn(1.0f, currentZoomMax())
        mCurrentZoom = v
        if (mSource == CameraSource.USB) {
            (getCurrentCamera() as? CameraUVC)?.setZoomScale(v)
        } else {
            mPhoneCamera?.setZoom(v)
            mPhoneCapture?.setZoom(v)
        }
        if (isViewAlive()) {
            val sb = mViewBinding.brightnessSb
            // 同步滑条（setProgress 会回调 onSeeking → applyZoom，但同值判定后不会死循环）
            if (kotlin.math.abs(sb.getProgressFloat() - v) > 0.001f) sb.setProgress(v)
            // ★ 常驻变焦信息行：实时刷新当前倍数气泡（>1x 青色高亮，对齐鸿蒙）
            updateZoomValue(v)
        }
        if (kotlin.math.abs(v - mLastLoggedZoom) > 0.05f || persist) {
            mLastLoggedZoom = v
            Logger.i(TAG, "applyZoom: ${String.format(Locale.US, "%.2f", v)}x source=$mSource persist=$persist")
        }
        if (persist) {
            // ★ USB 与手机源分开持久化倍率：手机最高 10x、USB 上限 4x，共享同一 key 时
            //   手机高倍率切回 USB 会被直接套用到 4x，画面突然被拉近
            val key = if (mSource == CameraSource.USB) KEY_ZOOM_SCALE else KEY_PHONE_ZOOM_SCALE
            settingsPrefs.edit().putFloat(key, v).apply()
        }
    }

    /**
     * 刷新变焦倍率气泡（对齐鸿蒙 BottomPanel）：1x 半透明黑底白边，>1x 青色高亮。
     *
     * @param zoom 当前生效倍率
     */
    private fun updateZoomValue(zoom: Float) {
        if (!isViewAlive()) return
        val tv = mViewBinding.zoomValueTv
        tv.text = String.format(Locale.US, "%.1fx", zoom)
        tv.setBackgroundResource(
            if (zoom > 1.001f) R.drawable.bg_zoom_chip_on else R.drawable.bg_zoom_chip_off
        )
    }

    /**
     * 刷新变焦信息行的摄像头名称与分辨率（对齐鸿蒙 cameraInfo）：
     *   USB 源 → USB 产品名（空则回退「USB 摄像头」）+ 当前预览分辨率 + 支持最大分辨率；
     *   手机源 → 前/后置摄像头名 + 当前预览分辨率 + 支持最大分辨率。
     */
    private fun updateCameraInfo() {
        if (!isViewAlive()) return
        var name: String
        var curW = 0
        var curH = 0
        var maxW = 0
        var maxH = 0
        when (mSource) {
            CameraSource.USB -> {
                val cam = try { getCurrentCamera() as? CameraUVC } catch (_: Throwable) { null }
                name = try { cam?.device?.productName?.trim() ?: "" } catch (_: Throwable) { "" }
                if (name.isEmpty()) name = "USB 摄像头"
                try {
                    val cur = getCurrentPreviewSize()
                    if (cur != null) { curW = cur.width; curH = cur.height }
                } catch (_: Throwable) {}
                try {
                    // ★ 支持的最大分辨率：遍历 UVC 协商出的全部尺寸取面积最大者
                    //   （getAllPreviewSizes 内部缓存 supportedSizeList，不会反复 JNI 查询）
                    val max = cam?.getAllPreviewSizes(null)
                        ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    if (max != null) { maxW = max.width; maxH = max.height }
                } catch (_: Throwable) {}
            }
            else -> {
                name = if (mSource == CameraSource.PHONE_FRONT) "手机前置摄像头" else "手机后置摄像头"
                mPhoneCamera?.let {
                    curW = it.previewWidth
                    curH = it.previewHeight
                    maxW = it.maxPreviewWidth
                    maxH = it.maxPreviewHeight
                }
            }
        }
        val info = mViewBinding.zoomCameraInfoTv
        if (curW <= 0 || curH <= 0) {
            info.text = name
            return
        }
        val curArea = curW.toLong() * curH
        val maxArea = maxW.toLong() * maxH
        info.text = if (maxArea > curArea) {
            "$name  ${curW}×${curH} · 最大 ${maxW}×${maxH}"
        } else {
            "$name  ${curW}×${curH}（最大）"
        }
    }

    /** 清空变焦信息行的摄像头名称与分辨率（相机关闭/出错时调用） */
    private fun clearCameraInfo() {
        if (!isViewAlive()) return
        mViewBinding.zoomCameraInfoTv.text = ""
    }


    /**
     * 切换摄像头源（USB / 手机后置 / 手机前置）。
     * 先关闭旧源再打开新源，并持久化选择；force=false 且源未变时直接返回。
     *
     * @param src 目标摄像头源
     * @param force true=强制重开（用于重试/恢复）
     */
    private fun applySource(src: CameraSource, force: Boolean) {
        if (!force && src == mSource) return
        // ★ 强制重开但当前源已正常出画面时直接返回：旧实现无论是否已打开都会走一遍
        //   close → 300ms → open，每次 onResume / 重试都白白重建一次 USB 会话，
        //   而每次重建都会触发 USBMonitor 新建与授权弹窗，形成重建风暴。
        if (force && src == mSource) {
            val alive = when (src) {
                CameraSource.USB -> isCameraOpened()
                else -> mPhoneCamera?.isPreviewing == true
            }
            if (alive) return
        }
        if (isViewAlive()) {
            mTipUntil = Long.MAX_VALUE
            mViewBinding.uvcLogoIv.visibility = View.VISIBLE
            mViewBinding.statusHudView.messageColor = COLOR_NEUTRAL
            mViewBinding.statusHudView.message = "[${mSource.label}→${src.label}] 正在切换…"
        }

        val oldSource = mSource
        when (oldSource) {
            CameraSource.USB -> closeUsbCamera()
            else -> closePhoneCamera()
        }

        mSource = src
        settingsPrefs.edit().putInt(KEY_CAMERA_SOURCE, src.ordinal).apply()
        updateSourceButtonUI()
        // ★ USB 源启动热插拔即时轮询；其他源停止
        if (src == CameraSource.USB) {
            mUsbPollLastNode = null
            startUsbHotPlugPoll()
        } else {
            stopUsbHotPlugPoll()
        }

        mMainHandler.postDelayed({
            if (!isAdded || isDetached) return@postDelayed
            if (mSource != src) return@postDelayed
            when (src) {
                CameraSource.USB -> openUsbCamera()
                CameraSource.PHONE_BACK -> openPhoneCamera(front = false)
                CameraSource.PHONE_FRONT -> openPhoneCamera(front = true)
            }
            // ★ 3s → 6s：USB 授权 + 相机初始化可能更慢，留足时间
            mMainHandler.postDelayed({
                if (!isAdded || isDetached) return@postDelayed
                if (mSource != src) return@postDelayed
                val isOpen = when (src) {
                    CameraSource.USB -> isCameraOpened()
                    else -> mPhoneCamera?.isPreviewing == true
                }
                if (!isOpen) {
                    val failed = src
                    if (oldSource == src) {
                        // ★ 修复无限重连抖动：当 oldSource 与 src 相同时（当前源本就是 USB，
                        //   只是被强制重开），旧逻辑的“回退到 oldSource”等于回退到自己，
                        //   会变成：重开 USB → 失败 → 再回退 → 再重开…… 每 9 秒一次，
                        //   预览在手机相机/USB 之间反复闪跳（日志里反复出现
                        //   USBMonitor:Constructor + openDevice failed 就是这个循环）。
                        //   这里改为只提示，不再自动重试；真正的重连由 USB attach 广播
                        //   （CameraFragment.onAttachDev → requestPermission）驱动。
                        mUsbOpening = false
                        if (failed == CameraSource.USB) {
                            showLoading("未连接\n请插入 USB 摄像头")
                            showTip("USB 未就绪，请重新插入或检查授权", isError = true, durationMs = 3000L)
                        }
                        return@postDelayed
                    }
                    // ★ USB 源失败不自动弹回上一个源（重要）：
                    //   旧实现在 6 秒后无条件 mSource = oldSource 并直接 openPhoneCamera()，
                    //   形成固定周期震荡：「点 USB → 6s 无设备 → 自动弹回手机相机 → 用户再点 USB
                    //   → 再弹回」，日志里 23:48:33.70→40.02→48.14→49.70→56.03 精确吻合。
                    //   更严重的是回退路径直接调 openXxxCamera()，绕过了 applySource 的关闭步骤，
                    //   失败源的资源从未释放（USB 源的 registerMultiCamera 不会 unRegister），
                    //   累积出多个监听同一 UsbManager 的 USBMonitor，一次插入被放大成多次。
                    //   正确语义：停留在 USB 源等待设备，由 attach 广播驱动打开。
                    if (failed == CameraSource.USB) {
                        mUsbOpening = false
                        if (mSource == CameraSource.USB) {
                            showLoading("未连接\n请插入 USB 摄像头")
                            showTip("USB 未就绪，请重新插入或检查授权", isError = true, durationMs = 3000L)
                        }
                        return@postDelayed
                    }
                    // 非 USB 源失败（例如手机相机被占用）：回退到上一个源。
                    // ★ 回退前必须先真正关闭失败的源，否则它的资源/监听器不会释放
                    when (failed) {
                        CameraSource.USB -> closeUsbCamera()
                        else -> closePhoneCamera()
                    }
                    mSource = oldSource
                    settingsPrefs.edit().putInt(KEY_CAMERA_SOURCE, oldSource.ordinal).apply()
                    updateSourceButtonUI()
                    updateAllButtonUI()
                    showTip("切换到 ${failed.label} 失败，正在返回 ${oldSource.label}…",
                        isError = true, durationMs = 3000L)

                    mMainHandler.postDelayed({
                        if (!isAdded || isDetached) return@postDelayed
                        if (mSource != oldSource) return@postDelayed
                        when (oldSource) {
                            CameraSource.USB -> openUsbCamera()
                            CameraSource.PHONE_BACK -> openPhoneCamera(front = false)
                            CameraSource.PHONE_FRONT -> openPhoneCamera(front = true)
                        }
                    }, 300L)
                }
            }, SWITCH_CHECK_DELAY_MS)   // ★ 3000 → 6000
        }, SWITCH_DELAY_MS)
    }
    /** 关闭 USB（UVC）摄像头并清理预览容器与多路相机注册 */
    private fun closeUsbCamera() {
        try {
            val dev = getCurrentCamera()?.getUsbDevice()
            if (dev != null) mSavedUsbDevice = dev
        } catch (_: Throwable) {}
        try { closeCamera() } catch (_: Throwable) {}
        try { unRegisterMultiCamera() } catch (_: Throwable) {}
        clearAllCameraViews()
    }

    /**
     * 打开 USB 摄像头：注册 USB 监听 → 轮询等待设备插入 → 触发打开流程。
     * 依次尝试 3 次延时检测，提高热插拔/授权弹窗场景下的打开成功率。
     */
    private fun openUsbCamera() {
        mUsbOpening = true
        mUsbStage = USB_STAGE_IDLE
        // ★ 修复「YOLO 能识别但屏幕无画面」：切源时 clearAllCameraViews() 会把 initView()
        //   加入容器的唯一 USB 预览视图移除，而 openCamera() 仍使用这个已脱离窗口的
        //   TextureView → SurfaceTexture 与显示层解绑，渲染与识别照常但屏幕黑屏。
        //   打开前把预览视图重新挂回容器。
        ensureCameraViewAttached()
        // ★ 设备已在线（切源/重连场景常见）：立即显示「正在连接 USB 摄像头…」，
        //   而不是误导性的「等待 USB 摄像头接入…请插入摄像头」；无设备才提示等待接入
        if (findLiveUvcDevice() != null) {
            mUsbStage = USB_STAGE_FOUND
            showLoading(usbStageText(USB_STAGE_FOUND))
        } else {
            showLoading(usbStageText(USB_STAGE_IDLE))
        }
        try { registerMultiCamera() } catch (_: Throwable) {}

        // ⓪ 快速路径：设备已在线（系统已记住授权）时立即打开，不再固定等 2.5 秒。
        //   旧实现无论授权是否已存在都等满 2.5s 才第一次尝试，“切到 USB 要等很久”的直接原因之一。
        mMainHandler.postDelayed({
            if (!isAdded || isDetached) return@postDelayed
            if (mSource != CameraSource.USB) return@postDelayed
            if (isCameraOpened() || isCameraOpening()) return@postDelayed
            if (pickLiveUsbCamera() == null) return@postDelayed
            doOpenUsbManual(0)
        }, 600L)

        // ① 首次尝试（兼底）：1.2s 后（给用户点「允许」的反应时间）
        mMainHandler.postDelayed({
            if (!isAdded || isDetached) return@postDelayed
            if (mSource != CameraSource.USB) return@postDelayed
            if (isCameraOpened() || isCameraOpening()) return@postDelayed
            doOpenUsbManual(0)
        }, 1200L)

        // ② 8s 后仍未打开 → 在当前阶段文案后追加等待提示（已失败时不覆盖）
        mMainHandler.postDelayed({
            if (!isAdded || isDetached) return@postDelayed
            if (mSource != CameraSource.USB) return@postDelayed
            if (isCameraOpened() || isCameraOpening()) return@postDelayed
            if (mUsbStage == USB_STAGE_FAILED) return@postDelayed
            val hint = if (pickLiveUsbCamera() == null) {
                "请插入 USB 摄像头"
            } else {
                "若系统弹窗已出现，请点「允许」；若已允许仍无画面，请重新插拔摄像头"
            }
            showLoading(usbStageText(mUsbStage, hint))
        }, 8000L)

        // ③ 15s 兜底提示
        mMainHandler.postDelayed({
            if (!isAdded || isDetached) return@postDelayed
            if (mSource != CameraSource.USB) return@postDelayed
            if (isCameraOpened() || isCameraOpening()) return@postDelayed
            if (mUsbStage == USB_STAGE_FAILED) return@postDelayed
            showLoading(usbStageText(
                mUsbStage,
                "长时间未响应，请检查：\n① 是否已允许 USB 权限\n② 摄像头是否插稳\n③ 尝试重新插拔后重试"
            ))
        }, 15000L)
    }
    /**
     * 手动打开 USB 相机的重试逻辑（按设备列表逐个尝试）。
     *
     * @param retry 剩余重试次数
     */
    private fun doOpenUsbManual(retry: Int) {
        if (!isAdded || isDetached) return
        if (mSource != CameraSource.USB) return
        // ★ 已出画面 或 正在打开中 都不重复触发：打开中的空窗期长达 2s，
        //   旧逻辑只看 isCameraOpened() → 会调 switchCamera 把正在建立的会话拆掉，
        //   导致「永远是正在打开、永远出不了画面」。
        if (isCameraOpened() || isCameraOpening()) return
        // ★ USBMonitor 自身流程已推进到授权/连接/打开阶段时，不要并发再触发 switchCamera：
        //   否则会把正在建立的会话关掉再重复请求权限（日志里 stage=2 出现多轮竞态的成因）
        if (mUsbStage == USB_STAGE_REQUEST || mUsbStage == USB_STAGE_CONNECT || mUsbStage == USB_STAGE_OPENING) {
            Logger.i(TAG, "doOpenUsbManual skipped, usb flow in progress, stage=$mUsbStage")
            return
        }

        // ★ 修复「插入失败/不弹授权/死等 27 秒」：旧实现在无实时设备时回退到缓存的
        //   mSavedUsbDevice（已拔出的旧 UsbDevice），对它调 requestPermission ——
        //   系统对不存在的设备既不弹窗也不回调，界面无限期停在「请求授权」；
        //   偶尔 hasPermission 命中系统缓存为 true → 直接 openDevice 返回 null →
        //   "could not connect to device"。现在只认实时在线的设备：没有就重试等待，
        //   真正的设备到来由 USBMonitor 的 attach 广播驱动。
        val device = pickLiveUsbCamera() ?: findLiveUvcDevice()
        if (device == null) {
            // 设备还没识别到（刚插入 / 权限未授予）
            if (retry < MAX_USB_RETRY) {                         // ★ 3 → MAX_USB_RETRY(5)
                showLoading(usbStageText(
                    USB_STAGE_IDLE,
                    "等待设备接入（重试 ${retry + 1}/$MAX_USB_RETRY）…"
                ))
                mMainHandler.postDelayed(
                    { doOpenUsbManual(retry + 1) },
                    USB_RETRY_INTERVAL_MS                        // ★ 800 → 2000ms
                )
            } else {
                showLoading("未发现 USB 摄像头\n请插入摄像头后重新选择来源")
                showTip("未发现 USB 摄像头，请重新插拔", isError = true)
            }
            return
        }
        // 刷新缓存，保证后续 handleCameraOpened 与切换逻辑拿到的是当前设备
        mSavedUsbDevice = device

        try {
            // 按实际权限状态提示对应阶段：已授权 → [3/4]，未授权 → [2/4]
            val hasPerm = try {
                (context?.getSystemService(Context.USB_SERVICE) as? UsbManager)
                    ?.hasPermission(device) == true
            } catch (_: Throwable) { false }
            val stage = if (hasPerm) USB_STAGE_CONNECT else USB_STAGE_REQUEST
            if (stage > mUsbStage) mUsbStage = stage
            showLoading(usbStageText(stage))
            switchCamera(device)
        } catch (e: Throwable) {
            if (retry < MAX_USB_RETRY) {
                showLoading(usbStageText(mUsbStage, "打开失败，正在重试（${retry + 1}/$MAX_USB_RETRY）…"))
                mMainHandler.postDelayed(
                    { doOpenUsbManual(retry + 1) },
                    USB_RETRY_INTERVAL_MS                        // ★ 同上
                )
            } else {
                showLoading("USB 摄像头打开失败\n请重新插拔或检查授权")
                showTip("打开 USB 失败，请重新插拔并授权", isError = true)
            }
        }
    }

    /**
     * ★ 从实时 USB 设备列表中挑选一个在线的 UVC 摄像头（对齐鸿蒙重新扫描）。
     *   拔插后 deviceId 变化，缓存设备已失效，必须重新枚举。
     *   返回 null 表示当前无可用 UVC 设备。
     */
    private fun pickLiveUsbCamera(): UsbDevice? {
        return try {
            // ★ 只接受真正的 UVC 视频设备。旧实现在找不到摄像头时回退 firstOrNull()，
            //   会把扩展牵里的 ASIX 网卡/USB Hub 当作摄像头去打开，必然失败并卡住流程。
            getDeviceList()?.firstOrNull { CameraUtils.isUsbCamera(it) }
        } catch (t: Throwable) {
            Logger.w(TAG, "pickLiveUsbCamera failed", t)
            null
        }
    }

    /**
     * 打开手机摄像头（前置/后置）：创建 TextureView 预览 + 识别框叠层。
     *
     * @param front true=前置，false=后置
     */
    private fun openPhoneCamera(front: Boolean) {
        clearAllCameraViews()

        val ctx = context ?: return
        if (!isViewAlive()) return

        val container = mViewBinding.cameraViewContainer

        val tv = TextureView(ctx)
        val overlay = DetectionOverlayView(ctx).apply {
            frameWidth = PhoneCameraController.DETECT_W
            frameHeight = PhoneCameraController.DETECT_H
            mirrored = front
            recognizeEnabled = mRecognizeEnabled
            depthEnabled = mDepthEnabled
        }
        container.addView(tv, ViewGroup.LayoutParams(-1, -1))
        container.addView(overlay, ViewGroup.LayoutParams(-1, -1))

        mPhonePreviewTv = tv
        mPhoneOverlay = overlay

        mPhoneCapture = PhoneCameraCaptureHelper(ctx).also { it.attach(tv) }

        showLoading("正在打开…")

        mPhoneCamera = PhoneCameraController(ctx, tv).also { c ->
            c.onCameraOpened = {
                hideLoading()

                val modelName = resolveCurrentModel()
                mInputSize = resolveInputSize(modelName)
                settingsPrefs.edit().putInt(KEY_INPUT_SIZE, mInputSize).apply()
                try { UVCCamera.setInputSize(mInputSize) } catch (_: Throwable) {}
                Logger.i(TAG, "phone camera opened: model=$modelName inputSize=$mInputSize")

                UVCCamera.setRecognizeEnabled(mRecognizeEnabled)
                UVCCamera.setRecognizeConfidence(mRecognizeConfidence)
                UVCCamera.setMotionEnabled(mMotionEnabled)
                UVCCamera.setMotionThreshold(mMotionThreshold)
                UVCCamera.setDepthEnabled(mDepthEnabled)
                UVCCamera.setDepthMaxCm(mDepthMaxCm)

                overlay.frameWidth = c.detectWidth
                overlay.frameHeight = c.detectHeight
                overlay.mirrored = front
                overlay.refresh()

                ensureYoloLoaded()

                mMainHandler.post {
                    if (!isAdded || isDetached) return@post
                    updateAllButtonUI()
                    startPhoneRefreshLoop()
                    startDetectionLoop()
                }

                if (isViewAlive()) {
                    // ★ 对齐鸿蒙：手机源变焦上限按设备硬件能力（SCALER_AVAILABLE_MAX_DIGITAL_ZOOM）
                    mViewBinding.brightnessSb.setMax(c.getMaxZoom())
                    mViewBinding.brightnessSb.setOnSeekChangeListener(object : OnSeekChangeListener {
                        override fun onSeeking(seekParams: SeekParams) {
                            applyZoom(seekParams.progressFloat, persist = false)
                        }
                        override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
                        override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) {
                            applyZoom(seekBar.getProgressFloat(), persist = true)
                        }
                    })
                    val lastZoom = settingsPrefs.getFloat(KEY_PHONE_ZOOM_SCALE, 1.0f)
                    // ★ 显式 applyZoom 同步 mCurrentZoom/滑条/手机硬件裁剪（同值 setProgress
                    //   不会回调 onSeeking，不能作为唯一入口）；手机源使用独立倍率键，
                    //   避免手机高倍率带回 USB（上限 4x）造成画面突然被拉近
                    applyZoom(lastZoom.coerceIn(1.0f, c.getMaxZoom()), persist = false)
                    c.setZoom(lastZoom.coerceIn(1.0f, c.getMaxZoom()))
                    // ★ 对齐鸿蒙 cameraInfo：刷新变焦气泡 + 摄像头名称 + 分辨率（当前/最大）
                    updateZoomValue(mCurrentZoom)
                    updateCameraInfo()

                    showTip("已打开")
                }
            }
            c.onCameraClosed = { stopPhoneRefreshLoop() }
            c.onError = { msg ->
                showLoading("错误\n$msg")
                showTip("错误: $msg", isError = true, durationMs = 3500L)
            }
            c.start(front)
        }

        mViewBinding.cameraViewContainer.post {
            if (mSource != CameraSource.USB) {
                applyPhoneRotation((mRateCnt % 4) * 90)
            }
        }
    }

    /**
     * 应用手机预览旋转角（0/90/180/270），同时同步识别框坐标变换。
     *
     * @param angle 目标旋转角度
     */
    private fun applyPhoneRotation(angle: Int) {
        val tv = mPhonePreviewTv ?: return
        val overlay = mPhoneOverlay ?: return
        val parent = tv.parent as? ViewGroup ?: return

        val pw = parent.width
        val ph = parent.height
        if (pw <= 0 || ph <= 0) {
            parent.post { applyPhoneRotation(angle) }
            return
        }

        val normalized = ((angle % 360) + 360) % 360
        val swap = (normalized == 90 || normalized == 270)

        fun applyTo(v: View) {
            v.rotation = normalized.toFloat()
            val lp = v.layoutParams
            if (swap) {
                lp.width  = ph
                lp.height = pw
                v.translationX = (pw - ph) / 2f
                v.translationY = (ph - pw) / 2f
            } else {
                lp.width  = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                v.translationX = 0f
                v.translationY = 0f
            }
            v.layoutParams = lp
            v.requestLayout()
        }

        applyTo(tv)
        applyTo(overlay)
    }

    /** 关闭手机摄像头并停止刷新循环 */
    private fun closePhoneCamera() {
        stopPhoneRefreshLoop()
        stopPhoneBurst()
        try { mPhoneCapture?.detach() } catch (_: Throwable) {}
        mPhoneCapture = null
        try { mPhoneCamera?.close() } catch (_: Throwable) {}
        mPhoneCamera = null
        mPhonePreviewTv = null
        mPhoneOverlay = null
        clearAllCameraViews()
        clearAllCameraState()
    }

    /** 启动手机预览刷新循环：周期拉取帧刷新 HUD/识别框 */
    private fun startPhoneRefreshLoop() {
        stopPhoneRefreshLoop()
        mPhoneRefreshRunnable = object : Runnable {
            override fun run() {
                mPhoneOverlay?.apply {
                    recognizeEnabled = mRecognizeEnabled && mDrawBoxesEnabled
                    depthEnabled = mDepthEnabled
                    refresh()
                }
                mPhoneRefreshHandler.postDelayed(this, 250L)
            }
        }
        mPhoneRefreshHandler.post(mPhoneRefreshRunnable!!)
    }

    /** 停止手机预览刷新循环 */
    private fun stopPhoneRefreshLoop() {
        mPhoneRefreshRunnable?.let { mPhoneRefreshHandler.removeCallbacks(it) }
        mPhoneRefreshRunnable = null
    }

    /** 切换 AI 识别开关（持久化并同步到 HUD/按钮） */
    private fun toggleRecognize() {
        mRecognizeEnabled = !mRecognizeEnabled
        UVCCamera.setRecognizeEnabled(mRecognizeEnabled)
        (getCurrentCamera() as? CameraUVC)?.setRecognizeEnabled(mRecognizeEnabled)
        saveSwitchState(KEY_RECOGNIZE_ENABLED, mRecognizeEnabled)
        mPhoneOverlay?.recognizeEnabled = mRecognizeEnabled && mDrawBoxesEnabled
        updateRecognizeButtonUI()
        updateStatusHud()
        updateCaptureViewUI()
        // ★ 新增：即时同步 HUD 的 YOLO toggle 状态，不等轮询
        if (isViewAlive()) {
            mViewBinding.statusHudView.yoloEnabled = mRecognizeEnabled
            if (!mRecognizeEnabled) {
                mViewBinding.statusHudView.yoloData = ""
            }
        }
        showTip(if (mRecognizeEnabled) "已开启识别" else "已关闭识别")
    }

    /** 刷新“识别”按钮选中态与圆点指示 */
    private fun updateRecognizeButtonUI() {
        if (!isViewAlive()) return
        val btn = mViewBinding.recordVideoModeTv
        btn.text = if (mRecognizeEnabled) "识别 ●" else "识别 ○"
        btn.setTextColor(if (mRecognizeEnabled) 0xFF00E5FF.toInt() else 0xFFD7DAE1.toInt())
        // ★ 小点/加粗跟随“开关状态”而非拍摄模式：关闭后底部小点同步消失
        btn.typeface = Typeface.defaultFromStyle(
            if (mRecognizeEnabled) Typeface.BOLD else Typeface.NORMAL
        )
        updateButtonDot(btn, mRecognizeEnabled)
    }

    /** 切换运动检测开关（持久化并同步到 HUD/按钮） */
    private fun toggleMotion() {
        mMotionEnabled = !mMotionEnabled
        UVCCamera.setMotionThreshold(mMotionThreshold)
        UVCCamera.setMotionEnabled(mMotionEnabled)
        (getCurrentCamera() as? CameraUVC)?.setMotionThreshold(mMotionThreshold)
        (getCurrentCamera() as? CameraUVC)?.setMotionEnabled(mMotionEnabled)
        saveSwitchState(KEY_MOTION_ENABLED, mMotionEnabled)
        updateMotionButtonUI()
        updateStatusHud()
        updateCaptureViewUI()
        showTip(if (mMotionEnabled) "已开启运动检测" else "已关闭运动检测")
    }

    /** 刷新“运动”按钮选中态 */
    private fun updateMotionButtonUI() {
        if (!isViewAlive()) return
        val btn = mViewBinding.recordAudioModeTv
        btn.text = if (mMotionEnabled) "运动 ●" else "运动 ○"
        btn.setTextColor(if (mMotionEnabled) 0xFF00E5FF.toInt() else 0xFFD7DAE1.toInt())
        // ★ 小点/加粗跟随“开关状态”而非拍摄模式：关闭后底部小点同步消失
        btn.typeface = Typeface.defaultFromStyle(
            if (mMotionEnabled) Typeface.BOLD else Typeface.NORMAL
        )
        updateButtonDot(btn, mMotionEnabled)
    }

    /**
     * 切换自动录像开关：开启后按设定时长录制，触发后自动停止。
     * 状态会持久化，下次启动自动恢复。
     */
    private fun toggleAutoRecord() {
        mAutoRecordEnabled = !mAutoRecordEnabled
        saveSwitchState(KEY_AUTO_RECORD_ENABLED, mAutoRecordEnabled)
        updateAutoRecordButtonUI()
        showTip(if (mAutoRecordEnabled) "已开启自动记录" else "已关闭自动记录")
    }

    /** 刷新“录像”开关按钮的图标/选中态 */
    private fun updateAutoRecordButtonUI() {
        if (!isViewAlive()) return
        val btn = mViewBinding.lensFacingBtn1
        if (mAutoRecordEnabled) {
            btn.text = "●\n记录"
            btn.setTextColor(0xFF00E5FF.toInt())
            btn.setBackgroundResource(R.drawable.bg_rec_toggle_on)
        } else {
            btn.text = "○\n记录"
            btn.setTextColor(0xFFD7DAE1.toInt())
            btn.setBackgroundResource(R.drawable.bg_rec_toggle_off)
        }
    }

    /** 切换水深估算开关（持久化并同步到 HUD/按钮） */
    private fun toggleDepth() {
        mDepthEnabled = !mDepthEnabled
        UVCCamera.setDepthMaxCm(mDepthMaxCm)
        // ★ 同步水深模型参数（重量/浑浊度）：积分模型按此估算下沉速度
        UVCCamera.setDepthParams(mDepthWeightG, mDepthTurbidity)
        UVCCamera.setDepthEnabled(mDepthEnabled)
        (getCurrentCamera() as? CameraUVC)?.setDepthMaxCm(mDepthMaxCm)
        (getCurrentCamera() as? CameraUVC)?.setDepthEnabled(mDepthEnabled)
        saveSwitchState(KEY_DEPTH_ENABLED, mDepthEnabled)
        mPhoneOverlay?.depthEnabled = mDepthEnabled
        updateDepthButtonUI()
        updateStatusHud()
        updateCaptureViewUI()
        showTip(if (mDepthEnabled) "已开启水深检测" else "已关闭水深检测")
    }

    /** 刷新“水深”按钮选中态 */
    private fun updateDepthButtonUI() {
        if (!isViewAlive()) return
        val btn = mViewBinding.mutilBtn
        btn.text = if (mDepthEnabled) "水深 ●" else "水深 ○"
        btn.setTextColor(if (mDepthEnabled) 0xFF00E5FF.toInt() else 0xFFD7DAE1.toInt())
        // ★ 小点/加粗跟随“开关状态”而非拍摄模式：关闭后底部小点同步消失
        btn.typeface = Typeface.defaultFromStyle(
            if (mDepthEnabled) Typeface.BOLD else Typeface.NORMAL
        )
        updateButtonDot(btn, mDepthEnabled)
    }

    /**
     * 更新按钮下方的小圆点指示（青点=选中，透明=未选中，对齐鸿蒙 #00E5FF 主题）。
     *
     * @param tv 目标 TextView 按钮
     * @param isSelected 是否选中
     */
    private fun updateButtonDot(tv: TextView, isSelected: Boolean) {
        val res = if (isSelected) R.drawable.dot_cyan
        else R.drawable.camera_bottom_dot_transparent
        TextViewCompat.setCompoundDrawablesRelativeWithIntrinsicBounds(tv, 0, 0, 0, res)
        tv.compoundDrawablePadding = 5
    }

    /**
     * “水平”按钮动作：循环切换画面旋转（0° → 90° → 180° → 270°）。
     * mRateCnt 表示“当前已应用的角度索引”，切换后持久化，重启/重开相机时按设置恢复。
     */
    private fun routeCameraAction() {
        // ★ 先推进索引再应用：修正原实现“先应用后自增”导致按钮文字与画面差 90° 的问题
        mRateCnt = (mRateCnt + 1) % 4
        val angle = mRateCnt * 90

        if (mSource == CameraSource.USB) {
            (getCurrentCamera() as? CameraUVC)?.setRotateType(angleToRotateType(mRateCnt))
        } else {
            applyPhoneRotation(angle)
        }

        // ★ 持久化旋转状态：与 loadAllSettings 的恢复配对，保证重启后画面方向不乱
        settingsPrefs.edit().putInt(KEY_ROUTE_CNT, mRateCnt).apply()
        updateRouteButtonUI()
    }

    /** 角度索引（0..3）→ USB 渲染旋转类型（0°/90°/180°/270°） */
    private fun angleToRotateType(index: Int): RotateType = when (index % 4) {
        1 -> RotateType.ANGLE_90
        2 -> RotateType.ANGLE_180
        3 -> RotateType.ANGLE_270
        else -> RotateType.ANGLE_0
    }

    /** 刷新“水平”按钮的旋转角度提示（按当前已应用的角度索引显示） */
    private fun updateRouteButtonUI() {
        if (!isViewAlive()) return
        val btn = mViewBinding.routeCameraBtn
        val angle = (mRateCnt % 4) * 90
        btn.text = when (angle) {
            0 -> "水平"; 90 -> "竖直"; 180 -> "倒转"; 270 -> "反向"; else -> "水平"
        }
        updateCaptureViewUI()
    }

    /**
     * 刷新底部拍摄按钮/HUD 的实时参数（水深、运动强度）。
     *
     * @param depthCmIn 水深（厘米），null 时自动读取
     * @param motionLevelIn 运动强度，null 时自动读取
     */
    private fun updateCaptureViewUI(depthCmIn: Float? = null, motionLevelIn: Float? = null) {
        if (!isViewAlive()) return
        val angle = (mRateCnt % 4) * 90
        mViewBinding.captureBtn.setRouteAngle(angle)
        // ★ 轮询路径已拿到 snapshot 时不再重复调 JNI（applyDetections 每 250ms 一次）
        val depthCm = depthCmIn ?: try { UVCCamera.getDepthCm() } catch (_: Throwable) { 0f }
        val motionLevel = motionLevelIn ?: try { UVCCamera.getMotionLevel() } catch (_: Throwable) { 0f }
        mViewBinding.captureBtn.setDepthCm(if (mDepthEnabled) depthCm else 0f)
        mViewBinding.captureBtn.setMotionLevel(if (mMotionEnabled) motionLevel else 0f)
        mViewBinding.captureBtn.setRecognizeEnabled(mRecognizeEnabled)
        mViewBinding.captureBtn.setMotionEnabled(mMotionEnabled)
        mViewBinding.captureBtn.setDepthEnabled(mDepthEnabled)
    }

    /** 一次性刷新所有开关键/模式键的 UI 状态（初始化时调用） */
    private fun updateAllButtonUI() {
        if (!isViewAlive()) return
        updateRecognizeButtonUI()
        updateMotionButtonUI()
        updateDepthButtonUI()
        updateRouteButtonUI()
        updateAutoRecordButtonUI()
        updateStatusHud()
        updateCaptureViewUI()
    }

    /**
     * 触发自动录像：非倒计时、非录制中才响应；带冷却时间避免频繁触发。
     *
     * @param reason 触发原因（运动/水深），用于日志与提示
     */
    private fun autoRecord(reason: String) {
        if (isCapturingVideoOrAudio) return

        if (mSource == CameraSource.USB) {
            if (!isCameraOpened()) return
            if (mCameraMode != CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO) {
                mCameraMode = CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO
                if (isViewAlive()) {
                    mViewBinding.captureBtn.setCaptureMode(mCameraMode)
                }
                updateCameraModeSwitchUI()
            }
            captureVideoStart(object : ICaptureCallBack {
                override fun onBegin() {
                    isCapturingVideoOrAudio = true
                    if (!isViewAlive()) return
                    mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.DOING)
                    mViewBinding.modeSwitchLayout.visibility = View.GONE
                    mViewBinding.albumPreviewIv.visibility = View.GONE
                    mViewBinding.lensFacingBtn1.visibility = View.GONE
                    mViewBinding.recTimerLayout.visibility = View.VISIBLE
                    startMediaTimer()
                    val sec = (mAutoRecordDurationMs / 1000L).toInt()
                    showTip("$reason，开始自动录像 ${sec}s", durationMs = 3000L)
                    mAutoRecordTimer?.cancel()
                    mAutoRecordTimer = Timer()
                    mAutoRecordTimer?.schedule(object : TimerTask() {
                        override fun run() {
                            mMainHandler.post { if (isCapturingVideoOrAudio) captureVideoStop() }
                        }
                    }, mAutoRecordDurationMs)
                }
                override fun onError(error: String?) {
                    showTip(error ?: "自动录像失败", isError = true)
                    isCapturingVideoOrAudio = false
                    if (!isViewAlive()) return
                    mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                    stopMediaTimer()
                }
                override fun onComplete(path: String?) {
                    isCapturingVideoOrAudio = false
                    if (isViewAlive()) {
                        mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                        mViewBinding.modeSwitchLayout.visibility = View.VISIBLE
                        mViewBinding.albumPreviewIv.visibility = View.VISIBLE
                        mViewBinding.lensFacingBtn1.visibility = View.VISIBLE
                        mViewBinding.recTimerLayout.visibility = View.GONE
                    }
                    stopMediaTimer()
                    mMainHandler.postDelayed({
                        if (isAdded && !isDetached) showRecentMedia()
                    }, MEDIA_STORE_DELAY_MS)
                    showTip("自动录像完成")
                }
            })
            return
        }

        if (mPhoneCamera?.isPreviewing != true) return
        // ★ 手机源自动录像原先固定 3 秒，忽略了用户通过长按“记录”设置的自动记录时长
        mPhoneBurstMaxMs = mAutoRecordDurationMs
        startPhoneBurst(reason)
    }

    /** 播放上鱼报警音（自动录像触发时调用） */
    private fun playAlarm() {
        val ctx = context ?: return
        try {
            stopAlarm()
            mAlarmPlayer = MediaPlayer.create(ctx, R.raw.alarm)
            mAlarmPlayer?.setOnCompletionListener { stopAlarm() }
            mAlarmPlayer?.start()
        } catch (e: Throwable) { Logger.e(TAG, "播放声音失败", e) }
    }

    /** 停止报警音并释放 MediaPlayer 资源 */
    private fun stopAlarm() {
        try {
            mAlarmPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Throwable) {
        } finally { mAlarmPlayer = null }
    }

    /**
     * 播放拍照“咔嚓”快门音效（跟随系统媒体音量）：
     * 优先 MediaPlayer 播放系统 camera_click 音效（USAGE_MEDIA → 音量由媒体音量控制）；
     * 系统无该音效文件时回退 ToneGenerator(STREAM_MUSIC) 短音。
     */
    private fun playShutter() {
        try {
            var mp = mShutterPlayer
            if (mp == null && !mShutterPlayerFailed) {
                for (path in SHUTTER_SOUND_PATHS) {
                    if (!File(path).canRead()) continue
                    mp = try {
                        MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                    .build()
                            )
                            setDataSource(path)
                            prepare()
                        }
                    } catch (t: Throwable) {
                        Logger.e(TAG, "shutter sound load failed: $path", t)
                        null
                    }
                    if (mp != null) break
                }
                if (mp != null) mShutterPlayer = mp else mShutterPlayerFailed = true
            }
            if (mp != null) {
                mp.seekTo(0)
                mp.start()
                return
            }
            // 兜底：系统音效文件不存在 → 短促提示音（同样走媒体音量通道）
            val tone = mShutterTone ?: ToneGenerator(AudioManager.STREAM_MUSIC, 80).also {
                mShutterTone = it
            }
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
        } catch (t: Throwable) {
            mShutterPlayerFailed = true
            Logger.e(TAG, "playShutter failed", t)
        }
    }

    /**
     * 下发画面调节参数到 native 管线（对齐鸿蒙 PictureSheet）：
     * 增强模式开关 + 亮度/对比度/饱和度/锐度四参数 + 识别框显示开关。
     * 参数为全局静态（atomic store），调用开销极小，可随拖动实时下发。
     */
    private fun applyPictureSettings() {
        try {
            UVCCamera.setEnhanceEnabled(mPicEnhanceMode == 1)
            UVCCamera.setPictureParams(mPicBrightness, mPicContrast, mPicSaturation, mPicSharpness)
            UVCCamera.setDrawBoxes(mDrawBoxesEnabled)
            // ★ 曲面纠正（USB 广角/环视畸变矫正）
            UVCCamera.setFisheyeEnabled(mFisheyeEnabled)
            UVCCamera.setFisheyeStrength(mFisheyeStrength)
            // ★ 物体距离估算（识别框 + 拍照/录像成片叠加）
            UVCCamera.setDistanceEnabled(mDistanceEnabled)
            UVCCamera.setCameraFov(mDistFovDeg)
            // ★ 去水增强（水下自适应去色偏/去雾化，提升识别）
            UVCCamera.setWaterRemoveEnabled(mWaterRemoveEnabled)
            UVCCamera.setWaterRemoveLevel(mWaterRemoveLevel)
        } catch (t: Throwable) {
            Logger.e(TAG, "applyPictureSettings failed", t)
        }
        // 手机源识别框同步开关（识别/报警照常运行，仅隐藏框与文字绘制）
        mPhoneOverlay?.recognizeEnabled = mRecognizeEnabled && mDrawBoxesEnabled
        // ★ 「画面」胶囊简要提示增强 / 曲面纠正开关状态
        updatePictureChipStatus()
    }

    /**
     * 画面调节弹窗（对齐鸿蒙 PictureSheet）：
     * 增强模式（关/标准）+ 识别框显示 + 亮度/锐度/对比度/饱和度四滑条 + 水下推荐值。
     * 拖动实时生效，松手/点击即时持久化，关闭弹窗不丢失。
     */
    private fun showPictureSettingsDialog() {
        val ctx = context ?: return
        if (!isViewAlive()) return

        val view = LayoutInflater.from(ctx)
            .inflate(R.layout.dialog_picture_settings, null)
        val enhanceOffBtn = view.findViewById<TextView>(R.id.picEnhanceOffBtn)
        val enhanceStdBtn = view.findViewById<TextView>(R.id.picEnhanceStdBtn)
        val boxesOnBtn   = view.findViewById<TextView>(R.id.picBoxesOnBtn)
        val boxesOffBtn  = view.findViewById<TextView>(R.id.picBoxesOffBtn)
        val brightnessTv = view.findViewById<TextView>(R.id.picBrightnessTv)
        val sharpnessTv  = view.findViewById<TextView>(R.id.picSharpnessTv)
        val contrastTv   = view.findViewById<TextView>(R.id.picContrastTv)
        val saturationTv = view.findViewById<TextView>(R.id.picSaturationTv)
        val brightnessSb = view.findViewById<IndicatorSeekBar>(R.id.picBrightnessSb)
        val sharpnessSb  = view.findViewById<IndicatorSeekBar>(R.id.picSharpnessSb)
        val contrastSb   = view.findViewById<IndicatorSeekBar>(R.id.picContrastSb)
        val saturationSb = view.findViewById<IndicatorSeekBar>(R.id.picSaturationSb)
        val fisheyeOnBtn = view.findViewById<TextView>(R.id.picFisheyeOnBtn)
        val fisheyeOffBtn= view.findViewById<TextView>(R.id.picFisheyeOffBtn)
        val fisheyeTv    = view.findViewById<TextView>(R.id.picFisheyeTv)
        val fisheyeSb    = view.findViewById<IndicatorSeekBar>(R.id.picFisheyeSb)
        val distOnBtn    = view.findViewById<TextView>(R.id.picDistOnBtn)
        val distOffBtn   = view.findViewById<TextView>(R.id.picDistOffBtn)
        val waterOnBtn   = view.findViewById<TextView>(R.id.picWaterOnBtn)
        val waterOffBtn  = view.findViewById<TextView>(R.id.picWaterOffBtn)
        val waterLv0Btn  = view.findViewById<TextView>(R.id.picWaterLv0Btn)
        val waterLv1Btn  = view.findViewById<TextView>(R.id.picWaterLv1Btn)
        val waterLv2Btn  = view.findViewById<TextView>(R.id.picWaterLv2Btn)
        val waterLv3Btn  = view.findViewById<TextView>(R.id.picWaterLv3Btn)
        val fovTv        = view.findViewById<TextView>(R.id.picFovTv)
        val fovSb        = view.findViewById<IndicatorSeekBar>(R.id.picFovSb)
        val recommendBtn = view.findViewById<TextView>(R.id.picRecommendBtn)
        val doneBtn      = view.findViewById<TextView>(R.id.picDoneBtn)
        // ★ Tab 分类：增强 / 色彩 / 镜头 / 识别，一次只显示一个分组，避免面板过长
        val tabEnhanceBtn   = view.findViewById<TextView>(R.id.picTabEnhanceBtn)
        val tabColorBtn     = view.findViewById<TextView>(R.id.picTabColorBtn)
        val tabLensBtn      = view.findViewById<TextView>(R.id.picTabLensBtn)
        val tabRecognizeBtn = view.findViewById<TextView>(R.id.picTabRecognizeBtn)
        val tabEnhance      = view.findViewById<View>(R.id.picTabEnhance)
        val tabColor        = view.findViewById<View>(R.id.picTabColor)
        val tabLens         = view.findViewById<View>(R.id.picTabLens)
        val tabRecognize    = view.findViewById<View>(R.id.picTabRecognize)
        val scrollView      = view.findViewById<View>(R.id.picScrollView)

        val dialog = android.app.Dialog(ctx)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            val w = (resources.displayMetrics.widthPixels * 0.90f).toInt()
            setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.55f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        view.clipToOutline = true

        fun fmtSigned(v: Int) = if (v > 0) "+$v" else "$v"
        fun syncModeUI() {
            enhanceOffBtn.isSelected = mPicEnhanceMode == 0
            enhanceStdBtn.isSelected = mPicEnhanceMode == 1
        }
        fun syncBoxesUI() {
            boxesOnBtn.isSelected = mDrawBoxesEnabled
            boxesOffBtn.isSelected = !mDrawBoxesEnabled
        }
        fun syncFisheyeUI() {
            fisheyeOnBtn.isSelected = mFisheyeEnabled
            fisheyeOffBtn.isSelected = !mFisheyeEnabled
        }
        fun syncDistUI() {
            distOnBtn.isSelected = mDistanceEnabled
            distOffBtn.isSelected = !mDistanceEnabled
        }
        fun syncWaterUI() {
            waterOnBtn.isSelected = mWaterRemoveEnabled
            waterOffBtn.isSelected = !mWaterRemoveEnabled
            waterLv0Btn.isSelected = mWaterRemoveLevel == 0
            waterLv1Btn.isSelected = mWaterRemoveLevel == 1
            waterLv2Btn.isSelected = mWaterRemoveLevel == 2
            waterLv3Btn.isSelected = mWaterRemoveLevel == 3
        }
        fun syncValueUI() {
            brightnessTv.text = fmtSigned(mPicBrightness)
            sharpnessTv.text = "$mPicSharpness"
            contrastTv.text = fmtSigned(mPicContrast)
            saturationTv.text = fmtSigned(mPicSaturation)
            fisheyeTv.text = "${(mFisheyeStrength * 100f + 0.5f).toInt()}%"
            fovTv.text = "${mDistFovDeg.toInt()}°"
        }
        fun persist() {
            settingsPrefs.edit()
                .putInt(KEY_PIC_ENHANCE_MODE, mPicEnhanceMode)
                .putInt(KEY_PIC_BRIGHTNESS, mPicBrightness)
                .putInt(KEY_PIC_CONTRAST, mPicContrast)
                .putInt(KEY_PIC_SATURATION, mPicSaturation)
                .putInt(KEY_PIC_SHARPNESS, mPicSharpness)
                .putBoolean(KEY_PIC_DRAW_BOXES, mDrawBoxesEnabled)
                .putBoolean(KEY_FISHEYE_ENABLED, mFisheyeEnabled)
                .putFloat(KEY_FISHEYE_STRENGTH, mFisheyeStrength)
                .putBoolean(KEY_DIST_ENABLED, mDistanceEnabled)
                .putFloat(KEY_DIST_FOV, mDistFovDeg)
                .putBoolean(KEY_WATER_REMOVE_ENABLED, mWaterRemoveEnabled)
                .putInt(KEY_WATER_REMOVE_LEVEL, mWaterRemoveLevel)
                .apply()
        }

        enhanceOffBtn.setOnClickListener {
            mPicEnhanceMode = 0; syncModeUI(); applyPictureSettings(); persist()
        }
        enhanceStdBtn.setOnClickListener {
            mPicEnhanceMode = 1; syncModeUI(); applyPictureSettings(); persist()
        }
        boxesOnBtn.setOnClickListener {
            mDrawBoxesEnabled = true; syncBoxesUI(); applyPictureSettings(); persist()
        }
        boxesOffBtn.setOnClickListener {
            mDrawBoxesEnabled = false; syncBoxesUI(); applyPictureSettings(); persist()
        }
        fisheyeOnBtn.setOnClickListener {
            mFisheyeEnabled = true; syncFisheyeUI(); applyPictureSettings(); persist()
        }
        fisheyeOffBtn.setOnClickListener {
            mFisheyeEnabled = false; syncFisheyeUI(); applyPictureSettings(); persist()
        }
        distOnBtn.setOnClickListener {
            mDistanceEnabled = true; syncDistUI(); applyPictureSettings(); persist()
        }
        distOffBtn.setOnClickListener {
            mDistanceEnabled = false; syncDistUI(); applyPictureSettings(); persist()
        }
        waterOnBtn.setOnClickListener {
            mWaterRemoveEnabled = true; syncWaterUI(); applyPictureSettings(); persist()
        }
        waterOffBtn.setOnClickListener {
            mWaterRemoveEnabled = false; syncWaterUI(); applyPictureSettings(); persist()
        }
        // ★ 去水强度档位：0柔和/1标准/2强/3极致，点击即生效
        listOf(waterLv0Btn to 0, waterLv1Btn to 1, waterLv2Btn to 2, waterLv3Btn to 3).forEach { (btn, lv) ->
            btn.setOnClickListener {
                mWaterRemoveLevel = lv; syncWaterUI(); applyPictureSettings(); persist()
            }
        }

        // 滑条初始化：先设定进度再绑定监听，避免初始回调触发多余下发
        brightnessSb.setProgress((mPicBrightness + 50).toFloat())
        sharpnessSb.setProgress(mPicSharpness.toFloat())
        contrastSb.setProgress((mPicContrast + 50).toFloat())
        saturationSb.setProgress((mPicSaturation + 50).toFloat())
        fisheyeSb.setProgress((mFisheyeStrength * 100f).toInt().coerceIn(0, 100).toFloat())
        fovSb.setProgress(mDistFovDeg.toInt().coerceIn(60, 170).toFloat())

        /**
         * 绑定一条参数滑条：offset=true 时 0..100 映射到 -50..+50（避免负数 min）。
         * 拖动实时生效，松手持久化。
         */
        fun bindSeek(sb: IndicatorSeekBar, offset: Boolean, apply: (Int) -> Unit) {
            sb.setOnSeekChangeListener(object : OnSeekChangeListener {
                override fun onSeeking(seekParams: SeekParams) {
                    val v = if (offset) seekParams.progress - 50 else seekParams.progress
                    apply(v)
                    syncValueUI()
                    applyPictureSettings()
                }
                override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
                override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) { persist() }
            })
        }
        bindSeek(brightnessSb, true)  { mPicBrightness = it }
        bindSeek(sharpnessSb, false)  { mPicSharpness = it }
        bindSeek(contrastSb, true)    { mPicContrast = it }
        bindSeek(saturationSb, true)  { mPicSaturation = it }

        // ★ 曲面纠正强度：0..100 → 0..1，拖动实时生效（只对 USB 源生效）
        fisheyeSb.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                mFisheyeStrength = seekParams.progress.coerceIn(0, 100) / 100f
                syncValueUI()
                applyPictureSettings()
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) { persist() }
        })
        // ★ 镜头视场角 FOV：60..170 度，拖动实时生效
        fovSb.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                mDistFovDeg = seekParams.progress.coerceIn(60, 170).toFloat()
                syncValueUI()
                applyPictureSettings()
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) { persist() }
        })

        recommendBtn.setOnClickListener {
            mPicBrightness = PIC_REC_BRIGHTNESS
            mPicSharpness = PIC_REC_SHARPNESS
            mPicContrast = PIC_REC_CONTRAST
            mPicSaturation = PIC_REC_SATURATION
            brightnessSb.setProgress((PIC_REC_BRIGHTNESS + 50).toFloat())
            sharpnessSb.setProgress(PIC_REC_SHARPNESS.toFloat())
            contrastSb.setProgress((PIC_REC_CONTRAST + 50).toFloat())
            saturationSb.setProgress((PIC_REC_SATURATION + 50).toFloat())
            syncValueUI()
            applyPictureSettings()
            persist()
            showTip("已应用水下推荐值")
        }

        /**
         * Tab 切换：0=增强 1=色彩 2=镜头 3=识别。
         * 控件全部保留在视图树中（仅切换可见性），各 tab 的开关/滑条状态不受切换影响。
         */
        fun switchTab(tab: Int) {
            tabEnhanceBtn.isSelected   = tab == 0
            tabColorBtn.isSelected     = tab == 1
            tabLensBtn.isSelected      = tab == 2
            tabRecognizeBtn.isSelected = tab == 3
            tabEnhance.visibility   = if (tab == 0) View.VISIBLE else View.GONE
            tabColor.visibility     = if (tab == 1) View.VISIBLE else View.GONE
            tabLens.visibility      = if (tab == 2) View.VISIBLE else View.GONE
            tabRecognize.visibility = if (tab == 3) View.VISIBLE else View.GONE
            scrollView.scrollTo(0, 0)
        }
        tabEnhanceBtn.setOnClickListener { switchTab(0) }
        tabColorBtn.setOnClickListener   { switchTab(1) }
        tabLensBtn.setOnClickListener    { switchTab(2) }
        tabRecognizeBtn.setOnClickListener { switchTab(3) }

        doneBtn.setOnClickListener { dialog.dismiss() }

        syncModeUI()
        syncBoxesUI()
        syncFisheyeUI()
        syncDistUI()
        syncWaterUI()
        syncValueUI()
        switchTab(0)
        dialog.show()
    }

    /**
     * 打开“识别设置”弹窗：模型选择、输入尺寸、置信度阈值、跟踪类别多选。
     * 所有修改即时生效并持久化到本地。
     */
    private fun showRecognizeSettingsDialog() {
        val ctx = context ?: return
        if (!isViewAlive()) return

        val view = LayoutInflater.from(ctx)
            .inflate(R.layout.dialog_recognize_settings, null)

        val grid            = view.findViewById<GridLayout>(R.id.classGrid)
        val seekBar         = view.findViewById<IndicatorSeekBar>(R.id.confidenceSeekBar)
        val valueTv         = view.findViewById<TextView>(R.id.confidenceValueTv)
        val currentModelTv  = view.findViewById<TextView>(R.id.currentModelTv)
        val switchModelBtn  = view.findViewById<TextView>(R.id.switchModelBtn)
        val currentSizeTv   = view.findViewById<TextView>(R.id.currentSizeTv)
        val switchSizeBtn   = view.findViewById<TextView>(R.id.switchSizeBtn)
        val selectAllBtn    = view.findViewById<TextView>(R.id.selectAllBtn)
        val clearAllBtn     = view.findViewById<TextView>(R.id.clearAllBtn)
        val dialogCancelBtn = view.findViewById<TextView>(R.id.dialogCancelBtn)
        val dialogConfirmBtn= view.findViewById<TextView>(R.id.dialogConfirmBtn)

        val dialog = android.app.Dialog(ctx)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)

        dialog.window?.apply {
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            )
            val w = (resources.displayMetrics.widthPixels * 0.90f).toInt()
            setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.55f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        view.clipToOutline = true
        currentSizeTv?.text = mInputSize.toString()

        fun rebuildClassGrid() {
            val classes = ALL_RECOGNIZE_CLASSES
            // ★ 类名以保存值为准：没有保存值/保存值失效时默认一个都不勾选。
            //   类别列表若只是兜底 4 个 COCO 类（assets 读取失败），不回写设置，避免覆盖已保存选择。
            val classesReliable = !mClassListIsFallback && classes.isNotEmpty()
            mSelectedClasses.clear()
            mSelectedClasses.addAll(resolveSelectedClasses(currentModelName(), classes))
            if (classesReliable) saveSelectedClasses()
            grid.removeAllViews()
            grid.columnCount = 2

            val density = resources.displayMetrics.density
            val margin = (4 * density).toInt()
            val padH = (16 * density).toInt()
            val padV = (0 * density).toInt()
            val minH = (42 * density).toInt()

            // 选中：青色文字 + 暗青底描边（大面积多选不刺眼）；未选：浅灰文字 + 深灰底
            val chipTextColors = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(
                    Color.parseColor("#00E5FF"),
                    Color.parseColor("#E8EAED")
                )
            )

            for (className in classes) {
                val cb = CheckBox(ctx).apply {
                    text = className
                    textSize = 14f
                    buttonDrawable = null
                    gravity = Gravity.CENTER
                    setTextColor(chipTextColors)
                    isChecked = mSelectedClasses.contains(className)
                    minHeight = minH
                    setPadding(padH, padV, padH, padV)
                    setBackgroundResource(R.drawable.bg_class_chip)
                    layoutParams = GridLayout.LayoutParams().apply {
                        width = 0
                        columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                        setMargins(margin, margin, margin, margin)
                    }
                }
                // ★ 对齐鸿蒙：勾选变化立即写入设置（弹窗关闭/取消都不丢；兜底类别列表不回写）
                cb.setOnCheckedChangeListener { _, checked ->
                    if (checked) mSelectedClasses.add(className)
                    else mSelectedClasses.remove(className)
                    if (classesReliable) saveSelectedClasses()
                }
                grid.addView(cb)
            }
            grid.requestLayout()
        }

        // ★ 以本地设置为准（与 HUD 同源）：避免 native 尚未加载模型时显示旧默认名 yolov26n_320
        val currentModel = currentModelName()
        currentModelTv.text = currentModel
        rebuildClassGrid()

        switchModelBtn?.setOnClickListener {
            showModelPickerDialog(currentModelTv) {
                rebuildClassGrid()
                currentSizeTv?.text = mInputSize.toString()
            }
        }

        // ★ 输入尺寸（320 / 640）只改变推理输入分辨率，模型本身不换：
        //   内置模型均为 640 训练，320 仅降低分辨率（更快、精度略低），属于可选性能档
        switchSizeBtn?.setOnClickListener {
            val sizes = arrayOf("320", "640")
            val idx = sizes.indexOf(mInputSize.toString())
            MaterialDialog(ctx).show {
                title(text = "选择输入尺寸")
                listItemsSingleChoice(items = sizes.toList(), initialSelection = idx) { _, index, _ ->
                    val newSize = sizes[index].toInt()
                    if (newSize == mInputSize) return@listItemsSingleChoice
                    applyInputSize(newSize, currentSizeTv)
                }
            }
        }

        selectAllBtn?.setOnClickListener {
            for (i in 0 until grid.childCount) {
                (grid.getChildAt(i) as? CheckBox)?.isChecked = true
            }
        }

        clearAllBtn?.setOnClickListener {
            for (i in 0 until grid.childCount) {
                (grid.getChildAt(i) as? CheckBox)?.isChecked = false
            }
        }

        val initProgress = (mRecognizeConfidence * 100).toInt().coerceIn(3, 95).toFloat()
        seekBar.setProgress(initProgress)
        // 上方已有“置信度阈值”小标题，大字只展示数值
        valueTv.text = String.format("%d%%", initProgress.toInt())

        seekBar.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                valueTv.text = String.format("%d%%", seekParams.progress)
                // ★ 对齐鸿蒙：拖动实时生效并下发 native（不等“确定”才应用）
                mRecognizeConfidence = seekParams.progress / 100f
                UVCCamera.setRecognizeConfidence(mRecognizeConfidence)
                (getCurrentCamera() as? CameraUVC)?.setRecognizeConfidence(mRecognizeConfidence)
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) {
                // ★ 松手立即持久化，重启不丢
                saveRecognizeConfidence()
            }
        })

        dialogCancelBtn?.setOnClickListener { dialog.dismiss() }

        dialogConfirmBtn?.setOnClickListener {
            // ★ 弹窗内改动已实时保存；此处同步最终值并做一次性兜底（幂等）
            mSelectedClasses.clear()
            for (i in 0 until grid.childCount) {
                val cb = grid.getChildAt(i) as CheckBox
                if (cb.isChecked) mSelectedClasses.add(cb.text.toString())
            }
            // 类别列表为兜底项时（assets 读取失败）不回写，避免覆盖已保存选择
            if (!mClassListIsFallback) saveSelectedClasses()
            mRecognizeConfidence = seekBar.progress / 100f
            saveRecognizeConfidence()
            UVCCamera.setRecognizeConfidence(mRecognizeConfidence)
            (getCurrentCamera() as? CameraUVC)?.setRecognizeConfidence(mRecognizeConfidence)

            showTip(
                if (mSelectedClasses.isEmpty()) "已清空类别，识别不会触发报警"
                else "已选 ${mSelectedClasses.size} 类，置信度 ${seekBar.progress}%",
                isError = mSelectedClasses.isEmpty()
            )
            dialog.dismiss()
        }

        dialog.show()
    }

    /**
     * 切换 YOLO 推理输入尺寸（320 / 640）：沿用当前模型，仅改预处理分辨率并重新加载，
     * 成功后持久化；失败回滚到原尺寸与原模型。
     *
     * @param newSize 目标输入尺寸
     * @param currentSizeTv 弹窗中展示当前尺寸的 TextView
     */
    private fun applyInputSize(newSize: Int, currentSizeTv: TextView?) {
        val modelName = currentModelName()
        val oldSize = mInputSize
        showTip("正在切换到 ${newSize} 输入 …", durationMs = 6000L)

        Thread {
            val ok = try {
                UVCCamera.setInputSize(newSize)
                UVCCamera.initYolo(modelName)
            } catch (t: Throwable) { Logger.e(TAG, "applyInputSize failed", t); false }

            mMainHandler.post {
                if (!isAdded || isDetached) return@post
                if (!ok) {
                    // ★ 失败回滚：恢复原尺寸并用当前模型重新加载，避免留下半套状态
                    try {
                        UVCCamera.setInputSize(oldSize)
                        UVCCamera.initYolo(modelName)
                    } catch (_: Throwable) {}
                    showTip("切换输入尺寸失败，已恢复 ${oldSize}", isError = true, durationMs = 4000L)
                    return@post
                }
                mInputSize = newSize
                mLoadedModelName = modelName
                settingsPrefs.edit()
                    .putInt(KEY_INPUT_SIZE, newSize)
                    .putString(KEY_CURRENT_MODEL, modelName)
                    .apply()
                currentSizeTv?.text = newSize.toString()
                try { UVCCamera.clearDetections() } catch (_: Throwable) {}
                updateAllButtonUI()
                showTip("输入尺寸已切换为 ${newSize}", durationMs = 3000L)
            }
        }.start()
    }

    /**
     * 弹出模型选择列表（扫描 assets 下内置模型）。
     *
     * @param currentModelTv 用于回显当前模型名称的 TextView
     * @param onSwitched 切换成功后的回调（刷新类别列表等）
     */
    private fun showModelPickerDialog(currentModelTv: TextView, onSwitched: (() -> Unit)? = null) {
        val ctx = context ?: return
        val models = try { UVCCamera.listModels() } catch (_: Throwable) { emptyArray() }
        if (models.isEmpty()) {
            showTip("assets/ 下未发现任何模型", isError = true)
            return
        }
        // ★ 与 HUD/设置同源：用本地设置匹配当前模型；未命中时 selectedIndex = -1（不选中任何项）。
        //   旧代码取 native getCurrentModel()（未加载时为不存在的 yolov26n_320），
        //   再 coerceAtLeast(0) 会把列表第一项 fishn_640 错误地标成当前模型。
        val currentName = currentModelName()
        val selectedIndex = models.indexOf(currentName)

        MaterialDialog(ctx).show {
            title(text = "选择识别模型")
            listItemsSingleChoice(items = models.toList(), initialSelection = selectedIndex) { _, index, _ ->
                val chosen = models[index]
                if (chosen == currentName) return@listItemsSingleChoice
                switchModel(chosen, currentModelTv, onSwitched)
            }
        }
    }

    /**
     * 切换 YOLO 模型：重新 initYolo、推断输入尺寸并刷新类别/置信度等状态。
     *
     * @param modelName 模型文件名（不含扩展名）
     * @param currentModelTv 当前模型文案控件
     * @param onSwitched 切换完成回调
     */
    private fun switchModel(modelName: String, currentModelTv: TextView, onSwitched: (() -> Unit)? = null) {
        val inferredSize = resolveInputSize(modelName)
        val oldModel = currentModelName()
        val oldSize = mInputSize
        try { UVCCamera.setInputSize(inferredSize) } catch (_: Throwable) {}
        mInputSize = inferredSize

        showTip("正在切换到模型 $modelName …", durationMs = 6000L)
        Thread {
            val ok = try { UVCCamera.initYolo(modelName) }
            catch (t: Throwable) { Logger.e(TAG, "switchModel failed", t); false }

            mMainHandler.post {
                if (!isAdded || isDetached) return@post
                if (!ok) {
                    // ★ 失败回滚：native 的 input size 与本地 mInputSize 均已被改成新模型的尺寸，
                    //   若不恢复，后续旧模型会按错误输入尺寸预处理（精度下降/识别异常）
                    mInputSize = oldSize
                    try {
                        UVCCamera.setInputSize(oldSize)
                        UVCCamera.initYolo(oldModel)
                    } catch (_: Throwable) {}
                    showTip("切换模型失败: $modelName", isError = true, durationMs = 3500L)
                    return@post
                }
                mLoadedModelName = modelName
                settingsPrefs.edit()
                    .putString(KEY_CURRENT_MODEL, modelName)
                    .putInt(KEY_INPUT_SIZE, mInputSize)
                    .apply()

                val newClasses = try { UVCCamera.getClassNames().toList() }
                catch (_: Throwable) { emptyList() }

                if (newClasses.isEmpty()) {
                    mSelectedClasses.clear()
                    showTip("模型 $modelName 无类别文件", isError = true, durationMs = 5000L)
                } else {
                    // ★ 统一解析：切换模型后恢复该模型已保存的选择；未保存/旧版脏空值默认全选
                    mSelectedClasses.clear()
                    mSelectedClasses.addAll(resolveSelectedClasses(modelName, newClasses))
                    saveSelectedClasses(modelName)
                }
                mRecognizeConfidence = settingsPrefs.getFloat(confKeyFor(modelName), 0.15f)
                try { UVCCamera.setRecognizeConfidence(mRecognizeConfidence) } catch (_: Throwable) {}
                currentModelTv.text = modelName
                try { UVCCamera.clearDetections() } catch (_: Throwable) {}
                updateAllButtonUI()
                onSwitched?.invoke()
                showTip("已切换到 $modelName", durationMs = 3000L)
            }
        }.start()
    }

    /**
     * 创建深色设置弹窗（与画面调节面板视觉一致）：
     * 90% 宽度、深色圆角面板、青色完成按钮，内容视图嵌入公共壳。
     *
     * @param title 弹窗标题
     * @param contentView 弹窗内容视图（dialog_* 布局 inflate 结果）
     * @return 已显示的 Dialog 实例
     */
    private fun showDarkSettingsDialog(title: String, contentView: View): android.app.Dialog? {
        val ctx = context ?: return null
        val shell = LayoutInflater.from(ctx).inflate(R.layout.dialog_settings_shell, null)
        shell.findViewById<TextView>(R.id.shellTitleTv).text = title
        shell.findViewById<FrameLayout>(R.id.shellContentContainer).addView(
            contentView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val dialog = android.app.Dialog(ctx)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(shell)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            val w = (resources.displayMetrics.widthPixels * 0.90f).toInt()
            setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.55f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        shell.clipToOutline = true
        shell.findViewById<TextView>(R.id.shellDoneBtn).setOnClickListener { dialog.dismiss() }
        dialog.show()
        return dialog
    }

    /** 打开“运动检测设置”弹窗（灵敏度阈值调节） */
    private fun showMotionSettingsDialog() {
        val ctx = context ?: return
        if (!isViewAlive()) return
        val view = LayoutInflater.from(ctx)
            .inflate(R.layout.dialog_motion_settings, null)
        val titleTv = view.findViewById<TextView>(R.id.dialogTitleTv)
        val seekBar = view.findViewById<IndicatorSeekBar>(R.id.motionSeekBar)
        val valueTv = view.findViewById<TextView>(R.id.motionValueTv)
        val hintTv  = view.findViewById<TextView>(R.id.hintTv)

        titleTv.text = "数值越低越灵敏（拖动实时生效）"
        hintTv.text = "1% ←        → 100%"
        seekBar.setMin(1f); seekBar.setMax(100f)

        val initProgress = (mMotionThreshold * 100).toInt().coerceIn(1, 100).toFloat()
        seekBar.setProgress(initProgress)
        valueTv.text = String.format("当前灵敏度: %d%%", initProgress.toInt())

        seekBar.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                valueTv.text = String.format("当前灵敏度: %d%%", seekParams.progress)
                val v = seekParams.progress / 100f
                mMotionThreshold = v
                UVCCamera.setMotionThreshold(v)
                (getCurrentCamera() as? CameraUVC)?.setMotionThreshold(v)
                if (isViewAlive()) {
                    mViewBinding.statusHudView.threshold = v
                }
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) {
                saveMotionThreshold()
                showTip(String.format("灵敏度已设为 %d%%", seekBar.progress))
            }
        })

        showDarkSettingsDialog("运动灵敏度", view)
    }

    /** 打开“自动记录时长”选择弹窗（触发后录多久） */
    private fun showAutoRecordDurationDialog() {
        val ctx = context ?: return
        if (!isViewAlive()) return
        val view = LayoutInflater.from(ctx)
            .inflate(R.layout.dialog_motion_settings, null)
        val titleTv = view.findViewById<TextView>(R.id.dialogTitleTv)
        val seekBar = view.findViewById<IndicatorSeekBar>(R.id.motionSeekBar)
        val valueTv = view.findViewById<TextView>(R.id.motionValueTv)
        val hintTv  = view.findViewById<TextView>(R.id.hintTv)

        titleTv.text = "数值越大记录时间越长"
        hintTv.text = "1 秒 ←      → 60 秒"
        seekBar.setMax(60f); seekBar.setMin(1f)

        val initSec = (mAutoRecordDurationMs / 1000L).toInt().coerceIn(1, 60).toFloat()
        seekBar.setProgress(initSec)
        valueTv.text = String.format("记录时长: %d 秒", initSec.toInt())

        seekBar.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                valueTv.text = String.format("记录时长: %d 秒", seekParams.progress)
                mAutoRecordDurationMs = seekParams.progress.toLong() * 1000L
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) {
                saveAutoRecordDuration()
                showTip("自动记录时长已设为 ${seekBar.progress} 秒")
            }
        })

        showDarkSettingsDialog("自动记录时长", view)
    }

    /**
     * 打开"水深模型参数"弹窗：浑浊度三档 + 摄像头重量滑条（实时生效并持久化）。
     * 参数作用于 native 入水→触底积分模型：越重下沉越快，浑水阻力大下沉越慢。
     */
    private fun showDepthSettingsDialog() {
        val ctx = context ?: return
        if (!isViewAlive()) return
        val view = LayoutInflater.from(ctx)
            .inflate(R.layout.dialog_depth_settings, null)
        val group = view.findViewById<RadioGroup>(R.id.turbidityGroup)
        val weightBar = view.findViewById<IndicatorSeekBar>(R.id.depthWeightSeekBar)
        val weightTv = view.findViewById<TextView>(R.id.depthWeightValueTv)

        // 回显当前浑浊度档位（0清澈/1微浑/2浑浊）
        when (mDepthTurbidity) {
            0 -> group.check(R.id.turbClearRb)
            2 -> group.check(R.id.turbMuddyRb)
            else -> group.check(R.id.turbSlightRb)
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            mDepthTurbidity = when (checkedId) {
                R.id.turbClearRb -> 0
                R.id.turbMuddyRb -> 2
                else -> 1
            }
            applyDepthParams()
        }

        weightBar.setMin(5f); weightBar.setMax(200f)
        val initG = mDepthWeightG.toInt().coerceIn(5, 200).toFloat()
        weightBar.setProgress(initG)
        weightTv.text = "摄像头重量: ${initG.toInt()} g"

        weightBar.setOnSeekChangeListener(object : OnSeekChangeListener {
            override fun onSeeking(seekParams: SeekParams) {
                mDepthWeightG = seekParams.progress.toFloat()
                weightTv.text = "摄像头重量: ${seekParams.progress} g"
                applyDepthParams()
            }
            override fun onStartTrackingTouch(seekBar: IndicatorSeekBar) {}
            override fun onStopTrackingTouch(seekBar: IndicatorSeekBar) {
                showTip("水深参数已更新：${seekBar.progress}g ${depthTurbidityLabel(mDepthTurbidity)}")
            }
        })

        showDarkSettingsDialog("水深模型参数", view)
    }

    /** 浑浊度档位显示文案 */
    private fun depthTurbidityLabel(t: Int): String = when (t) {
        0 -> "清澈"
        2 -> "浑浊"
        else -> "微浑"
    }

    /** 应用水深模型参数到 native 并持久化 */
    private fun applyDepthParams() {
        try { UVCCamera.setDepthParams(mDepthWeightG, mDepthTurbidity) } catch (_: Throwable) {}
        settingsPrefs.edit()
            .putFloat(KEY_DEPTH_WEIGHT_G, mDepthWeightG)
            .putInt(KEY_DEPTH_TURBIDITY, mDepthTurbidity)
            .apply()
    }

    /**
     * 从本地设置（SharedPreferences）恢复全部开关/参数/摄像头源/模型等状态。
     * 在 initData 阶段调用，保证重启后行为一致。
     */
    private fun loadAllSettings() {
        val model = resolveCurrentModel()

        mInputSize = resolveInputSize(model)
        settingsPrefs.edit().putInt(KEY_INPUT_SIZE, mInputSize).apply()
        try { UVCCamera.setInputSize(mInputSize) } catch (_: Throwable) {}
        Logger.i(TAG, "loadAllSettings: model=$model inputSize=$mInputSize")

        mSelectedClasses.clear()
        val saved = settingsPrefs.getString(classKeyFor(model), "") ?: ""
        if (saved.isNotEmpty()) {
            saved.split(",").forEach {
                val t = it.trim()
                if (t.isNotEmpty()) mSelectedClasses.add(t)
            }
        }

        mRecognizeConfidence = settingsPrefs.getFloat(confKeyFor(model), 0.15f)
        mMotionThreshold = settingsPrefs.getFloat(KEY_MOTION_THRESHOLD, 0.35f)
        if (mMotionThreshold in 0.001f..0.0999f) {
            mMotionThreshold *= 10f
            saveMotionThreshold()
        }

        mAutoRecordDurationMs = settingsPrefs.getLong(KEY_AUTO_RECORD_DURATION_MS, 10_000L)
        // ★ 水深模型参数：启动即同步到 native（开启水深前先就位）
        mDepthWeightG = settingsPrefs.getFloat(KEY_DEPTH_WEIGHT_G, 30f)
        mDepthTurbidity = settingsPrefs.getInt(KEY_DEPTH_TURBIDITY, 1)
        try { UVCCamera.setDepthParams(mDepthWeightG, mDepthTurbidity) } catch (_: Throwable) {}
        mRecognizeEnabled = settingsPrefs.getBoolean(KEY_RECOGNIZE_ENABLED, true)
        mMotionEnabled = settingsPrefs.getBoolean(KEY_MOTION_ENABLED, false)
        mDepthEnabled = settingsPrefs.getBoolean(KEY_DEPTH_ENABLED, false)
        mAutoRecordEnabled = settingsPrefs.getBoolean(KEY_AUTO_RECORD_ENABLED, false)
        // ★ 恢复画面调节参数（默认值对齐鸿蒙：增强关、四参数 0、识别框显示）
        mPicEnhanceMode = settingsPrefs.getInt(KEY_PIC_ENHANCE_MODE, 0)
        mPicBrightness = settingsPrefs.getInt(KEY_PIC_BRIGHTNESS, 0)
        mPicContrast = settingsPrefs.getInt(KEY_PIC_CONTRAST, 0)
        mPicSaturation = settingsPrefs.getInt(KEY_PIC_SATURATION, 0)
        mPicSharpness = settingsPrefs.getInt(KEY_PIC_SHARPNESS, 0)
        mDrawBoxesEnabled = settingsPrefs.getBoolean(KEY_PIC_DRAW_BOXES, true)
        // ★ 恢复曲面纠正与物体距离估算参数
        mFisheyeEnabled = settingsPrefs.getBoolean(KEY_FISHEYE_ENABLED, false)
        mFisheyeStrength = settingsPrefs.getFloat(KEY_FISHEYE_STRENGTH, 0.35f).coerceIn(0f, 1f)
        mDistanceEnabled = settingsPrefs.getBoolean(KEY_DIST_ENABLED, true)
        mDistFovDeg = settingsPrefs.getFloat(KEY_DIST_FOV, 120f).coerceIn(60f, 170f)
        mWaterRemoveEnabled = settingsPrefs.getBoolean(KEY_WATER_REMOVE_ENABLED, true)
        mWaterRemoveLevel = settingsPrefs.getInt(KEY_WATER_REMOVE_LEVEL, 1).coerceIn(0, 3)
        Logger.i(TAG, "loadAllSettings: fisheye=$mFisheyeEnabled strength=$mFisheyeStrength " +
            "zoomUsb=${settingsPrefs.getFloat(KEY_ZOOM_SCALE, 1f)} zoomPhone=${settingsPrefs.getFloat(KEY_PHONE_ZOOM_SCALE, 1f)}")
        applyPictureSettings()
        // ★ 恢复水平旋转索引（0..3 对应 0°/90°/180°/270°），与 routeCameraAction 的持久化配对；
        //   兼容任意脏数据：取模归一化到 0..3，保证画面与按钮文字一致
        mRateCnt = ((settingsPrefs.getInt(KEY_ROUTE_CNT, 0) % 4) + 4) % 4
        // ★ 恢复拍摄模式（截图/录像）：与 saveCaptureMode 配对，重启后中央按钮保持上次模式
        val savedMode = settingsPrefs.getString(
            KEY_CAPTURE_MODE, CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC.name
        )
        mCameraMode = if (savedMode == CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO.name) {
            CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO
        } else {
            CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC
        }

        // ★ 启动即把识别/运动/水深等全局开关统一下发 native（native 侧是全局静态量，
        //   不依赖相机是否已打开）。旧实现要等到 handleCameraOpened 才补发，相机打开前
        //   这些值在 native 侧仍是旧默认（置信度 0.4 / 运动阈值 0.05 等）。
        try {
            UVCCamera.setRecognizeEnabled(mRecognizeEnabled)
            UVCCamera.setRecognizeConfidence(mRecognizeConfidence)
            UVCCamera.setMotionThreshold(mMotionThreshold)
            UVCCamera.setMotionEnabled(mMotionEnabled)
            UVCCamera.setDepthMaxCm(mDepthMaxCm)
            UVCCamera.setDepthEnabled(mDepthEnabled)
        } catch (t: Throwable) {
            Logger.w(TAG, "push settings to native failed", t)
        }
    }

    /**
     * 解析某模型的已选类别集合：
     *   只取保存值（与该模型现有类目取交集，过滤掉旧版遗留的失效类名）；
     *   没有保存值 / 保存值为空 → 返回空集合（默认一个都不选，由用户自行勾选）。
     */
    private fun resolveSelectedClasses(modelName: String, classes: List<String>): Set<String> {
        if (classes.isEmpty()) return emptySet()
        val classKey = classKeyFor(modelName)
        val savedSet = (settingsPrefs.getString(classKey, "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return savedSet.intersect(classes.toSet())
    }

    /**
     * 持久化勾选的识别类别列表（逗号分隔）。
     * 同时写入/清除"主动清空"标记：空集合只在用户主动清空后才会被下次解析尊重。
     *
     * @param model 目标模型名，默认取当前设置的模型
     */
    private fun saveSelectedClasses(model: String = currentModelName()) {
        settingsPrefs.edit()
            .putString(classKeyFor(model), mSelectedClasses.joinToString(","))
            .putBoolean(classClearedKeyFor(model), mSelectedClasses.isEmpty())
            .apply()
    }

    /** 持久化运动检测阈值 */
    private fun saveMotionThreshold() {
        settingsPrefs.edit().putFloat(KEY_MOTION_THRESHOLD, mMotionThreshold).apply()
    }

    /** 持久化识别置信度阈值 */
    private fun saveRecognizeConfidence() {
        val model = resolveCurrentModel()
        settingsPrefs.edit().putFloat(confKeyFor(model), mRecognizeConfidence).apply()
    }

    /** 持久化自动录像时长（毫秒） */
    private fun saveAutoRecordDuration() {
        settingsPrefs.edit().putLong(KEY_AUTO_RECORD_DURATION_MS, mAutoRecordDurationMs).apply()
    }

    /**
     * 持久化布尔型开关状态。
     *
     * @param key 设置键
     * @param value 新状态
     */
    private fun saveSwitchState(key: String, value: Boolean) {
        settingsPrefs.edit().putBoolean(key, value).apply()
    }

    /**
     * 持久化拍摄模式（对齐鸿蒙“参数实时保存”）：
     * 仅落盘截图/录像两种可拍摄模式；水平/水深/录音为瞬态操作入口，不覆盖用户偏好。
     */
    private fun saveCaptureMode() {
        val mode = if (mCameraMode == CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO) {
            CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO
        } else {
            CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC
        }
        settingsPrefs.edit().putString(KEY_CAPTURE_MODE, mode.name).apply()
    }

    /** 绑定底部模式切换栏（拍照/水平/录像/水深/录音）的点击事件 */
    private fun switchLayoutClick() {
        // ★ "截图"tab 单击循环切换：第 1 次=截图模式，第 2 次=录像模式，如此循环；
        //   中央按钮文字随模式联动（截图/录像），识别开关状态不受影响
        mViewBinding.takePictureModeTv.setOnClickListener {
            mCameraMode = if (mCameraMode == CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC) {
                CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO
            } else {
                CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC
            }
            mViewBinding.captureBtn.setCaptureMode(mCameraMode)
            updateCameraModeSwitchUI()
            // ★ 实时保存拍摄模式（截图/录像循环切换）
            saveCaptureMode()
            showTip(
                if (mCameraMode == CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO) "录像模式"
                else "截图模式"
            )
        }
        mViewBinding.routeCameraBtn.setOnClickListener {
            mCameraMode = CaptureMediaView.CaptureMode.MODE_ROUTE_CAMERA
            mViewBinding.captureBtn.setCaptureMode(mCameraMode)
            routeCameraAction()
            updateCameraModeSwitchUI()
        }
        mViewBinding.recordVideoModeTv.setOnClickListener {
            mCameraMode = CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO
            mViewBinding.captureBtn.setCaptureMode(mCameraMode)
            toggleRecognize()
            updateCameraModeSwitchUI()
            // ★ 实时保存：点“识别”tab 同时把拍摄模式切到录像
            saveCaptureMode()
        }
        // ★ 长按「识别」按钮：打开识别设置
        mViewBinding.recordVideoModeTv.setOnLongClickListener {
            showRecognizeSettingsDialog()
            true
        }
        mViewBinding.mutilBtn.setOnClickListener {
            mCameraMode = CaptureMediaView.CaptureMode.MODE_MUTIL_CAMERA
            mViewBinding.captureBtn.setCaptureMode(mCameraMode)
            toggleDepth()
            updateCameraModeSwitchUI()
        }
        // ★ 长按「水深」按钮：打开水深模型参数设置（重量/浑浊度）
        mViewBinding.mutilBtn.setOnLongClickListener {
            showDepthSettingsDialog()
            true
        }
        mViewBinding.recordAudioModeTv.setOnClickListener {
            mCameraMode = CaptureMediaView.CaptureMode.MODE_CAPTURE_AUDIO
            mViewBinding.captureBtn.setCaptureMode(mCameraMode)
            toggleMotion()
            updateCameraModeSwitchUI()
        }
        mViewBinding.recordAudioModeTv.setOnLongClickListener {
            showMotionSettingsDialog()
            true
        }
        mViewBinding.lensFacingBtn1.setOnLongClickListener {
            showAutoRecordDurationDialog()
            true
        }
        updateCameraModeSwitchUI()
        showRecentMedia()
    }

    /** 创建相机预览控件（TextureView，自动保持宽高比） */
    override fun getCameraView(): IAspectRatio = AspectRatioTextureView(requireContext())
    /** 预览控件容器（Fragment 布局中的 cameraViewContainer） */
    override fun getCameraViewContainer(): ViewGroup = mViewBinding.cameraViewContainer

    /** 加载 Fragment 根布局（ViewBinding 绑定入口） */
    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        mViewBinding = FragmentDemoBinding.inflate(inflater, container, false)
        return mViewBinding.root
    }

    /** 预览画面居中显示 */
    override fun getGravity(): Int = Gravity.CENTER

    /**
     * 拍摄按钮点击分发：根据当前模式（拍照/录像/录音等）走对应流程。
     *
     * @param mode 当前拍摄模式
     */
    override fun onViewClick(mode: CaptureMediaView.CaptureMode?) {
        if (mSource != CameraSource.USB) {
            handlePhoneCapture(mode)
            return
        }
        if (!isCameraOpened()) {
            showTip(safeString(R.string.cameranotworked, "摄像头未连接"), isError = true); return
        }
        when (mode) {
            CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC -> captureImage()
            CaptureMediaView.CaptureMode.MODE_CAPTURE_AUDIO -> captureAudio()
            else -> captureVideo()
        }
    }

    /**
     * 手机源下的拍摄分发：拍照/录像走本地合成与连拍编码。
     *
     * @param mode 当前拍摄模式
     */
    private fun handlePhoneCapture(mode: CaptureMediaView.CaptureMode?) {
        if (mPhoneCamera?.isPreviewing != true) {
            showTip("预览未就绪", isError = true); return
        }
        // ★ 自动触发录像进行中（如运动/识别触发，此时中央按钮仍处于拍照态）：
        //   点中央按钮应当先停止录像，避免边录像边拍照产生混乱
        if (mPhoneBurstRunning) {
            stopPhoneBurst()
            return
        }
        when (mode) {
            CaptureMediaView.CaptureMode.MODE_CAPTURE_PIC -> takePhonePhoto()
            CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO -> {
                if (mPhoneBurstRunning) stopPhoneBurst()
                else {
                    // ★ 手动录像不限时：由用户再点中央按钮停止（对齐鸿蒙手动录制语义）；
                    //   自动触发录像（运动/识别）才套用“自动记录时长”上限
                    mPhoneBurstMaxMs = Long.MAX_VALUE
                    startPhoneBurst("手动录像")
                }
            }
            CaptureMediaView.CaptureMode.MODE_CAPTURE_AUDIO -> {
                showTip("暂不支持单独录音", isError = true)
            }
            else -> {}
        }
    }

    /**
     * 手机拍照：抓取预览帧 → 叠加识别框/时间水印 → 写入系统相册（MediaStore）。
     */
    private fun takePhonePhoto() {
        val tv = mPhonePreviewTv
        if (tv == null || !tv.isAvailable) {
            showTip("预览未就绪", isError = true); return
        }
        if (!isViewAlive()) return
        // ★ 拍照“咔嚓”快门音效（USB/手机源一致）
        playShutter()
        mTakePictureTipView.show("", 100)
        val bitmap = composePhonePhoto(tv)
        if (bitmap == null) {
            showTip("拍照失败", isError = true); return
        }

        val path = mPhoneCapture?.saveBitmapPublic(bitmap)
        // ★ 记录最新照片 Uri，供点缩略图时在系统图库中直达查看
        mLastMediaUri = path?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }

        mMainHandler.post {
            if (!isViewAlive()) return@post
            if (!bitmap.isRecycled) {
                mViewBinding.albumPreviewIv.canShowImageBorder = true
                mViewBinding.albumPreviewIv.setImageBitmap(bitmap)
            } else if (!path.isNullOrEmpty()) {
                showRecentMediaByPath(path)
            }
        }

        showTip(if (path.isNullOrEmpty()) "照片已保存（路径不可用）" else "照片已保存",
            isError = path.isNullOrEmpty())
    }

    /**
     * 手机录像（连拍模式）：周期性抓帧并编码为 MP4，结束时导出相册。
     *
     * @param reason 触发原因（手动/自动），用于日志
     */
    private fun startPhoneBurst(reason: String) {
        if (mPhoneBurstRunning) return
        val ctx = context ?: return
        val tv = mPhonePreviewTv ?: return
        if (!tv.isAvailable) return
        if (!isViewAlive()) return

        val rawW = tv.width
        val rawH = tv.height
        if (rawW <= 0 || rawH <= 0) {
            showTip("预览尺寸异常", isError = true); return
        }
        // ★ 编码分辨率限制长边 ≤1280（参考鸿蒙管线“按显示尺寸供帧”思路）：
        //   原实现全分辨率逐帧 NV12 转换 + 编码，低端机上追不上 10fps 采集节奏
        val maxSide = 1280
        val scale = if (maxOf(rawW, rawH) > maxSide) maxSide.toFloat() / maxOf(rawW, rawH) else 1f
        mPhoneEncW = ((rawW * scale).toInt() / 2) * 2
        mPhoneEncH = ((rawH * scale).toInt() / 2) * 2
        if (mPhoneEncW < 2 || mPhoneEncH < 2) {
            showTip("预览尺寸异常", isError = true); return
        }

        val tmp = File(ctx.cacheDir, "phone_burst_${System.currentTimeMillis()}.mp4")
        mPhoneMp4TmpPath = tmp.absolutePath

        val encoder = ImageSequenceToMp4Encoder(mPhoneEncW, mPhoneEncH, fps = 10, bitrate = 4_000_000)
        if (!encoder.start(tmp.absolutePath)) {
            showTip("视频编码器启动失败", isError = true)
            mPhoneMp4TmpPath = null
            return
        }
        mPhoneEncoder = encoder

        mPhoneBurstRunning = true
        mPhoneBurstCount = 0
        isCapturingVideoOrAudio = true

        // ★ 采集+编码全部放到独立 HandlerThread：主线程只保留 100ms 的轻量调度
        val worker = HandlerThread("PhoneBurst").apply { start() }
        mPhoneBurstThread = worker
        mPhoneBurstHandler = Handler(worker.looper)

        if (isViewAlive()) {
            mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.DOING)
            mViewBinding.modeSwitchLayout.visibility = View.GONE
            mViewBinding.albumPreviewIv.visibility = View.GONE
            mViewBinding.lensFacingBtn1.visibility = View.GONE
            mViewBinding.recTimerLayout.visibility = View.VISIBLE
        }
        startMediaTimer()
        showTip("$reason，录制中…", durationMs = 2000L)

        val startMs = System.currentTimeMillis()
        mPhoneBurstStartMs = startMs
        mPhoneBurstRunnable = object : Runnable {
            override fun run() {
                if (!mPhoneBurstRunning) return
                if (System.currentTimeMillis() - startMs >= mPhoneBurstMaxMs) {
                    stopPhoneBurst()
                    return
                }
                // ★ 上一帧仍在合成/编码时跳过本拍：原实现每 100ms 无条件入队，
                //   慢机上任务越积越多，成片帧数远少于录制时长且停止后长时间不落盘
                if (!mPhoneBurstBusy) {
                    mPhoneBurstBusy = true
                    // ★ 截图/叠加/缩放/NV12 全部在 burst 线程执行，主线程不再被卡顿
                    mPhoneBurstHandler?.post {
                        try {
                            if (!mPhoneBurstRunning) return@post
                            val t = mPhonePreviewTv
                            if (t != null && t.isAvailable) {
                                val bmp = composePhonePhoto(t)
                                if (bmp != null) {
                                    mPhoneEncoder?.encodeFrame(bmp)
                                    if (!bmp.isRecycled) bmp.recycle()
                                    mPhoneBurstCount++
                                }
                            }
                        } finally {
                            mPhoneBurstBusy = false
                        }
                    }
                    if (mPhoneBurstHandler == null) mPhoneBurstBusy = false
                }
                mMainHandler.postDelayed(this, 100L)
            }
        }
        mMainHandler.post(mPhoneBurstRunnable!!)
    }

    /** 停止手机连拍录像并收尾（编码器 flush → 导出相册） */
    private fun stopPhoneBurst() {
        if (!mPhoneBurstRunning) return
        mPhoneBurstRunning = false
        isCapturingVideoOrAudio = false

        mPhoneBurstRunnable?.let { mMainHandler.removeCallbacks(it) }
        mPhoneBurstRunnable = null

        val encoder = mPhoneEncoder
        mPhoneEncoder = null
        val worker = mPhoneBurstThread
        val workerHandler = mPhoneBurstHandler
        mPhoneBurstThread = null
        mPhoneBurstHandler = null

        if (isViewAlive()) {
            mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
            mViewBinding.modeSwitchLayout.visibility = View.VISIBLE
            mViewBinding.albumPreviewIv.visibility = View.VISIBLE
            mViewBinding.lensFacingBtn1.visibility = View.VISIBLE
            mViewBinding.recTimerLayout.visibility = View.GONE
        }
        stopMediaTimer()

        val tmp = mPhoneMp4TmpPath
        mPhoneMp4TmpPath = null
        val frameCount = mPhoneBurstCount
        mPhoneBurstBusy = false
        // ★ 真实录制秒数（PTS 已按真实时间写入，成片时长与它一致）
        val durationSec = ((System.currentTimeMillis() - mPhoneBurstStartMs) / 1000L)
            .coerceAtLeast(0L)

        // ★ 编码器收尾投到 burst 线程队列尾部（FIFO 保证所有 encodeFrame 已完成），
        //   主线程不再执行 flush/落库等耗时操作
        val finish: () -> Unit = {
            val ok = try { encoder?.stop() ?: false } catch (_: Throwable) { false }
            try { worker?.quitSafely() } catch (_: Throwable) {}
            Thread {
                val recorded = ok && tmp != null && frameCount > 0
                val finalPath = if (recorded) saveMp4ToGallery(tmp!!) else null
                if (!recorded) {
                    try { if (tmp != null) File(tmp).delete() } catch (_: Throwable) {}
                }
                mMainHandler.post {
                    if (recorded) {
                        if (!isAdded || isDetached) return@post
                        if (!finalPath.isNullOrEmpty()) {
                            showRecentMediaByPath(finalPath)
                            // ★ 记录最新视频 Uri，点缩略图可直接在系统图库打开该视频
                            mLastMediaUri = Uri.parse(finalPath)
                        } else {
                            showRecentMedia()
                        }
                        showTip(
                            if (finalPath.isNullOrEmpty()) "视频保存失败"
                            else "视频已保存（约 ${durationSec} 秒）",
                            isError = finalPath.isNullOrEmpty()
                        )
                    } else {
                        if (!isAdded || isDetached) return@post
                        showTip("录制失败，共 $frameCount 帧", isError = true)
                    }
                }
            }.start()
        }
        if (workerHandler != null) workerHandler.post(finish)
        else finish()
    }

    /**
     * 将临时 mp4 文件导出到系统相册（MediaStore）。
     *
     * @param srcPath 临时文件路径
     * @return 成功返回相册 content uri 字符串，失败返回 null
     */
    private fun saveMp4ToGallery(srcPath: String): String? {
        val ctx = context ?: return null
        return try {
            val src = File(srcPath)
            if (!src.exists() || src.length() == 0L) return null

            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME,
                    "VID_PHONE_${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/PhoneCamera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            try { src.delete() } catch (_: Throwable) {}
            uri.toString()
        } catch (e: Throwable) {
            Logger.e(TAG, "saveMp4ToGallery failed", e)
            null
        }
    }

    /**
     * 合成手机拍照成品：在原始帧上绘制识别框、类别/置信度与时间水印，并应用旋转。
     *
     * @param tv 手机预览 TextureView
     * @return 合成后的位图（失败返回 null）
     */
    private fun composePhonePhoto(tv: TextureView): Bitmap? {
        val raw = try { tv.bitmap } catch (_: Throwable) { null } ?: return null
        if (raw.isRecycled) return null

        val base = try {
            raw.copy(Bitmap.Config.ARGB_8888, true)
        } catch (_: Throwable) {
            null
        } ?: return null

        if (base.width <= 0 || base.height <= 0) return null

        val canvas0 = Canvas(base)
        val dets: FloatArray? = try {
            UVCCamera.getDetectionsDetailed()
        } catch (_: Throwable) { null }

        if (dets != null && dets.isNotEmpty()) {
            val detectW = PhoneCameraController.DETECT_W.toFloat().coerceAtLeast(1f)
            val detectH = PhoneCameraController.DETECT_H.toFloat().coerceAtLeast(1f)
            val sx = base.width.toFloat() / detectW
            val sy = base.height.toFloat() / detectH

            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 5f
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 30f
                typeface = Typeface.DEFAULT_BOLD
                setShadowLayer(3f, 0f, 0f, Color.BLACK)
            }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

            val classNames: Array<String> = try {
                UVCCamera.getClassNames() ?: emptyArray()
            } catch (_: Throwable) { emptyArray() }

            var i = 0
            val n = dets.size
            while (i + 6 < n) {
                val label = dets[i].toInt()
                val prob  = dets[i + 1]
                val x     = dets[i + 2] * sx
                val y     = dets[i + 3] * sy
                val w     = dets[i + 4] * sx
                val h     = dets[i + 5] * sy
                // ★ 第 7 个 float 为估算距离(cm)，>0 时拼入标签文字（与识别框/录像一致）
                val distCm = dets[i + 6].toInt()
                i += 7

                val color = Color.rgb(
                    (label * 50 + 50) % 255,
                    (label * 80 + 100) % 255,
                    (label * 120 + 150) % 255
                )
                boxPaint.color = color
                canvas0.drawRect(x, y, x + w, y + h, boxPaint)

                val name = classNames.getOrNull(label) ?: "类别$label"
                val text = if (distCm > 0) {
                    String.format(Locale.getDefault(), "%s %.0f%% %dcm", name, prob * 100f, distCm)
                } else {
                    String.format(Locale.getDefault(), "%s %.0f%%", name, prob * 100f)
                }
                val textW = textPaint.measureText(text)
                val textH = textPaint.textSize
                val labelTop = (y - textH - 10f).coerceAtLeast(0f)
                bgPaint.color = color
                canvas0.drawRect(x, labelTop, x + textW + 14f, labelTop + textH + 10f, bgPaint)
                canvas0.drawText(text, x + 7f, labelTop + textH + 2f, textPaint)
            }
        }

        val angle = (((mRateCnt % 4) + 4) % 4) * 90
        val rotated: Bitmap = if (angle == 0) {
            base
        } else {
            val matrix = android.graphics.Matrix().apply { postRotate(angle.toFloat()) }
            val out = try {
                Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, true)
            } catch (_: Throwable) {
                null
            }
            if (out == null || out === base) {
                base
            } else {
                try { base.recycle() } catch (_: Throwable) {}
                out
            }
        }

        val canvas = Canvas(rotated)
        val timeStr = formatNow()
        val timeSize = (rotated.width / 25f).coerceIn(28f, 72f)
        val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF00FF00.toInt()
            textSize = timeSize
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(5f, 0f, 0f, Color.BLACK)
        }
        val padding = timeSize * 0.6f
        val timeH = timePaint.textSize
        val timeX = padding
        val timeY = padding + timeH
        canvas.drawText(timeStr, timeX, timeY, timePaint)

        return rotated
    }

    /** 当前时间字符串（用于拍照水印，格式：yyyy年MM月dd日 HH:mm:ss） */
    private fun formatNow(): String {
        return SimpleDateFormat("yyyy年MM月dd日 HH:mm:ss", Locale.getDefault()).format(Date())
    }

    /** 录音：开始/停止麦克风录音并提示保存结果 */
    private fun captureAudio() {
        if (isCapturingVideoOrAudio) { captureAudioStop(); return }
        captureAudioStart(object : ICaptureCallBack {
            override fun onBegin() {
                isCapturingVideoOrAudio = true
                if (!isViewAlive()) return
                mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.DOING)
                mViewBinding.modeSwitchLayout.visibility = View.GONE
                mViewBinding.albumPreviewIv.visibility = View.GONE
                mViewBinding.lensFacingBtn1.visibility = View.GONE
                mViewBinding.recTimerLayout.visibility = View.VISIBLE
                startMediaTimer()
            }
            override fun onError(error: String?) {
                showTip(error ?: "录音异常", isError = true)
                isCapturingVideoOrAudio = false
                if (!isViewAlive()) return
                mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                stopMediaTimer()
            }
            override fun onComplete(path: String?) {
                isCapturingVideoOrAudio = false
                if (isViewAlive()) {
                    mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                    mViewBinding.modeSwitchLayout.visibility = View.VISIBLE
                    mViewBinding.albumPreviewIv.visibility = View.VISIBLE
                    mViewBinding.lensFacingBtn1.visibility = View.VISIBLE
                    mViewBinding.recTimerLayout.visibility = View.GONE
                }
                stopMediaTimer()
                showTip(if (path.isNullOrEmpty()) "录音失败" else "录音已保存", isError = path.isNullOrEmpty())
            }
        })
    }

    /** 录像：开始/停止录像（USB 走 Mp4Muxer，手机走连拍编码），并刷新录制计时 UI */
    private fun captureVideo() {
        if (isCapturingVideoOrAudio) { captureVideoStop(); return }
        captureVideoStart(object : ICaptureCallBack {
            override fun onBegin() {
                isCapturingVideoOrAudio = true
                if (!isViewAlive()) return
                mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.DOING)
                mViewBinding.modeSwitchLayout.visibility = View.GONE
                mViewBinding.albumPreviewIv.visibility = View.GONE
                mViewBinding.lensFacingBtn1.visibility = View.GONE
                mViewBinding.recTimerLayout.visibility = View.VISIBLE
                startMediaTimer()
            }
            override fun onError(error: String?) {
                showTip(error ?: "录像异常", isError = true)
                isCapturingVideoOrAudio = false
                if (!isViewAlive()) return
                mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                stopMediaTimer()
            }
            override fun onComplete(path: String?) {
                isCapturingVideoOrAudio = false
                if (isViewAlive()) {
                    mViewBinding.captureBtn.setCaptureVideoState(CaptureMediaView.CaptureVideoState.UNDO)
                    mViewBinding.modeSwitchLayout.visibility = View.VISIBLE
                    mViewBinding.albumPreviewIv.visibility = View.VISIBLE
                    mViewBinding.lensFacingBtn1.visibility = View.VISIBLE
                    mViewBinding.recTimerLayout.visibility = View.GONE
                }
                stopMediaTimer()
                mMainHandler.postDelayed({
                    if (isAdded && !isDetached) showRecentMedia()
                }, MEDIA_STORE_DELAY_MS)
                showTip(if (path.isNullOrEmpty()) "录像失败" else "录像已保存", isError = path.isNullOrEmpty())
            }
        })
    }

    /** 拍照：抓取一帧保存到相册，并刷新缩略图/提示 */
    private fun captureImage() {
        // ★ 拍照“咔嚓”快门音效（USB/手机源一致）
        playShutter()
        captureImage(object : ICaptureCallBack {
            override fun onBegin() {
                if (!isViewAlive()) return
                mTakePictureTipView.show("", 100)
                mViewBinding.albumPreviewIv.showImageLoadProgress()
                mViewBinding.albumPreviewIv.setNewImageFlag(true)
            }
            override fun onError(error: String?) {
                showTip(error ?: "拍照失败", isError = true)
                if (!isViewAlive()) return
                mViewBinding.albumPreviewIv.cancelAnimation()
                mViewBinding.albumPreviewIv.setNewImageFlag(false)
            }
            override fun onComplete(path: String?) {
                mMainHandler.postDelayed({
                    if (isAdded && !isDetached) showRecentMedia()
                }, MEDIA_STORE_DELAY_MS)
                if (!isViewAlive()) return
                mViewBinding.albumPreviewIv.setNewImageFlag(false)
                showTip(if (path.isNullOrEmpty()) "拍照失败" else "照片已保存", isError = path.isNullOrEmpty())
            }
        })
    }

    /** 销毁视图：注销监听/停止循环/关闭相机与定时器，避免泄漏 */
    override fun onDestroyView() {
        super.onDestroyView()
        unregisterMediaObserver()
        unregisterUsbAttachWatcher()
        stopUsbHotPlugPoll()
        stopDetectionLoop()
        stopPhoneRefreshLoop()
        closePhoneCamera()
        mPhoneRefreshHandler.removeCallbacksAndMessages(null)
        stopAlarm()
        try { mShutterPlayer?.release() } catch (_: Throwable) {}
        mShutterPlayer = null
        try { mShutterTone?.release() } catch (_: Throwable) {}
        mShutterTone = null
        mAutoRecordTimer?.cancel()
        mAutoRecordTimer = null
        mDetectHandler.removeCallbacksAndMessages(null)
        mMainHandler.removeCallbacksAndMessages(null)
        try { mDetectWorkerThread?.quitSafely() } catch (_: Throwable) {}
        mDetectWorkerThread = null
        mDetectWorkerHandler = null
    }

    /** 点击回调：带缩放动效地处理按钮点击（自动录像/相册入口） */
    override fun onClick(v: View?) {
        if (v == null) return
        clickAnimation(v, object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                when (v) {
                    mViewBinding.lensFacingBtn1 -> toggleAutoRecord()
                    mViewBinding.albumPreviewIv -> goToGalley()
                    else -> {}
                }
            }
        })
    }

    /**
     * 跳转系统图库。
     * ★ 实测（三星 Android 16）：系统相册对 video content Uri 不注册 ACTION_VIEW，
     *   直接 startActivity 会弹“打开方式”（视频播放器/QQ音乐）选择框。因此：
     *   照片 → 直接 ACTION_VIEW 打开；视频/失败 → 直接拉起系统相册 App 主界面
     *   （最新录像就在列表最前）；最后回退到图片集合列表。
     */
    private fun goToGalley() {
        val ctx = context ?: return
        val uri = mLastMediaUri
        val mime = try { uri?.let { ctx.contentResolver.getType(it) } } catch (_: Throwable) { null }
        // 1) 照片：直接交系统图库打开（主流图库均注册 image 视图）
        if (uri != null && mime != null && mime.startsWith("image")) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
                return
            } catch (_: Exception) {
            }
        }
        // 2) 视频（或照片打开失败）：直接拉起设备常见系统相册 App
        val galleryPkgs = arrayOf(
            "com.sec.android.gallery3d",  // 三星
            "com.huawei.gallery",         // 华为
            "com.miui.gallery",           // 小米
            "com.coloros.gallery3d",      // OPPO/一加
            "com.android.gallery3d"       // 原生
        )
        for (pkg in galleryPkgs) {
            try {
                val launch = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: continue
                ctx.startActivity(launch)
                return
            } catch (_: Exception) {
            }
        }
        // 3) 回退：通用视图 → 系统图库图片集合
        if (uri != null) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime ?: "image/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
                return
            } catch (_: Exception) {
            }
        }
        try {
            Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                .apply { ctx.startActivity(this) }
        } catch (e: Exception) {
            showTip("打开图库失败: ${e.localizedMessage}", isError = true)
        }
    }

    /**
     * 查询最近一张图片/一段视频作为缩略图（异步加载，避免卡主线程）。
     */
    private fun showRecentMedia() {
        lifecycleScope.launch(Dispatchers.IO) {
            context ?: return@launch
            if (!isFragmentAttached()) return@launch
            try {
                MediaUtils.findRecentMedia(requireContext())?.also { path ->
                    // ★ 同步记录最新媒体 Uri，供点缩略图时在系统图库直达查看
                    mLastMediaUri = Uri.parse(path)
                    val size = Utils.dp2px(requireContext(), 38F)
                    ImageLoaders.of(this@DemoFragment).loadAsBitmap(path, size, size,
                        object : ILoader.OnLoadedResultListener {
                            override fun onLoadedSuccess(bitmap: Bitmap?) {
                                lifecycleScope.launch(Dispatchers.Main) {
                                    if (!isViewAlive()) return@launch
                                    mViewBinding.albumPreviewIv.canShowImageBorder = true
                                    mViewBinding.albumPreviewIv.setImageBitmap(bitmap)
                                }
                            }
                            override fun onLoadedFailed(error: Exception?) {
                                lifecycleScope.launch(Dispatchers.Main) {
                                    if (!isViewAlive()) return@launch
                                    mViewBinding.albumPreviewIv.cancelAnimation()
                                }
                            }
                        })
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 按指定路径加载缩略图；路径为空时回退到 [showRecentMedia]。
     *
     * @param path 刚保存的媒体文件路径
     */
    private fun showRecentMediaByPath(path: String?) {
        if (path.isNullOrEmpty()) {
            showRecentMedia()
            return
        }
        // ★ 记录最新媒体 Uri，供点缩略图时在系统图库直达查看
        mLastMediaUri = Uri.parse(path)
        lifecycleScope.launch(Dispatchers.IO) {
            context ?: return@launch
            if (!isFragmentAttached()) return@launch
            try {
                val size = Utils.dp2px(requireContext(), 38F)
                ImageLoaders.of(this@DemoFragment).loadAsBitmap(path, size, size,
                    object : ILoader.OnLoadedResultListener {
                        override fun onLoadedSuccess(bitmap: Bitmap?) {
                            if (bitmap == null) return
                            lifecycleScope.launch(Dispatchers.Main) {
                                if (!isViewAlive()) return@launch
                                mViewBinding.albumPreviewIv.canShowImageBorder = true
                                mViewBinding.albumPreviewIv.setImageBitmap(bitmap)
                            }
                        }
                        override fun onLoadedFailed(error: Exception?) {
                            Logger.e(TAG, "showRecentMediaByPath failed: $path", error)
                        }
                    })
            } catch (e: Exception) {
                Logger.e(TAG, "showRecentMediaByPath error", e)
            }
        }
    }

    /** 刷新底部模式切换栏选中态（拍照/水平/录像/水深/录音） */
    private fun updateCameraModeSwitchUI() {
        if (!isViewAlive()) return
        mViewBinding.modeSwitchLayout.children.forEach { it ->
            val tabTv = it as TextView
            val isSelected = tabTv.id == mCameraModeTabMap[mCameraMode]
            tabTv.typeface = Typeface.defaultFromStyle(
                if (isSelected) Typeface.BOLD else Typeface.NORMAL
            )
            when (tabTv.id) {
                R.id.recordVideoModeTv -> updateRecognizeButtonUI()
                R.id.recordAudioModeTv -> updateMotionButtonUI()
                R.id.mutilBtn -> updateDepthButtonUI()
                R.id.takePictureModeTv -> {
                    // ★ "截图"tab 随循环态显示 截图/录像 文案（与中央按钮文字联动）
                    val vid = mCameraMode == CaptureMediaView.CaptureMode.MODE_CAPTURE_VIDEO
                    tabTv.text = if (vid) "录像" else "截图"
                    tabTv.setTextColor(
                        if (isSelected) 0xFFFFFFFF.toInt() else 0xFFD7DAE1.toInt()
                    )
                    updateButtonDot(tabTv, isSelected)
                }
                else -> {
                    tabTv.setTextColor(
                        if (isSelected) 0xFFFFFFFF.toInt() else 0xFFD7DAE1.toInt()
                    )
                    updateButtonDot(tabTv, isSelected)
                }
            }
        }
        mViewBinding.captureBtn.setCaptureViewTheme(CaptureMediaView.CaptureViewTheme.THEME_WHITE)
        mViewBinding.captureBtn.setCaptureMode(mCameraMode)
    }

    /**
     * 播放按钮点击缩放动效。
     *
     * @param v 目标控件
     * @param listener 动画结束回调
     */
    private fun clickAnimation(v: View, listener: Animator.AnimatorListener) {
        val sx = ObjectAnimator.ofFloat(v, "scaleX", 1.0f, 0.4f, 1.0f)
        val sy = ObjectAnimator.ofFloat(v, "scaleY", 1.0f, 0.4f, 1.0f)
        val al = ObjectAnimator.ofFloat(v, "alpha", 1.0f, 0.4f, 1.0f)
        val set = AnimatorSet()
        set.duration = 150
        set.addListener(listener)
        set.playTogether(sx, sy, al)
        set.start()
    }

    /** 启动录制计时器（每秒刷新 00:00 计时 UI） */
    private fun startMediaTimer() {
        val task = object : TimerTask() {
            override fun run() {
                mRecSeconds++
                if (mRecSeconds >= 60) { mRecSeconds = 0; mRecMinute++ }
                if (mRecMinute >= 60) {
                    mRecMinute = 0; mRecHours++
                    if (mRecHours >= 24) { mRecHours = 0; mRecMinute = 0; mRecSeconds = 0 }
                }
                mMainHandler.sendEmptyMessage(WHAT_START_TIMER)
            }
        }
        if (mRecTimer != null) stopMediaTimer()
        mRecTimer = Timer()
        mRecTimer?.schedule(task, 1000, 1000)
    }

    /** 停止录制计时器并重置计数 */
    private fun stopMediaTimer() {
        if (mRecTimer != null) { mRecTimer?.cancel(); mRecTimer = null }
        mRecHours = 0; mRecMinute = 0; mRecSeconds = 0
        mMainHandler.sendEmptyMessage(WHAT_STOP_TIMER)
    }

    /**
     * 格式化录制时长文本（分:秒 或 时:分:秒）。
     *
     * @param seconds 秒
     * @param minute 分
     * @param hour 时（可选）
     */
    private fun calculateTime(seconds: Int, minute: Int, hour: Int? = null): String {
        val sb = StringBuilder()
        if (hour != null) {
            if (hour < 10) sb.append("0")
            sb.append(hour); sb.append(":")
        }
        if (minute < 10) sb.append("0")
        sb.append(minute); sb.append(":")
        if (seconds < 10) sb.append("0")
        sb.append(seconds)
        return sb.toString()
    }

    companion object {
        private const val TAG = "DemoFragment"
        private const val WHAT_START_TIMER = 0x00
        private const val WHAT_STOP_TIMER = 0x01

        private const val KEY_MOTION_THRESHOLD = "motion_threshold"
        private const val KEY_AUTO_RECORD_DURATION_MS = "auto_record_duration_ms"
        private const val KEY_DEPTH_WEIGHT_G = "depth_weight_g"
        private const val KEY_DEPTH_TURBIDITY = "depth_turbidity"
        private const val KEY_RECOGNIZE_ENABLED = "recognize_enabled"
        private const val KEY_MOTION_ENABLED = "motion_enabled"
        private const val KEY_DEPTH_ENABLED = "depth_enabled"
        private const val KEY_AUTO_RECORD_ENABLED = "auto_record_enabled"
        private const val KEY_ZOOM_SCALE = "zoom_scale"
        // ★ 手机源独立变焦倍率（避免手机最高 10x 与 USB 上限 4x 互相污染）
        private const val KEY_PHONE_ZOOM_SCALE = "phone_zoom_scale"
        // ★ 画面调节（对齐鸿蒙 PictureSheet）
        private const val KEY_PIC_ENHANCE_MODE = "pic_enhance_mode"
        private const val KEY_PIC_BRIGHTNESS = "pic_brightness"
        private const val KEY_PIC_CONTRAST = "pic_contrast"
        private const val KEY_PIC_SATURATION = "pic_saturation"
        private const val KEY_PIC_SHARPNESS = "pic_sharpness"
        private const val KEY_PIC_DRAW_BOXES = "pic_draw_boxes"
        // ★ 曲面纠正（USB 广角/环视畸变矫正）
        private const val KEY_FISHEYE_ENABLED = "fisheye_enabled"
        private const val KEY_FISHEYE_STRENGTH = "fisheye_strength"
        // ★ 物体距离估算（识别框/成片 cm 显示 + 镜头视场角）
        private const val KEY_DIST_ENABLED = "distance_enabled"
        private const val KEY_DIST_FOV = "distance_fov_deg"
        // ★ 去水增强（水下自适应去色偏/去雾化）
        private const val KEY_WATER_REMOVE_ENABLED = "water_remove_enabled"
        private const val KEY_WATER_REMOVE_LEVEL = "water_remove_level"
        // ★ 水下推荐值（对齐鸿蒙 PictureSheet：亮度+15 锐度60 对比度+20 饱和度+10）
        private const val PIC_REC_BRIGHTNESS = 15
        private const val PIC_REC_SHARPNESS = 60
        private const val PIC_REC_CONTRAST = 20
        private const val PIC_REC_SATURATION = 10
        private const val KEY_ROUTE_CNT = "route_angle_index"
        // ★ 拍摄模式（截图/录像）持久化键：重启后中央按钮保持上次模式
        private const val KEY_CAPTURE_MODE = "capture_mode"
        // ★ 相机打开后恢复旋转的延迟（等待 RenderManager 重置完成后重新应用）
        private const val ROTATE_RESTORE_DELAY_MS = 300L
        private const val KEY_CAMERA_SOURCE = "camera_source"
        private const val KEY_CURRENT_MODEL = "current_model"
        private const val KEY_INPUT_SIZE = "input_size"
        private const val KEY_HUD_ALPHA = "hud_alpha"    // ★ 新增
        private const val SWITCH_DELAY_MS = 400L
        // ★ 新增：切换后多久检查是否成功
        private const val SWITCH_CHECK_DELAY_MS = 6000L
        // ★ 新增：USB 重试间隔
        private const val USB_RETRY_INTERVAL_MS = 2000L
        // ★ 新增：USB 最多重试次数
        private const val MAX_USB_RETRY = 5
        // ★ USB 打开失败后的有限次自动退避重试
        private const val USB_MAX_AUTO_RETRY = 3
        // ★ USB 热插拔即时轮询：轮询间隔 / 发现后延迟推进打开 / 两次自动推进的最小间隔
        //   ★ 350→150 / 450→200 / 1500→800：缩短插入后显示「正在连接」与自动推进打开的延迟
        private const val USB_POLL_INTERVAL_MS = 150L
        private const val USB_POLL_OPEN_DELAY_MS = 200L
        private const val USB_POLL_OPEN_GAP_MS = 800L
        // ★ OTG Host 接入早期提示：Host 接入后等待摄像头枚举的兜底时长（实测带网卡扩展坞约 4.7s）
        private const val USB_EARLY_HINT_TIMEOUT_MS = 10000L
        // ★ 系统 USB 状态广播与三星 OTG 接入广播（用于摄像头枚举完成前尽早提示正在连接）
        private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
        private const val EXTRA_USB_HOST_CONNECTED = "host_connected"
        private const val ACTION_SAMSUNG_OTG_CABLE = "com.samsung.UsbOtgCableConnection"
        private const val EXTRA_SAMSUNG_OTG_CONNECT = "Connect"

        // ★ 系统快门音效候选路径（AOSP/厂商常见路径，命中即用；全部缺失时回退 ToneGenerator）
        private val SHUTTER_SOUND_PATHS = listOf(
            "/system/media/audio/ui/camera_click.ogg",
            "/system/media/audio/ui/Camera_click.ogg",
            "/system_ext/media/audio/ui/camera_click.ogg",
            "/product/media/audio/ui/camera_click.ogg",
            "/vendor/media/audio/ui/camera_click.ogg",
            "/oem/media/audio/ui/camera_click.ogg"
        )

        private const val DEFAULT_MODEL = "yolo26n_640"

        private const val REFRESH_DEBOUNCE_MS = 800L
        private const val MEDIA_STORE_DELAY_MS = 800L

        private const val COLOR_OK = 0xFF00E676.toInt()
        private const val COLOR_ERROR = 0xFFFF5252.toInt()
        private const val COLOR_NEUTRAL = 0xFFFFFFFF.toInt()

        private val FALLBACK_CLASSES = listOf("飞盘", "风筝", "雨伞", "鸟")

        private fun classKeyFor(model: String) = "recognize_classes_$model"
        /** ★ "用户主动清空"标记键：用于区分旧版本 bug 写入的空串 与 用户主动清空 */
        private fun classClearedKeyFor(model: String) = "recognize_classes_cleared_$model"
        private fun confKeyFor(model: String)  = "recognize_confidence_$model"
    }
}