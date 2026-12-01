package com.example.ondeviceai_v5

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.File
import kotlin.math.sqrt

/**
 * 의미 기반 주제관리 (2026-09-04 v2) — EmbeddingGemma-300M(LiteRT tflite) + 순수 Kotlin SentencePiece.
 * 교사 등록 키워드만 기준. 요약문·화제어를 임베딩해 주제문과의 코사인으로 주제 이탈 판정.
 *
 * 모델: slm/embedder_gemma.tflite (input int32 [1,256], output float32 [1,768]) + slm/gemma_spm.vocab.
 *   둘 중 하나라도 없으면 available()=false → TopicSlm이 기존 TopicTiers 사전 매칭으로 폴백.
 * MediaPipe TextEmbedder(구 v1)는 EmbeddingGemma 아키텍처 미지원이라 폐기, raw LiteRT로 교체.
 * LiteRT tflite 런타임은 sherpa-onnx(onnxruntime)와 네이티브 겹침 없음 → §5-1 ABI 충돌 무관.
 *
 * 프롬프트(EmbeddingGemma 규약): 주제문 = "task: search result | query: ", 문서 = "title: none | text: ".
 * 판정 두 축: sum(요약문↔주제문 코사인) + cloud(화제어↔주제문 코사인). 컷 기본 0.25(백테스트).
 * 스레딩: 초기화·추론 단일 스레드 Executor(embed). 호출측(TopicSlm-infer)은 동기 대기(수십 ms).
 */
object TopicEmbedder {

    private const val TAG = "TopicEmbedder"
    private const val MODEL = "embedder_gemma.tflite"
    private const val VOCAB = "gemma_spm.vocab"
    private const val SEQ = 256
    private const val DIM = 768
    private const val PROMPT_Q = "task: search result | query: "
    private const val PROMPT_D = "title: none | text: "

    @Volatile private var interp: Interpreter? = null
    @Volatile private var tok: SpTokenizer? = null
    @Volatile private var initTried = false
    // 컷 (백테스트 기준 EmbeddingGemma ~0.25). slm/embed_cut.txt = "sumCut,cloudCut"로 오버라이드
    // 0.25→0.18 하향 (2026-10-06 사용자 지시 — 9/30 실증 주제이탈 오탐 과다, 컷 스윕 근거)
    // 0.18→0.25 복원 (2026-10-13 사용자 지시 — 0.18은 연속 개입 시 판사 없던(CONFIRMED 잠금) 시절
    // 오탐 억제용. 매창 재심의(95f1361)로 판사가 상시 거르므로 감지 컷은 백테스트 원값으로)
    @Volatile var sumSimCut = 0.25f; private set
    @Volatile var cloudSimCut = 0.25f; private set
    @Volatile var mode = "both"; private set   // "both"(sum&cloud 모두 이탈) | "sum" | "cloud"

    @Volatile private var topicVec: FloatArray? = null
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "TopicEmbedder").apply { isDaemon = true }
    }

    fun available(): Boolean = interp != null && tok != null && topicVec != null

    /** 세션 종료·🏁 최종요약 전 메모리 반납 (2026-09-07) — 4B 로드용 RAM 확보.
     *  실행 중 judge와의 경합 방지 위해 임베더 스레드에서 닫음. 다음 세션 startSession이 재로드 */
    fun release() {
        executor.execute {
            runCatching { interp?.close() }
            interp = null; tok = null; topicVec = null; initTried = false
        }
    }

    /** 자기검증 (--ez embedSmoke true) — ① 토크나이저 파리티(slm/spm_parity.json) ② 한국어 주제분리.
     *  logcat -s TopicEmbedder 로 확인. 세션·모델 초기화 포함. */
    fun smokeTest(context: Context) {
        val dir = context.applicationContext.getExternalFilesDir("slm")
        val resultFile = File(dir, "embed_smoke_result.txt")
        fun rec(s: String) { runCatching { resultFile.appendText(s + "\n") }; Log.i(TAG, s) }
        runCatching { resultFile.writeText("") }
        executor.execute {
            val ti0 = System.currentTimeMillis()
            ensureInit(dir)
            rec("init ${System.currentTimeMillis() - ti0}ms")
            val it = interp; val tk = tok
            if (it == null || tk == null) { rec("smoke: 모델/토크나이저 없음"); return@execute }
            // ① 토크나이저 파리티 — PC sentencepiece 정답과 id 일치 검사
            runCatching {
                val arr = org.json.JSONArray(File(dir, "spm_parity.json").readText())
                var pass = 0
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val text = o.getString("text")
                    val exp = o.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
                    // 정답 = BOS+encode+EOS (프롬프트가 text에 이미 포함). encode(seq=exp.size)와 전체 비교
                    val got = tk.encode(text, exp.size)
                    val ok = exp.contentEquals(got)
                    if (ok) pass++ else Log.w(TAG, "smoke 파리티 불일치 #$i\n  exp=${exp.toList().take(16)}\n  got=${got.toList().take(16)}")
                }
                rec("파리티: $pass/${arr.length()} 통과")
            }.onFailure { rec("파리티 파일 없음/오류: ${it.message}") }
            // ② 한국어 주제분리 + 추론 시간(첫 콜드 1회 + 웜 평균)
            val topic = "좋은 사람을 만나 행복하게 연애하는 방법 가스라이팅 연애 사랑 존중 신뢰 소통 이별 데이트폭력 집착 배려 감정 경계 이성교제 관계 행복"
            val te0 = System.currentTimeMillis()
            val tv = embedRaw(it, tk, topic, query = true) ?: run { rec("주제 embed 실패"); return@execute }
            rec("첫(콜드) 추론 ${System.currentTimeMillis() - te0}ms")
            fun simT(s: String): Pair<Float, Long> {
                val t = System.currentTimeMillis()
                val v = embedRaw(it, tk, s, query = false)?.let { cosine(it, tv) } ?: Float.NaN
                return v to (System.currentTimeMillis() - t)
            }
            val (on, onT) = simT("서로 존중하는 건강한 연애와 가스라이팅 구분에 대해 이야기함")
            val (on2, _) = simT("좋은 사람을 만나는 조건과 신뢰 소통을 논의")
            val (off, _) = simT("조별과제 무임승차 방지와 점수 평가 기준을 논의")
            val (off2, off2T) = simT("발표 자료조사 분담을 정하는 대화")
            rec("웜 추론 ${onT}ms/${off2T}ms (문장당)")
            rec("주제분리 — 온주제 ${"%.3f".format(on)}/${"%.3f".format(on2)} vs 딴주제 ${"%.3f".format(off)}/${"%.3f".format(off2)} (컷 $sumSimCut)")
            rec("결과: ${if (on > off && on2 > off2) "✅ 분리 정상" else "⚠️ 분리 약함"}")
        }
    }

    fun startSession(context: Context) {
        val dir = context.applicationContext.getExternalFilesDir("slm")
        runCatching {
            val p = File(dir, "embed_cut.txt").readText().trim().split(",")
            sumSimCut = p[0].trim().toFloat(); if (p.size > 1) cloudSimCut = p[1].trim().toFloat()
        }
        mode = runCatching { File(dir, "topic_mode.txt").readText().trim().lowercase() }
            .getOrDefault("both").takeIf { it in setOf("sum", "cloud", "both") } ?: "both"
        executor.execute {
            ensureInit(dir)
            rebuildTopicVec()
        }
        Log.i(TAG, "startSession — mode=$mode sumCut=$sumSimCut cloudCut=$cloudSimCut")
    }

    private fun ensureInit(dir: File?) {
        if (interp != null || initTried) return
        initTried = true
        val mf = File(dir, MODEL)
        if (!mf.exists()) { Log.i(TAG, "임베딩 모델 없음(slm/$MODEL) — 사전 매칭 폴백"); return }
        try {
            val t0 = System.currentTimeMillis()
            val opts = Interpreter.Options().apply { setNumThreads(2) }
            interp = Interpreter(mf, opts)
            tok = SpTokenizer.load(File(dir, VOCAB))
            if (tok == null) { interp?.close(); interp = null; Log.w(TAG, "토크나이저 로드 실패 — 임베딩 비활성"); return }
            Log.i(TAG, "EmbeddingGemma 초기화 완료 (${System.currentTimeMillis() - t0}ms)")
        } catch (e: Throwable) {
            interp = null; tok = null
            Log.e(TAG, "EmbeddingGemma 초기화 실패 — 사전 매칭 폴백", e)
        }
    }

    fun onKeywordsChanged() { executor.execute { rebuildTopicVec() } }

    private fun rebuildTopicVec() {
        val it = interp ?: return; val tk = tok ?: return
        try {
            val kws = KeywordFixer.keywords().filter { it.length >= 2 }
            val topicText = (RuleEngineHolder.topicTitle.ifBlank { "" } + " " + kws.joinToString(" ")).trim()
            topicVec = if (topicText.isBlank()) null else embedRaw(it, tk, topicText, query = true)
            Log.i(TAG, "주제 벡터 갱신 — 키워드 ${kws.size}개 (topicVec=${topicVec != null})")
        } catch (t: Throwable) { Log.e(TAG, "주제 벡터 실패", t) }
    }

    private fun embedRaw(it: Interpreter, tk: SpTokenizer, text: String, query: Boolean): FloatArray? {
        return try {
            val ids = tk.encode((if (query) PROMPT_Q else PROMPT_D) + text, SEQ)
            // TFLite 표준 배열 I/O — 입력 int32[1][256], 출력 float32[1][768] (ByteBuffer 바인딩보다 견고)
            val input = arrayOf(ids)
            val output = Array(1) { FloatArray(DIM) }
            val t0 = System.currentTimeMillis()
            it.run(input, output)
            val v = output[0]
            val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
            if (n > 0) for (i in v.indices) v[i] /= n
            Log.d(TAG, "embed ${System.currentTimeMillis() - t0}ms: ${text.take(16)}")
            v
        } catch (t: Throwable) { Log.e(TAG, "embed 실패: ${text.take(20)}", t); null }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var d = 0f; for (i in a.indices) d += a[i] * b[i]; return d   // 둘 다 정규화됨
    }

    data class Result(val sumSim: Float, val cloudSim: Float, val drift: Boolean)

    /** 요약문 + 화제어를 주제문과 비교 → 이탈 여부. embed 전용 스레드에서 동기 실행(호출=TopicSlm-infer). */
    fun judge(summary: String, cloudWords: List<String>): Result? {
        if (!available()) return null
        return executor.submit<Result?> {
            val it = interp ?: return@submit null
            val tk = tok ?: return@submit null
            val tv = topicVec ?: return@submit null
            val sv = if (summary.isNotBlank()) embedRaw(it, tk, summary.take(400), query = false) else null
            val cv = if (cloudWords.isNotEmpty()) embedRaw(it, tk, cloudWords.joinToString(" "), query = false) else null
            val sumSim = sv?.let { cosine(it, tv) } ?: Float.NaN
            val cloudSim = cv?.let { cosine(it, tv) } ?: Float.NaN
            val sumDrift = !sumSim.isNaN() && sumSim < sumSimCut
            val cloudDrift = !cloudSim.isNaN() && cloudSim < cloudSimCut
            val drift = when (mode) {
                "sum" -> sumDrift
                "cloud" -> cloudDrift
                else -> {   // both 축이 모두 있으면 둘 다 이탈해야 이탈(오탐 최소), 한쪽만 있으면 그것으로
                    when {
                        !sumSim.isNaN() && !cloudSim.isNaN() -> sumDrift && cloudDrift
                        !sumSim.isNaN() -> sumDrift
                        !cloudSim.isNaN() -> cloudDrift
                        else -> false
                    }
                }
            }
            Result(sumSim, cloudSim, drift)
        }.get()
    }
}
