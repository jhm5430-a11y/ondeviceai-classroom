package com.example.ondeviceai_v5

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/** 현재 단계의 남은 비율과 시간을 함께 보여주는 원형 타이머. */
class CircularTimerView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var remainMs = 0L
    private var totalMs = 1L
    private var waiting = true

    fun setTime(remainMs: Long, totalMs: Long) {
        this.remainMs = remainMs.coerceAtLeast(0L)
        this.totalMs = totalMs.coerceAtLeast(1L)
        waiting = false
        invalidate()
    }

    fun setWaiting() { waiting = true; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = 10f * density
        val size = minOf(width, height).toFloat() - stroke * 2
        val left = (width - size) / 2f
        val top = (height - size) / 2f
        val oval = RectF(left, top, left + size, top + size)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.parseColor("#E2E8F0")
        canvas.drawArc(oval, -90f, 360f, false, paint)
        paint.color = Color.parseColor("#1E88E5")
        val fraction = if (waiting) 0f else (remainMs.toFloat() / totalMs).coerceIn(0f, 1f)
        canvas.drawArc(oval, -90f, 360f * fraction, false, paint)

        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 31f * resources.displayMetrics.scaledDensity
        paint.color = Color.parseColor("#1D3557")
        val text = if (waiting) "--:--" else "%d:%02d".format(remainMs / 60000, remainMs / 1000 % 60)
        val baseline = height / 2f - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText(text, width / 2f, baseline, paint)
    }
}
