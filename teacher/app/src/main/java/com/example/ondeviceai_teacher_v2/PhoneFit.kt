package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.content.res.Configuration

/**
 * 폰(짧은 변 600dp 미만) 화면에서 태블릿 기준 레이아웃이 넘치지 않도록
 * densityDpi를 낮춰 짧은 변을 TARGET_SHORT_DP로 확장하는 오버라이드 설정 생성.
 * 태블릿에서는 null을 돌려 기존 렌더 그대로 유지 (같은 APK 공용).
 */
object PhoneFit {
    private const val TARGET_SHORT_DP = 720

    fun overrideConfig(base: Context): Configuration? {
        val dm = base.resources.displayMetrics
        val shortPx = minOf(dm.widthPixels, dm.heightPixels)
        val longPx = maxOf(dm.widthPixels, dm.heightPixels)
        val curShortDp = shortPx * 160 / dm.densityDpi
        if (curShortDp >= 600) return null

        val newDpi = (shortPx * 160 / TARGET_SHORT_DP).coerceAtLeast(120)
        return Configuration().apply {
            densityDpi = newDpi
            smallestScreenWidthDp = shortPx * 160 / newDpi
            // 가로 고정 앱이므로 긴 변 = 폭
            screenWidthDp = longPx * 160 / newDpi
            screenHeightDp = shortPx * 160 / newDpi
        }
    }
}
