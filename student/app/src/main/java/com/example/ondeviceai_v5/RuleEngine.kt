package com.example.ondeviceai_v5

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * 판단단 규칙엔진 — rule_engine/rule_engine_full.py 의 Kotlin 실시간 이식.
 * 코어 4기능(발언독점 Gini·소외구성원·질문유도·주제관리) + 음성계열(침묵관리·발화볼륨) + 격려.
 *
 * 중첩발화(overlap) 규칙: 입력단 임베딩 동시상승 감지(UtteranceEvent.overlapMs)를 받아
 * PoC 기준(3s 🟡 / 5s 🔴) 적용. 구 F0 이중검출은 FP 과다로 폐기(실측 2026-07-02).
 *
 * 임계치: assets/thresholds_full.json (Python PoC와 동일 파일, 단일 출처).
 * PoC는 30초 구간 배치 계산이지만 실시간판은 1초 tick + 롤링 윈도우로 동일 산술 수행.
 * 침묵·볼륨은 대본 주석(PAUSE/LOUD) 대신 캡처 스레드의 프레임 RMS를 직접 사용:
 *  - 침묵 = 마지막 음성 프레임 이후 경과(초)
 *  - 볼륨 = 발화 RMS의 EMA(모둠 평균 근사) 대비 +10dB(×3.16) 초과가 loud_sec 연속
 *
 * 스레딩: onAudioFrame(캡처 스레드) / onUtterance(eventExecutor) / tick(전용 스케줄러) /
 * advanceStage(UI 스레드) — 상태는 각 락으로 보호, ONNX 무관(순수 산술)이라 §5-2 해당 없음.
 */
class RuleEngine(cfgJson: String) {

    companion object {
        const val TAG = "RuleEngine"
        val LV_TAG = arrayOf("GREEN", "YELLOW", "RED")
        private const val TICK_MS = 1000L
        // 발언독점 v3 (2026-09-07 사용자 지시): 세션 시작 이후 전체 누적 발화시간 점유율 방식.
        // 구 v2(단계 시작 이후 누적, 9/3)는 단계 전환·⏪되돌리기마다 리셋 → 워밍업 60s 만료 직후
        // 표본 12~16건으로 🔴 점화 (9/7 실측: 🔴 5회 중 4회가 단계 경과 60~76s 시점, exp_260907 REPORT).
        // (4인 균등 = 0.25 기준) 임계 0.50/0.60 (2026-09-28 사용자 지시 — 구 0.40/0.50은
        // 9/4 백테스트 값, exp_260904 REPORT what-if)
        private const val MONO_WARN_SHARE = 0.50f
        private const val MONO_RED_SHARE = 0.60f
        private const val MONO_RED_MARGIN = 0.10f    // 교사 오버라이드 시 red = warn + margin
        // 초반 5분은 발언 분포가 안 퍼진 구간이라 독점·소외 판정 억제 (2026-09-07 사용자 지시,
        // 9/7 실측: 1:00에 발화 12건으로 65% 🔴 — 세션·예비런 양쪽 재현)
        private const val MONO_WARMUP_MS = 300_000L
        // 발언독점 지속 재발령 주기 (2026-10-14 사용자, 같은 날 2→3분 조정: "텀은 3분 정도" —
        // 에지 1회 래치로는 독점이 계속돼도 아무도 모름, 실측 모둠 유실)
        private const val MONO_REFIRE_MS = 180_000L
        // 침묵감지 v2 (2026-09-04 사용자): 화자분리 점수 게이트 통과 발화만 침묵 시계 리셋 —
        // 저점수(~0.2) 발화는 옆모둠 유입일 수 있어 침묵 판정 타이밍을 오염시킴 [[cross-group-leak-defense]].
        // 0.5→0.25 하향 (2026-09-04 사용자 확정): 태블릿 마이크는 우리 모둠 발화도 68~73%가 0.5 미달
        // → 침묵 오탐 폭증 (9/4 백테스트: 게이트 0.5 🔴 21건 vs 0.25 🔴 7건, exp_260904 REPORT)
        // ★CAM++판 (2026-10-06): CAM++ best-match 중앙 0.462(base 0.278의 ×1.66) → 같은 통과율(~62%)
        // 유지 위해 0.25×1.66≈0.42. base에서 0.25가 거르던 옆모둠 저점수를 동일 분위로 거름
        private const val SIL_SPK_SCORE = 0.42f
        // 볼륨: +10dB(진폭 ×3.16) 초과를 '큰 목소리'로 판정 (착수보고 원안 dB 기준의 RMS 근사)
        private const val LOUD_FACTOR = 3.16f
        private const val LOUD_MERGE_GAP_MS = 2000L      // PoC _loud_stretches max_gap_ms
        private const val LOUD_LOOKBACK_MS = 30_000L     // PoC 30초 관찰창
        private const val EMA_ALPHA = 0.005f             // 발화 RMS 장기 평균 (~6s 시간상수)
        private const val EMA_WARMUP_FRAMES = 100        // 기준선 안정 전 loud 판정 보류 (~3s 발화)
        private const val TIME_WARN_MS = 120_000L        // 시간관리 단계 종료 예고 경계 (2026-09-30)
        // PoC rule_engine.py 와 동일 정규식 (파리티 유지)
        private val TOKEN_RE = Regex("[가-힣]{2,}|[A-Za-z]{2,}")
        private val Q_ENDINGS = Regex("(까요?|나요?|니|냐|냐고|는지|ㄹ까|을까|ㄹ래|을래|래요|디|디요|나|남|을지|는가|런가|던가)[?\\s]*$")
        private val Q_WORDS = Regex("(왜|뭐|무슨|무엇|어떻게|어떤|어디|누가|누구|언제|얼마|몇|어느)")

        val FN_KO = mapOf(
            "gini_dominance" to "발언독점", "neglect" to "소외구성원",
            "question_prompt" to "질문유도", "topic_focus" to "주제이탈",
            "silence_mgmt" to "침묵관리", "volume" to "발화볼륨",
            "overlap" to "중첩발화", "time_mgmt" to "시간관리",
        )

        // 8/24 완화: STT 절단이 어미를 먹어 '문장 끝' 매칭이 실토론 회수 1%로 붕괴(8/21 실측)
        // → 어미 위치무관 + 의문사 단독 허용. 재전사 텍스트 기준 질문 있던 분 90% 감지.
        // FP는 "질문 있음" 방향(개입 억제)이라 무해 — 대신 질문 가뭄 정탐은 약함(사용자 인지)
        private val Q_ANY = Regex("(까요?|나요?|냐고|는지|을까|을래|잖아요|는가요|어떡|어때|되나요|인가요|을까요)")

        fun isQuestion(text: String): Boolean {
            val t = text.trim().trimEnd(')', '】', '」', '』')
            if ("?" in t) return true
            if (Q_ANY.containsMatchIn(t)) return true
            return Q_WORDS.containsMatchIn(t)
        }

        fun tokens(text: String): List<String> = TOKEN_RE.findAll(text).map { it.value }.toList()

        /** PoC gini()와 동일 공식 */
        fun gini(values: List<Long>): Float {
            val xs = values.filter { it >= 0 }.sorted()
            val n = xs.size
            val s = xs.sum()
            if (n == 0 || s == 0L) return 0f
            var cum = 0.0
            xs.forEachIndexed { i, x -> cum += (i + 1) * x.toDouble() }
            return ((2 * cum) / (n.toDouble() * s) - (n + 1.0) / n).toFloat()
        }
    }

    enum class EncourageKind { START, STAGE_END, SESSION_END }

    data class Intervention(
        val funcKey: String,     // gini_dominance / neglect / question_prompt / topic_focus / silence_mgmt / volume
        val funcKo: String,
        val level: Int,          // 1=YELLOW(교사 알림만) / 2=RED(학생 TTS 개입)
        val why: String,
        val targetSpeaker: String? = null,  // 소외구성원 등 대상 화자
        val atMs: Long,
        val stage: String,
        val muted: Boolean = false, // 단계 캡 도달 RED — 학생 화면 멘트만 갱신, TTS·교사 이력 침묵 (2026-09-29)
    )

    data class Snapshot(
        val elapsedMs: Long,
        val stageIndex: Int,
        val stageName: String,
        val stageRemainMs: Long,
        val overall: Int,                 // 0/1/2
        val levels: Map<String, Int>,     // funcKey → 0/1/2
        val topicPending: Boolean = false, // ❓ 주제 심의 중 (임베딩 이탈 → sLM 판정 대기, 2026-09-05)
        val gini: Float,
        val topicRatio: Float?,           // null = 유의미 발화 부족(보류)
        val silenceSec: Float,
        val qGapSec: Float,
        val stageDurationMs: Long,        // 현재 단계 계획 시간(타이머 분모)
        val totalRemainMs: Long,          // 수업 전체 남은 시간(현재 단계 남음 + 이후 단계 계획 합)
        val totalDurationMs: Long,        // 수업 전체 계획 시간
        val talkMs: Map<String, Long> = emptyMap(),        // 최근 창(gini window) 화자별 발화시간 — 참여비율 원그래프·지표 CSV
        val speakerTopic: Map<String, Float> = emptyMap(), // 구성원별 주제 집중도 — 교사 대시보드 원그래프·지표 CSV
    )

    interface Listener {
        fun onSnapshot(s: Snapshot)
        fun onIntervention(iv: Intervention)
        fun onEncourage(kind: EncourageKind)
        /** 단계 종료 2분 전 예고 (2026-09-30) — 개입 아님: 말풍선+TTS만, 교사 전송·개입 이력 없음 */
        fun onTimeWarn() {}
    }

    // ── 설정 (thresholds_full.json) ──
    // 발화볼륨 기능 스위치 (config volume.enabled — 2026-08-05 제거 확정, 코드는 보존)
    private var volEnabled = true
    private val stages: List<String>
    private val facilitators: Set<String>
    private val topicKeywordsCfg: List<String>
    private val giniWinSec: Int; private val giniStageThr: Map<String, Float>
    private val giniRedMargin: Float; private val giniMinActiveSec: Int
    private val negWinSec: Int; private val negRatioWarn: Float
    private val negSilenceRedSec: Int; private val negGraceSec: Int; private val negMinStageSec: Int
    private val qGapWarnSec: Int; private val qGapRedSec: Int
    private val topicWinSec: Int; private val topicStageCut: Map<String, Float>
    private val topicRedMargin: Float; private val topicMinUttTokens: Int; private val topicMinWindowUtts: Int
    private val silWarnSec: Int; private val silRedSec: Int
    private val ovWarnCount: Int; private val ovRedCount: Int
    private val loudSec: Int
    private val encStartSec: Int; private val encStartFallbackSec: Int
    private val encAtStageEnd: Boolean; private val encAtSessionEnd: Boolean

    init {
        val root = JSONObject(cfgJson)
        stages = root.getJSONArray("cps_stages").let { a -> List(a.length()) { a.getString(it) } }
        facilitators = root.getJSONArray("facilitator_speakers").let { a -> List(a.length()) { a.getString(it) } }.toSet()
        topicKeywordsCfg = root.getJSONArray("topic_keywords").let { a -> List(a.length()) { a.getString(it) } }
        val f = root.getJSONObject("functions")

        val gd = f.getJSONObject("gini_dominance")
        giniWinSec = gd.optInt("window_sec", 120)
        giniStageThr = gd.getJSONObject("stage_threshold").let { o ->
            o.keys().asSequence().associateWith { o.getDouble(it).toFloat() }
        }
        giniRedMargin = gd.getDouble("red_margin").toFloat()
        giniMinActiveSec = gd.getInt("min_active_sec")

        val ng = f.getJSONObject("neglect")
        negWinSec = ng.optInt("window_sec", 180)
        negRatioWarn = ng.getDouble("ratio_warn").toFloat()
        negSilenceRedSec = ng.getInt("silence_red_sec")
        negGraceSec = ng.optInt("recent_grace_sec", 30)
        negMinStageSec = ng.getInt("min_stage_sec")

        val qp = f.getJSONObject("question_prompt")
        qGapWarnSec = qp.getInt("gap_warn_sec")
        qGapRedSec = qp.getInt("gap_red_sec")

        val tf = f.getJSONObject("topic_focus")
        topicWinSec = tf.getInt("window_sec")
        topicStageCut = tf.getJSONObject("stage_cut").let { o ->
            o.keys().asSequence().associateWith { o.getDouble(it).toFloat() }
        }
        topicRedMargin = tf.getDouble("red_margin").toFloat()
        topicMinUttTokens = tf.optInt("min_utt_tokens", 2)
        topicMinWindowUtts = tf.optInt("min_window_utts", 3)

        val sm = f.getJSONObject("silence_mgmt")
        silWarnSec = sm.getInt("warn_sec")
        silRedSec = sm.getInt("red_sec")

        // 중첩 (2026-08-24 pyannote 센서 교체) — 30s 창 내 스팬 개수 기준 (구 클러스터 스팬초 방식 폐기)
        val ov = f.optJSONObject("overlap")
        ovWarnCount = ov?.optInt("warn_count", 2) ?: 2
        ovRedCount = ov?.optInt("red_count", 4) ?: 4

        val vol = f.getJSONObject("volume")
        loudSec = vol.getInt("loud_sec")
        volEnabled = vol.optBoolean("enabled", true)   // 2026-08-05 사용자: 발화볼륨 제거(설문 최하위) — config로 끔

        val enc = f.getJSONObject("encouragement")
        encStartSec = enc.optInt("start_sec", 0)
        encStartFallbackSec = enc.optInt("start_fallback_sec", 120)
        encAtStageEnd = enc.optBoolean("at_stage_end", false)
        encAtSessionEnd = enc.optBoolean("at_session_end", false)
    }

    // ── 상태 ──
    @Volatile var listener: Listener? = null

    // 연관어 (교사 대시보드 생성·cfg 전송) — 주제어(1.0)보다 낮은 0.5 가중으로 집중도 기여
    @Volatile private var relatedKw: List<String> = emptyList()
    fun setRelatedKeywords(list: List<String>) { relatedKw = list }

    // 비속어 감지 — 교사 대시보드 전용 알림. 신호등 통합상태·학생 TTS와 무관(가중치 없음).
    // FP로 교사가 "욕했니" 개입했는데 아니면 학생에게 상처 (사용자 강조) → 보수적 목록 +
    // 어절 시작 매칭 + 정상어 제외 + 화자별 30s 디바운스
    private val profanityWords = listOf("씨발", "시발", "씨팔", "씨바", "병신", "븅신", "지랄", "멍청이", "새끼")
    private val profanityExclude = listOf("시발점")
    private val profanityFires = HashMap<String, ArrayList<Long>>()   // 화자별 최근 감지 시각들 (30초 내 2회까지 허용)

    private data class Utt(val speaker: String, val startMs: Long, val endMs: Long,
                           val tokens: List<String>, val isQ: Boolean)

    private val uttLock = Any()
    private val utterances = ArrayList<Utt>()

    private val rosterLock = Any()
    private var roster: List<String> = emptyList()

    /** 단계 진행: 기본 단계당 5분, 대시보드에서 수동 [다음 단계] 가능. 자동 진행 포함 */
    @Volatile var stageDurationMs = 5 * 60_000L
    // 교사 설정(cfg)으로 단계별 시간을 개별 지정하면 이 배열이 우선. null이면 stageDurationMs 균일 적용.
    @Volatile private var stageDurationsMs: LongArray? = null
    private val stageLock = Any()
    private var stageIdx = 0
    private var stageStartMs = 0L

    // 교사 설정 임계치 오버라이드 (null이면 assets/thresholds_full.json 기본값 사용) — §핵심 3종
    @Volatile var ovrSilenceRedSec: Int? = null    // 침묵 RED초
    @Volatile var ovrGiniThr: Float? = null        // 발언독점 Gini 경고 임계(전 단계 공통)
    @Volatile var ovrTopicCut: Float? = null       // 주제이탈 컷(전 단계 공통)
    @Volatile var ovrGiniWinSec: Int? = null       // 발언독점 분석 창(초)
    // 주제이탈 경고/개입 분 수 (8/25 — 창 조절 폐기, sum90 0겹침 연속 분 기준이 실제 개입 축)
    @Volatile var ovrTopicWarnMin: Int? = null     // 🟡 연속 이탈 분 (기본 1)
    @Volatile var ovrTopicRedMin: Int? = null      // 🔴 연속 이탈 분 (기본 2)

    // 수업 모형별 단계 표시 이름 (내부 임계치 키는 stages 그대로 유지, 스냅샷/UI 표기만 교체)
    @Volatile private var stageDisplay: List<String>? = null
    fun setStageDisplayNames(list: List<String>) { stageDisplay = list.takeIf { it.size >= stages.size } }

    /** idx 단계의 계획 시간(ms) — 단계별 배열 우선, 없으면 균일값 */
    private fun stageDur(idx: Int): Long =
        stageDurationsMs?.getOrNull(idx)?.takeIf { it > 0 } ?: stageDurationMs

    /** 수업 전체 계획 시간 = 단계별 합(또는 균일값 × 단계 수) */
    private fun totalPlannedMs(): Long =
        stageDurationsMs?.sum()?.takeIf { it > 0 } ?: (stageDurationMs * stages.size)

    /** 현재 단계 계획 시간 — 대시보드 타이머 분모용 */
    fun currentStageDurationMs(): Long = synchronized(stageLock) { stageDur(stageIdx) }

    /** 교사 설정: 단계별 시간(ms) 지정 (단계 수에 맞춰 사용, 부족분은 균일값 폴백) */
    fun setStageDurations(durationsMs: List<Long>) {
        if (durationsMs.isEmpty()) return
        stageDurationsMs = LongArray(stages.size) { i -> durationsMs.getOrNull(i)?.takeIf { it > 0 } ?: stageDurationMs }
        Log.i(TAG, "단계별 시간 설정: ${stageDurationsMs?.joinToString("/") { (it / 60000).toString() }}분")
    }

    // 중첩발화 이벤트 (startMs, durMs) — 입력단 임베딩 동시상승 감지 결과
    private val ovEvLock = Any()
    private val overlapEvents = ArrayList<LongArray>()

    // 중첩 sLM 확증게이트는 2026-08-25 제거 (벤치서 🔴 영구차단 확인 — [[pyannote-overlap-detection]]).
    // 2026-09-29 사용자: 30초 창 red_count(4)개 이상이면 카운트 단독으로 학생 🔴 승급 (🟡 캡 해제).

    // 침묵/볼륨 (캡처 스레드가 프레임마다 갱신)
    @Volatile private var lastVoiceMs = 0L
    // 침묵감지 v2 — 화자 점수 ≥0.5 발화 이벤트의 endMs만 기록 (옆모둠 유입 저점수 발화 제외)
    @Volatile private var lastScoredVoiceMs = 0L
    // 침묵감지 v3 하이브리드 (2026-09-10) — 처리 파이프라인(STT·화자분석) 배치 지연이 침묵 오탐을
    // 낳는 문제(로그 확정: 발화 처리가 5~13s 밀려 lastScoredVoiceMs가 멈춤) 해결.
    //  audioClockMs      = 캡처된 최신 오디오 위치(ms). 침묵의 '현재 시각' 기준 (벽시계 대신 — 벽시계는
    //                      처리 지연을 침묵으로 계산함). 캡처 스레드가 매 프레임 갱신.
    //  lastVadVoiceMs    = VAD가 speech를 본 최신 오디오 위치. 실시간(처리 파이프라인 안 거침).
    //  lastProcessedAudioMs = 화자분석까지 처리 완료된 최신 오디오 위치(게이트 통과 무관 — 옆모둠도 '처리됨').
    // 침묵 = audioClock − max(lastScoredVoiceMs, vadFloor). vadFloor는 '미처리 구간'의 VAD speech만 인정
    // (lastVadVoiceMs > lastProcessedAudioMs일 때). 처리가 따라잡으면 옆모둠은 게이트 미달로 걸러져 침묵 복귀.
    @Volatile var audioClockMs = 0L
    @Volatile var lastVadVoiceMs = 0L
    @Volatile private var lastProcessedAudioMs = 0L
    // 🎛 학생 대시보드 우측 하단 토글 (2026-09-04) — on이면 판단단 기능 전체 off (levels 전부 0,
    // 비속어·격려 포함). 교사 disabledFuncs와 같은 억제 지점, 학생측 전체 스위치
    @Volatile var studentFuncsOff = false
    private val volLock = Any()
    private var rmsEma = 0f
    private var emaFrames = 0
    private var loudStartMs = -1L
    private var loudLastMs = 0L
    private val loudStretches = ArrayDeque<LongArray>()  // [startMs, endMs]

    // 🎛 교사가 끈 개입 기능 (cfg disabledFuncs) — tick의 levels 산출 직후 일괄 0 치환이 단일 억제 지점
    // (개입 에지·overall·교사 snap lv 모두 일관 억제). 비속어·격려는 levels 밖 직발 경로라 개별 가드.
    @Volatile private var disabledFuncs: Set<String> = emptySet()

    private val prevLv = HashMap<String, Int>().apply { FN_KO.keys.forEach { put(it, 0) } }
    // ── sum90 주제 판정 상태 (8/24 — TopicSlm.summarize90가 1분마다 보고) ──
    // 주제이탈: 최근 3창 이탈(hits<=1) 여부 롤링 — 3창 중 2창 이탈이면 🔴(2연속 포함). 임계 파일럿 조정 (2026-08-26 사용자)
    private val sum90DriftWin = ArrayDeque<Boolean>()
    @Volatile private var sum90DriftCount = 0
    @Volatile private var sum90FreshZero = false   // 직전 sum90 보고가 이탈(hits<=1)이면 true — 주제 RED 창당 1회 재발화용
    @Volatile private var lastSum90Ms = -1L
    // ── ❓ 주제 심의 상태기계 (2026-09-05 사용자 확정) ──
    // 임베딩 이탈이 🟡 조건을 만들면 바로 노랑을 켜지 않고 ❓(심의)로 표시 + sLM 판사 소집.
    // 기각(무관)→🟡 확정 / 구제(관련)→이탈 카운트 클리어(초록 복귀) / 45s 무응답·판정불가→기각(fail-open,
    // 8/25 게이트 영구차단 교훈 — 판사가 죽어도 감지는 죽지 않게). 에피소드 종료(카운트 0) 시 재무장.
    // 근거: 9/4 벤치 구제 정확 4/5 (벌금=해결책 구제), 기각 약점은 ❓ 표시라 비용 낮음.
    // ★매창 재심의 (2026-10-13 사용자 지시, t33 시나리오 A) — 기각/타임아웃의 CONFIRMED는 에피소드
    //   잠금이 아니라 "이번 창 확정"일 뿐: 다음 sum90 보고가 오면 재무장해 판사를 다시 소집한다.
    //   연속 발령도 임베딩 단독이 아니라 매창 판사가 판단. 9/15 구제 연속 상한(판사 생략)도 같은
    //   이유로 제거 — 심의 없는 발령 경로(상한 스킵·CONFIRMED 잠금)가 실증 오탐 124건의 68%였고,
    //   잠금 해제만으로 발령 124→61(t33). 상한의 원래 근거(1B 전량 구제)는 E2B 판사 교체로 소멸.
    private val TJ_NONE = 0; private val TJ_PENDING = 1; private val TJ_CONFIRMED = 2
    @Volatile private var tjState = TJ_NONE
    @Volatile private var tjSince = 0L
    private val TJ_TIMEOUT_MS = 45_000L
    // 구제 연속 카운트 — 로그 관측용으로만 유지 (상한 스킵은 2026-10-13 제거, 위 ★매창 재심의)
    @Volatile private var tjRescueStreak = 0
    // 타임아웃 재시도 1회 (2026-09-15): G3 실측 — 1B 추론 단발 60초 스파이크(스왑/GPU 경합 추정)에
    // 45초 fail-open이 즉시 기각 확정 → 🟡/🔴 연발. 스파이크는 대부분 한 방이므로 첫 타임아웃은
    // 재소집으로 흡수, 두 번 연속 무응답(진짜 판사 사망)만 기각. fail-open 원칙(8/25)은 유지.
    @Volatile private var tjRetried = false
    /** 홀더가 연결: 콜백 true=관련(구제)/false=무관(기각)/null=판정불가. null이면 심의 기능 자체 미사용 */
    @Volatile var topicJudgeHook: (((Boolean?) -> Unit) -> Unit)? = null

    /** 판사 응답 처리 콜백 — 소집·재소집이 공유 */
    private fun judgeCallback(): (Boolean?) -> Unit = { rel ->
        when {
            tjState != TJ_PENDING -> {}          // 타임아웃 후 늦은 응답 → 무시 (결정 유지)
            rel == true -> {                     // 구제: 이탈 이력 최근 1창만 감쇠 (2026-09-15)
                // 전체 clear는 오구제 1번이 3분치 증거를 지워 잡담 지속 시 재소집이
                // 영영 늦어짐(9/15 파일럿 무한 미탐) → 최근 이탈 1건만 지워 잡담이
                // 계속되면 다음 창에서 즉시 재소집되게
                synchronized(sum90DriftWin) {
                    val i = sum90DriftWin.indexOfLast { it }
                    if (i >= 0) sum90DriftWin[i] = false
                    sum90DriftCount = sum90DriftWin.count { it }
                }
                sum90FreshZero = false
                tjRescueStreak++
                tjState = TJ_NONE
                Log.i(TAG, "❓심의 → 구제(관련) — 이탈 1창 감쇠 (연속 $tjRescueStreak)")
            }
            else -> {                            // 기각/판정불가 → 🟡 확정 (이번 창 한정 — 다음 창 재심의 ★10-13)
                tjRescueStreak = 0
                tjState = TJ_CONFIRMED
                Log.i(TAG, "❓심의 → 기각(${if (rel == false) "무관" else "판정불가"}) — 🟡 진행 (다음 창 재심의)")
            }
        }
    }

    /** 주제 레벨에 심의 상태기계 적용 (tick 스레드) — pending 동안 0, 구제 시 카운트 클리어 */
    private fun applyTopicJudge(lvRaw: Int, now: Long): Int {
        val hook = topicJudgeHook ?: return lvRaw   // 판사 미연결(sLM 없음) → 기존 동작
        if (lvRaw <= 0) {
            if (tjState != TJ_PENDING) tjState = TJ_NONE   // 에피소드 종료 → 재무장
            return lvRaw
        }
        return when (tjState) {
            TJ_CONFIRMED -> lvRaw
            TJ_PENDING -> {
                if (now - tjSince > TJ_TIMEOUT_MS) {
                    if (!tjRetried) {                        // 첫 타임아웃 → 재소집 1회 (스파이크 내성)
                        tjRetried = true
                        tjSince = now
                        Log.w(TAG, "❓심의 타임아웃 — 재소집 1회 (스파이크 내성)")
                        hook(judgeCallback())
                        0
                    } else {
                        // fail-open: 2연속 무응답 = 판사 사망 → 기각 취급, 🟡 진행 (이번 창 한정 ★10-13)
                        tjState = TJ_CONFIRMED
                        tjRescueStreak = 0
                        Log.w(TAG, "❓심의 재시도도 타임아웃 — 기각 처리(🟡, 다음 창 재심의)")
                        lvRaw
                    }
                } else 0
            }
            else -> {   // TJ_NONE → 판사 소집 (구제 연속 상한 스킵은 2026-10-13 제거 — 매창 실심의)
                tjState = TJ_PENDING
                tjSince = now
                tjRetried = false
                Log.i(TAG, "❓주제 심의 소집 — 임베딩 이탈 lv=$lvRaw")
                hook(judgeCallback())
                0
            }
        }
    }

    private var heldGini = 0f                       // AI TTS 홀드 중 참여·주제 표시값 고정 (2026-08-26)
    private var heldTopicRatio: Float? = null
    @Volatile private var sttHoldUntilMs = 0L       // STT 스톨 복구 유예 — 이때까지 STT 의존 판정 홀드 (2026-08-26)
    @Volatile private var silenceSttFloorMs = 0L    // 스톨 홀드 중 침묵 기준선 동결 지점 (2026-09-07 — §5 침묵 스톨 홀드)
    @Volatile private var lastUtteranceMs = 0L      // 마지막 발화 유입 시각 — 엔진 자체 STT 스톨 감지용
    // ── RED 백오프 (8/24) — 같은 기능의 RED 안내(재진입+지속 재개입 합산) 단계당 총량 상한
    //    (질문유도 1회, 나머지 2회). 상한 도달 후엔 학생 TTS만 중지 — 레벨·교사 표시는 유지,
    //    화면 멘트는 muted 이벤트로 계속 갱신 (2026-09-29). 단계 전환 시 리셋
    private val redRefires = HashMap<String, Int>()
    // 발언독점 v2 (2026-09-03): 🟡도 단계당 상한 — "단계별 최대 2번씩(🟡 2회·🔴 2회)" 사용자 지시
    private val yellowFires = HashMap<String, Int>()
    // 같은 기능이 임계 경계에서 진동하며 재점화 스팸 내는 것 방지 (같은 레벨 재점화 60s 억제, 레벨 상승은 즉시)
    private val lastFire = HashMap<String, Pair<Int, Long>>()
    private var encStartFired = false

    // AI TTS 재유입 구간 — 이 창과 겹치는 발화는 화자를 "AI"(facilitator)로 마킹해
    // 질문유도·주제관리·발언독점·소외 지표 오염 차단 (실측: AI 멘트가 '학생 질문'으로 오인)
    private val ttsLock = Any()
    private val ttsWindows = ArrayList<LongArray>()   // [startMs, endMs]
    private var ttsActiveSince = -1L

    private var startRealtime = 0L
    @Volatile private var running = false
    private var scheduler: ScheduledExecutorService? = null

    private fun nowMs(): Long = if (startRealtime == 0L) 0L else SystemClock.elapsedRealtime() - startRealtime

    // ── 수명주기 ──

    fun start() {
        if (running) return
        running = true
        startRealtime = SystemClock.elapsedRealtime()
        synchronized(stageLock) { stageIdx = 0; stageStartMs = 0L }
        lastVoiceMs = 0L
        lastScoredVoiceMs = 0L
        audioClockMs = 0L; lastVadVoiceMs = 0L; lastProcessedAudioMs = 0L
        silenceHoldUntilMs = 0L
        timeWarnArmed = false   // 시간관리 2분 전 예고 재무장 (2026-09-30)
        synchronized(sum90DriftWin) { sum90DriftWin.clear() }; sum90DriftCount = 0; sum90FreshZero = false; lastSum90Ms = -1L
        tjState = TJ_NONE; tjRescueStreak = 0; tjRetried = false   // ❓ 심의 상태 초기화 (2026-09-05)
        synchronized(redRefires) { redRefires.clear(); yellowFires.clear() }
        scheduler = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleAtFixedRate({
                try { tick() } catch (e: Exception) { Log.e(TAG, "tick 실패", e) }
            }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }
        Log.i(TAG, "엔진 시작 — 단계=${stages.joinToString("→")}, 단계당 ${stageDurationMs / 60000}분")
    }

    fun stop(sessionEnd: Boolean) {
        if (!running) return
        running = false
        scheduler?.shutdownNow()
        scheduler = null
        if (sessionEnd && encAtSessionEnd && "encourage" !in disabledFuncs && !studentFuncsOff)
            listener?.onEncourage(EncourageKind.SESSION_END)
        Log.i(TAG, "엔진 정지 (sessionEnd=$sessionEnd)")
    }

    fun setRoster(names: List<String>) {
        synchronized(rosterLock) { roster = names.filter { it.isNotBlank() && it !in facilitators } }
        Log.i(TAG, "roster=${names.joinToString(",")}")
    }

    /** 🎛 교사 cfg: 끈 기능 키 집합 적용 (silence_mgmt·gini_dominance·…·profanity·encourage) */
    fun setDisabledFuncs(keys: Set<String>) {
        disabledFuncs = keys
        Log.i(TAG, "기능 off 적용: ${if (keys.isEmpty()) "(없음)" else keys.joinToString(",")}")
    }

    fun currentStage(): String = synchronized(stageLock) { stages[stageIdx] }

    /** 대본 스케줄 모드: 현재 단계 남은 시간 직접 지정 (타이머 표시·자동진행 기준 갱신) */
    fun setStageRemaining(remainMs: Long) {
        synchronized(stageLock) {
            stageStartMs = nowMs()
            stageDurationMs = remainMs
        }
    }

    /** 다음 단계로 진행 (대시보드 수동 버튼 / 타이머 자동). 단계 종료 격려 발화 */
    fun advanceStage() {
        val advanced = synchronized(stageLock) {
            if (stageIdx >= stages.size - 1) return@synchronized false
            stageIdx++
            stageStartMs = nowMs()
            true
        }
        if (advanced) {
            synchronized(redRefires) { redRefires.clear(); yellowFires.clear() }   // 백오프 카운터 단계 리셋 (8/24)
            if (encAtStageEnd && "encourage" !in disabledFuncs && !studentFuncsOff) listener?.onEncourage(EncourageKind.STAGE_END)
            Log.i(TAG, "단계 진행 → ${currentStage()}")
        }
    }

    /** 이전 단계로 후퇴 (2026-08-25 교사 대시보드 ⏪ 버튼 → t:"stageback").
     *  advanceStage 대칭 — 단계 타이머 리셋·재개입 상한 리셋, 격려는 없음 */
    fun regressStage() {
        val regressed = synchronized(stageLock) {
            if (stageIdx <= 0) return@synchronized false
            stageIdx--
            stageStartMs = nowMs()
            true
        }
        if (regressed) {
            synchronized(redRefires) { redRefires.clear(); yellowFires.clear() }
            Log.i(TAG, "단계 후퇴 → ${currentStage()}")
        }
    }

    // ── 입력단 연결 ──

    /** sum90 주제 겹침 보고 (TopicSlm 추론 스레드, 30초 주기) — 최근 3창 이탈 개수 갱신.
     *  이탈 = hits <= 1 (1B가 이탈 요약에 흘리는 stray 단어 1개 허용). 최근 3창 중 이탈 개수로 판정 →
     *  2창(2연속 포함)이면 🔴. 근거(8/26 실측): 이탈 요약이 hits=0 아닌 hits=1이 대부분이라 hits==0
     *  연속 방식은 streak가 안 쌓임. 온주제는 hits 4~10이라 hits<=1 오탐 낮음. 정확한 임계는 파일럿서 조정. */
    fun onSum90Topic(hits: Int) {
        val drift = hits <= 1
        synchronized(sum90DriftWin) {
            sum90DriftWin.addLast(drift)
            while (sum90DriftWin.size > 3) sum90DriftWin.removeFirst()
            sum90DriftCount = sum90DriftWin.count { it }
        }
        sum90FreshZero = drift
        if (!drift) tjRescueStreak = 0   // 정상 보고 = 이탈 에피소드 종료 → 구제 연속 카운트 리셋 (2026-09-15)
        // ★매창 재심의 (2026-10-13, t33 시나리오 A): 기각/타임아웃 확정은 이번 창까지만 —
        // 새 sum90 창이 오면 재무장해, 이탈이 지속돼도 임베딩 단독이 아니라 판사가 창마다 판단.
        // (PENDING 중이면 건드리지 않음 — 진행 중 심의의 늦은 응답 무시 규약 유지)
        if (tjState == TJ_CONFIRMED) tjState = TJ_NONE
        lastSum90Ms = nowMs()
        Log.d(TAG, "sum90 주제 hits=$hits drift=$drift 최근3창이탈=$sum90DriftCount")
    }

    // ── 침묵감지 일시정지 (2026-08-24 단계 시작 안내) ──
    // 단계 안내 TTS 동안은 학생이 듣는 시간이라 침묵이 정상 — 안내 중 + 직후 유예까지
    // 침묵시계를 잡아둔다 (안내가 침묵 🔴을 유발하거나, 안내 직전 침묵이 즉시 재점화되는 것 방지)
    @Volatile private var silenceHoldUntilMs = 0L

    /** untilMs(세션 ms)까지 침묵감지 정지. 기본 = 연장 전용(max) — 호출자가 늘어(단계 안내·
     *  개입·시간 멘트) 짧은 hold가 먼저 걸린 긴 hold를 덮지 않게 (2026-09-30).
     *  tighten=true는 TTS 종료 콜백 전용 — "발화 끝 +유예"로 조이는 설계 의도 유지 */
    fun holdSilenceUntil(untilMs: Long, tighten: Boolean = false) {
        silenceHoldUntilMs = if (tighten) untilMs else max(silenceHoldUntilMs, untilMs)
    }

    /** TtsSpeaker 발화 시작/종료 (TTS 스레드) — 재유입 구간 기록 */
    fun onTtsSpeaking(active: Boolean) {
        val now = nowMs()
        synchronized(ttsLock) {
            if (active) {
                if (ttsActiveSince < 0) ttsActiveSince = now
            } else if (ttsActiveSince >= 0) {
                // 앞 0.3s(스트림 지연)·뒤 1.2s(잔향+세그 어미) 여유
                ttsWindows.add(longArrayOf(ttsActiveSince - 300, now + 1200))
                ttsActiveSince = -1
                while (ttsWindows.size > 50) ttsWindows.removeAt(0)
            }
        }
    }

    private fun inTtsWindow(startMs: Long, endMs: Long): Boolean = synchronized(ttsLock) {
        if (ttsActiveSince >= 0 && endMs > ttsActiveSince - 300) return true
        ttsWindows.any { startMs < it[1] && endMs > it[0] }
    }

    /** AI TTS 재유입 발화인가 — TopicSlm 등 외부에서 sum90 오염 차단용 (2026-08-26) */
    fun isTtsEcho(startMs: Long, endMs: Long): Boolean = inTtsWindow(startMs, endMs)

    /** 확정된 발화 이벤트 투입 (eventExecutor 스레드). overlap 발화도 참여 집계엔 포함 */
    /** STT 스톨 리셋 감지 시 홀더가 호출 — 복구 유예 동안 STT 의존 판정(참여·주제·질문·소외) 홀드 (2026-08-26) */
    fun holdSttJudgment(graceMs: Long = 15_000L) { sttHoldUntilMs = nowMs() + graceMs }

    /**
     * 침묵시계 리셋 전용 경량 훅 (2026-09-09) — 발화 확정 즉시 speakerExecutor 스레드에서 호출.
     * onUtterance는 WAV 저장·CSV 뒤 단일 eventExecutor 큐에서 실행돼, 발화가 몰리면 침묵 리셋이
     * 디스크 I/O에 밀려 수초~수십초 지연 → 말하는 중에도 침묵 오탐(실측: silenceSec≥10의 77%가
     * 직전 발화 존재). 침묵 리셋은 endMs만 필요하므로 큐 밖에서 즉시 처리해 적체와 분리한다.
     * (침묵 시계 리셋의 유일 지점 — onUtterance의 구 갱신은 2026-09-10 제거.)
     */
    /** 오디오 세그먼트 처리 완료 위치 — 빈 전사(노이즈·잔향)·저점수·옆모둠 포함 모든 처리 구간.
     *  vadFloor가 '미처리 구간'을 판별하는 기준(lastVad > lastProcessed). 무음 정탐에 필수. */
    fun markProcessed(endMs: Long) { if (endMs > lastProcessedAudioMs) lastProcessedAudioMs = endMs }

    fun markVoiceActivity(startMs: Long, endMs: Long, textBlank: Boolean, speakerId: String, speakerScore: Float) {
        if (textBlank || speakerScore < SIL_SPK_SCORE) return
        if (inTtsWindow(startMs, endMs)) return   // AI TTS 재유입은 침묵 리셋에서 제외
        // 침묵은 오디오 클럭 기준이므로 endMs(오디오 위치)를 그대로 사용 (벽시계 min 불필요 — endMs ≤ audioClock)
        if (endMs > lastScoredVoiceMs) lastScoredVoiceMs = endMs
    }

    fun onUtterance(ev: UtteranceEvent, speakerScore: Float = 1f) {
        if (ev.text.isNotBlank()) lastUtteranceMs = nowMs()   // STT 살아있음 신호 (AI 에코 포함 — 스톨 감지용)
        // AI TTS 재유입 발화 → 화자 "AI"(facilitator)로 마킹 (참여/질문/주제 지표에서 제외)
        val speaker = if (inTtsWindow(ev.startMs, ev.endMs)) {
            Log.d(TAG, "TTS 재유입 발화 제외: ${ev.text.take(24)}")
            "AI"
        } else ev.speakerId
        // 침묵 시계 리셋(lastScoredVoiceMs)은 markVoiceActivity로 이관 — 발화 확정 즉시 speakerExecutor
        // 스레드에서 처리해 eventExecutor 큐 지연과 분리(침묵 v3 hybrid, 2026-09-10). 여기선 중복 갱신 안 함.
        // (구) UtteranceEvent.overlap 휴리스틱 수집은 폐기 — 2026-08-24 pyannote 센서(onOverlapSpan)로 교체.
        // 휴리스틱은 8/21 실토론 26분 0건 감지 (CSV 필드는 비교용으로 유지, 판단단 미소비)
        if (ev.text.isBlank()) return
        val u = Utt(speaker, ev.startMs, ev.endMs, tokens(ev.text), isQuestion(ev.text))
        synchronized(uttLock) { utterances.add(u) }
        checkProfanity(speaker, ev.text)
    }

    /**
     * pyannote 중첩 스팬 투입 (OverlapSensor 스레드, 2026-08-24).
     * 스팬 = 서로 다른 화자 세그먼트의 시간 교집합 ≥1.0s. AI TTS 재생 창과 겹치면 폐기
     * (TTS가 학생 발화 위에 얹히면 음향상 진짜 중첩이라 오탐이 됨).
     */
    fun onOverlapSpan(startMs: Long, durMs: Long) {
        if (!running || durMs <= 0) return
        if (inTtsWindow(startMs, startMs + durMs)) {
            Log.d(TAG, "중첩 스팬 폐기 — AI TTS 재생 창과 겹침 (${startMs}ms)")
            return
        }
        synchronized(ovEvLock) {
            overlapEvents.add(longArrayOf(startMs, durMs))
            while (overlapEvents.size > 100) overlapEvents.removeAt(0)
        }
    }

    /** 비속어 감지 → 교사 대시보드 전용 YELLOW 알림 (신호등·학생 TTS 무관, §필드 주석 참조) */
    private fun checkProfanity(speaker: String, text: String) {
        if (!running) return
        if (studentFuncsOff) return                // 🎛 학생 토글: 기능 전체 off (2026-09-04)
        if ("profanity" in disabledFuncs) return   // 🎛 교사가 끈 기능 (levels 밖 직발 경로라 여기서 가드)
        val hit = text.split(Regex("\\s+")).firstNotNullOfOrNull { w ->
            val lw = w.lowercase()
            when {
                profanityExclude.any { lw.startsWith(it) } -> null
                // 구글 STT가 욕설을 *로 마스킹("씨발"→"씨*") → 마스킹된 어절 자체를 비속어로 감지 (2026-08-26)
                w.contains("*") -> w
                else -> profanityWords.firstOrNull { lw.startsWith(it) }
            }
        } ?: return
        val now = nowMs()
        synchronized(profanityFires) {
            val fires = profanityFires.getOrPut(speaker) { ArrayList() }
            fires.removeAll { now - it >= 30_000L }   // 30초 창 밖 제거
            if (fires.size >= 2) return                // 30초 내 이미 2회 감지 → 차단 (2회까지 허용, 2026-08-26)
            fires.add(now)
        }
        val st = synchronized(stageLock) { stages[stageIdx] }
        Log.i(TAG, "[욕설감지] $speaker: '$hit'")
        listener?.onIntervention(Intervention("profanity", "욕설감지", 1, "'$hit' 감지 ($speaker)", speaker, now, st))
    }

    /**
     * 캡처 스레드 프레임 훅 (32ms 주기, 경량 필수) — 침묵·볼륨 실시간 추적.
     * isSpeech = Silero VAD 말소리 판정 (2026-08-05 RMS 게이트에서 전환 — 부스럭거림·
     * 숨소리가 게이트를 상시 통과해 침묵이 원리적으로 안 잡혔음, flip 대학B 실측).
     */
    fun onAudioFrame(rms: Float, isSpeech: Boolean) {
        if (!running || !isSpeech) return
        val now = nowMs()
        lastVoiceMs = now
        synchronized(volLock) {
            if (emaFrames >= EMA_WARMUP_FRAMES && rms > rmsEma * LOUD_FACTOR) {
                if (loudStartMs < 0) loudStartMs = now
                loudLastMs = now
            }
            rmsEma = if (emaFrames == 0) rms else rmsEma + EMA_ALPHA * (rms - rmsEma)
            emaFrames++
        }
    }

    // ── 시간관리 (2026-09-30 사용자 지시) ──
    // ① 2분 전 예고: 입장표명(입장 공유)·논의(질문·반박) 계열 단계 한정, 일반 멘트 — 개입 아님.
    // ② 0초 종료: 정식 RED 개입("time_mgmt", 마지막 단계 제외 — 🏁 세션종료 흐름과 중복 방지).
    //    레벨은 남은시간 0 동안 2 유지 → 학생 빨간화면·15s 재발화·30s 띵동은 기존 RED 인프라 그대로.
    // arming = 경계 통과 방식: 남은시간이 경계(2분) 위로 올라가면 재무장, 위→아래 통과 순간 1회 발화
    // — 교사 시간조정·⏪되돌리기·2분 미만 짧은 단계를 별도 분기 없이 자연 처리. ②는 prevLv 에지가 동일 역할
    private var timeWarnArmed = false   // tick 단일 스레드 접근

    // ── 판정 tick (1초) ──

    private fun tick() {
        val now = nowMs()

        // 단계 자동 진행
        val (sIdx, sStart) = synchronized(stageLock) { stageIdx to stageStartMs }
        // 2026-08-24 파일럿: 타이머 자동 단계 전환 제거 — 학생/교사가 누르지 않았는데 넘어가는 문제.
        // 단계 전환은 버튼(학생 대시보드·교사 대시보드)으로만. 타이머 표시는 유지(음수는 UI에서 0 클램프)
        // if (now - sStart >= stageDur(sIdx) && sIdx < stages.size - 1) advanceStage()
        val stage: String
        val stageRemain: Long
        val stageIndex: Int
        val stageDuration: Long
        val totalRemain: Long
        synchronized(stageLock) {
            stageIndex = stageIdx
            stage = stages[stageIdx]
            stageDuration = stageDur(stageIdx)
            stageRemain = max(0L, stageDuration - (now - stageStartMs))
            // 전체 남은 = 현재 단계 남음 + 아직 시작 안 한 이후 단계들의 계획 합
            var future = 0L
            for (i in (stageIdx + 1) until stages.size) future += stageDur(i)
            totalRemain = stageRemain + future
        }

        // 시간관리 ① 2분 전 예고 — 경계 통과 시 1회 (필드 주석 참조). 발화 여부는 홀더가
        // 말풍선 점유 상태 보고 결정 (개입 멘트 진행 중이면 보류 후 RED 해제 시 발화)
        if (stageRemain > TIME_WARN_MS) timeWarnArmed = true
        else if (timeWarnArmed && stageRemain > 0) {
            timeWarnArmed = false
            val sn = (stageDisplay?.getOrNull(stageIndex) ?: stage).replace(" ", "")
            val warnStage = sn.contains("입장공유") || sn.contains("입장표명") || sn.contains("질문") ||
                sn.contains("반박") || sn.contains("논의") || sn.contains("자유토론")
            if (warnStage && !studentFuncsOff && "time_mgmt" !in disabledFuncs) listener?.onTimeWarn()
        }

        val uts = synchronized(uttLock) { utterances.toList() }
        val speakers = synchronized(rosterLock) { roster.toList() }

        // ---- 1) 발언독점 — 누적 발화시간 점유율 (2026-09-03 v2, 구 Gini 판정 대체) ----
        // 롤링 창 발화시간·Gini는 표시/CSV/교사 대시보드용으로 유지 (판정엔 미사용)
        val gWinSec = ovrGiniWinSec ?: giniWinSec
        val gw0 = max(0L, now - gWinSec * 1000L)
        val talk = HashMap<String, Long>().apply { speakers.forEach { put(it, 0L) } }
        for (u in uts) {
            if (u.endMs > gw0 && u.startMs < now && talk.containsKey(u.speaker)) {
                talk[u.speaker] = talk[u.speaker]!! + (min(u.endMs, now) - max(u.startMs, gw0))
            }
        }
        val g = gini(talk.values.toList())
        // 판정: 세션 시작 이후 전체 누적 발화시간에서 최다 화자의 점유율 (v3, 2026-09-07 —
        // 단계 누적은 전환·되돌리기마다 리셋돼 소량 표본 점화. 전체 누적은 리셋 없음)
        val cumTalk = HashMap<String, Long>().apply { speakers.forEach { put(it, 0L) } }
        for (u in uts) {
            if (u.endMs > 0L && u.startMs < now && cumTalk.containsKey(u.speaker)) {
                cumTalk[u.speaker] = cumTalk[u.speaker]!! + (min(u.endMs, now) - max(u.startMs, 0L))
            }
        }
        val cumTotal = cumTalk.values.sum()
        val topEntry = cumTalk.maxByOrNull { it.value }
        val topShare = if (cumTotal > 0L) (topEntry?.value ?: 0L).toFloat() / cumTotal else 0f
        // 교사 오버라이드(ovrGiniThr)는 v2에서 '경고 점유율' 의미로 재사용 (red = warn + 0.10)
        val mWarn = ovrGiniThr ?: MONO_WARN_SHARE
        val mRed = if (ovrGiniThr != null) mWarn + MONO_RED_MARGIN else MONO_RED_SHARE
        val lvG = if (now < MONO_WARMUP_MS || cumTotal < giniMinActiveSec * 1000L) 0
                  else if (topShare >= mRed) 2 else if (topShare >= mWarn) 1 else 0
        val topSp = topEntry?.key ?: "-"

        // ---- 2) 소외 구성원 v2 (세션 누적 점유 + 무발언 지속, 2026-09-07) ----
        // 구 rolling 180s 비율 기준은 4인 토론의 정상 경청(무발언 30~60s)만으로 🟡 점화
        // (9/7 실측 🟡 7회 과다) → 세션 누적 발화점유율로 전환.
        // 컷 = min(ratio_warn, 균등지분 1/n의 절반) — 참여균형 피드백 연구의 균등지분 상대 조작화
        // (DiMicco 2004 shared display, Bachour 2010 Reflect)에 정렬. 4인 12.5%, 사용자 지정 10~13% 범위.
        // 🔴(무발언 절대시간)은 유지 — 9/7 세션 4:14 🔴(180s/0%)는 정탐이었음
        var lvN = 0; var worstSp = "-"; var worstInfo = ""
        if (now >= negMinStageSec * 1000L && speakers.isNotEmpty()) {
            val cumTotalN = max(1L, cumTalk.values.sum())
            val effWarn = min(negRatioWarn, 0.5f / speakers.size)
            for (sp in speakers) {
                val lastEnd = uts.filter { it.speaker == sp && it.startMs <= now }.maxOfOrNull { it.endMs } ?: 0L
                val silence = (now - lastEnd) / 1000f
                val ratio = (cumTalk[sp] ?: 0L).toFloat() / cumTotalN
                val lv = when {
                    silence >= negSilenceRedSec -> 2
                    ratio <= effWarn && silence >= negGraceSec -> 1
                    else -> 0
                }
                if (lv > lvN) {
                    lvN = lv; worstSp = sp
                    worstInfo = "누적점유 ${"%.0f".format(ratio * 100)}% / 무발언 ${"%.0f".format(silence)}s"
                }
            }
        }

        // ---- 3) 질문 유도 ----
        val lastQ = uts.filter { it.isQ && it.speaker !in facilitators }.maxOfOrNull { it.startMs } ?: 0L
        val qGap = (now - lastQ) / 1000f
        val lvQ = if (qGap >= qGapRedSec) 2 else if (qGap >= qGapWarnSec) 1 else 0

        // ---- 4) 주제 관리 (교사 등록 키워드 우선, 미등록 시 내장 기본) ----
        // 내장 topic_keywords는 구 AI윤리 대본용 범용어(생각·의견·발표·자료 등)라 교사 등록과
        // 합집합하면 새 대본의 이탈 어휘까지 구제돼 이탈이 안 잡힘 (경국대 대본 PoC 실측:
        // 합집합 최저 0.40 > 🔴컷 0.37로 미발화, 등록만 사용 시 이탈 구간 0.30으로 정상 🔴)
        // → 교사가 키워드를 등록했으면 그것만 기준 (config _doc "on=교사 등록 키워드" 원칙)
        // 대소문자 무시 매칭 — 구글 STT가 "AI"를 소문자 "ai"로 전사(실측 25건 전부)해 전량 미매칭됐던 버그
        val tw0 = now - topicWinSec * 1000L
        val regKw = KeywordFixer.keywords()
        val onKw = (regKw.ifEmpty { topicKeywordsCfg }).distinct().map { it.lowercase() }
        // V2 매칭 (2026-08-05 flip 대학B 실측): 어절 단위 양방향 포함은 복합 키워드에서 전멸
        // ("인간 검토 · 이의 제기 절차" 26분간 0회 매칭 — 조사 붙은 어절과 양방향 다 실패).
        // 등록 키워드에서 ① 공백·중점 제거 정규화형 ② 2글자+ 성분(분해)을 매칭항으로 생성,
        // turn 전체를 공백 제거 결합한 문자열에 부분일치. 실측: FP 8건 전멸 + 이탈 정탐 RED 유지.
        val kwSep = Regex("[\\s·]+")
        val matchTerms = HashSet<String>()
        for (k in onKw) {
            val nk = k.replace(kwSep, "")
            if (nk.length >= 2) matchTerms.add(nk)
            for (p in k.split(kwSep)) if (p.length >= 2) matchTerms.add(p)
        }
        // 같은 화자 연속 조각(간격 ≤2s)을 한 발화(turn)로 병합 — STT/화자분리가 한 대사를
        // 평균 2.1조각으로 쪼개 키워드 없는 조각이 분모를 부풀리는 문제 보정
        // (PoC는 대본 1행=1발화 기준. 실측: 대본 미포함률 31% vs 파편 단위 51% → 오탐 🔴)
        // 연관어 매칭항 — 주제어와 같은 V2 변형(정규화+성분분해) 생성, 기여 가중치는 0.5
        val relTerms = HashSet<String>()
        for (k in relatedKw.map { it.lowercase() }) {
            val nk = k.replace(kwSep, "")
            if (nk.length >= 2) relTerms.add(nk)
            for (p in k.split(kwSep)) if (p.length >= 2) relTerms.add(p)
        }
        val winUtts = uts.filter { it.startMs in tw0..now && it.speaker !in facilitators }
            .sortedBy { it.startMs }
        val turns = ArrayList<Pair<String, MutableList<String>>>()   // (화자, 토큰) — 구성원별 집중도용
        var mSpk: String? = null
        var mEnd = 0L
        for (u in winUtts) {
            if (u.speaker == mSpk && u.startMs - mEnd <= 2000L && turns.isNotEmpty()) {
                turns.last().second.addAll(u.tokens)
            } else {
                turns.add(u.speaker to u.tokens.toMutableList())
            }
            mSpk = u.speaker
            mEnd = u.endMs
        }
        val subst = turns.filter { it.second.size >= topicMinUttTokens }
        // turn 점수: 주제어 1.0 > 연관어 0.5 > 무관 0 — 연관어로도 집중도가 계속 오르되
        // 주제어보다는 덜 오르게 (2026-08-05 사용자 지시)
        fun turnScore(toks: List<String>): Float {
            val joined = toks.joinToString("").lowercase().replace(kwSep, "")
            return when {
                matchTerms.any { it in joined } -> 1f
                relTerms.any { it in joined } -> 0.5f
                else -> 0f
            }
        }
        val topicRatio: Float? = if (subst.isEmpty()) null else
            subst.map { turnScore(it.second) }.sum() / subst.size
        // 구성원별 주제 집중도 (교사 대시보드 원그래프·지표 CSV)
        val speakerTopic = HashMap<String, Float>()
        for (sp in speakers) {
            val mine = subst.filter { it.first == sp }
            if (mine.isNotEmpty()) speakerTopic[sp] = mine.map { turnScore(it.second) }.sum() / mine.size
        }
        val tCut = ovrTopicCut ?: (topicStageCut[stage] ?: 0.5f)
        val tRed = tCut - topicRedMargin
        // 8/24: 주제 레벨 = sum90 sLM 요약↔키워드 겹침의 연속 0 카운트 (커버리지 방식 폐기).
        // 근거: 실토론에서 Whisper 완벽 전사조차 커버리지 30% < RED컷 0.37 — 어떤 STT로도 상시
        // RED(8/21 실측). sum90 리플레이는 정상 오탐 1/24. topicRatio는 대시보드 표시용으로만 유지.
        // sLM 부재·보고 두절(4분+) 시 기능 휴면(0) — 커버리지 폴백은 오탐 재발이라 두지 않음.
        // 8/26 사용자: 최근 3창 중 이탈(hits<=1) 개수로 판정 — 2창(2연속 포함) 🔴 / 1창 🟡 (구 연속 streak 방식).
        //   근거: 이탈 요약이 hits=1(stray 단어)이 대부분이라 hits==0 연속은 안 쌓임. 임계는 파일럿서 조정.
        // 8/25: 교사 설정(topicWarnMin/topicRedMin)으로 개수 조절 가능 — 기본 1/2. 껍데기 요약은 카운트 제외(TopicSlm).
        val lvTRaw = if (lastSum90Ms >= 0 && now - lastSum90Ms <= 240_000L) {
            val z = sum90DriftCount   // 최근 3창 중 이탈 개수
            if (z >= (ovrTopicRedMin ?: 2)) 2 else if (z >= (ovrTopicWarnMin ?: 1)) 1 else 0
        } else 0
        // CPS '아이디어 생성' 단계는 주제이탈 감지 미적용 — 발산 단계 판단 유보 원칙 (모형 문서 260818,
        // 전문가 타당화 C 의견 260902가 이 설계를 강점으로 확정). 단계명 키워드 매칭 — 토의토론·기본
        // 단계엔 '아이디어'가 없어 자동 미적용. 0 투입이라 ❓판사 소집·이탈 카운트 누적도 함께 멎음.
        val ideationStage = (stageDisplay?.getOrNull(stageIndex) ?: stage).replace(" ", "").contains("아이디어")
        // ❓ 심의 상태기계 (2026-09-05): 임베딩 이탈 → sLM 기각 후에만 🟡. pending 동안 0(교사엔 ❓ 표시)
        val lvT = applyTopicJudge(if (ideationStage) 0 else lvTRaw, now)

        // ---- 5) 침묵 관리 v2 (2026-09-04) — 화자 점수 ≥0.5 발화 이벤트 기준 ----
        // 구 프레임 VAD(lastVoiceMs)는 옆모둠 소리·저점수 유입도 침묵 시계를 리셋해 판정 타이밍이
        // 오염됨(사용자 실측) → 화자분리 점수 게이트를 통과한 발화의 endMs만 리셋으로 인정.
        // 한계: 발화 확정(STT) 전 진행 중 발화는 반영 지연 — 세그먼트 5s 캡+지연으로 수 초 과대 가능
        // 2026-09-07: 침묵도 STT 스톨 홀드 적용 — v2가 발화 이벤트(STT) 종속이 된 뒤로 스톨이 나면
        // 발화 미배달로 침묵이 폭주 (9/7 실측: 스톨 중 silenceSec 134s, 복구 후 91→88 계단 배달).
        // 스톨 의심/유예 동안 기준선을 현재로 끌어올려 동결 → 복구 직후 스파이크도 차단.
        // (구 "실시간 오디오 기반이라 홀드 제외" 전제는 프레임 VAD 시절 것 — v2에선 성립 안 함)
        val sttSuspect = lastUtteranceMs > 0L && now - lastVoiceMs < 8_000L && now - lastUtteranceMs > 12_000L
        val sttHold = now < sttHoldUntilMs || sttSuspect
        if (sttHold) silenceSttFloorMs = now
        // 침묵감지 v3 하이브리드 (2026-09-10): 기준시각 = 오디오 클럭(벽시계 대신 — 처리 지연을 침묵으로
        // 세지 않도록). 발화 기준 = max(화자게이트 발화, 미처리 구간 VAD speech). 미처리 구간(lastVad >
        // lastProcessed)의 VAD는 아직 화자분석 전이라 잠정 발화로 인정 → 처리 배치 지연 오탐 차단.
        // 처리가 따라잡으면 옆모둠은 게이트 미달로 lastScored에 안 잡혀 침묵 정상 복귀. hold/sttFloor(벽시계
        // 기준)는 오디오 클럭 대비 미래이므로 max에 들어가면 여전히 침묵을 0으로 억제(TTS·스톨 홀드 유지).
        val audioNow = if (audioClockMs > 0L) audioClockMs else now
        val vadFloor = if (lastVadVoiceMs > lastProcessedAudioMs) lastVadVoiceMs else 0L
        val silSec = ((audioNow - maxOf(lastScoredVoiceMs, vadFloor, silenceHoldUntilMs, silenceSttFloorMs)) / 1000f).coerceAtLeast(0f)
        val silRed = ovrSilenceRedSec ?: silRedSec
        val lvS = if (silSec >= silRed) 2 else if (silSec >= silWarnSec) 1 else 0

        // ---- 6) 발화 볼륨 (+10dB 초과 loud_sec 연속 → 바로 빨강, 노랑 없음) ----
        // volume.enabled=false면 판정 자체를 끔 (2026-08-05 제거 확정 — levels 키는 호환 위해 0으로 유지)
        var lvV = 0; var loudDur = 0f
        if (volEnabled) synchronized(volLock) {
            if (loudStartMs >= 0 && now - loudLastMs > LOUD_MERGE_GAP_MS) {
                loudStretches.addLast(longArrayOf(loudStartMs, loudLastMs))
                loudStartMs = -1L
            }
            while (loudStretches.isNotEmpty() && loudStretches.first()[1] < now - 60_000L) loudStretches.removeFirst()
            val activeDur = if (loudStartMs >= 0) (loudLastMs - loudStartMs) else 0L
            if (activeDur >= loudSec * 1000L) { lvV = 2; loudDur = activeDur / 1000f }
            else loudStretches.forEach { s ->
                if (s[1] > now - LOUD_LOOKBACK_MS && s[1] - s[0] >= loudSec * 1000L) { lvV = 2; loudDur = (s[1] - s[0]) / 1000f }
            }
        }

        // ---- 7) 중첩발화 (pyannote segmentation-3.0 센서 — 2026-08-24 휴리스틱 대체) ----
        // 스팬(서로 다른 화자 동시발화 ≥1.0s)이 최근 30초 창에 warn_count(2)개 → 🟡,
        // red_count(4)개 → 🔴. 백채널(짧은 맞장구 1건)은 카운트 미달로 자연 허용됨.
        var lvO = 0
        var ovDur = 0f
        var ovCnt = 0
        synchronized(ovEvLock) {
            val evs = overlapEvents.filter { it[0] > now - 30_000L }
            ovCnt = evs.size
            evs.forEach { ovDur = maxOf(ovDur, it[1] / 1000f) }
        }
        // 학생 🔴 승급 = 30초 창 red_count(4)개 이상, 카운트 단독 (2026-09-29 사용자 — 교사 🟡 캡 해제.
        // sLM 확증게이트는 2026-08-25 제거 유지, [[pyannote-overlap-detection]])
        lvO = when {
            "overlap" in disabledFuncs -> 0
            ovCnt >= ovRedCount -> 2
            ovCnt >= ovWarnCount -> 1
            else -> 0
        }

        // AI TTS 발화 중(+유예)은 학생이 듣는 시간 → 참여(gini)·주제 판정 홀드: 직전 레벨 유지해
        // 새 개입·창 왜곡 억제 (침묵 홀드와 동일 논리, 2026-08-26 사용자). 표시값도 snapshot에서 고정.
        val ttsHold = inTtsWindow(now, now)
        // STT 스톨 홀드: ① 워치독 리셋 신호(sttHoldUntilMs) ② 엔진 자체 조기감지 — 발화(RMS voice)는
        // 최근인데 전사 유입이 12초째 끊김 = STT 사망. 워치독 35초보다 빨리 잡아 개입 오발 차단(≈원복).
        // 볼륨/중첩은 실시간 오디오 기반이라 홀드 제외. 침묵은 2026-09-07부터 홀드 포함(위 §5 — STT 종속).
        // sttSuspect/sttHold는 §5 침묵 블록에서 계산됨
        val holdGT = ttsHold || sttHold
        val lvGh0 = if (holdGT) (prevLv["gini_dominance"] ?: lvG) else lvG
        val lvTh = if (holdGT) (prevLv["topic_focus"] ?: lvT) else lvT
        val lvQh = if (sttHold) (prevLv["question_prompt"] ?: lvQ) else lvQ
        val lvNh0 = if (sttHold) (prevLv["neglect"] ?: lvN) else lvN
        // 토의토론 '입장 공유'·'최종 입장' 단계는 정한 순서대로 한 사람씩 발언 → 발언독점·소외 판정이
        // 원리상 무의미(구조적으로 한 명만 말함) → 두 기능 끔 (2026-09-10 사용자). 단계명 키워드 매칭 —
        // CPS·기본 단계엔 '입장'이 없어 자동 미적용. 교사 표시명(stageDisplay) 우선, 없으면 내부 stage.
        val turnByTurnStage = (stageDisplay?.getOrNull(stageIndex) ?: stage).replace(" ", "").let {
            it.contains("입장공유") || it.contains("최종입장") || it.contains("입장정리")
        }
        val lvGh = if (turnByTurnStage) 0 else lvGh0
        val lvNh = if (turnByTurnStage) 0 else lvNh0
        val levelsRaw = mapOf(
            "gini_dominance" to lvGh, "neglect" to lvNh, "question_prompt" to lvQh,
            "topic_focus" to lvTh, "silence_mgmt" to lvS,
            // 볼륨은 교사 🟡 인지까지만 (2026-08-19 사용자: 감지 안정성 불안, 설문 필요도 최하위).
            // 중첩 🟡 캡은 2026-08-24 해제 — pyannote 센서 + sLM 게이트가 🔴 품질을 보증 (8/23 결정)
            "volume" to minOf(lvV, 1),
            "overlap" to lvO,
            // 시간관리 ② 0초 = RED (마지막 단계 제외). 남은시간 복귀(교사 조정·단계 전환) 시 0으로
            // 떨어져 prevLv 에지가 자연 재무장. 교사 snap lv엔 미전송(TeacherLink 필터 — fnKo 미등록)
            "time_mgmt" to if (stageRemain <= 0L && stageIndex < stages.size - 1) 2 else 0,
        )
        // 🎛 교사가 끈 기능은 레벨 0 치환 — 이 한 지점으로 개입 에지·overall·교사 snap lv 일관 억제
        // 🎛 학생 토글(studentFuncsOff, 2026-09-04)은 기능 전체 off — 같은 지점에서 전부 0 치환
        val off = disabledFuncs
        val levels = when {
            studentFuncsOff -> levelsRaw.mapValues { 0 }
            off.isEmpty() -> levelsRaw
            else -> levelsRaw.mapValues { (fn, lv) -> if (fn in off) 0 else lv }
        }
        val overall = levels.values.max()

        // 개입 이벤트 — 레벨 상승 에지 + 🔴 지속 재개입.
        // 경계 진동 재점화는 60s 억제, 레벨 상승(🟡→🔴)은 즉시 통과.
        // 🔴가 90s+ 지속되면 재개입 (실측 피드백: 독점이 계속되는데 한 번만 개입하면 부족)
        for ((fn, lv) in levels) {
            val lf = lastFire[fn]
            val prev = prevLv[fn] ?: 0
            val refireOk = lf == null || lv > lf.first || now - lf.second >= 60_000L
            // 8/24 백오프: RED 재진입(edge) 단계당 총량 상한 (질문유도 1·나머지 2). 근거: 8/21 무한
            // 90s 재개입 폭주 + 지니 경계 진동 edge 재진입만으로 단계당 5회 발화(재진입 구캡 미적용 구멍).
            // 상한 도달 후 레벨·snapshot·YELLOW 기록은 유지(교사 인지 지속), 학생 RED TTS만 침묵
            // (화면 멘트는 아래 mutedEdge로 갱신). 단계 전환 시 리셋
            // 발언독점 🔴은 단계당 3회 (2026-10-14 사용자: "학생은 발령 시 단계당 최대 3번") —
            // 학생 대면 발령은 🔴뿐이라 red 상한만 3, 🟡(교사 이력)은 기존 2회 유지
            val refireLimit = when (fn) { "question_prompt" -> 1; "gini_dominance" -> 3; else -> 2 }
            val redCount = synchronized(redRefires) { redRefires[fn] ?: 0 }
            val redCapOk = lv < 2 || redCount < refireLimit
            // 발언독점 v2: 🟡도 단계당 2회 상한 (사용자: 단계별 최대 2번씩) — 다른 기능 🟡은 기존대로 무제한
            val ylCapOk = lv != 1 || fn != "gini_dominance" ||
                synchronized(redRefires) { (yellowFires[fn] ?: 0) < 2 }
            val edge = lv > prev && refireOk && redCapOk && ylCapOk
            // 캡에만 막힌 RED 에지는 muted 이벤트로 발령 — 상황에 맞는 멘트를 학생 화면에는
            // 띄우되 TTS·교사 이력은 침묵 (직전 개입 멘트가 그대로 남던 불편, 2026-09-29 사용자)
            val mutedEdge = lv == 2 && lv > prev && refireOk && !redCapOk
            // 주제이탈: 새 sum90 0겹침 창마다 1회 재발화 (구 90s 타이머 대체, 캡 미적용 — 이탈 재확인 동안만).
            //   비주제 RED는 엣지 1회만 — 지속 시 2번째는 홀더 15초 재발화가 담당 (2026-08-26 사용자: 총 2회)
            //   ※ 연속 발령의 학생 대면 TTS·멘트는 홀더가 120s 쿨다운으로 억제 (2026-09-29 — 판정·교사 이력은 그대로)
            val topicRefire = fn == "topic_focus" && lv == 2 && prev == 2 && sum90FreshZero && !holdGT
            // 발언독점 지속 재발령 (2026-10-14 사용자): 누적 점유율이 경고선 위에 머무는 동안 2분마다
            // 현재 레벨로 재발령하되 단계당 상한 포함(사용자 2차 지시: "120초마다 말고 단계별 최대
            // 두번") — 에지+재발령 합산 레벨별 2회/단계(redCapOk·ylCapOk 공용, 단계 전환 시 리셋).
            // 출력 사다리는 그대로(🟡=교사 이력만, 🔴=학생 TTS). TTS·STT 홀드 중엔 보류(레벨 동결 값이라)
            val monoRefire = fn == "gini_dominance" && lv >= 1 && prev >= 1 && !holdGT &&
                lf != null && now - lf.second >= MONO_REFIRE_MS && redCapOk && ylCapOk
            if (edge || topicRefire || mutedEdge || monoRefire) {
                if (fn == "topic_focus") sum90FreshZero = false
                if (lv == 2 && (edge || monoRefire)) synchronized(redRefires) { redRefires[fn] = redCount + 1 }
                if (lv == 1 && (edge || monoRefire) && fn == "gini_dominance")
                    synchronized(redRefires) { yellowFires[fn] = (yellowFires[fn] ?: 0) + 1 }
                lastFire[fn] = lv to now
                val why = when (fn) {
                    "gini_dominance" -> "누적 발화점유 ${"%.0f".format(topShare * 100)}% ≥ ${"%.0f".format((if (lv == 1) mWarn else mRed) * 100)}% (단계 $stage, 최다발화 $topSp)"
                    "neglect" -> "$worstSp: $worstInfo"
                    "question_prompt" -> "의문문 ${"%.0f".format(qGap)}s 미감지"
                    "topic_focus" -> "sLM 요약 주제 이탈 — 최근 3창 중 ${sum90DriftCount}창 (단계 $stage, 집중도표시 ${topicRatio?.let { "%.2f".format(it) } ?: "-"})"
                    "silence_mgmt" -> "침묵 ${"%.0f".format(silSec)}초 지속"
                    "overlap" -> "동시발화 30초 내 ${ovCnt}회(최장 ${"%.1f".format(ovDur)}초)"
                    "time_mgmt" -> "단계 계획 시간 종료 (계획 ${stageDuration / 60000}분, 단계 $stage)"
                    else -> "큰 목소리 ${"%.0f".format(loudDur)}초 지속(모둠 평균 초과)"
                }
                val target = when (fn) {
                    "neglect" -> worstSp
                    "gini_dominance" -> topSp
                    else -> null
                }
                val iv = Intervention(fn, FN_KO[fn] ?: fn, lv, why, target, now, stage, muted = mutedEdge)
                Log.i(TAG, "[${LV_TAG[lv]}${if (mutedEdge) "·muted" else ""}] ${iv.funcKo} — $why")
                listener?.onIntervention(iv)
            }
            prevLv[fn] = lv
        }

        // 격려 — '잘하고 있을 때' 조기 격려 (단계종료·세션종료는 advanceStage/stop에서)
        // start_sec(기본 30초)부터: 경고 없음(overall==0) + 2명 이상 실제 발화(≥1초)면 즉시 발화.
        // 조건이 계속 안 맞으면 start_fallback_sec(기본 120초)에 무조건 발화(기존 동작 상한 유지).
        if (!encStartFired && encStartSec > 0) {
            val activeSpeakers = talk.count { it.value >= 1000L }
            val goingWell = overall == 0 && activeSpeakers >= 2
            if ((now >= encStartSec * 1000L && goingWell) || now >= encStartFallbackSec * 1000L) {
                encStartFired = true   // 꺼져 있어도 시점은 소진 — 나중에 켰을 때 뜬금없는 시작 격려 방지
                if ("encourage" !in disabledFuncs && !studentFuncsOff) listener?.onEncourage(EncourageKind.START)
            }
        }

        // AI TTS 홀드 중엔 참여·주제 표시값도 직전값 고정 (판정 홀드와 짝)
        if (!ttsHold) { heldGini = g; heldTopicRatio = topicRatio }
        listener?.onSnapshot(Snapshot(
            elapsedMs = now, stageIndex = stageIndex,
            stageName = stageDisplay?.getOrNull(stageIndex) ?: stage, stageRemainMs = stageRemain,
            overall = overall, levels = levels,
            topicPending = tjState == TJ_PENDING && "topic_focus" !in disabledFuncs,
            gini = if (ttsHold) heldGini else g, topicRatio = if (ttsHold) heldTopicRatio else topicRatio,
            silenceSec = silSec, qGapSec = qGap,
            stageDurationMs = stageDuration, totalRemainMs = totalRemain, totalDurationMs = totalPlannedMs(),
            talkMs = HashMap(talk), speakerTopic = speakerTopic,
        ))
    }
}
