package com.ayf.demo

import android.app.Activity
import android.app.Application.ActivityLifecycleCallbacks
import android.content.Context
import android.os.Bundle
import androidx.multidex.MultiDex
import com.ayf.ausbc.base.BaseApplication
import com.ayf.uvc.UVCCamera
import com.ayf.utils.MMKVUtils
import com.tencent.bugly.crashreport.CrashReport

/**
 * 应用全局入口（Application）
 * ================================================================
 * ★ 职责：
 *   1) 安装 MultiDex（方法数超 64K 时必须）；
 *   2) 向 native 层注入 assets（YOLO 模型/类别文件从这里加载）；
 *   3) 初始化 MMKV 配置存储；
 *   4) 按隐私合规要求，仅在用户同意《隐私政策》后才初始化 Bugly 崩溃上报；
 *   5) 统计存活 Activity 数量，供 SplashActivity 判断「USB 插入唤起时 App 是否已在运行」。
 * ================================================================
 */
class DemoApplication : BaseApplication() {

    /**
     * 挂载 Context 阶段：安装 MultiDex（必须在 super 之后、onCreate 之前完成）。
     */
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        MultiDex.install(this)
    }

    /**
     * 应用创建：注入 assets、初始化 MMKV、按同意状态恢复崩溃上报。
     */
    override fun onCreate() {
        // ★ 必须放在 super.onCreate() 之前：
        //   BaseApplication.onCreate() 里可能会做 UVC / 摄像头相关初始化，
        //   如果 setAssetManager 在它之后，native 层的 g_asset_mgr 可能来不及赋值。
        UVCCamera.setAssetManager(assets)

        super.onCreate()

        MMKVUtils.init(this)
        // ★ 合规：崩溃上报（Bugly）在用户同意《隐私政策》后才初始化（见 SplashActivity）；
        //   已同意过的用户（重启 App）在此直接恢复初始化，未同意则不启动任何联网能力
        if (PrivacyConsent.isAgreed(this)) {
            initCrashReport()
        }

        // ★ 统计存活 Activity 数量。
        //   原因：manifest 里 SplashActivity 声明了 USB_DEVICE_ATTACHED 的 intent-filter，
        //   每次插入匹配的 USB 设备，系统都会启动一次 SplashActivity。而该页是默认的
        //   standard 启动模式，会在 MainActivity 之上再压一个闪屏页，用户看到的就是
        //   「App 界面又进了一次」。有了这个计数，SplashActivity 就能判断 App 是否已在运行，
        //   已在运行则直接复用现有界面，不再显示闪屏、不再重建 Fragment 树。
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                synchronized(this) { sLiveActivities++ }
            }

            override fun onActivityStarted(activity: Activity) {}

            override fun onActivityResumed(activity: Activity) {}

            override fun onActivityPaused(activity: Activity) {}

            override fun onActivityStopped(activity: Activity) {}

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {
                synchronized(this) { if (sLiveActivities > 0) sLiveActivities-- }
            }
        })
    }

    /** 初始化 Bugly 崩溃上报（同意隐私政策后调用；幂等，可重复调用） */
    fun initCrashReport() {
        if (mCrashReportInited) return
        mCrashReportInited = true
        CrashReport.initCrashReport(this, "9baa0e3fac", true)
    }

    companion object {
        private var mCrashReportInited = false

        /**
         * 当前存活的 Activity 实例数（含处于后台但尚未销毁的实例）。
         *
         * 该值在 Activity.onCreate 返回之后才自增（Application 的 onActivityCreated 回调时机），
         * 因此 SplashActivity 在自身 onCreate 里读取时读到的是「除自己以外」的界面数量：
         * 冷启动为 0，App 已在运行则为 1。
         */
        @Volatile
        private var sLiveActivities = 0

        /** App 是否已有存活的界面实例（即已在运行，无论前台还是后台） */
        val hasLiveActivity: Boolean
            get() = sLiveActivities > 0

        /** 供 SplashActivity 在用户同意隐私政策后立即初始化崩溃上报 */
        fun initCrashReport(context: Context) {
            (context.applicationContext as? DemoApplication)?.initCrashReport()
        }
    }
}