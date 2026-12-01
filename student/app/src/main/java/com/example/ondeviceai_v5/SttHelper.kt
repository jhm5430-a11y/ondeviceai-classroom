package com.example.ondeviceai_v5

import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File

/**
 * Moonshine tiny-ko STT — moonshinetest 검증 패턴 이식.
 * v2 포맷은 cachedDecoder가 아니라 mergedDecoder (§13).
 *
 * 같은 recognizer 인스턴스는 sttExecutor 단일 스레드에서만 접근 (§5-2).
 */
class SttHelper(modelDir: File) {

    companion object {
        private const val TAG = "SttHelper"
        private const val SAMPLE_RATE = 16000
    }

    data class Result(
        val text: String,
        val rtf: Float,
        val elapsedMs: Long,
        val audioDurSec: Float,
    )

    private val recognizer: OfflineRecognizer

    init {
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    encoder = File(modelDir, "encoder_model.ort").absolutePath,
                    mergedDecoder = File(modelDir, "decoder_model_merged.ort").absolutePath,
                ),
                tokens = File(modelDir, "tokens.txt").absolutePath,
                numThreads = 4,
                provider = "cpu",
                debug = false,
            )
        )
        recognizer = OfflineRecognizer(config = config)
        Log.d(TAG, "Moonshine tiny-ko 초기화 완료")
    }

    fun transcribe(audio: FloatArray): Result {
        val startMs = System.currentTimeMillis()
        val stream = recognizer.createStream()
        stream.acceptWaveform(audio, SAMPLE_RATE)
        recognizer.decode(stream)
        val result = recognizer.getResult(stream)
        stream.release()

        val elapsedMs = System.currentTimeMillis() - startMs
        val audioDurSec = audio.size / SAMPLE_RATE.toFloat()
        val rtf = elapsedMs / (audioDurSec * 1000f)
        Log.d(TAG, "STT: \"${result.text}\" | RTF=${"%.3f".format(rtf)} | ${elapsedMs}ms")
        return Result(result.text, rtf, elapsedMs, audioDurSec)
    }

    fun release() = recognizer.release()
}
