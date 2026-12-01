package com.example.ondeviceai_teacher_v2

import android.graphics.Bitmap
import org.json.JSONObject
import java.util.Locale

/** An immutable export input; it never reads a changing dashboard while rendering. */
data class LessonReport(val source: JSONObject) {
    val revised=source.optString("reportVariant")=="revised"
    val g = SessionArchive.groupFromJson(source)
    val roster = g.roster.distinct().filter { it.isNotBlank() }
    val utterances = g.utterances.sortedBy { it.startMs }.filter { it.endMs >= it.startMs }
    private val timingUtterances=source.optJSONArray("speakerTimingUtterances")?.let { a ->
        SessionArchive.groupFromJson(JSONObject(source.toString()).put("utterances",a)).utterances
    } ?: utterances
    val duration = maxOf(g.elapsedMs, utterances.maxOfOrNull { it.endMs } ?: 0L,
        g.interventions.maxOfOrNull { it.ms } ?: 0L, g.finalSummaryMs)
    val events = g.interventions.filter { it.level in setOf("YELLOW", "RED", "교사") ||
        (it.funcKo.contains("시간") && (it.why.contains("초과") || it.why.contains("시간 종료"))) }.sortedBy { it.ms }
    val snapshots = g.snapHistory.sortedBy { it.ms }
    val summaries = g.slmSummaries.sortedBy { it.first }
    val finalTalk = roster.associateWith { g.talkMs[it]?.coerceAtLeast(0L) ?: 0L }
    val chartTimes: List<Long> = ((0L..duration step 15_000L).toList() + listOf(duration) +
        timingUtterances.flatMap { listOf(it.startMs, it.endMs) }).filter { it in 0..duration }.distinct().sorted()

    fun cumulative(at: Long): List<Double> {
        val times = roster.map { name -> timingUtterances.filter { it.speaker == name }.sumOf {
            (minOf(at, it.endMs) - it.startMs).coerceAtLeast(0L)
        }.toDouble() }
        val total = times.sum()
        return times.map { if (total > 0) it * 100 / total else Double.NaN }
    }
    private val overlapSpans=source.optJSONArray("overlapSpans")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optLong("s") } }
    fun overlapCount(at: Long): Double = overlapSpans?.count { it in maxOf(0L,at-30_000L)..at }?.toDouble()
        ?: timingUtterances.count { it.overlap && it.startMs in maxOf(0L,at-30_000L)..at }.toDouble()
    fun context(at: Long) = utterances.filter { it.endMs > maxOf(0L, at-30_000L) && it.startMs < minOf(duration, at+30_000L) }
    fun topicEvent(e: GroupStore.IvRec) = e.funcKo.contains("주제")
    fun talkEvent(e: GroupStore.IvRec) = e.funcKo.contains("독점") ||
        ((e.funcKo.contains("소외") || e.funcKo.contains("참여")) && e.level != "YELLOW")
    fun label(e: GroupStore.IvRec) = when(e.level) { "YELLOW" -> "교사 경고"; "교사" -> "교사 직접 개입"; "RED" -> "학생 개입"; else -> "시간 종료 안내" }
    private fun teacherReason(text: String)=text.replace("sLM 요약","수업 중 요약").replace("sLM","자동 판단").replace("sum90","수업 중 요약")
    private val revisionFlags: Map<String,Pair<Boolean,Boolean>> = source.optJSONArray("utterances")?.let { a ->
        (0 until a.length()).map { a.getJSONObject(it) }.associate {
            "${it.optLong("s")}:${it.optLong("e")}" to (it.optBoolean("speakerUncertain") to it.optBoolean("addedCandidate"))
        }
    } ?: emptyMap()

    fun stt(u: GroupStore.UttRec): String {
        val flags=revisionFlags["${u.startMs}:${u.endMs}"]
        val marks=if(revised)(if(flags?.first==true)"†" else "")+(if(flags?.second==true)"‡" else "") else ""
        return "[${clock(u.startMs)}] ${u.speaker.ifBlank { "화자 미상" }}$marks: ${u.text}"
    }

    fun blocks(): List<ReportBlock> = buildList {
        add(ReportBlock.Title("${if(revised) "수정된 수업 보고서" else "수업 종료 보고서"} · ${g.groupId}"))
        add(ReportBlock.Paragraph("${source.optString("sessionId")} · ${g.groupId}\n주제: ${g.topic.ifBlank { "주제 기록 없음" }}\n등록 구성원: ${roster.joinToString(", ")}\n대화 기록과 학생 이름은 교사 확인이 필요합니다."))
        source.optJSONArray("dataWarnings")?.let { warnings ->
            if(warnings.length()>0)add(ReportBlock.Table(listOf("자료 확인 사항"),(0 until warnings.length()).map { listOf(warnings.getString(it)) }))
        }
        source.optJSONArray("historicalDataWarnings")?.let { warnings ->
            if(warnings.length()>0) {
                add(ReportBlock.Table(listOf("기존 자료의 수집·보관 메모"),(0 until warnings.length()).map { listOf(warnings.getString(it)) }))
                add(ReportBlock.Paragraph(source.optString("historicalDataNote","위 등록 음성 누락은 기존 보관 자료의 기록입니다. 이번 수정본의 화자 분석은 별도로 준비한 1차 참고 음성 학습 프로필을 사용했습니다.")))
            }
        }
        if(revised) add(ReportBlock.Paragraph(if(source.has("reportMethodNote"))source.getString("reportMethodNote")
            else if(source.optBoolean("studentFeedbackRequested"))
            "태블릿에서 녹음을 다시 인식하고 1차 참고 음성으로 학습한 화자 프로필로 이름을 대조한 수정본입니다. 전사와 화자 이름은 자동 분석 결과이며 교사 확인이 필요합니다."
            else "녹음과 등록 음성을 재분석한 수정본입니다. 원문 보고서는 별도로 보존되어 있습니다. 자동 수정과 추가 발언 후보는 원음 확인이 필요합니다."))
        add(ReportBlock.Table(listOf("항목", "기록"), listOf(
            listOf("총 진행시간", clock(duration)), listOf("등록 인원", "${roster.size}명"),
            listOf("교사 경고(노랑)", "${events.count { it.level == "YELLOW" }}회"),
            listOf("학생 개입(빨강)", "${events.count { it.level == "RED" }}회"))))
        if (!g.reportCompleteFromStart) add(ReportBlock.Paragraph("이 수업은 수신·보관된 기록 범위로 작성했습니다. 이전 버전의 저장 제한 또는 수업 중 연결로 일부 구간이 없을 수 있습니다."))
        add(ReportBlock.Title("단계별 진행시간"))
        val stages = g.stages.sortedBy { it.ms }
        if (stages.isEmpty()) add(ReportBlock.Table(listOf("단계", "진행시간"), listOf(listOf(g.stage, "단계 전환 시각이 저장되지 않아 계산할 수 없습니다."))))
        else add(ReportBlock.Table(listOf("단계", "시작", "종료", "소요"), stages.mapIndexed { i,s ->
            val end = stages.getOrNull(i+1)?.ms ?: duration
            listOf(s.name, clock(s.ms), clock(end), clock((end-s.ms).coerceAtLeast(0)))
        } + listOf(listOf("총계","00:00.0",clock(duration),clock(duration)))))
        add(ReportBlock.Title("최종정리 요약"))
        val finalRows=g.finalSummary.split(Regex("\\n+")).filter { it.isNotBlank() }.map { line ->
            val colon=line.indexOf(':')
            if(colon in 1..12)listOf(line.substring(0,colon),line.substring(colon+1).trim()) else listOf("최종 요약",line)
        }.ifEmpty { listOf(listOf("최종 요약","교사 태블릿에서 최종 요약을 생성하지 못했습니다.")) }
        add(ReportBlock.Table(listOf("항목", "요약 내용"),finalRows))
        add(ReportBlock.Title("학생별 요약"))
        roster.forEach { name -> add(ReportBlock.Table(listOf("$name · 발화 요약"), listOf(listOf(
            g.finalStudents.lastOrNull { it.first == name }?.second?.takeIf { it.isNotBlank() } ?: "저장된 학생별 요약이 없습니다."
        )))) }
        source.optJSONObject("studentFeedback")?.let { feedback ->
            val entries=feedback.getJSONArray("students")
            fun cell(o: JSONObject,textKey: String,evidenceKey: String): String {
                val text=o.optString(textKey).ifBlank { ReportStudentFeedback.INSUFFICIENT }
                if(text==ReportStudentFeedback.INSUFFICIENT)return text
                val a=o.getJSONArray(evidenceKey)
                val evidence=(0 until a.length()).joinToString("\n") { i -> val e=a.getJSONObject(i)
                    "[${clock(e.getLong("s"))}] ${e.getString("speaker")}: ${e.getString("text")}" }
                return "$text\n\n판단 근거\n$evidence"
            }
            add(ReportBlock.Title("생기부 기재 문구 · 교사 검토용"))
            add(ReportBlock.Paragraph("대화에서 확인된 강점을 중심으로 작성한 초안입니다. 근거가 부족한 경우에는 판단 근거 부족으로 표시했습니다. 기재 전 학생 이름과 발언을 확인해 주세요."))
            add(ReportBlock.Table(listOf("학생","생기부 기재 문구·판단 근거"),(0 until entries.length()).map { i ->
                val o=entries.getJSONObject(i);listOf(o.getString("name"),cell(o,"recordText","recordEvidence"))
            },widths=listOf(.15f,.85f)))
            add(ReportBlock.Title("보완이 필요한 부분"))
            add(ReportBlock.Paragraph("교사의 다음 활동 지도 참고용이며 생기부 기재 문구가 아닙니다. 발언 비율이 높다는 이유만으로 지적하지 않습니다. 다른 학생이 조용한 상황에서 대화를 이어 간 경우와 참여 기회를 실제로 제한한 행동을 구분합니다."))
            add(ReportBlock.Table(listOf("학생","보완 사항·판단 근거"),(0 until entries.length()).map { i ->
                val o=entries.getJSONObject(i);listOf(o.getString("name"),cell(o,"improvementText","improvementEvidence"))
            },widths=listOf(.15f,.85f)))
        }
        add(ReportBlock.Title("개입 시점 한눈에 보기"))
        add(ReportBlock.Chart("timeline", ReportCharts.timeline(this@LessonReport)))
        add(ReportBlock.Paragraph("노랑은 교사에게 표시한 경고, 빨강은 학생 개입입니다. 격려·일반 안내는 제외하고 시간 초과 관련 기록은 포함했습니다."))
        add(ReportBlock.Title("시간별 경고·개입 이력"))
        add(ReportBlock.Table(listOf("시각", "기능·수준", "기록 내용"), events.map {
            listOf(clock(it.ms), "${it.funcKo} / ${label(it)}", teacherReason(it.why))
        }.ifEmpty { listOf(listOf("—", "—", "저장된 경고·개입 기록 없음")) }))
        add(ReportBlock.Title("주제 관리 · 대화 흐름과 개입"))
        add(ReportBlock.Chart("topic", ReportCharts.topic(this@LessonReport)))
        add(ReportBlock.Paragraph("선은 수업 당시 저장된 주제 적합도입니다. 값이 없는 구간은 비워 두었습니다. 세로선은 주제 관련 경고·개입 시점입니다."))
        add(ReportBlock.Title("주제 관리 · 상황별 돌아보기"))
        events.filter { topicEvent(it) }.forEach { e ->
            add(ReportBlock.Table(listOf("항목", "내용"), listOf(
                listOf("시각·구분", "${clock(e.ms)} ${label(e)}"),
                listOf("기록된 판단", teacherReason(e.why)),
                listOf("다시 살펴보면", source.optJSONArray("topicReviews")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.lastOrNull { it.optLong("ms")==e.ms }?.optString("text") } ?: "전후 대화와 대조해 확인하세요. 비유·반론 등 주제와 연결된 발언이라면 오탐일 수 있습니다.")
            )))
            val saved=summaries.lastOrNull { it.first<=e.ms }
            val historical=if(saved==null)"당시 요약\n해당 개입 시점 이전에 저장된 요약이 없습니다." else "당시 요약 · ${clock(saved.first)} 생성\n${saved.second}"
            add(ReportBlock.Table(listOf("대화 전문 | ${clock(e.ms)} 전후 30초"), listOf(listOf(
                context(e.ms).joinToString("\n") { stt(it) }.ifBlank { "해당 구간의 저장된 전사가 없습니다." }
            ),listOf(historical)), 9f, setOf(1)))
        }
        add(ReportBlock.Title("학생별 발언량 · 누적 참여 비율"))
        add(ReportBlock.Chart("talk", ReportCharts.talk(this@LessonReport)))
        add(ReportBlock.Paragraph("수업 시작부터 각 시점까지 저장된 발언 시간을 누적한 비율입니다. 등록된 구성원의 합을 100%로 계산합니다. 소외구성원은 빨간 개입만 표시했습니다."))
        add(ReportBlock.Title("최종 발화량"))
        add(ReportBlock.Chart("pie", ReportCharts.pie(this@LessonReport)))
        add(ReportBlock.Paragraph("원그래프는 이 보고서에 사용한 발언의 누적 집계값입니다. 원문과 수정본은 화자 재분석에 따라 비율이 달라질 수 있습니다."+
            if(source.optBoolean("studentFeedbackRequested"))" 화자 확인이 필요한 구간도 포함한 자동 집계이며, 이 비율만으로 학생을 평가하지 않습니다." else ""))
        add(ReportBlock.Title("중첩발화 · 말이 겹친 구간"))
        add(ReportBlock.Chart("overlap", ReportCharts.overlap(this@LessonReport)))
        add(ReportBlock.Paragraph(if(source.optBoolean("overlapAnalysisUnavailable"))"이번 재분석에서는 중첩발화 횟수를 측정하지 않았습니다. 빈 그래프는 중첩발화가 없었다는 뜻이 아닙니다."
            else "최근 30초에 시작한 중첩발화 감지 구간의 수입니다. 구간 기록이 없는 이전 자료는 중첩 표시 발언 수를 사용합니다."))
        add(ReportBlock.Title(if(revised)"<stt 수정문>" else "<stt 원문>"))
        add(ReportBlock.Paragraph(if(source.has("transcriptionNote"))source.getString("transcriptionNote")
            else if(source.optBoolean("studentFeedbackRequested"))"SenseVoice로 다시 인식한 문장과 학습된 화자 프로필의 이름 배정입니다. 전사 결과가 비거나 반복 등 문제가 발견된 경우에는 수업 당시 원문을 유지했습니다. †는 화자 확인이 필요한 구간입니다."
            else if(revised)"등록 명단 안에서 화자를 다시 대조하고 원문과 재전사 후보를 비교했습니다. †는 화자 확인이 필요한 구간, ‡는 추가 발언 후보입니다. 이름과 발언은 추정 결과이므로 확인이 필요합니다." else "수업 당시 수신한 전사와 화자 이름입니다. 별도 재전사·화자 보정이 수행되지 않은 자료를 수정문으로 표시하지 않습니다."))
        utterances.forEach { add(ReportBlock.Paragraph(stt(it))) }
        if(revised) {
            val audit=source.optJSONArray("revisionAudit")
            val extras=if(audit==null)emptyList() else (0 until audit.length()).map { audit.getJSONObject(it) }.filter { it.optBoolean("extra") && it.optString("candidate").isNotBlank() }
            if(extras.isNotEmpty()) {
                add(ReportBlock.Title("추가 음성 구간 · 확인할 전사 후보"))
                add(ReportBlock.Paragraph("원문에 없던 음성 구간을 다시 살핀 후보입니다. 오인식이 포함될 수 있어 확정 전사·학생별 발언량·요약 근거에는 포함하지 않았습니다."))
                add(ReportBlock.Table(listOf("시각","화자 추정","추가 후보"),extras.map {
                    listOf("${clock(it.optLong("s"))}–${clock(it.optLong("e"))}",it.optString("sp"),it.optString("candidate"))
                },9f))
            }
        }
    }

    fun rawBlocks(): List<ReportBlock> = buildList {
        add(ReportBlock.Title("STT 원문 · 수업 중 저장 요약 — ${g.groupId}"))
        add(ReportBlock.Paragraph("30초 단위로 발언을 묶고 수업 중 실제 생성된 요약을 생성 시각에 표시했습니다. 빈 구간의 요약을 새로 만들어 채우지 않았습니다."))
        for (start in 0L..duration step 30_000L) {
            val end = minOf(duration, start+30_000L)
            if (end<=start) continue
            val us=utterances.filter { it.startMs>=start && (it.startMs<end || end==duration && it.startMs==end) }
            val sums=summaries.filter { it.first>start && it.first<=end }
            add(ReportBlock.Table(listOf("${clock(start)}–${clock(end)}", "수업 중 저장 요약"), listOf(listOf(
                us.joinToString("\n") { stt(it) }.ifBlank { "기록된 발언 없음" },
                sums.joinToString("\n\n") { "[${clock(it.first)} 생성]\n${it.second}" }.ifBlank { "저장된 요약 없음" }
            )), 9f))
        }
    }
    companion object { fun clock(ms: Long): String = String.format(Locale.US,"%02d:%04.1f",ms.coerceAtLeast(0)/60000,(ms.coerceAtLeast(0)%60000)/1000.0) }
}
sealed class ReportBlock {
    data class Title(val text: String): ReportBlock()
    data class Paragraph(val text: String): ReportBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>, val font: Float = 10f, val boldRows: Set<Int> = emptySet(), val widths: List<Float>? = null): ReportBlock()
    data class Chart(val name: String, val bitmap: Bitmap): ReportBlock()
}
