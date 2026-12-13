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

import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.ayf.ausbc.base.BaseFragment
import com.ayf.ausbc.camera.ICameraStrategy
import com.ayf.ausbc.camera.Camera1Strategy
import com.ayf.ausbc.camera.bean.CameraRequest
import com.ayf.ausbc.utils.Logger
import com.ayf.ausbc.utils.ToastUtils
import com.ayf.ausbc.widget.AspectRatioGLSurfaceView
import com.ayf.demo.databinding.FragmentGlsurfaceBinding

/**
 * OpenGL SurfaceView 预览示例页面。
 *
 * 演示 Camera1 预览输出到 [AspectRatioGLSurfaceView] 的完整链路：
 * 1. GLSurfaceView 只负责创建 GL 环境与 SurfaceTexture；
 * 2. SurfaceTexture 创建后立即在 GL 线程创建 FBO（离线帧缓冲）；
 * 3. 相机预览帧写入该 SurfaceTexture 后，可被后续美颜/滤镜等 GL 管线二次处理。
 *
 * @author Created by ayf on 2022/2/24
 */
class GlSurfaceFragment: BaseFragment() {

    private lateinit var mViewBinding: FragmentGlsurfaceBinding

    /** 相机策略：使用 Camera1（前置兼容性好，方便旧设备调试） */
    private val mCamera: ICameraStrategy by lazy {
        Camera1Strategy(requireContext())
    }

    /**
     * 创建 Fragment 根视图并持有 ViewBinding。
     *
     * @param inflater 布局解析器
     * @param container 父容器
     * @return Fragment 根视图
     */
    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        mViewBinding = FragmentGlsurfaceBinding.inflate(inflater, container, false)
        return mViewBinding.root
    }

    /**
     * 初始化视图：配置 GLSurfaceView 缓冲尺寸/宽高比，
     * 监听 Surface 生命周期：创建时建 FBO 并启动预览，销毁时停止预览。
     */
    override fun initView() {
        super.initView()
        mViewBinding.glSurfaceView.setDefaultBufferSize(CAMERA_PREVIEW_WIDTH, CAMERA_PREVIEW_HEIGHT)
        mViewBinding.glSurfaceView.setAspectRatio(CAMERA_PREVIEW_WIDTH, CAMERA_PREVIEW_HEIGHT)
        mViewBinding.glSurfaceView.setOnSurfaceLifecycleListener(object : AspectRatioGLSurfaceView.OnSurfaceLifecycleListener {
            override fun onSurfaceCreated(surface: SurfaceTexture?) {
                if (surface == null) {
                    ToastUtils.show("预览失败，SurfaceTexture=null")
                    return
                }
                // ★ FBO 必须在 GL 线程（onSurfaceCreated 回调线程）创建，
                //   原实现在 Dispatchers.IO 上执行 GLES20 调用——没有 EGL 上下文，必然失败
                createFBO(CAMERA_PREVIEW_WIDTH, CAMERA_PREVIEW_HEIGHT)

                mCamera.startPreview(getCameraRequest(), surface)
            }

            override fun onSurfaceDestroyed() {
                mCamera.stopPreview()
            }
        })
    }

    /**
     * 构造相机预览参数（1280x720）。
     *
     * @return 摄像头请求参数
     */
    private fun getCameraRequest(): CameraRequest {
        return CameraRequest.Builder()
            .setFrontCamera(false)
            .setPreviewWidth(CAMERA_PREVIEW_WIDTH)
            .setPreviewHeight(CAMERA_PREVIEW_HEIGHT)
            .create()
    }

    /**
     * 创建离屏帧缓冲对象（FBO）并挂载颜色纹理。
     *
     * 必须在 GL 线程（onSurfaceCreated 回调线程）调用，
     * 否则没有 EGL 上下文，所有 GLES20 调用必然失败。
     *
     * @param width 帧缓冲宽度
     * @param height 帧缓冲高度
     * @return FBO 句柄
     */
    private fun createFBO(width: Int, height: Int): Int {
        val fboBuffers = IntArray(1)
        // 1. 创建、绑定FBO
        GLES20.glGenFramebuffers(1, fboBuffers, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboBuffers[0])

        // 2. 创建FBO（普通）纹理，将其绑定到FBO
        val fboId = createTexture()
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            fboId,
            0
        )

        // 3. 设置FBO分配内存的大小
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0,
            GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Logger.e(TAG, "glFramebufferTexture2D err = ${GLES20.glGetError()}")
        }

        // 4. 解绑纹理和FBO
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return fboBuffers[0]
    }

    /**
     * 创建一张空白的 2D 纹理，设置常用采样参数（缩小用 NEAREST、放大用 LINEAR，
     * 边缘钳制防止采样越界），供 FBO 颜色附件使用。
     *
     * @return 纹理句柄
     */
    private fun createTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        Logger.i(TAG, "create texture, id = ${textures[0]}")
        return textures[0]
    }

    companion object {
        private const val TAG = "GlSurfaceFragment"
        private const val CAMERA_PREVIEW_WIDTH = 1280
        private const val CAMERA_PREVIEW_HEIGHT = 720
    }
}