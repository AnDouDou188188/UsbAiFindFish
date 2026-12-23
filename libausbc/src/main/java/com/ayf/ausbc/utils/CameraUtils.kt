package com.ayf.ausbc.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.media.Image
import androidx.core.content.ContextCompat
import com.ayf.ausbc.R
import com.ayf.usb.DeviceFilter

/** Camera tools
 *
 * @author Created by ayf on 2022/7/19
 */
object CameraUtils {

    fun transferYUV420ToNV21(image: Image, width: Int, height: Int): ByteArray {
        val nv21 = ByteArray(width * height * 3 / 2)
        val planes = image.planes
        // Y通道
        val yBuffer = planes[0].buffer
        val yLen = width * height
        yBuffer.get(nv21, 0, yLen)
        // V通道
        val vBuffer = planes[2].buffer
        val vPixelStride = planes[2].pixelStride
        for ((index, i) in (0 until vBuffer.remaining() step vPixelStride).withIndex()) {
            val vIndex = yLen + 2 * index
            if (vIndex >= nv21.size) {
                break
            }
            nv21[vIndex] = vBuffer.get(i)
        }
        // U通道
        val uBuffer = planes[1].buffer
        val uPixelStride = planes[1].pixelStride
        for ((index, i) in (0 until uBuffer.remaining() step uPixelStride).withIndex()) {
            val uIndex = yLen + (2 * index + 1)
            if (uIndex >= nv21.size) {
                break
            }
            nv21[yLen + (2 * index + 1)] = uBuffer.get(i)
        }
        return nv21
    }

    /**
     * check is usb camera
     *
     * ★ 修复：deviceClass=0（接口层定义类）的 IAD 复合设备也按“是否含 VIDEO 接口”判断，
     *   覆盖部分探鱼器；USB 网卡（CDC class=2）等非视频复合设备不再被误判。
     *
     * @param device see [UsbDevice]
     * @return true usb camera
     */
    fun isUsbCamera(device: UsbDevice?): Boolean {
        device ?: return false
        if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) {
            return true
        }
        // ★ MISC(IAD) 与 deviceClass=0 的复合设备：接口中含 VIDEO 类才算摄像头
        if (device.deviceClass == UsbConstants.USB_CLASS_MISC || device.deviceClass == 0) {
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * ★ 判断是否为 USB 网卡/OTG 扩展坞上的网络设备（如 AX88179A，003/003）。
     *
     * 识别依据：
     *   1) ASIX 厂商 VID（0x0B95）系列网卡芯片；
     *   2) CDC 通信控制类（class=2）/ CDC 数据类（class=10）设备或接口。
     * 这类设备不是 UVC 摄像头，接入/拔出时必须尽早忽略，
     * 避免干扰 USB 摄像头的授权/打开流程，也避免误导排查日志。
     *
     * @param device see [UsbDevice]
     * @return true 表示 USB 网卡（非摄像头）
     */
    fun isUsbNetworkDevice(device: UsbDevice?): Boolean {
        device ?: return false
        // ASIX 系列 USB 网卡芯片（AX88179A / AX88179 / AX88772 等）
        if (device.vendorId == 0x0B95) {
            return true
        }
        // CDC 控制类设备或接口
        if (device.deviceClass == UsbConstants.USB_CLASS_COMM) {
            return true
        }
        for (i in 0 until device.interfaceCount) {
            val cls = device.getInterface(i).interfaceClass
            if (cls == UsbConstants.USB_CLASS_COMM || cls == UsbConstants.USB_CLASS_CDC_DATA) {
                return true
            }
        }
        return false
    }

    /**
     * ★ 获取 USB 设备的可读显示名（用于日志/忽略提示文案）。
     *
     * 优先 productName；为空时对 ASIX 网卡按 VID/PID 给出兜底名称，
     * 再退到 manufacturerName；都取不到返回空串，由调用方决定兜底文案。
     *
     * @param device see [UsbDevice]
     * @return 设备显示名（可能为空串）
     */
    fun usbDeviceDisplayName(device: UsbDevice?): String {
        device ?: return ""
        val product = try {
            device.productName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (product.isNotEmpty()) {
            return product
        }
        if (device.vendorId == 0x0B95) {
            return if (device.productId == 0x1790) "AX88179A" else "ASIX 网卡"
        }
        return try {
            device.manufacturerName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Is camera contains mic
     *
     * @param device usb device
     * @return true contains
     */
    fun isCameraContainsMic(device: UsbDevice?): Boolean {
        device ?: return false
        var hasMic = false
        for (i in 0 until device.interfaceCount) {
            val cls = device.getInterface(i).interfaceClass
            if (cls == UsbConstants.USB_CLASS_AUDIO) {
                hasMic = true
                break
            }
        }
        return hasMic
    }

    /**
     * Filter needed usb device by according to filter regular
     *
     * @param context context
     * @param usbDevice see [UsbDevice]
     * @return true find success
     */
    fun isFilterDevice(context: Context?, usbDevice: UsbDevice?): Boolean {
        return DeviceFilter.getDeviceFilters(context, R.xml.default_device_filter)
            .find { devFilter ->
                devFilter.mProductId == usbDevice?.productId && devFilter.mVendorId == usbDevice.vendorId
            }.let { dev ->
                dev != null
            }
    }

    fun hasAudioPermission(ctx: Context): Boolean{
        val locPermission = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
        return locPermission == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 判断是否具备“存储写入”能力。
     *
     * ★ 上架合规（Android 10+ 分区存储）：拍照/录像已改为先写应用专属目录、
     *   再通过 MediaStore 导出相册，全程无需任何存储权限；
     *   因此 API 29(Q) 及以上直接返回 true，避免因旧权限未声明/未授予而阻断拍照。
     *   仅 Android 9 及以下仍需 WRITE_EXTERNAL_STORAGE（清单已限 maxSdkVersion=28）。
     *
     * @param ctx 任意上下文
     * @return true 表示可安全写入媒体文件
     */
    fun hasStoragePermission(ctx: Context): Boolean{
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            return true
        }
        val locPermission = ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return locPermission == PackageManager.PERMISSION_GRANTED
    }

    fun hasCameraPermission(ctx: Context): Boolean{
        val locPermission = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA)
        return locPermission == PackageManager.PERMISSION_GRANTED
    }
}