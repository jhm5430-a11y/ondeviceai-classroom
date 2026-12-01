package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/** PDF V4 수정안의 '모둠별 단계 진행 현황' 매트릭스. */
class ActivityProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private data class Marker(val groupId: String, val stageIdx: Int, val overall: Int)
    private var markers: List<Marker> = emptyList()
    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // 수업 모형별 단계 행 라벨 (교사 설정에서 교체)
    private var stageLabels = listOf("문제 확인", "아이디어 생성", "해결안 도출", "최종 해결안 선정")

    fun setStageLabels(labels: List<String>) {
        if (labels.size >= 4) { stageLabels = labels; invalidate() }
    }

    fun setGroups(groups: List<GroupStore.GroupState>) {
        markers = groups.take(6).map {
            Marker(it.groupId.replace("모둠", ""), it.stageIdx.coerceIn(0, 3), it.overall)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stages = stageLabels
        val left = 78f * density
        val top = 30f * density
        val bottom = height - 12f * density
        val rowGap = (bottom - top) / 3f
        val count = maxOf(markers.size, 6)
        val colGap = (width - left - 8f * density) / count

        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        paint.textSize = 10f * scaledDensity
        paint.color = Color.parseColor("#5B7083")
        paint.textAlign = Paint.Align.RIGHT
        stages.forEachIndexed { index, label ->
            val y = top + index * rowGap
            canvas.drawText(label, left - 10f * density, y + 4f * density, paint)
        }

        markers.forEachIndexed { index, marker ->
            val x = left + colGap * (index + .5f)
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            paint.textSize = 10f * scaledDensity
            paint.color = Color.parseColor("#1D3557")
            canvas.drawText("${marker.groupId}모둠", x, 14f * density, paint)

            paint.strokeWidth = 1.5f * density
            paint.color = Color.parseColor("#CBD5E1")
            canvas.drawLine(x, top, x, bottom, paint)

            for (stage in 0..3) {
                val y = top + stage * rowGap
                paint.style = Paint.Style.FILL
                paint.color = when {
                    stage < marker.stageIdx -> Color.parseColor("#334155")
                    stage > marker.stageIdx -> Color.parseColor("#CBD5E1")
                    else -> Color.WHITE
                }
                canvas.drawCircle(x, y, 4f * density, paint)

                if (stage == marker.stageIdx) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2.2f * density
                    paint.color = when {
                        marker.overall >= 2 -> Color.parseColor("#C62828")
                        marker.overall == 1 -> Color.parseColor("#E09112")
                        else -> Color.parseColor("#2E7D32")
                    }
                    canvas.drawCircle(x, y, 6f * density, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(x, y, 2.2f * density, paint)
                }
            }
        }
    }
}
