/*
 * Copyright 2017-2022 ayf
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
package com.ayf.demo

import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * 启动页（Splash）
 * ================================================================
 * ★ 上架合规（华为 AGC / 审核指南 7.5、7.17）：
 *   首次启动先展示《隐私政策》同意弹窗，同意前不申请任何运行时权限、
 *   不初始化任何联网/崩溃上报能力；拒绝则退出应用；
 *   同意后进入 [MainActivity]，相机/麦克风权限在真正进入相机功能时申请。
 * ★ 展示 800ms 后自动判断：已同意→直接进主界面；未同意→弹合规弹窗。
 * ★ 插入 USB 摄像头时系统也会拉起本页（manifest 里的 USB_DEVICE_ATTACHED intent-filter）：
 *   若 App 已在运行，本页直接复用现有主界面并结束，不显示闪屏——否则每插一次设备
 *   用户都会看到一次启动画面，感知为“App 界面又进了一遍”。
 * ================================================================
 *
 * @author Created by ayf on 2022/3/15
 */
class SplashActivity : AppCompatActivity() {

    private val mHandler = Handler(Looper.getMainLooper())

    /** 延时跳转任务：根据隐私政策同意状态决定进入主界面还是弹窗 */
    private val mJumpRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        if (PrivacyConsent.isAgreed(this)) {
            startMainActivity()
        } else {
            showPrivacyDialog()
        }
    }

    /**
     * 页面创建：全屏显示启动图，延迟 800ms 后执行隐私合规判断。
     *
     * ★ 若本次由 USB 摄像头插入唤起且 App 已在运行，则跳过启动图直接回主界面：
     *   系统按 manifest 中的 USB_DEVICE_ATTACHED intent-filter 启动本页，而本页是
     *   默认的 standard 启动模式，会在 MainActivity 之上再压一个闪屏页；用户看到的就是
     *   “界面重复进入”。设备的识别与打开完全由运行中实例的 USBMonitor 动态广播完成
     *   （attach → requestPermission → 授权弹窗 → openDevice），不依赖本次拉起。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ★ 必须在本页登记生命周期之前判断：此时 Application 的存活计数不包含本页，
        //   冷启动读到 0（正常走启动流程），App 已在运行读到 1（直接复用现有界面）
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && DemoApplication.hasLiveActivity) {
            startMainActivity()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContentView(R.layout.activity_splash)
        // ★ 合规：先确认《隐私政策》是否已同意——未同意时仅展示同意弹窗，
        //   不申请任何运行时权限、不初始化崩溃上报等任何敏感能力（参考鸿蒙版 v3.0.1）
        // ★ 延迟跳转的 Runnable 在 onDestroy 中移除，避免 Activity 销毁后仍携带已销毁实例跳转
        mHandler.postDelayed(mJumpRunnable, 800)
    }

    /**
     * 跳转主界面并结束启动页。
     * ★ CLEAR_TOP|SINGLE_TOP：USB 摄像头插入唤起时若主界面已在任务栈中，
     *   回收复用已有实例，避免重复压栈（App 在后台时插拔 USB 的常见场景）。
     */
    private fun startMainActivity() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    /** 首次启动的《隐私政策》同意弹窗：同意后才进入主界面并申请权限，不同意则退出应用 */
    private fun showPrivacyDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.privacy_title)
            .setMessage(R.string.privacy_body)
            .setCancelable(false)
            .setPositiveButton(R.string.privacy_agree, null)
            .setNegativeButton(R.string.privacy_decline, null)
            .setNeutralButton(R.string.privacy_view, null)
            .create()
        dialog.setOnShowListener {
            // 同意：写入标记 → 初始化崩溃上报 → 进入主界面（运行时权限在进入相机功能时才申请）
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                PrivacyConsent.setAgreed(this)
                DemoApplication.initCrashReport(this)
                dialog.dismiss()
                startMainActivity()
            }
            // 不同意：直接退出应用
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                dialog.dismiss()
                finishAffinity()
            }
            // 查看完整《隐私政策》（浏览器打开，不关闭弹窗）
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.privacy_policy_url)))
                    )
                } catch (_: Exception) {
                }
            }
        }
        dialog.show()
    }

    /**
     * 页面销毁：移除待执行的跳转任务，避免内存泄漏与崩溃。
     */
    override fun onDestroy() {
        mHandler.removeCallbacks(mJumpRunnable)
        super.onDestroy()
    }
}