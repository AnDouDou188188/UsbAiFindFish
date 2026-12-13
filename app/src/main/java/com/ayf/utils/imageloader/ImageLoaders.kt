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
package com.ayf.utils.imageloader

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.ImageView
import androidx.fragment.app.Fragment

/**
 * 图片加载器工厂（统一入口）。
 *
 * 底层默认使用 Glide 实现（[GlideLoader]），
 * 业务代码统一通过 [of] 获取加载器，便于日后整体替换图片库。
 *
 * @author Created by ayf on 2022/3/16
 */
object ImageLoaders {
    /**
     * 基于 Fragment 创建 Glide 加载器（图片请求生命周期自动跟随 Fragment）。
     *
     * @param fragment 目标 Fragment
     * @return 图片加载器实例
     */
    fun of(fragment: Fragment): ILoader<ImageView> = GlideLoader(fragment)

    /**
     * 基于 Activity 创建 Glide 加载器（图片请求生命周期自动跟随 Activity）。
     *
     * @param activity 目标 Activity
     * @return 图片加载器实例
     */
    fun of(activity: Activity): ILoader<ImageView> = GlideLoader(activity)

    /**
     * 基于 Context 创建 Glide 加载器。
     *
     * @param context 上下文
     * @return 图片加载器实例
     */
    fun of(context: Context): ILoader<ImageView> = GlideLoader(context)

    /**
     * 基于 View 创建 Glide 加载器（请求生命周期跟随 View 所在 Activity/Fragment）。
     *
     * @param view 目标视图
     * @return 图片加载器实例
     */
    fun of(view: View): ILoader<ImageView> = GlideLoader(view)
}