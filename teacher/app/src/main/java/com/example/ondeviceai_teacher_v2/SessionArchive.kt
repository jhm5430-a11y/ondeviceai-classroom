package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 수업 기록 보관 — '수업 끝'에서 GroupStore 전체를 세션 폴더로 내보내고,
 * '이전 수업'에서 session.json을 GroupStore로 복원해 기존 대시보드/상세 화면으로 그대로 시각화.
 * 위치: <외부 앱 폴더>/sessions/session_yyMMdd_HHmm/
 *  - session.json      복원용 전체 상태
 *  - utterances.csv    발화 로그 (UTF-8 BOM, Excel 호환)
 *  - interventions.csv 개입 로그 (UTF-8 BOM)
 *  - summary.txt       모둠별 요약
 */
object SessionArchive {

    private const val BOM = "\uFEFF"

    private fun root(c: Context) = File(c.getExternalFilesDir(null), "sessions").apply { mkdirs() }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    private fun csv(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${s.replace("\"", "\"\"")}\"" else s

    /** 현재 GroupStore 전체를 새 세션 폴더로 내보냄. 반환 = 세션 폴더 */
    fun export(c: Context): File {
        val stamp = SimpleDateFormat("yyMMdd_HHmm", Locale.US).format(Date())
        var dir = File(root(c), "session_$stamp")
        var n = 1
        while (dir.exists()) dir = File(root(c), "session_${stamp}_${n++}")
        dir.mkdirs()
        val groups = synchronized(GroupStore) { GroupStore.groups.values.toList() }

        val ja = JSONArray()
        groups.forEach { ja.put(groupToJson(it)) }
        File(dir, "session.json").writeText(JSONObject().put("groups", ja).toString())

        File(dir, "utterances.csv").writeText(buildString {
            append(BOM)
            appendLine("group,speaker,start_ms,end_ms,overlap,text")
            groups.forEach { g ->
                synchronized(g.utterances) { g.utterances.toList() }.forEach { u ->
                    appendLine("${g.groupId},${csv(u.speaker)},${u.startMs},${u.endMs},${if (u.overlap) 1 else 0},${csv(u.text)}")
                }
            }
        })

        File(dir, "interventions.csv").writeText(buildString {
            append(BOM)
            appendLine("group,ms,function,level,why")
            groups.forEach { g ->
                synchronized(g.interventions) { g.interventions.toList() }.forEach { iv ->
                    appendLine("${g.groupId},${iv.ms},${csv(iv.funcKo)},${iv.level},${csv(iv.why)}")
                }
            }
        })

        File(dir, "summary.txt").writeText(buildString {
            appendLine("수업 요약 — ${dir.name}")
            groups.forEach { g ->
                val talk = synchronized(g.talkMs) { LinkedHashMap(g.talkMs) }
                val total = talk.values.sum().coerceAtLeast(1L)
                val status = when {
                    g.overall >= 2 -> "개입필요"
                    g.overall == 1 -> "주의"
                    else -> "안정"
                }
                appendLine()
                appendLine("[${g.groupId}] 단계 ${g.stage} · 경과 ${mmss(g.elapsedMs)} · 상태 $status")
                appendLine(
                    "  주제 적합도 ${if (g.topicRatio >= 0f) "${(g.topicRatio * 100).toInt()}%" else "-"}" +
                        " · 침묵 경보 ${g.silenceAlerts}회 · 중첩 ${g.overlapCount}회 · AI 개입 ${g.aiInterventions}회"
                )
                appendLine("  발화 비율: " + talk.entries.joinToString(" · ") { "${it.key} ${it.value * 100 / total}%" })
            }
        })
        return dir
    }

    /** 저장된 세션 폴더 목록 (최신순) */
    fun list(c: Context): List<File> =
        root(c).listFiles { f: File -> f.isDirectory && File(f, "session.json").exists() }
            ?.sortedByDescending { it.name } ?: emptyList()

    /** session.json → GroupStore 복원. 반환 = 복원된 모둠 수 */
    fun load(dir: File): Int {
        val arr = JSONObject(File(dir, "session.json").readText()).getJSONArray("groups")
        val states = ArrayList<GroupStore.GroupState>()
        for (i in 0 until arr.length()) states.add(groupFromJson(arr.getJSONObject(i)))
        GroupStore.replaceAll(states)
        return states.size
    }

    fun snapshot(groupId: String? = null): JSONObject = synchronized(GroupStore) {
        JSONObject().put("schema", 2).put("createdAt", System.currentTimeMillis()).put("groups", JSONArray().also { a ->
            GroupStore.groups.values.filter { groupId == null || it.groupId == groupId }.forEach { a.put(groupToJson(it)) }
        })
    }

    // ── 직렬화 ───────────────────────────────────────────────────────────

    fun groupToJson(g: GroupStore.GroupState): JSONObject = JSONObject().apply {
        put("sessionId",g.sessionId)
        put("reportSchema", 2)
        put("reportCompleteFromStart", g.reportCompleteFromStart)
        put("stages", JSONArray().also { a -> synchronized(g.stages) { g.stages.toList() }.forEach {
            a.put(JSONObject().put("ms", it.ms).put("index", it.index).put("name", it.name))
        } })
        put("finalStudents", JSONArray().also { a -> synchronized(g.finalStudents) { g.finalStudents.toList() }.forEach {
            a.put(JSONObject().put("n", it.first).put("s", it.second))
        } })
        put("groupId", g.groupId)
        put("roster", JSONArray(g.roster))
        put("topic", g.topic)
        put("topicKeywords", JSONArray(g.topicKeywords))
        put("elapsedMs", g.elapsedMs)
        put("stage", g.stage)
        put("stageIdx", g.stageIdx)
        put("remainMs", g.remainMs)
        put("overall", g.overall)
        put("levels", JSONObject(g.levels))
        put("topicRatio", g.topicRatio.toDouble())
        put("silenceSec", g.silenceSec.toDouble())
        put("gini", g.giniValue.toDouble())
        put("silenceAlerts", g.silenceAlerts)
        put("overlapCount", g.overlapCount)
        put("aiInterventions", g.aiInterventions)
        put("talkMs", JSONObject().also { t ->
            synchronized(g.talkMs) { LinkedHashMap(g.talkMs) }.forEach { (k, v) -> t.put(k, v) }
        })
        put("utterances", JSONArray().also { a ->
            synchronized(g.utterances) { g.utterances.toList() }.forEach { u ->
                a.put(JSONObject().put("s", u.startMs).put("e", u.endMs).put("sp", u.speaker).put("text", u.text).put("ovl", if (u.overlap) 1 else 0))
            }
        })
        put("interventions", JSONArray().also { a ->
            synchronized(g.interventions) { g.interventions.toList() }.forEach { iv ->
                a.put(JSONObject().put("ms", iv.ms).put("funcKo", iv.funcKo).put("level", iv.level).put("why", iv.why))
            }
        })
        put("snapHistory", JSONArray().also { a ->
            synchronized(g.snapHistory) { g.snapHistory.toList() }.forEach { s ->
                a.put(JSONObject().put("ms", s.ms).put("topicRatio", s.topicRatio.toDouble()).put("silenceSec", s.silenceSec.toDouble()))
            }
        })
        // 🕘 요약 이력 + 🏁 최종요약 (2026-09-04)
        put("slmSummaries", JSONArray().also { a ->
            synchronized(g.slmSummaries) { g.slmSummaries.toList() }.forEach { (ms, t) ->
                a.put(JSONObject().put("ms", ms).put("text", t))
            }
        })
        put("finalSummary", g.finalSummary)
        put("finalSummaryMs", g.finalSummaryMs)
    }

    fun groupFromJson(o: JSONObject): GroupStore.GroupState {
        val g = GroupStore.GroupState(o.optString("groupId", "G?"))
        g.sessionId=o.optString("sessionId")
        g.reportCompleteFromStart = o.optBoolean("reportCompleteFromStart", false)
        o.optJSONArray("stages")?.let { a -> for (i in 0 until a.length()) {
            val s = a.getJSONObject(i); g.stages.add(GroupStore.StageRec(s.optLong("ms"), s.optInt("index"), s.optString("name")))
        } }
        o.optJSONArray("finalStudents")?.let { a -> for (i in 0 until a.length()) {
            val s = a.getJSONObject(i); g.finalStudents.add(s.optString("n") to s.optString("s"))
        } }
        g.lastSeenAt = 0L   // 복원본은 '연결 끊김' 표시 (실시간 아님을 명확히)
        g.roster = o.optJSONArray("roster")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
        g.topic = o.optString("topic")
        g.topicKeywords = o.optJSONArray("topicKeywords")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
        g.elapsedMs = o.optLong("elapsedMs")
        g.stage = o.optString("stage", "-")
        g.stageIdx = o.optInt("stageIdx")
        g.remainMs = o.optLong("remainMs")
        g.overall = o.optInt("overall")
        o.optJSONObject("levels")?.let { lv -> g.levels = lv.keys().asSequence().associateWith { lv.getInt(it) } }
        g.topicRatio = o.optDouble("topicRatio", -1.0).toFloat()
        g.silenceSec = o.optDouble("silenceSec", 0.0).toFloat()
        g.giniValue = o.optDouble("gini", -1.0).toFloat()
        g.silenceAlerts = o.optInt("silenceAlerts")
        g.overlapCount = o.optInt("overlapCount")
        g.aiInterventions = o.optInt("aiInterventions")
        o.optJSONObject("talkMs")?.let { tm -> tm.keys().forEach { g.talkMs[it] = tm.optLong(it) } }
        o.optJSONArray("utterances")?.let { a ->
            for (i in 0 until a.length()) {
                val u = a.getJSONObject(i)
                g.utterances.add(GroupStore.UttRec(u.optLong("s"), u.optLong("e"), u.optString("sp"), u.optString("text"), u.optInt("ovl") == 1))
            }
        }
        o.optJSONArray("interventions")?.let { a ->
            for (i in 0 until a.length()) {
                val iv = a.getJSONObject(i)
                g.interventions.add(GroupStore.IvRec(iv.optLong("ms"), iv.optString("funcKo"), iv.optString("level"), iv.optString("why")))
            }
        }
        o.optJSONArray("snapHistory")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.getJSONObject(i)
                g.snapHistory.add(GroupStore.SnapRec(s.optLong("ms"), s.optDouble("topicRatio", -1.0).toFloat(), s.optDouble("silenceSec", 0.0).toFloat()))
            }
        }
        // 🕘 요약 이력 + 🏁 최종요약 (2026-09-04) — 구 세션 json엔 없음(빈 상태 유지)
        o.optJSONArray("slmSummaries")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.getJSONObject(i)
                g.slmSummaries.add(s.optLong("ms") to s.optString("text"))
            }
        }
        // 보관 수업도 상세 화면에 마지막 유효 요약과 원래 생성 시각을 표시한다.
        // 구 보관 파일에는 최신 요약 필드가 없으므로 함께 저장된 요약 이력에서 복원한다.
        g.slmSummaries.lastOrNull { it.second.isNotBlank() }?.let { (ms, text) ->
            g.slmSummaryMs = ms
            g.slmSummary = text
        }
        g.finalSummary = o.optString("finalSummary")
        g.finalSummaryMs = o.optLong("finalSummaryMs")
        return g
    }
}
