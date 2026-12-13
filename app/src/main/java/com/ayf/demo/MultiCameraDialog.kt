package com.ayf.demo

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.ayf.ausbc.base.BaseBottomDialog
import com.ayf.demo.databinding.DialogMultiCamerasBinding

/**
 * 多路 USB 摄像头弹窗（底部弹窗容器）。
 *
 * 职责：
 * 1. 承载 [DemoMultiCameraFragment]，用于同屏预览/控制多路 UVC 摄像头；
 * 2. 提供右上角"收起"按钮关闭弹窗；
 * 3. 底部弹窗向上偏移 200dp，漏出主界面预览区域。
 *
 * @author Created by ayf on 2022/7/23
 */
class MultiCameraDialog : BaseBottomDialog() {
    private lateinit var mViewBinding: DialogMultiCamerasBinding

    /**
     * 初始化视图：绑定"收起"按钮点击事件，并将多路预览 Fragment
     * 挂载到弹窗内的容器中（使用 commitAllowingStateLoss 防止快速关闭时崩溃）。
     */
    override fun initView() {
        mViewBinding.multiCameraDialogHide.setOnClickListener {
            // 点击"收起"直接关闭底部弹窗
            hide()
        }
        // 将多路摄像头控制 Fragment 动态挂载到弹窗容器
        childFragmentManager.beginTransaction()
            .add(R.id.multi_camera_dialog_container, DemoMultiCameraFragment())
            .commitAllowingStateLoss()
    }

    /**
     * 初始化数据：设置弹窗顶部留白，避免挡住主界面预览。
     */
    override fun initData() {
        setTopOffset(200)
    }

    /**
     * 创建弹窗根视图，并持有 ViewBinding 引用。
     *
     * @param inflater 布局解析器
     * @param container 父容器（可为空）
     * @return 弹窗根视图
     */
    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View? {
        mViewBinding = DialogMultiCamerasBinding.inflate(inflater, container, false)
        return mViewBinding.root
    }

}