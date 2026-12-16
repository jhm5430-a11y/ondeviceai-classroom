package com.example.ondeviceai_v5

import android.content.Context
import android.util.Log

/**
 * 개입단 허브 — 입력단(MainActivity 파이프라인) ↔ 판단단(RuleEngine) ↔ 출력단(학생 대시보드/TTS) 연결.
 *
 * 개입 사다리 (thresholds intervention_ladder / 최소 개입 원칙):
 *  - 🟡 YELLOW: 교사 대시보드 몫 (아직 미구현) → 여기선 로그만, 학생에겐 안 보임/안 들림
 *  - 🔴 RED   : 학생 TTS 멘트 + 대시보드 말풍선 (AI가 이미 개입했음)
 *  - 격려      : 신호등 불변 긍정 개입 — TTS + 말풍선
 *
 * 싱글턴인 이유: 파이프라인(MainActivity)과 대시보드(StudentDashboardActivity)가
 * 서로 다른 Activity라 세션 상태·엔진·TTS를 프로세스 수준에서 공유해야 함.
 */
object RuleEngineHolder {

    const val TAG = "RuleEngineHolder"

    @Volatile var engine: RuleEngine? = null
        private set
    @Volatile private var tts: TtsSpeaker? = null
    @Volatile private var ttsSuppressUntilMs: Long = 0L
    @Volatile var ttsOutputEnabled: Boolean = true

    // 🔊 교사 지정 미디어 음량 %(t:"vol", 2026-10-13) — 100 = 기존 동작(최대). 세션 시작 설정과
    // TTS/미리듣기 볼륨 가드가 전부 이 값을 목표로 쓴다. 교사 재전송 전까지 세션 재시작에도 유지.
    @Volatile var mediaVolumePct: Int = 100
    fun mediaVolumeTarget(max: Int): Int = (max * mediaVolumePct / 100).coerceIn(0, max)

    /** 교사 음량 신호 적용 — 목표 % 저장 + 즉시 반영. ctx 없으면 저장만(세션 시작 때 반영) */
    fun applyTeacherVolume(pct: Int, ctx: Context? = null) {
        mediaVolumePct = pct.coerceIn(0, 100)
        runCatching {
            val am = (ctx ?: appCtx)?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return@runCatching
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, mediaVolumeTarget(max), 0)
            Log.i(TAG, "🔊 교사 음량 ${mediaVolumePct}% 적용 — ${mediaVolumeTarget(max)}/$max")
        }
    }

    // 🎛 학생측 AI 기능 전체 토글(studentFuncsEnabled)은 2026-09-04 제거 — 9/4 실험에서 학생이
    // 세션 중 임의로 꺼 개입 이력이 유실됨. 기능 on/off는 교사 대시보드 cfg disabledFuncs(개별)로만.
    // (엔진의 studentFuncsOff 필드는 휴면 유지 — 기본 false라 동작 영향 없음)

    /** 🏁 모둠활동 끝 (2026-09-03) — 마지막 단계에서 학생 버튼. 중복 방지 + 최종 요약 전송 상태 */
    @Volatile var groupActivityFinished: Boolean = false
        private set
    /** AI TTS 발화 시작(true)/종료(false) 훅 — 테스트 러너가 시나리오 재생을 pause/resume하는 데 사용 */
    @Volatile var onTtsSpeaking: ((Boolean) -> Unit)? = null

    /** AI TTS 재생·잔향을 학생 STT에서 제외하기 위한 캡처 게이트. */
    fun isTtsAudioSuppressed(): Boolean =
        ttsSuppressUntilMs == Long.MAX_VALUE || android.os.SystemClock.elapsedRealtime() < ttsSuppressUntilMs

    /** 학생 대시보드가 등록/해제 (onResume/onPause) */
    @Volatile var uiListener: RuleEngine.Listener? = null

    /** 대시보드 말풍선에 남는 마지막 AI 멘트 */
    @Volatile var lastAiMessage: String = "안녕하세요! 오늘 토론도 함께 힘내 봐요."
        private set

    /** 대시보드 상단에 표시할 토론 주제(교사 입력, 미입력 시 등록 키워드로 대체) */
    @Volatile var topicTitle: String = ""
    // 교사 등록 수업 맥락 1줄 (2026-09-15) — ❓심의 판사 프롬프트 재료. 기존엔 cfg의 context를 버렸음
    @Volatile var topicContext: String = ""

    /** 마이크 음질(SNR, dB) — MainActivity 캡처 루프가 갱신, 학생 대시보드가 표시. NaN = 아직 측정 전 */
    @Volatile var audioSnrDb: Float = Float.NaN

    @Volatile private var roster: List<String> = emptyList()

    fun currentRoster(): List<String> = roster.toList()

    // ── ✅ 준비 체크 (2026-09-14): 등록→음성확인→학생화면 진입 상태를 교사 t:"ready"로 보고 ──
    // 음성확인 = 세션 시작 후 한 명씩 말해 보고, 전사가 제대로 보이면 학생 본인이 대시보드
    // 패널에서 자기 이름을 직접 탭(수동 확인 — 오인식 화자로 엉뚱한 학생이 체크되는 것 방지)
    private val verifiedSet = LinkedHashSet<String>()
    @Volatile var inStudentDashboard = false
        private set
    /** 음성확인 패널에 보여줄 마지막 전사 (화자, 텍스트) — MainActivity 파이프라인이 갱신 */
    @Volatile var lastCheckUtterance: Pair<String, String>? = null
        private set
    /** 준비 체크 상태 변경 알림 — 학생 대시보드 패널 갱신용 (UI 스레드 아님) */
    @Volatile var onReadyChanged: (() -> Unit)? = null

    fun verifiedNames(): List<String> = synchronized(verifiedSet) { verifiedSet.toList() }

    /** 학생이 확인 버튼/패널에서 자기 이름 탭 — 확인 토글(재탭 시 되돌림) + 교사 보고 (2026-09-15).
     *  세션 시작 후에만 유효 — 전사를 보고 확인하는 절차라 세션 전 탭은 호출측에서 무반응 처리 */
    fun toggleVerified(name: String) {
        if (engine == null) return   // 세션 시작 전 — 방어 (호출측 가드와 이중)
        synchronized(verifiedSet) { if (!verifiedSet.remove(name)) verifiedSet.add(name) }
        sendReadyState()
        onReadyChanged?.invoke()
    }

    /** 파이프라인 전사 1건 — 음성확인 패널 '방금 인식된 말' 표시 재료 (AI TTS 에코 제외는 호출측) */
    fun noteCheckUtterance(speaker: String, text: String) {
        if (text.isBlank()) return
        lastCheckUtterance = speaker to text
        onReadyChanged?.invoke()
    }

    /** 학생 대시보드 화면 진입/이탈 (onResume/onPause) — 체크 ③ '학생 화면으로 넘어감' */
    fun setInDashboard(v: Boolean) {
        if (inStudentDashboard == v) return
        inStudentDashboard = v
        sendReadyState()
    }

    /** Shizuku(adb 권한 위임) 상태 — 0=미실행, 1=실행중·권한 없음, 2=권한 OK.
     *  AiAi 워치독(force-stop)의 전제라 준비 체크 ④로 교사에 보고 (2026-09-15) */
    private fun shizukuState(): Int = runCatching {
        when {
            !rikka.shizuku.Shizuku.pingBinder() -> 0
            rikka.shizuku.Shizuku.checkSelfPermission() ==
                android.content.pm.PackageManager.PERMISSION_GRANTED -> 2
            else -> 1
        }
    }.getOrDefault(0)

    /** 외부 트리거용 상태 재보고 — Shizuku 기동/권한 승인 등은 이벤트가 없어 화면 복귀 시 재확인 */
    fun reportReadyState() = sendReadyState()

    private fun sendReadyState() {
        TeacherLink.sendReady(roster, verifiedNames(), inStudentDashboard, engine != null, shizukuState())
    }

    // 4B 최종요약이 모델 파일 접근에 필요 — startSession에서 applicationContext 보관 (2026-09-07)
    @Volatile private var appCtx: Context? = null

    // ── 교사 대시보드에서 내려온 설정(cfg) — 세션 재시작 시 새 엔진에도 재적용하려고 보관 ──
    @Volatile private var cfgStageMinutes: List<Int>? = null
    @Volatile var cfgSilenceRedSec: Int? = null; private set
    @Volatile var cfgGiniThr: Float? = null; private set
    @Volatile var cfgTopicCut: Float? = null; private set
    @Volatile var cfgGiniWinSec: Int? = null; private set    // 발언독점 분석 창(초)
    @Volatile var cfgTopicWarnMin: Int? = null; private set  // 주제이탈 🟡 연속 분
    @Volatile var cfgTopicRedMin: Int? = null; private set   // 주제이탈 🔴 연속 분
    @Volatile var cfgRelatedKeywords: List<String> = emptyList(); private set   // 연관어 (주제어 대비 0.5 가중)
    // 학생 대시보드 표시 토글 (교사 대시보드에서 켜고 끔 — 2026-08-05 교수님 피드백)
    @Volatile var studentShowTopicFit: Boolean = true; private set
    @Volatile var studentShowTeamState: Boolean = true; private set
    // 🎛 교사가 끈 개입 기능 키 집합 (2026-08-11) — 세션 재시작에도 유지, 새 엔진에 재적용
    @Volatile var cfgDisabledFuncs: Set<String> = emptySet(); private set

    /** cfg(교사 설정) 적용 완료 알림 — 학생 화면이 topic/keyword/임계치 표시를 새로고침하도록 (UI 스레드 아님) */
    @Volatile var onConfigApplied: (() -> Unit)? = null

    /** 현재 수업 모형의 단계 표시 이름(4단계) — 대시보드 dots·현재단계 표기용.
     *  기본 = 토의토론 모형 (2026-09-27 사용자 지시, 공문 make_gongmun.py 확정 4단계).
     *  교사 cfg(stageNames)가 오면 그 모형으로 덮어씀(CPS 등). */
    @Volatile var currentStageNames: List<String> = listOf("토론 주제 확인", "입장 공유", "질문·반박", "최종 입장 정리")
        private set

    /** 저장된 교사 설정을 엔진에 반영 (세션 시작 직후 호출) */
    private fun applyConfigToEngine(e: RuleEngine) {
        cfgStageMinutes?.let { mins -> e.setStageDurations(mins.map { it * 60_000L }) }
        e.ovrSilenceRedSec = cfgSilenceRedSec
        e.ovrGiniThr = cfgGiniThr
        e.ovrTopicCut = cfgTopicCut
        e.ovrGiniWinSec = cfgGiniWinSec
        e.ovrTopicWarnMin = cfgTopicWarnMin
        e.ovrTopicRedMin = cfgTopicRedMin
        e.setRelatedKeywords(cfgRelatedKeywords)
        e.setStageDisplayNames(currentStageNames)   // 모형별 단계 표시 이름
        e.setDisabledFuncs(cfgDisabledFuncs)        // 🎛 교사가 끈 기능 재적용
    }

    /**
     * 교사 대시보드 설정 수신 → 즉시 반영(+ 다음 세션까지 유지).
     * 각 인자는 null이면 미변경. 교사→학생 역채널(TeacherLink.handleReply "cfg")에서 호출.
     */
    fun applyTeacherConfig(
        topic: String?,
        keywords: List<String>?,
        stageMinutes: List<Int>?,
        silenceRedSec: Int?,
        giniThr: Float?,
        topicCut: Float?,
        stageNames: List<String>? = null,
        relatedKeywords: List<String>? = null,
        showTopicFit: Boolean? = null,
        showTeamState: Boolean? = null,
        disabledFuncs: List<String>? = null,
        ttsEnabled: Boolean? = null,
        giniAuto: Boolean = false,
        giniWinSec: Int? = null,
        topicWarnMin: Int? = null,
        topicRedMin: Int? = null,
        slmModel: String? = null,
    ) {
        // 🧠 모둠별 sLM 모델 (2026-09-14) — 다음 세션의 TopicSlm 모델 로드에 반영 ("" = 자동/E2B 기본)
        slmModel?.let { TopicSlm.preferredModel = it.trim().lowercase() }
        topic?.let { topicTitle = it }
        keywords?.let { KeywordFixer.setKeywords(it) }
        relatedKeywords?.let { cfgRelatedKeywords = it; engine?.setRelatedKeywords(it) }
        showTopicFit?.let { studentShowTopicFit = it }
        showTeamState?.let { studentShowTeamState = it }
        // 🎛 기능 개별 on/off + AI TTS 전체 토글 (2026-08-11 교사 대시보드)
        disabledFuncs?.let { cfgDisabledFuncs = it.toSet(); engine?.setDisabledFuncs(cfgDisabledFuncs) }
        ttsEnabled?.let { ttsOutputEnabled = it }
        stageMinutes?.let { cfgStageMinutes = it; engine?.setStageDurations(it.map { m -> m * 60_000L }) }
        stageNames?.takeIf { it.size >= 4 }?.let { currentStageNames = it; engine?.setStageDisplayNames(it) }
        // 임계치: 명시 값이 오면 오버라이드, 계속 유지 (재-null화는 하지 않음 — 부분 설정 허용)
        silenceRedSec?.let { cfgSilenceRedSec = it; engine?.ovrSilenceRedSec = it }
        if (giniAuto) { cfgGiniThr = null; engine?.ovrGiniThr = null }   // A안(8/25): 단계별 기본값 사용 — 고정 오버라이드 해제
        else giniThr?.let { cfgGiniThr = it; engine?.ovrGiniThr = it }
        topicCut?.let { cfgTopicCut = it; engine?.ovrTopicCut = it }
        // 발언독점 분석 창(초) — 기본값(120)과 같은 값이 와도 동작 동일하므로 항상 전송돼도 무해
        giniWinSec?.let { cfgGiniWinSec = it; engine?.ovrGiniWinSec = it }
        // 주제이탈 경고/개입 분 수 (8/25 — 창 조절 폐기, sum90 0겹침 연속 분이 실제 개입 축)
        topicWarnMin?.let { cfgTopicWarnMin = it; engine?.ovrTopicWarnMin = it }
        topicRedMin?.let { cfgTopicRedMin = it; engine?.ovrTopicRedMin = it }
        Log.i(TAG, "교사 설정 반영: topic=${topic ?: "-"}, kw=${keywords?.size ?: "-"}, model=${stageNames?.firstOrNull() ?: "-"}, " +
            "stageMin=${stageMinutes ?: "-"}, silRed=${silenceRedSec ?: "-"}, gini=${giniThr ?: "-"}, topicCut=${topicCut ?: "-"}, " +
            "giniWin=${giniWinSec ?: "-"}, topicMin=${topicWarnMin ?: "-"}/${topicRedMin ?: "-"}, off=${disabledFuncs ?: "-"}, tts=${ttsEnabled ?: "-"}, slm=${slmModel ?: "-"}")
        // 교사 대시보드가 학생별 지표를 같은 키워드/주제로 계산하도록 hello 재전송
        TeacherLink.sendHello(roster, topicTitle.ifBlank { KeywordFixer.keywords().joinToString(" · ") })
        // 학생 화면(초기화면/대시보드)이 주제·키워드·임계치 표시를 갱신하도록 알림
        onConfigApplied?.invoke()
    }

    /** 메인화면 발화 이벤트 로그에 개입 라인을 끼워넣는 싱크 (MainActivity가 설정) */
    @Volatile var eventLogSink: ((String) -> Unit)? = null

    // 개입 시점 CSV (STT CSV와 같은 logs/ 폴더, UTF-8 BOM) — interventions_<session>.csv
    private var ivWriter: java.io.OutputStreamWriter? = null

    // 지표 시계열 CSV — metrics_<session>.csv (5초 간격): timestamp별 주제집중도·학생별
    // 발화비율·구성원별 주제집중도 등 (2026-08-05 사용자: txt/csv 내보내기 + 후일 교사 시각화)
    private var metricsWriter: java.io.OutputStreamWriter? = null
    @Volatile private var metricsRoster: List<String> = emptyList()
    @Volatile private var lastMetricsMs = -10_000L
    @Volatile private var metricsHeaderWritten = false

    // 자원 사용량 CSV — sysmetrics_<session>.csv (10초 간격): 배터리·PSS·가용RAM·CPU·SNR
    // (2026-09-27 실증 계획서 '자원 사용량/소음 환경' 항목 — 기존 metrics CSV 포맷 불변 유지 위해 별도 파일)
    private var sysWriter: java.io.OutputStreamWriter? = null
    @Volatile private var lastSysMs = -10_000L
    @Volatile private var prevCpuTicks = -1L
    @Volatile private var prevCpuWallMs = 0L

    @Synchronized private fun logSysMetrics(ms: Long) {
        val w = sysWriter ?: return
        if (ms - lastSysMs < 10_000L) return
        lastSysMs = ms
        try {
            val ctx = appCtx ?: return
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val battery = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val dmi = android.os.Debug.MemoryInfo()
            android.os.Debug.getMemoryInfo(dmi)          // 자기 프로세스 — 레이트리밋 없음
            val pssMb = dmi.totalPss / 1024f
            val ami = android.app.ActivityManager.MemoryInfo()
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(ami)
            val availMb = ami.availMem / 1048576L
            // 자기 프로세스 CPU% — /proc/self/stat utime+stime 틱 델타 / 벽시계 (멀티코어라 100% 초과 가능)
            var cpuPct = -1f
            runCatching {
                val f = java.io.File("/proc/self/stat").readText().substringAfterLast(") ").split(" ")
                val ticks = f[11].toLong() + f[12].toLong()   // utime, stime (') ' 이후 필드 기준)
                val wall = android.os.SystemClock.elapsedRealtime()
                if (prevCpuTicks >= 0 && wall > prevCpuWallMs) {
                    val hz = android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK).toFloat()
                    cpuPct = (ticks - prevCpuTicks) / hz * 1000f / (wall - prevCpuWallMs) * 100f
                }
                prevCpuTicks = ticks; prevCpuWallMs = wall
            }
            val snr = audioSnrDb
            w.write("$ms,${mmss(ms)},$battery,${"%.1f".format(pssMb)},$availMb," +
                "${if (cpuPct < 0) "" else "%.1f".format(cpuPct)},${if (snr.isNaN()) "" else "%.1f".format(snr)}\n")
            w.flush()
        } catch (e: Exception) { Log.e(TAG, "sysmetrics 기록 실패: $e") }
    }

    /** 개입 CSV에 행만 추가 (이력·UI 미전파) — TTS 종료 시점 등 분석용 마커 */
    @Synchronized private fun logCsvOnly(ms: Long, func: String, level: String, why: String, stage: String) {
        try {
            ivWriter?.apply {
                write("$ms,${mmss(ms)},$func,$level,\"${why.replace("\"", "'")}\",$stage\n")
                flush()
            }
        } catch (e: Exception) { Log.e(TAG, "CSV 마커 기록 실패: $e") }
    }

    @Synchronized private fun logMetrics(s: RuleEngine.Snapshot) {
        val w = metricsWriter ?: return
        if (s.elapsedMs - lastMetricsMs < 5_000L) return
        lastMetricsMs = s.elapsedMs
        // 러너/실수업 모두 화자 등록이 세션 시작 이후라 헤더를 roster 확보 시점에 지연 기록
        // (S9FE 1차 런 실측: 시작 시 roster 빈 상태로 헤더가 빈 컬럼으로 굳음 → 등록 전 행은 스킵)
        if (metricsRoster.isEmpty()) {
            val r = roster
            if (r.isEmpty()) return
            metricsRoster = r.toList()
        }
        try {
            if (!metricsHeaderWritten) {
                val talkH = metricsRoster.joinToString(",") { "talkRatio_$it" }
                val topicH = metricsRoster.joinToString(",") { "topicFocus_$it" }
                w.write("﻿ms,time,stage,overall,topicRatio,gini,silenceSec,$talkH,$topicH\n")
                metricsHeaderWritten = true
            }
            val total = metricsRoster.sumOf { s.talkMs[it] ?: 0L }.coerceAtLeast(1L)
            val talkCols = metricsRoster.joinToString(",") { "%.3f".format((s.talkMs[it] ?: 0L).toFloat() / total) }
            val topicCols = metricsRoster.joinToString(",") { s.speakerTopic[it]?.let { v -> "%.2f".format(v) } ?: "" }
            w.write("${s.elapsedMs},${mmss(s.elapsedMs)},${s.stageName},${s.overall}," +
                "${s.topicRatio?.let { "%.3f".format(it) } ?: ""},${"%.3f".format(s.gini)}," +
                "${"%.1f".format(s.silenceSec)},$talkCols,$topicCols\n")
            w.flush()
        } catch (e: Exception) { Log.e(TAG, "지표 CSV 기록 실패: $e") }
    }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    @Synchronized private fun logIntervention(ms: Long, func: String, level: String, why: String, stage: String) {
        try {
            ivWriter?.apply {
                write("$ms,${mmss(ms)},$func,$level,\"${why.replace("\"", "'")}\",$stage\n")
                flush()
            }
        } catch (e: Exception) { Log.e(TAG, "개입 CSV 기록 실패: $e") }
        LessonOutbox.record(org.json.JSONObject().put("t","iv").put("ms",ms).put("funcKo",func)
            .put("level",level).put("why",why).put("stage",stage))
        HistoryStore.addIntervention(ms, func, level, why)   // 학생 대시보드 🕘 개입 이력 (2026-09-03)
        eventLogSink?.invoke("⚑ [${mmss(ms)}] [$level] $func — $why\n")
    }

    // ── 기능별 RED 멘트 (임의 문안 — 현장 검증 시 교체 대상) ──
    private fun redMessage(iv: RuleEngine.Intervention): String = when (iv.funcKey) {
        "gini_dominance" -> "한 친구가 이야기를 많이 하고 있어요. 아직 말하지 못한 친구의 생각도 들어볼까요?"
        "neglect" -> {
            val n = iv.targetSpeaker
            if (n.isNullOrBlank() || n == "-" || n == "unknown")
                "아직 이야기하지 않은 친구가 있어요. 서로 의견을 물어봐 주세요."
            else "$n 친구의 생각도 궁금해요. $n 친구, 어떻게 생각하나요?"
        }
        "question_prompt" -> "서로에게 궁금한 점을 질문해 볼까요? 질문은 생각을 넓혀 줘요."
        "topic_focus" -> "이야기가 주제에서 조금 벗어난 것 같아요. 우리 토론 주제로 다시 돌아와 볼까요?"
        "silence_mgmt" -> "잠시 조용해졌어요. 방금 나온 아이디어에 대해 찬성 또는 보완 의견을 말해 보세요."
        "volume" -> "목소리가 조금 커졌어요. 서로의 이야기를 잘 들을 수 있게 차분히 말해 볼까요?"
        "overlap" -> "여러 친구가 동시에 말하고 있어요. 한 사람씩 차례대로 이야기해 볼까요?"
        "time_mgmt" -> "토론 단계 시간이 끝났어요. 다음 단계로 넘어가볼까요?"
        else -> "우리 함께 이야기해 볼까요?"
    }

    // ── 단계 시작 안내 (2026-08-24 사용자 지시 — 흐름 제어) ──
    // 근거: "최종) 온디바이 협력학습 모형(토의토론, CPS, 추가모형)수정_260818" — 온디바이스 역할에
    // "[단계 안내] 현재 활동 단계와 단계 전환 시점을 안내" 명시, 공통 원칙 "최소한의 안내" → 1~2문장.
    // 단계 이름은 교사 cfg(stageNames)로 바뀔 수 있어 키워드 매칭 (토의토론·CPS 8단계 + v5 기본 4단계 커버)
    /** 단계별 활동 안내 문구 — TTS 안내와 학생 대시보드 '단계 안내' 팝업(2026-08-25)이 공유 */
    fun stageGuide(name: String): String {
        val n = name.replace(" ", "")
        return when {
            // 토의토론 모형 (문서 Ⅱ-4) — 학생이 이해하기 쉬운 말로 재작성 (2026-09-27 사용자,
            // 260818 모형 문서 취지 유지: 논제·쟁점 / 순서·경청 / 근거 기반 질문·반박 / 최종입장·변화이유)
            n.contains("최종입장") || n.contains("입장정리") ->
                "이야기를 다 나눈 뒤, 나의 마지막 생각(찬성인지 반대인지)과 그렇게 생각한 까닭을 다시 한 번 정리해서 말해 보세요. 처음과 생각이 바뀌었다면 왜 바뀌었는지도 이야기해 주세요."
            n.contains("입장공유") ->
                "정한 순서대로 한 명씩, 내가 찬성인지 반대인지와 그렇게 생각한 까닭을 이야기해 보세요. 친구가 말할 때는 끊지 말고 끝까지 들어 주세요."
            n.contains("질문") && n.contains("반박") ->
                "친구의 생각에서 궁금한 점을 질문하고, 나와 다르게 생각하는 부분은 까닭을 들어 반대 의견을 말해 보세요. '왜 그렇게 생각해?' 하고 서로 물어봐도 좋아요."
            n.contains("주제확인") || n.contains("논제") ->
                "오늘 무엇에 대해 토론하는지, 그리고 찬성과 반대로 어떤 점이 서로 갈리는지 모둠 친구들과 함께 확인해 보세요. 어디까지 이야기할지도 정해 보면 좋아요."
            // CPS 모형 (문서 Ⅲ-4, 2026-09-15 모형 문서 260818 pp.12-14 기준 재작성) + v5 기본 단계명
            n.contains("선정") || n.contains("실행") || n.contains("공유") ->
                "해결안 후보와 판단 근거를 확인하고, 구성원 각자의 판단과 이유를 나눠 보세요. 공통 기준을 바탕으로 협의해서 최종 해결안을 정하고, 선택한 핵심 이유와 실행 방법·절차까지 구체적으로 정리해 보세요."
            n.contains("해결") ->
                "아이디어를 비교·검토할 모둠의 공통 기준을 먼저 정해 보세요. 기준에 따라 장점·제한점·실행 가능성을 비교하고, 그 결과를 바탕으로 아이디어를 수정·보완하거나 결합해서 해결안 후보를 정리해 보세요."
            n.contains("아이디어") ->
                "구체화한 문제를 해결할 아이디어를 자유롭게 많이 이야기해 보세요. 실현 가능성이나 옳고 그름의 판단은 잠시 미뤄 두고, 친구의 아이디어에 새로운 요소를 더하거나 서로 결합해도 좋아요. 나온 아이디어는 빠짐없이 기록해 두세요."
            n.contains("문제") ->
                "문제 상황에 대한 서로의 생각과 관점을 나누고, 핵심 쟁점과 대상·범위·조건을 함께 확인해 보세요. 해결책을 바로 고르기보다, 우리가 해결할 문제를 질문 형태로 구체화하는 게 목표예요."
            else -> "이 단계의 활동 목표를 확인하고 서로의 생각을 나눠 보세요."
        }
    }

    // 단계 활동 설명(stageGuide)은 TTS에서 제거 (2026-09-15 사용자) — 설명은 학생 대시보드
    // ❓ 단계 안내 팝업으로만 제공, TTS는 전환 안내 한 문장만 (수업 흐름 방해 최소화)
    private fun stageIntroMessage(index: Int, name: String, backward: Boolean): String = when {
        backward -> "선생님이 이전 단계로 되돌렸어요. 다시 '$name' 단계예요."
        index == 0 -> "지금부터 '$name' 단계를 시작할게요."
        else -> "이제 '$name' 단계예요."
    }

    @Volatile private var lastAnnouncedStage = -1
    @Volatile private var pendingStageEndMsg = ""   // 단계종료 격려를 안내와 한 발화로 합치기 위한 보류분
    @Volatile private var stageIntroSpeaking = false
    // 시간관리 2분 전 예고 보류분 (2026-09-30 사용자: 개입 멘트가 진행 중이면 끝난 뒤 발화) —
    // RED 말풍선 점유 중 수신 시 보관, handleSustainedRed의 RED 해제 지점에서 발화.
    // 단계가 바뀌거나 0초 개입(time_mgmt)이 발령되면 낡은 예고이므로 폐기
    @Volatile private var pendingTimeWarnMsg = ""

    /** 단계 변경 감지(스냅샷 diff) → 시작 안내 TTS + 안내 동안 침묵감지 정지.
     *  단계종료 격려(at_stage_end)가 직전에 보류돼 있으면 한 발화로 합침 (쿨다운·QUEUE_FLUSH 충돌 방지) */
    private fun maybeAnnounceStage(s: RuleEngine.Snapshot) {
        if (s.stageIndex == lastAnnouncedStage) return
        val backward = lastAnnouncedStage >= 0 && s.stageIndex < lastAnnouncedStage   // 교사 ⏪ 되돌리기
        val name = currentStageNames.getOrNull(s.stageIndex) ?: s.stageName
        val pre = pendingStageEndMsg
        val msg = (if (pre.isBlank()) "" else "$pre ") + stageIntroMessage(s.stageIndex, name, backward)
        // 안내 중 침묵감지 정지 (사용자 지시) — 발화 종료 시 onSpeakingChanged에서 +3s 유예로 재설정
        engine?.holdSilenceUntil(s.elapsedMs + 25_000L)
        val spoke = if (ttsOutputEnabled) tts?.speak(msg, force = true) == true else false
        // ⚠ TTS 미준비(세션 시작 직후 lazy init로 엔진 첫 스냅샷 때 아직 미초기화) → 커밋 안 하고
        //   다음 스냅샷서 재시도. 구버전은 여기서 lastAnnouncedStage를 미리 박아 첫 단계안내 유실됨 (2026-08-26 수정)
        if (!spoke && ttsOutputEnabled) {
            engine?.holdSilenceUntil(s.elapsedMs + 5_000L)
            Log.w(TAG, "단계 안내 TTS 미발화 — 재시도 대기: $msg")
            return
        }
        lastAnnouncedStage = s.stageIndex
        pendingStageEndMsg = ""
        pendingTimeWarnMsg = ""   // 단계가 바뀌면 이전 단계의 2분 전 예고 보류분 폐기 (2026-09-30)
        lastAiMessage = msg
        lastMsgIsRed = false
        stageIntroSpeaking = spoke
        logIntervention(s.elapsedMs, "단계안내", "GUIDE", msg, s.stageName)
    }

    private fun encourageMessage(kind: RuleEngine.EncourageKind): String = when (kind) {
        RuleEngine.EncourageKind.START -> "우리 모둠, 좋은 출발이에요! 서로의 생각을 자유롭게 이야기해 보세요."
        RuleEngine.EncourageKind.STAGE_END -> "이번 단계 활동을 잘 마무리했어요! 다음 단계도 함께 힘내 봐요."
        RuleEngine.EncourageKind.SESSION_END -> "오늘 토론하느라 정말 수고했어요. 서로의 의견을 존중하는 멋진 모둠이었어요!"
    }

    // ── RED 지속 대응 (2026-08-07 사용자 지시) ──
    //  · RED가 이어지는 동안 15초마다 마지막 RED 멘트 재발화 (화면은 overall 기반이라 지속 RED면 계속 붉음)
    //  · 30초 지속 시 1회 학생 띵동 + 교사 대시보드 ding 전송 (에피소드당 1번, RED 해제 시 재무장)
    //  ※ 재발화는 로컬 TTS만 — 교사 개입 이력/횟수를 오염시키지 않음 (iv 재전송 없음)
    @Volatile private var redSinceMs = -1L
    @Volatile private var lastRedTtsMs = 0L
    @Volatile private var lastRedMessage = ""
    @Volatile private var redDingSent = false
    @Volatile private var redRepeatDone = false      // 비주제 RED 15초 재발화 1회 소진 (2026-08-26)
    @Volatile private var lastRedIsTopic = false     // 마지막 RED가 주제이탈이면 홀더 15초 재발화 제외(엔진이 창당 재발화)
    @Volatile private var lastMsgIsRed = false       // 말풍선이 RED 멘트 점유 중 — 해제 시 격려 멘트로 교체 (2026-09-29)
    private const val RED_TTS_REPEAT_MS = 15_000L
    private const val RED_DING_AFTER_MS = 30_000L
    // 주제관리 학생 출력 쿨다운 (2026-09-29 사용자): sum90 창 구조상(3창 중 2창 이탈이면 🔴 유지)
    // 개입 직후 주제로 복귀해도 다음 창(~45s)이 또 발령되는 게 정상 동작 — 판정·교사 빨간불·이력은
    // 그대로 두고, 학생 대면 TTS·말풍선 멘트만 마지막 학생 출력 후 120s에 1번으로 제한
    private const val TOPIC_STUDENT_GAP_MS = 120_000L
    @Volatile private var lastTopicStudentOutMs = -TOPIC_STUDENT_GAP_MS

    /** 시간관리 2분 전 예고 발화 — 일반 멘트: 빨간화면·교사 전송·개입 이력 없음, CSV엔 INFO 마커만 (2026-09-30) */
    private fun speakTimeWarn(msg: String) {
        lastAiMessage = msg
        lastMsgIsRed = false
        if (ttsOutputEnabled) tts?.speak(msg)
        val ms = if (sessionStartRealtime == 0L) 0L
                 else android.os.SystemClock.elapsedRealtime() - sessionStartRealtime
        logCsvOnly(ms, "시간안내", "INFO", msg, lastSnapshot?.stageName ?: "")
        Log.i(TAG, "[시간안내] $msg")
    }

    private fun handleSustainedRed(s: RuleEngine.Snapshot) {
        // 학생 대면 RED 판정에서 소외구성원 제외 (교사 전용 — 위 onIntervention과 동일 사유)
        val studentOverall = s.levels.filterKeys { it != "neglect" }.values.maxOrNull() ?: 0
        if (studentOverall >= 2) {
            if (redSinceMs < 0) redSinceMs = s.elapsedMs
            val dur = s.elapsedMs - redSinceMs
            if (dur >= RED_DING_AFTER_MS && !redDingSent) {
                redDingSent = true
                val reds = s.levels.filterKeys { it != "neglect" }.filterValues { it >= 2 }.keys
                    .joinToString("·") { RuleEngine.FN_KO[it] ?: it }
                tts?.ding()
                TeacherLink.sendDing(s.elapsedMs, "RED ${dur / 1000}초 지속" + if (reds.isBlank()) "" else " ($reds)")
                Log.i(TAG, "RED ${dur / 1000}s 지속 — 띵동 + 교사 ding")
            }
            // 15초 재발화 = 비주제 RED만, 에피소드당 1회 (초회 개입 + 이 1회 = 총 2회).
            // 주제이탈은 sum90 0겹침 창마다 엔진이 재발화하므로 여기서 제외 (2026-08-26 사용자)
            if (!lastRedIsTopic && !redRepeatDone && lastRedMessage.isNotBlank()
                && s.elapsedMs - lastRedTtsMs >= RED_TTS_REPEAT_MS) {
                redRepeatDone = true
                lastRedTtsMs = s.elapsedMs
                if (ttsOutputEnabled) tts?.speak(lastRedMessage)
            }
        } else {
            // RED 해제 → 말풍선에 남은 개입 멘트를 격려 멘트로 교체 (2026-09-29 사용자: 빨강이
            // 사라진 뒤에도 이전 개입 말이 남아 있음). 격려·단계안내가 이미 차지했으면 유지
            if (redSinceMs >= 0 && lastMsgIsRed) {
                lastAiMessage = "잘 해결됐어요! 오늘 토론도 함께 힘내 봐요."
                lastMsgIsRed = false
            }
            // 보류된 2분 전 예고 — 개입(RED)이 끝난 뒤 발화 (2026-09-30 사용자 지시)
            val pw = pendingTimeWarnMsg
            if (pw.isNotBlank()) { pendingTimeWarnMsg = ""; speakTimeWarn(pw) }
            redSinceMs = -1L
            redDingSent = false
            redRepeatDone = false
        }
    }

    /** STT 스톨 워치독 리셋 발생 (GoogleSttHelper 스레드) — 교사 진동알림 + 개입 판정 홀드 (2026-08-26 사용자) */
    fun onSttStall() {
        val ms = if (sessionStartRealtime == 0L) 0L
                 else android.os.SystemClock.elapsedRealtime() - sessionStartRealtime
        engine?.holdSttJudgment()                             // 참여·주제·질문·소외 판정 홀드(복구 유예)
        TeacherLink.sendDing(ms, "STT 재시작 (무응답 감지)")   // 교사 150Hz 진동알림 (ding 경로 재사용)
        eventLogSink?.invoke("🔄 STT 스톨 리셋 — 개입 홀드 + 교사 알림\n")
        Log.i(TAG, "STT 스톨 → 개입 홀드 + 교사 ding")
    }

    // 중첩 🔴 sLM 확증게이트(runOverlapGate)는 2026-08-25 제거 — [[pyannote-overlap-detection]].
    // 중첩은 RuleEngine에서 교사 🟡로 캡됨(학생 개입 없음).

    @Volatile private var lastSnapshot: RuleEngine.Snapshot? = null   // 수동 개입 시각·단계 참조용

    /** 교사 수동 개입 (2026-08-17) — 교사 상세 화면 📢 버튼 → t:"miv" 수신.
     *  자동 개입과 동일한 출력 경로(TTS·학생 화면·CSV·교사 이력)를 타되,
     *  룰엔진 내부 상태·RED 지속 타이머는 건드리지 않는 1회성 발화 */
    fun manualIntervention(funcKey: String) {
        val s = lastSnapshot
        val iv = RuleEngine.Intervention(
            funcKey = funcKey,
            funcKo = (RuleEngine.FN_KO[funcKey] ?: funcKey) + "(교사)",
            level = 2,
            why = "교사 수동 개입",
            atMs = s?.elapsedMs ?: 0L,
            stage = s?.stageName ?: "",
        )
        val msg = redMessage(iv)
        lastAiMessage = msg
        lastMsgIsRed = true
        if (ttsOutputEnabled) tts?.speak(msg)   // 교사 수동 개입은 학생 🎛 기능 off와 무관하게 통과
        Log.i(TAG, "[수동] ${iv.funcKo} — ${iv.why}")
        logIntervention(iv.atMs, iv.funcKo, "RED", iv.why, iv.stage)
        TeacherLink.sendIntervention(iv)   // 교사 개입 이력에 '주제관리(교사)'로 기록됨
        uiListener?.onIntervention(iv)
    }

    /** 🔊 목소리 선택 저장 시 세션 중인 TTS에도 즉시 반영 (2026-08-25, MainActivity 다이얼로그) */
    fun applyTtsVoice(name: String) {
        tts?.applyVoiceByName(name)
    }

    fun setDeliveryStatus(text: String) { if(groupActivityFinished)lastAiMessage=text }

    // 🏁 최종요약 전 파이프라인 정지 훅 (2026-09-07) — MainActivity가 등록.
    // 마이크 캡처·STT·임베더·sLM 창 타이머를 내려 4B 로드용 RAM/GPU 확보 (사용자: "STT고 임베딩이고 다 꺼버리고")
    @Volatile var quiesceSink: ((() -> Unit) -> Unit)? = null

    // ── 🏁 모둠활동 끝 (2026-09-03, 2026-09-07 v2 = 4B 전환) — 마지막 단계에서 학생이 버튼 누름 ──
    //  ① 엔진 정지 ② 캡처·추론 큐 배수 ③ 전체 디스크 기록 마감 ④ 교사에 전송
    //  최종 요약·학생별 요약·보고서는 교사 태블릿에서 생성한다.
    fun finishGroupActivity() {
        if (groupActivityFinished) return
        groupActivityFinished = true
        LessonOutbox.markEnding()
        val ms = if (sessionStartRealtime == 0L) 0L
                 else android.os.SystemClock.elapsedRealtime() - sessionStartRealtime
        val stage = lastSnapshot?.stageName ?: ""
        Log.i(TAG, "🏁 모둠활동 끝 — 마지막 발화 마감 후 교사 태블릿에 전체 자료 전달")
        logIntervention(ms, "모둠활동끝", "FINISH", "학생 종료 버튼", stage)
        lastAiMessage = "모둠활동이 끝났어요! 토론 내용을 정리해서 선생님께 보내는 중이에요."
        lastMsgIsRed = false
        engine?.stop(sessionEnd = true)   // 세션 종료 격려 (설정 시) + tick 정지 → 추가 개입 없음
        val finish: () -> Unit = {
            try {
                stopSession()
                LessonOutbox.seal(ms)
                eventLogSink?.invoke("🏁 전체 수업 자료 마감 — 교사 태블릿에서 분석합니다.\n")
            } catch(e: Exception) {
                lastAiMessage="자료 마감에 실패했어요. 학생 태블릿의 원본은 보관되어 있습니다."
                Log.e(TAG,"수업 자료 마감 실패",e)
            }
        }
        val quiesce=quiesceSink
        if(quiesce!=null) quiesce(finish)
        else { lastAiMessage="녹음 화면을 열어 자료 마감을 다시 시도해 주세요.";groupActivityFinished=false }
    }

    /** sLM 부재/실패 시 최종 요약 폴백 — 세션 통계 + 세션 전체에서 고르게 뽑은 sum90 요약.
     *  (구: 최근 3개만 — 후반 화제만 남아 '수업 전체 요약'이 아니었음, 2026-09-07 사용자 지적) */
    private fun fallbackFinalSummary(): String {
        val utts = HistoryStore.utterances()
        val bySpk = utts.groupingBy { it.speaker }.eachCount()
            .entries.sortedByDescending { it.value }
        val ivCount = HistoryStore.interventions().count { it.level == "RED" || it.level == "YELLOW" }
        val all = HistoryStore.summaries()
        val picks = if (all.size <= 4) all
                    else listOf(all[0], all[all.size / 3], all[all.size * 2 / 3], all.last())
        val flow = picks.joinToString(" → ") { it.text }
        return "총 발화 ${utts.size}회, 참여 ${bySpk.size}명" +
            (if (bySpk.isEmpty()) "" else "(${bySpk.joinToString(", ") { "${it.key} ${it.value}회" }})") +
            ", AI 감지 ${ivCount}회." + if (flow.isBlank()) "" else " 토론 흐름(초반→후반): $flow"
    }

    /** 교사 ⏪ 이전 단계 되돌리기 (2026-08-25, t:"stageback" — TeacherLink 수신 스레드).
     *  단계 후퇴 후 다음 스냅샷에서 maybeAnnounceStage가 후퇴 안내를 자동 발화 */
    fun remoteStageBack() {
        val e = engine ?: run { Log.w(TAG, "단계 되돌리기 수신 — 세션 없음, 무시"); return }
        e.regressStage()
        Log.i(TAG, "[교사] 이전 단계 되돌리기")
    }

    // 엔진 콜백(tick 스레드) → TTS + 대시보드 전달
    private val internalListener = object : RuleEngine.Listener {
        override fun onSnapshot(s: RuleEngine.Snapshot) {
            lastSnapshot = s
            maybeAnnounceStage(s)         // 단계 시작 안내 (변경 감지 시 1회, 2026-08-24)
            uiListener?.onSnapshot(s)
            TeacherLink.sendSnapshot(s)   // 교사 대시보드 (미연결 시 무시)
            logMetrics(s)                 // 지표 시계열 CSV (5s 간격)
            logSysMetrics(s.elapsedMs)    // 자원 사용량 CSV (10s 간격 — 배터리·PSS·CPU·SNR)
            handleSustainedRed(s)         // RED 지속: 15s TTS 반복 + 30s 띵동/교사 알림
        }

        override fun onIntervention(iv: RuleEngine.Intervention) {
            // 0초 종료 개입이 뜨면 같은 단계의 "2분 남았습니다" 보류분은 낡은 정보 — 폐기 (2026-09-30)
            if (iv.funcKey == "time_mgmt") pendingTimeWarnMsg = ""
            // 주제관리 학생 출력 쿨다운 판정 (2026-09-29 사용자: 45s 창 주기로 연속 2회 멘트 방지) —
            // 억제 대상은 학생 TTS·말풍선뿐, 교사 전송·개입 CSV·빨간불은 아래에서 그대로 나감
            val topicStudentMuted = iv.funcKey == "topic_focus" && iv.level >= 2 &&
                iv.atMs - lastTopicStudentOutMs < TOPIC_STUDENT_GAP_MS
            // 단계 캡 도달 muted RED (2026-09-29 사용자): 상황에 맞는 멘트를 학생 말풍선에만 갱신.
            // TTS·교사 전송·개입 CSV·15초 재발화 전부 침묵 — 캡 이전과 동일하게 이력 오염 없음
            if (iv.muted) {
                if (iv.level >= 2 && iv.funcKey != "neglect" && !topicStudentMuted) {
                    if (iv.funcKey == "topic_focus") lastTopicStudentOutMs = iv.atMs
                    lastAiMessage = redMessage(iv)
                    lastMsgIsRed = true
                    lastRedMessage = ""   // 직전 멘트 15초 재발화가 캡 침묵을 뚫지 않게 무장 해제
                    uiListener?.onIntervention(iv)
                }
                Log.i(TAG, "[RED·muted] ${iv.funcKo} (${iv.stage}) — ${iv.why} (단계 캡 도달, 화면 멘트만)")
                return
            }
            // 소외구성원은 교사 전용 (2026-08-24 사용자: 모둠 태블릿에 소외 학생 노출 = 낙인)
            // — 학생 TTS·화면 개입 억제, 교사 대시보드 🟡/🔴·로그는 유지
            // (🎛 기능 off는 엔진 levels 0 치환으로 원천 차단 — 여기 별도 가드 불필요, 2026-09-04)
            if (iv.level >= 2 && iv.funcKey != "neglect" && !topicStudentMuted) {
                if (iv.funcKey == "topic_focus") lastTopicStudentOutMs = iv.atMs
                val msg = redMessage(iv)
                lastAiMessage = msg
                lastMsgIsRed = true
                lastRedMessage = msg
                lastRedTtsMs = iv.atMs
                lastRedIsTopic = iv.funcKey == "topic_focus"   // 주제는 창당 재발화(엔진) — 홀더 15초 재발화 제외
                redRepeatDone = false                          // 새 RED 개입 → 15초 재발화 1회 재무장(비주제)
                if (ttsOutputEnabled) tts?.speak(msg)
            }
            Log.i(TAG, "[${RuleEngine.LV_TAG[iv.level]}] ${iv.funcKo} (${iv.stage}) — ${iv.why}" +
                if (topicStudentMuted) " (학생 출력 쿨다운 — TTS·멘트 억제)" else "")
            logIntervention(iv.atMs, iv.funcKo, RuleEngine.LV_TAG[iv.level], iv.why, iv.stage)
            TeacherLink.sendIntervention(iv)   // 🟡은 교사 대시보드가 유일한 소비처
            if (!topicStudentMuted) uiListener?.onIntervention(iv)
        }

        override fun onTimeWarn() {
            val msg = "단계 종료 2분 남았습니다."
            // 개입(RED) 멘트가 말풍선·TTS 점유 중이면 보류 — RED 해제 시 handleSustainedRed에서 발화
            if (lastMsgIsRed) { pendingTimeWarnMsg = msg; return }
            speakTimeWarn(msg)
        }

        override fun onEncourage(kind: RuleEngine.EncourageKind) {
            val msg = encourageMessage(kind)
            lastAiMessage = msg
            lastMsgIsRed = false
            // 단계종료 격려는 직후 단계 시작 안내(≤1s 뒤 스냅샷)와 한 발화로 합침 —
            // 따로 쏘면 8s 쿨다운에 안내가 잘리거나 QUEUE_FLUSH로 격려가 끊김 (2026-08-24)
            if (kind == RuleEngine.EncourageKind.STAGE_END) pendingStageEndMsg = msg
            else if (ttsOutputEnabled) tts?.speak(msg)
            Log.i(TAG, "[격려] $msg")
            // 세션 경과 ms 기록 (구: 0 고정 → 단계전환·종료 격려 시각을 알 수 없었음)
            val ms = if (sessionStartRealtime == 0L) 0L
                     else android.os.SystemClock.elapsedRealtime() - sessionStartRealtime
            logIntervention(ms, "격려", "ENCOURAGE", msg, "")
            TeacherLink.sendEncourage(msg)
            uiListener?.onEncourage(kind)
        }
    }

    // 격려 로그 시각용 세션 시작 시점 (RuleEngine.nowMs는 private이라 홀더가 자체 유지)
    @Volatile private var sessionStartRealtime = 0L

    /** 세션 시작 시 MainActivity가 호출. thresholds_full.json은 assets에서 로드 */
    fun startSession(
        context: Context, roster: List<String>, sessionId: String = "", silentReplay: Boolean = false
    ) {
        appCtx = context.applicationContext
        sessionStartRealtime = android.os.SystemClock.elapsedRealtime()
        // 🔊 미디어 볼륨 자동 100% (2026-09-27 60% → 9/28 80% → 9/29 100% 사용자 상향): 볼륨 꺼진 채
        // 수업 시작 → 개입 TTS 통무음 (구 9/7 가드 "30% 미만→70%"로도 재발). 세션 시작 시 무조건 최대로 설정.
        // ⚠ USB 마이크가 출력 라우팅까지 점유 중이면 이 호출이 USB 볼륨을 바꿀 수 있어,
        // TtsSpeaker.playSynth가 내장 스피커 재생 시작 직후 100% 미만 상향 가드를 한 번 더 건다
        if (!silentReplay) runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            val target = mediaVolumeTarget(max)   // 교사 t:"vol" 지정 % (기본 100, 2026-10-13)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
            Log.i(TAG, "🔊 미디어 볼륨 ${mediaVolumePct}% 설정 — $target/$max")
        }
        // ▶ 수업 시작 = 모든 개입 활성으로 리셋 (2026-09-27 사용자): 이전 세션·교사 cfg로 꺼진
        // 기능/TTS가 남아 무개입으로 시작하는 사고 방지. 기능을 끄려면 시작 후 교사 cfg 재전송
        cfgDisabledFuncs = emptySet()
        // The test runner reads PCM from a file. Muting must survive session initialization.
        ttsOutputEnabled = !silentReplay
        this.roster = roster.toList()
        synchronized(verifiedSet) { verifiedSet.clear() }   // ✅ 음성확인은 세션마다 다시 (준비 체크)
        lastCheckUtterance = null
        redSinceMs = -1L; redDingSent = false; lastRedMessage = ""; lastRedTtsMs = 0L   // RED 지속 상태 초기화
        lastTopicStudentOutMs = -TOPIC_STUDENT_GAP_MS   // 주제 학생 출력 쿨다운 리셋 (atMs가 세션 기준이라 필수)
        lastMsgIsRed = false
        lastAnnouncedStage = -1; pendingStageEndMsg = ""; stageIntroSpeaking = false    // 단계 안내 상태 초기화
        pendingTimeWarnMsg = ""                                                         // 시간관리 예고 보류분 초기화 (2026-09-30)
        groupActivityFinished = false                                                   // 🏁 모둠활동끝 재무장 (2026-09-03)
        HistoryStore.clear()                                                            // 🕘 카드별 이력 초기화
        if (tts == null) tts = TtsSpeaker(context).also { t ->
            // AI 음성 마이크 재유입 구간을 판단단에 전달 (질문유도 등 오염 차단)
            t.onSpeakingChanged = { active ->
                ttsSuppressUntilMs = if (active) Long.MAX_VALUE
                    else android.os.SystemClock.elapsedRealtime() + 400L
                engine?.onTtsSpeaking(active)
                // 모든 AI TTS(단계 안내 + 개입 멘트·격려 등) 동안 침묵초 홀드 — 발화 중엔 25s
                // 상한을 걸고(콜백 유실 시 자동 해제 안전장치), 종료 시 "끝 +3s 유예"로 조인다.
                // AI 음성은 마이크 재유입돼도 speaker="AI"라 침묵시계를 못 리셋하므로, 홀드가 없으면
                // 개입 TTS가 나가는 동안에도 침묵초가 계속 흐른다 (2026-09-09 사용자: 개입 TTS도 침묵초 0).
                val ms = if (sessionStartRealtime == 0L) 0L
                         else android.os.SystemClock.elapsedRealtime() - sessionStartRealtime
                if (active) {
                    engine?.holdSilenceUntil(ms + 25_000L)
                } else {
                    stageIntroSpeaking = false
                    engine?.holdSilenceUntil(ms + 3_000L, tighten = true)   // 발화 끝 +유예로 조임 (연장 전용 예외)
                    // 개입 후 대화 재개 시간 산출 재료 (2026-09-27 실증 계획서) — TTS 실제 종료
                    // 시점을 개입 CSV에 마커로 기록 (다음 발화 startMs와의 차 = 재개 시간)
                    logCsvOnly(ms, "TTS종료", "INFO", "", lastSnapshot?.stageName ?: "")
                }
                onTtsSpeaking?.invoke(active)   // 테스트 러너: 시나리오 pause/resume
            }
        }
        engine?.stop(sessionEnd = false)
        // 개입 시점 CSV (Excel 호환 UTF-8 BOM)
        try {
            runCatching { ivWriter?.close() }
            val dir = context.getExternalFilesDir("logs") ?: context.filesDir
            if (!dir.exists()) dir.mkdirs()
            val f = java.io.File(dir, "interventions_${sessionId.ifBlank { "session" }}.csv")
            ivWriter = java.io.OutputStreamWriter(java.io.FileOutputStream(f), Charsets.UTF_8).apply {
                write("﻿ms,time,func,level,why,stage\n"); flush()
            }
        } catch (e: Exception) { Log.e(TAG, "개입 CSV 생성 실패: $e"); ivWriter = null }
        // 지표 시계열 CSV — 헤더는 화자 등록 완료 후 logMetrics가 지연 기록 (컬럼=roster 순서)
        try {
            runCatching { metricsWriter?.close() }
            metricsRoster = emptyList()
            metricsHeaderWritten = false
            lastMetricsMs = -10_000L
            val dir = context.getExternalFilesDir("logs") ?: context.filesDir
            val f = java.io.File(dir, "metrics_${sessionId.ifBlank { "session" }}.csv")
            metricsWriter = java.io.OutputStreamWriter(java.io.FileOutputStream(f), Charsets.UTF_8)
        } catch (e: Exception) { Log.e(TAG, "지표 CSV 생성 실패: $e"); metricsWriter = null }
        // 자원 사용량 CSV (2026-09-27 실증 계획서 — 배터리·피크RAM·CPU·소음SNR 세션 단위 자동 기록)
        try {
            runCatching { sysWriter?.close() }
            lastSysMs = -10_000L; prevCpuTicks = -1L
            val dir = context.getExternalFilesDir("logs") ?: context.filesDir
            val f = java.io.File(dir, "sysmetrics_${sessionId.ifBlank { "session" }}.csv")
            sysWriter = java.io.OutputStreamWriter(java.io.FileOutputStream(f), Charsets.UTF_8).apply {
                write("﻿ms,time,battery_pct,pss_mb,avail_ram_mb,cpu_pct,snr_db\n"); flush()
            }
        } catch (e: Exception) { Log.e(TAG, "sysmetrics CSV 생성 실패: $e"); sysWriter = null }
        try {
            val cfgJson = context.assets.open("thresholds_full.json").bufferedReader().use { it.readText() }
            val e = RuleEngine(cfgJson)
            e.setRoster(roster)
            applyConfigToEngine(e)   // 교사 설정(단계별 시간·임계치)을 새 엔진에 재적용
            // ❓ 주제 심의 판사 연결 (2026-09-05) — 임베딩 이탈 → sLM 기각 후에만 🟡. 결과는 개입 CSV에 남김
            e.topicJudgeHook = { cb ->
                TopicSlm.judgeRelevance { rel ->
                    val ms = if (sessionStartRealtime == 0L) 0L
                             else android.os.SystemClock.elapsedRealtime() - sessionStartRealtime
                    val tag = when (rel) { true -> "구제(관련)"; false -> "기각(무관)"; null -> "판정불가→기각" }
                    logIntervention(ms, "주제심의", "JUDGE", tag, lastSnapshot?.stageName ?: "")
                    cb(rel)
                }
            }
            e.listener = internalListener
            engine = e
            e.start()
        } catch (ex: Exception) {
            Log.e(TAG, "규칙엔진 시작 실패", ex)
            engine = null
        }
        sendReadyState()          // ✅ 세션 시작 보고 (체크 ② 음성확인 단계 진입)
        onReadyChanged?.invoke()
    }

    /** 세션 종료 — 종료 격려 발화 후 엔진 해제 */
    fun stopSession() {
        engine?.stop(sessionEnd = true)
        engine = null
        runCatching { ivWriter?.close() }
        ivWriter = null
        runCatching { metricsWriter?.close() }
        metricsWriter = null
        runCatching { sysWriter?.close() }
        sysWriter = null
        sendReadyState()          // ✅ 세션 종료 보고
        onReadyChanged?.invoke()
    }

    /** 화자 등록/변경 시 roster 갱신 */
    fun updateRoster(names: List<String>) {
        roster = names.toList()
        synchronized(verifiedSet) { verifiedSet.retainAll(names.toSet()) }   // 이름 변경 시 확인 상태 정리
        engine?.setRoster(names)
        TeacherLink.sendHello(names, topicTitle.ifBlank { KeywordFixer.keywords().joinToString(" · ") })
        sendReadyState()          // ✅ 등록 명단 갱신 보고 (체크 ①)
        onReadyChanged?.invoke()
    }

    /** 앱 종료(MainActivity.onDestroy) — TTS까지 정리 */
    fun shutdown() {
        ttsOutputEnabled = true
        ttsSuppressUntilMs = 0L
        engine?.stop(sessionEnd = false)
        engine = null
        runCatching { ivWriter?.close() }
        ivWriter = null
        runCatching { metricsWriter?.close() }
        metricsWriter = null
        eventLogSink = null
        tts?.release()
        tts = null
        uiListener = null
    }
}
