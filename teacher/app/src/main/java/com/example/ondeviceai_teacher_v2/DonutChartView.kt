package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * 도넛형 지수 차트 — 값(0~100%)을 링으로 채우고 가운데에 수치와 라벨을 표시.
 * 교사 상세: 침묵지수(상호작용 셀 아래) 표시용.
 */
class DonutChartView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var value = 0
    private var centerText = "0%"
    private var subText = "침묵지수"
    private var color = Color.parseColor("#C62828")
    private var nameEmphasis = false   // true: 이름(subText)을 크게·볼드·색상, 숫자는 검정·작게 (상세 구성원 도넛용)

    fun setDonut(value: Int, centerText: String, subText: String, color: Int, nameEmphasis: Boolean = false) {
        this.value = value.coerceIn(0, 100)
        this.centerText = centerText
        this.subText = subText
        this.color = color
        this.nameEmphasis = nameEmphasis
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 큰 셀(상세 2×2 그리드)에서도 비례가 맞도록 링 두께·글자를 뷰 크기 기준으로 스케일
        val side = minOf(width, height).toFloat()
        val stroke = (side * 0.075f).coerceAtLeast(7f * density)
        val size = side - stroke * 2
        val left = (width - size) / 2f
        val top = (height - size) / 2f
        val oval = RectF(left, top, left + size, top + size)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.parseColor("#E2E8F0")
        canvas.drawArc(oval, -90f, 360f, false, paint)
        paint.color = color
        canvas.drawArc(oval, -90f, 360f * value / 100f, false, paint)

        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        if (nameEmphasis) {
            // 이름이 주인공: 크게·볼드·구성원 색 / 숫자는 검정·이름보다 작게
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            paint.textSize = (side * 0.185f).coerceAtLeast(17f * resources.displayMetrics.scaledDensity)
            paint.color = color
            canvas.drawText(subText, width / 2f, height / 2f + paint.textSize * 0.1f, paint)
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            paint.textSize = (side * 0.125f).coerceAtLeast(12f * resources.displayMetrics.scaledDensity)
            paint.color = Color.parseColor("#111827")
            canvas.drawText(centerText, width / 2f, height / 2f + side * 0.21f, paint)
        } else {
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            paint.textSize = (side * 0.19f).coerceAtLeast(18f * resources.displayMetrics.scaledDensity)
            paint.color = color
            val cy = height / 2f - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(centerText, width / 2f, cy - 5f * density, paint)
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            paint.textSize = (side * 0.11f).coerceAtLeast(10f * resources.displayMetrics.scaledDensity)
            paint.color = Color.parseColor("#5B7083")
            canvas.drawText(subText, width / 2f, cy + side * 0.17f, paint)
        }
    }
}
