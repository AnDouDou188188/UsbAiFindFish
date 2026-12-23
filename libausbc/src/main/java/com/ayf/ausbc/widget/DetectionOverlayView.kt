package com.ayf.ausbc.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.ayf.uvc.UVCCamera
import java.util.Calendar

class DetectionOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC000000.toInt()
    }

    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC00FF00.toInt()
        textSize = 40f
        typeface = Typeface.DEFAULT
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    private var cachedModelName: String = ""
    private var cachedClassNames: Array<String> = emptyArray()

    private fun ensureClassNames(): Array<String> {
        val model: String = try {
            UVCCamera.getCurrentModel() ?: ""
        } catch (_: Throwable) { "" }
        if (model != cachedModelName || cachedClassNames.isEmpty()) {
            cachedModelName = model
            cachedClassNames = try {
                UVCCamera.getClassNames() ?: emptyArray()
            } catch (_: Throwable) { emptyArray() }
        }
        return cachedClassNames
    }

    private fun nameOf(label: Int): String {
        val names = ensureClassNames()
        return names.getOrElse(label) { "目标" }
    }

    var frameWidth: Int = 640
    var frameHeight: Int = 480
    var mirrored: Boolean = false
    var recognizeEnabled = false
    var depthEnabled = false

    fun refresh() = invalidate()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        // ---------- YOLO 检测框 ----------
        if (recognizeEnabled) {
            val arr = try { UVCCamera.getDetectionsDetailed() } catch (_: Throwable) { null }
            if (arr != null && arr.isNotEmpty()) {
                val sx = width.toFloat() / frameWidth
                val sy = height.toFloat() / frameHeight

                var i = 0
                while (i + 6 < arr.size) {
                    val label = arr[i].toInt()
                    val prob = arr[i + 1]
                    var x = arr[i + 2] * sx
                    var y = arr[i + 3] * sy
                    val w = arr[i + 4] * sx
                    val h = arr[i + 5] * sy
                    val distCm = arr[i + 6].toInt()

                    if (mirrored) {
                        x = width - x - w
                    }

                    val color = COLORS[((label % COLORS.size) + COLORS.size) % COLORS.size]
                    paint.color = color
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 6f
                    canvas.drawRect(x, y, x + w, y + h, paint)

                    val name = nameOf(label)
                    val txt = if (distCm > 0) "$name ${(prob * 100).toInt()}% ${distCm}cm"
                              else "$name ${(prob * 100).toInt()}%"
                    val tw = textPaint.measureText(txt)
                    val bx = x
                    val by = if (y - 52 > 0) y - 52 else y + 4

                    paint.style = Paint.Style.FILL
                    paint.color = color
                    canvas.drawRect(bx, by, bx + tw + 16, by + 52, paint)

                    val tColor = if ((Color.red(color) + Color.green(color) + Color.blue(color)) >= 380)
                        Color.BLACK else Color.WHITE
                    textPaint.color = tColor
                    canvas.drawText(txt, bx + 8, by + 40, textPaint)
                    textPaint.color = Color.WHITE

                    i += 7
                }
            }
        }

        // ---------- 左上角时间 ----------
        val timeStr = currentTimeCn()
        canvas.drawText(timeStr, 22f, 60f, timePaint)
    }

    private fun currentTimeCn(): String {
        val c = Calendar.getInstance()
        val wk = arrayOf("星期日","星期一","星期二","星期三","星期四","星期五","星期六")
        return String.format(
            "%04d年%02d月%02d日 %s %02d:%02d:%02d",
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
            wk[c.get(Calendar.DAY_OF_WEEK) - 1],
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND)
        )
    }

    companion object {
        private val COLORS = intArrayOf(
            0xFFFF3B30.toInt(), 0xFF34C759.toInt(), 0xFF007AFF.toInt(), 0xFFFF9500.toInt(),
            0xFFAF52DE.toInt(), 0xFFFF2D55.toInt(), 0xFF5856D6.toInt(), 0xFF00C7BE.toInt(),
            0xFFFFD60A.toInt()
        )
    }
}
