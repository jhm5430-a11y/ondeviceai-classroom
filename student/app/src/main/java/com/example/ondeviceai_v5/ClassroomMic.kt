package com.example.ondeviceai_v5

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.Closeable

/** Both registration and live VAD consume normalized 16 kHz mono samples. */
class ClassroomMic private constructor(
    private val recorder: AudioRecord,
    private val shortBuffer: ShortArray?
) : Closeable {
    fun read(frame: FloatArray): Int {
        val buffer = shortBuffer
        val count = if (buffer == null) {
            recorder.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
        } else {
            val n = recorder.read(buffer, 0, frame.size, AudioRecord.READ_BLOCKING)
            for (i in 0 until n) frame[i] = buffer[i] / 32768f
            n
        }
        check(count > 0) { "마이크 입력 중단 ($count)" }
        return count
    }

    override fun close() {
        runCatching { recorder.stop() }
        recorder.release()
    }

    companion object {
        @SuppressLint("MissingPermission")
        fun open(rate: Int, frameSize: Int, preferPcm16: Boolean): ClassroomMic {
            val mono = AudioFormat.CHANNEL_IN_MONO
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            val float = AudioFormat.ENCODING_PCM_FLOAT
            val formats = if (preferPcm16) listOf(pcm, float) else listOf(float, pcm)
            for (format in formats) {
                val minBytes = AudioRecord.getMinBufferSize(rate, mono, format)
                if (minBytes <= 0) continue
                val bytes = if (format == pcm) 2 else 4
                var recorder: AudioRecord? = null
                try {
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.MIC, rate, mono, format,
                        maxOf(minBytes, frameSize * bytes * 2)
                    )
                    check(recorder.state == AudioRecord.STATE_INITIALIZED)
                    recorder.startRecording()
                    check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    Log.i("ClassroomMic", "Opened $rate Hz mono PCM ${bytes * 8} bit")
                    return ClassroomMic(recorder, if (format == pcm) ShortArray(frameSize) else null)
                } catch (e: RuntimeException) {
                    recorder?.release()
                    if (e is SecurityException) throw e
                    Log.w("ClassroomMic", "지원되지 않는 입력 형식 $format", e)
                }
            }
            error("마이크 연결과 오디오 입력 설정을 확인해 주세요.")
        }
    }
}
