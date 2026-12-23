package com.ayf.ausbc.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.ayf.uvc.UVCCamera

/**
 * 状态 HUD：摄像头源 + YOLO 开关 chip + 透明度滑块 + 运动 + 水深
 *
 * 布局：
 *   ┌─────────────────────────────────────────────┐
 *   │            [● USB]   后置   前置             │
 *   │ [✓YOLO]       ▬▬▬●▬▬  82%                   │  ← chip 样式开关，一目了然
 *   │ ─────────────────────────────────────────── │
 *   │ ● 人  x2  85%                               │
 *   │ ─────────────────────────────────────────── │
 *   │ ● 运动 ...  ● 水深 ...                       │
 *   └─────────────────────────────────────────────┘
 */
class StatusHudView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class YoloItem(val name: String, val count: Int, val prob: Float)

    // ============================================================
    // 尺寸
    // ============================================================
    private val density = context.resources.displayMetrics.density
    private val scaledDensity = context.resources.displayMetrics.scaledDensity
    private val screenWidthPx = context.resources.displayMetrics.widthPixels

    private val padH = 14f * density
    private val padV = 10f * density
    private val dotRadius = 4.5f * density
    private val barHeight = 6f * density
    private val progressBarH = 5f * density

    private val textSizePx = 12f * scaledDensity
    private val textSizeLarge = 13f * scaledDensity
    // ★ 上架合规（华为审核可读性）：次要文字由 10sp 提升到 11sp，避免过小字体被判不可读
    private val textSizeSmall = 11f * scaledDensity

    // ★ YOLO 结果网格：两列布局、最多 3 行（6 格），识别多目标时不再每类占一行把 HUD 拉长
    private val yoloRowH = textSizePx * 1.5f
    private val yoloColGap = 12f * density
    private val yoloMaxCells = 6

    private val lineGap = 6f * density
    private val dotLabelGap = 8f * density
    // ★ 美化：卡片圆角 8→14dp，大圆角玻璃质感更现代
    private val cardRadius = 14f * density
    private val sectionGap = 8f * density
    private val dividerHeight = 1f * density

    // 摄像头胶囊
    private val camBadgeH = 28f * density
    private val camBadgePadH = 10f * density
    private val camBadgeGap = 8f * density

    // YOLO chip（跟摄像头胶囊视觉语言一致：开=彩色实心，关=灰色描边）
    // ★ 按钮尺寸统一：chip 20→26dp、行高 22→30dp（原偏小难点按，加大后与 28dp 摄像头胶囊协调，仍不占过多空间）
    private val statusRowH = 30f * density
    // ★ 美化：chip 26→28dp，与摄像头分段控件同高，行内更整齐
    private val chipH = 28f * density
    private val chipPadH = 8f * density
    private val chipDotR = 3f * density
    private val chipDotGap = 5f * density
    private val chipGap = 8f * density           // chip 之间
    private val chipSliderGap = 14f * density    // chip 和滑块之间
    // ★ 美化版 chip：左侧矢量图标（准星 / 调节杆），图标 + 文字整体居中
    private val chipIconR = 4.5f * density
    private val chipIconGap = 5f * density
    private val picIconW = 10f * density

    // ★ 美化版亮度（透明度）滑条：太阳图标 + 渐变轨道 + 发光 thumb + 百分比胶囊
    private val alphaSliderBarW = 64f * density
    private val alphaSliderBarH = 4f * density
    private val alphaSliderThumbInnerR = 3.5f * density
    private val alphaSliderThumbRingR = 5.5f * density
    private val alphaSliderThumbHaloR = 8f * density
    private val alphaSliderGap = 6f * density
    private val alphaSliderSunD = 12f * density
    private val alphaSliderSunGap = 6f * density
    private val alphaPctChipH = 18f * density
    private val alphaPctChipPadH = 5f * density

    // ★ HUD 折叠徽标（对齐鸿蒙 TopHudView：“HUD + chevron”胶囊，点击折叠/展开）
    private val hudBadgePadH = 5f * density
    private val hudBadgeGap = 8f * density
    // ★ 美化：自绘 chevron 替代 ▾/▸ 字符，避免字体渲染粗糙
    private val hudChevronW = 8f * density
    private val hudChevronGap = 4f * density

    private val maxCardWidth = screenWidthPx * 0.92f
    private val minCardWidth = screenWidthPx * 0.85f
    private val maxDisplayLines = 12

    // ---------- Paint ----------
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x33FFFFFF
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22FFFFFF
        strokeWidth = dividerHeight
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        strokeWidth = 1.5f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val camBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = 0xAAFFFFFF.toInt()
    }
    private val statusStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFF6E7681.toInt()
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = textSizePx
        typeface = Typeface.DEFAULT_BOLD
    }
    private val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = textSizeLarge
        typeface = Typeface.DEFAULT_BOLD
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // ★ 上架合规：灰字亮度提升（#C9CFD8），保证深色卡片上对比度 ≥ 7:1
        color = 0xFFC9CFD8.toInt()
        textSize = textSizeSmall
        typeface = Typeface.DEFAULT
    }
    private val camBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 12f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }
    // ★ chip 文字：13sp，与加大后的 chip 高度（26dp）匹配，可读性更好
    private val chipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE0E0E0.toInt()
        textSize = 13f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }
    // ★ HUD 折叠徽标文字：11sp 白字（原 9sp 过小，提升可读性）
    private val hudBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 11f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }
    private val hudBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hudBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x8C00E5FF.toInt()
    }
    // ★ 美化：矢量图标（准星/调节杆/太阳/chevron）描边笔 + 胶囊顶部高光笔
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glossPath = Path()
    // ★ 专用渐变笔：只挂 shader 从不 setColor（setColor 会改 paint.alpha，使 shader 颜色被二次乘 alpha 变暗）
    private val gradientPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val cardRect = RectF()
    private val barRect = RectF()
    private val badgeRect = RectF()

    private val sourceHitRects = mutableListOf<RectF>()
    private var mPendingSourceIndex: Int = -1

    // ★ YOLO chip 热区
    private val yoloChipRect = RectF()
    private var mPendingYoloToggle = false
    /** ★ YOLO chip 按下时刻（毫秒）：区分短按开关 / 长按识别设置 */
    private var mYoloDownTime = 0L

    // ★ HUD 折叠态（对齐鸿蒙 TopHudView）：折叠时仅显示第一行
    //   （HUD 徽标 + 相机胶囊 + 透明度滑条），隐藏功能胶囊/识别结果/运动/水深
    var collapsed: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); invalidate()
        }
    private val hudBadgeRect = RectF()
    private var mPendingHudToggle = false

    /** ★ 画面设置入口（HUD 第二行「画面」胶囊，替代原右侧独立悬浮按钮） */
    var onShowPictureSettings: (() -> Unit)? = null
    private val pictureChipRect = RectF()
    private var mPendingPictureChip = false
    /** ★ 画面增强模式是否开启（「画面」胶囊简要提示：画面·增强） */
    var pictureEnhanceOn: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }
    /** ★ 曲面纠正是否开启（「画面」胶囊简要提示：画面·纠正） */
    var pictureFisheyeOn: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }
    /** ★ 去水增强是否开启（「画面」胶囊简要提示：画面·去水） */
    var pictureWaterRemoveOn: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    private val alphaSliderBarRect = RectF()
    private val alphaSliderTouchRect = RectF()
    private var mDraggingAlpha = false

    private var messageLines: List<String> = emptyList()

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            handler.postDelayed(this, 80L)
        }
    }

    /** ★ 透明度变化回调（用户拖动滑块时触发，供外部持久化） */
    var onCardAlphaChanged: ((Float) -> Unit)? = null

    var cardAlpha: Float = DEFAULT_CARD_ALPHA
        set(v) {
            val clamped = v.coerceIn(MIN_CARD_ALPHA, MAX_CARD_ALPHA)
            if (field == clamped) return
            field = clamped
            updateCardPaintShader()
            invalidate()
            onCardAlphaChanged?.invoke(clamped)
        }

    // ---------- 摄像头源 ----------
    var cameraSources: List<String> = emptyList()
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); refreshVisibility(); invalidate()
        }

    var currentSourceIndex: Int = 0
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    var onSourceSelected: ((Int) -> Unit)? = null

    // ---------- YOLO ----------
    var yoloEnabled: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); refreshVisibility(); invalidate()
        }

    var yoloData: String = ""
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); invalidate()
        }

    /** ★ 当前识别模型名（如 yolo26n / fishn，已去掉 _640 分辨率后缀）：
     *  显示在 YOLO chip 上（对齐鸿蒙 HUD 徽标显示真实模型名的交互） */
    var yoloModelName: String = ""
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); invalidate()
        }

    var onYoloToggle: (() -> Unit)? = null

    /** ★ YOLO chip 长按：弹出识别设置（与底部“识别”按钮长按一致，对齐鸿蒙交互） */
    var onYoloLongPress: (() -> Unit)? = null

    // ---------- 运动 / 水深 / 消息 ----------
    var threshold: Float = 0.35f
        set(v) { if (field != v) { field = v; invalidate() } }

    var motionEnabled: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); refreshRunning(); refreshVisibility()
        }

    var depthEnabled: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            requestLayout(); refreshRunning(); refreshVisibility()
        }

    var message: String? = null
        set(value) {
            if (field == value) return
            field = value
            requestLayout(); refreshVisibility(); invalidate()
        }

    var messageColor: Int = Color.WHITE
        set(value) { if (field != value) { field = value; invalidate() } }

    fun clearMessage() { message = null }

    val isMessageMode: Boolean get() = !message.isNullOrEmpty()

    init {
        updateCardPaintShader()
    }

    private fun updateCardPaintShader() {
        val topA = (cardAlpha * 255).toInt().coerceIn(0, 255)
        val botA = ((cardAlpha - 0.06f).coerceAtLeast(MIN_CARD_ALPHA) * 255).toInt().coerceIn(0, 255)
        // ★ 美化：背景渐变偏深蓝灰（#131A24 → #0A0F16），玻璃质感更通透
        cardPaint.shader = LinearGradient(
            0f, 0f, 0f, 400f * density,
            intArrayOf((topA shl 24) or 0x131A24, (botA shl 24) or 0x0A0F16),
            null, Shader.TileMode.CLAMP
        )
    }

    // ============================================================
    // 生命周期
    // ============================================================
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isClickable = true
        isFocusable = true
        refreshRunning()
        refreshVisibility()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stop()
    }

    private fun refreshRunning() {
        if (motionEnabled || depthEnabled) start() else stop()
    }

    private fun refreshVisibility() {
        visibility = if (isMessageMode || motionEnabled || depthEnabled
            || cameraSources.isNotEmpty()
        ) VISIBLE else GONE
    }

    private fun start() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun stop() {
        handler.removeCallbacks(ticker)
    }

    fun refresh() = invalidate()

    // ============================================================
    // 触摸
    // ============================================================
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                // ★ HUD 折叠徽标（优先级最高，位于第一行左端）
                if (!hudBadgeRect.isEmpty && hudBadgeRect.contains(event.x, event.y)) {
                    mPendingHudToggle = true
                    invalidate()
                    return true
                }
                if (!alphaSliderTouchRect.isEmpty &&
                    alphaSliderTouchRect.contains(event.x, event.y)) {
                    mDraggingAlpha = true
                    updateAlphaFromTouch(event.x)
                    return true
                }
                // ★ 画面设置胶囊（第二行右半）
                if (!collapsed && !pictureChipRect.isEmpty &&
                    pictureChipRect.contains(event.x, event.y)) {
                    mPendingPictureChip = true
                    invalidate()
                    return true
                }
                if (!collapsed && !yoloChipRect.isEmpty &&
                    yoloChipRect.contains(event.x, event.y)) {
                    mPendingYoloToggle = true
                    mYoloDownTime = System.currentTimeMillis()
                    invalidate()
                    return true
                }
                for ((idx, rect) in sourceHitRects.withIndex()) {
                    if (rect.contains(event.x, event.y)) {
                        mPendingSourceIndex = idx
                        invalidate()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (mDraggingAlpha) { updateAlphaFromTouch(event.x); return true }
            }
            MotionEvent.ACTION_UP -> {
                if (mDraggingAlpha) { mDraggingAlpha = false; return true }
                if (mPendingHudToggle) {
                    mPendingHudToggle = false
                    if (hudBadgeRect.contains(event.x, event.y)) {
                        collapsed = !collapsed
                    }
                    invalidate()
                    return true
                }
                if (mPendingPictureChip) {
                    mPendingPictureChip = false
                    if (pictureChipRect.contains(event.x, event.y)) {
                        onShowPictureSettings?.invoke()
                    }
                    invalidate()
                    return true
                }
                if (mPendingYoloToggle) {
                    mPendingYoloToggle = false
                    if (yoloChipRect.contains(event.x, event.y)) {
                        // ★ 长按 >450ms 弹识别设置，短按切换开关（对齐鸿蒙 YOLO chip 交互）
                        if (System.currentTimeMillis() - mYoloDownTime >= 450L) {
                            onYoloLongPress?.invoke()
                        } else {
                            onYoloToggle?.invoke()
                        }
                    }
                    invalidate()
                    return true
                }
                if (mPendingSourceIndex >= 0) {
                    val idx = mPendingSourceIndex
                    mPendingSourceIndex = -1
                    if (idx < sourceHitRects.size && sourceHitRects[idx].contains(event.x, event.y)) {
                        if (idx != currentSourceIndex) onSourceSelected?.invoke(idx)
                    }
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (mDraggingAlpha) { mDraggingAlpha = false; return true }
                if (mPendingHudToggle) { mPendingHudToggle = false; invalidate(); return true }
                if (mPendingPictureChip) { mPendingPictureChip = false; invalidate(); return true }
                if (mPendingYoloToggle) { mPendingYoloToggle = false; invalidate(); return true }
                if (mPendingSourceIndex >= 0) {
                    mPendingSourceIndex = -1
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateAlphaFromTouch(touchX: Float) {
        if (alphaSliderBarRect.width() <= 0f) return
        val ratio = ((touchX - alphaSliderBarRect.left) / alphaSliderBarRect.width())
            .coerceIn(0f, 1f)
        cardAlpha = MIN_CARD_ALPHA + ratio * (MAX_CARD_ALPHA - MIN_CARD_ALPHA)
    }

    private fun applyAlpha(color: Int, alphaMul: Float): Int {
        val a = Color.alpha(color)
        val newA = (a * alphaMul).toInt().coerceIn(0, 255)
        return (newA shl 24) or (color and 0x00FFFFFF)
    }

    // ============================================================
    // YOLO 解析
    // ============================================================
    private fun parseYoloItems(raw: String): List<YoloItem> {
        if (raw.isEmpty()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val t = line.trim()
            if (t.isEmpty()) return@mapNotNull null
            val name = t.substringBefore(" x").trim()
            val rest = t.substringAfter(" x", "")
            val countStr = rest.substringBefore(" ").trim()
            val probStr = rest.substringAfter("平均", "").replace("%", "").trim()
            val count = countStr.toIntOrNull() ?: return@mapNotNull null
            val prob = (probStr.toFloatOrNull() ?: 0f) / 100f
            if (name.isEmpty()) null else YoloItem(name, count, prob)
        }
    }

    // ============================================================
    // message 折行
    // ============================================================
    private fun wrapMessage(raw: String, availableWidth: Float): List<String> {
        if (availableWidth <= 0f) return emptyList()
        val out = ArrayList<String>()
        val logicalLines = raw.split("\n")
        for (logical in logicalLines) {
            if (logical.isEmpty()) continue
            if (out.size >= maxDisplayLines) break
            var start = 0
            val len = logical.length
            while (start < len && out.size < maxDisplayLines) {
                var end = start
                while (end < len) {
                    val testEnd = end + 1
                    if (textPaint.measureText(logical, start, testEnd) <= availableWidth) end = testEnd
                    else break
                }
                if (end == start) end = start + 1
                out.add(logical.substring(start, end))
                start = end
            }
        }
        if (out.size >= maxDisplayLines && logicalLines.size > maxDisplayLines) {
            out[out.size - 1] = "… 还有更多（点击查看）"
        }
        return out
    }

    // ============================================================
    // 宽度计算
    // ============================================================
    /** HUD 徽标文本（chevron 由 drawHudChevron 矢量绘制，不再依赖 ▾/▸ 字符） */
    private fun hudBadgeText(): String = "HUD"

    private fun hudBadgeWidth(): Float =
        hudBadgeTextPaint.measureText(hudBadgeText()) + hudBadgePadH * 2 +
            hudChevronGap + hudChevronW

    private fun alphaSliderTotalWidth(): Float {
        val pctTextW = smallTextPaint.measureText("100%")
        return alphaSliderSunD + alphaSliderSunGap + alphaSliderBarW + alphaSliderGap +
            (pctTextW + alphaPctChipPadH * 2)
    }

    // ============================================================
    // onMeasure
    // ============================================================
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)

        var desiredWidth = minCardWidth

        if (cameraSources.isNotEmpty()) {
            // ★ 第一行（常显）：HUD 折叠徽标 + 透明度滑条（对齐鸿蒙第一行）
            var rowW = padH * 2 + hudBadgeWidth() + hudBadgeGap + alphaSliderTotalWidth()
            // ★ 第二行：摄像头源胶囊的最小宽度（实际绘制时 SpaceEvenly 平分整行）
            var camW = padH * 2
            for ((idx, label) in cameraSources.withIndex()) {
                camW += camBadgeH + camBadgePadH * 2 + camBadgeTextPaint.measureText(label)
                if (idx < cameraSources.size - 1) camW += camBadgeGap
            }
            if (camW > rowW) rowW = camW
            if (rowW > desiredWidth) desiredWidth = rowW
        }

        if (isMessageMode && !collapsed) {
            val raw = message!!
            val maxLineW = raw.split("\n").maxOfOrNull { textPaint.measureText(it) } ?: 0f
            val msgW = maxLineW + padH * 2
            if (msgW > desiredWidth) desiredWidth = msgW
        }
        // ★ YOLO 结果改为两列网格（名字超宽截断），不再按类别名长度撑宽卡片

        desiredWidth = desiredWidth.coerceIn(minCardWidth, maxCardWidth)

        val width = when (wMode) {
            MeasureSpec.EXACTLY -> wSize
            MeasureSpec.AT_MOST -> minOf(desiredWidth.toInt(), wSize)
            else -> desiredWidth.toInt()
        }

        val availableW = width - padH * 2f
        messageLines = if (isMessageMode && !collapsed) wrapMessage(message!!, availableW) else emptyList()

        var contentHeight = padV * 2

        if (cameraSources.isNotEmpty()) {
            contentHeight += camBadgeH + lineGap
            // ★ 折叠时仅保留第一行（对齐鸿蒙）；展开时追加相机行与功能行
            if (!collapsed) contentHeight += camBadgeH + lineGap + statusRowH + lineGap
        }

        if (!collapsed) {
            if (isMessageMode) {
                if (messageLines.isNotEmpty()) {
                    contentHeight += textSizePx * 1.35f * messageLines.size +
                            lineGap * (messageLines.size - 1).coerceAtLeast(0)
                }
            } else {
                if (yoloEnabled) {
                    val items = parseYoloItems(yoloData)
                    if (items.isEmpty()) {
                        contentHeight += textSizePx * 1.35f
                    } else {
                        // ★ 两列网格高度：最多 3 行（6 格），超出合并为 "…共N类"
                        val cells = minOf(items.size, yoloMaxCells)
                        val rows = (cells + 1) / 2
                        contentHeight += rows * yoloRowH
                    }
                }
            }

            val hasBottom = motionEnabled || depthEnabled
            if (hasBottom) {
                contentHeight += sectionGap + dividerHeight + sectionGap
                if (motionEnabled) {
                    contentHeight += textSizePx * 1.3f + lineGap + progressBarH + lineGap
                }
                if (depthEnabled) {
                    contentHeight += textSizePx * 1.3f
                }
            }
        }

        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val height = when (hMode) {
            MeasureSpec.EXACTLY -> hSize
            MeasureSpec.AT_MOST -> minOf(contentHeight.toInt(), hSize)
            else -> contentHeight.toInt()
        }

        setMeasuredDimension(width, height)
    }

    // ============================================================
    // onDraw
    // ============================================================
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val W = width.toFloat()
        val H = height.toFloat()
        if (W <= 0 || H <= 0) return

        cardRect.set(0f, 0f, W, H)
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardPaint)
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardBorder)

        var currentTop = padV

        // ★ 第一行（常显）：HUD 折叠徽标 + 透明度滑条（对齐鸿蒙第一行）
        sourceHitRects.clear()
        currentTop = drawTopRow(canvas, W, currentTop)

        // ★ 展开态：第二行相机源胶囊 + 第三行功能胶囊（YOLO/画面）
        if (!collapsed) {
            if (cameraSources.isNotEmpty()) currentTop = drawCameraRow(canvas, W, currentTop)
            currentTop = drawStatusRow(canvas, W, currentTop)
        }

        // ★ 折叠态：仅绘制第一行（对齐鸿蒙：折叠后只留顶部常显行）
        if (collapsed) return

        if (isMessageMode) {
            currentTop = drawMessageLines(canvas, currentTop)
        } else {
            if (yoloEnabled) currentTop = drawYoloList(canvas, W, currentTop)
        }

        if (motionEnabled || depthEnabled) {
            currentTop += sectionGap
            canvas.drawLine(padH, currentTop, W - padH, currentTop, dividerPaint)
            currentTop += dividerHeight + sectionGap
            if (motionEnabled) currentTop = drawMotion(canvas, W, currentTop)
            if (depthEnabled) drawDepth(canvas, W, currentTop)
        }
    }

    // ============================================================
    // 第 1 行（常显）：HUD 折叠徽标（左） + 亮度（透明度）滑条（右）
    // ★ 美化：徽标改渐变青胶囊 + 矢量 chevron；滑条改 太阳图标 + 渐变轨道 + 发光 thumb + 百分比胶囊
    // ============================================================
    private fun drawTopRow(canvas: Canvas, W: Float, startTop: Float): Float {
        val centerY = startTop + camBadgeH / 2f

        // ── 左：HUD 折叠徽标（渐变青胶囊 + 自绘 chevron，点击折叠/展开） ──
        val badgeText = hudBadgeText()
        val badgeTextW = hudBadgeTextPaint.measureText(badgeText)
        val badgeW = badgeTextW + hudBadgePadH * 2 + hudChevronGap + hudChevronW
        hudBadgeRect.set(padH, startTop, padH + badgeW, startTop + camBadgeH)
        badgeRect.set(hudBadgeRect)
        val badgeR = camBadgeH / 2f
        hudBadgeBgPaint.shader = LinearGradient(
            padH, startTop, padH, startTop + camBadgeH,
            if (mPendingHudToggle) 0x6600E5FF else 0x4D00E5FF,
            if (mPendingHudToggle) 0x4000B8D9 else 0x2600B8D9,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(badgeRect, badgeR, badgeR, hudBadgeBgPaint)
        hudBadgeBgPaint.shader = null
        drawTopGloss(canvas, badgeRect, badgeR, 0x40FFFFFF)
        canvas.drawRoundRect(badgeRect, badgeR, badgeR, hudBadgeStrokePaint)
        hudBadgeTextPaint.color = 0xFFFFFFFF.toInt()
        drawTextVCenter(canvas, badgeText, padH + hudBadgePadH, centerY, hudBadgeTextPaint)
        // chevron 箭头：展开 ▾ / 折叠 ▸
        val chevCx = padH + hudBadgePadH + badgeTextW + hudChevronGap + hudChevronW / 2f
        drawHudChevron(canvas, chevCx, centerY, collapsed)

        // ── 右：亮度（透明度）滑条 ──
        val sliderRight = W - padH
        val pctChipW = smallTextPaint.measureText("100%") + alphaPctChipPadH * 2
        val pctLeft = sliderRight - pctChipW
        val barRight = pctLeft - alphaSliderGap
        val barLeft = barRight - alphaSliderBarW
        val sunCx = barLeft - alphaSliderSunGap - alphaSliderSunD / 2f
        drawSunIcon(canvas, sunCx, centerY, alphaSliderSunD / 2f)
        drawAlphaSlider(canvas, barLeft, barRight, centerY)
        // 百分比小胶囊
        val pctText = "${(cardAlpha * 100).toInt()}%"
        val pctTextW = smallTextPaint.measureText(pctText)
        badgeRect.set(pctLeft, centerY - alphaPctChipH / 2f, sliderRight, centerY + alphaPctChipH / 2f)
        badgeBgPaint.shader = null
        badgeBgPaint.color = 0x24FFFFFF
        canvas.drawRoundRect(badgeRect, alphaPctChipH / 2f, alphaPctChipH / 2f, badgeBgPaint)
        smallTextPaint.color = 0xFFDDE3EC.toInt()
        drawTextVCenter(canvas, pctText, pctLeft + (pctChipW - pctTextW) / 2f, centerY, smallTextPaint)
        // 热区：覆盖太阳图标到百分比胶囊
        alphaSliderTouchRect.set(
            sunCx - alphaSliderSunD / 2f - 4f * density, centerY - 16f * density,
            sliderRight, centerY + 16f * density
        )

        return startTop + camBadgeH + lineGap
    }

    // ============================================================
    // 第 2 行（展开时）：摄像头源分段控件（iOS Segmented 风格）
    // ★ 美化：整条暗色轨道 + 等分选中段青色渐变滑块 + 顶部高光，替代旧版分散小胶囊
    // ============================================================
    private fun drawCameraRow(canvas: Canvas, W: Float, startTop: Float): Float {
        val count = cameraSources.size
        if (count == 0) return startTop
        val centerY = startTop + camBadgeH / 2f
        val trackLeft = padH
        val trackRight = W - padH
        val trackW = trackRight - trackLeft
        val trackR = camBadgeH / 2f

        // 轨道：半透明暗底 + 细描边
        badgeRect.set(trackLeft, startTop, trackRight, startTop + camBadgeH)
        badgeBgPaint.shader = null
        badgeBgPaint.color = 0x14FFFFFF
        canvas.drawRoundRect(badgeRect, trackR, trackR, badgeBgPaint)
        camBadgeStrokePaint.color = 0x24FFFFFF
        canvas.drawRoundRect(badgeRect, trackR, trackR, camBadgeStrokePaint)
        camBadgeStrokePaint.color = 0xAAFFFFFF.toInt()

        val innerPad = 2f * density
        val segW = (trackW - innerPad * 2) / count
        val segTop = startTop + innerPad
        val segBottom = startTop + camBadgeH - innerPad
        val segR = (segBottom - segTop) / 2f
        camBadgeTextPaint.typeface = Typeface.DEFAULT_BOLD

        for ((idx, label) in cameraSources.withIndex()) {
            val segLeft = trackLeft + innerPad + idx * segW
            val segRight = segLeft + segW
            val isActive = idx == currentSourceIndex
            val isPressed = idx == mPendingSourceIndex

            // 点击热区：按等分区间（每段含缝隙），比旧版自然宽度胶囊更好点
            sourceHitRects.add(
                RectF(
                    trackLeft + idx * (trackW / count), startTop,
                    trackLeft + (idx + 1) * (trackW / count), startTop + camBadgeH
                )
            )

            if (isActive) {
                // 选中段：青色渐变滑块 + 顶部高光 + 深色粗字
                badgeRect.set(segLeft, segTop, segRight, segBottom)
                gradientPaint.shader = LinearGradient(
                    0f, segTop, 0f, segBottom,
                    if (isPressed) 0xFF29D8F2.toInt() else 0xFF3DEBFF.toInt(),
                    0xFF00BEE0.toInt(),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(badgeRect, segR, segR, gradientPaint)
                gradientPaint.shader = null
                drawTopGloss(canvas, badgeRect, segR, 0x38FFFFFF)
                camBadgeTextPaint.color = 0xFF04141B.toInt()
                val labelW = camBadgeTextPaint.measureText(label)
                drawTextVCenter(canvas, label, segLeft + (segW - labelW) / 2f, centerY, camBadgeTextPaint)
            } else {
                // 未选段：纯文字居中（去掉旧版小圆点，更干净）
                camBadgeTextPaint.color = 0xFF8E96A3.toInt()
                val labelW = camBadgeTextPaint.measureText(label)
                drawTextVCenter(canvas, label, segLeft + (segW - labelW) / 2f, centerY, camBadgeTextPaint)
            }
        }
        camBadgeTextPaint.color = 0xFFFFFFFF.toInt()
        return startTop + camBadgeH + lineGap
    }

    // ============================================================
    // 第 3 行（展开时）：YOLO 胶囊 + 画面胶囊平分整行（对齐鸿蒙功能徽标行）
    // ============================================================
    private fun drawStatusRow(canvas: Canvas, W: Float, startTop: Float): Float {
        val centerY = startTop + statusRowH / 2f

        // ★ 两个功能胶囊平分整行宽度（对齐鸿蒙：功能徽标 layoutWeight(1) 平分）
        val halfW = (W - padH * 2 - chipGap) / 2f

        // 左：YOLO chip（★ 显示当前模型名；名称前不再显示 ✓/✗ 前缀）
        drawStatusChip(
            canvas, padH, padH + halfW, centerY,
            enabled = yoloEnabled, pressed = mPendingYoloToggle
        )

        // 右：画面设置胶囊（原右侧独立悬浮按钮的 HUD 化入口）
        drawPictureChip(canvas, padH + halfW + chipGap, W - padH, centerY)

        return startTop + statusRowH + lineGap
    }

    /**
     * ★ YOLO 开关胶囊（美化版）：
     *   开：青色渐变实底 + 顶部高光 + 白描边，深色准星图标 + 深色文字
     *   关：半透明暗底 + 细描边 + 灰字灰图标
     */
    private fun drawStatusChip(
        canvas: Canvas,
        left: Float,
        right: Float,
        centerY: Float,
        enabled: Boolean,
        pressed: Boolean
    ) {
        val alphaMul = if (pressed) 0.72f else 1f
        val chipTop = centerY - chipH / 2f
        val chipBottom = centerY + chipH / 2f
        val radius = chipH / 2f

        badgeRect.set(left, chipTop, right, chipBottom)
        if (enabled) {
            gradientPaint.shader = LinearGradient(
                0f, chipTop, 0f, chipBottom,
                applyAlpha(0xFF3DEBFF.toInt(), alphaMul),
                applyAlpha(0xFF00BEE0.toInt(), alphaMul),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(badgeRect, radius, radius, gradientPaint)
            gradientPaint.shader = null
            drawTopGloss(canvas, badgeRect, radius, applyAlpha(0x40FFFFFF, alphaMul))
            camBadgeStrokePaint.color = applyAlpha(0x66FFFFFF, alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, camBadgeStrokePaint)
            camBadgeStrokePaint.color = 0xAAFFFFFF.toInt()
            chipTextPaint.color = applyAlpha(0xFF07161F.toInt(), alphaMul)
            iconPaint.color = applyAlpha(0xFF07161F.toInt(), alphaMul)
        } else {
            badgeBgPaint.shader = null
            badgeBgPaint.color = applyAlpha(0x14FFFFFF, alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, badgeBgPaint)
            statusStrokePaint.color = applyAlpha(0x806E7681.toInt(), alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, statusStrokePaint)
            statusStrokePaint.color = 0xFF6E7681.toInt()
            chipTextPaint.color = applyAlpha(0xFF9AA3AF.toInt(), alphaMul)
            iconPaint.color = applyAlpha(0xFF9AA3AF.toInt(), alphaMul)
        }

        // 图标（准星）+ 模型名，整体居中
        val label = yoloModelName.ifEmpty { "YOLO" }
        val labelW = chipTextPaint.measureText(label)
        val iconD = chipIconR * 2f
        val totalW = iconD + chipIconGap + labelW
        val startX = left + (right - left - totalW) / 2f
        drawTargetIcon(canvas, startX + chipIconR, centerY, chipIconR)
        drawTextVCenter(canvas, label, startX + iconD + chipIconGap, centerY, chipTextPaint)

        // 热区（外扩 4dp/6dp 便于点击）
        val padX = 4f * density
        val padY = 6f * density
        yoloChipRect.set(left - padX, chipTop - padY, right + padX, chipBottom + padY)
    }

    /**
     * ★ 画面设置胶囊（美化版）：调节杆图标 + 文案，点击弹出画面调节弹窗。
     *   保持"一虚一实"对比：浅青玻璃底 + 青色发光描边（与左侧实心 YOLO chip 呼应）。
     */
    private fun drawPictureChip(canvas: Canvas, left: Float, right: Float, centerY: Float) {
        val alphaMul = if (mPendingPictureChip) 0.72f else 1f
        val anyOn = pictureEnhanceOn || pictureFisheyeOn || pictureWaterRemoveOn
        val chipTop = centerY - chipH / 2f
        val chipBottom = centerY + chipH / 2f
        val radius = chipH / 2f

        badgeRect.set(left, chipTop, right, chipBottom)
        badgeBgPaint.shader = null
        if (anyOn) {
            badgeBgPaint.color = applyAlpha(0x2600E5FF, alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, badgeBgPaint)
            drawTopGloss(canvas, badgeRect, radius, applyAlpha(0x1FFFFFFF, alphaMul))
            statusStrokePaint.color = applyAlpha(0xCC00E5FF.toInt(), alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, statusStrokePaint)
            statusStrokePaint.color = 0xFF6E7681.toInt()
        } else {
            badgeBgPaint.color = applyAlpha(0x14FFFFFF, alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, badgeBgPaint)
            statusStrokePaint.color = applyAlpha(0x806E7681.toInt(), alphaMul)
            canvas.drawRoundRect(badgeRect, radius, radius, statusStrokePaint)
            statusStrokePaint.color = 0xFF6E7681.toInt()
        }

        // 文案：画面 + 已开启能力后缀；图标占位后可用宽度变小，继续自适应缩字号
        var label = "画面"
        if (pictureEnhanceOn) label += "·增强"
        if (pictureFisheyeOn) label += "·纠正"
        if (pictureWaterRemoveOn) label += "·去水"
        val baseSize = 13f * scaledDensity
        val availW = (right - left) - chipPadH * 2f - picIconW - chipIconGap
        chipTextPaint.textSize = baseSize
        val measured = chipTextPaint.measureText(label)
        if (measured > availW && measured > 0f) {
            chipTextPaint.textSize = (baseSize * availW / measured).coerceAtLeast(8f * scaledDensity)
        }
        val labelW = chipTextPaint.measureText(label)

        val fg = if (anyOn) applyAlpha(0xFF00E5FF.toInt(), alphaMul)
                 else applyAlpha(0xFFA8B0BC.toInt(), alphaMul)
        chipTextPaint.color = fg
        iconPaint.color = fg

        // 调节杆图标 + 文字，整体居中
        val totalW = picIconW + chipIconGap + labelW
        val startX = left + (right - left - totalW) / 2f
        drawSlidersIcon(canvas, startX, centerY)
        drawTextVCenter(canvas, label, startX + picIconW + chipIconGap, centerY, chipTextPaint)
        chipTextPaint.textSize = baseSize

        val padX = 4f * density
        val padY = 6f * density
        pictureChipRect.set(left - padX, chipTop - padY, right + padX, chipBottom + padY)
    }

    // ============================================================
    // 亮度（透明度）滑条（美化版）：青→白渐变填充 + 发光 thumb
    // ============================================================
    private fun drawAlphaSlider(canvas: Canvas, barLeft: Float, barRight: Float, centerY: Float) {
        val barTop = centerY - alphaSliderBarH / 2f
        val barBottom = centerY + alphaSliderBarH / 2f
        val barRadius = alphaSliderBarH / 2f

        alphaSliderBarRect.set(barLeft, barTop, barRight, barBottom)

        // 轨道底
        trackPaint.color = 0x33FFFFFF
        barRect.set(barLeft, barTop, barRight, barBottom)
        canvas.drawRoundRect(barRect, barRadius, barRadius, trackPaint)
        trackPaint.color = 0x55000000

        // 已填充部分：青→白渐变，贴合"亮度"语义
        val ratio = ((cardAlpha - MIN_CARD_ALPHA) / (MAX_CARD_ALPHA - MIN_CARD_ALPHA))
            .coerceIn(0f, 1f)
        val fillRight = barLeft + (barRight - barLeft) * ratio

        if (fillRight > barLeft + 0.5f) {
            canvas.save()
            barRect.set(barLeft, barTop, fillRight, barBottom)
            canvas.clipRect(barRect)
            fillPaint.shader = LinearGradient(
                barLeft, 0f, barRight, 0f,
                intArrayOf(0x9900E5FF.toInt(), 0xFFFFFFFF.toInt()),
                null, Shader.TileMode.CLAMP
            )
            barRect.set(barLeft, barTop, barRight, barBottom)
            canvas.drawRoundRect(barRect, barRadius, barRadius, fillPaint)
            canvas.restore()
            fillPaint.shader = null
        }

        // ★ thumb：青色光晕 → 白环 → 实心白芯
        dotPaint.color = 0x5500E5FF
        canvas.drawCircle(fillRight, centerY, alphaSliderThumbHaloR, dotPaint)

        statusStrokePaint.color = 0xE6FFFFFF.toInt()
        statusStrokePaint.strokeWidth = 1.8f * density
        canvas.drawCircle(fillRight, centerY, alphaSliderThumbRingR, statusStrokePaint)
        statusStrokePaint.strokeWidth = 1.5f * density
        statusStrokePaint.color = 0xFF6E7681.toInt()

        dotPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(fillRight, centerY, alphaSliderThumbInnerR, dotPaint)
    }

    // ============================================================
    // YOLO 列表 / Message / 运动 / 水深（同前）
    // ============================================================
    private fun drawYoloList(canvas: Canvas, W: Float, startTop: Float): Float {
        val items = parseYoloItems(yoloData)
        var top = startTop
        if (items.isEmpty()) {
            textPaint.color = 0xFF6E7681.toInt()
            textPaint.textSize = textSizePx
            canvas.drawText("无目标", padH, top + textSizePx, textPaint)
            textPaint.color = Color.WHITE
            return top + textSizePx * 1.35f
        }
        val yoloColors = intArrayOf(
            0xFFFF3B30.toInt(), 0xFF34C759.toInt(), 0xFF007AFF.toInt(), 0xFFFF9500.toInt(),
            0xFFAF52DE.toInt(), 0xFFFF2D55.toInt(), 0xFF5856D6.toInt(), 0xFF00C7BE.toInt(),
            0xFFFFD60A.toInt()
        )
        // ★ 两列网格（每行 2 类）：最多 3 行 6 格，避免多目标时列表每类占一行把 HUD 拉长；
        //   超出时末格显示 "…共N类"，行高 yoloRowH 与 onMeasure 计算保持一致
        val colW = (W - padH * 2f - yoloColGap) / 2f
        val overflow = items.size > yoloMaxCells
        val showCount = if (overflow) yoloMaxCells - 1 else items.size
        for ((idx, item) in items.take(showCount).withIndex()) {
            val row = idx / 2
            val col = idx % 2
            val colLeft = padH + col * (colW + yoloColGap)
            val colRight = colLeft + colW
            val baseline = top + row * yoloRowH + textSizePx
            val dotCenterY = baseline - textSizePx * 0.32f

            dotPaint.color = yoloColors[idx % yoloColors.size]
            canvas.drawCircle(colLeft + dotRadius, dotCenterY, dotRadius, dotPaint)

            // 列内右对齐百分比（颜色按置信度分层）
            val probStr = "${(item.prob * 100).toInt()}%"
            smallTextPaint.color = when {
                item.prob >= 0.8f -> 0xFF34C759.toInt()
                item.prob >= 0.5f -> 0xFFFFD54F.toInt()
                else -> 0xFFFF9500.toInt()
            }
            val probW = smallTextPaint.measureText(probStr)
            canvas.drawText(probStr, colRight - probW, baseline, smallTextPaint)

            // 名字（超宽截断加 …）+ 数量紧跟其后
            smallTextPaint.color = 0xFFB0B6C0.toInt()
            val countStr = "x${item.count}"
            val countW = smallTextPaint.measureText(countStr)
            val nameX = colLeft + dotRadius * 2f + dotLabelGap
            val nameMaxW = (colRight - probW - countW - 10f * density - nameX)
                .coerceAtLeast(24f * density)
            val name = fitText(namePaint, item.name, nameMaxW)
            canvas.drawText(name, nameX, baseline, namePaint)
            val nameW = namePaint.measureText(name)
            canvas.drawText(countStr, nameX + nameW + 4f * density, baseline, smallTextPaint)
        }
        if (overflow) {
            // 末格：汇总提示
            val idx = yoloMaxCells - 1
            val row = idx / 2
            val col = idx % 2
            val colLeft = padH + col * (colW + yoloColGap)
            val baseline = top + row * yoloRowH + textSizePx
            smallTextPaint.color = 0xFFB0B6C0.toInt()
            canvas.drawText("…共${items.size}类", colLeft, baseline, smallTextPaint)
        }
        val cells = if (overflow) yoloMaxCells else items.size
        val rows = (cells + 1) / 2
        return top + rows * yoloRowH
    }

    /** 文本超宽时按字符截断并追加 "…"，保证网格列内不溢出 */
    private fun fitText(paint: Paint, text: String, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        val ellipsisW = paint.measureText(ellipsis)
        var end = text.length
        while (end > 1 && paint.measureText(text, 0, end) + ellipsisW > maxWidth) end--
        return text.substring(0, end) + ellipsis
    }

    private fun drawMessageLines(canvas: Canvas, startTop: Float): Float {
        textPaint.color = messageColor
        textPaint.textSize = textSizePx
        var top = startTop
        for (line in messageLines) {
            canvas.drawText(line, padH, top + textSizePx, textPaint)
            top += textSizePx * 1.35f + lineGap
        }
        textPaint.color = Color.WHITE
        return top
    }

    private fun drawMotion(canvas: Canvas, W: Float, startTop: Float): Float {
        val level = try { UVCCamera.getMotionLevel().coerceIn(0f, 1f) } catch (_: Throwable) { 0f }
        val pct = (level * 100).toInt()
        val exceeded = level >= threshold
        val row1Baseline = startTop + textSizePx
        val dotCenterY = row1Baseline - textSizePx * 0.32f
        dotPaint.color = if (exceeded) 0xFFFF3B30.toInt() else 0xFF34C759.toInt()
        canvas.drawCircle(padH + dotRadius, dotCenterY, dotRadius, dotPaint)
        textPaint.color = Color.WHITE
        val labelX = padH + dotRadius * 2f + dotLabelGap
        canvas.drawText("运动", labelX, row1Baseline, textPaint)
        val pctText = "$pct%"
        val pctW = textPaint.measureText(pctText)
        canvas.drawText(pctText, W - padH - pctW, row1Baseline, textPaint)
        val barTop = row1Baseline + lineGap
        val barLeft = padH
        val barRight = W - padH
        val barBottom = barTop + barHeight
        val barRadius = barHeight / 2f
        barRect.set(barLeft, barTop, barRight, barBottom)
        canvas.drawRoundRect(barRect, barRadius, barRadius, trackPaint)
        val fillW = (barRight - barLeft) * level
        if (fillW > 1f) {
            canvas.save()
            barRect.set(barLeft, barTop, barLeft + fillW, barBottom)
            canvas.clipRect(barRect)
            fillPaint.shader = LinearGradient(
                barLeft, 0f, barRight, 0f,
                intArrayOf(0xFF34C759.toInt(), 0xFFFFD60A.toInt(), 0xFFFF3B30.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            barRect.set(barLeft, barTop, barRight, barBottom)
            canvas.drawRoundRect(barRect, barRadius, barRadius, fillPaint)
            canvas.restore()
        }
        val tickX = barLeft + (barRight - barLeft) * threshold.coerceIn(0f, 1f)
        canvas.drawLine(tickX, barTop - 2f * density, tickX, barBottom + 2f * density, tickPaint)
        return barBottom + lineGap
    }

    private fun drawDepth(canvas: Canvas, W: Float, startTop: Float): Float {
        val cm = try { UVCCamera.getDepthCm() } catch (_: Throwable) { 0f }
        val isWater = try { UVCCamera.isWater() } catch (_: Throwable) { false }
        val rowBaseline = startTop + textSizePx
        val dotCenterY = rowBaseline - textSizePx * 0.32f
        // 水体指示点：入水青色（对齐鸿蒙 #00E5FF）/ 未入水灰色
        dotPaint.color = if (isWater) 0xFF00E5FF.toInt() else 0xFF666666.toInt()
        canvas.drawCircle(padH + dotRadius, dotCenterY, dotRadius, dotPaint)
        textPaint.color = Color.WHITE
        val labelX = padH + dotRadius * 2f + dotLabelGap
        canvas.drawText("水深", labelX, rowBaseline, textPaint)
        val valueText = if (isWater) String.format("%.0f cm", cm) else "--"
        val vW = textPaint.measureText(valueText)
        canvas.drawText(valueText, W - padH - vW, rowBaseline, textPaint)
        return rowBaseline + lineGap
    }

    // ============================================================
    // ★ 美化辅助：胶囊顶部高光 + 矢量小图标（chevron / 太阳 / 准星 / 调节杆）
    // ============================================================

    /** 胶囊顶部高光（圆角裁剪 + 白→透明渐变），提升玻璃质感 */
    private fun drawTopGloss(canvas: Canvas, rect: RectF, radius: Float, color: Int) {
        glossPath.reset()
        glossPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(glossPath)
        glossPaint.shader = LinearGradient(
            0f, rect.top, 0f, rect.top + rect.height() * 0.6f,
            color, color and 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        canvas.drawRect(rect, glossPaint)
        canvas.restore()
        glossPaint.shader = null
    }

    /** HUD 徽标 chevron：展开画 ▾ / 折叠画 ▸ */
    private fun drawHudChevron(canvas: Canvas, cx: Float, cy: Float, isCollapsed: Boolean) {
        iconPaint.color = 0xFFFFFFFF.toInt()
        val hw = hudChevronW / 2f
        val hh = hw * 0.55f
        if (isCollapsed) {
            canvas.drawLine(cx - hh, cy - hw, cx + hh, cy, iconPaint)
            canvas.drawLine(cx + hh, cy, cx - hh, cy + hw, iconPaint)
        } else {
            canvas.drawLine(cx - hw, cy - hh, cx, cy + hh, iconPaint)
            canvas.drawLine(cx, cy + hh, cx + hw, cy - hh, iconPaint)
        }
    }

    /** 太阳（亮度）图标：实心圆 + 8 条短射线 */
    private fun drawSunIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val c = 0xFFC9CFD8.toInt()
        iconPaint.color = c
        iconPaint.strokeWidth = 1.4f * density
        dotPaint.color = c
        canvas.drawCircle(cx, cy, r * 0.42f, dotPaint)
        val inner = r * 0.66f
        val outer = r * 0.98f
        for (i in 0 until 8) {
            val a = i * Math.PI.toFloat() / 4f
            val dx = kotlin.math.cos(a)
            val dy = kotlin.math.sin(a)
            canvas.drawLine(cx + dx * inner, cy + dy * inner, cx + dx * outer, cy + dy * outer, iconPaint)
        }
        iconPaint.strokeWidth = 1.6f * density
    }

    /** 准星（模型/目标）图标：外圆环 + 中心点 + 四向短刻度（用 iconPaint.color 当前色） */
    private fun drawTargetIcon(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val c = iconPaint.color
        iconPaint.strokeWidth = 1.5f * density
        canvas.drawCircle(cx, cy, r * 0.72f, iconPaint)
        dotPaint.color = c
        canvas.drawCircle(cx, cy, r * 0.24f, dotPaint)
        canvas.drawLine(cx, cy - r, cx, cy - r * 0.82f, iconPaint)
        canvas.drawLine(cx, cy + r * 0.82f, cx, cy + r, iconPaint)
        canvas.drawLine(cx - r, cy, cx - r * 0.82f, cy, iconPaint)
        canvas.drawLine(cx + r * 0.82f, cy, cx + r, cy, iconPaint)
        iconPaint.strokeWidth = 1.6f * density
    }

    /** 滑动调节杆（画面设置）图标：三条横线 + 错位圆形滑块（用 iconPaint.color 当前色） */
    private fun drawSlidersIcon(canvas: Canvas, left: Float, centerY: Float) {
        val c = iconPaint.color
        iconPaint.strokeWidth = 1.5f * density
        val gapY = 3.2f * density
        val dotR = 1.55f * density
        val rows = floatArrayOf(centerY - gapY, centerY, centerY + gapY)
        val knobPos = floatArrayOf(0.28f, 0.72f, 0.45f)
        dotPaint.color = c
        for (i in rows.indices) {
            val y = rows[i]
            val kx = left + picIconW * knobPos[i]
            canvas.drawLine(left + dotR, y, kx - dotR * 0.9f, y, iconPaint)
            canvas.drawLine(kx + dotR * 0.9f, y, left + picIconW - dotR, y, iconPaint)
            canvas.drawCircle(kx, y, dotR, dotPaint)
        }
        iconPaint.strokeWidth = 1.6f * density
    }

    private fun drawTextVCenter(canvas: Canvas, text: String, x: Float, centerY: Float, paint: Paint) {
        val baselineY = centerY - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, x, baselineY, paint)
    }

    companion object {
        const val MIN_CARD_ALPHA = 0.35f
        const val MAX_CARD_ALPHA = 0.95f
        const val DEFAULT_CARD_ALPHA = 0.82f
    }
}