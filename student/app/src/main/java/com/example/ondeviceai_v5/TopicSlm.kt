package com.example.ondeviceai_v5

import android.content.Context
import kr.ondevice.classroom.DeviceSettings
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.ai.edge.litertlm.Engine as LiteEngine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.Content
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 온디바이스 sLM(Gemma 4 E2B, .litertlm) 주제흐름 판정 — **실험 전용 계측 코드**.
 *
 * 목적: 30초 창 단위로 최근 대화가 토론 주제 흐름을 유지하는지 sLM으로 판정하는 게
 * 실시간 가능한지(판정 지연 latencyMs) + STT RTF가 밀리지 않는지 측정.
 * ⚠️ 판단단(RuleEngine) 개입 로직에는 절대 연결하지 않음 — 로그/CSV 계측만.
 *
 * 동작:
 *  - 모델: `getExternalFilesDir("slm")/gemma-4-E2B-it.litertlm` — 없으면 전체 비활성 (로그 1줄, 크래시 금지)
 *  - 초기화·추론 모두 단일 스레드 Executor에서만 (같은 세션 인스턴스 동시 접근 금지 — §5-2 준용)
 *  - 이전 판정이 아직 실행 중이면 이번 창은 skip → CSV에 skipped=1 기록 (실시간성 판정의 핵심 지표)
 *  - 결과 CSV: logs/slm_topic_<sessionId>.csv (UTF-8 BOM, UtteranceCsvLogger 스타일)
 *  - 판정 결과는 RuleEngineHolder.eventLogSink로도 한 줄 출력 (메인화면 이벤트 로그)
 */
object TopicSlm {

    private const val TAG = "TopicSlm"
    private const val MODEL_DIR = "slm"

    /** 🧠 교사 cfg 지정 모델 토큰 (파일명 부분일치, "" = 자동) — 다음 startSession 로드부터 반영 (2026-09-14).
     *  교사 상세 화면 모둠별 선택 → cfg slmModel → RuleEngineHolder.applyTeacherConfig가 세팅 */
    @Volatile var preferredModel: String = ""

    // slm/ 폴더의 .litertlm/.task 중 선택 — adb push만으로 모델 교체.
    // 2026-09-03: Gemma 3 4B 승격 — 이름에 "4b" 포함 파일이 있으면 최우선(GPU 체인으로 구동),
    // 없으면 기존대로 최신 수정본 (태블릿에 4b 미설치 상태여도 기존 모델로 동작)
    // 2026-09-14: 교사 지정(preferredModel)이 있으면 그 토큰과 이름이 맞는 파일 최우선 —
    // 휴면 보관용 `.litertlm.off`(E4B 재우기 운영)도 명시 지정 시엔 후보에 포함해 그대로 로드
    private fun findModelFile(dir: File?): File? {
        val pref = preferredModel
        if (pref.isNotBlank() && dir != null) {
            val cand = dir.listFiles { f: File ->
                f.isFile && (f.name.endsWith(".litertlm") || f.name.endsWith(".task") || f.name.endsWith(".litertlm.off"))
            }?.filter { it.name.contains(pref, ignoreCase = true) }
            cand?.maxByOrNull { it.length() }?.let {
                Log.i(TAG, "교사 지정 sLM '$pref' → ${it.name}")
                return it
            }
            Log.w(TAG, "교사 지정 sLM '$pref' 파일 없음 — 자동 선택 폴백")
        }
        val files = dir?.listFiles { f: File -> f.isFile && (f.name.endsWith(".litertlm") || f.name.endsWith(".task")) }
            ?: return null
        // 기본값 E2B 최우선 (2026-09-15) — 구 "최근 수정 파일" 규칙이 9/11 풀세트 일괄 푸시에서
        // 1B(마지막 복사)를 조용히 집어 9/15 파일럿 전체가 1B로 구동된 사고. 라이브 기본 = E2B 명문화.
        return files.filter { it.name.contains("e2b", ignoreCase = true) }.maxByOrNull { it.lastModified() }
            ?: files.filter { it.name.contains("4b", ignoreCase = true) }.maxByOrNull { it.lastModified() }
            ?: files.maxByOrNull { it.lastModified() }
    }
    private const val WINDOW_MS = 30_000L
    private const val MAX_TOKENS = 1024       // 입력+출력 합계 — 3과제(판정·키워드·요약) 출력 여유
    private const val MIN_CHARS = 20          // 창 내 총 글자수 미만이면 판정 skip
    // 요약 전용 게이트 — 판정(MIN_CHARS)보다 높게. 발화 1~2개짜리 창을 요약시키면 1B가
    // 주제어로 그럴듯한 필러를 지어냄(sum30 리플레이 실측 왜곡) → 정보 부족 창은 요약 안 함
    private const val SUM_MIN_CHARS = 60
    private const val SUM_MIN_UTTS = 2
    private const val CSV_HEADER = "winStartMs,winEndMs,nUtts,nChars,skipped,latencyMs,verdict,keywords,summary,raw"

    private data class Utt(val speaker: String, val text: String, val endMs: Long)

    // ── 상태 (세션 단위) ──
    @Volatile private var enabled = false
    @Volatile private var llm: LlmInference? = null
    // 리플레이 전용: 모델명에 "qwen" 있으면 LiteRT-LM 엔진 사용(MediaPipe는 SentencePiece만 → Qwen HF토크나이저 불가)
    @Volatile private var liteEngine: LiteEngine? = null
    @Volatile private var sum30Live = false   // testaudio/sum30_live.txt — 라이브 30초 요약 병행 실험
    @Volatile private var sum90Live = false   // testaudio/sum90_live.txt — 3분 슬라이딩·1분 갱신 요약 실험 (2026-08-23 확정 설계)
    @Volatile private var csvFile: File? = null
    @Volatile private var timer: ScheduledExecutorService? = null
    @Volatile private var timerTask: ScheduledFuture<*>? = null
    private val busy = AtomicBoolean(false)   // 추론 진행 중 여부 (진행 중이면 이번 창 skip)
    private val buffer = ArrayList<Utt>()     // 현재 창에 누적된 발화 (synchronized 접근)
    @Volatile private var windowIdx = 0L      // 지금까지 닫힌 창 개수

    // ── 최근 1분 발화 유지 (sum90 요약·주제판정 재료) ──
    // 구 3분 summarize(#3)·5분 키워드추천(#6)은 2026-08-25 제거 — sum90이 교사요약 담당 [[slm-topic-design-final]]
    // recentUtts 보관 폭 = SUM90_SPAN_MS (요약 span의 원천)
    private val recentUtts = ArrayList<Utt>()          // 요약용 최근 발화 (1분30초 유지, synchronized)

    // ── sum90: 1분 슬라이딩 창 요약 — 30초 갱신, 최근 30초 우선 가중 ──
    //   (2026-08-26 3분→1분30초→1분: latency floor ~13초로 단축. SPAN 60·INTERVAL 30이면 창당
    //    화제어+요약 예산 30초 안에 수납. 초과 시엔 latest-wins가 흡수)
    // 주제이탈·질문유도 판정 재료: 요약+화제어+질문유무를 30초마다 산출.
    // 리플레이 span 스윕용: logs/replay_span.txt("spanMs,intervalMs")로 오버라이드 가능(기본 60000,30000)
    private var SUM90_INTERVAL_MS = 30_000L
    private var SUM90_SPAN_MS = 60_000L
    @Volatile private var lastSum90At = 0L
    // latest-wins 스케줄러: 요약·화제어 각각 대기 슬롯 1개(최신 창) + 인플라이트 1개. 밀리면 낡은 창
    // 버리고 최신만. 우선순위 = 요약 > 화제어 (2026-08-26 사용자). 허용 latency ~20초.
    private data class JudgeTask(val winStart: Long, val winEnd: Long, val utts: List<Utt>, val nChars: Int)
    @Volatile private var pendingSum90: Pair<Long, List<Utt>>? = null
    @Volatile private var pendingJudge: JudgeTask? = null
    private val inferRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    // 추론 전용 단일 스레드 — LlmInference 인스턴스 동시 호출 금지
    private val inferExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TopicSlm-infer").apply { isDaemon = true }
    }

    /** 세션 시작 — 모델 lazy 초기화(파일 있을 때만) + 30초 창 타이머 시작 + CSV 준비 */
    fun startSession(context: Context, sessionId: String) {
        stopSession()   // 이전 세션 타이머 잔존 방지
        val appCtx = context.applicationContext
        val modelFile = findModelFile(appCtx.getExternalFilesDir(MODEL_DIR))
        if (modelFile == null) {
            enabled = false
            Log.i(TAG, "sLM 모델 없음(slm/*.litertlm|*.task) — 주제흐름 판정 비활성")
            return
        }
        enabled = true
        // 실험 플래그: testaudio/sum30_live.txt 존재 시 라이브 30초 창에서 화제어에 더해 요약도 수행
        // (실시간성 검증용 2026-08-17 — 추가 부하로 다음 창 busy skip이 늘어나는지 CSV로 측정)
        sum30Live = File(appCtx.getExternalFilesDir("testaudio"), "sum30_live.txt").exists()
        if (sum30Live) Log.i(TAG, "sum30_live 활성 — 30초 창 요약 병행")
        // 8/24: sum90 기본 활성 — 주제이탈 판정의 본체로 승격 (끄려면 testaudio/sum90_off.txt)
        sum90Live = !File(appCtx.getExternalFilesDir("testaudio"), "sum90_off.txt").exists()
        if (sum90Live) Log.i(TAG, "sum90 활성 — 3분 슬라이딩·1분 갱신 요약 = 주제 판정 재료")
        lastSum90At = 0L
        TopicTiers.ensureLoaded(appCtx)
        synchronized(buffer) { buffer.clear() }
        synchronized(recentUtts) { recentUtts.clear() }
        windowIdx = 0L
        busy.set(false)
        pendingSum90 = null; pendingJudge = null; inferRunning.set(false)   // latest-wins 슬롯 초기화

        // CSV 준비 (UTF-8 BOM — Excel 호환, UtteranceCsvLogger 스타일)
        try {
            val dir = appCtx.getExternalFilesDir("logs") ?: appCtx.filesDir
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "slm_topic_${sessionId.ifBlank { "session" }}.csv")
            if (!f.exists() || f.length() == 0L) {
                f.outputStream().use { out ->
                    out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                    out.write((CSV_HEADER + "\n").toByteArray(Charsets.UTF_8))
                }
            }
            csvFile = f
        } catch (e: Exception) {
            Log.e(TAG, "sLM CSV 생성 실패: $e"); csvFile = null
        }

        // 모델 초기화는 추론 스레드에서 lazy — 실패 시 삼키고 비활성 (크래시 금지)
        // GPU-first: LiteRT GPU→CPU→MediaPipe 체인 + 워밍업 (Mali 오프로드, 2026-08-31)
        inferExecutor.execute { ensureAnyInit(appCtx, modelFile) }

        // 30초 창 타이머 — 매 창 종료 시점에 직전 창 판정
        val sch = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "TopicSlm-timer").apply { isDaemon = true }
        }
        timer = sch
        timerTask = sch.scheduleAtFixedRate({ onWindowClosed() }, WINDOW_MS, WINDOW_MS, TimeUnit.MILLISECONDS)
        Log.i(TAG, "sLM 주제흐름 계측 시작 (30s 창, CSV=${csvFile?.name})")
    }

    /** MediaPipe 초기화 (추론 스레드에서만 호출). 실패 시 비활성 — 크래시 금지.
     *  백엔드 참고(8/7 S9FE 실측): MediaPipe GPU=OpenCL delegate 초기화 실패(Mali 미지원 조합) → CPU 고정.
     *  CPU는 첫 프리필에서 가중치 페이지인 → RAM 여유 필수 (1차 런: 교사앱 동시 실행 중 OOM kill) */
    private fun ensureInit(appCtx: Context, modelFile: File) {
        if (llm != null) return
        try {
            val t0 = System.currentTimeMillis()
            val opts = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelFile.absolutePath)
                .setMaxTokens(MAX_TOKENS)
                .build()
            llm = LlmInference.createFromOptions(appCtx, opts)
            activeBackend = "mediapipe-cpu"
            Log.i(TAG, "sLM 초기화 완료 [mediapipe-cpu] (${System.currentTimeMillis() - t0}ms): ${modelFile.name}")
        } catch (e: Throwable) {
            enabled = false
            Log.e(TAG, "sLM 초기화 실패 — 주제흐름 판정 비활성", e)
        }
    }

    /** 실제 붙은 백엔드 — logcat -s TopicSlm 검증용 + CSV raw 기록 */
    @Volatile private var activeBackend = ""

    /** LiteRT-LM 엔진 초기화 시도 — 성공 시 true. 실패해도 enabled 안 건드림(호출측이 폴백). */
    private fun tryLiteInit(modelFile: File, backend: Backend, label: String): Boolean {
        if (liteEngine != null) return true
        var eng: LiteEngine? = null
        return try {
            val t0 = System.currentTimeMillis()
            eng = LiteEngine(EngineConfig(
                modelPath = modelFile.absolutePath,
                backend = backend,
                maxNumTokens = MAX_TOKENS
            ))
            eng.initialize()
            val initMs = System.currentTimeMillis() - t0
            // 워밍업 1회 — GPU 셰이더 컴파일/가중치 업로드를 세션 첫 창(30s) 밖으로 빼냄.
            // init은 성공했는데 생성이 죽는 조합(Mali 드라이버 편차)도 여기서 걸러 폴백시킴
            val tw = System.currentTimeMillis()
            val conv = eng.createConversation(ConversationConfig(
                samplerConfig = SamplerConfig(1, 1.0, 0.0, 0),
                thinkingConfig = ThinkingConfig(enableThinking = false)
            ))
            try { conv.sendMessage("안녕이라고만 답해.") } finally { conv.close() }
            liteEngine = eng
            activeBackend = "litert-$label"
            Log.i(TAG, "LiteRT-LM 초기화 완료 [litert-$label] (init ${initMs}ms + warmup ${System.currentTimeMillis() - tw}ms): ${modelFile.name}")
            true
        } catch (e: Throwable) {
            runCatching { eng?.close() }   // init 성공 후 워밍업 실패 시 네이티브 자원 회수
            Log.w(TAG, "LiteRT-LM $label 초기화/워밍업 실패 → 폴백: ${e.message}")
            false
        }
    }

    /** 백엔드 통합 디스패치 (추론 스레드에서만 호출) — Mali GPU 오프로드 (2026-08-31).
     *  근거: sLM CPU 점유 82%가 STT 2.8배 지연·발화 14% 드롭의 원인 [[slm-lag-cpu-contention-gpu-plan]].
     *  체인: .litertlm → LiteRT-LM GPU → LiteRT-LM CPU → MediaPipe CPU / .task → MediaPipe만.
     *  강제 오버라이드: slm/backend.txt = "cpu"(LiteRT CPU부터) | "mediapipe"(구 경로 고정). 없으면 GPU 시도. */
    private fun ensureAnyInit(appCtx: Context, modelFile: File) {
        if (llm != null || liteEngine != null) return
        val pref = runCatching {
            File(appCtx.getExternalFilesDir(MODEL_DIR), "backend.txt").readText().trim().lowercase()
        }.getOrDefault("")
        // .litertlm.off(교사 지정으로 깨운 휴면 모델)도 LiteRT 체인으로 — endsWith가 아니라 contains (2026-09-14)
        if (modelFile.name.contains(".litertlm") && pref != "mediapipe") {
            if (pref != "cpu" && DeviceSettings.read(appCtx).tryGpu && tryLiteInit(modelFile, Backend.GPU(), "gpu")) return
            if (tryLiteInit(modelFile, Backend.CPU(), "cpu")) return
            Log.w(TAG, "LiteRT-LM GPU/CPU 모두 실패 → MediaPipe 폴백")
        }
        ensureInit(appCtx, modelFile)   // .task 또는 강제 mediapipe 또는 최종 폴백
    }

    /** 프롬프트 1회 생성 — liteEngine 있으면 LiteRT-LM(Qwen thinking OFF), 아니면 MediaPipe. */
    private fun genOnce(prompt: String): String {
        liteEngine?.let { eng ->
            val conv = eng.createConversation(ConversationConfig(
                samplerConfig = SamplerConfig(1, 1.0, 0.0, 0),   // greedy (topK1·temp0)
                thinkingConfig = ThinkingConfig(enableThinking = false)  // Qwen3 <think> 억제
            ))
            try {
                val msg = conv.sendMessage(prompt)
                return msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
            } finally { conv.close() }
        }
        return llm?.generateResponse(prompt) ?: ""
    }

    /** 단독 스모크 — 세션/STT 없이 순수 sLM 로드·판정 지연 측정.
     *  실행: adb shell am start -n <pkg>/.MainActivity --ez slmSmoke true → logcat TopicSlm 확인 */
    fun smokeTest(context: Context) {
        val appCtx = context.applicationContext
        val modelFile = findModelFile(appCtx.getExternalFilesDir(MODEL_DIR))
        if (modelFile == null) {
            Log.i(TAG, "smoke: 모델 없음(slm/*.litertlm|*.task)")
            return
        }
        enabled = true
        if (RuleEngineHolder.topicTitle.isBlank()) {
            RuleEngineHolder.topicTitle = "AI 면접이나 AI 채용 평가는 공정한가"
        }
        Log.i(TAG, "smoke: 시작 — 대표 30초 창 판정 (모델=${modelFile.name})")
        inferExecutor.execute {
            ensureAnyInit(appCtx, modelFile)
            val fake = listOf(
                Utt("민재", "AI 면접이 사람보다 오히려 공정할 수도 있지 않아?", 5_000),
                Utt("서윤", "근데 학습 데이터가 편향되면 차별이 그대로 반복될 것 같아.", 10_000),
                Utt("도현", "표정 인식 같은 건 장애가 있는 지원자한테 불리할 수 있대.", 15_000),
                Utt("예은", "그러면 평가 기준을 공개하는 조건이 필요하겠다.", 20_000),
                Utt("민재", "책임 소재도 문제야. AI가 떨어뜨리면 누구한테 따지지?", 25_000),
            )
            judge(0, 30_000, fake, fake.sumOf { it.text.length })   // csvFile 없으면 logcat만
            // 2회차 — 가중치 페이지인이 끝난 웜 상태의 정상 지연 측정 (콜드 255s vs 웜 비교)
            val fake2 = listOf(
                Utt("서윤", "결국 사람 면접관도 편견이 있으니까 AI랑 병행하는 게 낫지 않을까?", 35_000),
                Utt("도현", "병행하면 책임을 서로 미룰 수도 있어서 기준을 먼저 정해야 해.", 40_000),
                Utt("예은", "지원자한테 AI 평가 결과에 이의신청할 권리를 주는 것도 방법이야.", 45_000),
                Utt("민재", "좋다, 그럼 우리 입장은 조건부 찬성으로 정리해 보자.", 50_000),
            )
            judge(30_000, 60_000, fake2, fake2.sumOf { it.text.length })
            // 3회차 — sum90(요약+화제어+주제판정) 부하: 라이브 실시간성의 본체 지연 측정 (2026-09-15 E4B 스모크)
            summarize90(60_000, fake + fake2)
        }
    }

    // ── ❓ 주제 심의 판사 (2026-09-05 — 임베딩 이탈 시 sLM 관계추론으로 확정/구제) ──
    // 근거: 9/4 벤치 — 구체적 해결책(벌금) 오탐 구제 4/5 성공. 기각 약점(1/5)은 ❓ 설계로 비용 흡수
    // (판사 오류 = TTS 오발이 아니라 ❓ 표시 지속). 판사 부재·지연·파싱실패 = 기각(fail-open, 8/25 교훈).
    @Volatile private var lastSum90Text = ""
    @Volatile private var lastSum90AtMs = 0L

    // 재료 v2 (2026-09-15 사용자 지시): 요약 대신 원발화 + 교사 맥락.
    // 9/15 실측 — 요약기가 10초 잡담(냉면)과 정상 논의(가격·상품)를 한 문장으로 합성해 판사 재료 오염.
    // 선택지 순서는 "관련 또는 무관" 유지 — 9/15 벤치에서 순서 뒤집기+기본값 무관은 반대 방향
    // 전량 에코(25/25 무관, 9/7 정답 구제까지 반전)를 실측, 순서 조작으로 에코를 못 고침.
    private fun relevancePrompt(topic: String, ctx: String, kws: String, dialog: String) =
        """다음은 학생 모둠 협력학습 토론의 모니터링이다.

[토론 주제] $topic
${if (ctx.isBlank()) "" else "[수업 맥락] $ctx\n"}[교사 등록 키워드] $kws
[최근 대화] (음성인식 전사라 오타·끊김이 있을 수 있다)
$dialog

질문: 위 대화는 이 토론 주제에 대한 활동인가?
판단 기준:
- 주제의 하위 쟁점 논의, 원인 분석, 해결책 제안과 장단점 검토, 기준·규칙 정하기, 주제와 직접 관련된 경험담·예시는 모두 주제 활동이다.
- 주제와 무관한 잡담이나 다른 화제는 주제 활동이 아니다.
'관련'으로 판정하려면 대화와 주제를 잇는 연결고리를 한 문장으로 제시해야 한다. 제시할 수 없으면 '무관'이다.
연결고리는 대화에 실제로 나온 내용이 주제를 직접 다루는 것이어야 한다. '~로 연결될 수 있다', '~에 활용될 수 있다'처럼 가능성을 상상해서 잇는 것은 연결고리가 아니며 '무관'이다.

출력은 정확히 두 줄:
판정: 관련 또는 무관
근거: 연결고리 한 문장"""

    /** 심의 응답 파싱 v3 (2026-09-15 사용자 결정 — 근거 문자열 검사 전면 제거).
     *  구제 인정 2조건: ① 판정 줄 '관련' ② 근거 줄 존재(한 단어 축퇴 차단). 미충족 → 무관/판정불가(=기각).
     *  ⚠ v2의 근거 검사 2종은 모두 E2B 정당 구제를 오인 사살해 제거 (9/15 실측):
     *  · "~수 있다" 상상연결 정규식 — 근거가 학생 발화 인용 시 "인식할 수 있게" 등에 오발동 (오전 벤치)
     *  · 근거 명사 실존 검증 — 판사가 [수업 맥락]·키워드 어휘로 근거를 쓰면(패러프레이즈 정상 동작)
     *    발화 원문에 글자 그대로 없어 판정불가→기각 → 15:34 검증런 🔴 폭주. 벤치(ctx="")는 이 경로 미검증.
     *  1B 전량구제는 모델 사고(E2B 강제 선택으로 해결)였지 파싱으로 막을 문제가 아님 —
     *  에코 재발 백스톱은 RuleEngine 구제 3연속 상한이 담당. */
    private fun parseRelevance(resp: String): Boolean? {
        val lines = resp.lines().map { it.trim() }.filter { it.isNotBlank() }
        val verdictLine = lines.firstOrNull { it.contains("판정") || it.contains("관련") || it.contains("무관") } ?: return null
        if (verdictLine.contains("무관") || verdictLine.contains("관련 없")) return false
        if (!verdictLine.contains("관련")) return null
        // 판정=관련 → 근거 줄이 없으면(한 단어 축퇴 등) 판정불가 → 기각
        val evid = lines.firstOrNull { it.replace("*", "").trimStart().startsWith("근거") }
            ?.substringAfter(":", "")?.trim() ?: ""
        return if (evid.isEmpty()) null else true
    }

    /** 🧪 게이트 스모크 전용 — 판사 입력 요약 주입 (실세션에선 summarize90이 갱신) */
    fun seedSum90ForTest(text: String) { lastSum90Text = text; lastSum90AtMs = 0L }

    /** ❓ 심의: 최근 sum90 요약이 주제 활동인지 sLM 판정 (RuleEngine 🟡 에지에서 홀더 경유 호출).
     *  onResult: true=관련(구제) / false=무관(기각→🟡) / null=판정불가(호출측이 기각 처리).
     *  콜백은 infer 스레드에서 옴. 판정은 slm_topic CSV에 '심의판정'으로 기록 */
    fun judgeRelevance(onResult: (Boolean?) -> Unit) {
        // 재료 = 최근 원발화 (요약 오염 회피, 2026-09-15). 원발화가 없는 경로(스모크/리플레이)만 요약 폴백
        val dialog = synchronized(recentUtts) { recentUtts.joinToString("\n") { it.text } }
            .ifBlank { lastSum90Text }
        val atMs = lastSum90AtMs
        if (!enabled || dialog.isBlank() || (llm == null && liteEngine == null)) { onResult(null); return }
        inferExecutor.execute {
            val topic = RuleEngineHolder.topicTitle.ifBlank { KeywordFixer.keywords().joinToString(" ") }
            val kws = KeywordFixer.keywords().joinToString(", ")
            val t0 = System.currentTimeMillis()
            val resp = runCatching { genOnce(relevancePrompt(topic, RuleEngineHolder.topicContext, kws, dialog)) }.getOrDefault("")
            val v = parseRelevance(resp)
            val tag = when (v) { true -> "구제(관련)"; false -> "기각(무관)"; null -> "판정불가" }
            appendCsv(atMs, atMs, 0, 0, 0, System.currentTimeMillis() - t0, "심의판정", tag, dialog.replace("\n", " ").take(80),
                resp.replace("\n", " / ").take(200))
            Log.i(TAG, "❓심의 → $tag (${System.currentTimeMillis() - t0}ms)")
            onResult(v)
        }
    }

    /** 🧪 주제 구제게이트 벤치 (2026-09-04) — 임베딩 '이탈' 창을 sLM이 정확히 구제/기각하는지 오프라인 측정.
     *  배경: 9/4 실토론서 해결책 구체화(벌금·점수) 구간을 임베딩이 이탈로 오탐 — 유사도 분포가 정탐과
     *  겹쳐 컷 조정으로 분리 불가 → 관계 추론(sLM) 게이트 후보 검증. 프롬프트는 사례 어휘 없이 고정
     *  (리깅 방지 — 8/30 세션으로만 튜닝, 9/4는 홀드아웃 1회 평가 프로토콜).
     *  입력: slm/gate_bench_cases.tsv (id \t 주제 \t 키워드 \t 요약)
     *  출력: slm/gate_bench_result.tsv (id \t 판정 \t ms \t 응답원문 한 줄)
     *  실행: adb shell am force-stop <pkg>; am start -n <pkg>/.MainActivity --ez gateBench true */
    fun gateBench(context: Context) {
        val appCtx = context.applicationContext
        val modelFile = findModelFile(appCtx.getExternalFilesDir(MODEL_DIR))
        if (modelFile == null) { Log.i(TAG, "gateBench: 모델 없음"); return }
        enabled = true
        inferExecutor.execute {
            ensureAnyInit(appCtx, modelFile)
            val dir = appCtx.getExternalFilesDir(MODEL_DIR)
            val casesFile = File(dir, "gate_bench_cases.tsv")
            if (!casesFile.exists()) { Log.w(TAG, "gateBench: cases 없음 — ${casesFile.path}"); return@execute }
            val out = File(dir, "gate_bench_result.tsv")
            out.writeText("id\tverdict\tms\traw\n")
            for (line in casesFile.readLines().filter { it.isNotBlank() }) {
                val c = line.split('\t')
                if (c.size < 4) continue
                val t0 = System.currentTimeMillis()
                // "\n" 이스케이프 복원 (2026-10-13): 라이브 판사 재료는 발화별 개행 — TSV 한 줄에 담긴
                // 멀티라인 dialog를 원형으로 되돌려야 실세션 프롬프트와 동일 (E2B 기기 재심의용)
                val resp = runCatching { genOnce(relevancePrompt(c[1], "", c[2], c[3].replace("\\n", "\n"))) }.getOrElse { "ERR:$it" }
                val ms = System.currentTimeMillis() - t0
                val verdict = when (parseRelevance(resp)) {
                    true -> "관련"; false -> "무관"; null -> "파싱실패"
                }
                out.appendText("${c[0]}\t$verdict\t$ms\t${resp.replace("\t", " ").replace("\n", " / ").take(300)}\n")
                Log.i(TAG, "gateBench ${c[0]} → $verdict (${ms}ms)")
            }
            out.appendText("#DONE\n")
            Log.i(TAG, "gateBench 완료 — ${out.absolutePath}")
        }
    }

    /** 세션 종료 — 타이머 중지 (모델 인스턴스는 다음 세션 재사용을 위해 유지) */
    fun stopSession() {
        timerTask?.cancel(false); timerTask = null
        timer?.shutdownNow(); timer = null
        synchronized(buffer) { buffer.clear() }
    }

    fun awaitPendingSummaries() { inferExecutor.submit {}.get() }

    /** 파이프라인에서 UtteranceEvent 발생 시 발화 누적 (endMs = 세션 경과 ms) */
    fun onUtterance(speaker: String, text: String, endMs: Long) {
        if (!enabled || text.isBlank()) return
        synchronized(buffer) { buffer.add(Utt(speaker, text, endMs)) }
        synchronized(recentUtts) {
            recentUtts.add(Utt(speaker, text, endMs))
            while (recentUtts.isNotEmpty() && recentUtts[0].endMs < endMs - SUM90_SPAN_MS) recentUtts.removeAt(0)
        }
    }

    // ── 30초 창 마감 (타이머 스레드) ──
    private fun onWindowClosed() {
        val winStart = windowIdx * WINDOW_MS
        val winEnd = (windowIdx + 1) * WINDOW_MS
        windowIdx++
        val utts: List<Utt> = synchronized(buffer) { val c = buffer.toList(); buffer.clear(); c }
        val nChars = utts.sumOf { it.text.length }
        if (utts.isEmpty() || nChars < MIN_CHARS) {
            appendCsv(winStart, winEnd, utts.size, nChars, skipped = 1, latencyMs = 0, verdict = "", keywords = "", summary = "", raw = "too_short")
            return
        }
        // latest-wins 큐잉: 이번 창을 대기 슬롯에 (낡은 대기분 덮어씀). 요약·화제어 둘 다 적용, 요약 우선.
        pendingJudge = JudgeTask(winStart, winEnd, utts, nChars)
        if (sum30Live) inferExecutor.execute { summarize30(winStart, winEnd, utts, nChars) }
        if (sum90Live && winEnd - lastSum90At >= SUM90_INTERVAL_MS) {
            lastSum90At = winEnd
            val span = synchronized(recentUtts) { recentUtts.toList() }
            if (span.size >= SUM_MIN_UTTS && span.sumOf { it.text.length } >= SUM_MIN_CHARS) {
                pendingSum90 = winEnd to span
            } else {
                appendCsv(winEnd - SUM90_SPAN_MS, winEnd, span.size, span.sumOf { it.text.length }, 1, 0, "요약90", "", "", "sum_too_short")
            }
        }
        pumpInfer()
    }

    /** latest-wins 펌프 — 인플라이트 1개, 요약 먼저 후 화제어. 끝나면 최신 대기분 재처리 (2026-08-26 사용자) */
    private fun pumpInfer() {
        if (!inferRunning.compareAndSet(false, true)) return   // 이미 처리 중 → 끝날 때 다시 펌프
        pendingSum90?.let { s ->
            pendingSum90 = null
            inferExecutor.execute {
                try { summarize90(s.first, s.second) } finally { inferRunning.set(false); pumpInfer() }
            }
            return
        }
        pendingJudge?.let { j ->
            pendingJudge = null
            inferExecutor.execute {
                try { judge(j.winStart, j.winEnd, j.utts, j.nChars) } finally { inferRunning.set(false); pumpInfer() }
            }
            return
        }
        inferRunning.set(false)
    }

    // 최근 3분 발화에서 빈도 상위 후보 12개 — 간단 조사 제거(교사 워드클라우드 토크나이저의 경량판)
    private val josa = listOf("까지", "부터", "에서", "으로", "이랑", "한테", "처럼",
        "은", "는", "이", "가", "을", "를", "에", "의", "도", "로", "와", "과", "랑", "만", "요")

    // 빈도 폴백용 불용어 — 교사 워드클라우드 목록의 부분집합 + 대명사 (sLM 실패 창의 폴백 잡음 억제)
    private val fallbackStop = setOf(
        "그래서", "그리고", "그런데", "근데", "그러면", "그럼", "그러니까", "그니까", "왜냐하면",
        "그렇지", "그렇게", "이렇게", "어떻게", "그때", "아까", "이제", "지금", "일단", "먼저", "다음",
        "이거", "그거", "저거", "이게", "그게", "저게", "이건", "그건", "저건", "건데",
        "여기", "저기", "거기", "우리", "우리가", "뭔가", "하나", "한번", "나는", "내가", "너는", "니가",
        "그냥", "약간", "조금", "진짜", "정말", "너무", "다시", "되게", "매우", "아주",
        "같아", "같은", "있어", "없어", "있을", "거야", "하면", "해서", "하고", "하는", "있는", "아니", "맞아",
        "아니면", "만든", "대신", "그대", "어때", "좋아", "그래", "맞다",
    )

    private fun topCandidates(span: List<Utt>, n: Int = 12): List<String> {
        val cnt = LinkedHashMap<String, Int>()
        for (u in span) for (raw in u.text.split(Regex("[^가-힣a-zA-Z0-9]+"))) {
            var w = raw
            if (w.length >= 3) for (j in josa) if (w.endsWith(j) && w.length - j.length >= 2) { w = w.dropLast(j.length); break }
            if (w.length < 2) continue
            // 명사만 후보 인정 (2026-09-15 사용자 지시) — 후보 단계에서 걸러 sLM 프롬프트·
            // 부분집합 필터·빈도 폴백·sum90 화제어가 전부 명사 위주가 되게 함
            if (w in fallbackStop || !TopicTiers.nounLike(w)) continue
            cnt[w] = (cnt[w] ?: 0) + 1
        }
        return cnt.entries.sortedByDescending { it.value }.take(n).map { it.key }
    }

    private fun norm(s: String) = s.lowercase().replace(" ", "")

    // ── 화제어 추출 (추론 스레드) — 판정(맞음/틀림) 과제는 폐기 (2026-08-17 사용자 확정).
    //    근거: 축구 잡담 2분 삽입 리플레이 실측 — 1B가 화제어 추출은 정확(손흥민·역전골)하나
    //    주제연관 "판단"은 불가(이탈 4창 중 1창만 틀림, 정상 창 오탐 3건). 이탈 자동 개입은
    //    룰엔진 단독 유지, sLM 화제어는 교사 수동 판단 재료 ([[slm-topic-design-final]])
    private fun judge(winStart: Long, winEnd: Long, utts: List<Utt>, nChars: Int) {
        if (llm == null && liteEngine == null) {   // 엔진 불문 — LiteRT(GPU) 경로도 인정 (2026-08-31)
            appendCsv(winStart, winEnd, utts.size, nChars, 1, 0, "", "", "", "not_ready")
            return
        }
        // ⚠ 주제·키워드·화자명은 프롬프트에서 제외 — 키워드 목록을 주면 앵무새로 되풀이(후보 필터에
        //   전멸, 8/17 실측), 주제를 주면 무관한 창의 출력이 주제 쪽으로 끌려감(축구 창 실측).
        //   추출 과제엔 대화+후보만 있으면 되고 프리필도 준다
        val dialog = utts.joinToString("\n") { it.text }
        val cands = topCandidates(utts, 10)
        val prompt = """
            다음은 학생 모둠의 최근 30초 대화입니다.
            [대화]
            $dialog
            [후보 단어] ${cands.joinToString(", ")}

            후보 단어 중에서 이 대화의 화젯거리를 나타내는 명사만 골라 아래 한 줄 형식으로만 답하세요. 다른 말은 쓰지 마세요.
            화제어: 최대 5개, 쉼표 구분 (사물·개념·행위를 가리키는 명사만 고르세요. 대명사·의문사·지시어와 명사가 아닌 말은 제외. 잡담 소재도 그대로 적되, 아무 대화에나 나오는 일반적인 말은 제외)
        """.trimIndent()
        val t0 = System.currentTimeMillis()
        val raw = try {
            genOnce(prompt)
        } catch (e: Throwable) {
            Log.e(TAG, "sLM 추론 실패", e)
            appendCsv(winStart, winEnd, utts.size, nChars, 0, System.currentTimeMillis() - t0, "?", "", "", "error: ${e.message}")
            return
        }
        val latency = System.currentTimeMillis() - t0
        val lines = raw.trim().lines().map { it.trim() }.filter { it.isNotBlank() }
        fun pick(prefix: String): String {
            val l = lines.firstOrNull { it.replace("*", "").trimStart().startsWith(prefix) } ?: return ""
            return l.replace("*", "").substringAfter(":", "").trim()
        }
        // 화제어: 후보의 부분집합만 인정 (환각 차단). 형식 이탈 시 첫 줄 폴백 — 필터가 잡음을 거름
        val candSet = cands.map { norm(it) }.toSet()
        val slmCloud = pick("화제어").ifBlank { lines.firstOrNull() ?: "" }
            .split(Regex("[,·/]")).map { it.trim() }
            .filter { it.length in 2..20 && norm(it) in candSet && TopicTiers.nounLike(it) }.distinct().take(5)
        // sLM 실패 창(지시문 앵무새 등, 축구 리플레이 실측 20/37) → 빈도 상위 2개 폴백으로
        // 매 창 화제어 보장 (2026-08-17 사용자: 무조건 30초마다). 폴백은 sLM분보다 잡음 약간 많음
        val fallback = slmCloud.isEmpty()
        val cloud = if (!fallback) slmCloud
        else cands.filter { it !in fallbackStop && it.length >= 2 }.take(2)
        if (cloud.isNotEmpty()) TeacherLink.sendSlmCloud(winEnd, cloud)
        val kw = cloud.joinToString("·")
        appendCsv(winStart, winEnd, utts.size, nChars, 0, latency, if (fallback) "화제어빈도" else "화제어", kw, "", raw)
        Log.i(TAG, "sLM [${mmss(winStart)}~${mmss(winEnd)}] 화제어 (${latency}ms) = $kw")
        RuleEngineHolder.eventLogSink?.invoke(
            "🧠 [${mmss(winEnd)}] 화제어 (${"%.1f".format(latency / 1000f)}s)" +
                (if (kw.isBlank()) " — 없음" else ": $kw") + "\n"
        )
    }

    /** 저장된 발화 CSV 리플레이 — 과거 세션 전사를 30초 창으로 묶어 순차 판정 (품질 평가용, 오디오/STT 불필요).
     *  실행: adb shell am start -n <pkg>/.MainActivity --es slmReplay <라벨>
     *  배치용 오버라이드(있으면 우선): logs/replay_src.csv(소스 전사, 세션 필터 없이 전체),
     *  logs/replay_topic.txt(주제 1줄), logs/replay_keywords.txt(키워드 줄단위, 기존 키워드 대체)
     *  — 한글 인자를 셸로 넘길 때 인코딩 깨짐을 피하려고 파일 방식 사용 */
    fun replayFromCsv(context: Context, sessionFilter: String) {
        val appCtx = context.applicationContext
        val modelFile = findModelFile(appCtx.getExternalFilesDir(MODEL_DIR)) ?: run {
            Log.i(TAG, "replay: 모델 없음"); return
        }
        enabled = true
        val logsDir = appCtx.getExternalFilesDir("logs") ?: appCtx.filesDir
        // 주제·키워드: 배치 오버라이드 파일 → 없으면 러너와 같은 testaudio 설정
        val ta = appCtx.getExternalFilesDir("testaudio")
        val topicF = File(logsDir, "replay_topic.txt").takeIf { it.exists() } ?: File(ta, "topic.txt")
        runCatching { topicF.readLines().firstOrNull { it.isNotBlank() }?.trim()?.let { RuleEngineHolder.topicTitle = it } }
        val kwF = File(logsDir, "replay_keywords.txt")
        if (kwF.exists()) {
            runCatching { KeywordFixer.setKeywords(kwF.readLines().map { it.trim() }.filter { it.isNotEmpty() }) }
        } else {
            runCatching { File(ta, "keywords.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { KeywordFixer.addKeyword(it) } }
        }
        // 리플레이 모드: logs/replay_mode.txt — "sum30"=30초 요약, "sum90"=3분 슬라이딩·1분 갱신 요약, 없으면 판정
        val mode = runCatching { File(logsDir, "replay_mode.txt").readText().trim() }.getOrDefault("")
        val sum30 = mode == "sum30"
        val sum90 = mode == "sum90"
        // span 스윕 오버라이드: logs/replay_span.txt = "spanMs,intervalMs" (예: "120000,30000")
        runCatching {
            val parts = File(logsDir, "replay_span.txt").readText().trim().split(",")
            SUM90_SPAN_MS = parts[0].trim().toLong()
            if (parts.size > 1) SUM90_INTERVAL_MS = parts[1].trim().toLong()
            Log.i(TAG, "replay span override: span=$SUM90_SPAN_MS interval=$SUM90_INTERVAL_MS")
        }
        // 소스 전사: replay_src.csv(배치, 필터 없음) → 없으면 utterance_smart.csv에서 sessionId 필터
        val batchSrc = File(logsDir, "replay_src.csv")
        val useBatch = batchSrc.exists()
        val src = if (useBatch) batchSrc else File(logsDir, "utterance_smart.csv")
        if (!src.exists()) { Log.e(TAG, "replay: ${src.absolutePath} 없음"); return }
        try {
            val f = File(logsDir, "slm_replay_$sessionFilter.csv")
            f.outputStream().use { out ->
                out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                out.write((CSV_HEADER + "\n").toByteArray(Charsets.UTF_8))
            }
            csvFile = f
        } catch (e: Exception) { Log.e(TAG, "replay CSV 생성 실패: $e"); return }
        inferExecutor.execute {
            ensureAnyInit(appCtx, modelFile)   // .litertlm(qwen 포함)→LiteRT GPU→CPU, .task→MediaPipe
            val utts = ArrayList<Utt>()
            src.bufferedReader(Charsets.UTF_8).useLines { seq ->
                seq.drop(1).forEach { line ->
                    val c = parseCsvLine(line)
                    val sessionOk = useBatch || c.getOrNull(0)?.removePrefix("﻿") == sessionFilter
                    if (c.size >= 6 && sessionOk && c[5].isNotBlank()) {
                        c[4].toLongOrNull()?.let { end -> utts.add(Utt(c[2], c[5], end)) }
                    }
                }
            }
            if (sum90) {
                val endMs = utts.maxOfOrNull { it.endMs } ?: 0L
                Log.i(TAG, "replay: ${utts.size}발화 sum90(3분 슬라이딩·1분 갱신) 시작 (세션 $sessionFilter)")
                var t = SUM90_INTERVAL_MS
                while (t <= endMs + SUM90_INTERVAL_MS) {
                    val span = utts.filter { it.endMs in (t - SUM90_SPAN_MS) until t }
                    val chars = span.sumOf { it.text.length }
                    if (span.size < SUM_MIN_UTTS || chars < SUM_MIN_CHARS) {
                        appendCsv(t - SUM90_SPAN_MS, t, span.size, chars, 1, 0, "요약90", "", "", "sum_too_short")
                    } else {
                        summarize90(t, span)
                    }
                    t += SUM90_INTERVAL_MS
                }
                Log.i(TAG, "replay: 완료 — ${csvFile?.name}")
                return@execute
            }
            val maxWin = (utts.maxOfOrNull { it.endMs } ?: 0L) / WINDOW_MS
            Log.i(TAG, "replay: ${utts.size}발화 · ${maxWin + 1}창 ${if (sum30) "요약(sum30)" else "판정"} 시작 (세션 $sessionFilter)")
            for (w in 0..maxWin) {
                val ws = w * WINDOW_MS
                val we = ws + WINDOW_MS
                val wu = utts.filter { it.endMs in ws until we }
                val chars = wu.sumOf { it.text.length }
                if (wu.isEmpty() || chars < MIN_CHARS) {
                    appendCsv(ws, we, wu.size, chars, 1, 0, "", "", "", "too_short")
                    continue
                }
                if (sum30) summarize30(ws, we, wu, chars) else judge(ws, we, wu, chars)
            }
            Log.i(TAG, "replay: 완료 — ${csvFile?.name}")
        }
    }

    // ── 키워드 자동생성 (8/24 실험) — 수업 전 1회, 지연 무관. 사용자 구상(생성 앙상블+감독 투표)을
    //    실측 보정한 형태: 생성은 렌즈 5종×3회(다양성), 감독은 sLM 판정이 아니라 **코드 자기일관성
    //    투표(2/3회 등장)** — 1B/E2B 모두 '판정' 과제 신뢰불가 실측(8/17, 6월 strict=전부 아니오).
    //    티어 구분만 lenient 이진 질문(그룹 단위)×3 투표로 sLM에 맡김. 하드 프롬프팅 없음(렌즈는
    //    주제 독립 지시문, 단어 예시 미주입) ──
    // v2 (8/24): 렌즈 5→10종 — 1B는 같은 프롬프트 반복이 거의 동일 출력(투표 무력화 실측)이라
    // 다양성의 원천을 반복이 아닌 관점(렌즈)으로 확보. 전부 주제 독립 지시(하드 프롬프팅 아님)
    private val KEYGEN_LENSES = listOf(
        "이 주제로 학생 모둠이 토론할 때 대화에 나올 핵심 개념·명사",
        "이 주제의 해결책으로 논의될 제도·규칙·평가·절차 관련 어휘",
        "이 문제에 개입하거나 해결해줄 수 있는 사람·역할·기관을 가리키는 명사",
        "이 문제를 일으키는 사람의 행동을 묘사하는 표현 (구어·속어 포함)",
        "이 문제로 손해 보는 사람의 상황·행동을 묘사하는 표현",
        "이 주제의 처벌·제재·보상과 관련된 어휘",
        "이 주제 활동에서 쓰는 도구·기록·증빙 수단을 가리키는 명사",
        "학생들이 이 주제의 경험담을 말할 때 쓸 일상 표현·축약어·속어",
        "이 주제와 같은 뜻이거나 비슷한 뜻의 다른 표현·유의어",
        "이 주제 토론에 특징적인 감정·판단 어휘 (아무 대화에나 나오는 말은 제외)",
    )

    fun keygen(context: Context) {
        val appCtx = context.applicationContext
        val modelFile = findModelFile(appCtx.getExternalFilesDir(MODEL_DIR)) ?: run {
            Log.i(TAG, "keygen: 모델 없음"); return
        }
        enabled = true
        val logsDir = appCtx.getExternalFilesDir("logs") ?: appCtx.filesDir
        val topic = runCatching {
            File(logsDir, "keygen_topic.txt").readLines().firstOrNull { it.isNotBlank() }?.trim()
        }.getOrNull() ?: run { Log.e(TAG, "keygen: logs/keygen_topic.txt 없음"); return }
        val genOnly = runCatching { File(logsDir, "keygen_mode.txt").readText().trim() }.getOrDefault("") == "genonly"
        inferExecutor.execute {
            val t0 = System.currentTimeMillis()
            // qwen(HF토크나이저)은 MediaPipe 로드 불가 → LiteRT-LM 경로. gemma는 MediaPipe 캡 엔진.
            val isQwen = modelFile.name.contains("qwen", ignoreCase = true)
            // v2: keygen 전용 출력 캡 엔진 — 1B가 길이 지시를 무시하고 장광설(30분 소요의 주범)
            // → maxTokens 512로 물리 차단. 본편 엔진(1024)은 닫고, 종료 후 lazy 재생성되게 null
            var capEngine: LlmInference? = null
            if (isQwen) {
                val gpuReady = DeviceSettings.read(appCtx).tryGpu && tryLiteInit(modelFile, Backend.GPU(), "gpu")
                if (!gpuReady && !tryLiteInit(modelFile, Backend.CPU(), "cpu")) {
                    Log.e(TAG, "keygen: LiteRT-LM 초기화 실패"); return@execute
                }
            } else {
                runCatching { llm?.close() }; llm = null
                capEngine = try {
                    LlmInference.createFromOptions(appCtx,
                        LlmInference.LlmInferenceOptions.builder()
                            .setModelPath(modelFile.absolutePath).setMaxTokens(512).build())
                } catch (e: Throwable) { Log.e(TAG, "keygen 캡 엔진 생성 실패", e); return@execute }
            }
            // qwen: LiteRT-LM(genOnce, thinking OFF) / gemma: MediaPipe 캡 엔진
            fun gen(p: String): String = if (isQwen) genOnce(p) else (capEngine?.generateResponse(p) ?: "")
            Log.i(TAG, "keygen v2 시작 — 주제='$topic' 모델=${modelFile.name} 캡=${if (isQwen) "lite1024" else "512"} genOnly=$genOnly")
            val wordRe = Regex("[가-힣a-zA-Z0-9]{2,10}")
            // 1) 렌즈 10종 × 1회 (반복 무의미 실측) → 렌즈별 단어 집합
            val lensSets = KEYGEN_LENSES.mapIndexed { li, lens ->
                val prompt = """
                    토론 주제: $topic
                    과제: $lens 를 최대 25개 나열하세요.
                    규칙: 쉼표로 구분한 단어 목록만 출력. 2글자 이상. 문장·설명 금지.
                """.trimIndent()
                val raw = try { gen(prompt) } catch (e: Throwable) {
                    Log.e(TAG, "keygen 생성 실패 lens=$li", e); ""
                }
                val words = raw.split(Regex("[,·\\n/]"))
                    .mapNotNull { wordRe.find(it.trim())?.value }.filter { it.length >= 2 }.toSet()
                Log.i(TAG, "keygen lens=$li +${words.size}개")
                words
            }
            // 2) v2.1: 교차 투표를 탈락 필터에서 해제 — 렌즈 다양성↑일수록 렌즈 간 겹침↓이라
            //    "2렌즈 이상" 기준이 어휘를 학살(106→9 실측). 후보 전량 채택(헛단어는 판정 무해,
            //    최종 관문은 교사 검토), 다중 렌즈 등장은 정렬 가점으로만 사용
            val count = HashMap<String, Int>()
            lensSets.forEach { st -> st.forEach { w -> count[w] = (count[w] ?: 0) + 1 } }
            val stop = setOf("주제", "토론", "단어", "목록", "예시", "규칙은", "출력")
            val voted = count.keys.filter { it !in stop }
                .sortedByDescending { count[it] }.take(200)
            Log.i(TAG, "keygen 후보 채택 ${voted.size}개")
            // 3) lenient 이진 티어링 — 그룹 10개 × 1회 (디코딩 결정적이라 반복 무의미)
            val t1 = ArrayList<String>()
            if (!genOnly) {
                for (group in voted.chunked(10)) {
                    val prompt = """
                        주제: $topic
                        단어들: ${group.joinToString(", ")}
                        위 단어들 중, 그 단어 하나만 들어도 이 주제 이야기라고 짐작할 수 있는 단어를
                        너그럽게 골라 쉼표로 나열하세요. 확신이 없어도 관련이 깊으면 포함하세요. 목록만 출력.
                    """.trimIndent()
                    val raw = try { gen(prompt) } catch (e: Throwable) { "" }
                    val picked = raw.split(Regex("[,·\\n/]")).map { it.trim() }
                    for (w in group) if (picked.any { it.contains(w) }) t1.add(w)
                }
            }
            val t2 = voted.filter { it !in t1 }
            runCatching {
                File(logsDir, "keygen_tiers.txt").writeText(
                    "T1: ${t1.joinToString(", ")}\nT2: ${t2.joinToString(", ")}\n")
                val csv = StringBuilder("\uFEFFword,lenses,tier\n")
                for (w in voted) csv.append("$w,${count[w]},${if (w in t1) "T1" else "T2"}\n")
                File(logsDir, "keygen_result.csv").writeText(csv.toString())
            }
            runCatching { capEngine?.close() }   // 캡 엔진 정리 — 본편은 다음 사용 시 1024로 재생성 (qwen liteEngine은 유지)
            Log.i(TAG, "keygen v2 완료 (${(System.currentTimeMillis() - t0) / 1000}s) — T1 ${t1.size}·T2 ${t2.size}")
        }
    }

    /** 리플레이 전용 30초 창 요약 (추론 스레드) — replay_mode.txt="sum30"일 때 judge 대신 수행.
     *  교사 리플레이 뷰(30초 단위 훑어보기) 품질 실험용 — 라이브 파이프라인에는 미연결 */
    private fun summarize30(winStart: Long, winEnd: Long, utts: List<Utt>, nChars: Int) {
        if (llm == null && liteEngine == null) {   // 엔진 불문 — LiteRT(GPU) 경로도 인정 (2026-08-31)
            appendCsv(winStart, winEnd, utts.size, nChars, 1, 0, "", "", "", "not_ready")
            return
        }
        // 요약 전용 게이트 — 판정용 too_short(MIN_CHARS)보다 높음. 발화 1~2개로는 요약이 아니라 필러가 나옴
        if (utts.size < SUM_MIN_UTTS || nChars < SUM_MIN_CHARS) {
            appendCsv(winStart, winEnd, utts.size, nChars, 1, 0, "", "", "", "sum_too_short")
            return
        }
        val dialog = utts.joinToString("\n") { it.text }   // 화자 이름·토론 주제 제외 — summarize()와 동일 사유
        val prompt = """
            다음은 학생 모둠 토론의 최근 30초 대화입니다.
            [대화]
            $dialog

            이 30초 대화를 한 문장 30자 이내로 요약하세요.
            대화에 실제로 나온 내용만 쓰고, 학생에 대한 평가나 해석은 쓰지 마세요. 요약만 쓰세요.
        """.trimIndent()
        val t0 = System.currentTimeMillis()
        val raw = try { genOnce(prompt) } catch (e: Throwable) {
            Log.e(TAG, "sLM 30초요약 실패", e)
            appendCsv(winStart, winEnd, utts.size, nChars, 0, System.currentTimeMillis() - t0, "?", "", "", "error: ${e.message}")
            return
        }
        val latency = System.currentTimeMillis() - t0
        val sum = clipSentence(raw, 60)
        appendCsv(winStart, winEnd, utts.size, nChars, 0, latency, "요약30", "", sum, raw)
        Log.i(TAG, "sLM 30초요약 [${mmss(winStart)}~${mmss(winEnd)}] (${latency}ms) — $sum")
    }

    /** sum90 — 최근 1분 슬라이딩 창 요약 (추론 스레드). 30초마다 호출, 최근 30초 대화를 우선 가중.
     *  출력 3필드: 요약(2문장 80자) · 화제어(후보 부분집합, 최근 30초 어휘 가중) · 질문 유무.
     *  질문 유무는 텍스트 어미 규칙이 실토론에서 붕괴(8/23 실측 회수 1%)한 것의 대체 —
     *  CSV verdict "요약90"(질문 없음)/"요약90Q"(질문 있음)로 구분. 화자 이름·토론 주제는
     *  summarize()와 같은 사유(오귀속·주제 견인)로 프롬프트에서 제외 */
    private fun summarize90(atMs: Long, span: List<Utt>) {
        if (llm == null && liteEngine == null) {
            appendCsv(atMs - SUM90_SPAN_MS, atMs, span.size, span.sumOf { it.text.length }, 1, 0, "요약90", "", "", "not_ready")
            return
        }
        val cut = atMs - SUM90_INTERVAL_MS
        val old = span.filter { it.endMs < cut }
        val recent = span.filter { it.endMs >= cut }
        val oldDialog = old.joinToString("\n") { it.text }
        val recentDialog = recent.joinToString("\n") { it.text }
        // 화제어 후보: 최근 30초 발화를 2배 가중(중복 투입)해 빈도 상위가 최근 쪽으로 쏠리게
        val cands = topCandidates(span + recent, 12)
        val prompt = """
            다음은 학생 모둠 토론의 최근 1분 대화입니다. [최근 30초]가 지금 상황입니다.
            [지난 대화]
            $oldDialog
            [최근 30초]
            $recentDialog
            [후보 단어] ${cands.joinToString(", ")}

            아래 세 줄 형식으로만 답하세요. 다른 말은 쓰지 마세요.
            요약: 최근 30초를 중심으로 지금 무슨 이야기 중인지 2문장 80자 이내 (대화에 실제로 나온 내용만, 평가·해석 금지)
            화제어: 지금 화젯거리를 나타내는 명사만 후보 단어에서 최대 5개, 쉼표 구분 (최근 30초 우선)
            질문: [최근 30초]에 서로에게 묻는 질문이 있으면 있음, 없으면 없음
        """.trimIndent()
        val t0 = System.currentTimeMillis()
        val raw = try { genOnce(prompt) } catch (e: Throwable) {
            Log.e(TAG, "sLM sum90 실패", e)
            appendCsv(atMs - SUM90_SPAN_MS, atMs, span.size, span.sumOf { it.text.length }, 0, System.currentTimeMillis() - t0, "요약90", "", "", "error: ${e.message}")
            return
        }
        val latency = System.currentTimeMillis() - t0
        val lines = raw.trim().lines().map { it.trim() }.filter { it.isNotBlank() }
        fun pick(prefix: String): String {
            val l = lines.firstOrNull { it.replace("*", "").trimStart().startsWith(prefix) } ?: return ""
            return l.replace("*", "").substringAfter(":", "").trim()
        }
        val sum = clipSentence(pick("요약").ifBlank { lines.firstOrNull() ?: "" }, 120)
        val candSet = cands.map { norm(it) }.toSet()
        val cloud = pick("화제어").split(Regex("[,·/]")).map { it.trim() }
            .filter { it.length in 2..20 && norm(it) in candSet && TopicTiers.nounLike(it) }.distinct().take(5)
        val hasQ = pick("질문").contains("있")
        val verdict = if (hasQ) "요약90Q" else "요약90"
        appendCsv(atMs - SUM90_SPAN_MS, atMs, span.size, span.sumOf { it.text.length }, 0, latency,
            verdict, cloud.joinToString("·"), sum, raw)
        if (sum.length >= 25) { lastSum90Text = sum; lastSum90AtMs = atMs }   // ❓심의 판사 입력 (2026-09-05)
        // 주제 판정 (8/24): 요약문+화제어에 티어 키워드 겹침 유무 → RuleEngine 연속 카운트
        // (질문 필드는 1B 형식 미준수로 판정 미사용 — CSV 기록만, 8/24 리플레이 실측)
        // 껍데기 요약 가드 (8/24 fair 리플레이 실측): 1B가 "다음은 …요약입니다:" 머리말만 내고
        // 본문이 없는 창은 "0겹침"이 아니라 "데이터 없음" — 판정 보고를 건너뛰어 연속 카운트 오염 방지
        val husk = sum.length < 25 || Regex("^다음은.{0,40}요약").containsMatchIn(sum)   // 8/24: 간격 20→40 (긴 머리말 껍데기 실측)
        // ── 주제 판정 (2026-09-03 v2): 임베딩 기반 2로직 병산 + 사전 매칭 비교 로깅 ──
        //  fit = 단어 임베딩: 요약+화제어의 단어가 교사 키워드와 정확 일치 or 임베딩 유사(≥cut)면 적중 개수
        //  sum = 요약문 임베딩: 요약문 전체 vs 주제문(topicTitle+키워드) 코사인 < cut이면 이탈
        //  실제 개입 축은 slm/topic_mode.txt(fit 기본) 선택. 임베더 모델 없으면 기존 TopicTiers 사전 폴백.
        val judgeText = "$sum ${cloud.joinToString(" ")}"
        val tierHits = TopicTiers.hits(judgeText)                       // 사전 매칭 (임베더 없을 때 폴백)
        // ── 주제 판정 (2026-09-04 v2): EmbeddingGemma 임베딩 — 요약문(sum)+화제어(cloud) 두 축 ──
        // 임베더 있으면 임베딩 판정, 없으면 tierHits 폴백. onSum90Topic은 hits<=1을 이탈로 읽음.
        val emb = if (TopicEmbedder.available()) runCatching { TopicEmbedder.judge(sum, cloud) }.getOrNull() else null
        val effHits = when {
            emb != null -> if (emb.drift) 0 else 5     // 임베딩 이탈=0(hits<=1), 온주제=5
            else -> tierHits                            // 폴백
        }
        if (!husk) {
            LessonOutbox.record(org.json.JSONObject().put("t","topicSample").put("ms",atMs)
                .put("sumSim",emb?.sumSim?.takeIf { it.isFinite() }?.toDouble() ?: -1.0)
                .put("cloudSim",emb?.cloudSim?.takeIf { it.isFinite() }?.toDouble() ?: -1.0)
                .put("drift",effHits<=1).put("mode",TopicEmbedder.mode))
            TeacherLink.sendSlmSummary(atMs, sum)   // 교사 요약칸 — 1분 갱신 슬라이딩 요약
            HistoryStore.addSummary(atMs, sum)      // 학생 대시보드 🕘 이전 요약
            RuleEngineHolder.engine?.onSum90Topic(effHits)
            HistoryStore.addTopicScore(atMs, if (emb != null) "emb-${TopicEmbedder.mode}" else "tier",
                tierHits, emb?.sumSim ?: -1f, effHits <= 1)
        } else Log.w(TAG, "sum90 껍데기 요약 — 판정 스킵: ${sum.take(30)}")
        appendCsv(atMs, atMs, 0, 0, 0, 0, "주제판정", "tier=$tierHits", "",
            "emb=${TopicEmbedder.available()} mode=${TopicEmbedder.mode} " +
                "sumSim=${emb?.let { "%.3f".format(it.sumSim) } ?: "-"} " +
                "cloudSim=${emb?.let { "%.3f".format(it.cloudSim) } ?: "-"} drift=${emb?.drift}")
        Log.i(TAG, "sLM sum90 [${mmss(atMs)}] (${latency}ms, $activeBackend) " +
            "emb=${emb?.let { "sum${"%.2f".format(it.sumSim)}/cloud${"%.2f".format(it.cloudSim)}/drift${it.drift}" } ?: "tier$tierHits"} " +
            "eff=$effHits kw=${cloud.joinToString("·")} — $sum")
    }

    // 중첩 🔴 sLM 확증게이트(overlapGate)·gatePrompt·gateBench는 2026-08-25 제거 —
    // 벤치서 언쟁·욕설 재료 전부 "정상"(🔴 영구차단) 실측. 중첩은 교사 🟡로 캡됨. [[pyannote-overlap-detection]]

    /** 최종요약 결과 — 전체 요약 + 학생별 1~2문장 (2026-09-07) */
    data class FinalResult(val overall: String, val students: List<Pair<String, String>>)

    // 최종요약 전용 토큰 한도 — 라이브 1024와 별개 (세션 끝이라 지연·메모리 여유,
    // 9/7 실측: 통짜 입력 2356tok ≥ 1024로 본 요약이 error 폴백 → 전 구간 미반영이 품질 불만의 원인)
    private const val FINAL_MAX_TOKENS = 4096

    /** 최종요약 전용 모델 — 이름에 4b/e4b 포함 파일 우선, 비활성 보관용 `.litertlm.off`도 허용
     *  (라이브는 E2B를 쓰고 E4B는 .off로 재워두는 운영 — 세션 끝에만 E4B를 깨움) */
    private fun findFinalModelFile(dir: File?): File? {
        val files = dir?.listFiles { f: File ->
            f.isFile && (f.name.endsWith(".litertlm") || f.name.endsWith(".task") || f.name.endsWith(".litertlm.off"))
        } ?: return null
        return files.filter { it.name.contains("4b", ignoreCase = true) }.maxByOrNull { it.length() }
    }

    /** 모둠활동 끝 v2 (2026-09-07) — 세션 전체 요약 + 학생별 한줄 요약을 4B로 생성.
     *  호출 전 홀더가 STT·임베더·캡처를 내려놓음(quiesce) → 여기서 라이브 엔진(E2B)도 닫고
     *  4B 전용 엔진(FINAL_MAX_TOKENS)으로 스왑. 재료 = sum90 요약 이력을 재요약(map)→통합(reduce)
     *  2단으로 토큰 한도 회피. 끝나면 4B도 닫음(다음 세션은 startSession이 라이브 모델 재로드).
     *  완료 콜백은 infer 스레드에서 호출됨(호출측이 UI 스레드 전환). sLM 부재/실패 시 null. */
    fun summarizeFinal(appCtx: Context, roster: List<String>, onDone: (FinalResult?) -> Unit) {
        if (!enabled) {
            Log.w(TAG, "최종요약 스킵 — enabled=$enabled backend=$activeBackend")
            appendCsv(0, 0, 0, 0, 0, 0, "최종요약", "", "", "skip: enabled=$enabled backend=$activeBackend")
            onDone(null); return
        }
        inferExecutor.execute {
            var finalLite: LiteEngine? = null
            var finalLlm: LlmInference? = null
            try {
                // 1) 라이브 엔진 반납 — 4B 로드 전에 GPU/RAM 확보 (실패해도 진행)
                runCatching { liteEngine?.close() }; liteEngine = null
                runCatching { llm?.close() }; llm = null
                // 2) 4B 전용 엔진 로드 (없으면 라이브 모델 파일로 폴백, 그래도 없으면 중단)
                val dir = appCtx.getExternalFilesDir(MODEL_DIR)
                val modelFile = findFinalModelFile(dir) ?: findModelFile(dir)
                if (modelFile == null) {
                    appendCsv(0, 0, 0, 0, 0, 0, "최종요약", "", "", "error: 모델 파일 없음")
                    onDone(null); return@execute
                }
                val tInit = System.currentTimeMillis()
                if (modelFile.name.contains(".litertlm")) {   // .litertlm / .litertlm.off
                    val backends = buildList<Pair<Backend, String>> {
                        if (DeviceSettings.read(appCtx).tryGpu) add(Backend.GPU() to "gpu")
                        add(Backend.CPU() to "cpu")
                    }
                    for (bk in backends) {
                        finalLite = runCatching {
                            LiteEngine(EngineConfig(
                                modelPath = modelFile.absolutePath,
                                backend = bk.first,
                                maxNumTokens = FINAL_MAX_TOKENS
                            )).also { engine ->
                                try {
                                    engine.initialize()
                                } catch (failure: Throwable) {
                                    runCatching { engine.close() }
                                    throw failure
                                }
                            }
                        }.onFailure { Log.w(TAG, "최종요약 4B ${bk.second} init 실패: ${it.message}") }.getOrNull()
                        if (finalLite != null) { activeBackend = "final-litert-${bk.second}"; break }
                    }
                }
                if (finalLite == null && modelFile.name.endsWith(".task")) {
                    finalLlm = runCatching {
                        LlmInference.createFromOptions(appCtx, LlmInference.LlmInferenceOptions.builder()
                            .setModelPath(modelFile.absolutePath).setMaxTokens(FINAL_MAX_TOKENS).build())
                    }.getOrNull()
                    if (finalLlm != null) activeBackend = "final-mediapipe"
                }
                if (finalLite == null && finalLlm == null) {
                    appendCsv(0, 0, 0, 0, 0, 0, "최종요약", "", "", "error: 4B 엔진 init 실패 (${modelFile.name})")
                    onDone(null); return@execute
                }
                Log.i(TAG, "최종요약 엔진 [$activeBackend] init ${System.currentTimeMillis() - tInit}ms: ${modelFile.name}")

                fun gen(prompt: String): String {
                    finalLite?.let { eng ->
                        val conv = eng.createConversation(ConversationConfig(
                            samplerConfig = SamplerConfig(1, 1.0, 0.0, 0),
                            thinkingConfig = ThinkingConfig(enableThinking = false)
                        ))
                        try {
                            val msg = conv.sendMessage(prompt)
                            return msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                        } finally { conv.close() }
                    }
                    return finalLlm?.generateResponse(prompt) ?: ""
                }

                // 3) 전체 요약 — map(구간요약 덩어리 재요약) → reduce(통합). 세션 전 구간 반영이 목적
                //    (9/7 학생 피드백: "일부만 반영" = 구간요약 앞 1500자만 들어가던 구판의 절단)
                val t0 = System.currentTimeMillis()
                val sumRecs = HistoryStore.summaries()
                val chunks = ArrayList<String>()
                val sb = StringBuilder()
                for (s in sumRecs) {
                    if (sb.length + s.text.length > 700 && sb.isNotEmpty()) { chunks.add(sb.toString()); sb.setLength(0) }
                    sb.appendLine(s.text)
                }
                if (sb.isNotEmpty()) chunks.add(sb.toString())
                val material = if (chunks.size <= 2) chunks.joinToString("\n")
                else chunks.mapIndexed { i, c ->
                    gen("다음은 학생 모둠 토론의 구간 요약들입니다 (전체 ${chunks.size}부 중 ${i + 1}부, 시간순).\n$c\n" +
                        "이 부분의 핵심 의견과 논의 흐름을 3문장 이내로 요약하세요.").trim().replace("\n", " ").take(300)
                }.joinToString("\n")
                val raw = gen("""
                    다음은 학생 모둠 토론 한 세션의 흐름 요약입니다 (초반→후반 순).
                    $material

                    이 토론 전체를 아래 두 줄 형식으로 250자 이내 요약하세요. 실제로 나온 내용만 쓰세요.
                    주요 의견: 토론에서 나온 서로 다른 의견·아이디어 2~3개를 ① ② ③ 로 나열
                    마무리: 어떤 결론(합의)로 끝났는지 한 문장
                """.trimIndent())
                // 구조화 출력(주요 의견/마무리)은 줄바꿈 유지 — 교사 '모둠 결과 모아보기'에서 짚어 읽는 용도
                val overall = raw.trim().lines().map { it.trim() }.filter { it.isNotBlank() }
                    .joinToString("\n").take(400)
                appendCsv(0, 0, sumRecs.size, material.length, 0, System.currentTimeMillis() - t0,
                    "최종요약", "", overall, "model=${modelFile.name} chunks=${chunks.size} $raw")
                Log.i(TAG, "최종 요약 (${System.currentTimeMillis() - t0}ms, $activeBackend) — $overall")

                // 4) 학생별 1~2문장 요약 (생기부 참고용, 2026-09-07 사용자) — 본인 발화만 재료로
                val utts = HistoryStore.utterances()
                val students = roster.filter { it.isNotBlank() }.map { name ->
                    val mine = utts.filter { it.speaker == name }.map { it.text }
                    if (mine.isEmpty()) return@map name to "발언 기록이 없어요."
                    var joined = mine.joinToString(" / ")
                    if (joined.length > 1200) {   // 고르게 샘플링 — 앞부분만 잘라 넣으면 후반 기여가 사라짐
                        val step = mine.size.toFloat() / (1200f / (joined.length.toFloat() / mine.size))
                        joined = mine.filterIndexed { i, _ -> (i % maxOf(1, step.toInt())) == 0 }
                            .joinToString(" / ").take(1200)
                    }
                    val ts = System.currentTimeMillis()
                    val line = gen("학생 '$name'이(가) 모둠 토론에서 한 발언 모음입니다.\n$joined\n\n" +
                        "이 학생이 토론에서 어떤 의견을 냈고 어떻게 참여했는지 1~2문장(90자 이내)으로 요약하세요. " +
                        "발언에 실제로 나온 내용만 쓰세요.").trim().replace("\n", " ").take(140)
                    appendCsv(0, 0, mine.size, joined.length, 0, System.currentTimeMillis() - ts,
                        "개인요약", name, line, "")
                    name to line
                }.filter { it.second.isNotBlank() }
                onDone(if (overall.isBlank()) null else FinalResult(overall, students))
            } catch (t: Throwable) {
                Log.e(TAG, "최종 요약 실패", t)
                appendCsv(0, 0, 0, 0, 0, 0, "최종요약", "", "", "error: ${t.message}")
                onDone(null)
            } finally {
                // 5) 4B 반납 — 다음 세션은 startSession → ensureAnyInit이 라이브 모델을 새로 올림
                runCatching { finalLite?.close() }
                runCatching { finalLlm?.close() }
                activeBackend = ""
            }
        }
    }

    /** 요약 표시용 절단 — 단어 중간을 자르던 take(n) 대체.
     *  1B가 길이 지시를 안 지켜 초과 출력이 일상(sum30 실측 평균 58~80자) → max 안의 마지막
     *  문장 경계(.!?)에서 자르고, 없으면 마지막 공백에서 자른 뒤 말줄임 표시 */
    private fun clipSentence(raw: String, max: Int): String {
        val s = raw.trim().replace("\n", " ").removePrefix("요약:").trim()
        if (s.length <= max) return s
        val head = s.take(max)
        val sentEnd = head.lastIndexOfAny(charArrayOf('.', '!', '?'))
        if (sentEnd >= max / 2) return head.take(sentEnd + 1)
        val space = head.lastIndexOf(' ')
        return (if (space >= max / 2) head.take(space) else head) + "…"
    }

    /** 간단 CSV 라인 파서 (따옴표 필드 지원) */
    private fun parseCsvLine(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var q = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                q && ch == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                ch == '"' -> q = !q
                ch == ',' && !q -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(ch)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    // ── CSV ──
    @Synchronized private fun appendCsv(
        winStart: Long, winEnd: Long, nUtts: Int, nChars: Int,
        skipped: Int, latencyMs: Long, verdict: String, keywords: String, summary: String, raw: String,
    ) {
        val f = csvFile ?: return
        try {
            fun esc(s: String) = s.replace("\r", " ").replace("\n", " ").replace("\"", "\"\"")
            f.appendText(
                "$winStart,$winEnd,$nUtts,$nChars,$skipped,$latencyMs,$verdict,\"${esc(keywords)}\",\"${esc(summary)}\",\"${esc(raw)}\"\n",
                Charsets.UTF_8,
            )
        } catch (e: Exception) {
            Log.e(TAG, "sLM CSV 기록 실패: $e")
        }
    }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
}
