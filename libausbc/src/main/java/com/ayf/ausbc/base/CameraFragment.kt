/*
 * Copyright 2017-2023 ayf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.ayf.ausbc.base

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import com.ayf.ausbc.MultiCameraClient
import com.ayf.ausbc.camera.bean.PreviewSize
import com.ayf.ausbc.camera.bean.CameraRequest
import com.ayf.ausbc.callback.*
import com.ayf.ausbc.camera.CameraUVC
import com.ayf.ausbc.render.env.RotateType
import com.ayf.ausbc.utils.CameraUtils
import com.ayf.ausbc.utils.Logger
import com.ayf.ausbc.utils.SettableFuture
import com.ayf.ausbc.widget.IAspectRatio
import com.ayf.usb.USBMonitor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**Extends from BaseFragment for one uvc camera
 *
 * @author Created by ayf on 2023/2/3
 */
abstract class CameraFragment : BaseFragment(), ICameraStateCallBack {
    private var mCameraView: IAspectRatio? = null
    private var mCameraClient: MultiCameraClient? = null
    private val mCameraMap = hashMapOf<Int, MultiCameraClient.ICamera>()
    private var mCurrentCamera: SettableFuture<MultiCameraClient.ICamera>? = null

    /** ★ switchCamera 异步等待内核释放接口的调度器（替代主线程 Thread.sleep） */
    private val mSwitchHandler = Handler(Looper.getMainLooper())

    private val mRequestPermission: AtomicBoolean by lazy {
        AtomicBoolean(false)
    }

    /**
     * ★ 最近一次发起授权流程的 USB 内核节点名与时间戳。
     *   deviceName（/dev/bus/usb/<busnum>/<devnum>）在每次拔插后必然变化，
     *   用它判断"同一节点的重复回放"与"重新枚举后的新设备"，避免误拦截。
     */
    private var mLastAttachName: String? = null
    private var mLastAttachAt = 0L
    private val ATTACH_REPLAY_GUARD_MS = 5000L

    override fun initView() {
        when (val cameraView = getCameraView()) {
            is TextureView -> {
                handleTextureView(cameraView)
                cameraView
            }
            is SurfaceView -> {
                handleSurfaceView(cameraView)
                cameraView
            }
            else -> {
                null
            }
        }.apply {
            mCameraView = this
            // offscreen render
            if (this == null) {
                registerMultiCamera()
                return
            }
        }?.also { view->
            getCameraViewContainer()?.apply {
                removeAllViews()
                addView(view, getViewLayoutParams(this))
            }
        }
    }

    override fun clear() {
        unRegisterMultiCamera()
    }

    /**
     * 注册 USB 设备监听（幂等）。
     *
     * ★ 重复插入/切源会把它反复调用（initView / surfaceCreated / onSurfaceTextureAvailable /
     *   DemoFragment.openUsbCamera）。旧实现直接 new —— 旧实例的 USBMonitor 从未 unregister，
     *   广播接收器继续活着，结果是：
     *     一次插入 → N 个 USBMonitor 各收一份 attach → N 次 requestPermission →
     *     N 个 UsbControlBlock 各自 openDevice → 多个 UVCCamera 抢同一台设备的
     *     streaming 接口 → 日志表现为 start preview 后 230ms 就被 close（秒开秒关），
     *     界面反复重建、图标无法识别。
     *   现在：已注册则直接复用；只构造未注册的残留实例先彻底销毁再重建。
     */
    protected fun registerMultiCamera() {
        if (mCameraClient?.isMonitorRegistered() == true) {
            Logger.i(TAG, "registerMultiCamera ignored, already registered")
            return
        }
        // 清理残留实例（已构造但未注册/已失效）：不清理会泄漏广播接收器
        mCameraClient?.let { stale ->
            try {
                stale.unRegister()
            } catch (_: Throwable) {
            }
            try {
                stale.destroy()
            } catch (_: Throwable) {
            }
        }
        mCameraClient = null
        mCameraClient = MultiCameraClient(requireContext(), object : IDeviceConnectCallBack {
            override fun onAttachDev(device: UsbDevice?) {
                device ?: return
                // ★ OTG 网卡等非摄像头设备的兜底过滤：MultiCameraClient 已过滤，这里再防御一层，
                //   防止其他调用路径把非摄像头设备带进授权/打开流程
                // ★ USB 网卡/扩展坞网口无条件忽略（摄像头经扩展坞接入时避免被网卡抢占）
                if (CameraUtils.isUsbNetworkDevice(device)) return
                if (!CameraUtils.isUsbCamera(device) && !CameraUtils.isFilterDevice(context, device)) {
                    Logger.i(TAG, "onAttachDev ignored non-camera device: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    return
                }
                context?.let {
                    onUsbProgress(USB_STAGE_FOUND, "检测到 USB 摄像头")
                    // ★ 修复拔插死锁（根因）：旧实现只要「vid+pid 相同」就把 attach 当作重复事件忽略。
                    //   拔插后系统会重新枚举设备：deviceId / deviceName（busnum,devnum）都会变，
                    //   若拔出广播丢失、旧 CameraUVC 残留在 mCameraMap 里，新设备将被永久忽略，
                    //   表现为「插上不弹授权、永远打不开」。
                    //   现在只在「内核节点完全相同」时视为同一条目（真正的重复广播/轮询回放）。
                    val existing = mCameraMap[device.deviceId]
                    val sameNode = (existing != null && existing.device.deviceName == device.deviceName) ||
                        mCameraMap.values.any {
                            it.device.vendorId == device.vendorId &&
                                it.device.productId == device.productId &&
                                it.device.deviceName == device.deviceName
                        }
                    if (sameNode) {
                        val inGuard = mRequestPermission.get() && device.deviceName == mLastAttachName &&
                            SystemClock.elapsedRealtime() - mLastAttachAt < ATTACH_REPLAY_GUARD_MS
                        val current = try {
                            if (mCurrentCamera?.isDone == true && mCurrentCamera?.isCancelled == false) {
                                mCurrentCamera?.get()
                            } else null
                        } catch (_: Throwable) {
                            null
                        }
                        val busy = current != null && (current.isCameraOpened() || current.isCameraOpening())
                        if (busy) {
                            if (inGuard) {
                                // 防抖窗口内的重复回放：忽略
                                Logger.i(TAG, "ignore duplicate attach (camera busy, guard): ${device.deviceName} (${device.productId}/${device.vendorId})")
                                return
                            }
                            // ★ 同一节点、相机忙、但已超出防抖窗口：极可能是拔出广播丢失后
                            //   重插复用了相同的 deviceName，旧会话已失效却仍占用 map(busy)，
                            //   旧实现会永久忽略 → 永远不打不开。现在彻底拆掉陈旧会话重建。
                            Logger.i(TAG, "same-node busy outside guard, rebuild stale session: ${device.deviceName}")
                            val outdated = mCameraMap.filterValues {
                                it.device.vendorId == device.vendorId && it.device.productId == device.productId
                            }
                            outdated.forEach { (key, cam) ->
                                Logger.i(TAG, "drop stale camera: key=$key -> new node ${device.deviceName}")
                                try {
                                    cam.closeCamera()
                                } catch (t: Throwable) {
                                    Logger.w(TAG, "close stale camera failed", t)
                                }
                                cam.setUsbControlBlock(null)
                                mCameraMap.remove(key)
                            }
                            try {
                                mCurrentCamera?.cancel(true)
                            } catch (_: Throwable) {
                            }
                            mCurrentCamera = null
                            generateCamera(it, device).apply {
                                mCameraMap[device.deviceId] = this
                            }
                        } else {
                            Logger.i(TAG, "same-node attach replay, re-run permission flow: ${device.deviceName}")
                        }
                    } else {
                        // 清理同一物理设备的陈旧条目（节点已变化 = 已重新枚举）
                        val outdated = mCameraMap.filterValues {
                            it.device.vendorId == device.vendorId && it.device.productId == device.productId
                        }
                        outdated.forEach { (key, cam) ->
                            Logger.i(TAG, "drop stale camera: key=$key -> new node ${device.deviceName}")
                            try {
                                cam.closeCamera()
                            } catch (t: Throwable) {
                                Logger.w(TAG, "close stale camera failed", t)
                            }
                            cam.setUsbControlBlock(null)
                            mCameraMap.remove(key)
                        }
                        generateCamera(it, device).apply {
                            mCameraMap[device.deviceId] = this
                        }
                    }
                    // Initiate permission request when device insertion is detected
                    // If you want to open the specified camera, you need to override getDefaultCamera()
                    if (mRequestPermission.get() && device.deviceName == mLastAttachName &&
                        SystemClock.elapsedRealtime() - mLastAttachAt < ATTACH_REPLAY_GUARD_MS) {
                        // 同一节点已有授权流程在进行，只拦截它短时间内的重复回放；
                        // 新节点（真拔插后的重新枚举）必须放行，否则永久打不开
                        Logger.i(TAG, "skip attach replay in guard window: ${device.deviceName}")
                        return@let
                    }
                    mLastAttachName = device.deviceName
                    mLastAttachAt = SystemClock.elapsedRealtime()
                    getDefaultCamera()?.apply {
                        if (vendorId == device.vendorId && productId == device.productId) {
                            Logger.i(TAG, "default camera pid: $productId, vid: $vendorId")
                            requestPermission(device)
                        }
                        return@let
                    }
                    requestPermission(device)
                }
            }

            override fun onDetachDec(device: UsbDevice?) {
                device ?: return
                // ★ 非摄像头设备（如 OTG 网卡）拔出不得影响当前摄像头会话
                // ★ USB 网卡/扩展坞网口无条件忽略（摄像头经扩展坞接入时避免被网卡抢占）
                if (CameraUtils.isUsbNetworkDevice(device)) return
                if (!CameraUtils.isUsbCamera(device) && !CameraUtils.isFilterDevice(context, device)) {
                    Logger.i(TAG, "onDetachDec ignored non-camera device: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    return
                }
                onUsbProgress(USB_STAGE_FAILED, "USB 摄像头已断开")
                // ★ 对齐鸿蒙 UvcCamera::Disconnect 释放链（Stop→uvc_close→uvc_unref_device→
                //   uvc_exit→close(fd)）：拔出时必须真正 closeCamera() 触发 UVCCamera.destroy()，
                //   否则 native libuvc 等时取流线程仍持有已死 fd 继续提交 URB →
                //   重插时同一物理设备 uvc_open 抢接口失败（err=-99），并有 SIGSEGV 风险。
                //   旧实现只 setUsbControlBlock(null)，native 句柄与 HandlerThread 全部泄漏。
                val removed = mCameraMap.remove(device.deviceId)
                removed?.apply {
                    try {
                        closeCamera()
                    } catch (t: Throwable) {
                        Logger.w(TAG, "close camera on detach failed", t)
                    }
                    setUsbControlBlock(null)
                }
                mRequestPermission.set(false)
                // ★ 拔出后必须清掉 attach 防抖窗口：否则 5 秒内快速重插时，
                //   同一个 deviceName（如 002/003 拔出后重插仍是 002/003）会被
                //   "skip attach replay in guard window" 拦截 → 永远不弹授权、打不开
                mLastAttachName = null
                mLastAttachAt = 0L
                // ★ 仅当当前 future 指向被拔出的这台相机时才 cancel：
                //   旧实现无条件 cancel(true)，多 UVC 摄像头场景会误伤另一路正在预览的相机
                try {
                    val cur = if (mCurrentCamera?.isDone == true &&
                        mCurrentCamera?.isCancelled == false) {
                        mCurrentCamera?.get()
                    } else null
                    if (cur == null || cur === removed ||
                        cur.device.deviceId == device.deviceId) {
                        mCurrentCamera?.cancel(true)
                        mCurrentCamera = null
                    }
                } catch (e: Exception) {
                    mCurrentCamera = null
                }
                Logger.i(TAG, "onDetachDec: device=${device.deviceName} closed=${removed != null}")
            }

            override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
                device ?: return
                ctrlBlock ?: return
                // ★ 非摄像头设备（如 OTG 网卡）不得进入相机打开流程
                // ★ USB 网卡/扩展坞网口无条件忽略（摄像头经扩展坞接入时避免被网卡抢占）
                if (CameraUtils.isUsbNetworkDevice(device)) return
                if (!CameraUtils.isUsbCamera(device) && !CameraUtils.isFilterDevice(context, device)) {
                    Logger.i(TAG, "onConnectDev ignored non-camera device: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    return
                }
                val ctx = context ?: return
                onUsbProgress(USB_STAGE_CONNECT, "USB 授权通过，正在打开设备")
                // ★ 修复授权成功但无动作：旧实现只查 mCameraMap[device.deviceId]，缺失时静默丢弃
                //   （onAttach 被防抖拦截未建相机、或 detach 误清等）。现在缺失时兜底创建相机，
                //   保证「授权通过」一定能进入打开流程。
                val targetCamera = mCameraMap[device.deviceId] ?: generateCamera(ctx, device).also {
                    Logger.i(TAG, "onConnectDev: camera missing in map, create fallback for ${device.deviceName}")
                    mCameraMap[device.deviceId] = it
                }
                targetCamera.also { camera ->
                    // ★ 修复 USB 重连：同一相机实例已打开或正在打开时忽略重复 connect，
                    //   否则会 cancel 后重新 openCamera → 二次 UVCCamera.open 抢接口失败,
                    //   表现为刚出画面就被关掉。isCameraOpened() 只覆盖「已出画面」，
                    //   isCameraOpening() 覆盖「等待 surface / uvc_open 中」的中间期，
                    //   两者合并才是完整的「相机忙」语义。
                    val current = try {
                        if (mCurrentCamera?.isDone == true) mCurrentCamera?.get() else null
                    } catch (e: Exception) {
                        null
                    }
                    if (current === camera && (camera.isCameraOpened() || camera.isCameraOpening())) {
                        Logger.i(TAG, "ignore duplicate connect, camera busy: ${device.deviceName} opened=${camera.isCameraOpened()} opening=${camera.isCameraOpening()}")
                        return@also
                    }
                    // ★ 只有真正要打开时才绑定控制块：旧实现在“忙”判断之前就覆盖 ctrlBlock，
                    //   重复 connect 会把正在打开会话的 ctrlBlock 换掉
                    camera.setUsbControlBlock(ctrlBlock)
                    try {
                        mCurrentCamera?.cancel(true)
                        mCurrentCamera = null
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    mCurrentCamera = SettableFuture()
                    mCurrentCamera?.set(camera)
                    ensureCameraViewAttached()
                    openCamera(mCameraView)
                    Logger.i(TAG, "camera connection. pid: ${device.productId}, vid: ${device.vendorId}")
                }
            }

            override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
                // ★ 非摄像头设备（如 OTG 网卡）断连不得关闭当前摄像头或误报断开
                if (device != null && CameraUtils.isUsbNetworkDevice(device)) return
                if (device != null && !CameraUtils.isUsbCamera(device) && !CameraUtils.isFilterDevice(context, device)) {
                    Logger.i(TAG, "onDisConnectDec ignored non-camera device: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    return
                }
                onUsbProgress(USB_STAGE_FAILED, "USB 连接已断开")
                closeCamera()
                // ★ 权限被撤销/连接断开同样要从 map 移除并清 ctrlBlock：
                //   否则残留的 CameraUVC 持有失效句柄，下次 onConnectDev 命中
                //   "ignore duplicate connect" 分支后永远无法重新打开
                device?.let { dev ->
                    mCameraMap.remove(dev.deviceId)?.apply {
                        setUsbControlBlock(null)
                    }
                }
                mRequestPermission.set(false)
            }

            override fun onCancelDev(device: UsbDevice?) {
                // ★ 非摄像头设备（如 OTG 网卡）取消授权不得误报 USB 授权失败
                if (device != null && CameraUtils.isUsbNetworkDevice(device)) return
                if (device != null && !CameraUtils.isUsbCamera(device) && !CameraUtils.isFilterDevice(context, device)) {
                    Logger.i(TAG, "onCancelDev ignored non-camera device: ${device.deviceName} (${device.vendorId}/${device.productId})")
                    return
                }
                onUsbProgress(USB_STAGE_FAILED, "USB 授权被拒绝或已取消")
                mRequestPermission.set(false)
                try {
                    mCurrentCamera?.cancel(true)
                    mCurrentCamera = null
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        })
        mCameraClient?.register()
    }

    protected fun unRegisterMultiCamera() {
        mSwitchHandler.removeCallbacksAndMessages(null)
        // ★ 先注销 USB 监听：先拆相机再注销的旧顺序里，拆相机期间新插入的设备
        //   仍会回调 onAttachDev → requestPermission → 又一个 openDevice，
        //   与正在拆除的会话叠在一起，表现为「刚关就被重开」。
        try {
            mCameraClient?.unRegister()
        } catch (_: Throwable) {
        }
        mCameraMap.values.forEach {
            try {
                it.closeCamera()
            } catch (t: Throwable) {
                Logger.w(TAG, "close camera on unregister failed", t)
            }
        }
        mCameraMap.clear()
        try {
            mCurrentCamera?.cancel(true)
        } catch (_: Throwable) {
        }
        mCurrentCamera = null
        mRequestPermission.set(false)
        // 重置 attach 防抖窗口，保证下一次注册后能立即处理真插拔
        mLastAttachName = null
        mLastAttachAt = 0L
        try {
            mCameraClient?.destroy()
        } catch (_: Throwable) {
        }
        mCameraClient = null
    }

    protected fun getDeviceList() = mCameraClient?.getDeviceList()

    /**
     * ★ 确保预览视图仍然挂在相机容器上（修复「YOLO 能识别但屏幕无画面」）。
     *   根因：initView() 只在初始化时把预览视图 addView 进容器一次；DemoFragment 切源时
     *   会 clearAllCameraViews() 把它移除，之后没有任何代码把它挂回去。而 openCamera()
     *   仍然使用这个已脱离窗口的 TextureView —— SurfaceTexture 与显示层解绑后，
     *   EGL 照常渲染、samples 照常取流、YOLO 照常识别（HUD 有结果），但屏幕永远黑屏。
     *   打开相机前调用本方法，视图不在容器中时重新挂载（并置为可见）。
     */
    protected fun ensureCameraViewAttached() {
        val view = mCameraView as? View ?: return
        if (view.parent == null) {
            val container = getCameraViewContainer() ?: return
            // ★ 只挂回预览视图，不清空容器：上层可能已向容器里放了叠加层（OBB/检测框等）
            container.addView(view, getViewLayoutParams(container))
            Logger.i(TAG, "re-attach camera view to container")
        }
        view.visibility = View.VISIBLE
    }

    private fun handleTextureView(textureView: TextureView) {
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surface: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                registerMultiCamera()
            }

            override fun onSurfaceTextureSizeChanged(
                surface: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                surfaceSizeChanged(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                unRegisterMultiCamera()
                // ★ 必须返回 true 让 TextureView 自行释放 SurfaceTexture。
                //   旧实现返回 false 表示「调用方会接管释放」，但本库从未释放它：
                //   结果残留一个已销毁的死纹理，下次 getSurface() 可能复用它，
                //   表现为渲染线程一切正常却没有画面输出。
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            }
        }
    }

    private fun handleSurfaceView(surfaceView: SurfaceView) {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                registerMultiCamera()
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) {
                surfaceSizeChanged(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                unRegisterMultiCamera()
            }
        })
    }

    /**
     * Get current opened camera
     *
     * @return current camera, see [MultiCameraClient.ICamera]
     */
    protected fun getCurrentCamera(): MultiCameraClient.ICamera? {
        return try {
            mCurrentCamera?.get(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Request permission
     *
     * @param device see [UsbDevice]
     */
    protected fun requestPermission(device: UsbDevice?) {
        // ★ 已授权直接进入「打开设备」阶段：旧实现无条件先报「正在请求授权」，
        //   对系统已记住授权的设备（冷启动常见）会在 HUD 上误导性闪现 [2/4]
        val hasPermission = try {
            device != null && (context?.getSystemService(Context.USB_SERVICE) as? UsbManager)
                ?.hasPermission(device) == true
        } catch (_: Throwable) {
            false
        }
        if (hasPermission) {
            onUsbProgress(USB_STAGE_CONNECT, "USB 已授权，正在打开设备")
        } else {
            onUsbProgress(USB_STAGE_REQUEST, "正在请求 USB 授权")
        }
        mRequestPermission.set(true)
        mCameraClient?.requestPermission(device)
    }

    /**
     * ★ USB 接入进度回调（供上层展示分阶段 loading 提示）。
     *   运行在调用方线程（USBMonitor 工作线程/主线程），上层应自行 post 到主线程。
     *
     * @param stage [USB_STAGE_FOUND] / [USB_STAGE_REQUEST] / [USB_STAGE_CONNECT] /
     *              [USB_STAGE_OPENING] / [USB_STAGE_FAILED]
     * @param msg   阶段描述
     */
    protected open fun onUsbProgress(stage: Int, msg: String) {}

    /**
     * Generate camera
     *
     * @param ctx context [Context]
     * @param device Usb device, see [UsbDevice]
     * @return Inheritor assignment camera api policy
     */
    protected open fun generateCamera(ctx: Context, device: UsbDevice): MultiCameraClient.ICamera {
        return CameraUVC(ctx, device)
    }

    /**
     * Get default camera
     *
     * @return Open camera by default, should be [UsbDevice]
     */
    protected open fun getDefaultCamera(): UsbDevice? = null

    /**
     * Capture image
     *
     * @param callBack capture status, see [ICaptureCallBack]
     * @param savePath custom image path
     */
    protected fun captureImage(callBack: ICaptureCallBack, savePath: String? = null) {
        getCurrentCamera()?.captureImage(callBack, savePath)
    }

    /**
     * Switch camera
     *
     * @param usbDevice camera usb device
     */
    protected fun switchCamera(usbDevice: UsbDevice) {
        // ★ 打开中不切：isCameraOpened() 在等待 surface 的 2s 空窗期内仍为 false，
        //   此时调 switchCamera 会先把正在建立的会话拆掉，导致永远开不起来。
        if (isCameraOpening()) {
            Logger.i(TAG, "switchCamera ignored, camera is opening: ${usbDevice.deviceName}")
            return
        }
        val current = getCurrentCamera()
        // ★ 首次打开/无已打开会话：没有相机需要内核释放接口，立即申请权限即可。
        //   旧实现无论是否有会话都固定 postDelayed 500ms，冷启动首次连接被白白拖延半秒。
        if (current == null || !current.isCameraOpened()) {
            mSwitchHandler.removeCallbacksAndMessages(null)
            if (!isAdded || isDetached) return
            requestPermission(usbDevice)
            return
        }
        current.closeCamera()
        // ★ 旧实现在主线程 Thread.sleep(500) 等内核释放接口：切换摄像头时直接卡 UI，
        //   连续切换还会叠加多次 sleep → ANR。改为 postDelayed 异步等待，
        //   延时量不变（500ms 足够内核 release interface），主线程零阻塞。
        mSwitchHandler.removeCallbacksAndMessages(null)
        mSwitchHandler.postDelayed({
            if (!isAdded || isDetached) return@postDelayed
            requestPermission(usbDevice)
        }, SWITCH_CAMERA_DELAY_MS)
    }

    /**
     * Is camera opened
     *
     * @return camera open status
     */
    protected fun isCameraOpened() = getCurrentCamera()?.isCameraOpened()  ?: false

    /**
     * 相机是否正在打开中（已请求但尚未出画面）。
     *
     * 用于避开“打开中”的空窗期：此期间 isCameraOpened() 仍为 false，
     * 若上层据此再调一次 switchCamera / doOpenUsbManual，会先把正在建立的
     * 会话 closeCamera 掉再重新申请权限，永远开不起来。
     */
    protected fun isCameraOpening() = getCurrentCamera()?.isCameraOpening() ?: false

    /**
     * Update resolution
     *
     * @param width camera preview width
     * @param height camera preview height
     */
    protected fun updateResolution(width: Int, height: Int) {
        getCurrentCamera()?.updateResolution(width, height)
    }

    /**
     * Get all preview sizes
     *
     * @param aspectRatio preview size aspect ratio,
     *                      null means getting all preview sizes
     */
    protected fun getAllPreviewSizes(aspectRatio: Double? = null) = getCurrentCamera()?.getAllPreviewSizes(aspectRatio)

    /**
     * Start capture H264 & AAC only
     */
    protected fun captureStreamStart() {
        getCurrentCamera()?.captureStreamStart()
    }

    /**
     * Stop capture H264 & AAC only
     */
    protected fun captureStreamStop() {
        getCurrentCamera()?.captureStreamStop()
    }

    /**
     * Add encode data call back
     *
     * @param callBack encode data call back, see [IEncodeDataCallBack]
     */
    protected fun setEncodeDataCallBack(callBack: IEncodeDataCallBack) {
        getCurrentCamera()?.setEncodeDataCallBack(callBack)
    }

    /**
     * Add preview data call back
     *
     * @param callBack preview data call back, see [IPreviewDataCallBack]
     */
    protected fun addPreviewDataCallBack(callBack: IPreviewDataCallBack) {
        getCurrentCamera()?.addPreviewDataCallBack(callBack)
    }

    /**
     * Remove preview data call back
     *
     * @param callBack preview data call back, see [IPreviewDataCallBack]
     */
    fun removePreviewDataCallBack(callBack: IPreviewDataCallBack) {
        getCurrentCamera()?.removePreviewDataCallBack(callBack)
    }

    /**
     * Capture video start
     *
     * @param callBack capture status, see [ICaptureCallBack]
     * @param path custom save path
     * @param durationInSec divided record duration time in seconds
     */
    protected fun captureVideoStart(callBack: ICaptureCallBack, path: String ?= null, durationInSec: Long = 0L) {
        getCurrentCamera()?.captureVideoStart(callBack, path, durationInSec)
    }

    /**
     * Capture video stop
     */
    protected fun captureVideoStop() {
        getCurrentCamera()?.captureVideoStop()
    }

    /**
     * Capture audio start
     *
     * @param callBack capture status, see [ICaptureCallBack]
     * @param path custom save path
     */
    protected fun captureAudioStart(callBack: ICaptureCallBack, path: String ?= null) {
        getCurrentCamera()?.captureAudioStart(callBack, path)
    }

    /**
     * Capture audio stop
     */
    protected fun captureAudioStop() {
        getCurrentCamera()?.captureAudioStop()
    }

    /**
     * Start play mic
     *
     * @param callBack play mic in real-time, see [IPlayCallBack]
     */
    protected fun startPlayMic(callBack: IPlayCallBack? = null) {
        getCurrentCamera()?.startPlayMic(callBack)
    }

    /**
     * Stop play mic
     */
    protected fun stopPlayMic() {
        getCurrentCamera()?.stopPlayMic()
    }

    /**
     * Get current preview size
     *
     * @return camera preview size, see [PreviewSize]
     */
    protected fun getCurrentPreviewSize(): PreviewSize? {
        return getCurrentCamera()?.getCameraRequest()?.let {
            PreviewSize(it.previewWidth, it.previewHeight)
        }
    }

    /**
     * Rotate camera angle
     *
     * @param type rotate angle, null means rotating nothing
     * see [RotateType.ANGLE_90], [RotateType.ANGLE_270],...etc.
     */
    protected fun setRotateType(type: RotateType) {
        getCurrentCamera()?.setRotateType(type)
    }

    /***********************************************************************************************/
    /*********************************Camera parameter control *************************************/
    /**
     * Send camera command of uvc camera
     *
     * @param command hex value
     * @return control result
     */
    protected fun sendCameraCommand(command: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.sendCameraCommand(command)
        }
    }

    /**
     * Set auto focus
     *
     * @param focus
     */
    protected fun setAutoFocus(focus: Boolean) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setAutoFocus(focus)
        }
    }

    /**
     * Get auto focus
     *
     * @return is camera auto focus opened
     */
    protected fun getAutoFocus(): Boolean? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let false
            }
            camera.getAutoFocus()
        }
    }

    /**
     * Reset auto focus
     */
    protected fun resetAutoFocus() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetAutoFocus()
        }
    }



    /**
     * Set brightness
     *
     * @param brightness camera brightness
     */
    protected fun setBrightness(brightness: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setBrightness(brightness)
        }
    }

    /**
     * Get brightness
     *
     * @return current brightness value
     */
    protected fun getBrightness(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getBrightness()
        }
    }

    /**
     * Reset brightness
     */
    protected fun resetBrightness() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetBrightness()
        }
    }

    /**
     * Set contrast
     *
     * @param contrast camera contrast
     */
    protected fun setContrast(contrast: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setContrast(contrast)
        }
    }

    /**
     * Get contrast
     *
     * @return current contrast value
     */
    protected fun getContrast(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getContrast()
        }
    }

    /**
     * Reset contrast
     */
    protected fun resetContrast() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetContrast()
        }
    }

    /**
     * Set gain
     *
     * @param gain camera gain
     */
    protected fun setGain(gain: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setGain(gain)
        }
    }

    /**
     * Get gain
     *
     * @return current gain value
     */
    protected fun getGain(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getGain()
        }
    }

    /**
     * Reset gain
     */
    protected fun resetGain() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetGain()
        }
    }

    /**
     * Set gamma
     *
     * @param gamma camera gamma
     */
    protected fun setGamma(gamma: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setGamma(gamma)
        }
    }

    /**
     * Get gamma
     *
     * @return current gamma value
     */
    protected fun getGamma(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getGamma()
        }
    }

    /**
     * Reset gamma
     */
    protected fun resetGamma() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetGamma()
        }
    }

    /**
     * Set hue
     *
     * @param hue camera hue
     */
    protected fun setHue(hue: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setHue(hue)
        }
    }

    /**
     * Get hue
     *
     * @return current hue value
     */
    protected fun getHue(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getHue()
        }
    }

    /**
     * Reset hue
     */
    protected fun resetHue() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetHue()
        }
    }

    /**
     * Set zoom
     *
     * @param zoom camera zoom
     */
    protected fun setZoom(zoom: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setZoom(zoom)
        }
    }

    /**
     * Get hue
     *
     * @return current hue value
     */
    protected fun getZoom(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getZoom()
        }
    }

    /**
     * Reset hue
     */
    protected fun resetZoom() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetZoom()
        }
    }

    /**
     * Set sharpness
     *
     * @param sharpness camera sharpness
     */
    protected fun setSharpness(sharpness: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setSharpness(sharpness)
        }
    }

    /**
     * Get sharpness
     *
     * @return current sharpness value
     */
    protected fun getSharpness(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getSharpness()
        }
    }

    /**
     * Reset sharpness
     */
    protected fun resetSharpness() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetSharpness()
        }
    }

    /**
     * Set saturation
     *
     * @param saturation camera saturation
     */
    protected fun setSaturation(saturation: Int) {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.setSaturation(saturation)
        }
    }

    /**
     * Get saturation
     *
     * @return current saturation value
     */
    protected fun getSaturation(): Int? {
        return getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return@let null
            }
            camera.getSaturation()
        }
    }

    /**
     * Reset saturation
     */
    protected fun resetSaturation() {
        getCurrentCamera()?.let { camera ->
            if (camera !is CameraUVC) {
                return
            }
            camera.resetSaturation()
        }
    }

    protected fun openCamera(st: IAspectRatio? = null) {
        when (st) {
            is TextureView, is SurfaceView -> {
                st
            }
            else -> {
                null
            }
        }.apply {
            getCurrentCamera()?.openCamera(this, getCameraRequest())
            getCurrentCamera()?.setCameraStateCallBack(this@CameraFragment)
            onUsbProgress(USB_STAGE_OPENING, "正在等待画面输出")
        }
    }

    protected fun closeCamera() {
        getCurrentCamera()?.closeCamera()
    }

    private fun surfaceSizeChanged(surfaceWidth: Int, surfaceHeight: Int) {
        getCurrentCamera()?.setRenderSize(surfaceWidth, surfaceHeight)
    }

    private fun getViewLayoutParams(viewGroup: ViewGroup): ViewGroup.LayoutParams {
        return when(viewGroup) {
            is FrameLayout -> {
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    getGravity()
                )
            }
            is LinearLayout -> {
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    gravity = getGravity()
                }
            }
            is RelativeLayout -> {
                RelativeLayout.LayoutParams(
                    RelativeLayout.LayoutParams.MATCH_PARENT,
                    RelativeLayout.LayoutParams.MATCH_PARENT
                ).apply{
                    when(getGravity()) {
                        Gravity.TOP -> {
                            addRule(RelativeLayout.ALIGN_PARENT_TOP, RelativeLayout.TRUE)
                        }
                        Gravity.BOTTOM -> {
                            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM, RelativeLayout.TRUE)
                        }
                        else -> {
                            addRule(RelativeLayout.CENTER_HORIZONTAL, RelativeLayout.TRUE)
                            addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE)
                        }
                    }
                }
            }
            else -> throw IllegalArgumentException("Unsupported container view, " +
                    "you can use FrameLayout or LinearLayout or RelativeLayout")
        }
    }

    /**
     * Get camera view
     *
     * @return CameraView, such as AspectRatioTextureView etc.
     */
    protected abstract fun getCameraView(): IAspectRatio?

    /**
     * Get camera view container
     *
     * @return camera view container, such as FrameLayout ect
     */
    protected abstract fun getCameraViewContainer(): ViewGroup?

    /**
     * Camera render view show gravity
     */
    protected open fun getGravity() = Gravity.CENTER

    protected open fun getCameraRequest(): CameraRequest {
        return CameraRequest.Builder()
            .setPreviewWidth(640)
            .setPreviewHeight(480)
            .setRenderMode(CameraRequest.RenderMode.OPENGL)
            .setDefaultRotateType(RotateType.ANGLE_0)
            .setAudioSource(CameraRequest.AudioSource.SOURCE_SYS_MIC)
            .setPreviewFormat(CameraRequest.PreviewFormat.FORMAT_MJPEG)
            .setAspectRatioShow(true)
            .setCaptureRawImage(false)
            .setRawPreviewData(false)
            .create()
    }

    companion object {
        private const val TAG = "CameraFragment"
        /** ★ 切换摄像头时等待内核 release interface 的延时（原主线程 sleep 时长） */
        private const val SWITCH_CAMERA_DELAY_MS = 500L

        /** ★ USB 接入进度阶段（onUsbProgress 回调） */
        const val USB_STAGE_IDLE = 0
        const val USB_STAGE_FOUND = 1      // 检测到设备，准备请求授权
        const val USB_STAGE_REQUEST = 2    // 正在请求系统授权
        const val USB_STAGE_CONNECT = 3    // 授权通过，正在打开设备
        const val USB_STAGE_OPENING = 4    // 已打开设备，等待首帧画面
        const val USB_STAGE_FAILED = -1    // 失败/取消/断开（附原因）
    }
}