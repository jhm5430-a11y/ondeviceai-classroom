package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import java.io.File
import java.util.concurrent.Executors

/**
 * 교사 대시보드용 온디바이스 sLM(Gemma3-1B, .litertlm) — 수업 설정의 "연관어 생성" 전용.
 *
 * 원칙:
 *  - 모델: `getExternalFilesDir("slm")/gemma3-1b-it-int4.litertlm` — 없으면 전체 비활성 (크래시 금지)
 *  - 로드·추론·해제 모두 백그라운드 단일 스레드에서만 (같은 세션 인스턴스 동시 접근 금지)
 *  - 생성 완료 즉시 `llm.close()` + 참조 해제 → 수업 중 RAM 확보 (수업 전 1회성 도구라 상주 불필요)
 *  - 이중 안전망: 첫 학생 승인(DashboardServer.setApproved) 시에도 release() 호출
 */
object TeacherSlm {

    private const val TAG = "TeacherSlm"
    private const val MODEL_DIR = "slm"
    private const val MODEL_NAME = "gemma3-1b-it-int4.litertlm"
    private const val MAX_TOKENS = 512   // 입력+출력 합계 — 프롬프트 짧고 출력은 단어 15개뿐

    @Volatile private var llm: LlmInference? = null
    @Volatile private var busy = false
    @Volatile private var reportReserved=false
    @Synchronized fun reserveForReport() {
        reportReserved=true
        executor.submit { releaseOnThread() }.get()
    }
    fun releaseReportReservation() { reportReserved=false }

    // 로드·추론·해제 전용 단일 스레드 — LlmInference 인스턴스 동시 접근 금지
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TeacherSlm").apply { isDaemon = true }
    }

    private fun modelFile(context: Context): File? =
        File(context.getExternalFilesDir(MODEL_DIR), MODEL_NAME).takeIf { it.isFile && it.length() > 0 }

    /** 모델 파일 존재 여부 — 버튼 클릭 시 안내 분기용 */
    fun isAvailable(context: Context): Boolean = modelFile(context) != null

    /**
     * 주제·키워드로 토론 연관어 최대 15개 생성.
     * cb는 백그라운드 스레드에서 호출됨 (UI 갱신은 호출측에서 runOnUiThread).
     * 실패·모델 없음 → cb(null). 완료 즉시 모델 해제(RAM 확보).
     */
    @Synchronized fun generateRelated(context: Context, topic: String, keywords: List<String>, cb: (List<String>?) -> Unit) {
        val appCtx = context.applicationContext
        if (busy || reportReserved) { Log.w(TAG, "이미 생성 중 — 요청 무시"); cb(null); return }
        busy = true
        executor.execute {
            try {
                val mf = modelFile(appCtx)
                if (mf == null) { Log.i(TAG, "sLM 모델 없음(slm/$MODEL_NAME) — 비활성"); cb(null); return@execute }
                val t0 = System.currentTimeMillis()
                val engine = llm ?: LlmInference.createFromOptions(
                    appCtx,
                    LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(mf.absolutePath)
                        .setMaxTokens(MAX_TOKENS)
                        .build(),
                ).also { llm = it; Log.i(TAG, "sLM 로드 완료 (${System.currentTimeMillis() - t0}ms)") }
                val prompt = buildPrompt(topic, keywords)
                val tGen = System.currentTimeMillis()
                // 세션 API — topK·temperature는 0.10.35에서 세션 옵션 (1B 반복 출력 완화)
                val raw = LlmInferenceSession.createFromOptions(
                    engine,
                    LlmInferenceSession.LlmInferenceSessionOptions.builder()
                        .setTopK(64)
                        .setTemperature(0.9f)
                        .build(),
                ).use { session ->
                    session.addQueryChunk(prompt)
                    session.generateResponse() ?: ""
                }
                Log.i(TAG, "sLM 생성 완료 (추론 ${System.currentTimeMillis() - tGen}ms, 총 ${System.currentTimeMillis() - t0}ms)\nraw=$raw")
                val words = parseWords(raw, keywords)
                cb(words.ifEmpty { null })
            } catch (e: Throwable) {
                Log.e(TAG, "sLM 연관어 생성 실패", e)
                cb(null)
            } finally {
                releaseOnThread()   // 완료 즉시 해제 — 수업 중 RAM 확보
                busy = false
            }
        }
    }

    // ── AI 키워드·연관어 생성 (2026-08-25, 학생앱 TopicSlm.keygen v2 이식) ──
    // 렌즈 10종(주제 독립 지시문) × 1회 생성 — 1B는 같은 프롬프트 반복이 거의 동일 출력이라
    // 다양성의 원천을 관점(렌즈)으로 확보. 교차 투표는 탈락 필터로 쓰지 않음(106→9 어휘 학살 실측),
    // 후보 전량 채택(최대 200) 후 lenient 이진 티어링: T1=주제 특이어, T2=관련 범용어.
    // 산출물은 cfg(keygenT1/keygenT2)로 학생기 TopicTiers(sLM 주제판정 사전)에 합류.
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

    /**
     * 주제로 AI 키워드(T1)·연관어(T2) 생성 — 수업 전 1회, 수 분 소요.
     * cb는 백그라운드 스레드에서 호출(Pair(T1, T2), 실패·모델 없음 → null). 완료 즉시 모델 해제.
     */
    @Synchronized fun generateTiers(context: Context, topic: String, topicContext: String = "", cb: (Pair<List<String>, List<String>>?) -> Unit) {
        val appCtx = context.applicationContext
        // 맥락 1줄 — 축약 주제("무임승차 방지")의 의미 오독 방지(조별과제↔교통). 있으면 모든 프롬프트에 주입.
        //   실측 근거: 무맥락 시 Qwen이 교통 무임승차로 오독 → 고속도로·경찰 뽑음 (memory keyword-gen-prep-time-cloud-llm ★★)
        val ctxLine = if (topicContext.isBlank()) "" else "맥락: $topicContext\n"
        if (busy || reportReserved) { Log.w(TAG, "이미 생성 중 — 요청 무시"); cb(null); return }
        busy = true
        executor.execute {
            try {
                val mf = modelFile(appCtx)
                if (mf == null) { Log.i(TAG, "sLM 모델 없음(slm/$MODEL_NAME) — 비활성"); cb(null); return@execute }
                val t0 = System.currentTimeMillis()
                val engine = llm ?: LlmInference.createFromOptions(
                    appCtx,
                    LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(mf.absolutePath)
                        .setMaxTokens(MAX_TOKENS)
                        .build(),
                ).also { llm = it; Log.i(TAG, "sLM 로드 완료 (${System.currentTimeMillis() - t0}ms)") }
                val wordRe = Regex("[가-힣a-zA-Z0-9]{2,10}")
                // 1) 렌즈 10종 × 1회 → 렌즈별 단어 집합
                val lensSets = KEYGEN_LENSES.mapIndexed { li, lens ->
                    val prompt = "토론 주제: $topic\n" + ctxLine +
                        "과제: $lens 를 최대 25개 나열하세요.\n" +
                        "규칙: 쉼표로 구분한 단어 목록만 출력. 2글자 이상. 문장·설명 금지."
                    val raw = try { engine.generateResponse(prompt) ?: "" } catch (e: Throwable) {
                        Log.e(TAG, "keygen 생성 실패 lens=$li", e); ""
                    }
                    val words = raw.split(Regex("[,·\\n/]"))
                        .mapNotNull { wordRe.find(it.trim())?.value }.filter { it.length >= 2 }.toSet()
                    Log.i(TAG, "keygen lens=$li +${words.size}개")
                    words
                }
                // 2) 후보 전량 채택 — 다중 렌즈 등장은 정렬 가점으로만
                val count = HashMap<String, Int>()
                lensSets.forEach { st -> st.forEach { w -> count[w] = (count[w] ?: 0) + 1 } }
                val stop = setOf("주제", "토론", "단어", "목록", "예시", "규칙은", "출력")
                val voted = count.keys.filter { it !in stop && it !in stopWords }   // 범용 상투어 제외 (B, 2026-08-26)
                    .sortedByDescending { count[it] }.take(200)
                Log.i(TAG, "keygen 후보 채택 ${voted.size}개")
                // 3) lenient 이진 티어링 — 그룹 10개 × 1회
                val t1 = ArrayList<String>()
                for (group in voted.chunked(10)) {
                    val prompt = "주제: $topic\n" + ctxLine +
                        "단어들: ${group.joinToString(", ")}\n" +
                        "위 단어들 중, 그 단어 하나만 들어도 이 주제 이야기라고 짐작할 수 있는 단어를\n" +
                        "너그럽게 골라 쉼표로 나열하세요. 확신이 없어도 관련이 깊으면 포함하세요. 목록만 출력."
                    val raw = try { engine.generateResponse(prompt) ?: "" } catch (e: Throwable) { "" }
                    val picked = raw.split(Regex("[,·\\n/]")).map { it.trim() }
                    for (w in group) if (picked.any { it.contains(w) }) t1.add(w)
                }
                val t2 = voted.filter { it !in t1 }
                Log.i(TAG, "keygen 완료 (${(System.currentTimeMillis() - t0) / 1000}s) — T1 ${t1.size}·T2 ${t2.size}")
                cb(if (voted.isEmpty()) null else Pair(t1, t2))
            } catch (e: Throwable) {
                Log.e(TAG, "keygen 실패", e)
                cb(null)
            } finally {
                releaseOnThread()   // 완료 즉시 해제 — 수업 중 RAM 확보
                busy = false
            }
        }
    }

    /** RAM 해제 (아무 스레드에서 호출 가능 — 실제 close는 전용 스레드에서) */
    fun release() {
        executor.execute { releaseOnThread() }
    }

    private fun releaseOnThread() {
        val engine = llm ?: return
        llm = null
        try { engine.close(); Log.i(TAG, "sLM 해제 완료 (RAM 반환)") }
        catch (e: Throwable) { Log.e(TAG, "sLM 해제 실패", e) }
    }

    // ⚠ 1B 실측 함정(S9FE): ① 키워드 목록을 주면 앵무새처럼 되풀이 ② 금지 예시('생각' 등)를 쓰면
    //   그 예시를 그대로 출력. → 프롬프트는 긍정 지시만 최소로, Gemma chat template 명시 적용.
    //   키워드·상투어 중복 제거는 parseWords가 코드로 수행 (프롬프트에 맡기지 않음)
    private fun buildPrompt(topic: String, keywords: List<String>): String =
        "<start_of_turn>user\n" +
            "토론 주제: $topic\n\n" +
            "학생들이 이 주제로 모둠 토론을 합니다. 토론 대화에 나올 만한 서로 다른 연관 단어 15개를 " +
            "번호를 붙여 한 줄에 하나씩 출력하세요. 각 줄은 '번호. 단어' 형식이며 단어는 명사 하나입니다. " +
            "같은 단어를 반복하지 말고, 설명은 쓰지 마세요.<end_of_turn>\n" +
            "<start_of_turn>model\n"

    // 아무 토론에나 나오는 일반 상투어 — keygen 후보·워드클라우드에서 제거 (학생앱 TopicTiers.STOPWORDS와 동일 취지).
    // 2026-08-26 확장: "계획·문제" 등이 티어에 들어가 이탈 요약("여행 계획")에 오매칭 → 주제 🔴 불발 실측 대응
    private val stopWords = setOf(
        "생각", "문제", "중요", "중요성", "이야기", "사람", "우리", "토론", "주제", "의견",
        "내용", "단어", "예시", "계획", "방법", "시간", "정보", "상황", "결과", "변화",
        "기회", "과정", "역할", "부분", "경우", "정도", "주장", "제안", "논의", "목적",
        "목표", "선택", "실행", "개선", "결론", "기준", "관련", "사실", "미래", "발견",
        "이유", "질문", "활동", "대화", "방향", "수준",
    )

    /** 쉼표 분리·trim·2~15자·키워드/상투어 중복 제거·최대 15개 */
    private fun parseWords(raw: String, keywords: List<String>): List<String> {
        fun norm(s: String) = s.lowercase().replace(" ", "")
        val kwSet = keywords.map { norm(it) }.toSet() + stopWords
        return raw.replace("\n", ",").split(",")
            .map { it.trim().trimStart('-', '*', '·', '•').trim() }
            .map { it.replace(Regex("^\\d+\\s*[.)번:]*\\s*"), "").trim().trimEnd('.') }   // "1.", "1)", "1번:" 등 번호 프리픽스 제거
            .filter { it.length in 2..15 && it.matches(Regex(".*[가-힣a-zA-Z0-9].*")) }
            .filter { norm(it) !in kwSet }
            .distinctBy { norm(it) }
            .take(15)
    }
}
