package com.example.ondeviceai_teacher_v2

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * 모둠 상태 저장소 — 학생(모둠) 태블릿이 보내는 JSON 라인 메시지를 파싱해 모둠별 상태로 유지.
 *
 * 메시지 스키마 (학생 앱 TeacherLink.kt와 계약):
 *  {"t":"hello","g":"G1","roster":[..],"topic":".."}
 *  {"t":"snap","g","ms","stage","stageIdx","remainMs","overall","lv":{func:0|1|2},"topicRatio","silenceSec"}
 *  {"t":"iv","g","ms","funcKo","level"("YELLOW"|"RED"),"why","target"}
 *  {"t":"enc","g","msg"}
 *  {"t":"utt","g","s","e","sp","text","ovl"(0|1)}
 */
object GroupStore {

    /** 교사 등록 연관어 (prefs relatedKeywords 미러) — 그레이존 '?' 겹침 판정용.
     *  갱신 지점: MainActivity.onCreate(앱 시작 로드) · 수업설정 doSave · 추천 승인 approveRecommend */
    @Volatile var relatedKeywords: List<String> = emptyList()

    const val TAG = "GroupStore"

    data class IvRec(val ms: Long, val funcKo: String, val level: String, val why: String)

    /** ✋ 교사 직접 개입 기록 (2026-10-06) — 수업 중 교사가 몸으로 개입한 시각·종류를 상세 화면 탭으로 남김.
     *  level="교사"라 AI 개입 카운트(aiInterventions)·효과 분석(RED 필터)에 안 섞이고,
     *  🕘 개입 이력·SessionArchive interventions.csv에는 함께 실려 교사/AI 개입을 한 타임라인으로 봄.
     *  ms = 해당 모둠 최신 snap의 학생 세션 시계(elapsedMs) — 학생 로그와 같은 축 */
    fun addTeacherIv(groupId: String, funcKo: String): Long {
        val g = synchronized(this) { groups.getOrPut(groupId) { GroupState(groupId) } }
        val rec = IvRec(g.elapsedMs, funcKo, "교사", "교사 직접 개입(수동 기록)")
        synchronized(g.interventions) {
            g.interventions.add(rec)
                        while (g.interventions.size > 200) g.interventions.removeAt(0)
        }
        return rec.ms
    }

    data class UttRec(val startMs: Long, val endMs: Long, val speaker: String, val text: String, val overlap: Boolean)
    data class SnapRec(val ms: Long, val topicRatio: Float, val silenceSec: Float)
    data class StageRec(val ms: Long, val index: Int, val name: String)
    /** 🔴 개입 1건의 전후 비교 결과 — gains = 좋아진 지표만 */
    data class IvEffect(val iv: IvRec, val gains: List<String>, val pending: Boolean)

    class GroupState(val groupId: String) {
        var sessionId=""
        val stages = ArrayList<StageRec>()
        var reportCompleteFromStart = true
        var roster: List<String> = emptyList()
        var topic: String = ""
        var topicKeywords: List<String> = emptyList()
        @Volatile var lastSeenAt: Long = System.currentTimeMillis()
        // 최신 스냅샷
        var elapsedMs = 0L
        var stage = "-"
        var stageIdx = 0
        var remainMs = 0L
        var overall = 0
        var levels: Map<String, Int> = emptyMap()
        var topicRatio = -1f      // -1 = 데이터 부족(보류)
        // ❓ 주제 심의 중 (2026-09-05) — 임베딩 이탈 감지 → 학생기 sLM 판사 판정 대기 (기각 후에만 🟡)
        @Volatile var topicJudging = false
        var silenceSec = 0f
        var giniValue = -1f       // 엔진 발언독점 지니 (참여균형지수 = 100-gini*100). -1 = 미수신
        // snap 신규 필드(2026-08 파일럿 피드백) — 구버전 학생앱은 미전송 → null 유지 → UI에서 그래프 숨김
        @Volatile var snapTalkMs: Map<String, Long>? = null    // 최근 120s 창 화자별 발화 ms
        @Volatile var spkTopicMap: Map<String, Float>? = null  // 구성원별 주제 집중도 0~1
        @Volatile var snapWallAt = 0L   // 최신 snap 수신 벽시계(ms) — 교사 타이머 로컬 외삽 기준(render와 분리)
        var lastEncourage = ""
        // 누적
        val interventions = ArrayList<IvRec>()
        val utterances = ArrayList<UttRec>()
        val snapHistory = ArrayList<SnapRec>()   // 개입 전후 topicRatio 비교용 (1s 스냅)
        val talkMs = LinkedHashMap<String, Long>()
        var silenceAlerts = 0
        var overlapCount = 0
        var aiInterventions = 0   // RED = 학생 TTS 개입 횟수
        @Volatile var profanityAt = 0L   // 최근 욕설감지 수신 벽시계(ms) — 메인 카드 보라 깜빡임 기준
        // 교사 버즈(150Hz) 경보 상태 (트리거 3종: 비속어·중첩🟡 90s·🔴 2연속 — 주제 '?'는 8/25 폐기)
        @Volatile var yellowSince = 0L        // 중첩발화 🟡 연속 시작 벽시계 (0 = 해제)
        @Volatile var yellowAlerted = false   // 중첩 90s 에피소드 경보 발동 여부
        @Volatile var redPairAlertMs = -1L    // 🔴 2연속 경보를 발동한 마지막 RED의 세션 ms
        @Volatile var redPairBlinkAt = 0L     // 🔴 2연속 경보 발동 벽시계(ms) — 카드 빨강 깜빡임 기준 (2026-08-26)
        // sLM 산출물 (t:"slm", 2026-08-10) — 구버전 학생앱은 미전송 → 빈 상태 유지, UI에서 숨김
        @Volatile var slmSummary = ""            // 최근 3분 요약 (상세 STT 오른쪽 패널)
        @Volatile var slmSummaryMs = 0L
        val slmSummaries = ArrayList<Pair<Long, String>>()   // 🕘 요약 이력 (2026-09-04 학생앱에서 이관, 최근 80개)
        // 🏁 모둠활동끝 최종요약 (t:"fin", 2026-09-04 수신부 구현)
        @Volatile var finalSummary = ""
        @Volatile var finalSummaryMs = 0L
        val finalStudents = ArrayList<Pair<String, String>>()   // 학생별 한줄 요약 (fin.students, 2026-09-07)
        // ✅ 준비 체크 (t:"ready", 2026-09-14) — ①등록 ②음성확인(학생 본인 탭) ③학생 화면 진입.
        // 구버전 학생앱은 미전송 → readyEnrolled=null 유지, 체크 카드는 hello roster로 폴백
        @Volatile var readyEnrolled: List<String>? = null
        @Volatile var readyVerified: List<String> = emptyList()
        @Volatile var readyInDashboard = false
        @Volatile var readySessionOn = false
        // Shizuku(adb 권한 위임 — AiAi 워치독 전제): 0=미실행, 1=권한 없음, 2=OK, -1=미보고(구버전)
        @Volatile var readyShizuku = -1
        // 🧠 모둠별 sLM 모델 선택 (상세 화면, "" = 자동/E2B 기본) — cfg slmModel로 해당 모둠에만 전송
        @Volatile var groupSlmModel: String = ""
        // 🎛 모둠별 AI 기능 개별 off 상태 (교사가 상세 화면에서 조정, null = 전역 설정 따름)
        @Volatile var groupDisabledFuncs: Set<String>? = null
        // 🔊 모둠별 TTS 개입 음성 on/off (2026-09-07 — 상세 🎛 다이얼로그, null = 전역 따름)
        @Volatile var groupTtsEnabled: Boolean? = null
        val slmRecs = ArrayList<Pair<Long, String>>()      // 추천 키워드 누적 (ms, 단어) — 교사 수동 승인용
        val slmVerdicts = ArrayList<Pair<Long, String>>()  // 구버전 학생앱 ver 수신 보관 (미사용 — 판정 채널 폐기)
        @Volatile var slmCloud: List<String> = emptyList() // 화제어 필터 결과 (워드클라우드용, 30초 창 수신분)
        @Volatile var slmCloudMs = 0L
        val slmClouds = ArrayList<Pair<Long, List<String>>>()  // 화제어 이력 (메인 💬 줄·상세 워드클라우드 재료, 최근 6개 유지)

        // (구 slmGrayZone '?': 8/25 폐기 — 실세션 화제어가 잡어 위주라 교사 키워드와 무겹침이
        //  상시 성립(8/21 실측 25/27창) = 상시등, 신호 가치 없음. 이력은 git 참조)

        val connected: Boolean get() = System.currentTimeMillis() - lastSeenAt < 8_000

        /** 최근 3분 발화 참여율(%) — 발화시간 합 / 창 길이 */
        fun participationPct(): Int {
            if (elapsedMs <= 0) return 0
            val win = minOf(180_000L, maxOf(30_000L, elapsedMs))
            val w0 = elapsedMs - win
            var talk = 0L
            synchronized(utterances) {
                for (u in utterances) if (u.endMs > w0) talk += (u.endMs - maxOf(u.startMs, w0))
            }
            return (talk * 100 / win).toInt().coerceIn(0, 100)
        }

        /**
         * 🔴 개입별 전후 60초 비교 — 좋아진 지표만 gains에 담음.
         * 발화 참여율 / 참여 화자 수 / 최다발화 점유(형평) / 주제 적합도(스냅 이력 평균).
         */
        fun interventionEffects(windowMs: Long = 60_000L): List<IvEffect> {
            // 최근 RED 개입만(누적돼도 비용 상한) — 상세는 어차피 takeLast(8)만 표시
            val ivs = synchronized(interventions) { interventions.filter { it.level == "RED" }.takeLast(12) }
            if (ivs.isEmpty()) return emptyList()
            val utts = synchronized(utterances) { utterances.toList() }
            val snaps = synchronized(snapHistory) { snapHistory.toList() }

            fun talkPct(from: Long, to: Long): Int {
                if (to <= from) return 0
                var t = 0L
                for (u in utts) {
                    val s = maxOf(u.startMs, from); val e = minOf(u.endMs, to)
                    if (e > s) t += e - s
                }
                return (t * 100 / (to - from)).toInt().coerceIn(0, 100)
            }
            fun speakerCnt(from: Long, to: Long) =
                utts.filter { it.endMs > from && it.startMs < to }.map { it.speaker }.toSet().size
            fun domSharePct(from: Long, to: Long): Int {
                val byS = HashMap<String, Long>()
                for (u in utts) {
                    val s = maxOf(u.startMs, from); val e = minOf(u.endMs, to)
                    if (e > s) byS[u.speaker] = (byS[u.speaker] ?: 0L) + (e - s)
                }
                val tot = byS.values.sum()
                return if (tot <= 0) -1 else (byS.values.max() * 100 / tot).toInt()
            }
            fun topicAvg(from: Long, to: Long): Int {
                val v = snaps.filter { it.ms in from..to && it.topicRatio >= 0f }.map { it.topicRatio }
                return if (v.isEmpty()) -1 else (v.average() * 100).toInt()
            }

            return ivs.map { iv ->
                if (elapsedMs < iv.ms + windowMs) return@map IvEffect(iv, emptyList(), pending = true)
                val b0 = maxOf(0L, iv.ms - windowMs)
                val gains = ArrayList<String>()
                val tb = talkPct(b0, iv.ms); val ta = talkPct(iv.ms, iv.ms + windowMs)
                if (ta >= tb + 5) gains.add("발화 참여 ${tb}%→${ta}%")
                val sb = speakerCnt(b0, iv.ms); val sa = speakerCnt(iv.ms, iv.ms + windowMs)
                if (sa > sb) gains.add("참여 화자 ${sb}명→${sa}명")
                val db = domSharePct(b0, iv.ms); val da = domSharePct(iv.ms, iv.ms + windowMs)
                if (db >= 0 && da >= 0 && da <= db - 10) gains.add("최다발화 점유 ${db}%→${da}%")
                val kb = topicAvg(b0, iv.ms); val ka = topicAvg(iv.ms, iv.ms + windowMs)
                if (kb >= 0 && ka >= kb + 5) gains.add("주제 적합도 ${kb}→${ka}")
                IvEffect(iv, gains, pending = false)
            }
        }
    }

    val groups = LinkedHashMap<String, GroupState>()
    @Volatile var onChanged: (() -> Unit)? = null
    @Volatile var onProfanity: ((String) -> Unit)? = null   // 욕설감지 iv 수신 즉시(메인 스레드) — 띵동+진동
    @Volatile var onDing: ((String) -> Unit)? = null        // 학생 RED 30초 지속(t:"ding") 수신 — 교사 띵동
    private val main = Handler(Looper.getMainLooper())
    private var notifyPending = false

    private fun notifyChanged() {
        if (notifyPending) return
        notifyPending = true
        main.postDelayed({ notifyPending = false; onChanged?.invoke() }, 300)   // UI 갱신 스로틀
    }

    @Synchronized
    private fun group(id: String): GroupState = groups.getOrPut(id) { GroupState(id) }

    @Synchronized
    fun removeGroup(id: String) {
        groups.remove(id)
        notifyChanged()
    }

    /** 이전 수업 복원(SessionArchive) — 현재 상태를 통째로 대체. 복원된 모둠은 lastSeenAt=0 → '연결 끊김' 표시 */
    @Synchronized
    fun replaceAll(states: List<GroupState>) {
        groups.clear()
        states.forEach { groups[it.groupId] = it }
        notifyChanged()
    }

    @Synchronized fun applyReport(result: GroupState,sid: String) {
        val live=groups[result.groupId] ?: return
        if(live.sessionId!=sid || sid.isBlank())return
        live.finalSummary=result.finalSummary;live.finalSummaryMs=result.finalSummaryMs
        synchronized(live.finalStudents) { live.finalStudents.clear();live.finalStudents.addAll(result.finalStudents) }
        notifyChanged()
    }

    /** 수신 스레드에서 호출 */
    @Synchronized
    fun onMessage(line: String) {
        try {
            val o = JSONObject(line)
            val gid=o.optString("g","G?");val sid=o.optString("sessionId")
            var g=group(gid)
            if(sid.isNotBlank() && g.sessionId.isNotBlank() && sid!=g.sessionId) {
                if(o.optString("t")!="hello")return
                val fresh=GroupState(gid)
                fresh.groupDisabledFuncs=g.groupDisabledFuncs;fresh.groupTtsEnabled=g.groupTtsEnabled
                groups[gid]=fresh;g=fresh
            }
            if(sid.isNotBlank())g.sessionId=sid
            g.lastSeenAt = System.currentTimeMillis()
            when (o.optString("t")) {
                "hello" -> {
                    g.roster = o.optJSONArray("roster")?.let { a -> List(a.length()) { a.getString(it) } } ?: g.roster
                    g.topic = o.optString("topic", g.topic)
                    g.topicKeywords = o.optJSONArray("keywords")?.let { a -> List(a.length()) { a.getString(it) } } ?: g.topicKeywords
                    synchronized(g.talkMs) { g.roster.forEach { g.talkMs.putIfAbsent(it, 0L) } }
                }
                "snap" -> {
                    val ms = o.optLong("ms")
                    if (g.snapHistory.isEmpty()) g.reportCompleteFromStart = ms <= 5_000L
                    val nextStage = o.optString("stage", g.stage)
                    val nextIndex = o.optInt("stageIdx", g.stageIdx)
                    synchronized(g.stages) {
                        if (g.stages.lastOrNull()?.let { it.index != nextIndex || it.name != nextStage } != false)
                            g.stages.add(StageRec(ms, nextIndex, nextStage))
                    }
                    g.elapsedMs = ms
                    g.stage = o.optString("stage", g.stage)
                    g.stageIdx = o.optInt("stageIdx", g.stageIdx)
                    g.remainMs = o.optLong("remainMs")
                    g.overall = o.optInt("overall")
                    g.topicRatio = o.optDouble("topicRatio", -1.0).toFloat()
                    g.topicJudging = o.optInt("topicJudge", 0) == 1   // ❓ 주제 심의 중 (구 학생앱=필드 없음→false)
                    g.silenceSec = o.optDouble("silenceSec", 0.0).toFloat()
                    g.giniValue = o.optDouble("gini", -1.0).toFloat()
                    g.snapWallAt = System.currentTimeMillis()   // 로컬 타이머 외삽 기준점
                    o.optJSONObject("lv")?.let { lv ->
                        g.levels = lv.keys().asSequence().associateWith { lv.getInt(it) }
                    }
                    // 신규 optional 필드 — 없으면(null) 기존 값 유지 (구버전 학생앱 호환)
                    o.optJSONObject("talkMs")?.let { tm ->
                        g.snapTalkMs = tm.keys().asSequence().associateWith { tm.optLong(it) }
                    }
                    o.optJSONObject("spkTopic")?.let { st ->
                        g.spkTopicMap = st.keys().asSequence().associateWith { st.optDouble(it, 0.0).toFloat() }
                    }
                    synchronized(g.snapHistory) {
                        g.snapHistory.add(SnapRec(g.elapsedMs, g.topicRatio, g.silenceSec))
                        while (g.snapHistory.size > 1200) g.snapHistory.removeAt(0)
                    }
                }
                "iv" -> {
                    val rec = IvRec(o.optLong("ms"), o.optString("funcKo"), o.optString("level"), o.optString("why"))
                    synchronized(g.interventions) {
                        g.interventions.add(rec)
                        while (g.interventions.size > 200) g.interventions.removeAt(0)
                    }
                    if (rec.funcKo == "침묵관리") g.silenceAlerts++
                    if (rec.level == "RED") g.aiInterventions++
                    if (rec.funcKo == "욕설감지") {
                        g.profanityAt = System.currentTimeMillis()
                        main.post { onProfanity?.invoke(g.groupId) }
                    }
                }
                "enc" -> g.lastEncourage = o.optString("msg")
                // ✅ 준비 체크 (2026-09-14) — 학생 등록/음성확인/화면진입/세션 상태 (체크 탭 카드 재료)
                "ready" -> {
                    g.readyEnrolled = o.optJSONArray("enrolled")?.let { a -> List(a.length()) { a.getString(it) } } ?: g.readyEnrolled
                    g.readyVerified = o.optJSONArray("verified")?.let { a -> List(a.length()) { a.getString(it) } } ?: g.readyVerified
                    g.readyInDashboard = o.optInt("dash", 0) == 1
                    g.readySessionOn = o.optInt("on", 0) == 1
                    g.readyShizuku = o.optInt("shz", -1)
                }
                // sLM 산출물 (2026-08-10) — 요약/키워드 추천/창 판정
                "slm" -> when (o.optString("kind")) {
                    "sum" -> {
                        g.slmSummary = o.optString("text"); g.slmSummaryMs = o.optLong("ms")
                        synchronized(g.slmSummaries) {   // 🕘 요약 이력 누적 (2026-09-04)
                            g.slmSummaries.add(g.slmSummaryMs to g.slmSummary)
                        while (g.slmSummaries.size > 80) { g.slmSummaries.removeAt(0);g.reportCompleteFromStart=false }
                        }
                    }
                    "rec" -> {
                        val ms = o.optLong("ms")
                        o.optJSONArray("words")?.let { a ->
                            synchronized(g.slmRecs) {
                                for (i in 0 until a.length()) {
                                    val w = a.getString(i)
                                    if (g.slmRecs.none { it.second == w }) g.slmRecs.add(ms to w)
                                }
                            }
                        }
                    }
                    "ver" -> synchronized(g.slmVerdicts) {
                        g.slmVerdicts.add(o.optLong("ms") to o.optString("v"))
                        while (g.slmVerdicts.size > 6) g.slmVerdicts.removeAt(0)
                    }
                    "cloud" -> {
                        g.slmCloud = o.optJSONArray("words")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
                        g.slmCloudMs = o.optLong("ms")
                        synchronized(g.slmClouds) {
                            g.slmClouds.add(g.slmCloudMs to g.slmCloud)
                            while (g.slmClouds.size > 6) g.slmClouds.removeAt(0)
                        }
                    }
                }
                // 🏁 모둠활동끝 최종요약 (2026-09-04 수신부 구현 — 학생 t:"fin") — 상세 요약칸·🕘 이력에 표시
                "fin" -> {
                    g.finalSummary = o.optString("text")
                    g.finalSummaryMs = o.optLong("ms")
                    // 학생별 한줄 요약 (2026-09-07 확장 필드 — 구버전 학생앱이면 배열 없음 = 빈 채로)
                    synchronized(g.finalStudents) {
                        g.finalStudents.clear()
                        o.optJSONArray("students")?.let { arr ->
                            for (i in 0 until arr.length()) {
                                val st = arr.optJSONObject(i) ?: continue
                                g.finalStudents.add(st.optString("n") to st.optString("s"))
                            }
                        }
                    }
                    val rec = IvRec(g.finalSummaryMs, "모둠활동끝", "FINISH", g.finalSummary.take(120))
                    synchronized(g.interventions) {
                        g.interventions.add(rec)
                        while (g.interventions.size > 200) g.interventions.removeAt(0)
                    }
                }
                // 학생 RED 30초 지속 경보 (2026-08-07) — 개입 이력에 남기고 교사 띵동
                "ding" -> {
                    val rec = IvRec(o.optLong("ms"), "지속경고", "YELLOW", o.optString("why", "RED 30초 지속"))
                    synchronized(g.interventions) {
                        g.interventions.add(rec)
                        while (g.interventions.size > 200) g.interventions.removeAt(0)
                    }
                    main.post { onDing?.invoke(g.groupId) }
                }
                "utt" -> {
                    val u = UttRec(o.optLong("s"), o.optLong("e"), o.optString("sp"), o.optString("text"), o.optInt("ovl") == 1)
                    synchronized(g.utterances) {
                        g.utterances.add(u)
                        while (g.utterances.size > 400) { g.utterances.removeAt(0);g.reportCompleteFromStart=false }
                    }
                    synchronized(g.talkMs) { g.talkMs[u.speaker] = (g.talkMs[u.speaker] ?: 0L) + (u.endMs - u.startMs) }
                    if (u.overlap) g.overlapCount++
                }
            }
            notifyChanged()
        } catch (e: Exception) {
            Log.w(TAG, "메시지 파싱 실패: ${line.take(80)} — $e")
        }
    }
}
