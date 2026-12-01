package com.example.ondeviceai_v5

import android.util.Log
import java.io.File

/**
 * 순수 Kotlin SentencePiece(BPE) 토크나이저 (2026-09-04) — EmbeddingGemma용.
 * 네이티브 .so 미추가 = §5-1 ABI 충돌 위험 원천 차단(sherpa onnxruntime와 무관).
 *
 * vocab 자산: slm/gemma_spm.vocab (PC에서 sentencepiece.model→덤프, id순 "piece\tscore\ttype",
 *   piece의 \n·\t·\\는 이스케이프). 262144개. type: N=normal C=control B=byte U=unk D=userdef.
 *
 * 인코딩(SentencePiece BPE 파리티):
 *  1) 정규화 = identity, add_dummy_prefix=false. 공백(' ')→▁(U+2581) 치환.
 *  2) 초기 심볼 = 유니코드 코드포인트. vocab에 없는 코드포인트는 즉시 byte-fallback(<0xNN>).
 *  3) 인접 쌍 중 병합 결과가 vocab에 있고 score 최대인 것을 반복 병합(표준 SP-BPE).
 *  4) 최종 심볼 id화. BOS(2)·EOS(1) 부착, seqLen(256)로 pad(0)/truncate.
 * 검증: slm/spm_parity.json이 있으면 세션 시작 시 자기검증(로그).
 */
class SpTokenizer private constructor(
    private val pieceToId: HashMap<String, Int>,
    private val scores: FloatArray,
    private val byteBase: Int,           // '<0x00>' 토큰의 id (byte b → byteBase+b)
    val bosId: Int, val eosId: Int, val unkId: Int, val padId: Int,
) {
    companion object {
        private const val TAG = "SpTokenizer"
        private const val SPACE = '▁'   // ▁

        /** slm/gemma_spm.vocab 로드 (한 번, 수백 ms). 실패 시 null → 임베딩 비활성 폴백 */
        fun load(vocabFile: File): SpTokenizer? {
            if (!vocabFile.exists()) { Log.i(TAG, "vocab 없음: ${vocabFile.name}"); return null }
            return try {
                val t0 = System.currentTimeMillis()
                val map = HashMap<String, Int>(300000)
                val scoreList = ArrayList<Float>(262144)
                var bos = 2; var eos = 1; var unk = 3; var pad = 0; var byteBase = -1
                var id = 0
                vocabFile.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                    // "piece\tscore\ttype" — piece 안의 \t/\n/\\는 이스케이프되어 있음.
                    // 마지막 두 필드가 score·type이므로 뒤에서 두 번의 탭으로 분리
                    val t2 = line.lastIndexOf('\t')
                    val t1 = if (t2 > 0) line.lastIndexOf('\t', t2 - 1) else -1
                    if (t1 < 0) { id++; scoreList.add(0f); return@forEachLine }
                    val rawPiece = line.substring(0, t1)
                    val score = line.substring(t1 + 1, t2).toFloatOrNull() ?: 0f
                    val type = line.substring(t2 + 1)
                    val piece = unescape(rawPiece)
                    scoreList.add(score)
                    when (type) {
                        "C" -> when (piece) { "<bos>" -> bos = id; "<eos>" -> eos = id; "<pad>" -> pad = id }
                        "U" -> unk = id
                        "B" -> { if (byteBase < 0 && piece == "<0x00>") byteBase = id }
                    }
                    // byte/control/userdef도 pieceToId에 넣어 병합 매칭에 사용 (일반 piece 위주)
                    map[piece] = id
                    id++
                }
                if (byteBase < 0) byteBase = map["<0x00>"] ?: -1
                Log.i(TAG, "vocab 로드 ${id}개 (${System.currentTimeMillis() - t0}ms) bos=$bos eos=$eos byteBase=$byteBase")
                SpTokenizer(map, scoreList.toFloatArray(), byteBase, bos, eos, unk, pad)
            } catch (e: Throwable) {
                Log.e(TAG, "vocab 로드 실패", e); null
            }
        }

        private fun unescape(s: String): String {
            if ('\\' !in s) return s
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        'n' -> { sb.append('\n'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        else -> { sb.append(c); i++ }
                    }
                } else { sb.append(c); i++ }
            }
            return sb.toString()
        }
    }

    /** 텍스트 → 토큰 id 목록 (BOS/EOS 미포함, encode()가 부착) */
    private fun pieces(text: String): List<Int> {
        val norm = text.replace(' ', SPACE)
        // 초기 심볼: 코드포인트 문자열. vocab에 없으면 byte-fallback 예약(뒤에서 처리)
        val syms = ArrayList<String>(norm.length)
        var i = 0
        while (i < norm.length) {
            val cp = norm.codePointAt(i)
            syms.add(String(Character.toChars(cp)))
            i += Character.charCount(cp)
        }
        // 표준 SP-BPE: 병합 결과가 vocab에 있고 score 최대인 인접쌍을 반복 병합
        while (true) {
            var bestIdx = -1; var bestScore = Float.NEGATIVE_INFINITY; var bestMerged: String? = null
            for (k in 0 until syms.size - 1) {
                val merged = syms[k] + syms[k + 1]
                val id = pieceToId[merged] ?: continue
                val sc = scores[id]
                if (sc > bestScore) { bestScore = sc; bestIdx = k; bestMerged = merged }
            }
            if (bestIdx < 0) break
            syms[bestIdx] = bestMerged!!
            syms.removeAt(bestIdx + 1)
        }
        // id화 — vocab에 있으면 그 id, 없으면 byte-fallback(UTF-8 바이트별 <0xNN>)
        val out = ArrayList<Int>(syms.size)
        for (s in syms) {
            val id = pieceToId[s]
            if (id != null) out.add(id)
            else if (byteBase >= 0) for (b in s.toByteArray(Charsets.UTF_8)) out.add(byteBase + (b.toInt() and 0xFF))
            else out.add(unkId)
        }
        return out
    }

    /** 프롬프트+텍스트 → [BOS ... EOS] 패딩된 int 배열 (seqLen 고정) */
    fun encode(text: String, seqLen: Int): IntArray {
        val body = pieces(text)
        val ids = ArrayList<Int>(body.size + 2)
        ids.add(bosId); ids.addAll(body); ids.add(eosId)
        val arr = IntArray(seqLen) { padId }
        val n = minOf(ids.size, seqLen)
        for (k in 0 until n) arr[k] = ids[k]
        // truncate 시 마지막을 EOS로 강제(문장 종결 신호 보존)
        if (ids.size > seqLen) arr[seqLen - 1] = eosId
        return arr
    }
}
