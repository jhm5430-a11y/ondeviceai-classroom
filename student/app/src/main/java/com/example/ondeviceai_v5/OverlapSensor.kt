package com.example.ondeviceai_v5

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 동시발화(중첩) 센서 — pyannote segmentation-3.0 (2026-08-24, 임베딩 동시상승 휴리스틱 대체).
 *
 * 배경: 기존 휴리스틱(SpeakerHelper 윈도우 2등 점수 동시상승 + F0)은 8/21 실토론 26분에서
 * 중첩 0건 감지 — 오프라인 스윕으로 한계 확정. pyannote seg-3.0(ONNX)은 같은 세션 PC 검증에서
 * 스팬 10개 전부 참조 전사의 턴 맞물림과 일치, 두 기기 교차검증 9/10+4/4 통과.
 * sherpa-onnx 공식 지원 모델이라 §5-1(단일 네이티브 스택) 안전.
 *
 * 파이프라인: 캡처 스레드가 feed()로 프레임 투입(연속성은 totalSamples로 검사, 끊기면 리셋)
 *  → 내부 10s 링버퍼, 5s hop마다 스냅샷을 전용 단일 스레드로 넘겨 process() (§5-2 단독 접근)
 *  → 화자별 세그먼트의 시간 교집합 = 중첩 스팬 (갭 0.4s 병합, ≥1.0s만 — PC 평가와 동일 규격)
 *  → 세션 ms로 변환·hop 중복 제거 후 RuleEngine.onOverlapSpan() 투입.
 * 추론이 밀리면 그 hop은 스킵 (sLM busy skip 패턴 — 캡처 스레드는 절대 블로킹 안 함).
 *
 * 검증용 CSV: logs/pyannote_<session>.csv — 창별 추론시간(태블릿 실측 요구사항)·스팬·배출 기록.
 */
class OverlapSensor(assetManager: AssetManager) {

    companion object {
        private const val TAG = "OverlapSensor"
        private const val SR = 16000
        private const val WIN_SAMPLES = SR * 10        // 10s 창 = pyannote seg-3.0 모델 청크와 일치
        private const val HOP_SAMPLES = SR * 5         // 5s hop (창 50% 겹침)
        private const val MIN_SPEECH_SAMPLES = SR * 1  // 창 내 VAD 말소리 1s 미만이면 추론 스킵 (절전)
        private const val MERGE_GAP_S = 0.4f           // 스팬 병합 갭 — tools/eval_pyannote_overlap.py와 동일
        private const val MIN_SPAN_S = 1.0f            // 최소 지속 — PC 검증 확정값 (P≥0.5·≥1.0s)
        private const val DEDUP_KEEP_MS = 120_000L     // 배출 이력 보관 (hop 중복 판정용)
    }

    private val diarizer = OfflineSpeakerDiarization(
        assetManager = assetManager,
        config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = "pyannote_seg3_int8.onnx"),
                numThreads = 1,
            ),
            // 클러스터링용 임베딩 — 화자식별(SpeakerHelper)과 같은 모델의 별도 인스턴스 (§5-2: 세션 공유 금지)
            // ★CAM++판: 모델 파일만 교체. clustering threshold는 sherpa 내부 metric이라 식별 cosine과 별개 →
            // 재캘리브 데이터 없어 0.5 유지(중첩감지는 기왕 경계선 기능, 현장 튜닝 대상). 식별엔 영향 없음
            embedding = SpeakerEmbeddingExtractorConfig(model = "speaker_campp.onnx", numThreads = 1),
            clustering = FastClusteringConfig(numClusters = -1, threshold = 0.5f),
        ),
    )

    // 추론 전용 단일 스레드 — diarizer 인스턴스는 이 스레드만 접근 (§5-2)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "overlap-sensor").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)

    // ── 링버퍼 (캡처 스레드 단독 접근 — 스냅샷 복사본만 executor로 넘어감) ──
    private val ring = FloatArray(WIN_SAMPLES)
    private val speechRing = BooleanArray(WIN_SAMPLES)
    private var writeIdx = 0
    private var filled = 0
    private var speechCount = 0        // speechRing 내 true 개수 (러닝 카운트)
    private var expectedPos = -1L      // 프레임 연속성 검사 (TTS 억제·등록 구간은 feed가 안 옴 → 리셋)
    private var sinceHop = 0
    private var skippedBusy = 0        // 추론이 밀려 스킵한 hop 수 (다음 CSV 행에 기록)

    @Volatile private var active = false
    @Volatile private var csv: OutputStreamWriter? = null

    // 배출 이력 (executor 스레드 단독) — hop 50% 겹침으로 같은 스팬이 두 창에 보이는 것을 1회만 배출
    private val emitted = ArrayList<LongArray>()

    /** 세션 시작 — 상태 리셋 + 검증 CSV 오픈 (UTF-8 BOM) */
    fun startSession(logsDir: File, sessionId: String) {
        filled = 0; writeIdx = 0; speechCount = 0; expectedPos = -1L; sinceHop = 0; skippedBusy = 0
        busy.set(false)
        executor.execute { emitted.clear() }
        try {
            if (!logsDir.exists()) logsDir.mkdirs()
            val f = File(logsDir, "pyannote_${sessionId.ifBlank { "session" }}.csv")
            csv = OutputStreamWriter(FileOutputStream(f), Charsets.UTF_8).apply {
                write("﻿winStartMs,winEndMs,time,speechSec,inferMs,nSegs,spans,emitted,skippedPrev\n")
                flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "pyannote CSV 생성 실패: $e"); csv = null
        }
        active = true
        Log.i(TAG, "중첩 센서 시작 (10s 창/5s hop, int8)")
    }

    fun stopSession() {
        active = false
        executor.execute {   // 진행 중 분석이 CSV에 쓰는 중일 수 있어 executor 뒤에서 닫음
            runCatching { csv?.close() }
            csv = null
        }
    }

    fun awaitStopped() { executor.submit {}.get() }

    /**
     * 캡처 스레드 프레임 훅 (32ms 주기, 경량 — arraycopy만).
     * totalSamples = 이 프레임 포함 누적 샘플 수 (세션 타임라인). TTS 억제·등록 구간에서
     * 호출이 끊기면 위치 불연속으로 감지해 창을 리셋한다 (스팬 좌표 오염 방지).
     */
    fun feed(frame: FloatArray, n: Int, totalSamples: Long, isSpeech: Boolean) {
        if (!active) return
        val startPos = totalSamples - n
        if (startPos != expectedPos) {   // 불연속 (첫 프레임 포함) → 창 리셋
            filled = 0; writeIdx = 0; speechCount = 0; sinceHop = 0
            java.util.Arrays.fill(speechRing, false)
        }
        expectedPos = totalSamples
        for (i in 0 until n) {
            if (filled >= WIN_SAMPLES && speechRing[writeIdx]) speechCount--
            ring[writeIdx] = frame[i]
            speechRing[writeIdx] = isSpeech
            if (isSpeech) speechCount++
            writeIdx = (writeIdx + 1) % WIN_SAMPLES
            if (filled < WIN_SAMPLES) filled++
        }
        sinceHop += n
        if (filled < WIN_SAMPLES || sinceHop < HOP_SAMPLES) return
        sinceHop = 0

        val winStartMs = (totalSamples - WIN_SAMPLES) * 1000L / SR
        val winEndMs = totalSamples * 1000L / SR
        val speech = speechCount
        if (speech < MIN_SPEECH_SAMPLES) return   // 말소리 없는 창 — 추론 생략 (CSV도 생략)
        if (!busy.compareAndSet(false, true)) {   // 이전 창 추론 진행 중 → 이번 hop 스킵
            skippedBusy++
            Log.w(TAG, "중첩 분석 skip — 이전 추론 진행 중 (${skippedBusy}회째)")
            return
        }
        // 링 → 선형 스냅샷 (캡처 스레드에서 복사 완료 후 executor로 — ring 공유 없음)
        val snap = FloatArray(WIN_SAMPLES)
        val tail = WIN_SAMPLES - writeIdx
        System.arraycopy(ring, writeIdx, snap, 0, tail)
        System.arraycopy(ring, 0, snap, tail, writeIdx)
        executor.execute {
            try { analyze(snap, winStartMs, winEndMs, speech) }
            catch (e: Throwable) { Log.e(TAG, "중첩 분석 실패", e) }
            finally { busy.set(false) }
        }
    }

    /** executor 스레드 — 10s 창 diarization → 화자간 세그먼트 교집합 = 중첩 스팬 */
    private fun analyze(samples: FloatArray, winStartMs: Long, winEndMs: Long, speechSamples: Int) {
        val t0 = System.currentTimeMillis()
        val segs = diarizer.process(samples)
        val inferMs = System.currentTimeMillis() - t0

        // 서로 다른 화자 세그먼트끼리의 시간 교집합 수집
        val raw = ArrayList<FloatArray>()   // [startSec, endSec] (창 내 좌표)
        for (i in segs.indices) for (j in i + 1 until segs.size) {
            if (segs[i].speaker == segs[j].speaker) continue
            val s = maxOf(segs[i].start, segs[j].start)
            val e = minOf(segs[i].end, segs[j].end)
            if (e > s) raw.add(floatArrayOf(s, e))
        }
        // 병합 (갭 ≤0.4s) 후 최소 지속(1.0s) 필터 — PC 평가 스크립트와 동일 규격
        raw.sortBy { it[0] }
        val spans = ArrayList<FloatArray>()
        for (r in raw) {
            val last = spans.lastOrNull()
            if (last != null && r[0] - last[1] <= MERGE_GAP_S) last[1] = maxOf(last[1], r[1])
            else spans.add(floatArrayOf(r[0], r[1]))
        }
        spans.retainAll { it[1] - it[0] >= MIN_SPAN_S }

        // 세션 ms 변환 + hop 중복 제거 → 신규 스팬만 판단단 투입
        val emittedNow = ArrayList<String>()
        for (sp in spans) {
            val sMs = winStartMs + (sp[0] * 1000).toLong()
            val eMs = winStartMs + (sp[1] * 1000).toLong()
            val dup = emitted.any { sMs < it[1] + 400 && eMs > it[0] - 400 }   // 기존 배출과 겹침/근접 = 같은 스팬
            if (!dup) {
                emitted.add(longArrayOf(sMs, eMs))
                RuleEngineHolder.engine?.onOverlapSpan(sMs, eMs - sMs)
                emittedNow.add("${mmss(sMs)}~${mmss(eMs)}")
                LessonOutbox.record(org.json.JSONObject().put("t","overlapSpan").put("s",sMs).put("e",eMs))
            }
        }
        while (emitted.isNotEmpty() && emitted.first()[1] < winEndMs - DEDUP_KEEP_MS) emitted.removeAt(0)

        val spanStr = spans.joinToString(";") { "%.1f-%.1f".format(it[0], it[1]) }
        try {
            csv?.apply {
                write("$winStartMs,$winEndMs,${mmss(winStartMs)},${"%.1f".format(speechSamples / SR.toFloat())}," +
                    "$inferMs,${segs.size},\"$spanStr\",\"${emittedNow.joinToString(";")}\",$skippedBusy\n")
                flush()
            }
        } catch (e: Exception) { Log.e(TAG, "pyannote CSV 기록 실패: $e") }
        skippedBusy = 0
        if (emittedNow.isNotEmpty())
            Log.i(TAG, "중첩 스팬 배출: ${emittedNow.joinToString(", ")} (추론 ${inferMs}ms)")
        else
            Log.d(TAG, "중첩 창 [${mmss(winStartMs)}~${mmss(winEndMs)}] segs=${segs.size} spans=0 (추론 ${inferMs}ms)")
    }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    /**
     * 오프라인 리플레이 (2026-08-24 인수인계 '남은 확인' — 기기 추론시간 실측 + PC 스팬 대조).
     * 16k mono PCM16 WAV를 10s 창/5s hop으로 동기 투입해 logs/pyannote_replay_<tag>.csv 산출.
     * 호출 스레드에서 전부 실행 (전용 인스턴스 전제 — 세션 feed와 병용 금지, §5-2).
     * 세션 엔진 미투입(RuleEngineHolder.engine null 세이프) — CSV·로그 산출이 목적.
     */
    fun replay(wavFile: File, logsDir: File, tag: String) {
        emitted.clear()
        try {
            if (!logsDir.exists()) logsDir.mkdirs()
            val f = File(logsDir, "pyannote_replay_$tag.csv")
            csv = OutputStreamWriter(FileOutputStream(f), Charsets.UTF_8).apply {
                write("﻿winStartMs,winEndMs,time,speechSec,inferMs,nSegs,spans,emitted,skippedPrev\n")
            }
            java.io.DataInputStream(java.io.BufferedInputStream(wavFile.inputStream())).use { din ->
                // WAV 파싱 — "data" 청크 탐색 (44B 고정 가정 안 함)
                val riff = ByteArray(12); din.readFully(riff)
                var dataLen = -1L
                while (true) {
                    val hdr = ByteArray(8)
                    din.readFully(hdr)
                    val id = String(hdr, 0, 4, Charsets.US_ASCII)
                    val len = ((hdr[4].toLong() and 0xFF)) or ((hdr[5].toLong() and 0xFF) shl 8) or
                            ((hdr[6].toLong() and 0xFF) shl 16) or ((hdr[7].toLong() and 0xFF) shl 24)
                    if (id == "data") { dataLen = len; break }
                    var skip = len
                    while (skip > 0) skip -= din.skip(skip)
                }
                val totalSamplesInFile = dataLen / 2
                val window = FloatArray(WIN_SAMPLES)
                val hopBytes = ByteArray(HOP_SAMPLES * 2)
                var pos = 0L        // 읽은 샘플 수
                var winFill = 0
                val t0 = System.currentTimeMillis()
                var nWin = 0
                while (pos < totalSamplesInFile) {
                    val want = minOf(HOP_SAMPLES.toLong(), totalSamplesInFile - pos).toInt() * 2
                    din.readFully(hopBytes, 0, want)
                    val nS = want / 2
                    // 창을 hop만큼 밀고 새 샘플 채움
                    if (winFill + nS <= WIN_SAMPLES) {
                        for (i in 0 until nS) window[winFill + i] = pcm16(hopBytes, i)
                        winFill += nS
                    } else {
                        val shift = winFill + nS - WIN_SAMPLES
                        System.arraycopy(window, shift, window, 0, winFill - shift)
                        winFill -= shift
                        for (i in 0 until nS) window[winFill + i] = pcm16(hopBytes, i)
                        winFill = WIN_SAMPLES
                    }
                    pos += nS
                    if (winFill < WIN_SAMPLES) continue
                    val endMs = pos * 1000L / SR
                    analyze(window.copyOf(), endMs - WIN_SAMPLES * 1000L / SR, endMs, WIN_SAMPLES)
                    nWin++
                }
                val took = System.currentTimeMillis() - t0
                Log.i(TAG, "리플레이 완료: 창 ${nWin}개, 총 ${took / 1000}s (창당 평균 ${if (nWin > 0) took / nWin else 0}ms) → ${f.absolutePath}")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "리플레이 실패", e)
        } finally {
            runCatching { csv?.close() }
            csv = null
        }
    }

    private fun pcm16(b: ByteArray, i: Int): Float {
        val v = ((b[i * 2].toInt() and 0xFF) or (b[i * 2 + 1].toInt() shl 8)).toShort()
        return v / 32768f
    }

    /** 앱 종료 (§5-6) — executor 정리 후 native 해제 */
    fun release() {
        active = false
        executor.shutdownNow()
        try { executor.awaitTermination(2, TimeUnit.SECONDS) }
        catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        runCatching { csv?.close() }
        csv = null
        diarizer.release()
    }
}
