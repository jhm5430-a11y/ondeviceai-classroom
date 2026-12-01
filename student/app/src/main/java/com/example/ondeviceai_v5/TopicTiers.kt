package com.example.ondeviceai_v5

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 주제 티어 사전 + 자모 퍼지 매칭 (2026-08-24, PC eval_topic_keywords.py 파리티).
 *
 * sum90 sLM 요약문·화제어에 T1(주제 특이어)+T2(관련 범용어)가 하나라도 겹치는지 판정.
 * 발화 커버리지 방식 폐기 근거: 실토론에서 Whisper 완벽 전사조차 커버리지 30% < RED컷 0.37
 * (8/21 실측) — 비율 지표가 아니라 "요약에 주제어가 등장하는가"의 유무 판정으로 전환.
 *
 * 퍼지 규칙(8/21 실측 스윗스팟): 자모 8자 이상 키워드에만, 편집거리 ≤ 길이/3.
 *  - 회수: 부연승차/울림승차/모임승차→무임승차, 소배과제→조별과제
 *  - 오적중 0 (대조군 319발화). 짧은 키워드 퍼지 금지(거의→건의, 조명→제명 오적중 실측)
 *
 * 사전: assets/topic_tiers.txt (T1:/T2: 두 줄, 쉼표 구분).
 * 교사 등록 키워드(KeywordFixer)는 T1 취급으로 합류 — 수업별 주제어가 최우선.
 */
object TopicTiers {

    private const val TAG = "TopicTiers"
    private val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private val JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private val JONG = " ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"
    private val TOKEN = Regex("[가-힣]{3,}")

    // 범용 토론어(어떤 주제에도 등장) — 자동생성 티어/keygen에서 제외해 이탈 요약 오매칭 방지 (2026-08-26).
    // 근거: keygen T1의 "계획·문제"가 이탈 요약("여행/캠핑 계획")에 매칭돼 zeroStreak 리셋 → 주제 🔴 불발 실측.
    // ⚠ 교사 등록 키워드(KeywordFixer)에는 미적용 — 교사가 직접 고른 건 존중. 목록은 튜닝 대상.
    val STOPWORDS = setOf(
        "계획", "문제", "생각", "방법", "사람", "시간", "이야기", "정보", "내용", "상황",
        "결과", "변화", "기회", "과정", "역할", "부분", "경우", "정도", "주장", "제안",
        "논의", "목적", "목표", "선택", "실행", "개선", "결론", "기준", "관련", "사실",
        "미래", "발견", "의견", "이유", "질문", "활동", "대화", "방향", "수준",
    )

    // 명사 휴리스틱 (2026-09-15 사용자 지시: 화제어·주제어는 명사만) — 형태소 분석기 없이
    // 용언 활용형·어미·기능어 패턴을 배제하는 근사 필터. 9/15 파일럿 실측: sLM이 프롬프트의
    // "명사만" 지시를 무시하고 "있고·되는·것도·농락하는" 등을 화제어로 뱉음 → 코드에서 강제.
    // ⚠ 어미 목록에 명사로 끝날 수 있는 짧은 꼬리(단독 "다"·"요"·"면" 등)는 넣지 말 것
    //   (바다·필요·화면 오배제). 2글자 이상 활용형 어미만 등재.
    private val VERBAL_SUFFIXES = listOf(
        "습니다", "합니다", "입니다", "거예요", "거에요",
        "하다", "한다", "했다", "니다", "있다", "없다", "된다", "됐다", "되다", "이다", "같다", "싶다", "겠다", "았다", "었다", "인다", "진다", "든다",
        "어요", "아요", "여요", "세요", "네요", "군요", "지요", "고요", "까요", "대요", "래요", "예요", "에요", "해요", "되요", "돼요",
        "는데", "은데", "니까", "면서", "다고", "라고", "다는", "라는", "려고", "거든", "잖아", "는지", "은지",
        "하는", "되는", "있는", "없는", "같은", "하던", "했던", "하고", "되고", "있고", "없고", "하게", "되게", "하지", "되지", "않는", "않고", "않아",
        "해서", "돼서", "되어", "하여", "할까", "볼까", "을까", "하면", "되면", "보면", "으면", "거야", "거지",
    )
    private val NOUN_REJECT = setOf("것도", "그것", "이것", "저것", "무엇", "누가", "뭐가", "뭐지", "뭐야", "어디", "언제", "이번", "저번")

    /** 어절이 명사(구)로 볼 만한가 — 다어절이면 마지막 어절(핵어) 기준.
     *  화제어 후보·출력(TopicSlm)과 자동 주제어 사전(내장+keygen)에 적용.
     *  교사 직접 등록 키워드(KeywordFixer)에는 미적용 — STOPWORDS와 같은 존중 원칙. */
    fun nounLike(w: String): Boolean {
        val head = w.trim().substringAfterLast(' ')
        if (head.length < 2) return false
        if (head in NOUN_REJECT) return false
        return VERBAL_SUFFIXES.none { head.endsWith(it) }
    }

    private data class Key(val text: String, val jamo: String)

    @Volatile private var keys: List<Key> = emptyList()
    @Volatile private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val words = LinkedHashSet<String>()
            fun addLines(raw: String) {
                for (line in raw.lines()) {
                    val body = line.substringAfter(":", "")
                    body.split(",").map { it.trim() }.filter { it.length >= 2 }.forEach { words.add(it) }
                }
            }
            try {
                // 배포 후 교체 실험용 오버라이드: files/testaudio/topic_tiers.txt 우선
                val ext = File(context.getExternalFilesDir("testaudio"), "topic_tiers.txt")
                addLines(if (ext.exists()) ext.readText()
                         else context.assets.open("topic_tiers.txt").bufferedReader().readText())
                // 8/24 하이브리드 아키텍처: keygen(sLM 주제어 자동생성) 산출물을 자동 합류.
                // 내장 사전 = 학교 토론 공통 어휘(주제 무관 뼈대), keygen = 수업별 주제 특이어 보충.
                // 하네스 실측: 공통+keygen 조합이 3데이터셋 전부 🔴 오탐 0 + 정탐 유지 (클라우드제 이상)
                val gen = File(context.getExternalFilesDir("logs"), "keygen_tiers.txt")
                if (gen.exists()) { addLines(gen.readText()); Log.i(TAG, "keygen 주제어 합류") }
            } catch (e: Exception) {
                Log.e(TAG, "티어 사전 로드 실패: $e")
            }
            val kept = words.filter { it.lowercase() !in STOPWORDS && nounLike(it) }
            if (kept.size < words.size) Log.i(TAG, "범용어·비명사 ${words.size - kept.size}개 제외 (STOPWORDS+nounLike)")
            keys = kept.map { Key(it.lowercase(), jamo(it)) }
            loaded = true
            Log.i(TAG, "티어 사전 로드 — ${keys.size}개")
        }
    }

    /** 교사 cfg keygen 산출물 반영 (2026-08-25 교사앱 이관) — logs/keygen_tiers.txt 갱신 후 사전 재로드.
     *  둘 다 빈 목록이면 파일 제거(교사 필드가 원본). 파일로 유지해 앱 재시작 후에도 지속. */
    fun setGenerated(context: Context, t1: List<String>, t2: List<String>) {
        val f = File(context.getExternalFilesDir("logs"), "keygen_tiers.txt")
        runCatching {
            if (t1.isEmpty() && t2.isEmpty()) f.delete()
            else f.writeText("T1: ${t1.joinToString(", ")}\nT2: ${t2.joinToString(", ")}\n")
        }.onFailure { Log.e(TAG, "keygen 사전 기록 실패: $it") }
        synchronized(this) { loaded = false }
        ensureLoaded(context)
        Log.i(TAG, "교사 keygen 사전 반영 — T1 ${t1.size}·T2 ${t2.size}")
    }

    /** 텍스트(요약문+화제어)에 티어 키워드가 몇 개 겹치는지. 교사 등록 키워드도 함께 본다. */
    fun hits(text: String): Int {
        val low = text.lowercase()
        var n = 0
        val teacher = runCatching { KeywordFixer.keywords() }.getOrDefault(emptyList())
            .map { it.lowercase() }.filter { it.length >= 2 }
        for (k in teacher) if (k in low) n++
        for (k in keys) if (k.text in low) n++
        if (n > 0) return n
        // 퍼지 (정확 매칭 전무일 때만 — 왜곡 회수 경로)
        val toks = TOKEN.findAll(low).map { it.value }.toList()
        for (t in toks) {
            val jt = jamo(t)
            for (k in keys) {
                if (k.jamo.length < 8) continue
                val cap = k.jamo.length / 3
                if (kotlin.math.abs(jt.length - k.jamo.length) <= cap &&
                    editDistanceCapped(jt, k.jamo, cap) <= cap
                ) return 1
            }
        }
        return 0
    }

    private fun jamo(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            val o = ch.code
            if (o in 0xAC00..0xD7A3) {
                val i = o - 0xAC00
                sb.append(CHO[i / 588]).append(JUNG[(i % 588) / 28])
                val j = JONG[i % 28]
                if (j != ' ') sb.append(j)
            } else sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /** 밴드 캡 편집거리 — cap 초과 시 cap+1 조기 반환 */
    private fun editDistanceCapped(a: String, b: String, cap: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > cap) return cap + 1
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var best = cap + 1
            for (j in 1..b.length) {
                val c = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + c)
                if (cur[j] < best) best = cur[j]
            }
            if (best > cap) return cap + 1
            prev = cur
        }
        return prev[b.length]
    }
}
