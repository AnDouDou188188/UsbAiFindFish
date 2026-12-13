package com.ayf.demo

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.chad.library.adapter.base.BaseQuickAdapter
import com.chad.library.adapter.base.BaseViewHolder
import com.ayf.ausbc.base.BaseDialog
import com.ayf.ausbc.render.effect.bean.CameraEffect
import com.ayf.utils.MMKVUtils
import com.ayf.ausbc.utils.Utils
import com.ayf.utils.imageloader.ImageLoaders

/**
 * 滤镜/动画特效选择弹窗（底部弹出）。
 *
 * 功能：
 * 1. 两个页签：滤镜（FILTER）与动画（ANIMATION），横向滑动列表展示特效缩略图；
 * 2. 点击特效项回调 [OnEffectClickListener]，由宿主页面应用到渲染管线；
 * 3. 当前选中项通过 MMKV 持久化，下次打开自动定位并高亮。
 */
@SuppressLint("NotifyDataSetChanged")
class EffectListDialog(activity: Activity) : BaseDialog(activity, portraitWidthRatio = 1f),
    View.OnClickListener {
    private var mListener: OnEffectClickListener? = null
    private var mAdapter: EffectListAdapter? = null
    private var mRecyclerView: RecyclerView? = null
    private var mFilterTabBtn: TextView? = null
    private var mAnimTabBtn: TextView? = null
    private var mEffectList: ArrayList<CameraEffect> = ArrayList()
    private val mEffectMap = HashMap<Int, List<CameraEffect>>()

    /** 弹窗布局资源 ID */
    override fun getContentLayoutId(): Int = R.layout.dialog_effects

    /**
     * 初始化：设置底部弹出动画与窗口尺寸（高度按屏幕宽度比例裁剪），
     * 构建横向特效列表，绑定页签与条目点击事件。
     */
    init {
        mDialog.window?.let {
            it.setGravity(Gravity.BOTTOM)
            it.setWindowAnimations(R.style.camera2_anim_down_to_top)

            it.attributes?.run {
                width = WindowManager.LayoutParams.MATCH_PARENT
                height = (200f / 360f * Utils.getScreenWidth(activity)).toInt()
                mDialog.window?.attributes = this
            }
        }

        mDialog.window?.setDimAmount(0f)
        setCanceledOnTouchOutside(true)
        setCancelable(true)
        // recycler view
        mAdapter = EffectListAdapter().apply {
            setOnItemChildClickListener { _, _, position ->
                data.getOrNull(position)?.let {
                    if (getCurrEffect()?.id == it.id) {
                        return@setOnItemChildClickListener
                    }
                    setCurrEffect(it)
                    mListener?.onEffectClick(it)
                    notifyDataSetChanged()
                }
            }
        }
        mRecyclerView = mDialog.findViewById(R.id.filterRv)
        mFilterTabBtn = mDialog.findViewById(R.id.tabFilterBtn)
        mAnimTabBtn = mDialog.findViewById(R.id.tabAnimBtn)
        mAnimTabBtn?.setOnClickListener(this)
        mFilterTabBtn?.setOnClickListener(this)
        mRecyclerView?.layoutManager =
            LinearLayoutManager(mDialog.context, LinearLayoutManager.HORIZONTAL, false)
        mRecyclerView?.adapter = mAdapter
    }

    /**
     * 设置特效数据源并初始化页签/列表。
     * 优先展示上次选中的动画特效，否则默认展示滤镜页签。
     *
     * @param list 全部特效（包含滤镜与动画两类）
     * @param listener 特效点击回调
     */
    fun setData(list: List<CameraEffect>, listener: OnEffectClickListener) {
        mListener = listener
        mEffectList.clear()
        mEffectList.addAll(list)
        initEffectData()
        initEffectTabs()
    }

    /** 从 MMKV 读取上次选中的滤镜 ID（默认无滤镜） */
    private fun getCurFilterId() = MMKVUtils.getInt(KEY_FILTER, CameraEffect.ID_NONE_FILTER)

    /** 从 MMKV 读取上次选中的动画特效 ID（默认无动画） */
    private fun getCurAnimationId() = MMKVUtils.getInt(KEY_ANIMATION, CameraEffect.ID_NONE_ANIMATION)

    /**
     * 初始化页签状态：根据上次选中的特效类型（动画优先）
     * 决定默认选中哪个页签，并同步页签字体、颜色、下划线及列表数据。
     */
    private fun initEffectTabs() {
        getCurAnimationId().let { curAnimId ->
            if (curAnimId != CameraEffect.ID_NONE_ANIMATION) {
                mAnimTabBtn?.typeface = Typeface.DEFAULT_BOLD
                mAnimTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.black))
                mAnimTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
                    0,
                    0,
                    0,
                    R.drawable.ic_tab_line_blue
                )
                mFilterTabBtn?.typeface = Typeface.DEFAULT
                mFilterTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.common_a8_black))
                mFilterTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
                    0,
                    0,
                    0,
                    R.drawable.ic_tab_line_white
                )
                mAdapter?.setNewData(mEffectMap[CameraEffect.CLASSIFY_ID_ANIMATION])
                mAdapter?.setCurrEffect(mAdapter?.data?.find { it.id == curAnimId })
                return
            }
        }
        val curFilterId = getCurFilterId()
        mFilterTabBtn?.typeface = Typeface.DEFAULT_BOLD
        mFilterTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.black))
        mFilterTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
            0,
            0,
            0,
            R.drawable.ic_tab_line_blue
        )
        mAnimTabBtn?.typeface = Typeface.DEFAULT
        mAnimTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.common_a8_black))
        mAnimTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
            0,
            0,
            0,
            R.drawable.ic_tab_line_white
        )
        mAdapter?.setNewData(mEffectMap[CameraEffect.CLASSIFY_ID_FILTER])
        mAdapter?.setCurrEffect(mAdapter?.data?.find { it.id == curFilterId })
    }

    /**
     * 按分类（滤镜/动画）将特效分组缓存到 [mEffectMap]，
     * 切页签时直接从缓存取数，避免重复过滤。
     */
    private fun initEffectData() {
        // filter list
        mEffectList.filter {
            it.classifyId == CameraEffect.CLASSIFY_ID_FILTER
        }.let {
            val list = ArrayList<CameraEffect>().apply {
                addAll(it)
            }
            mEffectMap[CameraEffect.CLASSIFY_ID_FILTER] = list
        }
        // animation list
        mEffectList.filter {
            it.classifyId == CameraEffect.CLASSIFY_ID_ANIMATION
        }.let {
            val list = ArrayList<CameraEffect>().apply {
                addAll(it)
            }
            mEffectMap[CameraEffect.CLASSIFY_ID_ANIMATION] = list
        }
    }

    /**
     * 页签点击回调：切换滤镜/动画列表，并恢复对应的上次选中项。
     * 选中页签用粗体 + 黑色文字 + 蓝色下划线，未选中页签用常规体 + 灰色 + 白色下划线。
     *
     * @param v 被点击的页签视图
     */
    override fun onClick(v: View?) {
        when (v?.id) {
            R.id.tabFilterBtn -> {
                mFilterTabBtn?.typeface = Typeface.DEFAULT_BOLD
                mFilterTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.black))
                mFilterTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
                    0,
                    0,
                    0,
                    R.drawable.ic_tab_line_blue
                )
                mAnimTabBtn?.typeface = Typeface.DEFAULT
                mAnimTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.common_a8_black))
                mAnimTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
                    0,
                    0,
                    0,
                    R.drawable.ic_tab_line_white
                )
                mAdapter?.setNewData(mEffectMap[CameraEffect.CLASSIFY_ID_FILTER])
                mAdapter?.setCurrEffect(mAdapter?.data?.find { it.id == getCurFilterId() })
            }
            R.id.tabAnimBtn -> {
                mAnimTabBtn?.typeface = Typeface.DEFAULT_BOLD
                mAnimTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.black))
                mAnimTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
                    0,
                    0,
                    0,
                    R.drawable.ic_tab_line_blue
                )
                mFilterTabBtn?.typeface = Typeface.DEFAULT
                mFilterTabBtn?.setTextColor(getDialog().context.resources.getColor(R.color.common_a8_black))
                mFilterTabBtn?.setCompoundDrawablesWithIntrinsicBounds(
                    0,
                    0,
                    0,
                    R.drawable.ic_tab_line_white
                )
                mAdapter?.setNewData(mEffectMap[CameraEffect.CLASSIFY_ID_ANIMATION])
                mAdapter?.setCurrEffect(mAdapter?.data?.find { it.id == getCurAnimationId() })
            }
            else -> {
            }
        }
    }

    /** 特效点击回调接口，供宿主页面应用特效到渲染管线 */
    interface OnEffectClickListener {
        fun onEffectClick(effect: CameraEffect)
    }

    companion object {
        const val KEY_FILTER = "filter"
        const val KEY_ANIMATION = "animation"
    }
}

private class EffectListAdapter :
    BaseQuickAdapter<CameraEffect, BaseViewHolder>(R.layout.dialog_effect_item) {

    private var mCurrEffect: CameraEffect? = null

    /**
     * 更新当前选中特效，并精准局部刷新旧/新两个条目，避免全量重绑。
     *
     * @param effect 新选中的特效（可空）
     */
    fun setCurrEffect(effect: CameraEffect?) {
        val oldPosition = getPosition(mCurrEffect)
        mCurrEffect = effect
        val newPosition = getPosition(effect)
        if (oldPosition != newPosition) {
            if (oldPosition != -1) {
                notifyItemChanged(oldPosition)
            }
            if (newPosition != -1) {
                notifyItemChanged(newPosition)
            }
        }
    }

    /** 获取当前选中的特效 */
    fun getCurrEffect(): CameraEffect? = mCurrEffect

    /**
     * 在列表数据中查找指定特效的下标。
     *
     * @param cameraEffect 目标特效
     * @return 下标；不存在时返回 -1
     */
    private fun getPosition(cameraEffect: CameraEffect?): Int {
        var position = -1
        cameraEffect ?: return position
        data.forEachIndexed { index, filter ->
            if (filter.id == cameraEffect.id) {
                position = index
                return@forEachIndexed
            }
        }
        return position
    }

    /**
     * 绑定特效条目：设置名称、加载封面（本地资源或网络 URL 圆形图），
     * 并根据选中状态切换文字颜色与勾选图标。
     *
     * @param helper ViewHolder
     * @param item 特效数据
     */
    override fun convert(helper: BaseViewHolder, item: CameraEffect) {
        helper.setText(R.id.effectName, item.name)
        helper.getView<ImageView>(R.id.effectIv).also {
            item.coverResId?.apply {
                ImageLoaders.of(mContext).loadCircle(it, this, R.drawable.effect_none)
                return@also
            }
            ImageLoaders.of(mContext).loadCircle(it, item.coverUrl, R.drawable.effect_none)
        }
        helper.addOnClickListener(R.id.effectIv)
        // update check status
        (mCurrEffect?.id == item.id).let { isCheck ->
            val textColor = if (isCheck) 0xFF2E5BFF else 0xFF232325
            helper.setTextColor(R.id.effectName, textColor.toInt())
            helper.setVisible(R.id.effectCheckIv, isCheck)
        }

    }
}