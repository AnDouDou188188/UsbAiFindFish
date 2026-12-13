package com.ayf.demo

import android.content.Context
import android.hardware.usb.UsbDevice
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.GridLayoutManager
import com.chad.library.adapter.base.BaseQuickAdapter
import com.chad.library.adapter.base.BaseViewHolder
import com.ayf.ausbc.MultiCameraClient
import com.ayf.ausbc.base.MultiCameraFragment
import com.ayf.ausbc.callback.ICameraStateCallBack
import com.ayf.ausbc.callback.ICaptureCallBack
import com.ayf.ausbc.camera.CameraUVC
import com.ayf.ausbc.camera.bean.CameraRequest
import com.ayf.ausbc.utils.ToastUtils
import com.ayf.demo.databinding.FragmentMultiCameraBinding

/**
 * 多路 USB（UVC）摄像头同屏预览示例。
 *
 * 功能：
 * 1. 接收 USB 设备插拔事件，自动为每路摄像头生成网格卡片（2 列）
 * 2. 每路摄像头支持单独开关、单独拍照、单独录像
 * 3. 多路设备逐个申请 USB 权限，避免权限弹窗重叠冲突
 *
 * 配合 [com.ayf.ausbc.base.MultiCameraFragment] 的 USB 广播监听工作。
 *
 * @author Created by ayf on 2022/7/20
 */
class DemoMultiCameraFragment : MultiCameraFragment(), ICameraStateCallBack {
    private lateinit var mAdapter: CameraAdapter
    private lateinit var mViewBinding: FragmentMultiCameraBinding
    private val mCameraList by lazy {
        ArrayList<MultiCameraClient.ICamera>()
    }
    private val mHasRequestPermissionList by lazy {
        ArrayList<MultiCameraClient.ICamera>()
    }

    /**
     * USB 摄像头已接入回调：将新设备加入列表并刷新适配器。
     * 当列表非空时隐藏"未检测到设备"提示文案。
     *
     * @param camera 尚未打开的摄像头实例（仅具备设备信息）
     */
    override fun onCameraAttached(camera: MultiCameraClient.ICamera) {
        mAdapter.data.add(camera)
        mAdapter.notifyItemInserted(mAdapter.data.size - 1)
        mViewBinding.multiCameraTip.visibility = View.GONE
    }

    /**
     * USB 摄像头已拔出回调：关闭该设备并同步移除列表条目。
     * 列表清空后重新显示"未检测到设备"提示。
     *
     * @param camera 已被拔出的摄像头实例
     */
    override fun onCameraDetached(camera: MultiCameraClient.ICamera) {
        mHasRequestPermissionList.remove(camera)
        for ((position, cam) in mAdapter.data.withIndex()) {
            if (cam.getUsbDevice().deviceId == camera.getUsbDevice().deviceId) {
                camera.closeCamera()
                mAdapter.data.removeAt(position)
                mAdapter.notifyItemRemoved(position)
                break
            }
        }
        if (mAdapter.data.isEmpty()) {
            mViewBinding.multiCameraTip.visibility = View.VISIBLE
        }
    }

    /**
     * 根据 USB 设备创建具体摄像头实现（UVC 协议）。
     *
     * @param ctx 宿主上下文
     * @param device 已识别的 USB 设备
     * @return [CameraUVC] 实例
     */
    override fun generateCamera(ctx: Context, device: UsbDevice): MultiCameraClient.ICamera {
        return CameraUVC(ctx, device)
    }

    /**
     * USB 摄像头连接成功回调：
     * 1. 找到对应的列表项并打开预览（绑定 TextureView）
     * 2. 设置状态回调，用于同步开关/录像图标
     * 3. 为其它尚未授权的新设备逐个申请 USB 权限（避免并发弹窗）
     *
     * @param camera 刚连接成功的摄像头实例
     */
    override fun onCameraConnected(camera: MultiCameraClient.ICamera) {
        for ((position, cam) in mAdapter.data.withIndex()) {
            if (cam.getUsbDevice().deviceId == camera.getUsbDevice().deviceId) {
                val textureView = mAdapter.getViewByPosition(position, R.id.multi_camera_texture_view)
                cam.openCamera(textureView, getCameraRequest())
                cam.setCameraStateCallBack(this)
                break
            }
        }
        // request permission for other camera
        mAdapter.data.forEach { cam ->
            val device = cam.getUsbDevice()
            if (! hasPermission(device)) {
                mHasRequestPermissionList.add(cam)
                requestPermission(device)
                return@forEach
            }
        }
    }

    /**
     * USB 摄像头断开回调：释放摄像头资源（停止预览、释放 UVC 句柄）。
     *
     * @param camera 刚断开的摄像头实例
     */
    override fun onCameraDisConnected(camera: MultiCameraClient.ICamera) {
        camera.closeCamera()
    }


    /**
     * 单路摄像头状态回调：失败时 Toast 提示，并同步刷新对应列表项图标。
     *
     * @param self 触发状态的摄像头
     * @param code 状态码（如 ERROR / CLOSED / OPENED）
     * @param msg 附加信息（错误描述）
     */
    override fun onCameraState(
        self: MultiCameraClient.ICamera,
        code: ICameraStateCallBack.State,
        msg: String?
    ) {
        if (code == ICameraStateCallBack.State.ERROR) {
            ToastUtils.show(msg ?: "open camera failed.")
        }
        for ((position, cam) in mAdapter.data.withIndex()) {
            if (cam.getUsbDevice().deviceId == self.getUsbDevice().deviceId) {
                mAdapter.notifyItemChanged(position, "switch")
                break
            }
        }
    }


    /**
     * 初始化视图：搭建 2 列网格列表，绑定拍照/录像按钮点击事件。
     * 拍照与录像回调均只做 Toast 提示 + 局部刷新图标。
     */
    override fun initView() {
        super.initView()
        openDebug(true)
        mAdapter = CameraAdapter()
        mAdapter.setNewData(mCameraList)
        mAdapter.bindToRecyclerView(mViewBinding.multiCameraRv)
        mViewBinding.multiCameraRv.adapter = mAdapter
        mViewBinding.multiCameraRv.layoutManager = GridLayoutManager(requireContext(), 2)
        mAdapter.setOnItemChildClickListener { adapter, view, position ->
            val camera = adapter.data[position] as MultiCameraClient.ICamera
            when (view.id) {
                R.id.multi_camera_capture_image -> {
                    camera.captureImage(object : ICaptureCallBack {
                        override fun onBegin() {}

                        override fun onError(error: String?) {
                            ToastUtils.show(error ?: "capture image failed")
                        }

                        override fun onComplete(path: String?) {
                            ToastUtils.show(path ?: "capture image success")
                        }
                    })
                }
                R.id.multi_camera_capture_video -> {
                    if (camera.isRecording()) {
                        camera.captureVideoStop()
                        return@setOnItemChildClickListener
                    }
                    camera.captureVideoStart(object : ICaptureCallBack {
                        override fun onBegin() {
                            mAdapter.notifyItemChanged(position, "video")
                        }

                        override fun onError(error: String?) {
                            mAdapter.notifyItemChanged(position, "video")
                            ToastUtils.show(error ?: "capture video failed")
                        }

                        override fun onComplete(path: String?) {
                            mAdapter.notifyItemChanged(position, "video")
                            ToastUtils.show(path ?: "capture video success")
                        }
                    })
                }
                else -> {
                }
            }
        }
    }

    /**
     * 创建 Fragment 根视图并持有 ViewBinding。
     *
     * @param inflater 布局解析器
     * @param container 父容器
     * @return Fragment 根视图
     */
    override fun getRootView(inflater: LayoutInflater, container: ViewGroup?): View {
        mViewBinding = FragmentMultiCameraBinding.inflate(inflater, container, false)
        return mViewBinding.root
    }

    /**
     * 构造多路摄像头预览参数（640x480，兼顾流畅度与带宽）。
     * 多路设备同时预览时分辨率不宜过高，否则带宽/解码压力过大。
     *
     * @return 摄像头请求参数
     */
    private fun getCameraRequest(): CameraRequest {
        return CameraRequest.Builder()
            .setPreviewWidth(640)
            .setPreviewHeight(480)
            .create()
    }

    /**
     * 多路摄像头列表适配器。
     * 每项展示：设备名、开关状态图标、拍照按钮、录像按钮。
     */
    inner class CameraAdapter :
        BaseQuickAdapter<MultiCameraClient.ICamera, BaseViewHolder>(R.layout.layout_item_camera) {

        /**
         * 首次绑定条目数据：设置设备名、注册按钮点击、
         * 根据摄像头开关/录像状态刷新图标。
         *
         * @param helper ViewHolder
         * @param camera 当前条目对应的摄像头（可为空）
         */
        override fun convert(helper: BaseViewHolder, camera: MultiCameraClient.ICamera?) {
            camera ?: return
            helper.setText(R.id.multi_camera_name, camera.getUsbDevice().deviceName)
            helper.addOnClickListener(R.id.multi_camera_capture_video)
            helper.addOnClickListener(R.id.multi_camera_capture_image)
            helper.getView<ImageView>(R.id.multi_camera_switch).setImageResource(
                if (camera.isCameraOpened()) R.mipmap.ic_switch_on else R.mipmap.ic_switch_off
            )
            helper.getView<ImageView>(R.id.multi_camera_capture_video).setImageResource(
                if (camera.isRecording()) R.mipmap.ic_capture_video_on else R.mipmap.ic_capture_video_off
            )
        }

        /**
         * 局部刷新条目（payload 机制）：避免全部重绑导致预览闪屏。
         * - payload == "switch"：仅刷新开关图标
         * - payload == "video"：仅刷新录像图标
         *
         * @param helper ViewHolder
         * @param camera 当前条目对应的摄像头
         * @param payloads 局部刷新标识集合
         */
        override fun convertPayloads(
            helper: BaseViewHolder,
            camera: MultiCameraClient.ICamera?,
            payloads: MutableList<Any>
        ) {
            camera ?: return
            if (payloads.isEmpty()) {
                return
            }
            helper.setText(R.id.multi_camera_name, camera.getUsbDevice().deviceName)
            helper.addOnClickListener(R.id.multi_camera_capture_video)
            helper.addOnClickListener(R.id.multi_camera_capture_image)
            // local update
            val switchIv = helper.getView<ImageView>(R.id.multi_camera_switch)
            val captureVideoIv = helper.getView<ImageView>(R.id.multi_camera_capture_video)
            if (payloads.find { "switch" == it } != null) {
                if (camera.isCameraOpened()) {
                    switchIv.setImageResource(R.mipmap.ic_switch_on)
                } else {
                    switchIv.setImageResource(R.mipmap.ic_switch_off)
                }
            }
            if (payloads.find { "video" == it } != null) {
                if (camera.isRecording()) {
                    captureVideoIv.setImageResource(R.mipmap.ic_capture_video_on)
                } else {
                    captureVideoIv.setImageResource(R.mipmap.ic_capture_video_off)
                }
            }
        }
    }
}