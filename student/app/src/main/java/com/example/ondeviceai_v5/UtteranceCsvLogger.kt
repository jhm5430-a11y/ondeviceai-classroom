package com.example.ondeviceai_v5

import android.content.Context
import android.util.Log
import java.io.File

/**
 * UtteranceEvent CSV 로깅 — §4 스키마 그대로 + 부가 품질 지표.
 * UTF-8 BOM (Excel 호환, §7). adb pull 회수 편의를 위해 external files dir 사용 (§12).
 */
class UtteranceCsvLogger(context: Context, fileName: String = "utterance_log.csv") {

    companion object {
        private const val TAG = "UtteranceCsvLogger"
        private const val HEADER =
            "sessionId,groupId,speakerId,startMs,endMs,text,confidence,wavPath,speakerScore,sttMs,audioDurSec," +
                "overlap,secondSpeakerId,secondScore,f0_1,f0_2"
    }

    val file: File

    init {
        val dir = context.getExternalFilesDir("logs") ?: context.filesDir
        if (!dir.exists()) dir.mkdirs()
        file = File(dir, fileName)
        if (!file.exists() || file.length() == 0L) {
            file.outputStream().use { out ->
                out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                out.write((HEADER + "\n").toByteArray(Charsets.UTF_8))
            }
        }
    }

    fun append(event: UtteranceEvent, speakerScore: Float, sttMs: Long, audioDurSec: Float) {
        try {
            val row = listOf(
                event.sessionId,
                event.groupId,
                event.speakerId,
                event.startMs.toString(),
                event.endMs.toString(),
                "\"${event.text.replace("\"", "\"\"")}\"",
                "%.3f".format(event.confidence),
                event.wavPath ?: "",
                "%.3f".format(speakerScore),
                sttMs.toString(),
                "%.2f".format(audioDurSec),
                if (event.overlap) "1" else "0",
                event.secondSpeakerId ?: "",
                "%.3f".format(event.secondScore),
                "%.0f".format(event.f0Primary),
                "%.0f".format(event.f0Secondary),
            ).joinToString(",")
            file.appendText(row + "\n", Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "CSV 저장 실패: $e")
        }
    }
}
