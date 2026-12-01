package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/** PDF 예시처럼 수치가 포함된 반원형 채움 게이지. */
class SemiCircleGaugeView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var value = 0
    private var title = "지수"
    private var color = Color.parseColor("#2E7D32")

    fun setGauge(value: Int, title: String, color: Int) {
        this.value = value.coerceIn(0, 100)
        this.title = title
        this.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = 10f * density
        val rect = RectF(stroke, stroke, width - stroke, height * 1.55f)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = stroke
        paint.color = Color.parseColor("#E2E8F0")
        canvas.drawArc(rect, 180f, 180f, false, paint)
        paint.color = color
        canvas.drawArc(rect, 180f, 180f * value / 100f, false, paint)

        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 30f * resources.displayMetrics.scaledDensity
        paint.color = color
        canvas.drawText(value.toString(), width / 2f, height * .60f, paint)
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        paint.textSize = 16f * resources.displayMetrics.scaledDensity
        paint.color = Color.parseColor("#5B7083")
        canvas.drawText("$title /100", width / 2f, height * .85f, paint)
    }
}
