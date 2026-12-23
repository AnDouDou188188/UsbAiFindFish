package com.ayf.ausbc.camera

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.provider.MediaStore
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import com.ayf.ausbc.MultiCameraClient
import com.ayf.ausbc.MultiCameraClient.Companion.CAPTURE_TIMES_OUT_SEC
import com.ayf.ausbc.MultiCameraClient.Companion.MAX_NV21_DATA
import com.ayf.ausbc.callback.ICameraStateCallBack
import com.ayf.ausbc.callback.ICaptureCallBack
import com.ayf.ausbc.callback.IPreviewDataCallBack
import com.ayf.ausbc.camera.bean.CameraRequest
import com.ayf.ausbc.camera.bean.PreviewSize
import com.ayf.ausbc.utils.CameraUtils
import com.ayf.ausbc.utils.Logger
import com.ayf.ausbc.utils.MediaUtils
import com.ayf.ausbc.utils.Utils
import com.ayf.uvc.IFrameCallback
import com.ayf.uvc.UVCCamera
import java.io.File
import java.util.concurrent.TimeUnit

class CameraUVC(ctx: Context, device: UsbDevice) : MultiCameraClient.ICamera(ctx, device) {

    private var mUvcCamera: UVCCamera? = null

    /**
     * ★ 序列化 open/close 原生调用：旧 HandlerThread 未退出的 open 与新线程的 open/close
     *   并发会争抢同一台 UVC 设备的 streaming 接口（native 报 err=-99，画面打不开）。
     */
    private val mCameraIoLock = Any()

    private val mCameraPreviewSize by lazy {
        arrayListOf<PreviewSize>()
    }

    private val frameCallBack = IFrameCallback { frame ->
        frame?.apply {

            frame.position(0)
            val data = ByteArray(capacity())
            get(data)
            mCameraRequest?.apply {
                if (data.size != previewWidth * previewHeight * 3 / 2) {
                    return@IFrameCallback
                }
                // ★ 录像中才开启 native 帧叠加(时间+识别框含距离)；停止录像自动关闭
                try {
                    UVCCamera.setVideoOverlayEnabled(isRecording())
                } catch (_: Throwable) {
                }
                mPreviewDataCbList.forEach { cb ->
                    cb?.onPreviewData(data, previewWidth, previewHeight, IPreviewDataCallBack.DataFormat.NV21)
                }
                if (mNV21DataQueue.size >= MAX_NV21_DATA) {
                    mNV21DataQueue.removeLast()
                }
                mNV21DataQueue.offerFirst(data)
                putVideoData(data)
            }
        }
    }


    override fun getAllPreviewSizes(aspectRatio: Double?): MutableList<PreviewSize> {
        val previewSizeList = arrayListOf<PreviewSize>()
        val isMjpegFormat = mCameraRequest?.previewFormat == CameraRequest.PreviewFormat.FORMAT_MJPEG
        if (isMjpegFormat && (mUvcCamera?.supportedSizeList?.isNotEmpty() == true)) {
            mUvcCamera?.supportedSizeList
        } else {
            mUvcCamera?.getSupportedSizeList(UVCCamera.FRAME_FORMAT_YUYV)
        }?.let { sizeList ->
            if (sizeList.size > mCameraPreviewSize.size) {
                mCameraPreviewSize.clear()
                sizeList.forEach { size ->
                    val width = size.width
                    val height = size.height
                    mCameraPreviewSize.add(PreviewSize(width, height))
                }
            }
            if (Utils.debugCamera) {
                Logger.i(TAG, "aspect ratio = $aspectRatio, supportedSizeList = $sizeList")
            }
            mCameraPreviewSize
        }?.onEach { size ->
            val width = size.width
            val height = size.height
            val ratio = width.toDouble() / height
            if (aspectRatio == null || aspectRatio == ratio) {
                previewSizeList.add(PreviewSize(width, height))
            }
        }
        return previewSizeList
    }

    /**
     * ★ 打开 UVC 设备（最多 3 次重试）：
     *   拔出重插/重连时内核释放接口存在延迟，首次 open 可能撞 BUSY（libuvc 现已正确保留 -6），
     *   native 内部先退避 5×120ms，仍失败再等待 250/600ms 重试；
     *   最后一次失败后不再白等，直接返回 false（由上层上报 ERROR 并清理）。
     */
    private fun openUvcCamera(): Boolean {
        val retryDelays = longArrayOf(250L, 600L)
        for (attempt in 0..retryDelays.size) {
            try {
                mUvcCamera = UVCCamera().apply {
                    open(mCtrlBlock)
                }
                return true
            } catch (t: Throwable) {
                Logger.e(TAG, "open uvc camera failed, attempt=${attempt + 1}", t)
                try {
                    mUvcCamera?.destroy()
                } catch (_: Throwable) {
                }
                mUvcCamera = null
                if (attempt < retryDelays.size) {
                    try {
                        Thread.sleep(retryDelays[attempt])
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        closeCamera()
        return false
    }

    override fun <T> openCameraInternal(cameraView: T) {
        synchronized(mCameraIoLock) {
            openCameraInternalLocked(cameraView)
        }
    }

    private fun <T> openCameraInternalLocked(cameraView: T) {
        UVCCamera.setAssetManager(ctx.assets)
        if (Utils.isTargetSdkOverP(ctx) && !CameraUtils.hasCameraPermission(ctx)) {
            closeCamera()
            postStateEvent(ICameraStateCallBack.State.ERROR, "Has no CAMERA permission.")
            Logger.e(TAG, "open camera failed, need Manifest.permission.CAMERA permission when targetSdk>=28")
            return
        }
        if (mCtrlBlock == null) {
            closeCamera()
            postStateEvent(ICameraStateCallBack.State.ERROR, "Usb control block can not be null ")
            return
        }
        val request = mCameraRequest!!
        // ★ 记录本次打开对应的代际号：若打开期间父类已下发 closeCamera()/新一轮 open，
        //   则不能把已过期的 native 会话报成 OPENED（否则旧会话占接口、界面瞬闪已打开又关闭）
        val openGeneration = mCameraGeneration
        // ★ 修复 USB 重连：打开前必须销毁旧实例——旧 libusb 句柄未释放时，
        //   同一设备再次 open 会 claim interface 冲突（native 报 err=-99）
        try {
            mUvcCamera?.destroy()
        } catch (t: Throwable) {
            Logger.w(TAG, "destroy previous uvc camera failed", t)
        }
        mUvcCamera = null
        if (!openUvcCamera()) {
            postStateEvent(ICameraStateCallBack.State.ERROR, "open camera failed")
            return
        }
        if (openGeneration != mCameraGeneration) {
            Logger.i(TAG, "open camera aborted: generation $openGeneration -> $mCameraGeneration")
            try { mUvcCamera?.stopPreview() } catch (_: Throwable) {}
            try { mUvcCamera?.destroy() } catch (_: Throwable) {}
            mUvcCamera = null
            isPreviewed = false
            return
        }

        var previewSize = getSuitableSize(request.previewWidth, request.previewHeight).apply {
            mCameraRequest!!.previewWidth = width
            mCameraRequest!!.previewHeight = height
        }
        val previewFormat = if (mCameraRequest?.previewFormat == CameraRequest.PreviewFormat.FORMAT_YUYV) {
            UVCCamera.FRAME_FORMAT_YUYV
        } else {
            UVCCamera.FRAME_FORMAT_MJPEG
        }
        try {
            Logger.i(TAG, "getSuitableSize: $previewSize")
            if (!isPreviewSizeSupported(previewSize)) {
                closeCamera()
                postStateEvent(ICameraStateCallBack.State.ERROR, "unsupported preview size")
                Logger.e(TAG, "open camera failed, preview size($previewSize) unsupported-> ${mUvcCamera?.supportedSizeList}")
                return
            }
            initEncodeProcessor(previewSize.width, previewSize.height)
            mUvcCamera?.setPreviewSize(
                previewSize.width,
                previewSize.height,
                MIN_FS,
                MAX_FPS,
                previewFormat,
                UVCCamera.DEFAULT_BANDWIDTH
            )
        } catch (e: Exception) {
            try {
                previewSize = getSuitableSize(request.previewWidth, request.previewHeight).apply {
                    mCameraRequest!!.previewWidth = width
                    mCameraRequest!!.previewHeight = height
                }
                if (!isPreviewSizeSupported(previewSize)) {
                    postStateEvent(ICameraStateCallBack.State.ERROR, "unsupported preview size")
                    closeCamera()
                    Logger.e(TAG, "open camera failed, preview size($previewSize) unsupported-> ${mUvcCamera?.supportedSizeList}")
                    return
                }
                Logger.e(TAG, " setPreviewSize failed(format is $previewFormat), try to use other format...")
                mUvcCamera?.setPreviewSize(
                    previewSize.width,
                    previewSize.height,
                    MIN_FS,
                    MAX_FPS,
                    if (previewFormat == UVCCamera.FRAME_FORMAT_YUYV) {
                        UVCCamera.FRAME_FORMAT_MJPEG
                    } else {
                        UVCCamera.FRAME_FORMAT_YUYV
                    },
                    UVCCamera.DEFAULT_BANDWIDTH
                )
            } catch (e: Exception) {
                closeCamera()
                postStateEvent(ICameraStateCallBack.State.ERROR, "err: ${e.localizedMessage}")
                Logger.e(TAG, " setPreviewSize failed, even using yuv format", e)
                return
            }
        }
        if (!isNeedGLESRender || mCameraRequest!!.isRawPreviewData || mCameraRequest!!.isCaptureRawImage) {
            mUvcCamera?.setFrameCallback(frameCallBack, UVCCamera.PIXEL_FORMAT_YUV420SP)
        }

        when (cameraView) {
            is Surface -> mUvcCamera?.setPreviewDisplay(cameraView)
            is SurfaceTexture -> mUvcCamera?.setPreviewTexture(cameraView)
            is SurfaceView -> mUvcCamera?.setPreviewDisplay(cameraView.holder)
            is TextureView -> mUvcCamera?.setPreviewTexture(cameraView.surfaceTexture)
            else -> throw IllegalStateException("Only support Surface or SurfaceTexture or SurfaceView or TextureView or GLSurfaceView--$cameraView")
        }
        mUvcCamera?.autoFocus = true
        mUvcCamera?.autoWhiteBlance = true
        mUvcCamera?.startPreview()

        mUvcCamera?.updateCameraParams()

        isPreviewed = true
        postStateEvent(ICameraStateCallBack.State.OPENED)
        if (Utils.debugCamera) {
            Logger.i(TAG, " start preview, name = ${device.deviceName}, preview=$previewSize")
        }

        // 后台线程加载 YOLO
        Thread {
            try {
                val ok = UVCCamera.initYolo()
                Logger.i(TAG, "YOLO init result = $ok")
            } catch (e: Throwable) {
                Logger.e(TAG, "YOLO init failed", e)
            }
        }.start()
    }

    override fun closeCameraInternal() {
        // ★ 关闭时同步关掉帧叠加，避免下轮打开前残留
        try {
            UVCCamera.setVideoOverlayEnabled(false)
        } catch (_: Throwable) {
        }
        synchronized(mCameraIoLock) {
            closeCameraInternalLocked()
        }
    }

    private fun closeCameraInternalLocked() {
        postStateEvent(ICameraStateCallBack.State.CLOSED)
        isPreviewed = false
        releaseEncodeProcessor()

        Thread {
            try {
                UVCCamera.releaseYolo()
            } catch (e: Throwable) {
                Logger.e(TAG, "YOLO release failed", e)
            }
        }.start()

        // ★ 对齐鸿蒙 UvcCamera::Disconnect 释放顺序：先 Stop()（uvc_stop_streaming 停等时 URB）
        //   再 destroy（uvc_close → uvc_unref_device → close(fd) → 释放 C++ 对象）。
        //   设备已拔出时 fd 已死，若不先停流，libuvc 取流线程可能正在回调中对
        //   已释放的 device_handle 解引用 → SIGSEGV。两步均 try/catch 兜底，
        //   保证任何一步抛异常都不会阻断后续释放。
        try {
            mUvcCamera?.stopPreview()
        } catch (t: Throwable) {
            Logger.w(TAG, "stopPreview on close failed (device may be already unplugged)", t)
        }
        try {
            mUvcCamera?.destroy()
        } catch (t: Throwable) {
            Logger.w(TAG, "destroy uvc camera failed", t)
        }
        mUvcCamera = null
        if (Utils.debugCamera) {
            Logger.i(TAG, " stop preview, name = ${device.deviceName}")
        }
    }

    override fun captureImageInternal(savePath: String?, callback: ICaptureCallBack) {
        mSaveImageExecutor.submit {
            if (!CameraUtils.hasStoragePermission(ctx)) {
                mMainHandler.post { callback.onError("have no storage permission") }
                Logger.e(TAG, "open camera failed, have no storage permission")
                return@submit
            }
            if (!isPreviewed) {
                mMainHandler.post { callback.onError("camera not previewing") }
                Logger.i(TAG, "captureImageInternal failed, camera not previewing")
                return@submit
            }
            val data = mNV21DataQueue.pollFirst(CAPTURE_TIMES_OUT_SEC, TimeUnit.SECONDS)
            if (data == null) {
                mMainHandler.post { callback.onError("Times out") }
                Logger.i(TAG, "captureImageInternal failed, times out.")
                return@submit
            }
            mMainHandler.post { callback.onBegin() }
            val date = mDateFormat.format(System.currentTimeMillis())
            val title = savePath ?: "IMG_AUSBC_$date"
            val displayName = savePath ?: "$title.jpg"
            val path = savePath ?: "$mCameraDir/$displayName"
            val location = Utils.getGpsLocation(ctx)
            val width = mCameraRequest!!.previewWidth
            val height = mCameraRequest!!.previewHeight
            // ★ 成片叠绘：时间 + 识别框(含距离)，与预览画面保持一致
            try {
                UVCCamera.drawOverlayOnNv21(data, width, height)
            } catch (t: Throwable) {
                Logger.w(TAG, "draw overlay on photo failed", t)
            }
            val ret = MediaUtils.saveYuv2Jpeg(path, data, width, height)
            if (!ret) {
                val file = File(path)
                if (file.exists()) file.delete()
                mMainHandler.post { callback.onError("save yuv to jpeg failed.") }
                Logger.w(TAG, "save yuv to jpeg failed.")
                return@submit
            }
            // ★ 上架合规：私有目录写入成功后导出到系统相册（MediaStore，Android 10+ 无需存储权限）
            MediaUtils.exportToGallery(ctx, File(path), false)
            mMainHandler.post { callback.onComplete(path) }
        }
    }

    // ============================================================
    // 检测功能转发
    // ============================================================

    fun getLastDetections(): String {
        return try {
            UVCCamera.getDetections() ?: ""
        } catch (e: Throwable) {
            ""
        }
    }

    // 识别开关
    fun setRecognizeEnabled(enabled: Boolean) = UVCCamera.setRecognizeEnabled(enabled)
    fun isRecognizeEnabled(): Boolean = UVCCamera.isRecognizeEnabled()

    // 识别置信度
    fun setRecognizeConfidence(confidence: Float) {
        UVCCamera.nativeSetRecognizeConfidence(confidence)
    }
    fun getRecognizeConfidence(): Float = UVCCamera.nativeGetRecognizeConfidence()
    // ★★★ 新增：输入尺寸 320 / 640 ★★★
    fun setInputSize(size: Int) = UVCCamera.setInputSize(size)
    fun getInputSize(): Int = UVCCamera.getInputSize()
    // 数字变焦
    fun setZoomScale(scale: Float) {
        UVCCamera.nativeSetZoomScale(scale)
    }
    fun getZoomScale(): Float = UVCCamera.nativeGetZoomScale()

    // 曲面纠正 / 物体距离
    fun setFisheyeEnabled(enabled: Boolean) = UVCCamera.setFisheyeEnabled(enabled)
    fun isFisheyeEnabled(): Boolean = UVCCamera.isFisheyeEnabled()
    fun setFisheyeStrength(strength: Float) = UVCCamera.setFisheyeStrength(strength)
    fun setDistanceEnabled(enabled: Boolean) = UVCCamera.setDistanceEnabled(enabled)
    fun isDistanceEnabled(): Boolean = UVCCamera.isDistanceEnabled()
    fun setCameraFov(fovDeg: Float) = UVCCamera.setCameraFov(fovDeg)
    fun getCameraFov(): Float = UVCCamera.getCameraFov()

    // 水面 / 浑浊度
    fun isWater(): Boolean = UVCCamera.nativeIsWater()
    fun getWaterConfidence(): Float = UVCCamera.nativeGetWaterConfidence()
    fun getWaterTurbidity(): Float = UVCCamera.nativeGetWaterTurbidity()

    // 运动检测
    fun getMotionLevel(): Float = UVCCamera.getMotionLevel()
    fun setMotionThreshold(threshold: Float) = UVCCamera.setMotionThreshold(threshold)
    fun getMotionThreshold(): Float = UVCCamera.getMotionThreshold()
    fun setMotionEnabled(enabled: Boolean) = UVCCamera.setMotionEnabled(enabled)
    fun isMotionEnabled(): Boolean = UVCCamera.isMotionEnabled()

    // 水深检测
    fun getDepthCm(): Float = UVCCamera.getDepthCm()
    fun setDepthEnabled(enabled: Boolean) = UVCCamera.setDepthEnabled(enabled)
    fun isDepthEnabled(): Boolean = UVCCamera.isDepthEnabled()
    fun setDepthMaxCm(maxCm: Float) = UVCCamera.setDepthMaxCm(maxCm)
    fun getDepthMaxCm(): Float = UVCCamera.getDepthMaxCm()
    // ============================================================
    // 其他功能
    // ============================================================

    fun isMicSupported() = CameraUtils.isCameraContainsMic(this.device)

    fun sendCameraCommand(command: Int) {
        mCameraHandler?.post { mUvcCamera?.sendCommand(command) }
    }

    fun setAutoFocus(enable: Boolean) { mUvcCamera?.autoFocus = enable }
    fun getAutoFocus() = mUvcCamera?.autoFocus
    fun resetAutoFocus() { mUvcCamera?.resetFocus() }
    fun setAutoWhiteBalance(autoWhiteBalance: Boolean) { mUvcCamera?.autoWhiteBlance = autoWhiteBalance }
    fun getAutoWhiteBalance() = mUvcCamera?.autoWhiteBlance
    fun setZoom(zoom: Int) { mUvcCamera?.zoom = zoom }
    fun getZoom() = mUvcCamera?.zoom
    fun resetZoom() { mUvcCamera?.resetZoom() }
    fun setGain(gain: Int) { mUvcCamera?.gain = gain }
    fun getGain() = mUvcCamera?.gain
    fun resetGain() { mUvcCamera?.resetGain() }
    fun setGamma(gamma: Int) { mUvcCamera?.gamma = gamma }
    fun getGamma() = mUvcCamera?.gamma
    fun resetGamma() { mUvcCamera?.resetGamma() }
    fun setBrightness(brightness: Int) { mUvcCamera?.brightness = brightness }
    fun getBrightness() = mUvcCamera?.brightness
    fun getBrightnessMax() = mUvcCamera?.brightnessMax
    fun getBrightnessMin() = mUvcCamera?.brightnessMin
    fun resetBrightness() { mUvcCamera?.resetBrightness() }
    fun setContrast(contrast: Int) { mUvcCamera?.contrast = contrast }
    fun getContrast() = mUvcCamera?.contrast
    fun resetContrast() { mUvcCamera?.resetContrast() }
    fun setSharpness(sharpness: Int) { mUvcCamera?.sharpness = sharpness }
    fun getSharpness() = mUvcCamera?.sharpness
    fun resetSharpness() { mUvcCamera?.resetSharpness() }
    fun setSaturation(saturation: Int) { mUvcCamera?.saturation = saturation }
    fun getSaturation() = mUvcCamera?.saturation
    fun resetSaturation() { mUvcCamera?.resetSaturation() }
    fun setHue(hue: Int) { mUvcCamera?.hue = hue }
    fun getHue() = mUvcCamera?.hue
    fun resetHue() { mUvcCamera?.resetHue() }

    companion object {
        private const val TAG = "CameraUVC"
        private const val MIN_FS = 1
        // ★ 优化⑨：帧率降到 30fps（GPU 省电约 50%）
        private const val MAX_FPS = 30
    }
}