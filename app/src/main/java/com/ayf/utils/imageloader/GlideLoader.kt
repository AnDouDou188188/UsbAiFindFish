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

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.integration.webp.decoder.WebpDrawable
import com.bumptech.glide.integration.webp.decoder.WebpDrawableTransformation
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Transformation
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.Target
import com.ayf.demo.R
import java.lang.IllegalArgumentException

/**
 * 基于 Glide 的图片加载器实现。
 *
 * 支持普通图/圆角图/圆形图/WebP 动图，并可将图片异步加载为 Bitmap。
 * 请求生命周期由 [target] 自动管理（ Fragment/Activity 销毁时自动取消）。
 *
 * @param target 图片请求宿主（Fragment/Activity/Context/View）
 * @author Created by ayf on 2022/3/16
 */
class GlideLoader<T>(target: T) : ILoader<ImageView> {
    private var mRequestManager: RequestManager? = null

    /**
     * 根据传入的宿主类型创建对应的 Glide RequestManager。
     * 不支持的类型直接抛出 IllegalArgumentException。
     */
    init {
        mRequestManager = when (target) {
            is Fragment -> Glide.with(target)
            is FragmentActivity -> Glide.with(target)
            is Activity -> Glide.with(target)
            is Context -> Glide.with(target)
            is View -> Glide.with(target)
            else -> throw IllegalArgumentException()
        }
    }

    /**
     * 从 URL 加载图片，使用自定义占位图，兼容 WebP 动图。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址（网络/本地路径/资源 Uri）
     * @param placeHolder 占位图资源 ID
     */
    override fun load(imageView: ImageView, url: String?, placeHolder: Int) {
        val centerCrop: Transformation<Bitmap> = CenterCrop()
        mRequestManager!!.load(url).optionalTransform(centerCrop)
            .optionalTransform(WebpDrawable::class.java, WebpDrawableTransformation(centerCrop))
            .placeholder(placeHolder)
            .into(imageView)
    }

    /**
     * 从 URL 加载图片，使用默认占位图，兼容 WebP 动图。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     */
    override fun load(imageView: ImageView, url: String?) {
        val centerCrop: Transformation<Bitmap> = CenterCrop()
        mRequestManager!!.load(url).optionalTransform(centerCrop)
            .optionalTransform(WebpDrawable::class.java, WebpDrawableTransformation(centerCrop))
            .placeholder(R.drawable.imageloader_default_cover_bg)
            .into(imageView)
    }

    /**
     * 从本地资源 ID 加载图片，使用默认占位图。
     *
     * @param imageView 目标图片控件
     * @param resId 图片资源 ID
     */
    override fun load(imageView: ImageView, resId: Int) {
        val centerCrop: Transformation<Bitmap> = CenterCrop()
        mRequestManager!!.load(resId).optionalTransform(centerCrop)
            .optionalTransform(WebpDrawable::class.java, WebpDrawableTransformation(centerCrop))
            .placeholder(R.drawable.imageloader_default_cover_bg)
            .into(imageView)
    }

    /**
     * 从 URL 加载图片，并应用自定义 Bitmap 变换（如高斯模糊、灰度等）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     * @param bitmapTransformation 自定义 Bitmap 变换；可为空（不做变换）
     */
    override fun load(
        imageView: ImageView,
        url: String?,
        placeHolder: Int,
        bitmapTransformation: BitmapTransformation?
    ) {
        mRequestManager!!.load(url).optionalTransform(bitmapTransformation!!)
            .optionalTransform(
                WebpDrawable::class.java,
                WebpDrawableTransformation(bitmapTransformation)
            )
            .placeholder(placeHolder).into(imageView)
    }

    /**
     * 从 URL 加载圆角图片（资源 ID 占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     * @param radius 圆角半径（dp）；小于 0 时不做 CenterCrop 只做圆角
     */
    @SuppressLint("CheckResult")
    override fun loadRounded(imageView: ImageView, url: String?, placeHolder: Int, radius: Float) {
        RequestOptions().apply {
            if (radius >= 0) {
                transform(CenterCrop(), RoundedCorners(dp2px(imageView.context, radius)))
            } else {
                transform(RoundedCorners(dp2px(imageView.context, radius)))
            }
        }.also { options ->
            mRequestManager!!.load(url)
                .placeholder(placeHolder)
                .apply(options)
                .into(imageView)
        }
    }

    /**
     * 从 URL 加载圆角图片（Drawable 占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图 Drawable
     * @param radius 圆角半径（dp）；小于 0 时不做 CenterCrop 只做圆角
     */
    @SuppressLint("CheckResult")
    override fun loadRounded(
        imageView: ImageView,
        url: String?,
        placeHolder: Drawable?,
        radius: Float
    ) {
        RequestOptions().apply {
            if (radius >= 0) {
                transform(CenterCrop(), RoundedCorners(dp2px(imageView.context, radius)))
            } else {
                transform(RoundedCorners(dp2px(imageView.context, radius)))
            }
        }.also { options ->
            mRequestManager!!.load(url)
                .placeholder(placeHolder)
                .apply(options)
                .into(imageView)
        }
    }

    /**
     * 从 URL 加载圆角图片（默认占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param radius 圆角半径（dp）
     */
    override fun loadRounded(imageView: ImageView, url: String?, radius: Float) {
        loadRounded(imageView, url, R.drawable.imageloader_default_cover_bg, radius)
    }

    /**
     * 从 URL 加载圆形图片（资源 ID 占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     * @param placeHolder 占位图资源 ID
     */
    override fun loadCircle(imageView: ImageView, url: String?, placeHolder: Int) {
        mRequestManager?.apply {
            this.load(url)
                .placeholder(placeHolder)
                .apply(RequestOptions.bitmapTransform(CircleCrop()))
                .into(imageView)
        }
    }

    /**
     * 从 URL 加载圆形图片（默认占位图）。
     *
     * @param imageView 目标图片控件
     * @param url 图片地址
     */
    override fun loadCircle(imageView: ImageView, url: String?) {
        mRequestManager?.apply {
            this.load(url)
                .placeholder(R.drawable.imageloader_default_cover_bg)
                .apply(RequestOptions.bitmapTransform(CircleCrop()))
                .into(imageView)
        }
    }

    /**
     * 从本地资源加载圆形图片（资源 ID 占位图）。
     *
     * @param imageView 目标图片控件
     * @param resId 图片资源 ID
     * @param placeHolder 占位图资源 ID
     */
    override fun loadCircle(imageView: ImageView, resId: Int, placeHolder: Int) {
        mRequestManager?.apply {
            this.load(resId)
                .placeholder(placeHolder)
                .apply(RequestOptions.bitmapTransform(CircleCrop()))
                .into(imageView)
        }
    }

    /**
     * 从本地资源加载圆形图片（默认占位图）。
     *
     * @param imageView 目标图片控件
     * @param resId 图片资源 ID
     */
    override fun loadCircle(imageView: ImageView, resId: Int) {
        mRequestManager?.apply {
            this.load(resId)
                .placeholder(R.drawable.imageloader_default_cover_bg)
                .apply(RequestOptions.bitmapTransform(CircleCrop()))
                .into(imageView)
        }
    }

    /**
     * 异步加载图片为 Bitmap（居中裁剪到指定尺寸），供需要“取出位图再处理”的场景使用。
     *
     * @param url 图片地址
     * @param width 目标宽度（像素）
     * @param height 目标高度（像素）
     * @param listener 加载成功/失败回调
     */
    override fun loadAsBitmap(
        url: String?,
        width: Int,
        height: Int,
        listener: ILoader.OnLoadedResultListener
    ) {
        mRequestManager?.apply {
            this.asBitmap()
                .centerCrop()
                .load(url)
                .listener(object : RequestListener<Bitmap> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Bitmap>?,
                        isFirstResource: Boolean
                    ): Boolean {
                        listener.onLoadedFailed(e)
                        return true
                    }

                    override fun onResourceReady(
                        resource: Bitmap?,
                        model: Any?,
                        target: Target<Bitmap>?,
                        dataSource: DataSource?,
                        isFirstResource: Boolean
                    ): Boolean {
                        listener.onLoadedSuccess(resource)
                        return true
                    }

                })
                .submit(width, height)
        }
    }

    /** dp 转像素（四舍五入） */
    private fun dp2px(context: Context, dpValue: Float): Int {
        val scale: Float = context.resources.displayMetrics.density
        return (dpValue * scale + 0.5f).toInt()
    }
}