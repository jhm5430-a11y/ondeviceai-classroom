package com.example.ondeviceai_v5

import android.util.Log

/**
 * 구글 STT 도메인 키워드 보정 — **recall 우선 자모(jamo) 퍼지매칭**.
 *
 * 목적: rule engine 주제관리가 키워드를 놓치면 → 주제어 부재로 오탐 개입. 그래서 CER보다 **recall이 중요** —
 * "기페이크/딮페이크"처럼 비스무리하게 나와도 등록 키워드로 스냅해야 함. (사용자 결정 2026-06-18)
 *
 * 안전장치(멀쩡한 단어 과파괴 방지):
 *  - 다음절(≥2) 변별력 있는 도메인어만 대상. 짧거나 흔한 단어(정보·규칙 등)는 제외(FP 폭증 방지)
 *  - 어절 앞 키워드길이 윈도우만 비교(키워드+조사 형태) + 자모거리 정규화 임계
 *  - 이미 정확히 포함하면 손대지 않음
 * ※ sLM 필터는 자원 커서 보류(다음 단계). 자모매칭은 RAM 부담 ~0.
 */
object KeywordFixer {

    // 자모 퍼지 대상 — 대시보드에서 런타임 등록 (기존 하드코딩 키워드 제거됨). 등록 전엔 보정 안 함.
    private val FUZZY = mutableListOf<String>()
    // 정규화 자모거리 임계 (↑ recall · ↓ precision). 0.34 ≈ 키워드 자모의 ~1/3까지 달라도 스냅
    private const val THRESH = 0.34
    private const val TAG = "KeywordFixer"

    /** 대시보드에서 키워드 등록 (2글자 이상, 중복 무시). @return 등록 여부 */
    fun addKeyword(kw: String): Boolean {
        val k = kw.trim()
        if (k.length < 2 || k in FUZZY) return false
        FUZZY.add(k)
        Log.d(TAG, "키워드 등록: $k (총 ${FUZZY.size}개)")
        TopicEmbedder.onKeywordsChanged()   // 임베딩 기반 주제관리 — 키워드 벡터 갱신 (2026-09-03)
        return true
    }

    /** 등록 키워드 전체 삭제 */
    fun clearKeywords() { FUZZY.clear(); Log.d(TAG, "키워드 전체 삭제"); TopicEmbedder.onKeywordsChanged() }

    /** 교사 설정(cfg)으로 키워드 목록을 통째로 교체 (2글자 이상만, 중복 제거) */
    fun setKeywords(list: List<String>) {
        FUZZY.clear()
        list.map { it.trim() }.filter { it.length >= 2 }.distinct().forEach { FUZZY.add(it) }
        Log.d(TAG, "키워드 일괄 설정: ${FUZZY.size}개")
        TopicEmbedder.onKeywordsChanged()   // 임베딩 기반 주제관리 — 키워드 벡터 갱신 (2026-09-03)
    }

    /** 현재 등록된 키워드 목록 */
    fun keywords(): List<String> = FUZZY.toList()

    fun fix(text: String): String {
        if (text.isBlank() || FUZZY.isEmpty()) return text
        // 어절 단위 자모 퍼지 스냅 (구글 출력은 공백 분절됨)
        return text.split(" ").joinToString(" ") { snap(it) }
    }

    private fun snap(eojeol: String): String {
        if (eojeol.length < 2) return eojeol
        var best: String? = null
        var bestD = THRESH
        for (kw in FUZZY) {
            if (eojeol.contains(kw)) return eojeol           // 이미 정확
            if (eojeol.length < kw.length) continue
            val window = eojeol.substring(0, kw.length)       // 키워드길이 prefix (키워드+조사 형태)
            val d = jamoDist(window, kw)
            if (d < bestD) { bestD = d; best = kw }
        }
        if (best == null) return eojeol
        val fixed = best + eojeol.substring(best.length)
        Log.d(TAG, "snap: \"$eojeol\" → \"$fixed\" (d=${"%.2f".format(bestD)})")
        return fixed
    }

    /** 정규화 자모 편집거리 = lev(자모a, 자모b) / |자모b| */
    private fun jamoDist(a: String, b: String): Double {
        val ja = toJamo(a); val jb = toJamo(b)
        if (jb.isEmpty()) return 1.0
        return lev(ja, jb).toDouble() / jb.size
    }

    /** 한글 음절 → 자모 코드열(초성/중성/종성, 서로 겹치지 않는 코드대역). 비한글은 그대로. */
    private fun toJamo(s: String): IntArray {
        val out = ArrayList<Int>(s.length * 3)
        for (ch in s) {
            val c = ch.code
            if (c in 0xAC00..0xD7A3) {
                val i = c - 0xAC00
                out.add(1000 + i / (21 * 28))          // 초성 0..18
                out.add(2000 + (i % (21 * 28)) / 28)   // 중성 0..20
                val jong = i % 28
                if (jong > 0) out.add(3000 + jong)     // 종성 1..27 (없으면 생략)
            } else out.add(c)
        }
        return out.toIntArray()
    }

    private fun lev(a: IntArray, b: IntArray): Int {
        if (a.isEmpty()) return b.size
        if (b.isEmpty()) return a.size
        var prev = IntArray(b.size + 1) { it }
        var cur = IntArray(b.size + 1)
        for (i in 1..a.size) {
            cur[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.size]
    }
}
