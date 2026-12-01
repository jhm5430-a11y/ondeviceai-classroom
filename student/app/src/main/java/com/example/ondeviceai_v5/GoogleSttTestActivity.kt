package com.example.ondeviceai_v5

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.File

/**
 * 구글 온디바이스 STT 검증 (scope 밖, feasibility spike).
 * - createOnDeviceSpeechRecognizer() + EXTRA_AUDIO_SOURCE 로 raw PCM(16k/mono/16bit) 파일 투입
 *
 * 두 모드:
 *  단일:  am start -n .../.GoogleSttTestActivity -e clip <pcm경로>
 *  목록:  am start -n .../.GoogleSttTestActivity -e list <segs.txt경로>
 *         segs.txt 한 줄 = idx,startMs,endMs,파일명  (파일은 segs.txt와 같은 폴더)
 *         → 세그먼트별로 순차 전사 후 화자/시간과 함께 이어붙임
 * 결과: logcat -s GSTT, files/gstt_result.txt, files/google_segments.csv
 */
class GoogleSttTestActivity : Activity() {
    private val TAG = "GSTT"
    private lateinit var sr: SpeechRecognizer
    private val h = Handler(Looper.getMainLooper())

    // 목록 모드 상태
    private data class Seg(val idx: Int, val startMs: Long, val endMs: Long, val file: File)
    private var segs: List<Seg> = emptyList()
    private val results = HashMap<Int, String>()
    private var i = 0
    private var cur = ""
    private var advanced = false
    private val retries = HashMap<Int, Int>()   // 세그별 onError 재시도 횟수
    private var pfd: ParcelFileDescriptor? = null
    private var writeSide: ParcelFileDescriptor? = null
    private var srcPipe = false

    private fun out(s: String) {
        Log.i(TAG, s)
        runCatching { File(getExternalFilesDir(null), "gstt_result.txt").appendText(s + "\n") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { File(getExternalFilesDir(null), "gstt_result.txt").writeText("") }
        val listPath = intent.getStringExtra("list")
        val clipPath = intent.getStringExtra("clip")
        out("=== GSTT start  sdk=${Build.VERSION.SDK_INT}  list=$listPath clip=$clipPath ===")

        if (Build.VERSION.SDK_INT < 31) { out("ERR: on-device API는 API31+ 필요"); finish(); return }
        srcPipe = intent.getStringExtra("src") == "pipe"  // 파일 대신 스트리밍 파이프로 PCM 주입
        // svc=tts → GoogleTTSRecognitionService 명시 바인딩(Z Flip5에서 작동). 기본 → 시스템 온디바이스(신기기=AiAi)
        val svc = intent.getStringExtra("svc")
        sr = if (svc == "tts") {
            val cn = ComponentName("com.google.android.tts",
                "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService")
            out("recognizer = $cn (EXTRA_PREFER_OFFLINE)")
            SpeechRecognizer.createSpeechRecognizer(this, cn)
        } else {
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                out("ERR: isOnDeviceRecognitionAvailable=false"); finish(); return
            }
            out("on-device recognizer 생성 OK")
            SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        }
        sr.setRecognitionListener(listener)

        if (listPath != null) {
            val lf = File(listPath)
            if (!lf.exists()) { out("ERR: list 파일 없음 $listPath"); finish(); return }
            val dir = lf.parentFile!!
            segs = lf.readLines().filter { it.isNotBlank() }.map {
                val p = it.split(","); Seg(p[0].toInt(), p[1].toLong(), p[2].toLong(), File(dir, p[3]))
            }
            // begin=<idx>: 스톨 재시작 이어받기 (S9FE 파이프 seg2 프리즈 대응 — PC 감독 루프가 사용)
            i = (intent.getStringExtra("begin")?.toIntOrNull() ?: 0).coerceIn(0, segs.size)
            out("세그먼트 ${segs.size}개 순차 전사 시작 (begin=$i)")
            checkSupport { runOne() }
        } else if (clipPath != null) {
            // 단일: 세그먼트 1개짜리 목록으로 취급
            segs = listOf(Seg(0, 0, 0, File(clipPath)))
            checkSupport { runOne() }
        } else { out("clip/list 없음 → 종료"); finish() }
    }

    private fun checkSupport(then: () -> Unit) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        }
        sr.checkRecognitionSupport(intent, mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(support: RecognitionSupport) {
                out("installedOnDevice=${support.installedOnDeviceLanguages}")
                if (support.installedOnDeviceLanguages.none { it.startsWith("ko") }) {
                    out("⚠ ko 미설치 → triggerModelDownload(네트워크 필요)")
                    out("  pending=${support.pendingOnDeviceLanguages} supported=${support.supportedOnDeviceLanguages}")
                    if (Build.VERSION.SDK_INT >= 34) {
                        runCatching {
                            sr.triggerModelDownload(intent, mainExecutor, object : ModelDownloadListener {
                                override fun onProgress(completedPercent: Int) { out("model dl progress=$completedPercent%") }
                                override fun onSuccess() { out("model dl SUCCESS — ko 설치 완료") }
                                override fun onScheduled() { out("model dl SCHEDULED(시스템이 나중에 받음)") }
                                override fun onError(error: Int) { out("model dl ERROR=$error") }
                            })
                        }.onFailure { out("triggerModelDownload(listener) 예외: ${it.message}") }
                    } else {
                        runCatching { sr.triggerModelDownload(intent) }
                    }
                }
                then()
            }
            override fun onError(error: Int) { out("checkSupport onError=$error"); then() }
        })
    }

    private fun runOne() {
        if (i >= segs.size) { writeAll(); return }
        val seg = segs[i]
        cur = ""; advanced = false
        if (!seg.file.exists()) { out("seg ${seg.idx} 파일없음"); advance(); return }
        // S9FE 파이프 모드: 같은 recognizer 재사용 시 2번째 세션에서 프리즈(8/23 실측) → 세그마다 재생성.
        // 재생성 직후 startListening은 서비스 재바인딩 경합으로 onError=11 → 안정화 지연 + 재시도(아래)
        if (srcPipe && i > (intent.getStringExtra("begin")?.toIntOrNull() ?: 0)) {
            runCatching { sr.destroy() }
            sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            sr.setRecognitionListener(listener)
        }
        runCatching { pfd?.close() }; runCatching { writeSide?.close() }; writeSide = null
        if (srcPipe) {
            // 스트리밍 파이프: read단을 인식기에 주고, 별도 스레드로 PCM을 write단에 흘려넣은 뒤 close(EOF)
            val pipe = ParcelFileDescriptor.createPipe()
            pfd = pipe[0]; writeSide = pipe[1]
            val ws = writeSide!!
            Thread {
                runCatching {
                    java.io.FileOutputStream(ws.fileDescriptor).use { os ->
                        seg.file.inputStream().use { ins ->
                            val buf = ByteArray(8192); var n: Int
                            while (ins.read(buf).also { n = it } > 0) { os.write(buf, 0, n); os.flush() }
                        }
                    }
                }
                runCatching { ws.close() }  // EOF → 인식기 최종 결과 트리거
            }.start()
        } else {
            pfd = ParcelFileDescriptor.open(seg.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        }
        // 안전 타임아웃: 세그먼트 길이 + 여유 (결과 콜백 누락 대비). 긴 VAD 세그(~30s+) 수용 위해 상한 확대.
        val dur = (seg.endMs - seg.startMs).coerceIn(1000, 55000)
        h.postDelayed({ advance() }, dur + 6000)
        runCatching { sr.startListening(intent) }
    }

    private fun advance() {
        if (advanced) return
        advanced = true
        h.removeCallbacksAndMessages(null)
        val seg = segs[i]
        results[seg.idx] = cur.trim()
        out("[${i + 1}/${segs.size}] ${mmss(seg.startMs)} ${cur.trim().take(40)}")   // 매 세그 기록 — PC 감독 루프의 스톨 감지 신호
        i++
        if (i % 20 == 0) writePartial()   // 스톨 재시작 대비 부분 저장 (≤20세그 유실)
        h.postDelayed({ runOne() }, 150)   // BUSY 회피용 소폭 지연
    }

    /** 지금까지 결과를 partial CSV로 저장 — 감독 루프가 재시작 전에 pull해 병합 */
    private fun writePartial() {
        val csv = StringBuilder("﻿idx,startMs,endMs,google_text\n")
        for (seg in segs) {
            val t = results[seg.idx] ?: continue
            csv.append("${seg.idx},${seg.startMs},${seg.endMs},\"${t.replace("\"", "\"\"")}\"\n")
        }
        runCatching { File(getExternalFilesDir(null), "google_segments_partial.csv").writeText(csv.toString()) }
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResults(b: Bundle) {
            val p = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (p.isNotBlank()) cur = p
        }
        override fun onResults(b: Bundle) {
            val r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!r.isNullOrBlank()) cur = r
            advance()
        }
        override fun onError(error: Int) {
            // 11(SERVER_DISCONNECTED)/8(BUSY)은 재생성 직후 경합 — 같은 세그 최대 2회 재시도
            if ((error == 11 || error == 8) && (retries[i] ?: 0) < 2 && !advanced) {
                retries[i] = (retries[i] ?: 0) + 1
                out("  onError seg${i}=$error → retry ${retries[i]}")
                advanced = true
                h.removeCallbacksAndMessages(null)
                h.postDelayed({ runOne() }, 600)   // i 그대로 — 같은 세그 재실행
                return
            }
            out("  onError seg${i}=$error"); advance()
        }
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onEndOfSpeech() {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEvent(e: Int, p: Bundle?) {}
    }

    private fun mmss(ms: Long) = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"

    private fun writeAll() {
        val csv = StringBuilder("﻿idx,startMs,endMs,google_text\n")  // UTF-8 BOM (Excel 한글 호환, CLAUDE.md §7)
        val full = StringBuilder()
        for (seg in segs) {
            val t = results[seg.idx] ?: ""
            csv.append("${seg.idx},${seg.startMs},${seg.endMs},\"${t.replace("\"", "\"\"")}\"\n")
            if (t.isNotBlank()) full.append(t).append(" ")
        }
        runCatching { File(getExternalFilesDir(null), "google_segments.csv").writeText(csv.toString()) }
        out("=== DONE ${segs.size}세그 ===")
        out("FULL: ${full.toString().trim()}")
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { pfd?.close() }
        if (::sr.isInitialized) runCatching { sr.destroy() }
    }
}
