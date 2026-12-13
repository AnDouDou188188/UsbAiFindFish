package com.ayf.demo

import android.content.Context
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
 *   4) 按隐私合规要求，仅在用户同意《隐私政策》后才初始化 Bugly 崩溃上报。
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
    }

    /** 初始化 Bugly 崩溃上报（同意隐私政策后调用；幂等，可重复调用） */
    fun initCrashReport() {
        if (mCrashReportInited) return
        mCrashReportInited = true
        CrashReport.initCrashReport(this, "9baa0e3fac", true)
    }

    companion object {
        private var mCrashReportInited = false

        /** 供 SplashActivity 在用户同意隐私政策后立即初始化崩溃上报 */
        fun initCrashReport(context: Context) {
            (context.applicationContext as? DemoApplication)?.initCrashReport()
        }
    }
}