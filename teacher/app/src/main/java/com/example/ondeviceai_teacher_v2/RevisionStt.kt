package com.example.ondeviceai_teacher_v2

import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/**
 * Moonshine tiny-ko STT — moonshinetest 검증 패턴 이식.
 * v2 포맷은 cachedDecoder가 아니라 mergedDecoder (§13).
 *
 * 같은 recognizer 인스턴스는 sttExecutor 단일 스레드에서만 접근 (§5-2).
 */
class RevisionStt(modelDir: File, val engine: String = "moonshine_tiny_ko",wordTimestamps: Boolean=false) {

    companion object {
        private const val TAG = "RevisionStt"
        private const val SAMPLE_RATE = 16000
    }

    data class Result(
        val text: String,
        val rtf: Float,
        val elapsedMs: Long,
        val audioDurSec: Float,
        val tokens: List<String> = emptyList(),
        val timestamps: List<Float> = emptyList(),
        val durations: List<Float> = emptyList(),
    )

    private val recognizer: OfflineRecognizer

    init {
        require(engine in setOf("moonshine_tiny_ko","sensevoice_ko_int8","whisper_small_ko_int8","whisper_large_v3_ko_int8")) { "지원하지 않는 STT 엔진: $engine" }
        require(!wordTimestamps || engine.startsWith("whisper_")) { "이 엔진의 단어 시각 출력을 지원하지 않습니다" }
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = if(engine == "whisper_large_v3_ko_int8")128 else 80),
            modelConfig = if (engine == "sensevoice_ko_int8") OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = File(modelDir, "model.int8.onnx").absolutePath,
                    language = "ko",
                    useInverseTextNormalization = false,
                ),
                tokens = File(modelDir, "tokens.txt").absolutePath,
                numThreads = 4,
                provider = "cpu",
                debug = false,
            ) else if (engine == "whisper_small_ko_int8" || engine == "whisper_large_v3_ko_int8") OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(modelDir, if(engine == "whisper_large_v3_ko_int8")"large-v3-encoder.int8.onnx" else "small-encoder.int8.onnx").absolutePath,
                    decoder = File(modelDir, if(engine == "whisper_large_v3_ko_int8")"large-v3-decoder.int8.onnx" else "small-decoder.int8.onnx").absolutePath,
                    language = "ko", task = "transcribe",
                    enableTokenTimestamps = wordTimestamps,
                ),
                tokens = WhisperByteTransport.tokenFile(File(modelDir, if(engine == "whisper_large_v3_ko_int8")"large-v3-tokens.txt" else "small-tokens.txt")).absolutePath,
                numThreads = 4, provider = "cpu", debug = false,
            ) else OfflineModelConfig(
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
        Log.d(TAG, "$engine 초기화 완료")
    }

    fun transcribe(audio: FloatArray): Result {
        require(audio.isNotEmpty())
        require(!engine.startsWith("whisper_") || audio.size<30*SAMPLE_RATE) { "Whisper 입력은 30초 미만이어야 합니다" }
        val startMs = System.currentTimeMillis()
        val stream = recognizer.createStream()
        val result=try {
            stream.acceptWaveform(audio,SAMPLE_RATE);recognizer.decode(stream);recognizer.getResult(stream)
        } finally { stream.release() }

        val elapsedMs = System.currentTimeMillis() - startMs
        val audioDurSec = audio.size / SAMPLE_RATE.toFloat()
        val rtf = elapsedMs / (audioDurSec * 1000f)
        val decoded=if(engine.startsWith("whisper_"))WhisperByteTransport.decode(result.text,result.tokens.toList(),result.timestamps.toList(),result.durations.toList()) else null
        val text=decoded?.text ?: result.text
        Log.d(TAG, "STT: \"${text}\" | RTF=${"%.3f".format(rtf)} | ${elapsedMs}ms")
        return Result(text,rtf,elapsedMs,audioDurSec,decoded?.tokens ?: result.tokens.toList(),decoded?.times ?: result.timestamps.toList(),decoded?.durations ?: result.durations.toList())
    }

    fun release() = recognizer.release()

}
