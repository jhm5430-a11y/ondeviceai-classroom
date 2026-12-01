package com.example.ondeviceai_teacher_v2

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln

/** Recheck generated summaries against actual utterances, never another generated summary. */
object ReportSummaryReview {
    const val VERSION="archived-summary-grounding-v1"
    private fun grams(text: String)=text.filter { it.isLetterOrDigit() }.windowed(2).toSet()
    internal fun summaryText(raw: String): String {
        val objectText="{"+raw.substringAfter("{","").substringBeforeLast("}","")+"}"
        return runCatching { JSONObject(objectText).getString("summary") }.getOrElse {
            // A model can quote speech without JSON escaping it. Recover only this bounded
            // scalar; retain every character, and never repair or invent its actual wording.
            val key=raw.indexOf("\"summary\"");require(key>=0)
            val start=raw.indexOf('"',raw.indexOf(':',key)+1)+1;require(start>0)
            val end=Regex("\"\\s*,\\s*\"removed\"\\s*:").find(raw,start)?.range?.first
                ?: error("Missing summary field boundary")
            val body=raw.substring(start,end);val escaped=StringBuilder();var slashes=0
            for(ch in body) {
                if(ch=='"' && slashes%2==0)escaped.append('\\')
                escaped.append(ch);slashes=if(ch=='\\')slashes+1 else 0
            }
            JSONObject("{\"summary\":\"$escaped\"}").getString("summary")
        }
    }
    private fun endingRows(source: JSONObject): List<JSONObject> {
        val a=source.getJSONArray("utterances")
        val rows=(0 until a.length()).map { a.getJSONObject(it) }.filter { ReportStudentFeedback.trusted(it) }
        val end=rows.maxOfOrNull { it.getLong("e") } ?: return emptyList()
        return rows.filter { it.getLong("e")>=end-60000 }
    }
    internal fun needsEndingReview(source: JSONObject): Boolean {
        val counts=Regex("\\d+\\s*대\\s*\\d+").findAll(endingRows(source).joinToString(" ") { it.getString("text") })
            .map { it.value.replace(Regex("\\s"),"") }.toSet()
        val summary=source.getString("finalSummary").replace(Regex("\\s"),"")
        return counts.any { it !in summary }
    }
    fun reviewEnding(source: JSONObject,ask: (String,String)->String,progress: (String)->Unit): JSONObject {
        progress("마지막 발언과 최종정리 대조")
        val rows=endingRows(source)
        val input="기존 전체 요약:\n${source.getString("finalSummary")}\n마지막 60초 실제 발언:\n"+
            rows.joinToString("\n") { "[${it.getString("evidenceId")}] ${it.getString("sp")}: ${it.getString("text")}" }
        val raw=ask("기존 요약의 주요 의견은 유지하면서 마지막 실제 발언에서 빠진 마무리 정보를 반영하세요. " +
            "찬반 인원이나 표결 수치가 발언에 있으면 숫자를 그대로 쓰되 그 학생이 그렇게 말했다고 표현하세요. 학생의 보고를 확인된 투표 결과나 전원 합의로 바꾸지 마세요. " +
            "발언이 있는데 결론이 전혀 없다고 쓰지 마세요. 입장 변경의 주체가 생략되어 있으면 누가 입장을 바꿨는지 지목하지 마세요. 이름·숫자를 추정하거나 불분명한 단어를 복원하지 마세요. " +
            "주요 의견: / 논의 흐름: / 마무리: 세 항목, 각 1~2문장으로 쓰세요. JSON만 출력하세요: {\"summary\":\"전체 요약\",\"removed\":[]}",input)
        val text=summaryText(raw).trim();require(text.isNotBlank() && text.length<=1200)
        val result=JSONObject(source.toString()).put("finalSummary",text).put("endingReviewAudit",JSONObject().put("input",input).put("raw",raw)
            .put("sourceIds",JSONArray(rows.map { it.getString("evidenceId") })))
        check(!needsEndingReview(result)) { "Final spoken count still missing from summary" }
        return result
    }
    internal fun evidence(rows: List<JSONObject>,candidate: String): List<JSONObject> {
        val features=rows.map { grams(it.getString("text")) }
        val frequencies=features.flatMap { it.toList() }.groupingBy { it }.eachCount()
        val selected=linkedSetOf<Int>()
        for(sentence in candidate.split(Regex("(?<=[.!?])\\s+|\\n")).filter { it.isNotBlank() }) {
            val query=grams(sentence)
            val ranked=rows.indices.map { i -> i to features[i].intersect(query).sumOf { ln(1.0+rows.size.toDouble()/(frequencies[it] ?: 1)) } }
                .filter { it.second>0 }.sortedByDescending { it.second }.take(3)
            for((index,_) in ranked) {
                selected.add(index)
                for(j in listOf(index-1,index+1))if(j in rows.indices && kotlin.math.abs(rows[j].getLong("s")-rows[index].getLong("s"))<=30000)selected.add(j)
            }
        }
        val kept=ArrayList<JSONObject>();var length=0
        for(i in selected) {
            val row=rows[i];val size=row.getString("text").length+45
            if(length+size>1800)continue
            kept.add(row);length+=size
        }
        return kept.sortedBy { it.getLong("s") }
    }
    fun run(source: JSONObject,ask: (String,String)->String,progress: (String)->Unit): JSONObject {
        val result=JSONObject(source.toString());val array=source.getJSONArray("utterances")
        val rows=(0 until array.length()).map { array.getJSONObject(it) }.filter { ReportStudentFeedback.trusted(it) }
        val audit=JSONArray()
        fun review(name: String?,candidate: String): String {
            val selected=evidence(rows.filter { name==null || it.getString("sp")==name },candidate)
            if(selected.isEmpty())return "판단 근거 부족"
            progress("요약 원문 대조 · ${name ?: "모둠 전체"}")
            val input="검토 대상: ${name ?: "모둠 전체"}\n기존 요약:\n$candidate\n실제 발언 발췌:\n"+
                selected.joinToString("\n") { "[${it.getString("evidenceId")}] ${it.getString("sp")}: ${it.getString("text")}" }
            val form=if(name==null)"주요 의견: / 논의 흐름: / 마무리: 세 항목을 유지하고 각 한 문장으로 쓰세요. 합의가 직접 확인되지 않으면 합의했다고 쓰지 마세요."
                else "명확하게 확인되는 핵심 주장 한 가지를 중심으로 1~2문장, 150자 이내로 쓰세요. 보조적인 세부 주장은 생략하세요."
            val raw=ask("기존 요약을 실제 발언과 대조하여 근거가 명확한 내용만 남기세요. 기존 요약은 검증할 초안이며 사실 근거가 아닙니다. " +
                "생략된 대상이나 주체, 대명사가 가리키는 대상을 임의로 채우지 마세요. 가까이 나온 두 단어를 합쳐 원문에 없는 관계를 만들지 마세요. " +
                "깨진 단어, 뜻이 모호한 표현, 그 표현을 해석해야 성립하는 주장은 삭제하세요. 추측하여 고치지 마세요. 학생의 주장을 사실로 단정하지 말고 학생이 주장했다고 쓰세요. " +
                "$form 근거가 없으면 summary는 '판단 근거 부족'입니다. JSON만 출력하세요: {\"summary\":\"검증한 요약\",\"removed\":[\"제외한 내용과 이유\"]}",input)
            val text=summaryText(raw).trim();require(text.isNotBlank() && text.length<=1000)
            audit.put(JSONObject().put("name",name ?: "모둠 전체").put("input",input).put("raw",raw)
                .put("sourceIds",JSONArray(selected.map { it.getString("evidenceId") })))
            return text
        }
        result.put("finalSummary",review(null,source.getString("finalSummary")))
        val students=JSONArray();val old=source.getJSONArray("finalStudents")
        for(i in 0 until old.length()) {
            val s=old.getJSONObject(i);students.put(JSONObject(s.toString()).put("s",review(s.getString("n"),s.getString("s"))))
        }
        return result.put("finalStudents",students).put("summaryReviewVersion",VERSION).put("summaryReviewAudit",audit)
    }
}
