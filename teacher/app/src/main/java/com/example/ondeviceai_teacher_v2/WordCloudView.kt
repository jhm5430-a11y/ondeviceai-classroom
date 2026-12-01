package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.sqrt
import kotlin.random.Random

/** 빈도 기반 크기·굵기와 비중첩 랜덤 좌표를 사용하는 워드클라우드. */
class WordCloudView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    // 인지부하 완화(2026-08-06 교수 피드백): 단어 7개로 제한, 간격 14dp로 벌리고, 상위 3개만 색·볼드 강조
    private val density = resources.displayMetrics.density
    private val gap = (14 * density).toInt()
    private val cloudHeight = (150 * density).toInt()
    private val palette = listOf("#1E88E5", "#2AB8A6", "#33475B").map(Color::parseColor)
    private val colMuted = Color.parseColor("#8AA0B4")
    private val placements = ArrayList<Rect>()
    private var seed = 0
    // 배치 계산 캐시 — onMeasure는 상위 레이아웃 갱신마다 불리므로(게이지 setText 등),
    // 같은 (단어셋, 폭, 자식수)면 랜덤 배치 재계산(단어당 최대 500회 충돌검사)을 건너뜀. T870 실측 잭 완화.
    private var placedKey = 0L

    fun setWords(words: List<Pair<String, Int>>) {
        removeAllViews()
        placements.clear()
        val limited = words.take(7)
        seed = limited.joinToString("|") { "${it.first}:${it.second}" }.hashCode()
        if (limited.isEmpty()) {
            addView(TextView(context).apply {
                text = "발화 누적 시 키워드가 표시됩니다"
                textSize = 12f
                setTextColor(Color.parseColor("#9E9E9E"))
            })
            requestLayout()
            return
        }

        val max = limited.maxOf { it.second }.toFloat().coerceAtLeast(1f)
        limited.sortedByDescending { it.second }.forEachIndexed { index, (word, count) ->
            val ratio = count / max
            addView(TextView(context).apply {
                text = word
                // 크기 편차 축소(12+16√r → 13+9√r): 큰 단어가 화면을 지배하지 않게
                textSize = 13f + 9f * sqrt(ratio)
                gravity = Gravity.CENTER
                if (index < 3) {
                    setTextColor(palette[index])
                    setTypeface(typeface, Typeface.BOLD)
                } else {
                    setTextColor(colMuted)
                }
            })
        }
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = maxOf(minimumHeight, cloudHeight)
        val availWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val availHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val key = seed.toLong() * 31 + availWidth.toLong() * 7 + childCount
        if (key == placedKey && placements.size == childCount) {
            // 단어·크기 동일 → 기존 배치 재사용 (자식 measure만 수행)
            for (index in 0 until childCount) {
                getChildAt(index).measure(
                    MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(availHeight, MeasureSpec.AT_MOST),
                )
            }
            setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
            return
        }
        placedKey = key
        placements.clear()
        val random = Random(seed)

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            child.measure(
                MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(availHeight, MeasureSpec.AT_MOST),
            )
            val cw = child.measuredWidth.coerceAtMost(availWidth)
            val ch = child.measuredHeight.coerceAtMost(availHeight)
            val maxX = (availWidth - cw).coerceAtLeast(0)
            val maxY = (availHeight - ch).coerceAtLeast(0)
            var chosen: Rect? = null

            // 큰 단어부터 무작위 후보를 검사하고 기존 단어와 간격까지 겹치지 않을 때 확정한다.
            repeat(500) {
                if (chosen != null) return@repeat
                val x = if (maxX == 0) 0 else random.nextInt(maxX + 1)
                val y = if (maxY == 0) 0 else random.nextInt(maxY + 1)
                val candidate = Rect(x, y, x + cw, y + ch)
                val padded = Rect(candidate).apply { inset(-gap, -gap) }
                if (placements.none { Rect.intersects(padded, it) }) chosen = candidate
            }

            // 드문 실패 시 격자 탐색으로 빈자리를 찾아 겹침을 끝까지 방지한다.
            if (chosen == null) {
                var y = 0
                while (y <= maxY && chosen == null) {
                    var x = 0
                    while (x <= maxX && chosen == null) {
                        val candidate = Rect(x, y, x + cw, y + ch)
                        val padded = Rect(candidate).apply { inset(-gap, -gap) }
                        if (placements.none { Rect.intersects(padded, it) }) chosen = candidate
                        x += maxOf(gap, 4)
                    }
                    y += maxOf(gap, 4)
                }
            }
            placements.add(chosen ?: Rect(0, 0, cw, ch))
        }
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (index in 0 until childCount) {
            val rect = placements.getOrNull(index) ?: continue
            getChildAt(index).layout(
                paddingLeft + rect.left,
                paddingTop + rect.top,
                paddingLeft + rect.right,
                paddingTop + rect.bottom,
            )
        }
    }
}
