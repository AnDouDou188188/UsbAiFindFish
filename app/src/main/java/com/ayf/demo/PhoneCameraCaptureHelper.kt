package com.ayf.demo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.provider.MediaStore
import android.view.TextureView
import com.ayf.ausbc.utils.Logger

/**
 * 手机摄像头采集助手（拍照 / 数字变焦）
 * ================================================================
 * ★ 无 MediaProjection，不弹任何授权框
 * ★ 拍照：从预览 TextureView 抓帧（由调用方合成识别框 + 时间水印后保存）
 * ★ 变焦：TextureView.setTransform 视觉缩放
 * ★ 录像功能已移除（手机"录像"由 DemoFragment 用连拍模式实现）
 * ================================================================
 */
class PhoneCameraCaptureHelper(private val context: Context) {

    companion object {
        private const val TAG = "PhoneCamCapture"
    }

    private var mTextureView: TextureView? = null
    private var mCurrentZoom = 1.0f

    // ================================================================
    // 生命周期
    // ================================================================
    /**
     * 绑定预览 TextureView。若之前设置过变焦，重新挂载后立即恢复缩放。
     *
     * @param textureView 手机相机预览控件
     */
    fun attach(textureView: TextureView) {
        mTextureView = textureView
        if (mCurrentZoom > 1.001f) setZoom(mCurrentZoom)
    }

    /** 解绑预览 TextureView，避免持有已销毁视图造成内存泄漏 */
    fun detach() {
        mTextureView = null
    }

    // ================================================================
    // 抓取原始帧（不做合成，供 Fragment 自己拼识别框 + 时间水印）
    // ================================================================
    /**
     * 从预览 TextureView 抓取当前帧。
     * 只取原始画面，不叠加识别框/水印（由调用方合成），
     * 抓帧失败或视图不可用时返回 null。
     *
     * @return 当前预览帧位图，失败返回 null
     */
    fun captureRawBitmap(): Bitmap? {
        val tv = mTextureView ?: return null
        if (!tv.isAvailable) return null
        return try {
            tv.bitmap
        } catch (e: Throwable) {
            Logger.e(TAG, "captureRawBitmap failed", e)
            null
        }
    }

    // ================================================================
    // 保存 bitmap 到相册（Fragment 合成好之后调用）
    // ================================================================
    /**
     * 将已合成好的位图保存到系统相册（MediaStore，Q+ 无需存储权限）。
     *
     * @param bitmap 待保存的图片
     * @return 媒体库 Uri 字符串；失败返回 null
     */
    fun saveBitmapPublic(bitmap: Bitmap): String? = saveBitmapToGallery(bitmap)

    // ================================================================
    // 数字变焦
    // ================================================================
    /**
     * 设置数字变焦倍率（1.0x ~ 5.0x），通过 TextureView 中心点缩放实现，
     * 只影响预览显示，不改变实际采集分辨率。
     *
     * @param scale 目标倍率（超出范围会自动钳制）
     */
    fun setZoom(scale: Float) {
        val s = scale.coerceIn(1.0f, 5.0f)
        mCurrentZoom = s
        val tv = mTextureView ?: return
        try {
            val m = Matrix()
            m.setScale(s, s, tv.width / 2f, tv.height / 2f)
            tv.setTransform(m)
        } catch (e: Throwable) {
            Logger.e(TAG, "setZoom failed", e)
        }
    }

    /** 获取当前数字变焦倍率 */
    fun getZoom(): Float = mCurrentZoom

    // ================================================================
    // 内部：保存 JPG
    // ================================================================
    /**
     * 通过 MediaStore 将位图以 JPEG（质量 95）写入相册的 DCIM/PhoneCamera 目录。
     * Android 10+ 走 IS_PENDING 流程，保证图片写完前不对其它应用可见。
     *
     * @param bitmap 待保存的位图
     * @return 媒体库 Uri 字符串；失败返回 null
     */
    private fun saveBitmapToGallery(bitmap: Bitmap): String? {
        return try {
            val name = "IMG_PHONE_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/PhoneCamera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri.toString()
        } catch (e: Throwable) {
            Logger.e(TAG, "saveBitmapToGallery failed", e)
            null
        }
    }
}