package com.ayf.demo

import android.content.Context

/**
 * ★ 隐私政策同意标记（华为 AGC 审核硬性要求）：
 *   未同意前不申请任何运行时权限、不初始化任何敏感能力（如 Bugly 崩溃上报）。
 *   参考鸿蒙版 HmFish v3.0.1 的合规方案。
 */
object PrivacyConsent {
    private const val PREFS_NAME = "privacy_prefs"
    private const val KEY_AGREED = "privacy_agreed"

    /** 是否已同意《隐私政策》 */
    fun isAgreed(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AGREED, false)

    /** 记录用户已同意 */
    fun setAgreed(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AGREED, true).apply()
    }
}
