package com.ayf.ausbc

import android.content.Context
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.os.*
import android.view.Surface
import android.view.View
import com.ayf.ausbc.callback.*
import com.ayf.ausbc.camera.bean.CameraRequest
import com.ayf.ausbc.camera.bean.PreviewSize
import com.ayf.ausbc.encode.AACEncodeProcessor
import com.ayf.ausbc.encode.AbstractProcessor
import com.ayf.ausbc.encode.H264EncodeProcessor
import com.ayf.ausbc.encode.audio.AudioStrategySystem
import com.ayf.ausbc.encode.audio.AudioStrategyUAC
import com.ayf.ausbc.encode.audio.IAudioStrategy
import com.ayf.ausbc.encode.bean.RawData
import com.ayf.ausbc.encode.muxer.Mp4Muxer
import com.ayf.ausbc.render.RenderManager
import com.ayf.ausbc.render.env.RotateType
import com.ayf.ausbc.utils.CameraUtils
import com.ayf.ausbc.utils.CameraUtils.isFilterDevice
import com.ayf.ausbc.utils.CameraUtils.isUsbNetworkDevice
import com.ayf.ausbc.utils.CameraUtils.isUsbCamera
import com.ayf.ausbc.utils.Logger
import com.ayf.ausbc.utils.MediaUtils
import com.ayf.ausbc.utils.OpenGLUtils
import com.ayf.ausbc.utils.SettableFuture
import com.ayf.ausbc.utils.Utils
import com.ayf.ausbc.widget.IAspectRatio
import com.ayf.usb.*
import com.ayf.usb.DeviceFilter
import com.ayf.uvc.UVCCamera
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Multi-road camera client
 *
 * @author Created by ayf on 2022/7/18
 *      Modified for v3.3.0 by ayf on 2023/1/15
 */
class MultiCameraClient(ctx: Context, callback: IDeviceConnectCallBack?) {
    private var mUsbMonitor: USBMonitor? = null
    private val mMainHandler by lazy {
        Handler(Looper.getMainLooper())
    }

    init {
        mUsbMonitor = USBMonitor(ctx, object : USBMonitor.OnDeviceConnectListener {
            /**
             * Called by receive usb device inserted broadcast
             *
             * @param device usb device info,see [UsbDevice]
             */
            override fun onAttach(device: UsbDevice?) {
                device ?: return
                // ★ OTG 网卡/扩展坞网口（AX88179A、CDC/NCM 等）：无条件忽略，
                //   避免摄像头与网卡插在同一扩展坞时，网卡被当成摄像头带进授权/打开流程
                if (isUsbNetworkDevice(device)) {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "ignore usb network device: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    }
                    return
                }
                // ★ 其余非摄像头设备同样忽略，避免日志误导与无谓回放
                if (!isUsbCamera(device) && !isFilterDevice(ctx, device)) {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "ignore non-camera device on attach: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    }
                    return
                }
                if (Utils.debugCamera) {
                    Logger.i(TAG, "attach device name/pid/vid:${device.deviceName}&${device.productId}&${device.vendorId} ")
                }
                mMainHandler.post {
                    callback?.onAttachDev(device)
                }
            }

            /**
             * Called by receive usb device pulled out broadcast
             *
             * @param device usb device info,see [UsbDevice]
             */
            override fun onDetach(device: UsbDevice?) {
                device ?: return
                // ★ USB 网卡/扩展坞网口：拔出不进入回调链
                if (isUsbNetworkDevice(device)) return
                // ★ 非摄像头设备（如 OTG 网卡）拔出不进入回调链
                if (!isUsbCamera(device) && !isFilterDevice(ctx, device)) {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "ignore non-camera device on detach: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    }
                    return
                }
                if (Utils.debugCamera) {
                    Logger.i(TAG, "detach device name/pid/vid:${device.deviceName}&${device.productId}&${device.vendorId} ")
                }
                mMainHandler.post {
                    callback?.onDetachDec(device)
                }
            }

            /**
             * Called by granted permission
             *
             * @param device usb device info,see [UsbDevice]
             */
            override fun onConnect(
                device: UsbDevice?,
                ctrlBlock: USBMonitor.UsbControlBlock?,
                createNew: Boolean
            ) {
                device ?: return
                // ★ USB 网卡/扩展坞网口无条件忽略
                if (isUsbNetworkDevice(device)) return
                if (!isUsbCamera(device) && !isFilterDevice(ctx, device)) {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "ignore non-camera device on connect: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    }
                    return
                }
                if (Utils.debugCamera) {
                    Logger.i(TAG, "connect device name/pid/vid:${device.deviceName}&${device.productId}&${device.vendorId} ")
                }
                mMainHandler.post {
                    callback?.onConnectDev(device, ctrlBlock)
                }
            }

            /**
             * Called by dis unauthorized permission
             *
             * @param device usb device info,see [UsbDevice]
             */
            override fun onDisconnect(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
                device ?: return
                // ★ USB 网卡/扩展坞网口无条件忽略
                if (isUsbNetworkDevice(device)) return
                if (!isUsbCamera(device) && !isFilterDevice(ctx, device)) {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "ignore non-camera device on disconnect: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    }
                    return
                }
                if (Utils.debugCamera) {
                    Logger.i(TAG, "disconnect device name/pid/vid:${device.deviceName}&${device.productId}&${device.vendorId} ")
                }
                mMainHandler.post {
                    callback?.onDisConnectDec(device, ctrlBlock)
                }
            }


            /**
             * Called by dis unauthorized permission or request permission exception
             *
             * @param device usb device info,see [UsbDevice]
             */
            override fun onCancel(device: UsbDevice?) {
                device ?: return
                // ★ USB 网卡/扩展坞网口无条件忽略
                if (isUsbNetworkDevice(device)) return
                if (!isUsbCamera(device) && !isFilterDevice(ctx, device)) {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "ignore non-camera device on cancel: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    }
                    return
                }
                if (Utils.debugCamera) {
                    Logger.i(TAG, "cancel device name/pid/vid:${device.deviceName}&${device.productId}&${device.vendorId} ")
                }
                mMainHandler.post {
                    callback?.onCancelDev(device)
                }
            }
        })
    }

    /**
     * Register usb insert broadcast
     */
    fun register() {
        if (isMonitorRegistered()) {
            return
        }
        if (Utils.debugCamera) {
            Logger.i(TAG, "register...")
        }
        mUsbMonitor?.register()
    }

    /**
     * UnRegister usb insert broadcast
     */
    fun unRegister() {
        if (!isMonitorRegistered()) {
            return
        }
        if (Utils.debugCamera) {
            Logger.i(TAG, "unRegister...")
        }
        mUsbMonitor?.unregister()
    }

    /**
     * Request usb device permission
     *
     * @param device see [UsbDevice]
     * @return true ready to request permission
     */
    fun requestPermission(device: UsbDevice?): Boolean {
        if (!isMonitorRegistered()) {
            Logger.w(TAG, "Usb monitor haven't been registered.")
            return false
        }
        mUsbMonitor?.requestPermission(device)
        return true
    }

    /**
     * Uvc camera has permission
     *
     * @param device see [UsbDevice]
     * @return true permission granted
     */
    fun hasPermission(device: UsbDevice?) = mUsbMonitor?.hasPermission(device)

    /**
     * Get device list
     *
     * @param list filter regular
     * @return filter device list
     */
    fun getDeviceList(list: List<DeviceFilter>? = null): MutableList<UsbDevice>? {
        list?.let {
            addDeviceFilters(it)
        }
        return mUsbMonitor?.deviceList
    }

    /**
     * Add device filters
     *
     * @param list filter regular
     */
    fun addDeviceFilters(list: List<DeviceFilter>) {
        mUsbMonitor?.addDeviceFilter(list)
    }

    /**
     * Remove device filters
     *
     * @param list filter regular
     */
    fun removeDeviceFilters(list: List<DeviceFilter>) {
        mUsbMonitor?.removeDeviceFilter(list)
    }

    /**
     * Destroy usb monitor engine
     */
    fun destroy() {
        mUsbMonitor?.destroy()
    }

    fun openDebug(debug: Boolean) {
        Utils.debugCamera = debug
        USBMonitor.DEBUG = debug
        UVCCamera.DEBUG = debug
    }

    /**
     * 监听器是否已注册到系统广播。
     *
     * ★ 供 CameraFragment.registerMultiCamera() 做幂等判断：
     *   已注册时不得再 new 一个 MultiCameraClient —— 旧实现的旧实例从不 unregister，
     *   每多一个实例就多一个 USBMonitor 监听同一个 UsbManager，
     *   一次插入会被放大成 N 次 onAttach → N 次 requestPermission → N 次 openDevice，
     *   最终多个 UVCCamera 争抢同一台设备的 streaming 接口，表现为「秒开秒关、界面重复进入」。
     */
    fun isMonitorRegistered() = mUsbMonitor?.isRegistered == true


    /**
     * Camera strategy super class
     *
     * @property ctx context
     * @property device see [UsbDevice]
     * @constructor Create camera by inherit it
     */
    abstract class ICamera(val ctx: Context, val device: UsbDevice): Handler.Callback,
        H264EncodeProcessor.OnEncodeReadyListener {
        private var isCaptureStream: Boolean = false
        private var mMediaMuxer: Mp4Muxer? = null
        private var mEncodeDataCallBack: IEncodeDataCallBack? = null
        private var mCameraThread: HandlerThread? = null
        private var mAudioProcess: AbstractProcessor? = null
        private var mVideoProcess: AbstractProcessor? = null
        // ★ @Volatile：setRenderSize 由 UI 线程调用，MSG_START/STOP_PREVIEW 在相机线程读写
        @Volatile
        private var mRenderManager: RenderManager?  = null
        private var mCameraView: Any? = null
        private var mCameraStateCallback: ICameraStateCallBack? = null
        @Volatile
        private var mSizeChangedFuture: SettableFuture<Pair<Int, Int>>? = null
        // ★ 渲染管理器尚未创建时由 UI 线程暂存的最新视图尺寸（创建后优先消费）
        @Volatile
        private var mPendingRenderSize: Pair<Int, Int>? = null
        // ★ 最近一次已用于初始化/下发给 RenderManager 的渲染尺寸（去重，避免重复重建 FBO）
        @Volatile
        private var mLastRenderSize: Pair<Int, Int>? = null
        protected var mContext = ctx
        protected var mCameraRequest: CameraRequest? = null
        protected var mCameraHandler: Handler? = null
        protected var isPreviewed: Boolean = false
        protected var isNeedGLESRender: Boolean = false
        protected var mCtrlBlock: USBMonitor.UsbControlBlock? = null

        /**
         * ★ 相机打开代际号：每次 openCamera() / closeCamera() 自增。
         *
         * 为什么需要：openCamera() 每次都新建一条 HandlerThread 并把 MSG_START_PREVIEW 投进去。
         * 旧实现从不回收上一条线程，于是反复插拔/重连时堆出多条存活的 HandlerThread，
         * 每条都还握着一条已过期的 MSG_START_PREVIEW，分别去 openCameraInternal()
         * 抢同一台 UVC 设备的 streaming 接口 —— 一条成功出画面，另一条立刻把它关掉，
         * 日志表现为 start preview 后约 230ms 就 close（秒开秒关），界面反复重建。
         *
         * 机制：消息投递时把当时的代际号写进 msg.arg1，处理时与当前代际号比对，
         * 不一致即视为过期指令直接丢弃，从根上阻断「上一轮打开流程」污染「这一轮」。
         */
        @Volatile
        protected var mCameraGeneration = 0

        /**
         * ★ 最近一次真正发起 openCamera() 时使用的代际号。
         *
         * 用于判定 MSG_STOP_PREVIEW 是否真的过期：
         * closeCamera() 被连续调用两次时（如 closeUsbCamera 先 closeCamera 再
         * unRegisterMultiCamera 逐台 close）第二次只自增代际号、没有 handler 可再投递 stop，
         * 旧逻辑仅凭 msg.arg1 != mCameraGeneration 就把唯一一条 stop 当作过期指令丢弃，
         * 导致 native UVCCamera 永不释放、streaming 接口被旧会话占死（下次打开永远 BUSY/-99）。
         * 现在只有「本次 stop 之后又发起了新的 openCamera」才算过期。
         */
        private var mLastOpenGeneration = 0

        /**
         * ★ 是否正处于「打开中」状态（已下发 openCamera 但尚未真正出画面）。
         *
         * 为什么需要：isPreviewed 要等到 openCameraInternal() 把 UVCCamera.startPreview()
         * 跑完才置 true，中间隔着最长 2 秒的 surface 尺寸等待（日志里反复出现的
         * "surface measure size null"）。若重复的 onConnectDev 落在这个空窗期，
         * 仅靠 isCameraOpened() 拦不住 → 会再开一次 → 抢接口 → 刚出的画面被关掉。
         */
        @Volatile
        protected var isOpening = false
        protected var mPreviewDataCbList = CopyOnWriteArrayList<IPreviewDataCallBack>()
        protected val mMainHandler: Handler by lazy {
            Handler(Looper.getMainLooper())
        }
        protected val mNV21DataQueue: LinkedBlockingDeque<ByteArray> by lazy {
            LinkedBlockingDeque(MAX_NV21_DATA)
        }
        protected val mSaveImageExecutor: ExecutorService by lazy {
            Executors.newFixedThreadPool(10)
        }
        protected val mDateFormat by lazy {
            SimpleDateFormat("yyyyMMddHHmmssSSS", Locale.getDefault())
        }
        /**
         * 拍照/录像默认输出目录（应用专属，Android 10+ 无需存储权限）。
         */
        protected val mCameraDir by lazy {
            MediaUtils.getAppDcimDir(ctx)
        }

        override fun handleMessage(msg: Message): Boolean {
            when (msg.what) {
                MSG_START_PREVIEW -> {
                    // ★ 过期指令丢弃：代际号已被后续 open/close 顶掉，说明这是上一轮遗留的打开请求
                    if (msg.arg1 != mCameraGeneration) {
                        Logger.w(TAG, "drop stale start-preview, gen=${msg.arg1} != $mCameraGeneration")
                        return true
                    }
                    val previewWidth = mCameraRequest!!.previewWidth
                    val previewHeight = mCameraRequest!!.previewHeight
                    val renderMode = mCameraRequest!!.renderMode
                    val isRawPreviewData = mCameraRequest!!.isRawPreviewData
                    when (val cameraView = mCameraView) {
                        is IAspectRatio -> {
                            if (mCameraRequest!!.isAspectRatioShow) {
                                cameraView.setAspectRatio(previewWidth, previewHeight)
                            }
                            cameraView
                        }
                        else -> {
                            null
                        }
                    }.also { view->
                        isNeedGLESRender = isGLESRender(renderMode == CameraRequest.RenderMode.OPENGL)
                        if (!isNeedGLESRender && view != null) {
                            // ★ 捕获全部异常：旧实现 openCameraInternal 抛异常时 HandlerThread 直接崩溃，
                            //   isOpening 永不复位 → 后续 onConnectDev 全被「正在打开」拦截，
                            //   表现为多次拔插后永远打不开、无画面
                            try {
                                openCameraInternal(view)
                            } catch (t: Throwable) {
                                Logger.e(TAG, "openCameraInternal failed", t)
                                postStateEvent(ICameraStateCallBack.State.ERROR, "open camera failed: ${t.message}")
                            }
                            isOpening = false
                            return true
                        }
                        // use opengl render
                        // if surface is null, force off screen render whatever mode
                        // and use init preview size（measure size） for render size
                        // ★ 修复「首次打开画面放大」（根因）：
                        //   setAspectRatio 已同步写入比例，但视图重新布局要到下一帧才执行，此刻
                        //   getSurfaceWidth/Height 仍是整屏尺寸（如 1080x2402），与预览比例（如
                        //   4:3 → 1080x810）不一致。旧实现直接采用该尺寸初始化 RenderManager，
                        //   FBO/viewport/SurfaceTexture 全按整屏建立，之后视图变成 1080x810 时
                        //   setRenderSize 因 mSizeChangedFuture 为 null 被丢弃，画面永久被裁切放大；
                        //   重新插入时视图已是 1080x810 才恢复正常。
                        //   现在：尺寸与预览比例不匹配（或尚未测量）时等待一次布局/尺寸回调。
                        // ★ 同时保留「每次打开固定白等 2 秒」的修复：尺寸已匹配时立即采用，不等待。
                        val isAspectShow = mCameraRequest!!.isAspectRatioShow
                        val targetRatio = if (previewHeight > 0) previewWidth.toDouble() / previewHeight else 0.0
                        fun sizeMatchesPreview(w: Int, h: Int): Boolean {
                            if (w <= 0 || h <= 0) return false
                            if (!isAspectShow || targetRatio <= 0.0) return true
                            return abs((w.toDouble() / h) / targetRatio - 1.0) <= 0.02
                        }
                        val curW = view?.getSurfaceWidth() ?: 0
                        val curH = view?.getSurfaceHeight() ?: 0
                        var measureSize: Pair<Int, Int>? = null
                        if (view == null) {
                            // 离屏渲染：无视图，直接用预览尺寸
                            measureSize = Pair(previewWidth, previewHeight)
                        } else if (sizeMatchesPreview(curW, curH)) {
                            measureSize = Pair(curW, curH)
                        } else if (view is View) {
                            val layoutView: View = view
                            val future = SettableFuture<Pair<Int, Int>>()
                            mSizeChangedFuture = future
                            // 布局完成回调：尺寸与预览比例一致时唤醒等待
                            val layoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                                val w = right - left
                                val h = bottom - top
                                if (sizeMatchesPreview(w, h) && !future.isDone) {
                                    future.set(Pair(w, h))
                                }
                            }
                            layoutView.post {
                                if (!future.isDone) {
                                    layoutView.addOnLayoutChangeListener(layoutListener)
                                    val w = layoutView.width
                                    val h = layoutView.height
                                    if (sizeMatchesPreview(w, h)) {
                                        if (!future.isDone) future.set(Pair(w, h))
                                    } else if (isAspectShow) {
                                        layoutView.requestLayout()
                                    }
                                }
                            }
                            try {
                                val waited = future.get(1200, TimeUnit.MILLISECONDS)
                                if (waited != null && sizeMatchesPreview(waited.first, waited.second)) {
                                    measureSize = waited
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            } finally {
                                if (mSizeChangedFuture === future) {
                                    mSizeChangedFuture = null
                                }
                                layoutView.post { layoutView.removeOnLayoutChangeListener(layoutListener) }
                            }
                        }
                        Logger.i(TAG, "surface measure size $measureSize, view=($curW,$curH)")
                        mCameraRequest!!.renderMode = CameraRequest.RenderMode.OPENGL
                        // ★ 等待布局期间视图若通过 setRenderSize 报来新尺寸（mPendingRenderSize），
                        //   优先消费它，避免渲染尺寸落后于实际视图尺寸
                        val pendingSize = mPendingRenderSize?.takeIf { sizeMatchesPreview(it.first, it.second) }
                        mPendingRenderSize = null
                        val initSize = pendingSize ?: measureSize
                        val screenWidth = initSize?.first ?: previewWidth
                        val screenHeight = initSize?.second ?: previewHeight
                        Logger.i(TAG, "render init size $initSize, screen=($screenWidth,$screenHeight)")
                        // ★ 记录初始渲染尺寸：后续 setRenderSize 收到相同尺寸时直接忽略
                        mLastRenderSize = Pair(screenWidth, screenHeight)
                        // ★ 兜底守卫（修复「YOLO 能识别但屏幕无画面」）：预览视图已被上层从
                        //   容器移除（parent == null）时，SurfaceTexture 与显示层已解绑，
                        //   继续渲染只会得到「取流、识别全部正常，但屏幕永远黑屏」。
                        //   此时立即以 ERROR 快速失败，由上层重新挂载视图后再打开，
                        //   而不是无提示地渲染到看不见的地方。
                        if (view != null && (view as? View)?.parent == null) {
                            Logger.e(TAG, "preview view detached from container, abort start preview")
                            isOpening = false
                            postStateEvent(ICameraStateCallBack.State.ERROR, "preview view detached")
                            return true
                        }
                        val surface = view?.getSurface()
                        val previewCb = if (isRawPreviewData) {
                            null
                        } else {
                            mPreviewDataCbList
                        }
                        mRenderManager = RenderManager(ctx, previewWidth, previewHeight, previewCb)
                        mRenderManager?.startRenderScreen(screenWidth, screenHeight, surface, object : RenderManager.CameraSurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture?) {
                                // ★ 二次过期校验：等待 surface 尺寸可长达 2s，这期间可能已被新的 open/close 顶掉
                                if (msg.arg1 != mCameraGeneration) {
                                    Logger.w(TAG, "drop stale surface, gen=${msg.arg1} != $mCameraGeneration")
                                    return
                                }
                                if (surfaceTexture == null) {
                                    closeCamera()
                                    postStateEvent(ICameraStateCallBack.State.ERROR, "create camera surface failed")
                                    return
                                }
                                // ★ 同非 GLES 路径：异常必须捕获并上报，不能弄死 HandlerThread
                                try {
                                    openCameraInternal(surfaceTexture)
                                } catch (t: Throwable) {
                                    Logger.e(TAG, "openCameraInternal(surface) failed", t)
                                    postStateEvent(ICameraStateCallBack.State.ERROR, "open camera failed: ${t.message}")
                                }
                                isOpening = false
                            }
                        })
                        mRenderManager?.setRotateType(mCameraRequest!!.defaultRotateType)
                    }
                }
                MSG_STOP_PREVIEW -> {
                    // ★ 过期指令丢弃：只有本次 stop 之后又发起了新的 openCamera 才丢弃；
                    //   单纯重复调用 closeCamera（只自增代际号、未重新打开）必须照常执行关闭，
                    //   否则 native 相机句柄泄漏、USB 接口被旧会话占用。
                    if (msg.arg1 != mCameraGeneration && mLastOpenGeneration > msg.arg1) {
                        Logger.w(TAG, "drop stale stop-preview, gen=${msg.arg1} != $mCameraGeneration")
                        return true
                    }
                    isOpening = false
                    try {
                        mSizeChangedFuture?.cancel(true)
                        mSizeChangedFuture = null
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    mPendingRenderSize = null
                    mLastRenderSize = null
                    closeCameraInternal()
                    mRenderManager?.stopRenderScreen()
                    mRenderManager = null
                }
                MSG_CAPTURE_IMAGE -> {
                    (msg.obj as Pair<*, *>).apply {
                        val path = first as? String
                        val cb = second as ICaptureCallBack
                        if (isNeedGLESRender && !mCameraRequest!!.isCaptureRawImage) {
                            mRenderManager?.saveImage(cb, path)
                            return@apply
                        }
                        captureImageInternal(path, second as ICaptureCallBack)
                    }
                }
                MSG_CAPTURE_VIDEO_START -> {
                    (msg.obj as Triple<*, *, *>).apply {
                        captureVideoStartInternal(first as? String, second as Long, third as ICaptureCallBack)
                    }
                }
                MSG_CAPTURE_VIDEO_STOP -> {
                    captureVideoStopInternal()
                }
                MSG_CAPTURE_STREAM_START -> {
                    isCaptureStream = true
                    captureStreamStartInternal()
                }
                MSG_CAPTURE_STREAM_STOP -> {
                    isCaptureStream = false
                    // if recording, cancel it
                    if (isRecording()) {
                        return true
                    }
                    captureStreamStopInternal()
                }
            }
            return true
        }

        protected abstract fun <T> openCameraInternal(cameraView: T)
        protected abstract fun closeCameraInternal()
        protected abstract fun captureImageInternal(savePath: String?, callback: ICaptureCallBack)

        protected open fun getAudioStrategy(): IAudioStrategy? {
            return when(mCameraRequest?.audioSource) {
                CameraRequest.AudioSource.SOURCE_AUTO -> {
                    if (isMicSupported(device) && mCtrlBlock!=null) {
                        if (Utils.debugCamera) {
                            Logger.i(TAG, "Audio record by using device internal mic")
                        }
                        AudioStrategyUAC(mCtrlBlock!!)
                    } else {
                        if (Utils.debugCamera) {
                            Logger.i(TAG, "Audio record by using system mic")
                        }
                        AudioStrategySystem()
                    }
                }
                CameraRequest.AudioSource.SOURCE_DEV_MIC -> {
                    if (isMicSupported(device) && mCtrlBlock!=null) {
                        if (Utils.debugCamera) {
                            Logger.i(TAG, "Audio record by using device internal mic")
                        }
                        return AudioStrategyUAC(mCtrlBlock!!)
                    }
                    return null
                }
                CameraRequest.AudioSource.SOURCE_SYS_MIC -> {
                    if (Utils.debugCamera) {
                        Logger.i(TAG, "Audio record by using system mic")
                    }
                    AudioStrategySystem()
                }
                else -> {
                    null
                }
            }
        }

        /**
         * should use opengl, recommend
         *
         * @return default depend on device opengl version, >=2.0 is true
         */
        private fun isGLESRender(isGlesRenderOpen: Boolean): Boolean =isGlesRenderOpen && OpenGLUtils.isGlEsSupported(ctx)

        /**
         * Init encode processor
         *
         * @param previewWidth camera opened preview width
         * @param previewHeight camera opened preview height
         */
        protected fun initEncodeProcessor(previewWidth: Int, previewHeight: Int) {
            releaseEncodeProcessor()
            // create audio process
            getAudioStrategy()?.let { audio->
                AACEncodeProcessor(audio)
            }?.also { processor ->
                mAudioProcess = processor
            }
            // create video process
            mContext.resources.configuration.orientation.let { orientation ->
                orientation == Configuration.ORIENTATION_PORTRAIT
            }.also { isPortrait ->
                mVideoProcess = H264EncodeProcessor(previewWidth, previewHeight, isNeedGLESRender, isPortrait)
            }
        }

        /**
         * Release encode processor
         */
        protected fun releaseEncodeProcessor() {
            try {
                mMediaMuxer?.release()
            } catch (e: Exception) {
                e.printStackTrace()
                Logger.e(TAG, "release muxer failed, err is ${e.localizedMessage}")
            }
            mVideoProcess?.stopEncode()
            mAudioProcess?.stopEncode()
            mVideoProcess = null
            mMediaMuxer = null
            mAudioProcess = null
            isCaptureStream = false
        }

        /**
         * Put video data
         *
         * @param data NV21 raw data
         */
        protected fun putVideoData(data: ByteArray) {
            mVideoProcess?.putRawData(RawData(data, data.size))
        }

        /**
         * Start rec mp3
         *
         * @param mp3Path  mp3 save path
         * @param callBack record status, see [ICaptureCallBack]
         */
        fun captureAudioStart(callBack: ICaptureCallBack, mp3Path: String?=null) {
            if (! CameraUtils.hasAudioPermission(mContext)) {
                callBack.onError("Has no audio permission")
                return
            }
            if (! CameraUtils.hasStoragePermission(mContext)) {
                callBack.onError("Has no storage permission")
                return
            }
            val path = if (mp3Path.isNullOrEmpty()) {
                "${mContext.getExternalFilesDir(null)?.path}/${System.currentTimeMillis()}.mp3"
            } else {
                mp3Path
            }
            (mAudioProcess as? AACEncodeProcessor)?.recordMp3Start(path, callBack)
        }

        /**
         * Stop rec mp3
         */
        fun captureAudioStop() {
            (mAudioProcess as? AACEncodeProcessor)?.recordMp3Stop()
        }

        /**
         * Start play mic
         *
         * @param callBack play mic status in real-time, see [IPlayCallBack]
         */
        fun startPlayMic(callBack: IPlayCallBack?) {
            if (! CameraUtils.hasAudioPermission(mContext)) {
                callBack?.onError("Has no audio permission")
                return
            }
            (mAudioProcess as? AACEncodeProcessor)?.playAudioStart(callBack)
        }

        /**
         * Stop play mic
         */
        fun stopPlayMic() {
            (mAudioProcess as? AACEncodeProcessor)?.playAudioStop()
        }

        /**
         * Rotate camera render angle
         *
         * @param type rotate angle, null means rotating nothing
         * see [RotateType.ANGLE_90], [RotateType.ANGLE_270],...etc.
         */
        fun setRotateType(type: RotateType?) {
            mRenderManager?.setRotateType(type)
        }

        /**
         * Set render size
         *
         * @param width surface width
         * @param height surface height
         */
        fun setRenderSize(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            val size = Pair(width, height)
            // ★ 正在等待首帧尺寸（MSG_START_PREVIEW 等待布局完成）：直接唤醒它
            val future = mSizeChangedFuture
            if (future != null && !future.isDone) {
                future.set(size)
                return
            }
            if (mLastRenderSize == size) return
            mLastRenderSize = size
            // ★ 修复「首次打开画面放大」：旧实现只在 mSizeChangedFuture 非空时转交尺寸，
            //   为 null 时直接丢弃 —— 首次打开后视图从整屏尺寸变为按比例尺寸（1080x2402→1080x810）
            //   触发的这次回调被丢掉，RenderManager 永远停留在错误的整屏 viewport。
            //   现在渲染管理器已就绪则立即下发重建，尚未创建则暂存，由 MSG_START_PREVIEW 消费。
            val renderManager = mRenderManager
            if (renderManager != null) {
                renderManager.setRenderSize(width, height)
            } else {
                mPendingRenderSize = size
            }
        }

        /**
         * Post camera state to main thread
         *
         * @param state see [ICameraStateCallBack.State]
         * @param msg detail msg
         */
        protected fun postStateEvent(state: ICameraStateCallBack.State, msg: String? = null) {
            mMainHandler.post {
                mCameraStateCallback?.onCameraState(this, state, msg)
            }
        }

        /**
         * Set usb control block, when the uvc device was granted permission
         *
         * @param ctrlBlock see [USBMonitor.OnDeviceConnectListener]#onConnectedDev
         */
        fun setUsbControlBlock(ctrlBlock: USBMonitor.UsbControlBlock?) {
            this.mCtrlBlock = ctrlBlock
        }

        /**
         * Get usb device information
         *
         * @return see [UsbDevice]
         */
        fun getUsbDevice() = device

        /**
         * Is mic supported
         *
         * @return true camera support mic
         */
        fun isMicSupported(device: UsbDevice?) = CameraUtils.isCameraContainsMic(device)


        /**
         * Get all preview sizes
         *
         * @param aspectRatio aspect ratio
         * @return [PreviewSize] list of camera
         */
        abstract fun getAllPreviewSizes(aspectRatio: Double? = null): MutableList<PreviewSize>

        /**
         * Open camera
         *
         * @param cameraView render surface view，support Surface or SurfaceTexture
         *                      or SurfaceView or TextureView or GLSurfaceView
         * @param cameraRequest camera request
         */
        fun <T> openCamera(cameraView: T? = null, cameraRequest: CameraRequest? = null) {
            mCameraView = cameraView ?: mCameraView
            mCameraRequest = cameraRequest ?: getDefaultCameraRequest()
            // ★ 先收掉上一轮 HandlerThread：旧实现每次 openCamera 都新建线程且从不回收，
            //   反复插拔/重连会累积多条存活线程，各自执行排队中的 MSG_START_PREVIEW
            //   去抢同一台 UVC 设备的 streaming 接口（秒开秒关的直接成因）。
            //   这里置空引用并 quitSafely，配合代际号让旧线程上的残留消息全部失效。
            val previousThread = mCameraThread
            mCameraThread = null
            mCameraHandler = null
            try {
                previousThread?.quitSafely()
            } catch (_: Throwable) {
            }
            val generation = ++mCameraGeneration
            mLastOpenGeneration = generation
            isOpening = true
            HandlerThread("camera-$generation").apply {
                start()
            }.let { thread ->
                this.mCameraThread = thread
                thread
            }.also {
                mCameraHandler = Handler(it.looper, this)
                mCameraHandler?.obtainMessage(MSG_START_PREVIEW, generation, 0)?.sendToTarget()
            }
        }

        /**
         * Close camera
         */
        fun closeCamera() {
            // ★ 先自增代际号：让所有已排队但尚未执行的 START 消息立即过期
            val generation = ++mCameraGeneration
            // ★ 关闭一旦发起即视为“未打开/打开中”结束，避免上层长时间卡在“正在打开”判断
            isOpening = false
            // ★ 先取出当前线程/Handler 再置空：旧实现只从字段投递，重复调用时第二次取不到
            //   handler 而无法再次投递；同时本地引用确保本次 stop 必达当前存活线程
            val handler = mCameraHandler
            val thread = mCameraThread
            mCameraHandler = null
            mCameraThread = null
            handler?.obtainMessage(MSG_STOP_PREVIEW, generation, 0)?.sendToTarget()
            thread?.quitSafely()
        }

        /**
         * 是否正在打开中（已请求打开但尚未出画面）。
         *
         * 与 [isCameraOpened] 配合使用：isCameraOpened 覆盖「已出画面」期，
         * 本方法覆盖「等待 surface / 正在 uvc_open」的中间期，
         * 两者合起来才是完整的「相机忙」语义，用于抑制重复的 onConnectDev。
         */
        fun isCameraOpening() = isOpening

        /**
         * check if camera opened
         *
         * @return camera open status, true or false
         */
        fun isCameraOpened() = isPreviewed

        /**
         * Get current camera request
         *
         * @return see [CameraRequest], can be null
         */
        fun getCameraRequest() = mCameraRequest

        /**
         * Capture image
         *
         * @param callBack capture a image status, see [ICaptureCallBack]
         * @param path image save path, default is DICM/Camera
         */
        fun captureImage(callBack: ICaptureCallBack, path: String? = null) {
            Pair(path, callBack).apply {
                mCameraHandler?.obtainMessage(MSG_CAPTURE_IMAGE, this)?.sendToTarget()
            }
        }

        /**
         * Capture video start
         *
         * @param callBack capture result callback, see [ICaptureCallBack]
         * @param path video save path, default is DICM/Camera
         * @param durationInSec video file auto divide duration is seconds
         */
        fun captureVideoStart(callBack: ICaptureCallBack, path: String? = null, durationInSec: Long = 0L) {
            Triple(path, durationInSec, callBack).apply {
                mCameraHandler?.obtainMessage(MSG_CAPTURE_VIDEO_START, this)?.sendToTarget()
            }
        }

        /**
         * Capture video stop
         */
        fun captureVideoStop() {
            mCameraHandler?.obtainMessage(MSG_CAPTURE_VIDEO_STOP)?.sendToTarget()
        }

        /**
         * Capture stream start
         *  Getting H.264 and AAC stream
         */
        fun captureStreamStart() {
            mCameraHandler?.obtainMessage(MSG_CAPTURE_STREAM_START)?.sendToTarget()
        }

        /**
         * Capture stream stop
         */
        fun captureStreamStop() {
            mCameraHandler?.obtainMessage(MSG_CAPTURE_STREAM_STOP)?.sendToTarget()
        }

        /**
         * Update resolution
         *
         * @param width camera preview width, see [PreviewSize]
         * @param height camera preview height, [PreviewSize]
         * @return result of operation
         */
        fun updateResolution(width: Int, height: Int) {
            if (mCameraRequest == null) {
                Logger.w(TAG, "updateResolution failed, please open camera first.")
                return
            }
            if (isStreaming() || isRecording()) {
                Logger.e(TAG, "updateResolution failed, video recording...")
                return
            }
            mCameraRequest?.apply {
                if (previewWidth == width && previewHeight == height) {
                    return@apply
                }
                Logger.i(TAG, "updateResolution: width = $width, height = $height")
                closeCamera()
                mMainHandler.postDelayed({
                    previewWidth = width
                    previewHeight = height
                    openCamera(mCameraView, mCameraRequest)
                }, 1000)
            }
        }

        /**
         * Set camera state call back
         *
         * @param callback camera be opened or closed
         */
        fun setCameraStateCallBack(callback: ICameraStateCallBack?) {
            this.mCameraStateCallback = callback
        }

        /**
         * set encode data call back
         *
         * @param callBack camera encoded data call back, see [IEncodeDataCallBack]
         */
        fun setEncodeDataCallBack(callBack: IEncodeDataCallBack?) {
            this.mEncodeDataCallBack = callBack
        }

        /**
         * Add preview data call back
         * @param callBack preview data call back
         */
        fun addPreviewDataCallBack(callBack: IPreviewDataCallBack) {
            if (mPreviewDataCbList.contains(callBack)) {
                return
            }
            mPreviewDataCbList.add(callBack)
        }

        /**
         * Remove preview data call back
         *
         * @param callBack preview data call back
         */
        fun removePreviewDataCallBack(callBack: IPreviewDataCallBack) {
            if (! mPreviewDataCbList.contains(callBack)) {
                return
            }
            mPreviewDataCbList.remove(callBack)
        }

        fun getSuitableSize(maxWidth: Int, maxHeight: Int): PreviewSize {
            val sizeList = getAllPreviewSizes()
            if (sizeList.isNullOrEmpty()) {
                return PreviewSize(DEFAULT_PREVIEW_WIDTH, DEFAULT_PREVIEW_HEIGHT)
            }
            // find it
            sizeList.find {
                (it.width == maxWidth && it.height == maxHeight)
            }.also { size ->
                size ?: return@also
                return size
            }
            // find the same aspectRatio
            val aspectRatio = maxWidth.toFloat() / maxHeight
            sizeList.find {
                val w = it.width
                val h = it.height
                val ratio = w.toFloat() / h
                ratio == aspectRatio && w <= maxWidth && h <= maxHeight
            }.also { size ->
                size ?: return@also
                return size
            }
            // find the closest aspectRatio
            var minDistance: Int = maxWidth
            var closetSize = sizeList[0]
            sizeList.forEach { size ->
                if (minDistance >= abs((maxWidth - size.width))) {
                    minDistance = abs(maxWidth - size.width)
                    closetSize = size
                }
            }
            // use default
            sizeList.find {
                (it.width == DEFAULT_PREVIEW_WIDTH || it.height == DEFAULT_PREVIEW_HEIGHT)
            }.also { size ->
                size ?: return@also
                return size
            }
            return closetSize
        }

        fun isPreviewSizeSupported(previewSize: PreviewSize): Boolean {
            return getAllPreviewSizes().find {
                it.width == previewSize.width && it.height == previewSize.height
            } != null
        }

        /**
         * check video record status
         * Only muxer started means recording success
         */
        fun isRecording(): Boolean = mMediaMuxer?.isMuxerStarter() == true

        /**
         * check stream status
         * need video encoding and stream flag are true
         */
        fun isStreaming(): Boolean = isEncoding() && isCaptureStream

        private fun isEncoding(): Boolean = mVideoProcess?.isEncoding() == true

        private fun captureVideoStartInternal(path: String?, durationInSec: Long, callBack: ICaptureCallBack) {
            if (! isCameraOpened()) {
                Logger.e(TAG ,"capture video failed, camera not opened")
                return
            }
            if (isRecording()) {
                Logger.w(TAG, "capturing video already running")
                return
            }
            captureStreamStartInternal()
            Mp4Muxer(mContext, callBack, path, durationInSec, mAudioProcess==null).apply {
                mVideoProcess?.setMp4Muxer(this)
                mAudioProcess?.setMp4Muxer(this)
            }.also { muxer ->
                mMediaMuxer = muxer
            }
            Logger.i(TAG, "capturing video start")
        }

        private fun captureVideoStopInternal() {
            // if streaming, cancel it
            if (! isStreaming()) {
                captureStreamStopInternal()
            }
            try {
                mMediaMuxer?.release()
            } catch (e: Exception) {
                e.printStackTrace()
                Logger.e(TAG, "release muxer failed, err is ${e.localizedMessage}")
            } finally {
                mMediaMuxer = null
            }
            Logger.i(TAG, "capturing video stop")
        }

        private fun captureStreamStartInternal() {
            if (! isCameraOpened()) {
                Logger.e(TAG ,"capture stream failed, camera not opened")
                return
            }
            if (isEncoding()) {
                Logger.w(TAG, "capturing stream canceled, already running")
                return
            }
            (mVideoProcess as? H264EncodeProcessor)?.apply {
                if (mVideoProcess?.isEncoding() == true) {
                    return@apply
                }
                startEncode()
                setEncodeDataCallBack(mEncodeDataCallBack)
                setOnEncodeReadyListener(this@ICamera)
            }
            (mAudioProcess as? AACEncodeProcessor)?.apply {
                if (mAudioProcess?.isEncoding() == true) {
                    return@apply
                }
                startEncode()
                setEncodeDataCallBack(mEncodeDataCallBack)
            }
            Logger.i(TAG, "capturing stream start")
        }

        private fun captureStreamStopInternal() {
            mRenderManager?.stopRenderCodec()
            (mVideoProcess as? H264EncodeProcessor)?.apply {
                if (! isEncoding()) {
                    return@apply
                }
                stopEncode()
                setEncodeDataCallBack(null)
            }
            (mAudioProcess as? AACEncodeProcessor)?.apply {
                if (! isEncoding()) {
                    return@apply
                }
                stopEncode()
                setEncodeDataCallBack(null)
            }
            Logger.i(TAG, "capturing stream stop")
        }

        override fun onReady(surface: Surface?) {
            if (surface == null) {
                Logger.e(TAG, "start encode failed, input surface is null")
                return
            }
            mCameraRequest?.apply {
                mRenderManager?.startRenderCodec(surface, previewWidth, previewHeight)
            }
        }

        private fun getDefaultCameraRequest(): CameraRequest {
            return CameraRequest.Builder()
                .setPreviewWidth(1280)
                .setPreviewHeight(720)
                .create()
        }
    }

    companion object {
        private const val TAG = "MultiCameraClient"
        private const val MSG_START_PREVIEW = 0x01
        private const val MSG_STOP_PREVIEW = 0x02
        private const val MSG_CAPTURE_IMAGE = 0x03
        private const val MSG_CAPTURE_VIDEO_START = 0x04
        private const val MSG_CAPTURE_VIDEO_STOP = 0x05
        private const val MSG_CAPTURE_STREAM_START = 0x06
        private const val MSG_CAPTURE_STREAM_STOP = 0x07
        private const val DEFAULT_PREVIEW_WIDTH = 640
        private const val DEFAULT_PREVIEW_HEIGHT = 480
        const val MAX_NV21_DATA = 5
        const val CAPTURE_TIMES_OUT_SEC = 3L
    }
}