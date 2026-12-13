package com.ayf.ausbc.widget

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * 中央大按钮 —— 华为相机风格
 * 外环 + 贴着外环内侧的密集刻度发射线 + 内圈 + 中心符号 + 符号下方文字标注
 * 刻度线动画永远运行（与业务无关）
 */
class CaptureMediaView : View {

    private var mClickAnimator: ObjectAnimator? = null
    private var mTime = 0f
    private var mTimer: ValueAnimator? = null
    private var mFlashProgress = 0f
    private var mFlashAnimator: ValueAnimator? = null

    enum class CaptureVideoState { DOING, UNDO, PAUSE }

    enum class CaptureMode {
        MODE_CAPTURE_PIC,
        MODE_CAPTURE_VIDEO,
        MODE_CAPTURE_AUDIO,
        MODE_MUTIL_CAMERA,
        MODE_ROUTE_CAMERA
    }

    enum class CaptureViewTheme { THEME_BLUE, THEME_WHITE }

    private lateinit var mPaint: Paint
    private lateinit var mPath: Path
    private var mWidth = 0
    private var mHeight = 0
    private var circleX = 0
    private var circleY = 0
    private var radius = 0

    private var mCaptureVideoState: CaptureVideoState? = null
    private var mCaptureModel: CaptureMode? = null
    private var mCaptureViewTheme: CaptureViewTheme? = null
    private var mCaptureVideoDuration = 60
    private var mCaptureVideoProgress = 0
    private var internalCirclePercent = 1f
    private var listener: OnViewClickListener? = null

    private var mRouteAngle = 0
    private var mDepthCm = 0f
    private var mMotionLevel = 0f
    private var mRecognizeEnabled = false
    private var mMotionEnabled = false
    private var mDepthEnabled = false

    // ============ 配色 ============
    private val C_WHITE = Color.WHITE
    private val C_INNER_BG = Color.parseColor("#FAFAFA")
    private val C_INNER_REC = Color.parseColor("#E53935")
    private val C_TEXT_DARK = Color.parseColor("#212121")

    private val C_SHUTTER = Color.parseColor("#E53935")
    // 功能符号统一鸿蒙青 #00E5FF（与底部按钮选中态一致）
    private val C_RECOGNIZE = Color.parseColor("#00E5FF")
    private val C_MOTION = Color.parseColor("#00E5FF")
    private val C_DEPTH = Color.parseColor("#00E5FF")
    private val C_IDLE_DOT = Color.parseColor("#BDBDBD")
    private val C_TICK = Color.parseColor("#CCFFFFFF")  // 刻度线颜色

    // ============ 尺寸 ============
    private val OUTER_RING_R = 0.96f
    private val OUTER_RING_W = 0.025f
    private val INNER_CIRCLE_R = 0.60f     // 内圈明显缩小

    // ★ 刻度线：贴着外环内侧（外环内边缘 ≈ 0.9475），全部等长短细线
    private val TICK_COUNT = 70
    private val TICK_INNER_R = 0.865f
    private val TICK_OUTER_R = 0.945f
    private val TICK_WIDTH = 0.015f
    private val TICK_ALPHA = 230

    // ★ 中心符号整体上移，下方文字标注位置
    private val SYMBOL_Y = -0.06f
    private val LABEL_Y = 0.38f
    private val LABEL_TEXT_SIZE = 0.22f

    interface OnViewClickListener {
        fun onViewClick(mode: CaptureMode?)
    }

    fun setOnViewClickListener(listener: OnViewClickListener?) {
        this.listener = listener
    }

    constructor(context: Context) : super(context) { init() }
    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs) { init() }

    private fun init() {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        mPaint = Paint().apply {
            isAntiAlias = true
            isDither = true
        }
        mPath = Path()
        mCaptureVideoState = CaptureVideoState.UNDO
        mCaptureModel = CaptureMode.MODE_CAPTURE_PIC
        mCaptureViewTheme = CaptureViewTheme.THEME_WHITE
        mCaptureVideoProgress = 0
        internalCirclePercent = 1.0f
        mCaptureVideoDuration = 60
    }

    // ============ 状态设置 ============
    fun setCaptureVideoProgress(progress: Int) { mCaptureVideoProgress = progress; invalidate() }
    fun setCaptureVideoDuration(duration: Int) { mCaptureVideoDuration = duration }
    fun setCaptureMode(model: CaptureMode?) { mCaptureModel = model; invalidate() }
    fun setCaptureViewTheme(theme: CaptureViewTheme?) { mCaptureViewTheme = theme }
    fun setCaptureVideoState(state: CaptureVideoState?) { mCaptureVideoState = state; invalidate() }
    fun setRouteAngle(angle: Int) { mRouteAngle = angle; invalidate() }
    fun setDepthCm(cm: Float) { mDepthCm = cm; invalidate() }
    fun setMotionLevel(level: Float) { mMotionLevel = level; invalidate() }
    fun setRecognizeEnabled(enabled: Boolean) { mRecognizeEnabled = enabled; invalidate() }
    fun setMotionEnabled(enabled: Boolean) { mMotionEnabled = enabled; invalidate() }
    fun setDepthEnabled(enabled: Boolean) { mDepthEnabled = enabled; invalidate() }

    private fun setInternalCirclePercent(p: Float) {
        internalCirclePercent = p
        invalidate()
    }

    // ============ 动画（常驻） ============
    private fun syncAnimation() {
        if (mWidth == 0) return
        if (mTimer == null) startTimer()
    }

    private fun startTimer() {
        mTimer?.cancel()
        mTimer = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 6000
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                mTime = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopTimer() {
        mTimer?.cancel()
        mTimer = null
        mTime = 0f
    }

    // ============ 触摸 ============
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            showClickAnimation()
            if (mCaptureModel == CaptureMode.MODE_CAPTURE_PIC) {
                triggerFlash()
            }
            listener?.onViewClick(mCaptureModel)
        }
        return true
    }

    private fun triggerFlash() {
        mFlashAnimator?.cancel()
        mFlashAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            addUpdateListener {
                mFlashProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        setMeasuredDimension(measureWidth(widthMeasureSpec), measureHeight(heightMeasureSpec))
    }

    private fun measureHeight(widthMeasureSpec: Int): Int {
        val mode = MeasureSpec.getMode(widthMeasureSpec)
        val size = MeasureSpec.getSize(widthMeasureSpec)
        return if (mode == MeasureSpec.EXACTLY) size
        else dp2px(80f).let { if (mode == MeasureSpec.AT_MOST) it.coerceAtMost(size) else it }
    }

    private fun measureWidth(heightMeasureSpec: Int): Int {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        return if (mode == MeasureSpec.EXACTLY) size
        else dp2px(80f).let { if (mode == MeasureSpec.AT_MOST) it.coerceAtMost(size) else it }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        mWidth = width
        mHeight = height
        circleX = mWidth / 2
        circleY = mHeight / 2
        radius = minOf(mWidth, mHeight) / 2
        syncAnimation()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        mClickAnimator?.cancel()
        mClickAnimator = null
        mFlashAnimator?.cancel()
        mFlashAnimator = null
        stopTimer()
    }

    private fun showClickAnimation() {
        mClickAnimator = ObjectAnimator.ofFloat(this, "internalCirclePercent", 1.0f, 0.92f, 1.0f)
        mClickAnimator?.duration = 150
        mClickAnimator?.start()
    }

    // ================================================================
    // 主绘制
    // ================================================================
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (mTimer == null && mWidth > 0) startTimer()

        canvas.save()
        canvas.scale(internalCirclePercent, internalCirclePercent,
            circleX.toFloat(), circleY.toFloat())

        drawOuterRing(canvas)
        drawTickMarks(canvas)
        drawInnerCircle(canvas)
        drawCenterSymbol(canvas)

        canvas.restore()
    }

    // ---------- 外环 ----------
    private fun drawOuterRing(canvas: Canvas) {
        mPaint.style = Paint.Style.STROKE
        mPaint.strokeWidth = radius * OUTER_RING_W
        mPaint.color = C_WHITE
        mPaint.alpha = if (isRecording()) 255 else 220
        canvas.drawCircle(circleX.toFloat(), circleY.toFloat(),
            radius * OUTER_RING_R, mPaint)
        mPaint.alpha = 255
    }

    // ================================================================
    // ★ 刻度发射线：全部等长、密集、细，紧贴外环内侧
    //   60 根，间隔 6°，缓慢旋转
    // ================================================================
    private fun drawTickMarks(canvas: Canvas) {
        val innerR = radius * TICK_INNER_R
        val outerR = radius * TICK_OUTER_R

        val rotation = mTime * 360f
        val baseColor = if (isRecording()) C_SHUTTER else C_TICK

        mPaint.style = Paint.Style.STROKE
        mPaint.strokeCap = Paint.Cap.ROUND
        mPaint.strokeWidth = radius * TICK_WIDTH
        mPaint.color = baseColor
        mPaint.alpha = TICK_ALPHA

        for (i in 0 until TICK_COUNT) {
            val angle = rotation + i * (360f / TICK_COUNT)
            val rad = Math.toRadians(angle.toDouble())
            val cosA = kotlin.math.cos(rad).toFloat()
            val sinA = kotlin.math.sin(rad).toFloat()

            val x1 = circleX + cosA * innerR
            val y1 = circleY + sinA * innerR
            val x2 = circleX + cosA * outerR
            val y2 = circleY + sinA * outerR

            canvas.drawLine(x1, y1, x2, y2, mPaint)
        }

        mPaint.alpha = 255
        mPaint.strokeCap = Paint.Cap.BUTT
    }

    // ---------- 内圈 ----------
    private fun drawInnerCircle(canvas: Canvas) {
        mPaint.style = Paint.Style.FILL
        mPaint.color = if (isRecording()) C_INNER_REC else C_INNER_BG
        mPaint.setShadowLayer(radius * 0.025f, 0f, radius * 0.015f, Color.parseColor("#30000000"))
        canvas.drawCircle(circleX.toFloat(), circleY.toFloat(),
            radius * INNER_CIRCLE_R, mPaint)
        mPaint.clearShadowLayer()
    }

    // ================================================================
    // 中心符号 + 文字标注
    // ================================================================
    private fun drawCenterSymbol(canvas: Canvas) {
        if (mCaptureModel == CaptureMode.MODE_CAPTURE_PIC && mFlashProgress in 0.01f..0.99f) {
            drawFlash(canvas)
        }

        if (isRecording()) {
            drawRecordingCenter(canvas)
            drawLabel(canvas, "录像", C_WHITE)
            return
        }

        when (mCaptureModel) {
            CaptureMode.MODE_CAPTURE_PIC -> {
                drawShotCenter(canvas)
                // ★ 中央按钮文字随底部“截图”tab 循环联动：截图模式显示“截图”
                drawLabel(canvas, "截图", C_SHUTTER)
            }
            CaptureMode.MODE_ROUTE_CAMERA -> {
                drawRouteCenter(canvas)
                drawLabel(canvas, "旋转", C_TEXT_DARK)
            }
            CaptureMode.MODE_CAPTURE_VIDEO -> {
                drawRecognizeCenter(canvas)
                // ★ 中央按钮文字随模式联动：录像模式显示“录像”（原为“识别”），
                //   与底部“截图”tab 单击循环 截图↔录像 的交互配套
                drawLabel(canvas, "录像",
                    if (mRecognizeEnabled) C_RECOGNIZE else C_IDLE_DOT)
            }
            CaptureMode.MODE_CAPTURE_AUDIO -> {
                drawMotionCenter(canvas)
                drawLabel(canvas, "运动",
                    if (mMotionEnabled) C_MOTION else C_IDLE_DOT)
            }
            CaptureMode.MODE_MUTIL_CAMERA -> {
                drawDepthCenter(canvas)
                drawLabel(canvas, "水深",
                    if (mDepthEnabled) C_DEPTH else C_IDLE_DOT)
            }
            else -> {
                drawShotCenter(canvas)
                drawLabel(canvas, "截图", C_SHUTTER)
            }
        }
    }

    // ---------- 符号下方的文字标注 ----------
    private fun drawLabel(canvas: Canvas, text: String, color: Int) {
        mPaint.style = Paint.Style.FILL
        mPaint.color = color
        mPaint.textAlign = Paint.Align.CENTER
        mPaint.textSize = radius * LABEL_TEXT_SIZE
        mPaint.isFakeBoldText = true
        val y = circleY + radius * LABEL_Y
        canvas.drawText(text, circleX.toFloat(), y, mPaint)
        mPaint.textAlign = Paint.Align.LEFT
        mPaint.isFakeBoldText = false
    }

    // ---------- 截图 ----------
    private fun drawShotCenter(canvas: Canvas) {
        mPaint.style = Paint.Style.FILL
        mPaint.color = C_SHUTTER
        val cy = circleY + radius * SYMBOL_Y
        canvas.drawCircle(circleX.toFloat(), cy, radius * 0.22f, mPaint)
    }

    private fun drawFlash(canvas: Canvas) {
        val p = mFlashProgress
        val r = radius * 0.3f + radius * 0.6f * p
        val alpha = ((1f - p) * 200).toInt()

        mPaint.style = Paint.Style.STROKE
        mPaint.strokeWidth = radius * 0.08f * (1f - p * 0.5f)
        mPaint.color = Color.WHITE
        mPaint.alpha = alpha
        canvas.drawCircle(circleX.toFloat(), circleY.toFloat(), r, mPaint)
        mPaint.alpha = 255
    }

    // ---------- 旋转 ----------
    private fun drawRouteCenter(canvas: Canvas) {
        mPaint.style = Paint.Style.FILL
        mPaint.color = C_TEXT_DARK
        mPaint.textAlign = Paint.Align.CENTER
        mPaint.textSize = radius * 0.40f
        mPaint.isFakeBoldText = true
        val text = "${mRouteAngle}°"
        val cy = circleY + radius * SYMBOL_Y
        val baseline = cy - (mPaint.descent() + mPaint.ascent()) / 2
        canvas.drawText(text, circleX.toFloat(), baseline, mPaint)
        mPaint.textAlign = Paint.Align.LEFT
        mPaint.isFakeBoldText = false
    }

    // ---------- 识别：5 根声波竖条 ----------
    private fun drawRecognizeCenter(canvas: Canvas) {
        val cy = circleY + radius * SYMBOL_Y

        if (!mRecognizeEnabled) {
            mPaint.style = Paint.Style.STROKE
            mPaint.strokeWidth = radius * 0.05f
            mPaint.color = C_IDLE_DOT
            canvas.drawCircle(circleX.toFloat(), cy, radius * 0.15f, mPaint)
            return
        }

        val barCount = 5
        val barGap = radius * 0.12f
        val totalW = barGap * (barCount - 1)
        val left = circleX - totalW / 2f
        val minH = radius * 0.12f
        val maxH = radius * 0.40f

        mPaint.style = Paint.Style.STROKE
        mPaint.strokeCap = Paint.Cap.ROUND
        mPaint.strokeWidth = radius * 0.07f
        mPaint.color = C_RECOGNIZE

        for (i in 0 until barCount) {
            val phase = ((mTime * 3f) + i * 0.2f) % 1f
            val sinVal = kotlin.math.sin(phase * 2 * Math.PI).toFloat()
            val h = minH + (maxH - minH) * ((sinVal + 1f) / 2f)
            val x = left + i * barGap
            val y1 = cy - h / 2f
            val y2 = cy + h / 2f
            canvas.drawLine(x, y1, x, y2, mPaint)
        }
        mPaint.strokeCap = Paint.Cap.BUTT
    }

    // ---------- 运动：正弦波 ----------
    private fun drawMotionCenter(canvas: Canvas) {
        val cy = circleY + radius * SYMBOL_Y

        if (!mMotionEnabled) {
            mPaint.style = Paint.Style.STROKE
            mPaint.strokeWidth = radius * 0.05f
            mPaint.color = C_IDLE_DOT
            canvas.drawCircle(circleX.toFloat(), cy, radius * 0.15f, mPaint)
            return
        }

        val waveWidth = radius * 0.90f
        val waveAmp = radius * 0.16f
        val points = 50
        val left = circleX - waveWidth / 2

        mPath.reset()
        for (i in 0..points) {
            val px = left + waveWidth * i / points
            val phase = (i.toFloat() / points) + mTime * 4f
            val py = cy + kotlin.math.sin(phase * 2 * Math.PI).toFloat() * waveAmp
            if (i == 0) mPath.moveTo(px, py)
            else mPath.lineTo(px, py)
        }

        mPaint.style = Paint.Style.STROKE
        mPaint.strokeWidth = radius * 0.065f
        mPaint.strokeCap = Paint.Cap.ROUND
        mPaint.color = C_MOTION
        canvas.drawPath(mPath, mPaint)
        mPaint.strokeCap = Paint.Cap.BUTT
    }

    // ---------- 水深 ----------
    private fun drawDepthCenter(canvas: Canvas) {
        val cy = circleY + radius * SYMBOL_Y

        if (!mDepthEnabled) {
            mPaint.style = Paint.Style.STROKE
            mPaint.strokeWidth = radius * 0.05f
            mPaint.color = C_IDLE_DOT
            canvas.drawCircle(circleX.toFloat(), cy, radius * 0.15f, mPaint)
            return
        }

        // 数字上下浮动
        val offset = kotlin.math.sin(mTime * 3f * 2 * Math.PI).toFloat() * radius * 0.03f

        mPaint.style = Paint.Style.FILL
        mPaint.color = C_DEPTH
        mPaint.textAlign = Paint.Align.CENTER
        mPaint.textSize = radius * 0.42f
        mPaint.isFakeBoldText = true

        val text = "${mDepthCm.toInt()}"
        val baseline = cy + offset - (mPaint.descent() + mPaint.ascent()) / 2
        canvas.drawText(text, circleX.toFloat(), baseline, mPaint)

        mPaint.textAlign = Paint.Align.LEFT
        mPaint.isFakeBoldText = false
    }

    // ---------- 录像 ----------
    private fun drawRecordingCenter(canvas: Canvas) {
        val pulse = (kotlin.math.sin(mTime * 12f * Math.PI).toFloat() + 1f) / 2f
        val scale = 1f + pulse * 0.1f

        val cy = circleY + radius * SYMBOL_Y

        canvas.save()
        canvas.scale(scale, scale, circleX.toFloat(), cy)

        mPaint.style = Paint.Style.FILL
        mPaint.color = C_WHITE
        val s = radius * 0.30f
        val rect = RectF(
            circleX - s / 2, cy - s / 2,
            circleX + s / 2, cy + s / 2
        )
        canvas.drawRoundRect(rect, radius * 0.06f, radius * 0.06f, mPaint)

        canvas.restore()

        // 进度弧
        if (mCaptureVideoDuration > 0 && mCaptureVideoProgress > 0) {
            mPaint.style = Paint.Style.STROKE
            mPaint.strokeWidth = radius * 0.045f
            mPaint.color = C_WHITE
            mPaint.strokeCap = Paint.Cap.ROUND
            val r = radius * 0.88f
            val arcRect = RectF(circleX - r, circleY - r, circleX + r, circleY + r)
            val sweep = (mCaptureVideoProgress.toFloat() / mCaptureVideoDuration) * 360f
            canvas.drawArc(arcRect, -90f, sweep, false, mPaint)
            mPaint.strokeCap = Paint.Cap.BUTT
        }
    }

    private fun isRecording(): Boolean {
        return mCaptureVideoState == CaptureVideoState.DOING
    }

    private fun dp2px(dpValue: Float): Int {
        return (dpValue * resources.displayMetrics.density + 0.5f).toInt()
    }
}