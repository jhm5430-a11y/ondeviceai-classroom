package com.example.ondeviceai_teacher_v2

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlin.math.sqrt

/**
 * 화자식별 (enrollment 기반 cosine 유사도). 모델 = 공식 3dspeaker CAM++(§13).
 * 같은 extractor 인스턴스는 speakerExecutor 단일 스레드에서만 접근 (§5-2).
 */
class RevisionSpeaker(assetManager: AssetManager) {

    companion object {
        private const val TAG = "RevisionSpeaker"
        private const val SAMPLE_RATE = 16000
        // ★CAM++판 (2026-10-06): 모델 교체로 cosine 분포 상향(best-match 중앙 0.278→0.462).
        // 9/30 실데이터 분포로 재설정 — base 0.05 대비 best-match p10(0.321) 아래 유지(실화자 거부 0)
        private const val IDENTIFY_THRESHOLD = 0.10f
    }

    /** 슬라이딩 윈도우 화자 점수 (전환 분리·중첩 감지용) */
    data class WindowScore(
        val startSample: Int,
        val top: String, val topScore: Float,
        val second: String, val secondScore: Float,
    )

    private val extractor: SpeakerEmbeddingExtractor
    private val enrolled = LinkedHashMap<String, FloatArray>()

    init {
        // ★CAM++ advanced (3dspeaker CAM++ zh_en, 192-dim, 메타 완비 — base와 동일 키셋 확인 2026-10-06).
        // 9/30 재판정서 base 대비 클로바 일치 +14%p·흐름중전환 절반·청취 2승 → 실험 교체판.
        val config = SpeakerEmbeddingExtractorConfig(
            model = "speaker_campp.onnx",
            numThreads = 1,
            debug = false,
            provider = "cpu",
        )
        extractor = SpeakerEmbeddingExtractor(assetManager = assetManager, config = config)
        // 주의: extractor.dim() 호출 금지 — init 직후 native null 역참조로 SIGSEGV 이력 (§13).
        Log.d(TAG, "화자 모델(3dspeaker CAM++) 초기화 완료")
    }

    /** 소외 구성원(0발화 화자) 산출용 enrolled 명단 (§4) */
    fun enrolledNames(): List<String> = enrolled.keys.toList()

    private fun getEmbedding(audio: FloatArray): FloatArray? {
        if (audio.size < SAMPLE_RATE / 2) {
            Log.d(TAG, "오디오 너무 짧음: ${audio.size} samples")
            return null
        }
        val stream = extractor.createStream()
        val emb=try {
            stream.acceptWaveform(audio,sampleRate=SAMPLE_RATE);stream.inputFinished();extractor.compute(stream)
        } finally { stream.release() }
        if (emb.isEmpty()) {
            Log.d(TAG, "embedding 추출 실패")
            return null
        }
        val norm = sqrt(emb.sumOf { (it * it).toDouble() }).toFloat()
        if (norm < 1e-6f) {
            Log.d(TAG, "embedding norm 너무 작음")
            return null
        }
        return FloatArray(emb.size) { emb[it] / norm }
    }

    /** @return 등록 성공 여부 */
    fun enroll(name: String, audio: FloatArray): Boolean {
        val emb = getEmbedding(audio) ?: run {
            Log.d(TAG, "$name 등록 실패 - embedding null")
            return false
        }
        enrolled[name] = emb
        Log.d(TAG, "$name 등록 완료 (audio ${audio.size} samples)")
        return true
    }

    fun enrollMany(name: String, clips: List<FloatArray>): Boolean {
        val vectors=clips.mapNotNull { getEmbedding(it) }
        if(vectors.isEmpty())return false
        val mean=FloatArray(vectors.first().size) { i->vectors.sumOf { it[i].toDouble() }.toFloat()/vectors.size }
        val norm=sqrt(mean.sumOf { (it*it).toDouble() }).toFloat()
        if(norm<1e-6f)return false
        enrolled[name]=FloatArray(mean.size) { mean[it]/norm };return true
    }
    /** 슬롯 재등록으로 교체된 옛 이름 해제 — 재등록 시 명단 증식 방지 (2026-09-27) */
    fun remove(name: String) {
        if (enrolled.remove(name) != null) Log.d(TAG, "$name 등록 해제 (슬롯 교체)")
    }

    /** @return (화자 이름 또는 "unknown", cosine 점수) */
    fun identify(audio: FloatArray): Pair<String, Float> {
        if (enrolled.isEmpty()) return Pair("unknown", 0f)
        val query = getEmbedding(audio) ?: return Pair("unknown", 0f)

        var bestName = "unknown"
        var bestScore = -1f
        for ((name, emb) in enrolled) {
            var score = 0f
            for (i in query.indices) score += query[i] * emb[i]
            Log.d(TAG, "$name 유사도: $score")
            if (score > bestScore) {
                bestScore = score
                bestName = name
            }
        }
        return if (bestScore > IDENTIFY_THRESHOLD) Pair(bestName, bestScore)
        else Pair("unknown", bestScore)
    }

    /** 모든 enrolled와의 cosine 점수 (내림차순). 임베딩 추출 실패 시 빈 리스트. */
    fun scoreAll(audio: FloatArray): List<Pair<String, Float>> {
        val query = getEmbedding(audio) ?: return emptyList()
        return enrolled.map { (name, emb) ->
            var s = 0f
            for (i in query.indices) s += query[i] * emb[i]
            name to s
        }.sortedByDescending { it.second }
    }

    /**
     * 발화를 윈도우(winSamples)/hop으로 슬라이딩하며 각 윈도우의 1·2등 화자 점수 산출.
     * → 윈도우별 top이 바뀌면 화자 전환, top이 낮고 1·2등 비등하면 중첩 의심.
     */
    fun analyzeWindows(audio: FloatArray, winSamples: Int, hopSamples: Int): List<WindowScore> {
        if (enrolled.isEmpty()) return emptyList()

        fun toWindowScore(startSample: Int, scores: List<Pair<String, Float>>): WindowScore {
            val top = scores[0]
            val second = scores.getOrNull(1) ?: ("" to -1f)
            return WindowScore(startSample, top.first, top.second, second.first, second.second)
        }

        val out = ArrayList<WindowScore>()
        var pos = 0
        while (pos + winSamples <= audio.size) {
            val scores = scoreAll(audio.copyOfRange(pos, pos + winSamples))
            if (scores.isNotEmpty()) out.add(toWindowScore(pos, scores))
            pos += hopSamples
        }
        // 윈도우가 하나도 안 나온 짧은 발화는 전체를 1윈도우로
        if (out.isEmpty() && audio.size >= SAMPLE_RATE / 2) {
            val scores = scoreAll(audio)
            if (scores.isNotEmpty()) out.add(toWindowScore(0, scores))
        }
        return out
    }

    /** 윈도우별 전체 등록화자 점수 (등록 순서 고정 배열) — 전환점 절단(스무딩·마진)용 */
    fun analyzeWindowsAll(audio: FloatArray, winSamples: Int, hopSamples: Int): Pair<List<String>, List<Pair<Int, FloatArray>>> {
        val names = enrolled.keys.toList()
        if (names.isEmpty()) return names to emptyList()
        val out = ArrayList<Pair<Int, FloatArray>>()
        var pos = 0
        while (pos + winSamples <= audio.size) {
            val query = getEmbedding(audio.copyOfRange(pos, pos + winSamples))
            if (query != null) {
                val v = FloatArray(names.size)
                names.forEachIndexed { i, nm ->
                    val emb = enrolled[nm]!!
                    var s = 0f
                    for (j in query.indices) s += query[j] * emb[j]
                    v[i] = s
                }
                out.add(pos to v)
            }
            pos += hopSamples
        }
        return names to out
    }

    fun release() = extractor.release()
}
