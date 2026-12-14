package com.ayf.ausbc.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.ayf.ausbc.utils.Logger
import com.ayf.uvc.UVCCamera
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * 手机前后摄像头控制器（Camera2）
 *
 * 检测方案（100% 兼容）：
 *  - 只用单个预览 Surface（SurfaceTexture）
 *  - 检测帧用 TextureView.getBitmap(w, h) 在【主线程】采样（4fps）
 *  - 强制 ARGB_8888，避免 RGB_565 等格式导致 copyPixelsToBuffer 溢出
 *  - 不依赖 ImageReader / YUV → 三星等设备不再 session 失败
 *
 * 切换稳定性：
 *  - generation 计数：过期回调直接丢弃
 *  - findCameraId 容错：camera service 未就绪时返回 null 而不抛异常
 *  - open 重试：cameraIdList 暂时为空时最多重试 5 次
 *  - close 阻塞等待：join(800) 确保旧 camera 彻底释放后再开新的
 */
class PhoneCameraController(
    private val context: Context,
    private val textureView: TextureView,
) {
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isFront = false
    var isPreviewing = false
        private set

    // ★ 每次 open/close 递增；回调携带的 generation 不等于当前值就丢弃
    @Volatile private var generation = 0

    // 检测帧尺寸
    var detectWidth: Int = DETECT_W
        private set
    var detectHeight: Int = DETECT_H
        private set

    // ★ 当前预览分辨率（open 时按设备输出尺寸选定）与设备支持的最大分辨率，
    //   供底部变焦信息行展示（对齐鸿蒙 cameraInfo）
    var previewWidth: Int = 0
        private set
    var previewHeight: Int = 0
        private set
    var maxPreviewWidth: Int = 0
        private set
    var maxPreviewHeight: Int = 0
        private set

    // 采样循环
    private var samplingRunnable: Runnable? = null
    private val SAMPLE_INTERVAL_MS = 250L

    // ★ 动态分配的 RGBA buffer
    private var rgbaBuf: ByteBuffer = ByteBuffer.allocateDirect(DETECT_W * DETECT_H * 4)

    // ★ 对齐鸿蒙变焦：硬件裁剪变焦（SCALER_CROP_REGION），
    //   预览/拍照/录像/识别帧全部生效（取代原 TextureView.setTransform 视觉缩放）
    @Volatile private var zoomRatio = 1.0f
    // ★ 当前设备支持的最大变焦（SCALER_AVAILABLE_MAX_DIGITAL_ZOOM，通常 4~10）
    private var maxZoom = 4.0f
    // 传感器有效像素区域（变焦裁剪坐标系）
    private var activeArray: Rect? = null
    // 预览请求模板：变焦时仅更新 SCALER_CROP_REGION 后重新下发
    private var requestBuilder: CaptureRequest.Builder? = null

    var onCameraOpened: (() -> Unit)? = null
    var onCameraClosed: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    fun isFrontCamera(): Boolean = isFront

    // ================================================================
    // 打开 / 关闭
    // ================================================================
    fun start(front: Boolean = false) {
        isFront = front
        if (!textureView.isAvailable) {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    open(retry = 0)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        } else {
            open(retry = 0)
        }
    }

    /**
     * @param retry 重试次数。仅当 retry == 0 时递增 generation，
     *              重试期间保持 generation 不变，避免误判为过期。
     */
    @SuppressLint("MissingPermission")
    private fun open(retry: Int = 0) {
        if (retry == 0) {
            generation++
        }
        val myGen = generation

        try {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

            val camId = findCameraId(mgr, isFront)
            if (camId == null) {
                // ★ camera service 尚未就绪，延迟重试
                if (retry < MAX_RETRY) {
                    Logger.w(TAG, "findCameraId null, retry ${retry + 1}/$MAX_RETRY gen=$myGen")
                    mainHandler.postDelayed({
                        if (myGen == generation && !isPreviewing) {
                            open(retry + 1)
                        }
                    }, RETRY_DELAY_MS)
                    return
                }
                postError("未找到摄像头（重试 $MAX_RETRY 次后仍失败）")
                return
            }

            val chars = mgr.getCameraCharacteristics(camId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val outputSizes = map.getOutputSizes(SurfaceTexture::class.java)!!
            val previewSize = choosePreviewSize(outputSizes)
            // ★ 记录当前预览分辨率与支持最大分辨率（变焦信息行展示，对齐鸿蒙）
            previewWidth = previewSize.width
            previewHeight = previewSize.height
            outputSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }?.let {
                maxPreviewWidth = it.width
                maxPreviewHeight = it.height
            }
            // ★ 对齐鸿蒙：变焦上限按设备能力（USB 宏默认 4x，手机读系统范围）
            activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            maxZoom = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f)
                .coerceIn(1.0f, 10.0f)
            Logger.i(TAG, "open gen=$myGen retry=$retry preview=$previewSize front=$isFront maxZoom=$maxZoom")

            bgThread = HandlerThread("PhoneCamBG-$myGen").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)

            val st = textureView.surfaceTexture ?: run {
                postError("SurfaceTexture null"); return
            }
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(st)

            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (myGen != generation) {
                        try { camera.close() } catch (_: Throwable) {}
                        return
                    }
                    cameraDevice = camera
                    createSession(camera, previewSurface, myGen)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    if (myGen == generation) close()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    if (myGen == generation) {
                        close()
                        postError("摄像头打开失败：$error")
                    }
                }
            }, bgHandler)
        } catch (e: Throwable) {
            Logger.e(TAG, "open failed retry=$retry gen=$myGen", e)
            if (retry < MAX_RETRY) {
                mainHandler.postDelayed({
                    if (myGen == generation) open(retry + 1)
                }, RETRY_DELAY_MS)
            } else {
                postError(e.localizedMessage ?: "打开失败")
            }
        }
    }

    private fun createSession(camera: CameraDevice, previewSurface: Surface, myGen: Int) {
        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            requestBuilder = req
            camera.createCaptureSession(
                listOf(previewSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (myGen != generation) {
                            try { s.close() } catch (_: Throwable) {}
                            return
                        }
                        session = s
                        try {
                            s.setRepeatingRequest(req.build(), null, bgHandler)
                            isPreviewing = true
                            // ★ 恢复上次变焦（对齐鸿蒙：切换摄像头/重开后变焦倍率不丢）
                            applyZoom()
                            mainHandler.post {
                                if (myGen != generation) return@post
                                startSampling()
                                onCameraOpened?.invoke()
                            }
                        } catch (e: Throwable) {
                            postError("启动预览失败：${e.localizedMessage}")
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (myGen != generation) return
                        postError("Session 配置失败")
                    }
                }, bgHandler
            )
        } catch (e: Throwable) {
            postError("创建会话失败：${e.localizedMessage}")
        }
    }

    private fun postError(msg: String) {
        Logger.e(TAG, msg)
        mainHandler.post { onError?.invoke(msg) }
    }

    // ================================================================
    // 变焦（对齐鸿蒙：硬件裁剪，预览/拍照/录像/识别全部生效）
    // ================================================================
    /**
     * 设置变焦倍率（硬件裁剪变焦，1.0x ~ 设备上限）。
     * 仅修改 SCALER_CROP_REGION 并重新下发预览请求，不重建会话。
     *
     * @param scale 目标倍率（超出范围自动钳制）
     */
    fun setZoom(scale: Float) {
        zoomRatio = scale.coerceIn(1.0f, maxZoom)
        applyZoom()
    }

    /** 获取当前设备支持的最大变焦倍率（供滑条/捏合手势上限使用） */
    fun getMaxZoom(): Float = maxZoom

    /** 将当前变焦倍率应用到预览请求（中心裁剪，坐标系为传感器有效区域） */
    private fun applyZoom() {
        val req = requestBuilder ?: return
        val s = session ?: return
        val aa = activeArray ?: return
        try {
            val w = (aa.width() / zoomRatio).toInt().coerceAtLeast(1)
            val h = (aa.height() / zoomRatio).toInt().coerceAtLeast(1)
            val left = (aa.exactCenterX().toInt() - w / 2).coerceIn(aa.left, aa.right - w)
            val top = (aa.exactCenterY().toInt() - h / 2).coerceIn(aa.top, aa.bottom - h)
            req.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
            s.setRepeatingRequest(req.build(), null, bgHandler)
        } catch (_: Throwable) {}
    }

    fun close() {
        // ★ 递增 generation，让所有在途回调失效
        generation++
        stopSampling()

        try { session?.close() } catch (_: Throwable) {}
        try { cameraDevice?.close() } catch (_: Throwable) {}
        session = null
        cameraDevice = null
        requestBuilder = null
        isPreviewing = false

        // ★ 关键：等待后台线程真正退出，否则下次 open 会 Broken pipe
        bgThread?.let { t ->
            t.quitSafely()
            try { t.join(800) } catch (_: Throwable) {}
        }
        bgThread = null
        bgHandler = null

        mainHandler.post { onCameraClosed?.invoke() }
    }

    // ================================================================
    // 检测帧采样（主线程）
    // ================================================================
    private fun startSampling() {
        stopSampling()
        samplingRunnable = object : Runnable {
            override fun run() {
                if (!isPreviewing) return
                sampleFrame()
                mainHandler.postDelayed(this, SAMPLE_INTERVAL_MS)
            }
        }
        mainHandler.postDelayed(samplingRunnable!!, 300L)
    }

    private fun stopSampling() {
        samplingRunnable?.let { mainHandler.removeCallbacks(it) }
        samplingRunnable = null
    }

    private fun sampleFrame() {
        try {
            if (!textureView.isAvailable) return
            val w = DETECT_W
            val h = DETECT_H
            val raw = textureView.getBitmap(w, h) ?: return

            // ★ 保证是 ARGB_8888，否则 copyPixelsToBuffer 可能溢出或读错
            val argb: Bitmap = if (raw.config == Bitmap.Config.ARGB_8888) {
                raw
            } else {
                val conv = raw.copy(Bitmap.Config.ARGB_8888, false)
                raw.recycle()
                if (conv == null) return
                conv
            }

            try {
                feedNative(argb)
            } finally {
                argb.recycle()
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "sampleFrame failed", e)
        }
    }

    private fun feedNative(bmp: Bitmap) {
        val bw = bmp.width
        val bh = bmp.height
        if (bw <= 0 || bh <= 0) return

        val need = bw * bh * 4
        if (rgbaBuf.capacity() < need) {
            // ★ 动态扩容，保证 buffer 足够大
            rgbaBuf = ByteBuffer.allocateDirect(need)
        }
        rgbaBuf.position(0)
        bmp.copyPixelsToBuffer(rgbaBuf)
        rgbaBuf.position(0)
        UVCCamera.processRGBAFrame(rgbaBuf, bw, bh)
    }

    // ================================================================
    // 选尺寸
    // ================================================================
    private fun choosePreviewSize(sizes: Array<Size>): Size {
        val nineSixteen = sizes.filter { abs(it.width.toFloat() / it.height - 16f / 9f) < 0.02f }
        return if (nineSixteen.isNotEmpty()) {
            nineSixteen.minByOrNull { abs(it.width - 1280) + abs(it.height - 720) }!!
        } else {
            sizes.minByOrNull { abs(it.width - 1280) + abs(it.height - 720) }!!
        }
    }

    /**
     * ★ 全包 try-catch：
     *  - cameraIdList 在 camera service 忙时可能抛 CameraAccessException
     *  - getCameraCharacteristics 对某些 id 可能抛异常
     *  - 返回 null 表示暂不可用，交给上层重试
     */
    @SuppressLint("MissingPermission")
    private fun findCameraId(mgr: CameraManager, front: Boolean): String? {
        return try {
            val ids = mgr.cameraIdList
            if (ids.isEmpty()) {
                Logger.w(TAG, "findCameraId: cameraIdList is empty")
                return null
            }
            for (id in ids) {
                val facing = try {
                    mgr.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING)
                } catch (e: Throwable) {
                    Logger.e(TAG, "getCameraCharacteristics($id) failed", e)
                    continue
                } ?: continue
                if (front && facing == CameraCharacteristics.LENS_FACING_FRONT) return id
                if (!front && facing == CameraCharacteristics.LENS_FACING_BACK) return id
            }
            // 找不到对应朝向，退而求其次用第一个（不做严格匹配）
            ids.firstOrNull()
        } catch (e: Throwable) {
            Logger.e(TAG, "findCameraId failed", e)
            null
        }
    }

    companion object {
        private const val TAG = "PhoneCamera"
        const val DETECT_W = 640
        const val DETECT_H = 480

        private const val MAX_RETRY = 5
        private const val RETRY_DELAY_MS = 400L
    }
}