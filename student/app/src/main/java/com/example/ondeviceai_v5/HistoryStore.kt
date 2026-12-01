package com.example.ondeviceai_v5

/**
 * 세션 이력 저장소 (2026-09-03 upgrade) — 학생 상세 대시보드의 카드별 🕘 이력 버튼이 읽는
 * 인메모리 링버퍼. STT 전사 / 개입 이력 / sum90 요약 / 주제판정(임베딩) 점수를 보관.
 *
 * - 쓰기: eventExecutor(STT) · tick 스레드(개입) · TopicSlm-infer(요약/판정) — synchronized 보호
 * - 읽기: UI 스레드 (다이얼로그 표시 시 스냅샷 복사)
 * - 세션 시작 시 clear() (RuleEngineHolder.startSession)
 * - 최종 요약(모둠활동끝)의 재료로도 사용 — utterances 전체가 세션 전사 원본
 */
object HistoryStore {

    data class UttRec(val ms: Long, val speaker: String, val text: String)
    data class IvRec(val ms: Long, val func: String, val level: String, val why: String)
    data class SumRec(val ms: Long, val text: String)
    data class TopicRec(val ms: Long, val mode: String, val hits: Int, val sim: Float, val drift: Boolean)

    private const val MAX_UTT = 500
    private const val MAX_IV = 120
    private const val MAX_SUM = 80
    private const val MAX_TOPIC = 80

    private val utts = ArrayDeque<UttRec>()
    private val ivs = ArrayDeque<IvRec>()
    private val sums = ArrayDeque<SumRec>()
    private val topics = ArrayDeque<TopicRec>()

    fun clear() {
        synchronized(utts) { utts.clear() }
        synchronized(ivs) { ivs.clear() }
        synchronized(sums) { sums.clear() }
        synchronized(topics) { topics.clear() }
    }

    fun addUtterance(ms: Long, speaker: String, text: String) {
        if (text.isBlank()) return
        synchronized(utts) {
            utts.addLast(UttRec(ms, speaker, text))
            while (utts.size > MAX_UTT) utts.removeFirst()
        }
    }

    fun addIntervention(ms: Long, func: String, level: String, why: String) {
        synchronized(ivs) {
            ivs.addLast(IvRec(ms, func, level, why))
            while (ivs.size > MAX_IV) ivs.removeFirst()
        }
    }

    fun addSummary(ms: Long, text: String) {
        if (text.isBlank()) return
        synchronized(sums) {
            sums.addLast(SumRec(ms, text))
            while (sums.size > MAX_SUM) sums.removeFirst()
        }
    }

    fun addTopicScore(ms: Long, mode: String, hits: Int, sim: Float, drift: Boolean) {
        synchronized(topics) {
            topics.addLast(TopicRec(ms, mode, hits, sim, drift))
            while (topics.size > MAX_TOPIC) topics.removeFirst()
        }
    }

    fun utterances(): List<UttRec> = synchronized(utts) { utts.toList() }
    fun interventions(): List<IvRec> = synchronized(ivs) { ivs.toList() }
    fun summaries(): List<SumRec> = synchronized(sums) { sums.toList() }
    fun topicScores(): List<TopicRec> = synchronized(topics) { topics.toList() }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    /** 이전 STT — 최근 n개, 최신이 아래 */
    fun formatUtterances(n: Int = 40): String {
        val list = utterances().takeLast(n)
        if (list.isEmpty()) return "아직 기록된 발화가 없어요."
        return list.joinToString("\n") { "[${mmss(it.ms)}] ${it.speaker}: ${it.text}" }
    }

    /** 개입 이력 — 전체(개입·격려·단계안내), 최신이 아래 */
    fun formatInterventions(): String {
        val list = interventions()
        if (list.isEmpty()) return "아직 AI 개입이 없어요."
        return list.joinToString("\n") { r ->
            val icon = when (r.level) {
                "RED" -> "🔴"; "YELLOW" -> "🟡"; "ENCOURAGE" -> "💚"; "GUIDE" -> "📘"; else -> "·"
            }
            "$icon [${mmss(r.ms)}] ${r.func} — ${r.why}"
        }
    }

    /** 이전 요약 — sum90 이력 + 주제판정 점수, 최신이 아래 */
    fun formatSummaries(): String {
        val list = summaries()
        if (list.isEmpty()) return "아직 요약이 없어요. (1분마다 갱신)"
        return list.joinToString("\n\n") { "🕘 [${mmss(it.ms)}]\n${it.text}" }
    }
}
