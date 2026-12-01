package com.example.ondeviceai_v5

import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 발화 세그먼트 WAV 저장 (16kHz mono 16-bit PCM).
 * 전체 PCM을 메모리 버퍼에 만들어 한 번에 기록 — 스트리밍 직접 쓰기는 zero-byte WAV 이력 (§5-3).
 */
object WavWriter {

    fun save(file: File, samples: FloatArray, sampleRate: Int = 16000) {
        val dataSize = samples.size * 2
        val buf = ByteArrayOutputStream(44 + dataSize)

        buf.writeAscii("RIFF")
        buf.writeIntLE(36 + dataSize)
        buf.writeAscii("WAVE")
        buf.writeAscii("fmt ")
        buf.writeIntLE(16)
        buf.writeShortLE(1)                 // PCM
        buf.writeShortLE(1)                 // mono
        buf.writeIntLE(sampleRate)
        buf.writeIntLE(sampleRate * 2)      // byte rate
        buf.writeShortLE(2)                 // block align
        buf.writeShortLE(16)                // bits per sample
        buf.writeAscii("data")
        buf.writeIntLE(dataSize)

        for (s in samples) {
            val v = (s.coerceIn(-1f, 1f) * 32767f).toInt()
            buf.write(v and 0xFF)
            buf.write((v shr 8) and 0xFF)
        }

        file.writeBytes(buf.toByteArray())
    }

    private fun ByteArrayOutputStream.writeAscii(s: String) {
        for (c in s) write(c.code)
    }

    private fun ByteArrayOutputStream.writeIntLE(v: Int) {
        write(v and 0xFF); write((v shr 8) and 0xFF)
        write((v shr 16) and 0xFF); write((v shr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeShortLE(v: Int) {
        write(v and 0xFF); write((v shr 8) and 0xFF)
    }
}
