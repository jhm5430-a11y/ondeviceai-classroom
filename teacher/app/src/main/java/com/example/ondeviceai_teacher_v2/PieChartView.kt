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
 * 파이(원)형 차트 — 왼쪽에 파이, 오른쪽에 구성원 이름+값 범례.
 * 모둠 상세: 구성원별 발화 비율(talkMs) / 구성원별 주제 집중도(spkTopic) 표시용.
 * Canvas drawArc 직접 그림 (외부 차트 라이브러리 없음).
 */
class PieChartView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** name=구성원, value=파이 비중(상대값), legendText=범례에 표시할 값 문자열 (예: "45%") */
    data class Slice(val name: String, val value: Float, val legendText: String)

    // GroupDetailActivity.speakerColors와 동일 팔레트 — 화면 내 색 일관성 유지
    private val palette = listOf("#1E88E5", "#2AB8A6", "#E09112", "#7C6BD6", "#C62828")
        .map(Color::parseColor)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val sd = resources.displayMetrics.scaledDensity
    private var slices: List<Slice> = emptyList()

    fun setSlices(s: List<Slice>) {
        slices = s
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val total = slices.map { it.value.coerceAtLeast(0f) }.sum()
        if (slices.isEmpty() || total <= 0f) {
            paint.style = Paint.Style.FILL
            paint.typeface = Typeface.DEFAULT
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 13f * sd
            paint.color = Color.parseColor("#9E9E9E")
            canvas.drawText("데이터 수집 중…", width / 2f, height / 2f, paint)
            return
        }

        // 파이: 좌측 정사각 영역
        val pad = 4f * density
        val pieSize = minOf(height - pad * 2, width * 0.45f)
        val left = pad
        val top = (height - pieSize) / 2f
        val oval = RectF(left, top, left + pieSize, top + pieSize)
        paint.style = Paint.Style.FILL
        var angle = -90f
        slices.forEachIndexed { i, s ->
            val sweep = 360f * s.value.coerceAtLeast(0f) / total
            paint.color = palette[i % palette.size]
            canvas.drawArc(oval, angle, sweep, true, paint)
            angle += sweep
        }
        // 조각 경계 흰 선 (조각이 2개 이상일 때만)
        if (slices.count { it.value > 0f } > 1) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density
            paint.color = Color.WHITE
            canvas.drawArc(oval, 0f, 360f, false, paint)
        }

        // 범례: 파이 오른쪽에 색점 + "이름 값"
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.LEFT
        val textSize = 14f * sd
        paint.textSize = textSize
        val rowH = textSize * 1.55f
        val legendX = left + pieSize + 14f * density
        var y = height / 2f - rowH * slices.size / 2f + rowH * 0.7f
        slices.forEachIndexed { i, s ->
            paint.color = palette[i % palette.size]
            canvas.drawCircle(legendX + 5f * density, y - textSize * 0.32f, 5f * density, paint)
            paint.color = Color.parseColor("#33475B")
            paint.typeface = Typeface.DEFAULT
            canvas.drawText("${s.name}  ${s.legendText}", legendX + 14f * density, y, paint)
            y += rowH
        }
    }
}
