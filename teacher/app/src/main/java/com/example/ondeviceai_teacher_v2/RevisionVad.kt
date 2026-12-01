package com.example.ondeviceai_teacher_v2

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * sherpa-onnx 내장 Silero VAD (§5-1 — android-vad 금지).
 *
 * 역할: **실시간 1차 세그먼터**. 캡처 스레드가 오디오를 스트리밍으로 밀어넣으면(accept),
 * VAD가 음성 구간을 확정할 때마다 poll()로 꺼내 하나의 turn(발화)으로 처리.
 * → 화자가 바뀌는 turn마다 세그먼트가 끊겨 별도 발화 이벤트로 분리됨.
 *
 * 실시간 '말하는 중' UI 표시는 RMS가 담당(§5-4). VAD는 세그먼트 확정 전용.
 * 같은 Vad 인스턴스는 **캡처 스레드에서만** 접근 (§5-2).
 */
class RevisionVad(assetManager: AssetManager) {

    companion object {
        private const val TAG = "RevisionVad"
        private const val SAMPLE_RATE = 16000
        const val WINDOW_SIZE = 512
    }

    private val vad: Vad

    init {
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = "silero_vad.onnx",
                threshold = 0.5f,
                minSilenceDuration = 0.3f,    // 8/24 재전사 검증값 — isSpeechDetected가 0.3s 무발화 후 꺼짐
                minSpeechDuration = 0.25f,    // 짧은 숨소리/노이즈 컷
                windowSize = WINDOW_SIZE,
                maxSpeechDuration = 6.0f,     // (detect 전용이라 미사용이나 재전사 검증값으로 정렬)
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
        )
        vad = Vad(assetManager = assetManager, config = config)
        Log.d(TAG, "Silero VAD 초기화 완료 (실시간 스트리밍 세그먼터)")
    }

    /** 캡처 스레드 단독 호출 (§5-2). 16kHz mono float 프레임(권장 512 길이)을 스트림에 투입. */
    fun accept(frame: FloatArray) = vad.acceptWaveform(frame)

    /**
     * 침묵감지용 (2026-08-05): 프레임 투입 후 "지금 말소리 진행 중" 여부만 반환.
     * RMS 게이트는 실녹음 침묵 구간의 부스럭거림·숨소리를 상시 통과시켜 어떤 게이트
     * 값으로도 15s+ 무음이 안 생겼음(flip 대학B 실측) — 에너지가 아니라 음성 분류로 판정.
     * 확정 세그먼트는 사용하지 않으므로 즉시 비워 메모리 성장 방지. 캡처 스레드 단독(§5-2).
     */
    fun acceptAndDetect(frame: FloatArray): Boolean {
        vad.acceptWaveform(frame)
        while (!vad.empty()) vad.pop()
        return vad.isSpeechDetected()
    }

    /**
     * 확정된 음성 세그먼트 하나를 꺼냄(없으면 null).
     * `SpeechSegment.start`는 reset 이후 누적 스트림에서의 시작 샘플 오프셋.
     */
    fun poll(): SpeechSegment? {
        if (vad.empty()) return null
        val seg = vad.front()
        vad.pop()
        return seg
    }

    /** 세션 종료 시 호출 — 버퍼에 남은 음성을 마지막 세그먼트로 토해냄. */
    fun flush() = vad.flush()

    /** 세션 시작 시 호출 — 스트림 타임라인을 0으로 초기화. */
    fun reset() = vad.reset()

    fun release() = vad.release()
}
