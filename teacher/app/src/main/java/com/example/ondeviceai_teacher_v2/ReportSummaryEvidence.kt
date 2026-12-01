package com.example.ondeviceai_teacher_v2

import org.json.JSONObject

/** Group discussion content can be useful even when an individual's identity is uncertain. */
internal object ReportSummaryEvidence {
    const val VERSION="anonymous-group-evidence-v1"
    fun groupLines(source: JSONObject): List<String> {
        val rows=source.getJSONArray("utterances")
        return (0 until rows.length()).map { rows.getJSONObject(it) }
            .filter { it.getLong("e")>=it.getLong("s") && (!source.has("archivedTranscriptProvenance") || ReportStudentFeedback.trusted(it)) }
            .sortedBy { it.getLong("s") }
            .map { "[${LessonReport.clock(it.getLong("s"))}] 발언: ${it.getString("text")}" }
    }
    fun contextLine(start: Long,name: String,text: String,certain: Boolean)=
        "[${LessonReport.clock(start)}] ${if(certain)name else "화자 확인 필요"}: $text"
    fun reusable(source: JSONObject,cached: JSONObject)=!source.optBoolean("studentFeedbackRequested") || cached.optString("summaryEvidenceVersion")==VERSION
}
