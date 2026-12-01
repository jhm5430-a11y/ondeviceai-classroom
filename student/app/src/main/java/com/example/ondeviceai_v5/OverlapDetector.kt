package com.example.ondeviceai_v5

import android.util.Log
import kotlin.math.sqrt

/**
 * F0(피치) 이중검출 기반 동시발화 감지 — v1 OverlapDetector 이식.
 *
 * 한 구간에 서로 다른 두 개의 기본주파수(F0)가 동시에 존재하면 두 화자가 겹쳐 말한 것으로 본다.
 * autocorrelation으로 F0 후보를 찾고, 하모닉(배음)을 걸러 진짜 둘째 F0인지 판단.
 * 이중이면 두 대역으로 분리해 각각 화자식별.
 *
 * 순수 DSP(네이티브 없음) — ABI 충돌 무관(§5-1). SpeakerHelper.identify를 재사용하므로
 * 같은 speakerExecutor 스레드에서 호출해야 함(§5-2).
 *
 * 한계: 같은 성별 등 피치가 비슷하면 둘로 안 갈리고, 하모닉/배경음 오검출 가능 → 보조 신호로만.
 */
class OverlapDetector(private val speaker: SpeakerHelper) {

    companion object {
        private const val TAG = "OverlapDetector"
        private const val SAMPLE_RATE = 16000
        private const val MIN_F0 = 80f
        private const val MAX_F0 = 400f
        private const val ACF_THRESHOLD = 0.30f
    }

    data class Result(
        val hasTwoF0: Boolean,
        val isOverlap: Boolean,          // 서로 다른 enrolled 두 명이 겹친 강한 신호
        val isBackgroundNoise: Boolean,  // 한 명 + 미상(배경) 추정
        val speaker1: String,
        val speaker2: String,
        val score1: Float,
        val score2: Float,
        val f0_1: Float,
        val f0_2: Float,
    ) {
        companion object {
            val NONE = Result(false, false, false, "", "", 0f, 0f, 0f, 0f)
        }
    }

    fun analyze(audio: FloatArray): Result {
        val (f0_1, f0_2) = findTwoF0s(audio)
        if (f0_2 <= 0f) {
            return Result(false, false, false, "", "", 0f, 0f, f0_1, 0f)
        }
        Log.d(TAG, "F0 이중: ${f0_1.toInt()}Hz / ${f0_2.toInt()}Hz")

        val (band1, band2) = separateBands(audio, f0_1, f0_2)
        val (name1, score1) = speaker.identify(band1)
        val (name2, score2) = speaker.identify(band2)

        val enrolled1 = name1 != "unknown"
        val enrolled2 = name2 != "unknown"
        return when {
            enrolled1 && enrolled2 && name1 != name2 ->
                Result(true, true, false, name1, name2, score1, score2, f0_1, f0_2)
            enrolled1 && enrolled2 && name1 == name2 ->
                Result(true, false, false, name1, name2, score1, score2, f0_1, f0_2)
            enrolled1 && !enrolled2 ->
                Result(true, false, true, name1, "unknown", score1, 0f, f0_1, f0_2)
            !enrolled1 && enrolled2 ->
                Result(true, false, true, "unknown", name2, 0f, score2, f0_1, f0_2)
            else ->
                Result(true, false, true, "unknown", "unknown", 0f, 0f, f0_1, f0_2)
        }
    }

    private fun findTwoF0s(audio: FloatArray): Pair<Float, Float> {
        val minLag = (SAMPLE_RATE / MAX_F0).toInt()
        val maxLag = (SAMPLE_RATE / MIN_F0).toInt()
        val frameSize = 1024
        val hopSize = 512
        val numFrames = (audio.size - frameSize) / hopSize
        if (numFrames <= 0) return Pair(0f, 0f)

        val avgAcf = FloatArray(maxLag + 1)
        for (fi in 0 until numFrames) {
            val start = fi * hopSize
            var maxVal = 0f
            val acf = FloatArray(maxLag + 1)
            for (lag in minLag..maxLag) {
                var sum = 0f
                for (i in 0 until frameSize - lag) sum += audio[start + i] * audio[start + i + lag]
                acf[lag] = sum / frameSize
                if (acf[lag] > maxVal) maxVal = acf[lag]
            }
            if (maxVal <= 0f) continue
            for (i in minLag..maxLag) avgAcf[i] += acf[i] / maxVal
        }
        for (i in avgAcf.indices) avgAcf[i] /= numFrames

        val peaks = mutableListOf<Pair<Int, Float>>()
        for (i in minLag + 1 until maxLag) {
            if (avgAcf[i] > avgAcf[i - 1] && avgAcf[i] > avgAcf[i + 1] && avgAcf[i] > ACF_THRESHOLD) {
                peaks.add(Pair(i, avgAcf[i]))
            }
        }
        peaks.sortByDescending { it.second }
        if (peaks.isEmpty()) return Pair(0f, 0f)

        val f0_1 = SAMPLE_RATE.toFloat() / peaks[0].first
        if (peaks.size < 2) return Pair(f0_1, 0f)

        for (peak in peaks.drop(1)) {
            val f0c = SAMPLE_RATE.toFloat() / peak.first
            val ratio = maxOf(f0_1, f0c) / minOf(f0_1, f0c)
            val isHarmonic = (ratio > 1.75f && ratio < 2.25f) || (ratio > 2.75f && ratio < 3.25f)
            if (!isHarmonic) return Pair(f0_1, f0c)
        }
        return Pair(f0_1, 0f)
    }

    private fun separateBands(audio: FloatArray, f0_1: Float, f0_2: Float): Pair<FloatArray, FloatArray> {
        val splitFreq = sqrt(f0_1 * f0_2)
        val windowSize = (SAMPLE_RATE / splitFreq).toInt().coerceAtLeast(2)

        val lowBand = FloatArray(audio.size)
        for (i in windowSize until audio.size) {
            var sum = 0f
            for (j in 0 until windowSize) sum += audio[i - j]
            lowBand[i] = sum / windowSize
        }
        val highBand = FloatArray(audio.size) { audio[it] - lowBand[it] }
        return if (f0_1 <= f0_2) Pair(lowBand, highBand) else Pair(highBand, lowBand)
    }
}
