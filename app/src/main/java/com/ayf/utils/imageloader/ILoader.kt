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

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation

/**
 * 图片加载器接口。
 *
 * 抽象出统一的图片加载能力（普通/圆角/圆形/异步 Bitmap），
 * 业务层只面向该接口，便于日后替换底层图片库实现。
 *
 * @param T 图片控件类型（通常为 ImageView）
 * @author Created by ayf on 2022/3/16
 */
interface ILoader<T> {
    /**
     * 从 URL 加载图片，使用指定占位图。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     */
    fun load(imageView: T, url: String?, placeHolder: Int)

    /**
     * 从 URL 加载图片，使用默认占位图。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     */
    fun load(imageView: T, url: String?)

    /**
     * 从本地资源加载图片。
     *
     * @param imageView 目标图片控件
     * @param resId 图片资源 ID
     */
    fun load(imageView: T, resId: Int)

    /**
     * 从 URL 加载图片，并应用自定义 Bitmap 变换。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     * @param bitmapTransformation 自定义 Bitmap 变换
     */
    fun load(
        imageView: T,
        url: String?,
        placeHolder: Int,
        bitmapTransformation: BitmapTransformation?
    )

    /**
     * 从 URL 加载圆角图片（资源 ID 占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     * @param radius 圆角半径（dp）
     */
    fun loadRounded(imageView: T, url: String?, placeHolder: Int, radius: Float)

    /**
     * 从 URL 加载圆角图片（Drawable 占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图 Drawable
     * @param radius 圆角半径（dp）
     */
    fun loadRounded(imageView: T, url: String?, placeHolder: Drawable?, radius: Float)

    /**
     * 从 URL 加载圆角图片（默认占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param radius 圆角半径（dp）
     */
    fun loadRounded(imageView: T, url: String?, radius: Float)

    /**
     * 从 URL 加载圆形图片（资源 ID 占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     */
    fun loadCircle(imageView: T, url: String?, placeHolder: Int)

    /**
     * 从 URL 加载圆形图片（默认占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     */
    fun loadCircle(imageView: T, url: String?)

    /**
     * 从本地资源加载圆形图片（资源 ID 占位图）。
     *
     * @param imageView 目标图片控件
     * @param resId 图片资源 ID
     * @param placeHolder 占位图资源 ID
     */
    fun loadCircle(imageView: T, resId: Int, placeHolder: Int)

    /**
     * 从本地资源加载圆形图片（默认占位图）。
     *
     * @param imageView 目标图片控件
     * @param resId 图片资源 ID
     */
    fun loadCircle(imageView: T, resId: Int)

    /**
     * 异步加载图片为 Bitmap。
     *
     * @param url 图片地址
     * @param width 目标宽度（像素）
     * @param height 目标高度（像素）
     * @param listener 加载结果回调
     */
    fun loadAsBitmap(url: String?, width: Int, height: Int, listener: OnLoadedResultListener)

    /** 异步加载 Bitmap 的结果回调 */
    interface OnLoadedResultListener {
        /** 加载成功 */
        fun onLoadedSuccess(bitmap: Bitmap?)

        /** 加载失败 */
        fun onLoadedFailed(error: Exception?)
    }
}