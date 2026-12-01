package com.example.ondeviceai_teacher_v2

import org.json.JSONArray
import org.json.JSONObject

/** Grounded, review-only record wording. Speaking share is deliberately absent from the prompts. */
object ReportStudentFeedback {
    const val INSUFFICIENT="판단 근거 부족"
    const val VERSION="student-evidence-v6"
    private val concernKinds=setOf("turn_request_ignored","other_opinion_blocked","repeated_restatement")
    private val strengthKinds=setOf("opinion","reason","comparison","question","response","invitation","summary")
    private val prohibited=listOf("항상","탁월","비협조","소극적인 성격","리더십이 뛰","태도가 불량","지능","성적이")
    private fun ids(o: JSONObject,key: String): List<String> = o.optJSONArray(key)?.let { a ->
        (0 until a.length()).map { a.getString(it) }.distinct()
    } ?: emptyList()
    private fun parse(answer: String): JSONObject = JSONObject(answer.substringAfter("{","").substringBeforeLast("}","").let { "{$it}" })
    internal fun trusted(row: JSONObject)=!row.optBoolean("speakerUncertain") && !row.optBoolean("sttFallback") &&
        row.optInt("ovl")==0 && row.optString("text").count { it.isLetterOrDigit() }>=4
    private fun line(r: JSONObject)="[${r.getString("evidenceId")}] [${LessonReport.clock(r.getLong("s"))}] ${r.getString("sp")}: ${r.getString("text")}"
    internal fun validObservation(o: JSONObject,rows: Map<String,JSONObject>,names: List<String>): Boolean {
        val name=o.optString("name");val kind=o.optString("kind");val own=ids(o,"ownIds");val context=ids(o,"contextIds")
        if(name !in names || own.isEmpty() || o.optString("observation").isBlank())return false
        if(own.any { rows[it]?.let { r -> r.optString("sp")!=name || !trusted(r) } != false })return false
        if(context.any { it !in rows || !trusted(rows.getValue(it)) })return false
        if(kind=="strength")return o.optString("basis").split('/').all { it.trim() in strengthKinds }
        if(kind!="improvement" || o.optString("basis") !in concernKinds || o.optString("participationContext")!="concrete_behavior")return false
        // High share, silence of peers, one interrupted fragment or a model's intent guess cannot pass.
        if(own.size<2 || context.none { rows.getValue(it).getString("sp")!=name })return false
        val relevant=(own+context).map { rows.getValue(it) }
        return relevant.maxOf { it.getLong("e") }-relevant.minOf { it.getLong("s") }<=90000
    }
    fun run(source: JSONObject,ask: (String,String)->String,progress: (String)->Unit): JSONObject {
        val report=LessonReport(source);val all=source.getJSONArray("utterances")
        val rows=(0 until all.length()).map { all.getJSONObject(it) }.filter { trusted(it) && it.optString("sp") in report.roster }
        val byId=rows.associateBy { it.getString("evidenceId") };require(byId.size==rows.size)
        val chunks=arrayListOf<List<JSONObject>>();var current=arrayListOf<JSONObject>();var length=0
        for(row in rows) {
            val size=line(row).length
            if(current.isNotEmpty() && length+size>1000) { chunks.add(current);current=arrayListOf();length=0 }
            current.add(row);length+=size
        }
        if(current.isNotEmpty())chunks.add(current)
        val observations=ArrayList<JSONObject>();val extractionAudit=JSONArray()
        for((i,chunk) in chunks.withIndex()) {
            progress("학생 관찰 근거 확인 · ${i+1}/${chunks.size}")
            val input="주제: ${report.g.topic}\n학생: ${report.roster.joinToString(", ")}\n"+chunk.joinToString("\n") { line(it) }
            val raw=ask("다음 대화에서 직접 확인되는 학생의 강점 행동 또는 꼭 필요한 보완 행동을 최대 4개 추출하세요. " +
                "강점은 구체적 의견·이유·비교·질문·응답·참여권유·정리 행동입니다. 찬반 어느 입장인지 자체를 평가하지 마세요. " +
                "보완은 다른 학생의 차례 요청을 무시한 반복 발언, 다른 의견을 실제로 막는 발언, 새 내용 없이 같은 주장을 반복해 논의를 정체시킨 경우만 쓰세요. " +
                "다른 학생이 조용해서 대화를 이어 간 경우, 단순히 말이 많거나 길거나 비율이 높은 경우, 학생이 잠시 말하지 않은 경우는 지적하지 마세요. " +
                "성격·능력·의도·평소 태도는 추정하지 말고 모호한 전사는 제외하세요. 보완은 본인 발언 ID 2개 이상과 다른 학생의 문맥 ID가 있어야 합니다. " +
                "근거 없으면 observations는 빈 배열입니다. JSON 객체만 출력하세요: {\"observations\":[{\"name\":\"명단 이름\",\"kind\":\"strength 또는 improvement\",\"basis\":\"opinion/reason/comparison/question/response/invitation/summary 또는 turn_request_ignored/other_opinion_blocked/repeated_restatement\",\"observation\":\"관찰된 행동 한 문장\",\"ownIds\":[\"u번호\"],\"contextIds\":[\"u번호\"],\"participationContext\":\"concrete_behavior 또는 others_quiet 또는 unclear\"}]}",input)
            val accepted=JSONArray();var error=""
            try {
                val array=parse(raw).getJSONArray("observations")
                val local=chunk.associateBy { it.getString("evidenceId") }
                for(j in 0 until minOf(array.length(),8)) {
                    val o=array.getJSONObject(j)
                    if(validObservation(o,local,report.roster)) { observations.add(o);accepted.put(o) }
                }
            } catch(e: Exception) { error=e.javaClass.simpleName }
            extractionAudit.put(JSONObject().put("chunk",i).put("input",input).put("raw",raw).put("accepted",accepted).put("parseError",error))
        }
        val students=JSONArray();val audit=JSONArray()
        fun evidence(ids: List<String>)=ids.map { id -> val r=byId.getValue(id);JSONObject().put("id",id).put("s",r.getLong("s")).put("speaker",r.getString("sp")).put("text",r.getString("text")) }
        for(name in report.roster) {
            progress("생기부·보완 문구 검토 · $name")
            val available=observations.filter { it.getString("name")==name }
            val strengths=available.filter { it.getString("kind")=="strength" }
                .sortedByDescending { o ->
                    val bases=o.getString("basis").split('/').map { it.trim() }
                    when {
                        bases.any { it in setOf("reason","comparison") } -> 3
                        "opinion" in bases -> 2
                        bases.any { it in setOf("response","summary","invitation") } -> 1
                        else -> 0
                    }
                }.distinctBy { ids(it,"ownIds").sorted() }.take(3)
            val concerns=available.filter { it.getString("kind")=="improvement" }.take(1)
            val selected=strengths+concerns
            var record=INSUFFICIENT;var improve=INSUFFICIENT;var recordIds=emptyList<String>();var improveIds=emptyList<String>();var raw="";var error=""
            if(selected.isNotEmpty()) {
                val quoted=selected.flatMap { ids(it,"ownIds")+ids(it,"contextIds") }.distinct()
                // Do not prime the writer with the extractor's paraphrases: they can add causal claims.
                val references=selected.map { o -> JSONObject().put("kind",o.getString("kind")).put("basis",o.getString("basis"))
                    .put("ownIds",JSONArray(ids(o,"ownIds"))).put("contextIds",JSONArray(ids(o,"contextIds"))) }
                val input="학생: $name\n주제: ${report.g.topic}\n행동 유형과 근거 ID:\n${JSONArray(references)}\n실제 근거 발언:\n"+quoted.joinToString("\n") { line(byId.getValue(it)) }
                raw=ask("실제 근거 발언에서 명확하게 확인되는 토론 행동만 작성하세요. 행동 유형 표기는 참고이며 실제 발언을 우선하세요. " +
                    "뜻이 불명확하거나 깨진 단어는 문구에 복사하지 말고, 무엇을 뜻했을지 임의로 복원하지도 말고 그 내용을 제외하세요. " +
                    "각기 다른 주장을 원인과 결과로 새롭게 연결하지 마세요. 학생의 주장을 검증된 사실처럼 서술하지 마세요. " +
                    "recordText는 명확한 주장 한 가지와 의견 제시·근거 제시·질문·참여 요청 등 직접 확인되는 토론 행동을 간결하게 쓰세요. 여러 주장을 한 문장에 합치지 마세요. 전사가 불명확한 부분은 생략하세요. " +
                    "recordText는 생기부 기재 검토용으로 강점을 중심으로 1~2문장, 130자 이내, '~함.' 형태로 쓰세요. " +
                    "실제 주장·근거·응답 등 관찰한 행동만 쓰고 성격·학업능력·성취·평소 태도·앞으로의 가능성을 지어내지 마세요. 과장된 칭찬이나 지적은 생기부 문구에 넣지 마세요. " +
                    "improvementText는 별도의 교사용 보완 사항 1문장, 100자 이내입니다. 발언량 자체나 다른 학생의 침묵 때문에 지적하지 마세요. " +
                    "꼭 필요한 구체적인 행동 근거가 있을 때만 비난 없이 다음 활동의 개선 방법을 쓰세요. 없는 사실을 추가하지 마세요. " +
                    "각 문구의 근거가 부족하면 정확히 '판단 근거 부족'이라고만 쓰고 해당 IDs는 빈 배열로 두세요. " +
                    "JSON 객체만: {\"recordText\":\"문구\",\"recordIds\":[\"u번호\"],\"improvementText\":\"문구\",\"improvementIds\":[\"본인과 문맥 u번호\"]}",input)
                try {
                    val out=parse(raw)
                    val ri=ids(out,"recordIds");val allowed=strengths.flatMap { ids(it,"ownIds") }.toSet();val rt=out.optString("recordText").trim()
                    if(rt!=INSUFFICIENT && rt.length in 8..180 && ri.isNotEmpty() && ri.all { it in allowed } && prohibited.none { rt.contains(it) }) { record=rt;recordIds=ri }
                    val ci=ids(out,"improvementIds");val ct=out.optString("improvementText").trim()
                    val supported=concerns.any { o -> (ids(o,"ownIds")+ids(o,"contextIds")).all { it in ci } }
                    val allowedConcern=concerns.flatMap { ids(it,"ownIds")+ids(it,"contextIds") }.toSet()
                    if(ct!=INSUFFICIENT && ct.length in 8..150 && supported && ci.all { it in allowedConcern } && prohibited.none { ct.contains(it) }) { improve=ct;improveIds=ci }
                } catch(e: Exception) { error=e.javaClass.simpleName }
                audit.put(JSONObject().put("name",name).put("input",input).put("raw",raw).put("parseError",error))
            }
            students.put(JSONObject().put("name",name).put("recordText",record).put("recordEvidence",JSONArray(evidence(recordIds)))
                .put("improvementText",improve).put("improvementEvidence",JSONArray(evidence(improveIds))))
        }
        return JSONObject().put("version",VERSION).put("students",students).put("extractionAudit",extractionAudit).put("finalAudit",audit)
            .put("eligibleUtterances",rows.size).put("excludedUtterances",all.length()-rows.size).put("speakingShareUsedToJudge",false)
    }
}
