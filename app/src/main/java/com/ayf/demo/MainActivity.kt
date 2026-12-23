package com.ayf.demo

import android.Manifest.permission.*
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.PermissionChecker
import androidx.fragment.app.Fragment
import com.gyf.immersionbar.ImmersionBar
import com.ayf.ausbc.utils.CameraUtils
import com.ayf.ausbc.utils.Logger
import com.ayf.ausbc.utils.ToastUtils
import com.ayf.ausbc.utils.Utils
import com.ayf.demo.databinding.ActivityMainBinding

/**
 * 应用主界面（容器 Activity）
 * ================================================================
 * ★ 职责：承载 [DemoFragment]（相机预览 + AI 识别主界面）；
 * ★ USB 插入唤起：manifest 中声明了 USB_DEVICE_ATTACHED 过滤器（singleTask），
 *   插入摄像头时系统直接拉起/复用本实例（不经 SplashActivity），
 *   由 [DemoFragment.onUsbAttachWake] 自动切到 USB 源并在 HUD 提示连接进度；
 * ★ 隐私合规：隐私政策未同意时（如 USB 插入直接拉起本页）转交 [SplashActivity]
 *   展示启动图与同意弹窗，同意前不申请权限；
 * ★ 权限：首次进入时按需申请相机/麦克风（存储已改为 MediaStore，无需申请）；
 * ★ 常亮：onStart 持有 WakeLock，避免预览/录像时锁屏，onStop 释放。
 * ================================================================
 */
class MainActivity : AppCompatActivity() {
    private var mWakeLock: PowerManager.WakeLock? = null
    private var immersionBar: ImmersionBar? = null
    private lateinit var viewBinding: ActivityMainBinding
    /** 本次进入/唤起是否来自 USB 摄像头插入（传递给 DemoFragment，用于强制切到 USB 源并打开） */
    private var mFromUsbAttach = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ★ 上架合规：隐私政策未同意时不得进入主界面（如 USB 摄像头插入直接拉起本页），
        //   转交 SplashActivity 展示启动图与隐私政策同意弹窗，同意后再正常进入主界面
        if (!PrivacyConsent.isAgreed(this)) {
            startActivity(Intent(this, SplashActivity::class.java))
            finish()
            return
        }
        mFromUsbAttach = isUsbCameraAttachIntent(intent)
        setStatusBar()
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)
        // ★ 仅在首次创建时添加主界面：Activity 因配置变更/进程恢复重建时，FragmentManager
        //   会自动恢复已保存的 DemoFragment；旧实现无条件 replace 会导致新旧两个
        //   DemoFragment（各自持有 USBMonitor/USB attach watcher）短暂并存，USB 事件被
        //   重复处理，表现为授权弹窗重复、预览反复重连。
        if (savedInstanceState == null) {
            replaceDemoFragment(newDemoFragment())
        }
    }

    /**
     * USB 摄像头插入唤起时（本页为 singleTask，系统复用现有实例）回调：
     * 不重建 Activity/Fragment，只通知已有 DemoFragment 切到 USB 源并打开预览；
     * 若 Fragment 尚未创建（权限弹窗中），标记会由后续创建时自动携带。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isUsbCameraAttachIntent(intent)) {
            mFromUsbAttach = true
            val fragment = supportFragmentManager.findFragmentById(R.id.fragment_container) as? DemoFragment
            if (fragment != null) {
                fragment.onUsbAttachWake()
            }
        }
    }

    /**
     * 判断 Intent 是否来自 USB 摄像头插入唤醒。
     *
     * ★ 系统 USB_DEVICE_ATTACHED 广播会携带 UsbManager.EXTRA_DEVICE，
     *   这里用 [CameraUtils.isUsbCamera] 再校验一次：扩展坞/键鼠等非 UVC 设备
     *   也可能命中 manifest 过滤器，必须过滤，避免误切 USB 源/闪提示。
     *   无法取出设备信息时保守按摄像头处理（至少让 HUD 提示连接进度）。
     */
    private fun isUsbCameraAttachIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.getBooleanExtra(EXTRA_FROM_USB_ATTACH, false)) return true
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = getUsbDeviceExtra(intent)
            val isCamera = device == null || CameraUtils.isUsbCamera(device)
            Logger.i(
                TAG,
                "usb attach intent: device=${device?.deviceName} (${device?.vendorId}/${device?.productId}) isCamera=$isCamera"
            )
            return isCamera
        }
        return false
    }

    /** 兼容各 Android 版本读取 Intent 中的 UsbDevice 额外数据 */
    private fun getUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /** 构造携带 USB 唤起标记的 DemoFragment（权限授予后重建时同样不丢失标记） */
    private fun newDemoFragment(): DemoFragment = DemoFragment().apply {
        arguments = Bundle().apply {
            putBoolean(EXTRA_FROM_USB_ATTACH, mFromUsbAttach)
        }
    }

    override fun onStart() {
        super.onStart()
        mWakeLock = Utils.wakeLock(this)
    }

    override fun onStop() {
        super.onStop()
        mWakeLock?.apply {
            Utils.wakeUnLock(this)
        }
    }

    /**
     * 判断运行所需的核心权限是否已全部授予。
     *
     * ★ 上架合规：Android 10+ 拍照/录像走 MediaStore，不再需要存储权限；
     *   旧版 WRITE_EXTERNAL_STORAGE 仅 Android 9 及以下需要（清单 maxSdkVersion=28）。
     *   若在高版本上仍检查旧存储权限，checkSelfPermission 永远返回 DENIED，
     *   会导致主界面无法加载（一直停在权限申请循环）。
     *
     * @return true 表示相机＋麦克风（低版本含存储）权限均已就绪
     */
    private fun hasAllPermissions(): Boolean {
        val hasCamera = PermissionChecker.checkSelfPermission(this, CAMERA) == PermissionChecker.PERMISSION_GRANTED
        val hasAudio = PermissionChecker.checkSelfPermission(this, RECORD_AUDIO) == PermissionChecker.PERMISSION_GRANTED
        val hasStorage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            true
        } else {
            PermissionChecker.checkSelfPermission(this, WRITE_EXTERNAL_STORAGE) == PermissionChecker.PERMISSION_GRANTED
        }
        return hasCamera && hasAudio && hasStorage
    }

    /**
     * 构造当前系统版本实际需要申请的权限列表。
     *
     * @return 权限数组（存储权限仅 Android 9 及以下加入）
     */
    private fun getRequestPermissions(): Array<String> {
        val list = mutableListOf(CAMERA, RECORD_AUDIO)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            list.add(WRITE_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    /**
     * 把主界面替换为指定 Fragment；若权限未就绪则先发起申请，授权后自动进入。
     *
     * @param fragment 目标内容 Fragment（默认 [DemoFragment]）
     */
    private fun replaceDemoFragment(fragment: Fragment) {
        if (!hasAllPermissions()) {
            if (ActivityCompat.shouldShowRequestPermissionRationale(this, CAMERA)) {
                ToastUtils.show(R.string.permission_tip)
            }
            ActivityCompat.requestPermissions(this, getRequestPermissions(), REQUEST_CAMERA)
            return
        }
        val transaction = supportFragmentManager.beginTransaction()
        transaction.replace(R.id.fragment_container, fragment)
        transaction.commitAllowingStateLoss()
    }

    /**
     * 权限申请结果回调：相机被拒时提示并停留（不崩溃），允许后加载主界面。
     */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_CAMERA -> {
                val hasCameraPermission = PermissionChecker.checkSelfPermission(this, CAMERA)
                if (hasCameraPermission == PermissionChecker.PERMISSION_DENIED) {
                    ToastUtils.show(R.string.permission_tip)
                    return
                }
                replaceDemoFragment(newDemoFragment())
            }
            else -> {
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        immersionBar= null
    }

    /**
     * 沉浸式状态栏/导航栏：纯黑背景 + 白色字体，与相机深色 UI 保持一致。
     */
    private fun setStatusBar() {
        immersionBar = ImmersionBar.with(this)
            .statusBarDarkFont(false)
            .statusBarColor(R.color.black)
            .navigationBarColor(R.color.black)
            .fitsSystemWindows(true)
            .keyboardEnable(true)
        immersionBar?.init()
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_CAMERA = 0
        /** 传递给 DemoFragment 的参数：本次进入/唤起来自 USB 摄像头插入 */
        const val EXTRA_FROM_USB_ATTACH = "extra_from_usb_attach"
    }
}