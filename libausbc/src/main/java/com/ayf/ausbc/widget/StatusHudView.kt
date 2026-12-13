package com.ayf.ausbc.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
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

    private val lineGap = 6f * density
    private val dotLabelGap = 8f * density
    private val cardRadius = 8f * density
    private val sectionGap = 8f * density
    private val dividerHeight = 1f * density

    // 摄像头胶囊
    private val camBadgeH = 28f * density
    private val camBadgePadH = 10f * density
    private val camBadgeGap = 8f * density

    // YOLO chip（跟摄像头胶囊视觉语言一致：开=彩色实心，关=灰色描边）
    private val statusRowH = 22f * density
    private val chipH = 20f * density
    private val chipPadH = 8f * density
    private val chipDotR = 3f * density
    private val chipDotGap = 5f * density
    private val chipGap = 8f * density           // chip 之间
    private val chipSliderGap = 14f * density    // chip 和滑块之间

    // 透明度滑块（90dp 长 + 扁平 + 三层圆 thumb）
    private val alphaSliderBarW = 90f * density
    private val alphaSliderBarH = 3f * density
    private val alphaSliderThumbInnerR = 5f * density
    private val alphaSliderThumbRingR = 8f * density
    private val alphaSliderThumbHaloR = 11f * density
    private val alphaSliderGap = 6f * density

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
    // ★ chip 文字：12sp，比 YOLO 列表稍大，可读性更好
    private val chipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE0E0E0.toInt()
        textSize = 12f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }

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

    /** ★ 当前识别模型名（如 yolo26m / fishm，已去掉 _640 分辨率后缀）：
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
        cardPaint.shader = LinearGradient(
            0f, 0f, 0f, 400f * density,
            intArrayOf((topA shl 24) or 0x111519, (botA shl 24) or 0x0A0E14),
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
                if (!alphaSliderTouchRect.isEmpty &&
                    alphaSliderTouchRect.contains(event.x, event.y)) {
                    mDraggingAlpha = true
                    updateAlphaFromTouch(event.x)
                    return true
                }
                if (!yoloChipRect.isEmpty && yoloChipRect.contains(event.x, event.y)) {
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
    private fun measureChipWidth(label: String): Float {
        // "✓ " + label 的固定宽度（开/关都按此宽度，避免抖动）
        val prefixW = chipTextPaint.measureText("✓ ")
        val labelW = chipTextPaint.measureText(label)
        return chipPadH * 2f + prefixW + labelW
    }

    private fun measureStatusGroupWidth(): Float {
        return measureChipWidth(chipLabel())
    }

    /** ★ chip 显示文字：有模型名显示模型名（yolo26m/fishm），否则回退 YOLO */
    private fun chipLabel(): String = yoloModelName.ifEmpty { "YOLO" }

    private fun alphaSliderTotalWidth(): Float {
        val pctTextW = smallTextPaint.measureText("100%")
        return alphaSliderBarW + alphaSliderGap + pctTextW
    }

    // ============================================================
    // onMeasure
    // ============================================================
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)

        var desiredWidth = minCardWidth

        if (cameraSources.isNotEmpty()) {
            var camRowW = padH * 2
            for (label in cameraSources) {
                camRowW += camBadgeH + camBadgePadH * 2 +
                        camBadgeTextPaint.measureText(label) + camBadgeGap
            }
            if (camRowW > desiredWidth) desiredWidth = camRowW
        }

        if (cameraSources.isNotEmpty()) {
            val statusW = measureStatusGroupWidth() + padH * 2 +
                    alphaSliderTotalWidth() + chipSliderGap
            if (statusW > desiredWidth) desiredWidth = statusW
        }

        if (yoloEnabled && !isMessageMode) {
            val items = parseYoloItems(yoloData)
            for (item in items) {
                val w = padH * 2 + dotRadius * 2 + dotLabelGap +
                        namePaint.measureText(item.name) + 100f * density
                if (w > desiredWidth) desiredWidth = w
            }
        }

        if (isMessageMode) {
            val raw = message!!
            val maxLineW = raw.split("\n").maxOfOrNull { textPaint.measureText(it) } ?: 0f
            val msgW = maxLineW + padH * 2
            if (msgW > desiredWidth) desiredWidth = msgW
        }

        desiredWidth = desiredWidth.coerceIn(minCardWidth, maxCardWidth)

        val width = when (wMode) {
            MeasureSpec.EXACTLY -> wSize
            MeasureSpec.AT_MOST -> minOf(desiredWidth.toInt(), wSize)
            else -> desiredWidth.toInt()
        }

        val availableW = width - padH * 2f
        messageLines = if (isMessageMode) wrapMessage(message!!, availableW) else emptyList()

        var contentHeight = padV * 2

        if (cameraSources.isNotEmpty()) {
            contentHeight += camBadgeH + lineGap
            contentHeight += statusRowH + lineGap
        }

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
                    for (i in items.indices) {
                        contentHeight += textSizePx * 1.35f
                        if (i < items.size - 1) contentHeight += lineGap * 0.5f
                    }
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

        if (cameraSources.isNotEmpty()) {
            currentTop = drawCameraRow(canvas, W, currentTop)
            currentTop = drawStatusRow(canvas, W, currentTop)
        }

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
    // 第 1 行：摄像头胶囊（居中）
    // ============================================================
    private fun drawCameraRow(canvas: Canvas, W: Float, startTop: Float): Float {
        val centerY = startTop + camBadgeH / 2f
        sourceHitRects.clear()

        var totalW = 0f
        for ((idx, label) in cameraSources.withIndex()) {
            val labelW = camBadgeTextPaint.measureText(label)
            val badgeW = camBadgeH + camBadgePadH * 2 + labelW
            totalW += badgeW
            if (idx < cameraSources.size - 1) totalW += camBadgeGap
        }

        var x = (W - totalW) / 2f
        if (x < padH) x = padH

        for ((idx, label) in cameraSources.withIndex()) {
            val isActive = idx == currentSourceIndex
            val isPressed = idx == mPendingSourceIndex

            val labelW = camBadgeTextPaint.measureText(label)
            val badgeW = camBadgeH + camBadgePadH * 2 + labelW
            val left = x
            val right = x + badgeW
            badgeRect.set(left, startTop, right, startTop + camBadgeH)

            if (isActive) {
                val activeColor = when (label) {
                    "USB" -> 0xFF5AC8FA.toInt()
                    "后置" -> 0xFF34C759.toInt()
                    "前置" -> 0xFFAF52DE.toInt()
                    else -> 0xFF007AFF.toInt()
                }
                badgeBgPaint.color = if (isPressed) {
                    (activeColor and 0x00FFFFFF) or 0xCC000000.toInt()
                } else activeColor
                canvas.drawRoundRect(badgeRect, camBadgeH / 2f, camBadgeH / 2f, badgeBgPaint)
                canvas.drawRoundRect(badgeRect, camBadgeH / 2f, camBadgeH / 2f, camBadgeStrokePaint)

                camBadgeTextPaint.color = Color.WHITE
                drawTextVCenter(canvas, label, left + (badgeW - labelW) / 2f, centerY, camBadgeTextPaint)
            } else {
                badgeBgPaint.color = if (isPressed) 0x44FFFFFF else 0x22FFFFFF
                canvas.drawRoundRect(badgeRect, camBadgeH / 2f, camBadgeH / 2f, badgeBgPaint)

                dotPaint.color = 0xFF6E7681.toInt()
                canvas.drawCircle(left + camBadgeH / 2f, centerY, dotRadius * 1.0f, dotPaint)

                camBadgeTextPaint.color = 0xFFB0B6C0.toInt()
                drawTextVCenter(canvas, label, left + camBadgeH / 2f + dotRadius * 1.8f, centerY, camBadgeTextPaint)
            }

            sourceHitRects.add(RectF(left, startTop, right, startTop + camBadgeH))
            x += badgeW + camBadgeGap
        }

        return startTop + camBadgeH + lineGap
    }

    // ============================================================
    // 第 2 行：YOLO chip（左） + 透明度滑块（右）
    // ============================================================
    private fun drawStatusRow(canvas: Canvas, W: Float, startTop: Float): Float {
        val centerY = startTop + statusRowH / 2f

        // 右侧滑块
        val sliderRight = W - padH
        val sliderLeft = sliderRight - alphaSliderTotalWidth()
        drawAlphaSlider(canvas, sliderLeft, sliderRight, centerY)

        // 左侧 chip：YOLO（★ 显示当前模型名，如 yolo26m/fishm）
        val curRight = sliderLeft - chipSliderGap

        drawStatusChip(
            canvas, curRight, centerY, chipLabel(),
            enabled = yoloEnabled, dotColor = 0xFF34C759.toInt(),
            pressed = mPendingYoloToggle, outRect = yoloChipRect
        )

        return startTop + statusRowH + lineGap
    }

    /**
     * ★ YOLO 开关 chip（视觉语言跟摄像头胶囊一致）：
     *   开：彩色实心胶囊 + "✓ 文字"白字 + 白色高光描边
     *   关：灰色半透明胶囊 + "✗ 文字"灰字 + 灰色描边
     */
    private fun drawStatusChip(
        canvas: Canvas,
        rightX: Float,
        centerY: Float,
        label: String,
        enabled: Boolean,
        dotColor: Int,
        pressed: Boolean,
        outRect: RectF
    ): Float {
        val prefix = if (enabled) "✓ " else "✗ "
        val prefixW = chipTextPaint.measureText(prefix)
        val labelW = chipTextPaint.measureText(label)
        val totalW = chipPadH * 2f + prefixW + labelW
        val left = rightX - totalW

        val alphaMul = if (pressed) 0.6f else 1f
        val chipTop = centerY - chipH / 2f
        val chipBottom = centerY + chipH / 2f

        // 1) 背景
        badgeRect.set(left, chipTop, rightX, chipBottom)
        if (enabled) {
            badgeBgPaint.color = applyAlpha(dotColor, alphaMul)
            canvas.drawRoundRect(badgeRect, chipH / 2f, chipH / 2f, badgeBgPaint)
            camBadgeStrokePaint.color = applyAlpha(0xAAFFFFFF.toInt(), alphaMul)
            canvas.drawRoundRect(badgeRect, chipH / 2f, chipH / 2f, camBadgeStrokePaint)
            camBadgeStrokePaint.color = 0xAAFFFFFF.toInt()
        } else {
            badgeBgPaint.color = applyAlpha(0x22FFFFFF, alphaMul)
            canvas.drawRoundRect(badgeRect, chipH / 2f, chipH / 2f, badgeBgPaint)
            statusStrokePaint.color = applyAlpha(0xFF6E7681.toInt(), alphaMul)
            canvas.drawRoundRect(badgeRect, chipH / 2f, chipH / 2f, statusStrokePaint)
            statusStrokePaint.color = 0xFF6E7681.toInt()
        }

        // 2) ✓ / ✗ + 文字（用同一个 paint 一次性画）
        val textX = left + chipPadH
        chipTextPaint.color = if (enabled) {
            applyAlpha(0xFFFFFFFF.toInt(), alphaMul)
        } else {
            applyAlpha(0xFF9CA3AF.toInt(), alphaMul)
        }
        val displayText = prefix + label
        drawTextVCenter(canvas, displayText, textX, centerY, chipTextPaint)

        // 3) 热区
        val padX = 4f * density
        val padY = 6f * density
        outRect.set(left - padX, chipTop - padY, rightX + padX, chipBottom + padY)

        return left
    }

    // ============================================================
    // 透明度滑块（扁平 + 三层圆 thumb）
    // ============================================================
    private fun drawAlphaSlider(canvas: Canvas, left: Float, right: Float, centerY: Float) {
        val barLeft = left
        val barRight = left + alphaSliderBarW
        val barTop = centerY - alphaSliderBarH / 2f
        val barBottom = centerY + alphaSliderBarH / 2f
        val barRadius = alphaSliderBarH / 2f

        alphaSliderTouchRect.set(
            left - 8f * density, centerY - 16f * density,
            right, centerY + 16f * density
        )
        alphaSliderBarRect.set(barLeft, barTop, barRight, barBottom)

        barRect.set(barLeft, barTop, barRight, barBottom)
        canvas.drawRoundRect(barRect, barRadius, barRadius, trackPaint)

        val ratio = ((cardAlpha - MIN_CARD_ALPHA) / (MAX_CARD_ALPHA - MIN_CARD_ALPHA))
            .coerceIn(0f, 1f)
        val fillRight = barLeft + (barRight - barLeft) * ratio

        if (fillRight > barLeft + 0.5f) {
            canvas.save()
            barRect.set(barLeft, barTop, fillRight, barBottom)
            canvas.clipRect(barRect)
            fillPaint.shader = LinearGradient(
                barLeft, 0f, barRight, 0f,
                intArrayOf(0x55FFFFFF, 0xFFFFFFFF.toInt()),
                null, Shader.TileMode.CLAMP
            )
            barRect.set(barLeft, barTop, barRight, barBottom)
            canvas.drawRoundRect(barRect, barRadius, barRadius, fillPaint)
            canvas.restore()
            fillPaint.shader = null
        }

        // ★ thumb：三层圆（光晕 → 圆环 → 实心），精致"水滴"
        dotPaint.color = 0x33FFFFFF
        canvas.drawCircle(fillRight, centerY, alphaSliderThumbHaloR, dotPaint)

        statusStrokePaint.color = 0x99FFFFFF.toInt()
        canvas.drawCircle(fillRight, centerY, alphaSliderThumbRingR, statusStrokePaint)
        statusStrokePaint.color = 0xFF6E7681.toInt()

        dotPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(fillRight, centerY, alphaSliderThumbInnerR, dotPaint)

        val pctText = "${(cardAlpha * 100).toInt()}%"
        smallTextPaint.color = 0xFFB0B6C0.toInt()
        drawTextVCenter(canvas, pctText, barRight + alphaSliderGap, centerY, smallTextPaint)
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
        for ((idx, item) in items.withIndex()) {
            val baseline = top + textSizePx
            val dotCenterY = baseline - textSizePx * 0.32f
            val color = yoloColors[idx % yoloColors.size]
            dotPaint.color = color
            canvas.drawCircle(padH + dotRadius, dotCenterY, dotRadius, dotPaint)
            val nameX = padH + dotRadius * 2f + dotLabelGap
            canvas.drawText(item.name, nameX, baseline, namePaint)
            val countStr = "x${item.count}"
            smallTextPaint.color = 0xFFB0B6C0.toInt()
            val countW = smallTextPaint.measureText(countStr)
            canvas.drawText(countStr, W * 0.58f - countW / 2f, baseline, smallTextPaint)
            val probStr = "${(item.prob * 100).toInt()}%"
            val probW = smallTextPaint.measureText(probStr)
            smallTextPaint.color = when {
                item.prob >= 0.8f -> 0xFF34C759.toInt()
                item.prob >= 0.5f -> 0xFFFFD54F.toInt()
                else -> 0xFFFF9500.toInt()
            }
            canvas.drawText(probStr, W - padH - probW, baseline, smallTextPaint)
            top += textSizePx * 1.35f
            if (idx < items.size - 1) top += lineGap * 0.5f
        }
        return top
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