package com.example.ondeviceai_v5

import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 세션 전체 연속 녹음 (16kHz mono 16-bit PCM WAV).
 *
 * 발화 세그먼트 WAV(짧음)는 메모리 버퍼 일괄 기록(§5-3)이지만, 세션 전체(수십 분)는
 * 메모리에 못 들고 있으므로 **파일 스트리밍**이 불가피하다. zero-byte WAV(§5-3) 함정은
 * placeholder 헤더 → PCM append → 종료 시 RandomAccessFile로 길이 확정(v1 검증 패턴)으로 회피.
 *
 * 전원 급단전 방어(2026-09-16): 10초 분량마다 flush+fsync 후 헤더 길이를 갱신한다.
 * 배터리 방전·크래시·강제종료 등 finalizeAndClose()가 못 불리는 어떤 경우에도
 * 마지막 갱신 시점까지는 표준 플레이어로 바로 열리는 정상 WAV로 남는다 (최대 유실 ~10초).
 *
 * RAM 부담 없음: 버퍼(BufferedOutputStream)만 메모리, 본체는 디스크. 16-bit PCM ≈ 115MB/시간.
 * 캡처 스레드에서만 write 호출 (단일 스레드 IO).
 */
class SessionRecorder(private val file: File, private val sampleRate: Int = 16000) {

    companion object {
        private const val TAG = "SessionRecorder"
        // 헤더 주기 갱신 간격: 10초 분량 (16kHz × 2byte = 32,000B/s)
        private const val HEADER_REFRESH_BYTES = 320_000L
    }

    private val fos = FileOutputStream(file)
    private val out = BufferedOutputStream(fos)
    private val headerRaf = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private var lastHeaderBytes = 0L
    private var closed = false

    init {
        out.write(ByteArray(44))   // 헤더 자리 확보(placeholder) — 주기 갱신·종료 시 채움
    }

    /** 캡처 스레드에서 매 프레임 호출 */
    fun write(frame: FloatArray, n: Int) {
        if (closed) return
        val buf = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (frame[i].coerceIn(-1f, 1f) * 32767f).toInt()
            buf[i * 2] = (v and 0xFF).toByte()
            buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        out.write(buf)
        dataBytes += buf.size
        if (dataBytes - lastHeaderBytes >= HEADER_REFRESH_BYTES) refreshHeader()
    }

    /**
     * 주기 헤더 갱신 — 언제 꺼져도 그 시점까지 재생 가능한 WAV 유지.
     * 캡처 스레드에서만 호출(§5-2 단일 스레드 IO). fsync는 10초에 1회 320KB라 지연 무시 가능.
     * 실패해도 녹음 본체는 계속 — 종료 시 finalizeAndClose()가 최종 확정.
     */
    private fun refreshHeader() {
        lastHeaderBytes = dataBytes
        try {
            out.flush()
            headerRaf.seek(0)
            headerRaf.write(buildHeader(dataBytes.toInt(), sampleRate))
            fos.fd.sync()   // 데이터+헤더 모두 OS 캐시 → 디스크 (급단전 유실 방지)
        } catch (e: Exception) {
            Log.w(TAG, "헤더 주기 갱신 실패(녹음은 계속): $e")
        }
    }

    /** 세션 종료 — 버퍼 flush 후 헤더 길이 확정 */
    fun finalizeAndClose(): String? {
        if (closed) return file.absolutePath
        closed = true
        return try {
            out.flush(); out.close()
            headerRaf.seek(0)
            headerRaf.write(buildHeader(dataBytes.toInt(), sampleRate))
            headerRaf.fd.sync()
            headerRaf.close()
            Log.d(TAG, "세션 녹음 저장: ${file.absolutePath} (${dataBytes} bytes)")
            file.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "세션 녹음 마무리 실패: $e"); null
        }
    }

    private fun buildHeader(dataSize: Int, sr: Int): ByteArray {
        val b = ByteArray(44)
        fun ascii(off: Int, s: String) { for (i in s.indices) b[off + i] = s[i].code.toByte() }
        fun intLE(off: Int, v: Int) {
            b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte()
            b[off + 2] = ((v shr 16) and 0xFF).toByte(); b[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun shortLE(off: Int, v: Int) { b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte() }
        ascii(0, "RIFF"); intLE(4, 36 + dataSize); ascii(8, "WAVE")
        ascii(12, "fmt "); intLE(16, 16); shortLE(20, 1); shortLE(22, 1)
        intLE(24, sr); intLE(28, sr * 2); shortLE(32, 2); shortLE(34, 16)
        ascii(36, "data"); intLE(40, dataSize)
        return b
    }
}
