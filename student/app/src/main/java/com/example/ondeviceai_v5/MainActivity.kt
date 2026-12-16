package com.example.ondeviceai_v5

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import kr.ondevice.classroom.DevicePolicy
import kr.ondevice.classroom.DeviceSettings
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 입력단 ① 파이프라인 (CLAUDE.md §10)
 * 마이크(16kHz mono) → RMS 발화/침묵 감지 → Silero VAD(ECAPA용 세그먼트) →
 * ECAPA 화자식별 ∥ Moonshine STT (병렬, §5-2) → UtteranceEvent 표시 + CSV 로깅 (§4)
 *
 * 스레드 구조:
 *  - 오디오 캡처 스레드: AudioRecord 읽기 + RMS 게이팅 (실시간 침묵 감지는 RMS, §5-4)
 *  - sttExecutor(단일): OfflineRecognizer 전용
 *  - speakerExecutor(단일): Vad + SpeakerEmbeddingExtractor 전용
 *  - eventExecutor(단일): STT/화자 결과 합류 → WAV·CSV·UI
 *  서로 다른 ONNX 세션은 병렬 실행, 같은 세션은 전용 스레드로만 접근 (§5-2)
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val TAG = "OndeviceAIv3"
        const val SAMPLE_RATE = 16000
        const val FRAME_SIZE = 512                    // 32ms @16kHz
        // ── 실시간 세그먼테이션 = RMS 컷 (VAD 폴링 폐기, 백로그 폭주 회피) ──
        // A-CPS 실기기 재생 녹음의 무음 배경이 RMS 0.025 내외였음. 0.01은 전체의
        // 98%를 음성으로 통과시켜 20초 강제컷을 반복했다. 음성 회수를 보수적으로 유지하면서
        // 배경 소음을 제거하도록 0.03으로 상향 (2026-07-21 A-CPS 실측).
        // 0.03은 스피커 재유입 노이즈 플로어(0.021~0.033)와 겹쳐 침묵을 못 봄 — 실측(대학B CPS 21분):
        // 게이트 0.03 → 0.4s+ 침묵 8회(자연 턴컷·침묵관리 전멸), 0.05 → 48회(턴 갭 감지 회복).
        // 발화 프레임 중앙 RMS 0.079와는 여유 있음. 침묵관리가 울린 유일한 런 = 저볼륨 파일럿(플로어<0.03) — 방증.
        const val VOLUME_SPEECH_THRESHOLD = 0.05f     // RMS — '말하는 중' UI 표시 전용 (2026-08-24 세그 판정자에서 제외)
        // 세그먼테이션 판정자 RMS→VAD 전환 (2026-08-24, 8/5 메모리 '다음 카드' 실행):
        // silenceCount를 vadSpeech(isSpeechDetected) 기준으로 카운트. VAD가 minSilence 0.3s 후
        // 꺼지므로 실효 컷 ≈ 0.3s + 디바운스 4프레임(0.13s) ≈ 0.43s. 근거: 8/21 실토론 재전사
        // (VAD 0.3/6s) 회수 22→90%·CER 82→27% — RMS 게이트는 실인원 밀집 대화(발화밀도 93%)에서
        // 발화 절반을 유실(조각화). ⚠️ 백로그 재발 시 이 커밋만 revert (poll 방식 아님 — 상태조회만)
        const val SILENCE_TRIGGER = 4                 // VAD-off 연속 프레임 디바운스 (~0.13s)
        const val PRE_BUFFER_FRAMES = 16              // 발화 시작 직전 ~0.5s 프리버퍼 (첫음절 보존, 화자bleed 최소)
        // 캡처 누적 상한. 6초 하드컷은 연속 낭독(스피커 재유입 노이즈로 침묵 미감지)에서
        // 모든 청크를 문장 한복판에서 자름 — 실측: 대학C 토의 217청크 전부 6.01s, 종결어미 완결 24%.
        // 12초로 올리고 상한 도달 시 하드컷 대신 버퍼 끝쪽 RMS 저점(단어 사이 틈)에서 잘라
        // 나머지를 버퍼에 유지한다(딥컷). 절단 위치 시뮬 그리드서치(2026-07-30, 대학C 녹음)로 확정.
        // 8/24: 12→6s. VAD 판정자 전환으로 "침묵 미감지 연속 낭독" 전제가 해소됐고,
        // 구글 STT 그리드(6s/0.3=CER 24.6% 최적, 12s+ 열화·13s+ 크래시)와 8/21 재전사 실측 정렬.
        // 딥컷(저점 절단)은 유지 — 6s 도달 시에도 단어 틈에서 자름 (실토론 27분에 3회뿐)
        const val MAX_SPEECH_SAMPLES_HARD = SAMPLE_RATE * 6
        // 캡 도달 시 저점 탐색 범위 — 버퍼 끝에서 뒤로 이 길이 안의 최저 RMS 지점에서 절단
        const val CAP_DIP_BACK_SAMPLES = SAMPLE_RATE * 2
        // rmsLowPoint 탐색 반경 — ±0.5s는 틈을 자주 놓침(시뮬 딥깊이 0.40 vs 1.0s 0.37)
        const val DIP_SEARCH_SAMPLES = SAMPLE_RATE          // ±1.0s
        // ── 화자전환점 절단 (2026-07-30 마이크 도메인 시뮬 그리드서치 strict 확정) ──
        // 청크가 화자 전환을 걸치면 앞사람 꼬리+내 문장+뒷사람 머리가 섞여 경계 발화가
        // 훼손·유실됨 (실측: 전환점 절단으로 whisper proxyCER 33.7→25.8%, 화자 80.8→85.9%).
        // top 화자가 SMART_PERSIST 윈도우 이상 지속 + 스무딩 1-2등 마진 ≥ SMART_MARGIN인
        // 전환에서만 절단 (스퓨리어스 컷 방지), 절단점은 ±0.5s RMS 저점으로 스냅.
        const val SMART_SMOOTH_K = 5                        // 윈도우 점수 중앙값 필터 폭
        const val SMART_PERSIST = 5                         // 전환 확정 지속 윈도우 수 (1.25s)
        const val SMART_MARGIN = 0.10f                      // 스무딩 후 1-2등 점수차 하한
        const val SMART_SNAP_SAMPLES = SAMPLE_RATE / 2      // 전환점 → RMS 저점 스냅 반경
        // ── 실시간 화자전환컷 (2026-08-05) — 연속발화에서 12s 딥컷을 기다리지 않고
        // 전환 확정 시 캡처를 조기 배출. 확정 기준은 닫힌 버퍼용 cutPointsSpeaker와 동일
        // (top 변경 + SMART_PERSIST(1.25s) 지속 + SMART_MARGIN, RMS 저점 스냅).
        // ⚠️ 절단 빈도 증가로 경계 유실·전사 정확도 저하 가능(사용자 인지) — 문제 시
        // 이 커밋만 되돌릴 것 (VAD 침묵감지 커밋과 분리됨)
        const val LIVE_CUT_MIN_BUF = SAMPLE_RATE * 3        // 분석 시작 최소 버퍼 3s
        const val LIVE_CUT_INTERVAL = SAMPLE_RATE / 2       // 버퍼 0.5s 성장마다 재분석
        const val LIVE_ANALYZE_TAIL = SAMPLE_RATE * 4       // 분석은 버퍼 끝 4s만 (speakerExecutor 부하 제한)
        const val MIN_UTTERANCE_SAMPLES = SAMPLE_RATE / 2   // 화자 등록 최소 길이
        // VAD가 뱉은 세그먼트가 이 길이 미만이면 turn으로 안 보고 폐기 (이중 안전)
        const val MIN_SPEECH_SAMPLES = (SAMPLE_RATE * 0.3f).toInt()   // 0.3s
        // STT 입력 여유 — VAD 세그먼트를 원본에서 앞뒤로 확장(moonshinetest 방식): 첫음절·어미 보존
        const val PRE_PAD_SAMPLES = (SAMPLE_RATE * 0.3f).toInt()      // 앞 0.3s
        const val POST_PAD_SAMPLES = (SAMPLE_RATE * 0.4f).toInt()     // 뒤 0.4s (어미+여유)
        // Google 온디바이스 STT S11 그리드 실측 최적값. 9초보다 6초에서 회수율·CER·지연이
        // 좋았다. STT 청크는 화자전환/중첩 판정으로 추가 분할하지 않는다.
        const val MAX_STT_SAMPLES = SAMPLE_RATE * 6                   // 6s
        // 분할 내부 경계 앞쪽 오버랩 — 경계 음절이 앞뒤 어느 청크에도 온전히 못 들어가 전사 잘림(실측)
        // §5-4 PRE_PAD 원칙을 하위 청크에도 적용. 경계 단어가 중복 전사될 수 있으나 지표에 무해.
        // 0.25→0.4s 증대 (2026-07-30 경계 유실 감사: 절단점이 단어 한복판일 때 0.25s로는 못 살림)
        const val CHUNK_OVERLAP_SAMPLES = (SAMPLE_RATE * 0.4f).toInt()
        // 슬라이딩 화자 분석 (전환 분리 + 중첩 감지) — 현장 튜닝 대상
        const val SLIDE_WIN_SAMPLES = (SAMPLE_RATE * 0.75f).toInt()   // 윈도우 0.75s (화자 식별 최소 길이)
        const val SLIDE_HOP_SAMPLES = (SAMPLE_RATE * 0.25f).toInt()   // hop 0.25s
        // 중첩(동시발화) 감지 — 임베딩 동시상승 기반 (구 F0 이중검출은 FP 35/FN 실측으로 대체)
        // 윈도우 1등 점수가 하한 이상이면서 2등이 1등의 일정 비율 이상으로 따라붙는 상태가
        // 연속되면 두 화자가 동시에 존재하는 것으로 판정 — 현장 튜닝 대상
        // 실측 튜닝 이력: RATIO 0.72는 남성 음색쌍(민준·도윤) 단독 발화에서 FP 폭발(30분 106검출/36트립)
        // → 0.80 복귀. 조각남은 스팬 판정+빈전사 유지가 해결하므로 여기서 완화할 필요 없음
        // ★CAM++판 (2026-10-06): best-match p75 base 0.343→CAM 0.537 비례로 0.35→0.55 (저신뢰 창 동일 분위 배제)
        const val DUAL_TOP_MIN = 0.55f       // 1등 점수 하한 (저신뢰 창 배제)
        const val DUAL_SECOND_RATIO = 0.80f  // 2등/1등 비율 컷
        const val DUAL_MIN_RUN = 3           // 연속 윈도우 수 (3개 ≈ 1.25s 실음성)
        const val DUAL_BRIDGE = 1            // 런 중간 비이중 윈도우 허용 개수 (조각 방지)
        const val OVERLAP_MIN_MS = 500L      // 발화 이벤트에 overlap 플래그 다는 최소 겹침
        const val ENROLL_SEC = 5
        const val DEFAULT_GROUP_ID = "G1"
        const val PERMISSION_REQ = 1
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvVolume: TextView
    private lateinit var tvSpeaking: TextView

    // ── 마이크 음질(SNR) 추적 — 학생 대시보드 표시용 (2026-08-30) ──
    // 발화 프레임 RMS(신호) 대비 비발화 프레임 RMS(배경소음 바닥) 비를 dB로.
    // noiseFloor는 조용한 구간을 빠르게 따라내려가고 천천히 올라오는 추적기(로버스트 바닥).
    private var snrNoiseFloor = 0.004f   // 배경 소음 RMS 바닥 (비발화 프레임 추적)
    private var snrSignalRms = 0f        // 발화 RMS EMA (발화 프레임)
    private lateinit var tvEnrolled: TextView
    private lateinit var tvEvents: TextView
    private lateinit var tvCsvPath: TextView
    private lateinit var tvTopicTitle: TextView
    private lateinit var tvKeywords: TextView
    private lateinit var tvThresholds: TextView
    private lateinit var scrollEvents: ScrollView
    private lateinit var btnSession: Button
    private lateinit var btnTeacherLink: Button
    private lateinit var tvTeacherLinkStatus: TextView
    // 모둠 ID — 기기별 저장 (같은 APK를 여러 태블릿에 깔아도 G1/G2…로 구분, 📡 길게 누르기로 변경)
    private var groupId = DEFAULT_GROUP_ID
    private lateinit var enrollButtons: List<Button>
    private lateinit var verifyButtons: List<Button>   // 🎤 학생 확인 — 등록 버튼과 슬롯 연동 (2026-09-15)
    private lateinit var listenButtons: List<Button>   // 🔊 등록 목소리 미리듣기 — 슬롯 연동 (2026-09-28)
    private lateinit var llBanks: LinearLayout         // 💾 모둠 등록 뱅크 버튼 컨테이너 (2026-09-28)
    @Volatile private var previewPlayer: android.media.MediaPlayer? = null   // 🔊 미리듣기 재생기

    private var vadHelper: VadHelper? = null
    private var speakerHelper: SpeakerHelper? = null
    private var sttHelper: SttHelper? = null
    @Volatile private lateinit var devicePolicy: DevicePolicy
    @Volatile private var googleStt: GoogleSttHelper? = null   // 구글 온디바이스 STT(파이프) — Moonshine 대체
    private val mainExec = java.util.concurrent.Executor { r -> runOnUiThread(r) }
    private var overlapDetector: OverlapDetector? = null
    private var overlapSensor: OverlapSensor? = null   // pyannote 동시발화 센서 (2026-08-24, 판단단 입력)
    private var csvLoggerFixed: UtteranceCsvLogger? = null   // 구 비교실험 필드(현재 미사용)
    private var csvLoggerSmart: UtteranceCsvLogger? = null   // STT 우선: 자연 휴지 + 6s 상한

    private val sttExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val speakerExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val eventExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile private var isRecording = false
    @Volatile private var isEnrolling = false
    @Volatile private var modelsReady = false
    // 세션 재시작(▶ 수업 시작 중복 수신) 시 이전 캡처 루프 종료를 기다렸다가 새 루프를 켜기 위한
    // 핸들 — 같은 VAD/센서 인스턴스에 두 캡처 스레드가 겹치면 SIGSEGV (§5-2)
    @Volatile private var captureThread: Thread? = null

    private val enrollLock = Any()
    private val enrollBuffer = ArrayList<Float>()

    private var sessionId = ""
    private val utteranceSeq = AtomicInteger(0)

    // 백로그 상한 — speakerExecutor가 밀리면 새 세그먼트를 드롭(무한 큐·RAM 폭주·정지 방지)
    private val pendingUtterances = AtomicInteger(0)
    private val maxPendingUtterances = 8

    // 실시간 전환컷 상태 — producer=speakerExecutor, consumer=캡처 스레드.
    // 결과는 (epoch<<32)|cut 패킹. 캡처 스레드는 배출·클리어마다 epoch를 올리므로
    // 스냅샷 이후 버퍼 좌표계가 바뀐 결과(stale)는 epoch 불일치로 폐기됨.
    private val liveCutPending = AtomicBoolean(false)
    private val liveCutResult = AtomicLong(-1L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LessonOutbox.init(this)
        setContentView(R.layout.activity_main)
        DeviceSettings.fitWindow(this)
        DeviceSettings.bind(this, findViewById(R.id.btnDevice), student = true, canChange = {
            !isRecording && !isEnrolling && !finishingLesson && !testRunning
        }) { policy ->
            devicePolicy = policy
            if (modelsReady) showRecognitionMode()
        }

        // 임베더 eager warmup (2026-09-04) — 앱 시작 시 EmbeddingGemma tflite를 미리 로드(콜드 init ~187s는
        // XNNPACK 가중치 pre-packing, 세션 아님·백그라운드). 등록/토론 시작 전에 준비 완료 → 첫 sum90부터
        // 임베딩 판정 가동. 준비 전이면 TopicSlm이 사전 매칭 폴백. 키워드는 cfg 도착 시 onKeywordsChanged로 채움.
        if (!intent.getBooleanExtra("embedSmoke", false)) TopicEmbedder.startSession(this)

        // sLM 단독 스모크 (실험 브랜치): adb shell am start … --ez slmSmoke true → 세션 없이 판정 1건 측정
        // --es slmPref e4b: 교사 지정 모델 강제 (E4B 라이브 스모크용, 2026-09-15 — cfg slmModel과 동일 경로)
        intent.getStringExtra("slmPref")?.let { TopicSlm.preferredModel = it.trim().lowercase() }
        if (intent.getBooleanExtra("slmSmoke", false)) TopicSlm.smokeTest(this)
        // 🧪 주제 구제게이트 벤치 (--ez gateBench true): slm/gate_bench_cases.tsv → result tsv (2026-09-04)
        if (intent.getBooleanExtra("gateBench", false)) TopicSlm.gateBench(this)
        // 🧪 ❓심의 게이트 E2E 스모크 (--ez gateSmoke true, 2026-09-05): 오디오 없이 엔진 세션 + 가짜
        // 요약 주입으로 [이탈→❓→구제→초록] / [이탈→❓→기각→🟡] 두 흐름 검증. logcat RuleEngine/TopicSlm +
        // logs/interventions_gatesmoke.csv 확인. TTS는 음소거
        if (intent.getBooleanExtra("gateSmoke", false)) {
            thread {
                Thread.sleep(3_000)
                RuleEngineHolder.ttsOutputEnabled = false
                RuleEngineHolder.topicTitle = "조별과제에서 무임승차(프리라이더)를 방지하는 효과적인 방법"
                KeywordFixer.setKeywords(listOf("무임승차", "프리라이더", "조별과제", "기여도", "역할분담", "평가", "점수", "규칙"))
                TopicSlm.startSession(this, "gatesmoke")
                RuleEngineHolder.startSession(this, listOf("가", "나", "다", "라"), "gatesmoke")
                android.util.Log.i("GateSmoke", "sLM 로드 대기 75s…")
                Thread.sleep(75_000)
                val e = RuleEngineHolder.engine ?: return@thread
                android.util.Log.i("GateSmoke", "1차: 벌금 요약(구제 기대) 주입 + 이탈 보고")
                TopicSlm.seedSum90ForTest("벌금이 획기적인 아이디어라고 생각하며, 돈이 많은 친구들이 벌금을 내고 점수를 얻을 수도 있다는 의견을 제시했다.")
                e.onSum90Topic(0)
                Thread.sleep(40_000)
                android.util.Log.i("GateSmoke", "2차: 밀당 요약(기각→🟡 기대) 주입 + 이탈 보고")
                TopicSlm.seedSum90ForTest("상대방에게 어떻게 말을 걸어야 할지, 밀당하는 방법 등에 대해 이야기하고 있다. 처음에는 부담스럽지 않게 존재감을 유지하다가 익숙해질 때까지 거리를 두는 전략을 설명했다.")
                e.onSum90Topic(0)
                Thread.sleep(40_000)
                android.util.Log.i("GateSmoke", "종료 — interventions_gatesmoke.csv 확인")
                RuleEngineHolder.stopSession()
                TopicSlm.stopSession()
                RuleEngineHolder.ttsOutputEnabled = true
            }
        }
        // 🧪 ❓게이트 풀 리플레이 (--ez gateReplay true, 2026-09-05 / v2 2026-09-07):
        // slm/gate_replay.tsv(원시각\tdrift\t요약[\t화제어·구분])를 12초 간격 주입해 주제 게이트
        // 타임라인을 오디오·STT 없이 압축 재현. drift 열이 "E"면 기기 임베더로 이탈을 라이브 판정
        // (요약→임베딩→❓→판사 전 사슬 재현). slm/gate_replay_topic.txt(1줄=주제, 2줄=키워드 쉼표)로
        // 세션별 주제 지정. 결과 = logs/interventions_gatereplay.csv + slm_topic_gatereplay.csv(심의판정)
        if (intent.getBooleanExtra("gateReplay", false)) {
            thread {
                Thread.sleep(3_000)
                val f = java.io.File(getExternalFilesDir("slm"), "gate_replay.tsv")
                if (!f.exists()) { android.util.Log.w("GateSmoke", "gate_replay.tsv 없음"); return@thread }
                RuleEngineHolder.ttsOutputEnabled = false
                val tf = java.io.File(getExternalFilesDir("slm"), "gate_replay_topic.txt")
                if (tf.exists()) {
                    val tl = tf.readLines().filter { it.isNotBlank() }
                    RuleEngineHolder.topicTitle = tl.getOrElse(0) { "" }.trim()
                    KeywordFixer.setKeywords(tl.getOrElse(1) { "" }.split(',').map { it.trim() }.filter { it.isNotEmpty() })
                } else {
                    RuleEngineHolder.topicTitle = "조별과제에서 무임승차(프리라이더)를 방지하는 효과적인 방법"
                    KeywordFixer.setKeywords(listOf("무임승차", "프리라이더", "프리라이딩", "조별과제", "팀플", "조원", "팀원",
                        "기여도", "역할분담", "동료평가", "상호평가", "평가", "점수", "발표", "피피티", "자료조사", "책임", "규칙"))
                }
                TopicEmbedder.onKeywordsChanged()   // 주제 벡터를 리플레이 주제로 재구축
                TopicSlm.startSession(this, "gatereplay")
                RuleEngineHolder.startSession(this, listOf("가", "나", "다", "라"), "gatereplay")
                android.util.Log.i("GateSmoke", "리플레이 시작 — 주제='${RuleEngineHolder.topicTitle}' sLM 로드 대기 75s")
                Thread.sleep(75_000)
                val e = RuleEngineHolder.engine ?: return@thread
                for (line in f.readLines().filter { it.isNotBlank() }) {
                    val c = line.split('\t')
                    if (c.size < 3) continue
                    TopicSlm.seedSum90ForTest(c[2])
                    val drift = if (c[1] == "E") {
                        val cloud = c.getOrNull(3)?.split('·')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
                        val r = TopicEmbedder.judge(c[2], cloud)
                        android.util.Log.i("GateSmoke", "임베딩 판정 원시각=${c[0]} sum=${r?.sumSim} cloud=${r?.cloudSim} drift=${r?.drift}")
                        r?.drift == true
                    } else c[1] == "1"
                    e.onSum90Topic(if (drift) 0 else 5)
                    android.util.Log.i("GateSmoke", "리플레이 창 원시각=${c[0]} drift=${if (drift) 1 else 0}")
                    Thread.sleep(12_000)
                }
                Thread.sleep(15_000)
                android.util.Log.i("GateSmoke", "리플레이 종료")
                RuleEngineHolder.stopSession()
                TopicSlm.stopSession()
                RuleEngineHolder.ttsOutputEnabled = true
            }
        }
        // 임베더 스모크 (--ez embedSmoke true): 토크나이저 파리티 + 한국어 주제분리 자기검증 (logcat TopicEmbedder)
        if (intent.getBooleanExtra("embedSmoke", false)) TopicEmbedder.smokeTest(this)
        // sLM 리플레이 (실험 브랜치): --es slmReplay <sessionId> → 과거 전사 CSV를 30초 창으로 재판정
        intent.getStringExtra("slmReplay")?.let { TopicSlm.replayFromCsv(this, it) }
        // sLM 키워드 자동생성 (8/24 실험): --ez slmKeygen true → logs/keygen_topic.txt의 주제로
        // 렌즈 생성×3회 자기일관성 투표 + lenient 이진 티어링 → logs/keygen_tiers.txt (T1:/T2: 형식)
        if (intent.getBooleanExtra("slmKeygen", false)) TopicSlm.keygen(this)
        // 🧪 자동 실행 (--ez autoRun true): 등록(testaudio enroll wav)→완료 대기→대본 재생. 무인 테스트용 (2026-08-26)
        if (intent.getBooleanExtra("autoRun", false)) {
            thread {
                var started = false
                for (i in 0 until 60) {                 // 모델 준비+등록 시작까지 최대 ~30s 재시도
                    if (isRecording) break
                    runOnUiThread { runTestEnroll() }
                    Thread.sleep(500)
                    if (testRunning) { started = true; break }
                }
                if (!started) { runOnUiThread { tvStatus.text = "⚠️ auto-run 등록 시작 실패(모델 미준비?)" }; return@thread }
                while (testRunning) Thread.sleep(500)    // 등록 완료 대기
                Thread.sleep(2000)
                runOnUiThread { runTestPlayback() }      // 대본 재생(세션 시작)
            }
        }
        // 🔇 무음 파일주입 러너 (--ez silentRun true): testaudio의 enroll/scenario를 소리 없이
        // 파이프라인에 직접 투입 (스피커→마이크 재녹음 없음, 고속, TTS 뮤트). CAM++ 화자 테스트용 (2026-10-06)
        if (intent.getBooleanExtra("silentRun", false)) {
            thread {
                for (i in 0 until 120) { if (modelsReady) break; Thread.sleep(500) }
                runOnUiThread { runSilentFileRun() }
            }
        }
        // 🏁 자동 모둠활동끝 (--ei autoFinishMin N): 세션 시작 N분 후 finishGroupActivity 트리거 —
        // 4B 최종요약(quiesce→E4B 로드→map-reduce) 무인 라이브 검증용 (2026-09-15). autoRun과 조합
        val finMin = intent.getIntExtra("autoFinishMin", 0)
        if (finMin > 0) thread {
            while (!isRecording) Thread.sleep(1000)
            Thread.sleep(finMin * 60_000L)
            runOnUiThread {
                Log.i(TAG, "🏁 autoFinishMin=$finMin — 모둠활동끝 자동 트리거")
                RuleEngineHolder.finishGroupActivity()
            }
        }
        // pyannote 중첩 센서 리플레이 (8/24 기기 검증): --es pyannoteReplay <testaudio/의 wav 파일명>
        // → logs/pyannote_replay_<이름>.csv (창별 추론시간 + 스팬 — PC 결과와 타이밍 대조용)
        intent.getStringExtra("pyannoteReplay")?.let { name ->
            thread {
                try {
                    val s = OverlapSensor(assets)
                    try { s.replay(File(getExternalFilesDir("testaudio"), name), getExternalFilesDir("logs") ?: filesDir, name.removeSuffix(".wav")) }
                    finally { s.release() }
                } catch (e: Throwable) { Log.e(TAG, "pyannote 리플레이 실패", e) }
            }
        }
        // AiAi 프로세스 킬 스모크 (--ez killAiai true): Shizuku(adb 권한 위임)로 am force-stop 이 먹는지
        // — 선제 리셋 설계의 관문. (본구현 아님, 스모크만)
        if (intent.getBooleanExtra("killAiai", false)) tryKillAiaiViaShizuku()
        // 🗣 ko 음성 목록 덤프 (--ez listVoices true): 오프라인/온라인·품질 로그 (VoiceList 태그, 2026-08-26)
        if (intent.getBooleanExtra("listVoices", false)) {
            var t: android.speech.tts.TextToSpeech? = null
            t = android.speech.tts.TextToSpeech(this) { status ->
                if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                    val ko = runCatching { t?.voices?.filter { it.locale.language == "ko" } }.getOrNull() ?: emptyList()
                    val off = ko.count { !it.isNetworkConnectionRequired }
                    android.util.Log.i("VoiceList", "=== ko 음성 ${ko.size}개 (오프라인 $off · 온라인 ${ko.size - off}) ===")
                    ko.sortedWith(compareBy({ it.isNetworkConnectionRequired }, { -it.quality })).forEach {
                        android.util.Log.i("VoiceList", "${it.name} | ${if (it.isNetworkConnectionRequired) "온라인" else "오프라인"} | 품질=${it.quality}")
                    }
                }
            }
        }
        // 🔉 TTS 데모 (--ez ttsDemo true): 현재 속도·피치로 개입 멘트 샘플 낭독 (적절성 청취용, 2026-08-26)
        if (intent.getBooleanExtra("ttsDemo", false)) {
            val demo = TtsSpeaker(this)
            val lines = listOf(
                "지금부터 문제 확인 단계를 시작할게요.",
                "여러분, 지금 주제에서 조금 벗어난 것 같아요. 다시 우리 모둠 주제로 돌아가 볼까요?",
                "한 사람이 많이 이야기하고 있어요. 다른 친구들의 생각도 들어 보면 어떨까요?",
            )
            thread {
                for (line in lines) {
                    var ok = false
                    for (i in 0 until 25) { if (demo.speak(line, force = true)) { ok = true; break }; Thread.sleep(300) }
                    if (!ok) break
                    Thread.sleep(6000)   // 문장 사이 간격 (앞 발화 끝나도록 — force=true가 큐 flush)
                }
            }
        }
        // 🔊 목소리 투어 (8/25): --ez voiceTour true [--es voiceTourEngine com.samsung.SMT] →
        // 해당 엔진의 ko 음성 전부로 "음성 N번"+개입 멘트 무한 반복 (사용자 청취 선택용, 앱 종료로 중단)
        if (intent.getBooleanExtra("voiceTour", false)) runVoiceTour(intent.getStringExtra("voiceTourEngine"))

        tvStatus = findViewById(R.id.tvStatus)
        tvVolume = findViewById(R.id.tvVolume)
        tvSpeaking = findViewById(R.id.tvSpeaking)
        tvEnrolled = findViewById(R.id.tvEnrolled)
        tvEvents = findViewById(R.id.tvEvents)
        tvCsvPath = findViewById(R.id.tvCsvPath)
        tvTopicTitle = findViewById(R.id.tvTopicTitle)
        tvKeywords = findViewById(R.id.tvKeywords)
        tvThresholds = findViewById(R.id.tvThresholds)
        scrollEvents = findViewById(R.id.scrollEvents)
        btnSession = findViewById(R.id.btnSession)
        enrollButtons = listOf(
            findViewById(R.id.btnEnroll1),
            findViewById(R.id.btnEnroll2),
            findViewById(R.id.btnEnroll3),
            findViewById(R.id.btnEnroll4),
        )

        enrollButtons.forEachIndexed { i, btn ->
            btn.setOnClickListener { promptEnrollName(i) }
            // 길게 누름 = 등록 삭제 (2026-10-06) — 유령 등록(타 반 잔류·이동 학생) 현장 정리용.
            // 세션 중엔 불가(roster 급변 방지), 확인 다이얼로그 후 명단·recent 원음·버튼 상태 일괄 정리
            btn.setOnLongClickListener { promptDeleteEnroll(i); true }
        }
        // 🎤 학생 확인 (2026-09-15) — 등록 버튼과 슬롯 연동. 등록 전엔 무반응(장난 탭 방지),
        // 등록 후 탭 → markVerified(교사 준비 체크 ②) + 초록 전환으로 학생도 완료 인지
        verifyButtons = listOf(
            findViewById(R.id.btnVerify1),
            findViewById(R.id.btnVerify2),
            findViewById(R.id.btnVerify3),
            findViewById(R.id.btnVerify4),
        )
        verifyButtons.forEachIndexed { i, btn ->
            btn.setOnClickListener {
                val name = enrolledNameAtSlot(i) ?: return@setOnClickListener   // 등록 전 — 아무 변화 없음
                if (RuleEngineHolder.engine == null) return@setOnClickListener  // 세션 시작 전 — 아무 변화 없음
                RuleEngineHolder.toggleVerified(name)                           // 재탭 = 확인 되돌림 (2026-09-15)
                refreshVerifyButtons()
            }
        }
        // 🔊 등록 목소리 미리듣기 (2026-09-28) — 아이가 눌러 자기 등록 원음(5초)을 확인.
        // 세션·등록 중엔 재생 안 함(스피커 재생이 마이크로 재유입 → STT/판단단 오염)
        listenButtons = listOf(
            findViewById(R.id.btnListen1),
            findViewById(R.id.btnListen2),
            findViewById(R.id.btnListen3),
            findViewById(R.id.btnListen4),
        )
        listenButtons.forEachIndexed { i, btn ->
            btn.setOnClickListener { playEnrollPreview(i) }
        }
        // 💾 모둠 등록 뱅크 (2026-09-28) — 등록 원음을 모둠 단위로 저장, 버튼 탭 = 원터치 일괄 재등록
        llBanks = findViewById(R.id.llBanks)
        findViewById<Button>(R.id.btnBankSave).setOnClickListener { promptSaveEnrollBank() }
        refreshBankButtons()
        refreshVerifyButtons()
        btnSession.setOnClickListener {
            if (!isRecording) startSession() else stopSession()
        }
        findViewById<Button>(R.id.btnDashboard).setOnClickListener {
            startActivity(android.content.Intent(this, StudentDashboardActivity::class.java))
        }
        // 교사 대시보드 연결은 수동(버튼 토글) — 대시보드 없이도 세션은 완전 독립 동작
        groupId = getSharedPreferences("settings", MODE_PRIVATE)
            .getString("group_id", DEFAULT_GROUP_ID) ?: DEFAULT_GROUP_ID
        btnTeacherLink = findViewById(R.id.btnTeacherLink)
        tvTeacherLinkStatus = findViewById(R.id.tvTeacherLinkStatus)
        TeacherLink.statusSink = { msg -> runOnUiThread { tvStatus.text = "📡 $msg" } }
        TeacherLink.stateSink = { state -> runOnUiThread { renderTeacherLinkState(state) } }
        TeacherLink.remoteStartSink = { runOnUiThread { handleRemoteStart() } }   // 교사 일괄 시작 (2026-08-24)
        renderTeacherLinkState(TeacherLink.connectionState)
        btnTeacherLink.setOnClickListener { toggleTeacherLink() }
        btnTeacherLink.setOnLongClickListener { promptGroupId(); true }
        findViewById<Button>(R.id.btnTeacherAddress).setOnClickListener { promptTeacherAddress() }
        findViewById<Button>(R.id.btnVoice).setOnClickListener { promptTtsVoice() }
        // 🧪 📇 등록 / ▶️ 대본 버튼은 학생 배포판에서 제거(2026-09-15) — 녹음 재생 경계 문제.
        // runTestEnroll/runTestPlayback 함수 + --ez autoRun 인텐트 경로는 유지(무인 테스트용).
        findViewById<Button>(R.id.btnSetTopic).setOnClickListener { promptTopicTitle() }
        findViewById<Button>(R.id.btnAddKeyword).setOnClickListener { promptAddKeyword() }
        findViewById<Button>(R.id.btnClearKeyword).setOnClickListener {
            KeywordFixer.clearKeywords(); updateKeywordsUi()
        }
        findViewById<Button>(R.id.btnThresholds).setOnClickListener { promptThresholds() }
        applySavedThresholds()   // 앱 재시작에도 로컬 임계치 유지
        updateTopicUi()
        updateKeywordsUi()
        updateThresholdsUi()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQ
            )
        }

        // keygen 단독 실행(--ez slmKeygen)일 땐 sherpa 파이프라인 로드 skip — LiteRT-LM XNNPack
        // 캐시 빌드가 onnxruntime 로드와 동시 실행되면 네이티브 XNNPACK 충돌로 init 데드락(실측). keygen은 sLM만 필요.
        if (!intent.getBooleanExtra("slmKeygen", false)) thread { initModels() }
        else Log.i(TAG, "keygen 단독 모드 — sherpa 파이프라인 로드 skip")
    }

    private fun showRecognitionMode() {
        val name = if (devicePolicy.useSystemSpeech) "Google 기기 내 인식 우선" else "내장 Moonshine"
        tvStatus.text = "모델 준비 완료 · $name"
    }

    private fun initModels() {
        runOnUiThread { tvStatus.text = "모델 로딩 중..." }
        try {
            val moonshineDir = ModelAssets.ensureMoonshineModel(this)
            sttHelper = SttHelper(moonshineDir)
            vadHelper = VadHelper(assets)
            val spk = SpeakerHelper(assets)
            speakerHelper = spk
            overlapDetector = OverlapDetector(spk)
            // pyannote 중첩 센서 — 실패해도 세션은 정상 동작해야 함 (센서 없이 중첩 기능만 무감지)
            try { overlapSensor = OverlapSensor(assets) }
            catch (e: Throwable) { Log.e(TAG, "중첩 센서 초기화 실패 — 중첩 감지 없이 진행", e) }
            csvLoggerFixed = UtteranceCsvLogger(this, "utterance_fixed.csv")
            csvLoggerSmart = UtteranceCsvLogger(this, "utterance_smart.csv")
            modelsReady = true
            runOnUiThread {
                showRecognitionMode()
                tvCsvPath.text = "CSV: fixed/smart 2종 (${csvLoggerFixed?.file?.parent})"
            }
        } catch (e: Exception) {
            Log.e(TAG, "모델 초기화 실패", e)
            runOnUiThread { tvStatus.text = "❌ 모델 초기화 실패: $e" }
        }
    }

    // 🔊 목소리 투어 인스턴스 — onDestroy에서 해제
    private var tourTts: android.speech.tts.TextToSpeech? = null

    /** ko 온디바이스 음성 전체를 "음성 N번 + 개입 멘트"로 무한 순환 재생 (adb --ez voiceTour true, 청취 선택용).
     *  engine 지정 시(예: com.samsung.SMT) 그 엔진의 음성 열거 — 저장은 엔진+이름 세트로 */
    private fun runVoiceTour(engine: String? = null) {
        var t: android.speech.tts.TextToSpeech? = null
        val onInit = android.speech.tts.TextToSpeech.OnInitListener { status ->
            val p = t
            if (status != android.speech.tts.TextToSpeech.SUCCESS || p == null) return@OnInitListener
            tourTts = p
            p.language = java.util.Locale.KOREAN
            p.setSpeechRate(1.15f)   // 실제 개입과 동일 속도
            val voices = runCatching { p.voices }.getOrNull()
                ?.filter { it.locale.language == "ko" && !it.isNetworkConnectionRequired }
                ?.sortedBy { it.name } ?: emptyList()
            if (voices.isEmpty()) { Log.w(TAG, "voiceTour — ko 음성 없음"); return@OnInitListener }
            voices.forEachIndexed { i, v -> Log.i(TAG, "voiceTour 음성 ${i + 1} = ${v.name}") }
            val samples = listOf(
                "여러 친구가 동시에 말하고 있어요. 한 사람씩 차례대로 이야기해 볼까요?",
                "이야기가 주제에서 조금 벗어난 것 같아요. 우리 토론 주제로 다시 돌아와 볼까요?",
                "잠시 조용해졌어요. 방금 나온 아이디어에 대해 찬성 또는 보완 의견을 말해 보세요.",
                "우리 모둠, 좋은 출발이에요! 서로의 생각을 자유롭게 이야기해 보세요.",
            )
            var idx = 0
            fun speakNext() {
                val vi = idx % voices.size
                val si = (idx / voices.size) % samples.size
                p.voice = voices[vi]
                p.speak("음성 ${vi + 1}번. ${samples[si]}",
                    android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "tour_$idx")
                idx++
            }
            p.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    android.os.Handler(mainLooper).postDelayed({ speakNext() }, 1200)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    android.os.Handler(mainLooper).postDelayed({ speakNext() }, 1200)
                }
            })
            runOnUiThread { tvStatus.text = "🔊 목소리 투어(${engine ?: "기본 엔진"}) — ${voices.size}개 음성 순환 재생 중 (앱 종료로 중단)" }
            speakNext()
        }
        t = if (engine.isNullOrBlank()) android.speech.tts.TextToSpeech(this, onInit)
            else android.speech.tts.TextToSpeech(this, onInit, engine)
    }

    /**
     * 🔊 AI 목소리 선택 (2026-08-25 사용자 지시) — 기기의 한국어 온디바이스 음성 목록에서 선택.
     * 항목 탭 = 미리듣기, 저장 = prefs 기록(다음 TTS 생성 시 적용) + 세션 중이면 즉시 교체.
     * 목록 열거·미리듣기는 임시 TextToSpeech 인스턴스 (세션 TTS와 분리, 닫을 때 해제)
     */
    private fun promptTtsVoice() {
        var probe: android.speech.tts.TextToSpeech? = null
        probe = android.speech.tts.TextToSpeech(this) { status ->
            runOnUiThread {
                val p = probe
                if (status != android.speech.tts.TextToSpeech.SUCCESS || p == null) {
                    android.widget.Toast.makeText(this, "TTS 초기화 실패", android.widget.Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                p.language = java.util.Locale.KOREAN
                // 온디바이스 원칙 — 네트워크 필요 음성 제외
                val voices = runCatching { p.voices }.getOrNull()
                    ?.filter { it.locale.language == "ko" && !it.isNetworkConnectionRequired }
                    ?.sortedBy { it.name } ?: emptyList()
                if (voices.isEmpty()) {
                    android.widget.Toast.makeText(this, "한국어 온디바이스 음성이 없어요", android.widget.Toast.LENGTH_LONG).show()
                    p.shutdown(); return@runOnUiThread
                }
                val prefs = getSharedPreferences("settings", MODE_PRIVATE)
                val saved = prefs.getString(TtsSpeaker.PREF_VOICE_KEY, null)
                val labels = voices.mapIndexed { i, v ->
                    "음성 ${i + 1}${if (v.name == saved) " (현재)" else ""} — ${v.name}"
                }.toTypedArray()
                var sel = voices.indexOfFirst { it.name == saved }.coerceAtLeast(0)
                AlertDialog.Builder(this)
                    .setTitle("🔊 AI 목소리 선택 (탭 = 미리듣기)")
                    .setSingleChoiceItems(labels, sel) { _, which ->
                        sel = which
                        p.voice = voices[which]
                        p.speak("안녕하세요! 저는 토론을 도와주는 AI예요.",
                            android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "voice_preview")
                    }
                    .setPositiveButton("저장") { _, _ ->
                        val name = voices[sel].name
                        prefs.edit().putString(TtsSpeaker.PREF_VOICE_KEY, name).apply()
                        RuleEngineHolder.applyTtsVoice(name)   // 세션 중이면 즉시 교체
                        android.widget.Toast.makeText(this, "AI 목소리 저장: 음성 ${sel + 1}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("취소", null)
                    .setOnDismissListener { runCatching { p.stop(); p.shutdown() } }
                    .show()
            }
        }
    }

    // ─── 토론 주제·키워드 등록 (대시보드) ───────────────────────

    private fun promptTopicTitle() {
        val input = EditText(this).apply {
            hint = "토론 주제 (예: 인공지능을 바르게 활용하기 위한 우리 모둠의 규칙)"
            setText(RuleEngineHolder.topicTitle)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("토론 주제 등록")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val topic = input.text.toString().trim()
                RuleEngineHolder.topicTitle = topic
                updateTopicUi()
                TeacherLink.sendHello(
                    speakerHelper?.enrolledNames() ?: emptyList(),
                    topic.ifBlank { KeywordFixer.keywords().joinToString(" · ") },
                )
                tvStatus.text = if (topic.isBlank()) "토론 주제를 비웠습니다"
                                else "✅ 토론 주제 등록 완료"
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun updateTopicUi() {
        tvTopicTitle.text = RuleEngineHolder.topicTitle.takeIf { it.isNotBlank() }
            ?.let { "토론 주제: $it" } ?: "토론 주제: 미등록"
    }

    /** 키워드 등록 버튼 → 입력 다이얼로그 → KeywordFixer에 런타임 등록 */
    private fun promptAddKeyword() {
        val input = EditText(this).apply { hint = "주제 키워드 (예: 딥페이크)" }
        AlertDialog.Builder(this)
            .setTitle("주제 키워드 등록")
            .setView(input)
            .setPositiveButton("등록") { _, _ ->
                val kw = input.text.toString().trim()
                if (KeywordFixer.addKeyword(kw)) {
                    updateKeywordsUi()
                    tvStatus.text = "✅ 키워드 등록: $kw"
                } else {
                    tvStatus.text = "⚠️ 등록 실패 (2글자 이상·중복 아님)"
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun updateKeywordsUi() {
        val ks = KeywordFixer.keywords()
        tvKeywords.text = if (ks.isEmpty()) "키워드: 없음"
                          else "키워드(${ks.size}): ${ks.joinToString(", ")}"
    }

    // ─── 임계치 로컬 등록 (교사 미연결 테스트용 · 교사 cfg가 오면 그쪽이 우선) ───
    private fun applySavedThresholds() {
        val p = getSharedPreferences("local_thresholds", MODE_PRIVATE)
        if (!p.contains("silenceRedSec")) return
        RuleEngineHolder.applyTeacherConfig(
            null, null, null,
            p.getInt("silenceRedSec", 20),
            p.getFloat("giniThr", 0.25f),
            p.getFloat("topicCut", 0.50f),
        )
    }

    private fun updateThresholdsUi() {
        // 교사 cfg가 왔으면 그 값 우선 표시, 없으면 로컬 설정, 그것도 없으면 기본값
        val cs = RuleEngineHolder.cfgSilenceRedSec; val cg = RuleEngineHolder.cfgGiniThr; val ct = RuleEngineHolder.cfgTopicCut
        if (cs != null || cg != null || ct != null) {
            tvThresholds.text = "임계치(교사): 침묵 ${cs ?: 20}s · 지니 ${"%.2f".format(cg ?: 0.40f)} · 주제 ${"%.2f".format(ct ?: 0.50f)}"
            return
        }
        val p = getSharedPreferences("local_thresholds", MODE_PRIVATE)
        tvThresholds.text = if (!p.contains("silenceRedSec")) "임계치: 기본값 (교사 미연결 시 여기서 설정)"
        else "임계치: 침묵 ${p.getInt("silenceRedSec", 20)}s · 지니 ${"%.2f".format(p.getFloat("giniThr", 0.25f))} · 주제 ${"%.2f".format(p.getFloat("topicCut", 0.50f))}"
    }

    /** 교사 cfg 반영 후 학생 초기화면 표시 갱신 (topic·keyword·임계치) */
    private fun refreshConfigUi() {
        updateTopicUi(); updateKeywordsUi(); updateThresholdsUi()
    }

    override fun onResume() {
        super.onResume()
        RuleEngineHolder.onConfigApplied = { runOnUiThread { if (!isFinishing && !isDestroyed) refreshConfigUi() } }
        refreshConfigUi()   // 대시보드 등에서 돌아오면 최신 교사 설정 반영
        refreshVerifyButtons()   // 🎤 대시보드 패널에서 확인한 학생 반영 (2026-09-15)
        RuleEngineHolder.reportReadyState()   // Shizuku 기동/권한 변화 재확인 — 교사 준비 체크 ④ (2026-09-15)
    }

    override fun onPause() {
        super.onPause()
        if (RuleEngineHolder.onConfigApplied != null) RuleEngineHolder.onConfigApplied = null
    }

    /** 임계치 슬라이더 다이얼로그 → RuleEngineHolder에 로컬 반영 (교사 대시보드 슬라이더와 동일 3종) */
    private fun promptThresholds() {
        val prefs = getSharedPreferences("local_thresholds", MODE_PRIVATE)
        val d = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
        }
        fun slider(steps: Int, initialStep: Int, valueText: (Int) -> String): () -> Int {
            val label = TextView(this).apply {
                setTextColor(Color.parseColor("#33475B")); textSize = 13f
                setPadding(0, (10 * d).toInt(), 0, 0)
            }
            val bar = SeekBar(this).apply { max = steps; progress = initialStep.coerceIn(0, steps) }
            label.text = valueText(bar.progress)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { label.text = valueText(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            panel.addView(label); panel.addView(bar)
            return { bar.progress }
        }
        val silGet = slider(55, prefs.getInt("silenceRedSec", 20) - 5) { "침묵 개입 시간: ${5 + it}초  (짧을수록 민감)" }
        val giniGet = slider(85, ((prefs.getFloat("giniThr", 0.25f) - 0.10f) * 100).toInt()) {
            "발언독점 지니 임계: %.2f  (낮을수록 민감)".format(0.10f + it / 100f)
        }
        val topicGet = slider(85, ((prefs.getFloat("topicCut", 0.50f) - 0.10f) * 100).toInt()) {
            "주제 적합 컷: %.2f  (높을수록 민감)".format(0.10f + it / 100f)
        }
        AlertDialog.Builder(this)
            .setTitle("임계치 설정 (로컬 · 교사 미연결 테스트용)")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("취소", null)
            .setPositiveButton("적용") { _, _ ->
                val sil = 5 + silGet()
                val gini = 0.10f + giniGet() / 100f
                val topicCut = 0.10f + topicGet() / 100f
                prefs.edit().putInt("silenceRedSec", sil).putFloat("giniThr", gini).putFloat("topicCut", topicCut).apply()
                RuleEngineHolder.applyTeacherConfig(null, null, null, sil, gini, topicCut)
                updateThresholdsUi()
                tvStatus.text = "✅ 임계치 적용: 침묵 ${sil}s · 지니 ${"%.2f".format(gini)} · 주제 ${"%.2f".format(topicCut)}"
            }.show()
    }

    // ─── 🎤 학생 확인 버튼 (2026-09-15 준비 체크 ② — 등록 슬롯 연동) ───────────

    /** 슬롯의 등록된 이름 — 버튼 라벨이 실제 등록 명단(SpeakerHelper)에 있을 때만 유효.
     *  수동 등록·🧪 러너 등록 모두 성공 시 버튼 라벨을 이름으로 바꾸므로 이 판정이 전 경로 커버 */
    private fun enrolledNameAtSlot(slot: Int): String? {
        val name = enrollButtons[slot].text?.toString().orEmpty()
        return name.takeIf { it.isNotBlank() && speakerHelper?.enrolledNames()?.contains(it) == true }
    }

    /** 확인 버튼 4상태 색: 미등록=회색 "🎤 확인"(무반응) / 등록·세션 전=회색 "🎤 이름"(무반응 —
     *  전사를 보고 확인하는 절차라 세션 시작 후에만 활성, 2026-09-15) / 세션 중=파랑(확인 대기) /
     *  확인됨=초록 ✅ (재탭 시 파랑으로 되돌림) */
    private fun refreshVerifyButtons() {
        val verified = RuleEngineHolder.verifiedNames().toSet()
        val sessionOn = RuleEngineHolder.engine != null
        verifyButtons.forEachIndexed { i, btn ->
            val name = enrolledNameAtSlot(i)
            when {
                name == null -> {
                    btn.text = "🎤 확인"
                    btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFD9DDE3.toInt())
                    btn.setTextColor(0xFF8AA0B4.toInt())
                }
                !sessionOn -> {
                    btn.text = "🎤 $name"
                    btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFD9DDE3.toInt())
                    btn.setTextColor(0xFF8AA0B4.toInt())
                }
                name in verified -> {
                    btn.text = "✅ $name"
                    btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF2E7D32.toInt())
                    btn.setTextColor(0xFFFFFFFF.toInt())
                }
                else -> {
                    btn.text = "🎤 $name 확인"
                    btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1E88E5.toInt())
                    btn.setTextColor(0xFFFFFFFF.toInt())
                }
            }
        }
        refreshListenButtons()   // 🔊 미리듣기 활성 상태도 같은 시점에 갱신 (2026-09-28)
    }

    // ─── 화자 등록 ───────────────────────────────────────────────

    /** 등록 버튼 길게 누름 → 등록 삭제 (2026-10-06) — 유령 등록(타 반 잔류·모둠 이동) 현장 정리.
     *  세션 중엔 불가(판단단 roster 급변·소외 오탐 방지). 삭제 = SpeakerHelper 명단 제거 +
     *  recent 원음·names.txt 슬롯 비움 + 버튼/확인/미리듣기 상태 초기화 + roster 재동기화 */
    private fun promptDeleteEnroll(slot: Int) {
        if (isRecording) { tvStatus.text = "⚠️ 세션 중엔 등록 삭제 불가 — 세션 종료 후 삭제하세요"; return }
        if (isEnrolling) return
        val name = enrolledNameAtSlot(slot) ?: run {
            // 등록 명단엔 없는데 버튼 라벨만 남은 경우(비정상 잔재) — 라벨만 초기화
            val label = enrollButtons[slot].text?.toString().orEmpty()
            if (label.isNotBlank() && label != "학생${slot + 1}") {
                enrollButtons[slot].text = "학생${slot + 1}"
                refreshVerifyButtons()
            }
            return
        }
        AlertDialog.Builder(this)
            .setTitle("등록 삭제")
            .setMessage("'$name' 등록을 삭제할까요?\n(이 태블릿의 화자 명단·등록 원음에서 제거됩니다)")
            .setNegativeButton("취소", null)
            .setPositiveButton("삭제") { _, _ ->
                speakerExecutor.submit {
                    val spk = speakerHelper ?: return@submit
                    spk.remove(name)
                    // recent 원음·names.txt 슬롯 비움 — 💾 뱅크 저장본은 보존(복구 여지)
                    runCatching {
                        val dir = recentBankDir()
                        slotWavFiles(dir, slot).forEach { it.delete() }
                        val f = File(dir, "names.txt")
                        if (f.exists()) {
                            val names = MutableList(enrollButtons.size) { "-" }
                            f.readLines().forEachIndexed { i, l -> if (i < names.size) names[i] = l.trim().ifBlank { "-" } }
                            names[slot] = "-"
                            f.writeText(names.joinToString("\n"))
                        }
                    }
                    runOnUiThread {
                        enrollButtons[slot].text = "학생${slot + 1}"
                        tvEnrolled.text = "등록 명단: ${spk.enrolledNames().joinToString(", ").ifEmpty { "없음" }}"
                        RuleEngineHolder.updateRoster(spk.enrolledNames())   // 판단단 roster 동기화
                        RuleEngineHolder.reportReadyState()                  // 교사 준비 체크 ① 갱신
                        refreshVerifyButtons()
                        tvStatus.text = "🗑️ $name 등록 삭제 완료"
                    }
                }
            }
            .show()
    }

    /** 등록 버튼 클릭 → 이름 입력 다이얼로그 → 확인 시 해당 이름으로 등록 */
    private fun promptEnrollName(slot: Int) {
        if (!modelsReady) {
            tvStatus.text = "모델 로딩 중... 잠시 후 다시 시도하세요"
            return
        }
        if (isEnrolling) return

        val current = enrollButtons[slot].text?.toString().orEmpty()
        val input = EditText(this).apply {
            hint = "이름 입력"
            // 버튼에 이미 등록된 이름이 있으면 기본값으로 채움 (기본 슬롯명은 비움)
            if (current.isNotBlank() && current != "학생${slot + 1}") {
                setText(current)
                setSelection(text.length)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("화자 이름 등록")
            .setMessage("이름 입력 후 [등록 시작]을 누르고 ${ENROLL_SEC}초간 말하세요")
            .setView(input)
            .setPositiveButton("등록 시작") { _, _ ->
                val name = input.text.toString().trim().ifBlank { "학생${slot + 1}" }
                startEnroll(name, slot)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun startEnroll(name: String, slot: Int) {
        if (!modelsReady) return
        if (isEnrolling) return

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQ)
            return
        }

        // 슬롯에 이미 다른 이름이 등록돼 있으면 교체 대상으로 기억 — 재등록 시 명단이
        // 4명을 넘어 증식하던 문제(9월 파일럿 유령 재등록 → 소외 오탐) 수정 (2026-09-27)
        val prevName = enrolledNameAtSlot(slot)
        synchronized(enrollLock) { enrollBuffer.clear() }
        isEnrolling = true
        // 세션 전 등록 (2026-08-24 파일럿: 교사 일괄 시작과 분리) — 세션 마이크가 없으면
        // 등록 전용 경량 캡처를 켠다. 세션 중이면 기존처럼 captureLoop가 enrollBuffer를 채움
        if (!isRecording) startEnrollOnlyCapture()
        tvStatus.text = "🎙️ $name 등록 중... (${ENROLL_SEC}초간 말하세요)"

        thread {
            Thread.sleep(ENROLL_SEC * 1000L)
            isEnrolling = false
            // 등록 중 교사 일괄 시작이 도착했었다면 이제 시작 (2026-08-24)
            if (pendingRemoteStart) {
                pendingRemoteStart = false
                runOnUiThread { if (!isRecording) startSession() }
            }
            val audio = synchronized(enrollLock) {
                val a = enrollBuffer.toFloatArray()
                enrollBuffer.clear()
                a
            }
            if (audio.size < MIN_UTTERANCE_SAMPLES) {
                runOnUiThread { tvStatus.text = "❌ $name 등록 실패 — 음성 없음" }
                return@thread
            }
            try {
                speakerExecutor.submit {
                    val spk = speakerHelper ?: return@submit
                    val ok = spk.enroll(name, audio)
                    // 같은 슬롯 재등록 = 교체: 새 이름 등록 성공 시에만 옛 이름 제거 — 명단이
                    // 슬롯 수(4명)를 넘지 않게 유지, 실패 시엔 기존 등록 그대로 보존
                    if (ok && prevName != null && prevName != name) spk.remove(prevName)
                    // 등록 5초 원음 저장 (2026-09-28) — 🔊 미리듣기·💾 모둠 뱅크 원본
                    if (ok) saveRecentEnrollAudio(slot, name, audio)
                    runOnUiThread {
                        tvStatus.text = if (ok) "✅ $name 등록 완료" else "❌ $name 등록 실패"
                        if (ok) enrollButtons[slot].text = name   // 버튼 라벨도 등록 이름으로
                        tvEnrolled.text = "등록 명단: ${spk.enrolledNames().joinToString(", ").ifEmpty { "없음" }}"
                        RuleEngineHolder.updateRoster(spk.enrolledNames())   // 판단단 roster 동기화
                        refreshVerifyButtons()   // 🎤 확인 버튼 활성(파랑) 전환
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "등록 작업 제출 실패: $e")
            }
        }
    }

    // ── 등록 전용 경량 캡처 (2026-08-24 파일럿: 세션 시작 전 화자 등록) ──
    // captureLoop 없이 마이크→enrollBuffer만. isEnrolling이 꺼지면 스스로 종료·해제.
    // 세션 captureLoop와 동시 실행 불가(호출부에서 !isRecording일 때만 기동).
    @android.annotation.SuppressLint("MissingPermission")
    private fun startEnrollOnlyCapture() {
        thread(name = "enroll-only-capture") {
            try {
                ClassroomMic.open(SAMPLE_RATE, FRAME_SIZE, devicePolicy.preferPcm16).use { mic ->
                    val frame = FloatArray(FRAME_SIZE)
                    while (isEnrolling && !isRecording) {
                        val n = mic.read(frame)
                        synchronized(enrollLock) { for (i in 0 until n) enrollBuffer.add(frame[i]) }
                    }
                }
            } catch (e: RuntimeException) {
                Log.e(TAG, "등록 전용 캡처 실패", e)
                synchronized(enrollLock) { enrollBuffer.clear() }
                runOnUiThread { tvStatus.text = "마이크 연결과 권한을 확인해 주세요." }
            }
        }
    }

    // ─── 등록 음성 뱅크 + 🔊 미리듣기 (2026-09-28) ─────────────────────────
    //
    // enroll_bank/recent/   : 슬롯별 마지막 등록 원음 enroll_N.wav + names.txt(4줄, "-"=빈 슬롯)
    //                         — 🔊 미리듣기와 💾 모둠 저장의 원본. 등록 성공 때마다 갱신
    // enroll_bank/<모둠폴더>/ : 💾로 저장한 모둠 세트(label.txt=표시명, 예: "A학급 G1").
    //                         버튼 탭 = 마이크 없이 저장된 원음으로 4명 일괄 재등록(임베딩 재계산)
    // 슬롯 파일은 enroll_N.wav 단일 또는 enroll_N_0.wav… 복수(세그먼트 시딩용) — 로드 시 이어붙임.
    // 전부 16kHz mono 16bit WAV (WavWriter 산출물과 동일 포맷)

    private fun enrollBankRoot(): File =
        (getExternalFilesDir("enroll_bank") ?: File(filesDir, "enroll_bank")).apply { mkdirs() }

    private fun recentBankDir(): File = File(enrollBankRoot(), "recent").apply { mkdirs() }

    /** 뱅크 폴더 표시명 — label.txt 첫 줄(한글 폴더명 adb push 깨짐 회피), 없으면 폴더명 */
    private fun bankLabel(dir: File): String =
        runCatching { File(dir, "label.txt").readLines().firstOrNull()?.trim() }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: dir.name

    /** 등록 성공 원음을 recent/에 보존 (speakerExecutor 스레드에서 호출) */
    private fun saveRecentEnrollAudio(slot: Int, name: String, audio: FloatArray) {
        if(!RecordingPolicy.allowed()) return
        runCatching {
            val dir = recentBankDir()
            WavWriter.save(File(dir, "enroll_${slot + 1}.wav"), audio, SAMPLE_RATE)
            val names = MutableList(enrollButtons.size) { "-" }
            File(dir, "names.txt").takeIf { it.exists() }?.readLines()
                ?.forEachIndexed { i, l -> if (i < names.size) names[i] = l.trim().ifBlank { "-" } }
            names[slot] = name
            File(dir, "names.txt").writeText(names.joinToString("\n"))
            LessonOutbox.enrollment(slot,name,File(dir,"enroll_${slot+1}.wav"))
        }.onFailure { Log.w(TAG, "등록 원음 저장 실패: $it") }
        // 자동백업 (2026-10-13): recent/는 재등록·다음 차시에 덮여 원음 소실 이력(10/7 1교시)
        // → 등록 성공마다 타임스탬프 사본 append-only 보존. 회수 = adb pull files/enroll_bank/auto
        runCatching {
            val auto = File(enrollBankRoot(), "auto").apply { mkdirs() }
            val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val safe = name.replace(Regex("[^0-9A-Za-z가-힣]+"), "_").take(20)
            WavWriter.save(File(auto, "${ts}_s${slot + 1}_$safe.wav"), audio, SAMPLE_RATE)
        }.onFailure { Log.w(TAG, "등록 자동백업 실패: $it") }
    }

    /** 16kHz mono 16bit PCM WAV → FloatArray. "data" 청크 탐색(RIFF 표준 헤더 가변 대응) */
    private fun readWavPcm(f: File): FloatArray? = runCatching {
        val bytes = f.readBytes()
        if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null
        var pos = 12
        var dataOff = -1; var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = java.nio.ByteBuffer.wrap(bytes, pos + 4, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") { dataOff = pos + 8; dataLen = minOf(len, bytes.size - dataOff); break }
            pos += 8 + len + (len and 1)
        }
        if (dataOff < 0 || dataLen < 2) return null
        val out = FloatArray(dataLen / 2)
        val bb = java.nio.ByteBuffer.wrap(bytes, dataOff, dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in out.indices) out[i] = bb.short / 32768f
        out
    }.onFailure { Log.w(TAG, "WAV 읽기 실패 ${f.name}: $it") }.getOrNull()

    /** 슬롯 원음 파일들 — enroll_N.wav 단일 또는 enroll_N_0.wav… 복수(정렬), 없으면 빈 리스트 */
    private fun slotWavFiles(dir: File, slot: Int): List<File> {
        val re = Regex("enroll_${slot + 1}(_\\d+)?\\.wav")
        return dir.listFiles()?.filter { re.matches(it.name) }?.sortedBy { it.name } ?: emptyList()
    }

    /** 🔊 미리듣기 버튼 상태 — 등록 이름 + recent 원음이 있어야 파랑 활성 표시 */
    private fun refreshListenButtons() {
        if (!::listenButtons.isInitialized) return
        val dir = recentBankDir()
        listenButtons.forEachIndexed { i, btn ->
            val on = enrolledNameAtSlot(i) != null && slotWavFiles(dir, i).isNotEmpty()
            btn.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (on) 0xFF1E88E5.toInt() else 0xFFD9DDE3.toInt()
            )
            btn.setTextColor(if (on) 0xFFFFFFFF.toInt() else 0xFF8AA0B4.toInt())
        }
    }

    /** 🔊 슬롯 미리듣기 — recent 원음을 내장 스피커 강제로 재생 (USB 마이크 출력 하이잭 방지, §TtsSpeaker와 동일) */
    private fun playEnrollPreview(slot: Int) {
        if (isRecording || isEnrolling) { tvStatus.text = "⚠️ 세션·등록 중엔 재생할 수 없어요"; return }
        val name = enrolledNameAtSlot(slot) ?: return   // 미등록 슬롯 — 무반응 (장난 탭 방지)
        val files = slotWavFiles(recentBankDir(), slot)
        if (files.isEmpty()) { tvStatus.text = "⚠️ $name 등록 원음 없음 — 재등록하면 저장돼요"; return }
        runCatching { previewPlayer?.stop() }; runCatching { previewPlayer?.release() }
        previewPlayer = null
        // 복수 파일(세그먼트 시딩)은 순차 재생
        fun playAt(idx: Int) {
            if (idx >= files.size) { tvStatus.text = "✅ $name 목소리 재생 끝"; return }
            val mp = android.media.MediaPlayer()
            previewPlayer = mp
            runCatching {
                mp.setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(files[idx].absolutePath)
                mp.prepare()
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    (getSystemService(AUDIO_SERVICE) as android.media.AudioManager)
                        .getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        ?.let { mp.preferredDevice = it }
                }
                mp.setOnCompletionListener {
                    runCatching { it.release() }
                    if (previewPlayer === mp) { previewPlayer = null; playAt(idx + 1) }
                }
                mp.setOnErrorListener { p, _, _ ->
                    runCatching { p.release() }
                    if (previewPlayer === p) previewPlayer = null
                    true
                }
                mp.start()
                // 볼륨 가드 — USB 마이크가 미디어 볼륨을 가로챈 상태 보정 (TtsSpeaker와 동일 원리)
                val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                val target = RuleEngineHolder.mediaVolumeTarget(
                    am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC))   // 교사 t:"vol" % (2026-10-13)
                if (am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) < target)
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
                tvStatus.text = "🔊 $name 등록 목소리 재생 중…"
            }.onFailure {
                Log.w(TAG, "미리듣기 실패: $it")
                runCatching { mp.release() }
                if (previewPlayer === mp) previewPlayer = null
                tvStatus.text = "❌ 재생 실패"
            }
        }
        playAt(0)
    }

    /** 💾 현재 등록 명단(recent 원음)을 모둠 뱅크로 저장 — 표시명 예: "A학급 G1" */
    private fun promptSaveEnrollBank() {
        if(!RecordingPolicy.allowed()) { tvStatus.text="음성 파일 저장이 꺼져 있습니다";return }
        val recent = recentBankDir()
        val slots = enrollButtons.indices.filter {
            enrolledNameAtSlot(it) != null && slotWavFiles(recent, it).isNotEmpty()
        }
        if (slots.isEmpty()) { tvStatus.text = "⚠️ 저장할 등록 원음이 없어요 — 먼저 학생을 등록하세요"; return }
        val input = EditText(this).apply {
            hint = "모둠 이름 (예: A학급 $groupId)"
            setText("A학급 $groupId")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("모둠 등록 저장")
            .setMessage("현재 등록된 ${slots.size}명의 목소리를 이 이름으로 저장합니다")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val label = input.text.toString().trim().ifBlank { "A학급 $groupId" }
                thread {
                    runCatching {
                        // 폴더명은 ASCII 안전하게 치환, 표시명은 label.txt에 원문 보존
                        val dirName = label.replace(Regex("[^0-9A-Za-z가-힣]+"), "_")
                        val dst = File(enrollBankRoot(), dirName)
                        dst.deleteRecursively(); dst.mkdirs()
                        val names = MutableList(enrollButtons.size) { "-" }
                        slots.forEach { i ->
                            names[i] = enrolledNameAtSlot(i) ?: "-"
                            slotWavFiles(recent, i).forEachIndexed { k, f ->
                                f.copyTo(File(dst, "enroll_${i + 1}_$k.wav"), overwrite = true)
                            }
                        }
                        File(dst, "names.txt").writeText(names.joinToString("\n"))
                        File(dst, "label.txt").writeText(label)
                        runOnUiThread {
                            tvStatus.text = "✅ [$label] ${slots.size}명 저장 완료"
                            refreshBankButtons()
                        }
                    }.onFailure {
                        Log.e(TAG, "모둠 뱅크 저장 실패", it)
                        runOnUiThread { tvStatus.text = "❌ 저장 실패: $it" }
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 뱅크 버튼 행 재구성 — 폴더마다 버튼 1개(탭=일괄 등록 확인창, 길게=삭제) */
    private fun refreshBankButtons() {
        if (!::llBanks.isInitialized) return
        llBanks.removeAllViews()
        val banks = enrollBankRoot().listFiles()
            ?.filter { it.isDirectory && it.name != "recent" && File(it, "names.txt").exists() }
            ?.sortedBy { bankLabel(it) } ?: emptyList()
        banks.forEach { dir ->
            val label = bankLabel(dir)
            val btn = Button(this).apply {
                text = "👥 $label"
                isAllCaps = false
                minWidth = 0
                setPadding((14 * resources.displayMetrics.density).toInt(), paddingTop,
                    (14 * resources.displayMetrics.density).toInt(), paddingBottom)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("$label 일괄 등록")
                        .setMessage("저장된 목소리로 이 모둠 학생들을 바로 등록할까요?")
                        .setPositiveButton("등록") { _, _ -> loadEnrollBank(dir, label) }
                        .setNegativeButton("취소", null)
                        .show()
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("$label 삭제")
                        .setMessage("저장된 이 모둠 목소리를 삭제할까요?")
                        .setPositiveButton("삭제") { _, _ ->
                            dir.deleteRecursively(); refreshBankButtons()
                        }
                        .setNegativeButton("취소", null)
                        .show()
                    true
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
            llBanks.addView(btn, lp)
        }
    }

    /** 👥 뱅크 일괄 등록 — 저장 원음으로 슬롯별 재등록(마이크 불필요). 임베딩 계산은
     *  speakerExecutor 단일 스레드(§5-2), 파일 IO는 별도 스레드 */
    private fun loadEnrollBank(dir: File, label: String) {
        if (!modelsReady) { tvStatus.text = "⚠️ 모델 준비 후 다시 눌러 주세요"; return }
        if (isRecording) { tvStatus.text = "⚠️ 세션 종료 후 등록하세요"; return }
        if (isEnrolling) return
        tvStatus.text = "⏳ [$label] 일괄 등록 중…"
        thread {
            val names = MutableList(enrollButtons.size) { "-" }
            runCatching {
                File(dir, "names.txt").readLines()
                    .forEachIndexed { i, l -> if (i < names.size) names[i] = l.trim().ifBlank { "-" } }
            }
            // 파일 IO(읽기+이어붙이기)는 이 스레드에서, 임베딩만 speakerExecutor로
            val slotAudio = enrollButtons.indices.map { i ->
                if (names[i] == "-") return@map null
                val parts = slotWavFiles(dir, i).mapNotNull { readWavPcm(it) }
                if (parts.isEmpty()) null else {
                    val total = parts.sumOf { it.size }
                    val joined = FloatArray(total)
                    var off = 0
                    parts.forEach { it.copyInto(joined, off); off += it.size }
                    joined
                }
            }
            speakerExecutor.submit {
                val spk = speakerHelper ?: return@submit
                var okCount = 0
                enrollButtons.indices.forEach { i ->
                    val audio = slotAudio[i] ?: return@forEach
                    if (audio.size < MIN_UTTERANCE_SAMPLES) return@forEach
                    val name = names[i]
                    val prevName = runCatching {
                        enrollButtons[i].text?.toString()
                            ?.takeIf { spk.enrolledNames().contains(it) }
                    }.getOrNull()
                    if (spk.enroll(name, audio)) {
                        okCount++
                        if (prevName != null && prevName != name) spk.remove(prevName)
                        saveRecentEnrollAudio(i, name, audio)   // 🔊 미리듣기 원본 갱신
                        runOnUiThread { enrollButtons[i].text = name }
                    }
                }
                runOnUiThread {
                    tvEnrolled.text = "등록 명단: ${spk.enrolledNames().joinToString(", ").ifEmpty { "없음" }}"
                    RuleEngineHolder.updateRoster(spk.enrolledNames())
                    refreshVerifyButtons()
                    tvStatus.text = if (okCount > 0) "✅ [$label] ${okCount}명 등록 완료"
                                    else "❌ [$label] 등록 실패 — 저장 원음 확인 필요"
                }
            }
        }
    }

    // ── 교사 일괄 시작 수신 (2026-08-24 파일럿: 교사 버튼으로 전 모둠 동시 시작) ──
    @Volatile private var pendingRemoteStart = false

    private fun handleRemoteStart() {
        when {
            // 이미 진행 중이던 세션은 자동 종료 후 새로 시작 (2026-09-27 사용자 — 구: 무시)
            isRecording -> restartSession()
            isEnrolling -> {
                pendingRemoteStart = true
                tvStatus.text = "▶ 교사 시작 신호 수신 — 등록 끝나는 대로 시작합니다"
            }
            else -> {
                tvStatus.text = "▶ 교사 시작 신호 — 세션 시작"
                startSession()
            }
        }
    }

    // ─── 교사 대시보드 연결 (수동 토글) ──────────────────────────

    private var teacherLinkOn = false
    private var directAddress: Pair<String, Int>? = null

    private fun promptTeacherAddress() {
        if (teacherLinkOn) {
            tvStatus.text = "연결을 끊은 뒤 교사 주소를 변경해 주세요."
            return
        }
        val input = EditText(this).apply {
            hint = "192.168.0.12:45000"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("교사 대시보드에 직접 연결")
            .setMessage("자동 검색이 어려울 때 같은 네트워크에 있는 교수자 화면의 IP 주소와 포트를 입력하세요.")
            .setView(input)
            .setNegativeButton("취소", null)
            .setPositiveButton("연결", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val address = ClassroomAddress.parse(input.text.toString())
            if (address == null) {
                input.error = "교실 내부 IP 주소와 포트를 확인하세요."
                return@setOnClickListener
            }
            directAddress = address
            dialog.dismiss()
            toggleTeacherLink()
        }
    }

    private fun renderTeacherLinkState(state: TeacherLink.ConnectionState) {
        val (text, color) = when (state) {
            TeacherLink.ConnectionState.OFF -> "교사 대시보드: 연결 안 됨" to R.color.teacher_link_off
            TeacherLink.ConnectionState.SEARCHING -> "교사 대시보드: 같은 Wi-Fi에서 찾는 중..." to R.color.teacher_link_waiting
            TeacherLink.ConnectionState.FOUND -> "교사 대시보드: 발견됨 · 연결 중..." to R.color.teacher_link_waiting
            TeacherLink.ConnectionState.PENDING -> "교사 대시보드: 교사 승인 대기 중..." to R.color.teacher_link_waiting
            TeacherLink.ConnectionState.CONNECTED -> "교사 대시보드: 연결됨" to R.color.teacher_link_connected
            TeacherLink.ConnectionState.RETRYING -> "교사 대시보드: 연결 끊김 · 재시도 중..." to R.color.teacher_link_error
            TeacherLink.ConnectionState.ERROR -> "교사 대시보드: 탐색 실패" to R.color.teacher_link_error
        }
        tvTeacherLinkStatus.text = text
        tvTeacherLinkStatus.setTextColor(ContextCompat.getColor(this, color))
        findViewById<Button>(R.id.btnTeacherAddress).isEnabled = !teacherLinkOn
        btnTeacherLink.text = if (teacherLinkOn) "📡 연결 끊기 · $groupId" else "📡 교사 연결 · $groupId"
    }

    /** 📡 길게 누르기: 이 태블릿의 모둠 ID 설정 — 교사 대시보드 카드가 모둠별로 갈라지는 기준 */
    private fun promptGroupId() {
        val input = EditText(this).apply {
            hint = "모둠 ID (예: G1, G2)"
            setText(groupId)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("모둠 ID 설정 (태블릿마다 다르게)")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val gid = input.text.toString().trim()
                if (gid.isBlank()) return@setPositiveButton
                groupId = gid
                getSharedPreferences("settings", MODE_PRIVATE)
                    .edit().putString("group_id", gid).apply()
                if (teacherLinkOn) {   // 새 ID로 재접속해 교사 쪽에 새 모둠으로 등록
                    TeacherLink.stop()
                    TeacherLink.start(this, groupId, directAddress)
                    TeacherLink.sendHello(speakerHelper?.enrolledNames() ?: emptyList(),
                        RuleEngineHolder.topicTitle.ifBlank { KeywordFixer.keywords().joinToString(" · ") })
                }
                renderTeacherLinkState(TeacherLink.connectionState)
                tvStatus.text = "✅ 모둠 ID = $gid"
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /**
     * 📡 버튼: 눌러야만 같은 Wi-Fi의 교사 대시보드를 NSD로 탐색·연결.
     * 연결 없이도 세션·판단단·학생 대시보드는 완전 독립 동작 (send류는 미연결 시 no-op).
     */
    private fun toggleTeacherLink() {
        teacherLinkOn = !teacherLinkOn
        if (teacherLinkOn) {
            TeacherLink.start(this, groupId, directAddress)
            TeacherLink.sendHello(speakerHelper?.enrolledNames() ?: emptyList(),
                RuleEngineHolder.topicTitle.ifBlank { KeywordFixer.keywords().joinToString(" · ") })
            RuleEngineHolder.reportReadyState()   // 연결 시점 최신 준비 상태(Shizuku 포함) 송신 (2026-09-15)
            tvStatus.text = if (directAddress == null) "교사 대시보드 탐색 중" else "교사 주소에 연결 중"
        } else {
            TeacherLink.stop()
            directAddress = null
            tvStatus.text = "📡 교사 대시보드 연결 해제"
        }
        renderTeacherLinkState(TeacherLink.connectionState)
    }

    // ─── 세션 (마이크 캡처 루프) ──────────────────────────────────

    private fun startSession() {
        if (!modelsReady) {
            tvStatus.text = "모델 로딩 중... 잠시 후 다시 시도하세요"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQ
            )
            return
        }

        if (finishingLesson) { restartAfterDelivery=true;tvStatus.text="이전 수업 자료 마감 후 새 수업을 시작합니다"; return }
        sessionId = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        try { LessonOutbox.begin(this,sessionId,groupId,speakerHelper?.enrolledNames() ?: emptyList(),RuleEngineHolder.topicTitle) }
        catch(e: Exception) { tvStatus.text="수업 자료 저장 준비 실패: ${e.message}";return }
        TeacherLink.beginLesson(sessionId,speakerHelper?.enrolledNames() ?: emptyList(),RuleEngineHolder.topicTitle)
        utteranceSeq.set(0)
        isRecording = true
        btnSession.text = "⏹ 세션 종료"
        // 세션 중 화면 꺼짐 방지 — 화면이 자면 백그라운드 마이크 차단으로 캡처가 침묵 처리됨(무인 풀런 실측)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvStatus.text = "🔴 세션 진행 중 ($sessionId)"

        // 판단단(규칙엔진) 세션 시작 — 캡처 루프와 같은 t=0 기준
        RuleEngineHolder.eventLogSink = { line ->
            runOnUiThread {
                tvEvents.append(line)
                scrollEvents.post { scrollEvents.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
        RuleEngineHolder.startSession(
            this, speakerHelper?.enrolledNames() ?: emptyList(), sessionId, silentReplay = replaySamples != null
        )
        refreshVerifyButtons()   // 🎤 세션 시작 = 음성확인 초기화 → 확인 버튼 파랑 복귀 (2026-09-15)
        // 🏁 최종요약 전 파이프라인 정지 훅 (2026-09-07) — 캡처·STT·임베더 내리고 4B 로드 여유 확보
        RuleEngineHolder.quiesceSink = { done -> runOnUiThread { finishLessonDelivery(done) } }
        TopicSlm.startSession(this, sessionId)   // sLM 주제흐름 계측 (실험 전용 — 모델 없으면 자동 비활성)
        TopicEmbedder.startSession(this)         // 임베딩 기반 주제관리 (모델 없으면 사전 매칭 폴백, 2026-09-03)
        overlapSensor?.startSession(getExternalFilesDir("logs") ?: filesDir, sessionId)   // pyannote 중첩 센서
        googleStt?.release()
        googleStt = if (devicePolicy.useSystemSpeech) GoogleSttHelper(this, mainExec).apply {
            onSttStall = { RuleEngineHolder.onSttStall() }
            onSessionStart()
        } else null
        // 교사 대시보드 링크는 자동 연결하지 않음 — 📡 버튼으로만 (미연결 시 send류는 조용히 no-op)

        val capturingSession = sessionId
        captureThread = thread(name = "classroom-capture") {
            try {
                val mic = if (replaySamples == null) {
                    ClassroomMic.open(SAMPLE_RATE, FRAME_SIZE, devicePolicy.preferPcm16)
                } else null
                mic.use { captureLoop(it) }
            } catch (e: RuntimeException) {
                Log.e(TAG, "음성 캡처 중단", e)
                runOnUiThread {
                    if (!isDestroyed && isRecording && capturingSession == sessionId) {
                        stopSession()
                    }
                    android.widget.Toast.makeText(this, "마이크 연결과 오디오 입력 권한을 확인해 주세요.",
                        android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** ▶ 수업 시작 신호가 왔는데 이미 세션 진행 중 — 기존 세션을 닫고 새 세션으로 재시작 (2026-09-27).
     *  RuleEngineHolder.stopSession()(종료 격려 TTS)은 부르지 않음 — 새 세션 TTS와 겹침 방지.
     *  엔진 정지·CSV writer 재개설은 RuleEngineHolder.startSession()이 내부에서 수행.
     *  캡처 루프는 같은 VAD/센서 인스턴스를 쓰므로(§5-2) 이전 스레드 종료를 기다린 뒤 시작 */
    private fun restartSession() {
        if(finishingLesson)return
        restartAfterDelivery=true
        RuleEngineHolder.finishGroupActivity()
    }

    private fun stopSession() {
        if(finishingLesson)return
        RuleEngineHolder.finishGroupActivity()
    }

    /** 🏁 모둠활동 끝 → 4B 최종요약 전 파이프라인 정지 (2026-09-07, 사용자: "STT고 임베딩이고 다 꺼버리고").
     *  마이크 캡처(isRecording=false → 루프 종료·녹음 마감)·sLM 창 타이머·중첩센서·STT 리셋 타이머·임베더를
     *  내려 4B(E4B) 로드용 RAM/GPU를 확보. RuleEngineHolder.stopSession()은 부르지 않음 —
     *  개입 CSV에 최종요약·개인요약 행을 남겨야 해서 writer 마감은 최종요약 콜백이 수행 */
    @Volatile private var finishingLesson=false
    @Volatile private var restartAfterDelivery=false
    private fun finishLessonDelivery(done: () -> Unit) {
        finishingLesson=true;isRecording=false
        runCatching { startForegroundService(android.content.Intent(this,LessonDeliveryService::class.java)) }
            .onFailure { Log.w(TAG,"전송 서비스 시작 실패 · 자료는 로컬 보관",it) }
        btnSession.isEnabled=false
        tvStatus.text="활동 종료 · 마지막 발화와 수업 자료 마감 중"
        tvSpeaking.text="⚪ 조용"
        TopicSlm.stopSession()
        thread(name="lesson-finalize") {
            try {
                captureThread?.join()
                // Speaker jobs may enqueue STT and events; drain in dependency order.
                speakerExecutor.submit {}.get()
                sttExecutor.submit {}.get()
                eventExecutor.submit {}.get()
                TopicSlm.awaitPendingSummaries()
                overlapSensor?.stopSession()
                overlapSensor?.awaitStopped()
                googleStt?.onSessionStop()
                done()
            } catch(e: Exception) {
                Log.e(TAG,"수업 자료 마감 실패",e)
                RuleEngineHolder.setDeliveryStatus("자료 마감 실패 · 학생 태블릿의 원본을 확인해 주세요.")
            } finally {
                finishingLesson=false
                runOnUiThread {
                    btnSession.isEnabled=true;btnSession.text="🎙️ 세션 시작"
                    tvStatus.text=LessonOutbox.status
                    if(restartAfterDelivery) { restartAfterDelivery=false;startSession() }
                }
            }
        }
    }

    private fun captureLoop(audioRecord: ClassroomMic?) {
        if (!modelsReady) {
            runOnUiThread { tvStatus.text = "❌ 모델 미초기화" }
            return
        }

        // 🔇 무음 파일주입 모드: replaySamples가 있으면 마이크 대신 그 PCM을 프레임 단위로 투입
        val replay = replaySamples
        var replayPos = 0
        vadHelper?.reset()   // 침묵감지 VAD 스트림 타임라인 초기화 (캡처 스레드 단독 §5-2)

        // 세션 전체 연속 녹음 (파일 스트리밍, RAM 부담 없음) — 파일주입 모드는 원본이 이미 있어 생략
        var recorder = if (replay != null || !RecordingPolicy.allowed()) null else try {
            val dir = getExternalFilesDir("recordings") ?: filesDir
            if (!dir.exists()) dir.mkdirs()
            SessionRecorder(File(dir, "session_$sessionId.wav"), SAMPLE_RATE)
        } catch (e: Exception) {
            Log.e(TAG, "세션 녹음 시작 실패: $e"); null
        }

        // ── VAD 판정 세그먼테이션 (2026-08-24 — 버퍼·전환컷·딥컷 기계는 RMS 컷 시절 그대로,
        // 발화/침묵 판정자만 vadSpeech로 교체. poll() 세그 방식 아님 — 초기 v5 백로그 이력 회피) ──
        // 발화 중이면 speechBuf에 누적, VAD-off 연속 SILENCE_TRIGGER 프레임이면 발화로 끊어 dispatch.
        val speechBuf = ArrayList<Float>()
        val preBuffer = ArrayDeque<FloatArray>()   // 발화 시작 직전 프리버퍼 (첫음절 보존)
        var silenceCount = 0
        var totalSamples = 0L
        var bufEpoch = 0        // 실시간 전환컷 stale 방지 — 버퍼 좌표계 변경마다 증가
        var lastLiveLen = 0     // 마지막 실시간 분석 제출 시점의 버퍼 길이
        liveCutPending.set(false); liveCutResult.set(-1L)
        // VAD 판정자 전환 안전장치 — 분당 세그 배출 수 감시 (백로그 폭주 조기 감지, 8/5 이력)
        var segEmitted = 0
        var segRateWinStart = System.currentTimeMillis()

        fun emit(keepBoundaryOverlap: Boolean = false) {
            if (speechBuf.size > MIN_SPEECH_SAMPLES) {
                val audio = speechBuf.toFloatArray()
                val startSample = totalSamples - audio.size
                Log.d(TAG, "VADseg len=${audio.size}(${"%.2f".format(audio.size / 16000f)}s) start=${startSample}")
                dispatchBoth(audio, startSample)
                segEmitted++
                speechBuf.clear()
                // (구 6초 하드컷 경로) 경계 음절을 다음 STT에도 포함한다.
                // 침묵으로 끝난 자연 발화에는 중복을 남기지 않는다.
                if (keepBoundaryOverlap) {
                    val from = maxOf(0, audio.size - CHUNK_OVERLAP_SAMPLES)
                    for (i in from until audio.size) speechBuf.add(audio[i])
                }
            } else {
                speechBuf.clear()
            }
            silenceCount = 0; preBuffer.clear()
            bufEpoch++; lastLiveLen = 0
        }

        // 캡 도달 시 딥컷 배출: 버퍼 끝쪽 CAP_DIP_BACK 구간의 RMS 저점에서 잘라
        // 앞부분만 dispatch, 절단점 이후는 버퍼에 남겨 다음 발화로 이어간다.
        // 저점 = 단어 사이 틈이라 경계 음절 훼손이 없고, 문장이 틈 단위로 유지된다.
        fun emitAtDip() {
            val audio = speechBuf.toFloatArray()
            val lo = maxOf(MIN_SPEECH_SAMPLES, audio.size - CAP_DIP_BACK_SAMPLES.toInt())
            var cut = audio.size
            var minE = Float.MAX_VALUE
            var i = lo
            while (i + 512 <= audio.size) {
                var s = 0f
                for (j in 0 until 512) s += audio[i + j] * audio[i + j]
                if (s < minE) { minE = s; cut = i }
                i += 256
            }
            if (cut <= MIN_SPEECH_SAMPLES || cut >= audio.size - FRAME_SIZE) {
                emit(keepBoundaryOverlap = true)   // 저점 못 찾음 → 구 하드컷 폴백
                return
            }
            val head = audio.copyOfRange(0, cut)
            val startSample = totalSamples - audio.size
            Log.d(TAG, "VADseg(dip) len=${head.size}(${"%.2f".format(head.size / 16000f)}s) keep=${audio.size - cut}")
            dispatchBoth(head, startSample)
            segEmitted++
            speechBuf.clear()
            // 경계 음절 보존: 절단점 CHUNK_OVERLAP 앞부터 나머지를 유지 (겹침).
            // 연속 낭독에선 저점도 단어 한복판일 수 있음 — overlap 없이 자르면 경계
            // 단어가 양쪽 STT 모두에서 유실됨 (실측: 경계 유실 35→95건 악화 원인)
            val keepFrom = maxOf(0, cut - CHUNK_OVERLAP_SAMPLES)
            for (k in keepFrom until audio.size) speechBuf.add(audio[k])
            silenceCount = 0; preBuffer.clear()
            bufEpoch++; lastLiveLen = 0
        }

        // 실시간 전환컷 배출: 확정 전환점(cut)에서 앞부분 dispatch, 잔여는 0.4s 겹침 유지
        // (emitAtDip과 동일 배출 규약 — 겹침이 경계 유실 방지의 본체, §5-4/v4 실측)
        fun emitAtPoint(cut: Int) {
            // 하한 = 겹침(0.4s)+최소발화(0.3s): 전환컷 후 버퍼 앞에 남긴 0.4s 겹침 속의
            // "같은 전환"을 다음 분석이 재감지해 0.4s 부스러기를 재배출하던 실측 아티팩트 차단
            if (cut <= CHUNK_OVERLAP_SAMPLES + MIN_SPEECH_SAMPLES || cut >= speechBuf.size - FRAME_SIZE) return
            val audio = speechBuf.toFloatArray()
            val head = audio.copyOfRange(0, cut)
            val startSample = totalSamples - audio.size
            Log.d(TAG, "VADseg(live) len=${head.size}(${"%.2f".format(head.size / 16000f)}s) keep=${audio.size - cut} (전환컷)")
            dispatchBoth(head, startSample)
            segEmitted++
            speechBuf.clear()
            val keepFrom = maxOf(0, cut - CHUNK_OVERLAP_SAMPLES)
            for (k in keepFrom until audio.size) speechBuf.add(audio[k])
            silenceCount = 0; preBuffer.clear()
            bufEpoch++; lastLiveLen = 0
        }

        val frame = FloatArray(FRAME_SIZE)
        var frameCount = 0L
        var uiSpeaking = false
        var silentSinceMs = 0L   // AiAi 선제 리셋용 침묵 시작 시각 (0 = 침묵 아님)

        try {
            while (isRecording) {
                val n = if (replay != null) {
                    if (replayPos >= replay.size) break   // 파일 끝 → 루프 종료 후 최종 flush
                    // 백프레셔: 처리 큐가 차면 드롭 대신 대기 (무음이라 실시간 제약 없음 → 드롭 0)
                    while (isRecording && pendingUtterances.get() >= maxPendingUtterances - 1) Thread.sleep(15)
                    val cnt = minOf(FRAME_SIZE, replay.size - replayPos)
                    System.arraycopy(replay, replayPos, frame, 0, cnt); replayPos += cnt
                    cnt
                } else {
                    audioRecord!!.read(frame)
                }
                if (n <= 0) continue
                frameCount++
                totalSamples += n

                if(!RecordingPolicy.allowed() && recorder!=null) { recorder?.finalizeAndClose();recorder=null }
                recorder?.write(frame, n)   // 전체 세션 녹음 (등록 구간 포함)

                // AI 개입 TTS가 태블릿 스피커에서 마이크로 되먹임되면 STT가 AI 멘트를
                // 학생 발화로 기록하고 다음 개입을 재유발한다. TTS 재생 중과 종료 후 0.4초
                // 잔향 구간은 세션 원본에만 남기고 분석 파이프라인에서 제외한다.
                if (replay == null && RuleEngineHolder.isTtsAudioSuppressed()) {
                    speechBuf.clear(); silenceCount = 0; preBuffer.clear()
                    bufEpoch++; lastLiveLen = 0
                    silentSinceMs = 0L   // TTS 재생 중은 침묵 아님 (선제 리셋 정렬 제외)
                    continue
                }

                var sumSq = 0f
                for (i in 0 until n) sumSq += frame[i] * frame[i]
                val rms = sqrt(sumSq / n)
                val isSpeech = rms > VOLUME_SPEECH_THRESHOLD   // UI 표시 전용
                // 침묵감지·세그먼테이션 모두 VAD(말소리 분류) 기준 (2026-08-24 — 8/5 '다음 카드' 실행).
                // RMS는 부스럭·숨소리를 상시 통과시켜 침묵을 못 보고(8/5 실측), 실인원 밀집 대화에선
                // 발화 절반을 유실시킴(8/21 실측 회수 22~52%). "조용함"이 아니라 "말이 없음"으로 판정.
                val vadSpeech = vadHelper?.acceptAndDetect(if (n == FRAME_SIZE) frame else frame.copyOf(n)) ?: isSpeech
                RuleEngineHolder.engine?.onAudioFrame(rms, vadSpeech)   // 판단단 침묵·볼륨 추적 (경량)

                // ── SNR(마이크 음질) 갱신 — 학생 대시보드 표시용 (등록/TTS 구간 제외) ──
                if (!isEnrolling) {
                    if (vadSpeech) {
                        // 발화 프레임 → 신호 레벨 EMA
                        snrSignalRms = if (snrSignalRms <= 0f) rms else 0.9f * snrSignalRms + 0.1f * rms
                    } else {
                        // 비발화 프레임 → 소음 바닥: 아래로 빠르게, 위로 천천히 추적
                        snrNoiseFloor = if (rms < snrNoiseFloor) 0.9f * snrNoiseFloor + 0.1f * rms
                                        else 0.995f * snrNoiseFloor + 0.005f * rms
                    }
                    if (snrSignalRms > 0f) {
                        val snr = 20f * log10((snrSignalRms / max(snrNoiseFloor, 1e-5f)).toDouble()).toFloat()
                        RuleEngineHolder.audioSnrDb = snr.coerceIn(0f, 60f)
                    }
                }
                // pyannote 중첩 센서 — 등록 중 제외 (feed 공백은 센서가 불연속으로 감지해 창 리셋)
                if (!isEnrolling) overlapSensor?.feed(frame, n, totalSamples, vadSpeech)

                // 침묵감지 v3 하이브리드 (2026-09-10) — 오디오 클럭(캡처 위치) + VAD 실시간 발화 위치를 판단단에
                // 전달. 침묵을 처리 파이프라인(STT·화자분석) 지연과 분리 (RuleEngine 침묵 v3 참조).
                if (!isEnrolling) RuleEngineHolder.engine?.let { eng ->
                    val audioMs = totalSamples * 1000L / SAMPLE_RATE
                    eng.audioClockMs = audioMs
                    if (vadSpeech) eng.lastVadVoiceMs = audioMs
                }

                // AiAi 선제 리셋 — 침묵(RMS 조용 + VAD 무발화 + 세그 버퍼 없음) 지속시간을 전달.
                // 하드캡(12분) 판정 위해 매 프레임 호출 (내부 가드 경량 — GoogleSttHelper 참조)
                if (isSpeech || vadSpeech || speechBuf.isNotEmpty() || isEnrolling) silentSinceMs = 0L
                else if (silentSinceMs == 0L) silentSinceMs = System.currentTimeMillis()
                googleStt?.maybePreventiveReset(
                    if (silentSinceMs == 0L) 0L else System.currentTimeMillis() - silentSinceMs
                )
                if (frameCount % 4 == 0L) {
                    val nowWall = System.currentTimeMillis()
                    if (nowWall - segRateWinStart >= 60_000) {
                        if (segEmitted > 30) Log.w(TAG, "⚠️ 세그 배출률 ${segEmitted}/분 — 백로그 주의 (SILENCE_TRIGGER 상향 검토)")
                        else Log.i(TAG, "세그 배출률 ${segEmitted}/분")
                        segEmitted = 0; segRateWinStart = nowWall
                    }
                    val speakingNow = isSpeech
                    val rmsNow = rms
                    runOnUiThread {
                        tvVolume.text = "RMS: ${"%.4f".format(rmsNow)}"
                        if (speakingNow != uiSpeaking) {
                            uiSpeaking = speakingNow
                            tvSpeaking.text = if (speakingNow) "🔴 말하는 중" else "⚪ 조용"
                        }
                    }
                }

                // 등록 중: 등록 버퍼만 채우고 발화 감지는 멈춤 (세그먼트 버림)
                if (isEnrolling) {
                    synchronized(enrollLock) {
                        for (i in 0 until n) enrollBuffer.add(frame[i])
                    }
                    speechBuf.clear(); silenceCount = 0; preBuffer.clear()
                    bufEpoch++; lastLiveLen = 0
                    continue
                }

                if (vadSpeech) {
                    // 발화 시작 순간 → 프리버퍼(직전 ~0.5s) 먼저 합쳐 첫음절 보존
                    if (speechBuf.isEmpty() && preBuffer.isNotEmpty()) {
                        for (pre in preBuffer) for (v in pre) speechBuf.add(v)
                        preBuffer.clear()
                    }
                    silenceCount = 0
                    for (i in 0 until n) speechBuf.add(frame[i])
                    // 실시간 전환컷 ①: 도착한 분석 결과를 epoch 일치 시에만 적용
                    val lr = liveCutResult.getAndSet(-1L)
                    if (lr >= 0 && (lr ushr 32).toInt() == bufEpoch) {
                        emitAtPoint((lr and 0xFFFFFFFFL).toInt())
                    }
                    // 실시간 전환컷 ②: 버퍼 끝 4s 스냅샷을 0.5s 성장마다 분석 제출 (진행 중이면 스킵)
                    if (speechBuf.size >= LIVE_CUT_MIN_BUF &&
                        speechBuf.size - lastLiveLen >= LIVE_CUT_INTERVAL &&
                        !liveCutPending.get()
                    ) {
                        lastLiveLen = speechBuf.size
                        val tailLen = minOf(speechBuf.size, LIVE_ANALYZE_TAIL)
                        val off = speechBuf.size - tailLen
                        val snap = FloatArray(tailLen) { speechBuf[off + it] }
                        submitLiveCutAnalysis(snap, off, bufEpoch)
                    }
                    // 휴지 없는 장발화: 상한 도달 시 저점(단어 틈)에서 딥컷 배출 (RAM·STT 길이 보호)
                    if (speechBuf.size >= MAX_SPEECH_SAMPLES_HARD) emitAtDip()
                } else {
                    if (speechBuf.isNotEmpty()) {
                        // 발화 끝자락 침묵도 어미 보존 위해 같이 담음
                        silenceCount++
                        for (i in 0 until n) speechBuf.add(frame[i])
                        if (silenceCount >= SILENCE_TRIGGER) emit()
                    } else {
                        // 침묵 중 → 프리버퍼 링 유지
                        preBuffer.addLast(frame.copyOf(n))
                        if (preBuffer.size > PRE_BUFFER_FRAMES) preBuffer.removeFirst()
                        // (구 5분 주기 recognizer-only 선제 재생성은 하드 사망에 무효 실측 →
                        //  AiAi 선제 리셋(maybePreventiveReset, 위 프레임 공통부)으로 대체됨)
                    }
                }
            }

            // 세션 종료 — 버퍼에 남은 마지막 발화 flush
            if (!isEnrolling) emit()
        } finally {
            val recPath = recorder?.finalizeAndClose()
            if (recPath != null) runOnUiThread { tvCsvPath.text = "녹음: $recPath" }
        }
        Log.d(TAG, "캡처 루프 종료")

        // 🔇 파일주입 완료 — 처리 큐 배수(CSV 완전 기록) 후 세션 정리
        if (replay != null) {
            var waits = 0
            while (pendingUtterances.get() > 0 && waits++ < 1200) Thread.sleep(100)
            replaySamples = null
            runOnUiThread {
                isRecording = false
                btnSession.text = "🎙️ 세션 시작"
                tvStatus.text = "🔇 파일주입 완료 — 결과 CSV 회수 가능"
                Log.i(TAG, "SILENT_RUN_DONE")
            }
        }
    }

    // ─── 발화 처리: VAD가 확정한 turn 세그먼트 → (STT ∥ ECAPA) 병렬 → 이벤트 ───
    //
    // 입력 speech는 이미 Silero VAD가 잘라낸 순수 음성 turn. 화자식별 결과가
    // turn마다 달라지면 별도 UtteranceEvent(별도 줄)로 분리됨.

    /** target 부근 ±DIP_SEARCH(1.0s)에서 RMS 최소 지점(단어 사이 침묵) */
    private fun rmsLowPoint(audio: FloatArray, target: Int): Int {
        val s0 = maxOf(0, target - DIP_SEARCH_SAMPLES)
        val s1 = minOf(audio.size, target + DIP_SEARCH_SAMPLES)
        var cut = minOf(target, audio.size)
        var minRms = Float.MAX_VALUE
        var i = s0
        while (i + 512 <= s1) {
            var s = 0f
            for (j in 0 until 512) s += audio[i + j] * audio[i + j]
            if (s < minRms) { minRms = s; cut = i }
            i += 256
        }
        return cut
    }

    /** 중첩 구간 (세그먼트 내 샘플 오프셋 기준) */
    data class OvRegion(val s: Int, val e: Int, val spkA: String, val spkB: String)

    /**
     * 임베딩 동시상승 기반 중첩 감지: 1등 점수 ≥ DUAL_TOP_MIN 이면서 2등이 1등의
     * DUAL_SECOND_RATIO 이상인 윈도우가 DUAL_MIN_RUN개 이상 연속되면 중첩 구간.
     * (혼합 음성은 두 화자 임베딩이 모두 비등하게 높아지는 실측 특성 이용)
     */
    private fun detectOverlapRegions(windows: List<SpeakerHelper.WindowScore>): List<OvRegion> {
        val out = ArrayList<OvRegion>()
        var runStart = -1
        var lastDual = -1
        var gapUsed = 0
        val runTops = HashMap<String, Int>()
        val runSeconds = HashMap<String, Int>()
        fun flush() {
            if (runStart >= 0 && lastDual - runStart + 1 >= DUAL_MIN_RUN) {
                val a = runTops.maxByOrNull { it.value }?.key
                val b = runSeconds.filterKeys { it != a }.maxByOrNull { it.value }?.key
                    ?: runSeconds.maxByOrNull { it.value }?.key
                if (a != null && b != null) {
                    val s = windows[runStart].startSample
                    val e = windows[lastDual].startSample + SLIDE_WIN_SAMPLES
                    out.add(OvRegion(s, e, a, b))
                }
            }
            runStart = -1; lastDual = -1; gapUsed = 0
            runTops.clear(); runSeconds.clear()
        }
        windows.forEachIndexed { i, w ->
            val dual = w.topScore >= DUAL_TOP_MIN && w.second.isNotEmpty() &&
                w.secondScore >= w.topScore * DUAL_SECOND_RATIO && w.second != w.top
            if (dual) {
                if (runStart < 0) runStart = i
                lastDual = i
                gapUsed = 0
                runTops[w.top] = (runTops[w.top] ?: 0) + 1
                runSeconds[w.second] = (runSeconds[w.second] ?: 0) + 1
            } else if (runStart >= 0 && gapUsed < DUAL_BRIDGE) {
                gapUsed++          // 런 중간 짧은 끊김 허용 (지속 중첩 조각 방지)
            } else flush()
        }
        flush()
        return out
    }

    /** [전략 fixed] 고정 maxLen 분할 경계점 (RMS 저점). 반환 = [0, ..., audio.size] */
    private fun cutPointsFixed(audio: FloatArray, maxLen: Int): List<Int> {
        // AudioRecord는 512-sample 프레임 단위라 6초(96000)를 넘는 첫 프레임이
        // 96256 samples로 들어온다. 이 정렬 오차를 또 나누면 6초 본문 + 0.3초 이하
        // 꼬리 STT가 생겨 NO_MATCH가 늘어나므로 한 프레임 여유는 하나의 청크로 본다.
        if (audio.size <= maxLen + FRAME_SIZE) return listOf(0, audio.size)
        val pts = arrayListOf(0)
        var start = 0
        while (audio.size - start > maxLen) {
            val cut = rmsLowPoint(audio, start + maxLen)
            if (cut <= start) break
            pts.add(cut); start = cut
        }
        pts.add(audio.size)
        return pts
    }

    /** [전략 smart] 화자 전환 경계 + maxLen 초과 구간 RMS 저점 경계. 반환 = [0, ..., audio.size] */
    private fun cutPointsSmart(audio: FloatArray, windows: List<SpeakerHelper.WindowScore>, maxLen: Int): List<Int> {
        val cuts = sortedSetOf(0, audio.size)
        for (i in 1 until windows.size) {
            if (windows[i].top != windows[i - 1].top) cuts.add(windows[i].startSample.coerceIn(0, audio.size))
        }
        for ((s0, e) in cuts.toList().zipWithNext()) {
            var s = s0
            while (e - s > maxLen) {
                val cut = rmsLowPoint(audio, s + maxLen)
                if (cut <= s) break
                cuts.add(cut); s = cut
            }
        }
        return cuts.toList()
    }

    /**
     * [전략 speaker] 화자전환점(지속·마진 검증) 절단 + 잔여 장구간 6s 저점 분할.
     * 시뮬 strict(k5/r5/m0.10) 확정 파라미터. windowsAll = 등록화자 전체 점수 벡터.
     */
    private fun cutPointsSpeaker(
        audio: FloatArray,
        names: List<String>,
        windowsAll: List<Pair<Int, FloatArray>>,
        maxLen: Int,
    ): List<Int> {
        val cuts = sortedSetOf(0, audio.size)
        if (names.size >= 2 && windowsAll.size >= SMART_PERSIST + 1) {
            val n = windowsAll.size
            // 중앙값 스무딩
            val sm = Array(n) { i ->
                FloatArray(names.size) { d ->
                    val lo = maxOf(0, i - SMART_SMOOTH_K / 2)
                    val hi = minOf(n - 1, i + SMART_SMOOTH_K / 2)
                    val vals = FloatArray(hi - lo + 1) { k -> windowsAll[lo + k].second[d] }
                    vals.sort()
                    vals[vals.size / 2]
                }
            }
            fun topIdx(v: FloatArray): Int {
                var bi = 0
                for (d in 1 until v.size) if (v[d] > v[bi]) bi = d
                return bi
            }
            fun marginOf(v: FloatArray): Float {
                var m1 = Float.NEGATIVE_INFINITY; var m2 = Float.NEGATIVE_INFINITY
                for (x in v) { if (x > m1) { m2 = m1; m1 = x } else if (x > m2) m2 = x }
                return m1 - m2
            }
            val tops = IntArray(n) { topIdx(sm[it]) }
            var prev = tops[0]
            var i = 1
            while (i < n) {
                if (tops[i] != prev) {
                    var j = i
                    while (j < n && tops[j] == tops[i]) j++
                    var marginOk = false
                    for (k in i until j) if (marginOf(sm[k]) >= SMART_MARGIN) { marginOk = true; break }
                    if (j - i >= SMART_PERSIST && marginOk) {
                        val t = windowsAll[i].first
                        val cut = rmsLowPoint2(audio, t, SMART_SNAP_SAMPLES)
                        if (cut in FRAME_SIZE until audio.size - FRAME_SIZE) cuts.add(cut)
                        prev = tops[i]
                    }
                    i = j
                } else i++
            }
        }
        // 전환 없는 장구간은 6s 목표 저점 분할 (STT 길이 보호)
        for ((s0, e) in cuts.toList().zipWithNext()) {
            var s = s0
            while (e - s > maxLen) {
                val cut = rmsLowPoint(audio, s + maxLen)
                if (cut <= s) break
                cuts.add(cut); s = cut
            }
        }
        return cuts.toList()
    }

    /**
     * 실시간 전환컷 분석 제출 (캡처 스레드에서 호출, 실행은 speakerExecutor §5-2).
     * snap = speechBuf 끝 LIVE_ANALYZE_TAIL 구간 스냅샷, globalOff = snap[0]의 버퍼 내 오프셋.
     * 첫 확정 전환점을 찾으면 (epoch<<32)|globalCut 을 liveCutResult에 게시 —
     * 캡처 스레드가 epoch 일치할 때만 적용하므로 늦게 도착한 stale 결과는 무해.
     */
    private fun submitLiveCutAnalysis(snap: FloatArray, globalOff: Int, epoch: Int) {
        if (!liveCutPending.compareAndSet(false, true)) return
        try {
            speakerExecutor.execute {
                try {
                    val spk = speakerHelper ?: return@execute
                    val (names, winAll) = spk.analyzeWindowsAll(snap, SLIDE_WIN_SAMPLES, SLIDE_HOP_SAMPLES)
                    if (names.size >= 2 && winAll.size >= SMART_PERSIST + 1) {
                        val cut = firstConfirmedTransition(snap, names.size, winAll)
                        if (cut > 0) {
                            liveCutResult.set((epoch.toLong() shl 32) or ((globalOff + cut).toLong() and 0xFFFFFFFFL))
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "실시간 전환 분석 실패", e)
                } finally {
                    liveCutPending.set(false)
                }
            }
        } catch (e: Exception) {
            liveCutPending.set(false)
            Log.e(TAG, "실시간 전환 분석 제출 실패: $e")
        }
    }

    /**
     * 첫 확정 화자전환점 (cutPointsSpeaker와 동일 기준: 중앙값 스무딩 → top 변경이
     * SMART_PERSIST 지속 + 마진 SMART_MARGIN → RMS 저점 스냅). 없으면 -1.
     */
    private fun firstConfirmedTransition(audio: FloatArray, dims: Int, windowsAll: List<Pair<Int, FloatArray>>): Int {
        val n = windowsAll.size
        val sm = Array(n) { i ->
            FloatArray(dims) { d ->
                val lo = maxOf(0, i - SMART_SMOOTH_K / 2)
                val hi = minOf(n - 1, i + SMART_SMOOTH_K / 2)
                val vals = FloatArray(hi - lo + 1) { k -> windowsAll[lo + k].second[d] }
                vals.sort()
                vals[vals.size / 2]
            }
        }
        fun topIdx(v: FloatArray): Int {
            var bi = 0
            for (d in 1 until v.size) if (v[d] > v[bi]) bi = d
            return bi
        }
        fun marginOf(v: FloatArray): Float {
            var m1 = Float.NEGATIVE_INFINITY; var m2 = Float.NEGATIVE_INFINITY
            for (x in v) { if (x > m1) { m2 = m1; m1 = x } else if (x > m2) m2 = x }
            return m1 - m2
        }
        val tops = IntArray(n) { topIdx(sm[it]) }
        var prev = tops[0]
        var i = 1
        while (i < n) {
            if (tops[i] != prev) {
                var j = i
                while (j < n && tops[j] == tops[i]) j++
                var marginOk = false
                for (k in i until j) if (marginOf(sm[k]) >= SMART_MARGIN) { marginOk = true; break }
                if (j - i >= SMART_PERSIST && marginOk) {
                    return rmsLowPoint2(audio, windowsAll[i].first, SMART_SNAP_SAMPLES)
                }
                i = j
            } else i++
        }
        return -1
    }

    /** target 부근 ±win에서 RMS 최소 지점 */
    private fun rmsLowPoint2(audio: FloatArray, target: Int, win: Int): Int {
        val s0 = maxOf(0, target - win)
        val s1 = minOf(audio.size, target + win)
        var cut = minOf(target, audio.size)
        var minRms = Float.MAX_VALUE
        var i = s0
        while (i + 512 <= s1) {
            var s = 0f
            for (j in 0 until 512) s += audio[i + j] * audio[i + j]
            if (s < minRms) { minRms = s; cut = i }
            i += 256
        }
        return cut
    }

    /**
     * STT 우선 경로.
     *
     * 화자 슬라이딩 윈도우로 STT 입력을 잘라내지 않는다. A-CPS에서 20초 발화 하나가
     * 최대 24개의 짧은 청크로 쪼개졌고, Google STT NO_MATCH(호출당 약 3초) 158회가
     * 누적되어 실시간 대비 107초 뒤처졌다. 이제 자연 휴지로 확정된 발화를 6초 상한으로만
     * 나누고, 각 청크를 한 화자로 밀고 나간다. 중첩 감지는 STT/개입 경로에 투입하지 않는다.
     */
    private fun dispatchBoth(audio: FloatArray, fromSamples: Long) {
        val stt = sttHelper ?: return
        val spk = speakerHelper ?: return
        val lf = csvLoggerFixed ?: return
        val ls = csvLoggerSmart ?: return
        val sid = sessionId
        // 백로그 가드 — 처리 중인 발화가 상한을 넘으면 드롭(큐 무한증가·RAM 폭주·정지 방지)
        if (pendingUtterances.get() >= maxPendingUtterances) {
            Log.w(TAG, "백로그 가득(${pendingUtterances.get()}) — 세그먼트 드롭 ${"%.2f".format(audio.size / 16000f)}s")
            return
        }
        pendingUtterances.incrementAndGet()
        try {
            // 모든 ECAPA 호출은 speakerExecutor 단독 (§5-2)
            speakerExecutor.execute {
                try {
                    // 화자전환점 절단: 세그먼트 전체 슬라이딩 점수 → 전환점(+저점 스냅)에서
                    // 우선 절단, 잔여 장구간만 6s 저점 분할. 각 조각이 단일 화자 turn이 되어
                    // 경계 발화 유실이 줄어든다 (등록 전이거나 윈도우 부족 시 기존 저점 분할 폴백)
                    val (spkNames, winAll) = spk.analyzeWindowsAll(audio, SLIDE_WIN_SAMPLES, SLIDE_HOP_SAMPLES)
                    // VAD appends up to four quiet frames (128 ms). Feeding that tail to
                    // Moonshine as a second, overlapping utterance can invent words.
                    // Keep actual speaker-change boundaries and the system STT limit.
                    val sttLimit = if (googleStt == null && audio.size <= MAX_STT_SAMPLES + SILENCE_TRIGGER * FRAME_SIZE)
                        maxOf(MAX_STT_SAMPLES, audio.size) else MAX_STT_SAMPLES
                    val pts = if (winAll.size >= SMART_PERSIST + 1)
                        cutPointsSpeaker(audio, spkNames, winAll, sttLimit)
                    else cutPointsFixed(audio, sttLimit)
                    if (pts.size > 2) Log.d(TAG, "발화 분할: ${pts.size - 1}개 (전환점 절단)")
                    processStrategy(fromSamples, audio, pts, emptyList(), sid, stt, spk, ls, "S")
                } catch (e: Exception) {
                    Log.e(TAG, "발화 분석 실패", e)
                } finally {
                    pendingUtterances.decrementAndGet()
                }
            }
        } catch (e: Exception) {
            pendingUtterances.decrementAndGet()
            Log.e(TAG, "발화 작업 제출 실패: $e")
        }
    }

    private fun processStrategy(
        fromSamples: Long, audio: FloatArray, pts: List<Int>, regions: List<OvRegion>, sid: String,
        stt: SttHelper, spk: SpeakerHelper, logger: UtteranceCsvLogger, tag: String,
    ) {
        for (k in 0 until pts.size - 1) {
            // 내부 경계는 앞쪽 CHUNK_OVERLAP 만큼 겹쳐 잘라 경계 음절 보존 (전사 잘림 수정, 실측)
            val s0 = if (k == 0) pts[k] else maxOf(0, pts[k] - CHUNK_OVERLAP_SAMPLES)
            val e0 = pts[k + 1]
            // 이 청크와 겹치는 중첩 구간 합산 + 상대 화자
            var ovSamples = 0
            var ovOther: OvRegion? = null
            for (r in regions) {
                val inter = minOf(e0, r.e) - maxOf(s0, r.s)
                if (inter > 0) { ovSamples += inter; if (ovOther == null) ovOther = r }
            }
            val ovMs = ovSamples.toLong() * 1000L / SAMPLE_RATE
            val chunk = audio.copyOfRange(s0, e0)
            processChunk(chunk, (fromSamples + s0) * 1000L / SAMPLE_RATE, ovMs, ovOther, sid, stt, spk, logger, tag)
        }
    }

    /** 한 청크: STT + 화자식별 + 임베딩 중첩판정 → 이벤트. speakerExecutor 스레드에서 호출 */
    private fun processChunk(
        chunk: FloatArray, startMs: Long, ovMs: Long, ovRegion: OvRegion?, sid: String,
        stt: SttHelper, spk: SpeakerHelper, logger: UtteranceCsvLogger, tag: String,
    ) {
        if (chunk.size < MIN_SPEECH_SAMPLES) return
        // STT = 구글 온디바이스(파이프) 우선, 없으면 Moonshine 폴백. ECAPA와 병렬(§5-2)
        val sttFuture = sttExecutor.submit(Callable {
            val google = googleStt ?: return@Callable stt.transcribe(chunk)
            try {
                google.transcribe(chunk, SAMPLE_RATE)
            } catch (failure: IllegalStateException) {
                Log.w(TAG, "내장 Moonshine으로 전환", failure)
                google.onSessionStop()
                google.release()
                googleStt = null
                runOnUiThread { tvStatus.text = "기기 인식 서비스 연결 실패 · 내장 Moonshine 사용 중" }
                stt.transcribe(chunk)
            }
        })
        val (speakerId, score) = spk.identify(chunk)
        val isOv = ovMs >= OVERLAP_MIN_MS && ovRegion != null
        val second = if (isOv) {
            if (ovRegion!!.spkA != speakerId) ovRegion.spkA else ovRegion.spkB
        } else null
        val sttResult = try { sttFuture.get() } catch (e: Exception) {
            Log.e(TAG, "STT 실패: $e"); return
        }
        // 이 세그먼트의 오디오 처리 완료 위치 — 빈 전사(노이즈·잔향)도 포함해 갱신해야 침묵 v3 hybrid의
        // vadFloor가 미처리로 오인 안 함(2026-09-10: 빈전사 구간 미갱신→진짜 무음 미탐 실측 수정).
        val endMs = startMs + chunk.size.toLong() * 1000L / SAMPLE_RATE
        RuleEngineHolder.engine?.markProcessed(endMs)
        // 빈 전사는 폐기하되, 중첩 플래그 발화는 유지 — 겹침 음성은 STT가 자주 실패해
        // 이벤트가 통째로 사라지면 중첩 스트레치가 끊김(실측)
        if (sttResult.text.isBlank() && !isOv) return
        val fixedText = KeywordFixer.fix(sttResult.text)   // 도메인 고유어 명시 보정 (딥페이크 등)
        // 침묵시계 리셋은 발화 확정 즉시(여기, speakerExecutor 스레드) 갱신 — 아래 eventExecutor 큐는
        // WAV 저장(디스크 I/O)이 앞서 있어 발화 밀집 시 onUtterance가 밀리면 침묵 오탐 발생(2026-09-09).
        RuleEngineHolder.engine?.markVoiceActivity(startMs, endMs, fixedText.isBlank(), speakerId, score)
        val seq = utteranceSeq.incrementAndGet()
        eventExecutor.execute {
            val wavPath = saveSegmentWav(chunk, sid, seq, tag)
            val event = UtteranceEvent(
                sessionId = sid, groupId = this@MainActivity.groupId, speakerId = speakerId,
                startMs = startMs, endMs = endMs,
                text = fixedText, confidence = sttResult.rtf, wavPath = wavPath,
                overlap = isOv,
                secondSpeakerId = second,
                secondScore = 0f,
                overlapMs = if (isOv) ovMs else 0L,
            )
            logger.append(event, score, sttResult.elapsedMs, sttResult.audioDurSec)
            RuleEngineHolder.engine?.onUtterance(event, score)   // 판단단 투입 + 화자점수(침묵 v2 게이트, 2026-09-04)
            // AI TTS 재유입 발화는 sum90에 안 먹임 — 안내 멘트가 요약 오염하는 것 차단 (2026-08-26)
            if (RuleEngineHolder.engine?.isTtsEcho(event.startMs, event.endMs) != true) {
                TopicSlm.onUtterance(event.speakerId, event.text, event.endMs)   // sLM 주제흐름 계측 (판단단 미연결)
                HistoryStore.addUtterance(event.endMs, event.speakerId, event.text)   // 🕘 학생 대시보드 이전 STT (2026-09-03)
                RuleEngineHolder.noteCheckUtterance(event.speakerId, event.text)   // 🎤 음성확인 패널 최근 전사 (2026-09-14)
            }
            TeacherLink.sendUtterance(event, score)       // 교사 대시보드 STT 로그
            runOnUiThread { appendEventToUi(event, score, tag) }
        }
    }

    private fun saveSegmentWav(audio: FloatArray, sid: String, seq: Int, tag: String): String? = if(!RecordingPolicy.allowed()) null else try {
        val dir = getExternalFilesDir("segments") ?: filesDir
        if (!dir.exists()) dir.mkdirs()
        val wavFile = File(dir, "utt_${tag}_${sid}_${"%04d".format(seq)}.wav")
        WavWriter.save(wavFile, audio, SAMPLE_RATE)
        wavFile.absolutePath
    } catch (e: Exception) {
        Log.e(TAG, "WAV 저장 실패: $e"); null
    }

    private fun appendEventToUi(event: UtteranceEvent, speakerScore: Float, tag: String) {
        val line = if (event.overlap) {
            "[%s] 🔴중첩 %s+%s ov=%.1fs %d~%dms\n  \"%s\"\n".format(
                tag, event.speakerId, event.secondSpeakerId ?: "?",
                event.overlapMs / 1000f, event.startMs, event.endMs, event.text
            )
        } else {
            "[%s] %s (%.2f) %d~%dms RTF=%.2f\n  \"%s\"\n".format(
                tag, event.speakerId, speakerScore,
                event.startMs, event.endMs, event.confidence, event.text
            )
        }
        tvEvents.append(line)
        scrollEvents.post { scrollEvents.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    // ─── 디버그: 합성음성 시나리오 자동 테스트 ─────────────────────
    //
    // testaudio/ (external files 우선, 없으면 internal filesDir)의 WAV를 기기 스피커로 재생해
    // 마이크로 재유입시키는 음향 루프 테스트. 앱이 포그라운드라 마이크 유지됨.
    //  - enroll_1.wav … enroll_4.wav : 화자 자동 등록(5초 캡처 창에 맞춰 재생, ASCII 파일명)
    //  - scenario.wav : 대본 타임라인 음원 (독점/소외/중첩/이탈/침묵/볼륨 트리거)
    //  - names.txt / keywords.txt / topic.txt : 대본별 화자명·교사 키워드·주제 (없으면
    //    기존 AI윤리 대본 기본값 — 대본마다 앱 수정 없이 폴더만 갈아끼우면 됨)
    // 현장 데모엔 불필요 — 파일 없으면 즉시 종료. (프로덕션 경로에 영향 없음)

    @Volatile private var testRunning = false
    @Volatile private var testPlayer: android.media.MediaPlayer? = null
    @Volatile private var replaySamples: FloatArray? = null   // 🔇 무음 파일주입 모드 소스 (null=마이크)
    private val ttsDuckHandler = android.os.Handler(android.os.Looper.getMainLooper())   // TTS 중 시나리오 볼륨 덕킹 안전복구

    /**
     * 디버그 러너 재생을 즉시 종료한다. MediaPlayer가 지역 변수에만 있으면
     * Activity가 재생성된 뒤에도 기존 스레드의 재생이 남아 둘 이상의 음원이 겹칠 수 있다.
     */
    private fun stopTestPlayback() {
        testRunning = false
        val player = testPlayer
        testPlayer = null
        if (player != null) runCatching { player.stop() }.also { runCatching { player.release() } }
    }

    /** testaudio/ 설정 텍스트 (UTF-8, 줄 단위, 빈 줄 무시). 없으면 null → 호출부 기본값 */
    private fun readConfigLines(dir: File, name: String): List<String>? =
        File(dir, name).takeIf { it.exists() }
            ?.readLines()?.map { it.trim() }?.filter { it.isNotBlank() }
            ?.takeIf { it.isNotEmpty() }

    /** 🔇 무음 파일주입 러너 (--ez silentRun true, CAM++ 실험판 전용 2026-10-06).
     *  testaudio/의 enroll_N.wav로 파일 직접 등록(스피커 재생 없음) → scenario.wav를
     *  캡처 루프에 PCM으로 직접 투입(마이크·재녹음 없음) → 실제 라이브 파이프라인
     *  (VAD→화자식별→STT→판단단)을 무음·고속으로 실행. TTS는 뮤트. 결과는 utterance CSV. */
    private fun runSilentFileRun() {
        val dir = listOf(getExternalFilesDir("testaudio"), File(filesDir, "testaudio"))
            .firstOrNull { it != null && File(it.path, "scenario.wav").exists() }
        if (dir == null) { tvStatus.text = "⚠️ testaudio/scenario.wav 없음"; return }
        if (!modelsReady) { tvStatus.text = "⚠️ 모델 준비 중 — 잠시 후 자동 시작"; return }
        if (isRecording) { tvStatus.text = "⚠️ 세션 종료 후 다시"; return }
        // 교사 설정 재현 (키워드/주제) — 러너와 동일 기준
        (readConfigLines(dir, "keywords.txt")
            ?: listOf("딥페이크", "인공지능", "저작권", "개인정보", "챗봇", "생성형", "수행평가"))
            .forEach { KeywordFixer.addKeyword(it) }
        updateKeywordsUi()
        readConfigLines(dir, "topic.txt")?.firstOrNull()?.let { RuleEngineHolder.topicTitle = it }
        updateTopicUi()
        RuleEngineHolder.ttsOutputEnabled = false   // 무음 — 개입 TTS 억제
        tvStatus.text = "🔇 파일 등록 중..."
        thread {
            val spk = speakerHelper ?: return@thread
            val names = readConfigLines(dir, "names.txt")?.take(enrollButtons.size)
                ?: listOf("민준", "서연", "도윤", "지우")
            names.forEachIndexed { i, name ->
                if (name.isBlank() || name == "-") return@forEachIndexed
                val f = File(dir, "enroll_${i + 1}.wav")
                if (!f.exists()) return@forEachIndexed
                val pcm = readWavPcm(f) ?: return@forEachIndexed
                // 모든 화자 임베딩 호출은 speakerExecutor 단독 (§5-2) — 순차 완료 대기
                runCatching { speakerExecutor.submit { spk.enroll(name, pcm) }.get() }
                    .onSuccess { runOnUiThread { if (i < enrollButtons.size) enrollButtons[i].text = name } }
            }
            runOnUiThread {
                tvEnrolled.text = "등록 명단: ${spk.enrolledNames().joinToString(", ").ifEmpty { "없음" }}"
                RuleEngineHolder.updateRoster(spk.enrolledNames())
            }
            // scenario.wav → PCM 로드 후 세션 시작 (captureLoop이 replaySamples를 소스로 사용)
            val scenario = readWavPcm(File(dir, "scenario.wav"))
            if (scenario == null || scenario.isEmpty()) {
                runOnUiThread { tvStatus.text = "❌ scenario.wav 읽기 실패" }; return@thread
            }
            replaySamples = scenario
            runOnUiThread {
                tvStatus.text = "🔇 파일주입 시작 (${scenario.size / SAMPLE_RATE / 60}분 음원, 무음·고속)"
                startSession()
            }
        }
    }

    // 🧪 러너를 2단계로 분리 (2026-08-25): 이전엔 한 버튼이 [세션 시작 → 등록 → 재생]을
    // 통으로 돌려, 등록 전에 startSession()이 호출되며 세션 첫 tick의 단계 시작 안내 TTS
    // ("지금부터 '문제탐색' 단계를 시작할게요")가 등록 음성과 겹쳤음. → 세션 시작을 재생 단계로
    // 미뤄, 📇 등록(세션 없이 등록만)과 ▶️ 대본(세션 시작 후 재생)을 나눔.

    /** 📇 등록 단계 — 세션을 시작하지 않고 화자 4명만 등록(+교사 키워드/연관어/주제 주입).
     *  세션 미시작이라 시작 안내·격려 TTS가 등록 음성과 겹치지 않음. 완료 후 ▶️ 대본 안내. */
    private fun runTestEnroll() {
        if (testRunning) return
        val dir = listOf(getExternalFilesDir("testaudio"), File(filesDir, "testaudio"))
            .firstOrNull { it != null && File(it.path, "enroll_1.wav").exists() }
        if (dir == null) { tvStatus.text = "⚠️ testaudio/enroll_1.wav 없음"; return }
        if (!modelsReady) { tvStatus.text = "⚠️ 모델 준비 후 다시 눌러 주세요"; return }
        if (isRecording) { tvStatus.text = "⚠️ 세션 종료 후 등록하세요"; return }
        // 교사 설정 재현 — 키워드(자모 스냅 STT 보정·주제 매칭), 연관어(집중도 0.5 가중), 주제 표시.
        // 재생 단계 전에 걸어 둬 대본이 바로 올바른 기준으로 판정되게 함.
        val keywords = readConfigLines(dir, "keywords.txt")
            ?: listOf("딥페이크", "인공지능", "저작권", "개인정보", "챗봇", "생성형", "수행평가")
        keywords.forEach { KeywordFixer.addKeyword(it) }
        updateKeywordsUi()
        readConfigLines(dir, "related.txt")?.let {
            RuleEngineHolder.applyTeacherConfig(
                topic = null, keywords = null, stageMinutes = null,
                silenceRedSec = null, giniThr = null, topicCut = null,
                relatedKeywords = it,
            )
        }
        readConfigLines(dir, "topic.txt")?.firstOrNull()?.let { RuleEngineHolder.topicTitle = it }
        updateTopicUi()
        testRunning = true
        thread {
            try {
                val names = readConfigLines(dir, "names.txt")?.take(enrollButtons.size)
                    ?: listOf("민준", "서연", "도윤", "지우")
                names.forEachIndexed { i, name ->
                    val f = File(dir, "enroll_${i + 1}.wav")   // ASCII 파일명 (adb push 한글 깨짐 회피)
                    if (!f.exists()) return@forEachIndexed
                    // MediaPlayer를 먼저 prepare — 첫 슬롯 cold start(~1s)가 5초 등록 캡처
                    // 창을 갉아먹으면 등록 음성 절반이 무음으로 대체돼 임베딩이 오염됨
                    // (실측: 대학 1차 런 민재 유성비율 49% → 민재↔도윤 유사도 0.60 → 식별 붕괴)
                    val mp = android.media.MediaPlayer()
                    try {
                        testPlayer = mp
                        mp.setDataSource(f.absolutePath)
                        mp.prepare()
                        val latch = java.util.concurrent.CountDownLatch(1)
                        mp.setOnCompletionListener { latch.countDown() }
                        runOnUiThread { startEnroll(name, i) }
                        Thread.sleep(250)                // 캡처 시작 직후 재생 (창 안에 온전히 수납)
                        if (!testRunning) return@thread
                        mp.start()
                        latch.await(30, TimeUnit.SECONDS)
                    } finally {
                        if (testPlayer === mp) testPlayer = null
                        runCatching { mp.release() }
                    }
                    if (!testRunning) return@thread
                    while (isEnrolling) Thread.sleep(200)
                    Thread.sleep(1500)                   // 임베딩 계산 여유
                }
                runOnUiThread { tvStatus.text = "✅ 화자 등록 완료 · ▶️ 대본 버튼을 누르세요" }
            } catch (e: Exception) {
                Log.e(TAG, "테스트 등록 실패", e)
                runOnUiThread { tvStatus.text = "❌ 테스트 등록 실패: $e" }
            } finally {
                testRunning = false
            }
        }
    }

    /** ▶️ 대본 재생 단계 — 지금 세션을 시작(세션 t=0 = 재생 시작)하고 CPS 대본 wav를 재생.
     *  화자는 먼저 📇 등록으로 마쳐야 함. 세션 시작 안내 TTS가 끝난 뒤(≈6s) 대본을 틀어 겹침 방지. */
    private fun runTestPlayback() {
        if (testRunning) return
        val dir = listOf(getExternalFilesDir("testaudio"), File(filesDir, "testaudio"))
            .firstOrNull { it != null && File(it.path, "scenario.wav").exists() }
        if (dir == null) { tvStatus.text = "⚠️ testaudio/scenario.wav 없음"; return }
        if (!modelsReady) { tvStatus.text = "⚠️ 모델 준비 후 다시 눌러 주세요"; return }
        if ((speakerHelper?.enrolledNames()?.size ?: 0) == 0) {
            tvStatus.text = "⚠️ 먼저 📇 등록으로 화자를 등록하세요"; return
        }
        // 개입 TTS를 데모에서도 들리게 켠다. AI가 말하는 동안은 시나리오 음원을 pause 하지 않고
        // 볼륨만 낮춘다(ducking). pause/resume은 개입이 몰릴 때 onDone 유실로 resume 안 돼
        // 음원이 얼어붙는 버그가 있었음(실측: STT가 1:03에서 멈추고 침묵 200s로 폭주). 실측 수정 2026-07-23.
        // 안전장치: onDone 유실돼도 6초 후 볼륨 자동 복구 → 절대 얼지 않음.
        // 예외: testaudio/tts_off.txt 존재 시 개입음성 OFF (AiAi 사망 원인 분리 실험용)
        RuleEngineHolder.ttsOutputEnabled = !File(dir.path, "tts_off.txt").exists()
        RuleEngineHolder.onTtsSpeaking = { active ->
            runCatching {
                val p = testPlayer
                if (active) {
                    p?.setVolume(0.12f, 0.12f)
                    ttsDuckHandler.removeCallbacksAndMessages(null)
                    ttsDuckHandler.postDelayed({ runCatching { testPlayer?.setVolume(1f, 1f) } }, 6000)
                } else {
                    ttsDuckHandler.removeCallbacksAndMessages(null)
                    p?.setVolume(1f, 1f)
                }
            }
        }
        testRunning = true
        if (!isRecording) startSession()   // 세션 t=0 = 지금 (등록과 분리 — 단계 시작 안내가 여기서 재생됨)
        thread {
            try {
                // 단계 시작 안내 TTS(문제 이해 단계 안내, ~12s + lazy init 여유)가 끝난 뒤 대본 재생 —
                // 안내와 첫 발화 겹침 방지 (2026-08-26 6s→13s: 첫 단계안내 유실 수정과 세트)
                Thread.sleep(13000)
                if (!testRunning || !isRecording) return@thread
                val sc = File(dir, "scenario.wav")
                runOnUiThread { tvStatus.text = "🧪 시나리오 재생 중 (${sc.length() / 32000}초)" }
                // 단계 스케줄 (대본 단계 경계 ms 오프셋, 재생 시작 기준) — 있으면 5분 자동진행 대신 사용.
                // setStageRemaining(+15s 버퍼)로 타이머 표시를 대본에 맞추되 자동진행과 경합 방지
                val schedule = File(dir, "stage_schedule.txt").takeIf { it.exists() }
                    ?.readLines()?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList()
                if (schedule.isNotEmpty()) {
                    val totalMs = sc.length() / 32L   // 16kHz·16bit mono = 32 bytes/ms
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    thread {
                        var prev = 0L
                        for (ms in schedule) {
                            RuleEngineHolder.engine?.setStageRemaining(ms - prev + 15_000)
                            while (android.os.SystemClock.elapsedRealtime() - t0 < ms) {
                                if (!testRunning || !isRecording) return@thread
                                Thread.sleep(500)
                            }
                            RuleEngineHolder.engine?.advanceStage()
                            prev = ms
                        }
                        RuleEngineHolder.engine?.setStageRemaining(totalMs - prev + 15_000)
                    }
                }
                playWavBlocking(sc)
                // 무인 파일 테스트는 음원이 끝난 시점이 세션 끝이다. 계속 열어두면
                // 후속 무음이 침묵/소외/질문유도 RED를 반복 발생시킨다.
                runOnUiThread {
                    if (isRecording) stopSession()
                    tvStatus.text = "🧪 시나리오 재생 완료 · 세션 종료"
                }
            } catch (e: Exception) {
                Log.e(TAG, "테스트 재생 실패", e)
                runOnUiThread { tvStatus.text = "❌ 테스트 재생 실패: $e" }
            } finally {
                testRunning = false
                RuleEngineHolder.ttsOutputEnabled = true
                RuleEngineHolder.onTtsSpeaking = null   // 테스트 덕킹 훅 해제
                ttsDuckHandler.removeCallbacksAndMessages(null)
            }
        }
    }

    private fun playWavBlocking(f: File) {
        val mp = android.media.MediaPlayer()
        try {
            testPlayer = mp
            mp.setDataSource(f.absolutePath)
            mp.prepare()
            val latch = java.util.concurrent.CountDownLatch(1)
            mp.setOnCompletionListener { latch.countDown() }
            if (!testRunning) return
            mp.start()
            // 파일 길이 + 2분 여유 (고정 15분은 30분 대본을 중간에 끊었음 — 실측 버그)
            latch.await(mp.duration / 1000L + 120, TimeUnit.SECONDS)
        } finally {
            if (testPlayer === mp) testPlayer = null
            runCatching { mp.release() }
        }
    }

    // ─── 정리 (§5-6: executor 정리 후 ONNX release) ───────────────

    override fun onDestroy() {
        super.onDestroy()
        stopTestPlayback()
        runCatching { previewPlayer?.stop() }; runCatching { previewPlayer?.release() }   // 🔊 미리듣기 정리
        previewPlayer = null
        isRecording = false
        isEnrolling = false
        RuleEngineHolder.quiesceSink = null
        RuleEngineHolder.shutdown()   // 엔진 tick·TTS 정리
        TeacherLink.statusSink = null
        TeacherLink.stateSink = null
        TeacherLink.stop()

        for (executor in listOf(sttExecutor, speakerExecutor, eventExecutor)) {
            executor.shutdownNow()
        }
        for (executor in listOf(sttExecutor, speakerExecutor, eventExecutor)) {
            try {
                executor.awaitTermination(2, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        sttHelper?.release()
        googleStt?.release()
        speakerHelper?.release()
        vadHelper?.release()
        overlapSensor?.release()   // 자체 executor 정리 후 native 해제 (§5-6)
        runCatching { tourTts?.stop(); tourTts?.shutdown() }   // 🔊 목소리 투어 정리
        tourTts = null
        sttHelper = null
        googleStt = null
        speakerHelper = null
        vadHelper = null
        overlapSensor = null

        runCatching {
            rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        }
    }

    // ─── Shizuku 기반 AiAi force-stop 스모크 ───────────────────────────
    // adb 권한을 위임받은 Shizuku 서비스로 `am force-stop com.google.android.as` 실행.
    // 선제 리셋 본구현은 다음 단계 — 여기선 "먹는지"만 검증.
    private val shizukuReqCode = 1
    private val shizukuPermListener =
        rikka.shizuku.Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == shizukuReqCode) {
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    android.util.Log.i("KillAiai", "Shizuku 권한 승인 → force-stop 재실행")
                    RuleEngineHolder.reportReadyState()   // 교사 준비 체크 ④ Shizuku ✅ 갱신 (2026-09-15)
                    execForceStopViaShizuku()
                } else {
                    android.util.Log.e("KillAiai", "Shizuku 권한 거부 grant=$grantResult")
                }
            }
        }

    private fun tryKillAiaiViaShizuku() {
        runCatching {
            if (!rikka.shizuku.Shizuku.pingBinder()) {
                android.util.Log.e("KillAiai", "Shizuku 바인더 없음 — 서비스 미실행/미연결")
                return
            }
            if (rikka.shizuku.Shizuku.isPreV11()) {
                android.util.Log.e("KillAiai", "Shizuku pre-v11 — 미지원")
                return
            }
            if (rikka.shizuku.Shizuku.checkSelfPermission()
                == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                execForceStopViaShizuku()
            } else if (rikka.shizuku.Shizuku.shouldShowRequestPermissionRationale()) {
                android.util.Log.e("KillAiai", "Shizuku 권한 영구 거부 상태")
            } else {
                android.util.Log.i("KillAiai", "Shizuku 권한 요청 다이얼로그 표시")
                rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuPermListener)
                rikka.shizuku.Shizuku.requestPermission(shizukuReqCode)
            }
        }.onFailure { android.util.Log.e("KillAiai", "Shizuku 처리 실패", it) }
    }

    private fun execForceStopViaShizuku() {
        // 본체는 AiaiResetter로 추출됨 (선제 리셋과 공유). waitFor 블로킹 → 백그라운드 스레드
        thread { AiaiResetter.forceStopAiai() }
    }
}
