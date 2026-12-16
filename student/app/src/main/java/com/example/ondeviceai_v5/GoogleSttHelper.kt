package com.example.ondeviceai_v5

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 구글 온디바이스 STT를 동기 transcribe()로 감싼 어댑터 — SttHelper(Moonshine) 드롭인 대체.
 * 결과 품질 검증됨: 9s 세그 27% CER(S11) vs Moonshine 48% (메모리 [[google-ondevice-stt-wins]]).
 *
 * ⚠️ S11(Android16/AiAi)은 파일주입(seekable PFD)이 ERROR_CLIENT로 실패 → **스트리밍 파이프 주입 필수**.
 * SpeechRecognizer는 비동기·메인스레드 API → mainExecutor로 호출하고 CountDownLatch로 블로킹 동기화.
 * 단일 세션이라 transcribe()는 synchronized로 직렬화 (동시 startListening 금지).
 */
class GoogleSttHelper(private val ctx: Context, private val mainExecutor: Executor) {

    companion object {
        private const val TAG = "GoogleSttHelper"
        // AiAi(com.google.android.as)는 지속 디코드 13~18분에 하드 사망(실측) — recognizer 재생성
        // 무효, 프로세스 킬만 유효. → Shizuku force-stop 선제 리셋으로 대체 (구 5분 주기
        // recognizer-only 선제 재생성은 하드 사망에 무효 실측되어 제거).
        private const val AIAI_RESET_SOFT_MS = 8 * 60 * 1000L    // 8분 경과 후 침묵 정렬 리셋
        private const val AIAI_RESET_HARD_MS = 12 * 60 * 1000L   // 12분 하드캡 — 침묵 안 와도 무조건
        private const val AIAI_RESET_SILENCE_MS = 3_000L         // 침묵 지속 3초 이상에 정렬
        private const val AIAI_STALL_MS = 35_000L                // 스톨: 전사 시도 중인데 성공 전사가 35초째 없으면 무증상 사망 → 즉시 리셋
    }

    @Volatile private var recognizer: SpeechRecognizer? = null
    private val lock = Any()
    @Volatile private var transcribing = false     // 전사 진행 중 여부 (선제 리셋 침묵조건 가드)
    @Volatile private var justRecreated = false    // 재생성 직후 첫 세그먼트 관찰용
    @Volatile private var lastTranscriptMs = 0L    // 마지막 성공 전사 시각 — 스톨 워치독 (2026-08-26)
    @Volatile private var lastAttemptMs = 0L       // 마지막 전사 시도 시각 (세그 유입 = 발화 있음)
    @Volatile var onSttStall: (() -> Unit)? = null // 스톨 리셋 발생 시 콜백 — 교사 진동알림 + 개입 홀드

    // ─── AiAi 선제 리셋 (세션 시작/마지막 리셋 시각 추적, 세션 중에만 동작) ───
    @Volatile private var sessionStartMs = 0L
    @Volatile private var lastAiaiResetMs = 0L
    @Volatile private var aiaiResetting = false

    /** 세션 시작 — 선제 리셋 타이머 기준 시각 설정 */
    fun onSessionStart() {
        sessionStartMs = System.currentTimeMillis()
        lastAiaiResetMs = sessionStartMs
        lastTranscriptMs = sessionStartMs   // 세션 초반 스톨 오탐 방지
    }

    /** 세션 종료 — 선제 리셋 비활성 */
    fun onSessionStop() { sessionStartMs = 0L }

    /**
     * AiAi 선제 리셋 — 캡처 스레드가 프레임마다 호출 (내부 가드 경량).
     * silenceMs = 현재 이어진 침묵 길이(RMS 조용 + VAD 무발화 + 세그 버퍼 없음), 발화 중이면 0.
     * · 마지막 리셋 후 8분 경과 && 침묵 ≥3s && 전사 유휴 → Shizuku force-stop + recognizer 재생성
     * · 12분 경과(하드캡) → 침묵 안 와도 무조건 리셋
     * 리셋 직후 몇 초 전사 공백은 수용 (침묵 정렬이라 유실 ≈0).
     */
    fun maybePreventiveReset(silenceMs: Long) {
        if (sessionStartMs == 0L || aiaiResetting) return
        val now = System.currentTimeMillis()
        val sinceReset = now - lastAiaiResetMs
        val hard = sinceReset >= AIAI_RESET_HARD_MS
        val soft = sinceReset >= AIAI_RESET_SOFT_MS &&
                silenceMs >= AIAI_RESET_SILENCE_MS && !transcribing
        // 스톨: 세그(발화)는 최근에도 유입됐는데(lastAttemptMs ≤6s) 성공 전사가 35초째 없음 = 무증상 사망.
        // 시간기반 8/12분을 안 기다리고 즉시 리셋 + 교사 진동알림/개입 홀드 (2026-08-26 사용자)
        val stall = lastTranscriptMs > 0L && now - lastTranscriptMs >= AIAI_STALL_MS &&
                now - lastAttemptMs <= 6_000L
        if (!hard && !soft && !stall) return
        aiaiResetting = true
        lastAiaiResetMs = now
        lastTranscriptMs = now   // 리셋 직후 스톨 재트리거 방지 (복구 유예)
        val sessionMin = (now - sessionStartMs) / 60000.0
        val mode = if (stall) "스톨" else if (hard) "하드캡" else "침묵 정렬"
        thread {
            try {
                val ok = AiaiResetter.forceStopAiai()
                // AiAi 프로세스가 죽었으니 기존 recognizer는 stale — 폐기, 다음 호출이 새로 생성
                mainExecutor.execute {
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    justRecreated = true
                }
                Log.i("AiaiReset", "리셋 ($mode, 세션 ${"%.1f".format(sessionMin)}분, forceStop=$ok)")
                RuleEngineHolder.eventLogSink?.invoke("🔄 STT 리셋 ($mode)\n")
                if (stall) runCatching { onSttStall?.invoke() }   // 교사 진동알림 + 개입 홀드 (스톨일 때만)
            } finally {
                aiaiResetting = false
            }
        }
    }

    /** 블로킹 전사. SttHelper.Result 호환 반환. speakerExecutor/sttExecutor 등 백그라운드 스레드에서 호출. */
    fun transcribe(audio: FloatArray, sampleRate: Int = 16000): SttHelper.Result = synchronized(lock) {
        transcribing = true
        try { transcribeLocked(audio, sampleRate) } finally { transcribing = false }
    }

    private fun transcribeLocked(audio: FloatArray, sampleRate: Int): SttHelper.Result {
        lastAttemptMs = System.currentTimeMillis()   // 세그 유입 = 발화 있음 (스톨 판정 기준)
        val coldStart = justRecreated; justRecreated = false
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        val err = AtomicInteger(0)
        val t0 = System.currentTimeMillis()

        mainExecutor.execute {
            var pipe: Array<ParcelFileDescriptor>? = null
            try {
                // 인스턴스 재사용(워밍업 유지). 매 발화 destroy+재생성하면 온디바이스 서비스가 끊겨
                // ERROR_SERVER_DISCONNECTED(11)/NO_MATCH(7)로 전사 전멸함(실측). 재생성은 하드에러 때만(onError).
                val sr = recognizer
                    ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx).also { recognizer = it }
                pipe = ParcelFileDescriptor.createPipe()
                val readSide = pipe[0]; val writeSide = pipe[1]
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(b: Bundle) {
                        b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            ?.takeIf { it.isNotBlank() }?.let { out.set(it) }
                        runCatching { readSide.close() }; latch.countDown()
                    }
                    override fun onError(error: Int) {
                        err.set(error)
                        // 하드에러(서비스 끊김/BUSY/클라이언트)만 인스턴스 폐기 → 다음 호출이 새로 생성(self-heal).
                        // NO_MATCH(7)/SPEECH_TIMEOUT(6)은 정상 무음이므로 재생성 안 함(churn 방지).
                        if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT) {
                            mainExecutor.execute { runCatching { recognizer?.destroy() }; recognizer = null; justRecreated = true }
                        }
                        runCatching { readSide.close() }; latch.countDown()
                    }
                    override fun onPartialResults(b: Bundle) {
                        b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            ?.takeIf { it.isNotBlank() }?.let { out.set(it) }
                    }
                    override fun onReadyForSpeech(p: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(v: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(t: Int, p: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readSide)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, sampleRate)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                }
                // 별도 스레드로 PCM16 스트리밍 주입 후 close(EOF) → 인식기 최종 결과 트리거
                thread {
                    runCatching {
                        ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { os ->
                            val buf = ByteArray(8192); var bi = 0
                            for (s in audio) {
                                val v = (s.coerceIn(-1f, 1f) * 32767f).toInt()
                                buf[bi++] = (v and 0xFF).toByte()
                                buf[bi++] = ((v shr 8) and 0xFF).toByte()
                                if (bi >= buf.size) { os.write(buf, 0, bi); bi = 0 }
                            }
                            if (bi > 0) os.write(buf, 0, bi)
                            os.flush()
                        }
                    }
                    runCatching { writeSide.close() }
                }
                sr.startListening(intent)
            } catch (e: Exception) {
                pipe?.forEach { runCatching { it.close() } }
                err.set(SpeechRecognizer.ERROR_CLIENT)
                Log.e(TAG, "startListening 실패: $e")
                latch.countDown()
            }
        }

        val timeoutSec = (audio.size / sampleRate.toLong()) + 8
        val done = latch.await(timeoutSec, TimeUnit.SECONDS)
        if (!done) {
            // 타임아웃 → 멈춘 인스턴스 완전 폐기(다음 호출이 새로 생성). cancel만으론 열화 누적.
            mainExecutor.execute { runCatching { recognizer?.destroy() }; recognizer = null; justRecreated = true }
            Log.w(TAG, "전사 타임아웃 (${timeoutSec}s) — recognizer 재생성 예약")
        }
        // A rejected audio source or unavailable language requires local decoding.
        // A valid silence/no-match response remains empty.
        val code = err.get()
        if (!done || (code != 0 && code != SpeechRecognizer.ERROR_NO_MATCH &&
                    code != SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
            throw IllegalStateException("기기 내 음성 인식 실패 ($code, timeout=${!done})")
        }
        val elapsed = System.currentTimeMillis() - t0
        val dur = audio.size / sampleRate.toFloat()
        val text = out.get()
        if (text.isNotBlank()) lastTranscriptMs = System.currentTimeMillis()   // 성공 전사 → 스톨 타이머 리셋
        if (text.isBlank()) Log.d(TAG, "빈 결과 (onError=${err.get()})")
        else Log.d(TAG, "STT: \"$text\" | ${elapsed}ms")
        // 콜드스타트 오전사 분석용 — 특별 처리 없이 로그만 (재생성 직후 첫 세그먼트)
        if (coldStart) Log.i(TAG, "재생성 직후 첫 세그먼트 전사 (콜드스타트 관찰): \"$text\" | ${elapsed}ms")
        return SttHelper.Result(text, if (dur > 0f) elapsed / 1000f / dur else 0f, elapsed, dur)
    }

    fun release() {
        mainExecutor.execute { runCatching { recognizer?.destroy() }; recognizer = null }
    }
}
