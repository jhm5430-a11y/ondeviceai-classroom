package com.example.ondeviceai_v5

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * 학생 개입용 한국어 TTS 래퍼 (Android 기본 TextToSpeech, 온디바이스).
 * - 최소 개입 원칙: RED/격려에서만 호출됨 (호출부 = RuleEngineHolder)
 * - 전역 쿨다운으로 연속 개입 남발 방지 (연달아 트립돼도 한 멘트씩)
 * ⚠️ AI 음성이 마이크로 재유입돼 STT/화자식별에 섞일 수 있음 — 현장 검증 항목
 *   (thresholds의 facilitator_speakers "AI" 제외 규칙은 화자식별이 AI를 못 잡으므로 미적용).
 *
 * 🔊 내장 스피커 강제 (2026-09-04): 헤드셋형 USB-C 마이크를 꽂으면 안드로이드가 기본 출력
 * 라우팅까지 USB 쪽으로 가져가 TTS·딩동이 무음이 됨(9/4 실측, [[usbc-mic-output-hijack]]).
 * → tts.speak() 직접 재생 대신 synthesizeToFile로 WAV 합성 후 MediaPlayer에
 * setPreferredDevice(내장 스피커)를 걸어 재생. 딩동(SoundPool→MediaPlayer)·버즈(AudioTrack)도 동일 강제.
 * 내장 스피커 미발견/API<28이면 기본 라우팅 폴백(기존 동작).
 */
class TtsSpeaker(context: Context) : TextToSpeech.OnInitListener {

    companion object {
        const val TAG = "TtsSpeaker"
        const val MIN_GAP_MS = 8_000L   // 멘트 간 최소 간격
        // 🔊 선택된 AI 목소리 (2026-08-25) — 메인화면 🔊 버튼/투어 선택에서 저장, init 시 적용
        const val PREF_VOICE_KEY = "tts_voice_name"
        const val PREF_ENGINE_KEY = "tts_voice_engine"   // 삼성 SMT 등 비기본 엔진 음성 선택 대응
        // 진동 모터 없는 기기(S9FE SM-X516N 실측 "No vibrator found")용 저주파 버즈 폴백.
        // 스피커·섀시가 물리적으로 떨려 책상 접촉면으로 미약한 촉각 전달 — "어떻게든" 근사치.
        const val BUZZ_WHEN_NO_VIBRATOR = true
        // 합성이 이 시간 안에 안 끝나면 재유입 억제 해제 (suppress 영구 걸림 방지)
        const val SYNTH_TIMEOUT_MS = 20_000L
    }

    private val appCtx = context.applicationContext
    // 저장된 엔진(삼성 SMT 등)이 있으면 그 엔진으로 생성 — 음성 이름은 엔진 종속이라 세트로 저장됨
    private val prefEngine: String? =
        appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(PREF_ENGINE_KEY, null)
    private val tts = if (prefEngine.isNullOrBlank()) TextToSpeech(appCtx, this)
                      else TextToSpeech(appCtx, this, prefEngine)
    @Volatile private var ready = false
    @Volatile private var lastSpeakAt = 0L

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val CHIME_LEAD_MS = 900L      // 딩동(~1.2s 테일)이 울린 뒤 멘트 시작
    private val CHIME_SUPPRESS_MS = 1500L // ding() 단독 호출 시 재유입 억제 구간

    // 진행 중 멘트 재생 상태 — 새 speak가 오면 이전 것 중단 (구 QUEUE_FLUSH 의미 유지)
    @Volatile private var currentPlayer: MediaPlayer? = null
    @Volatile private var pendingUttId: String? = null
    @Volatile private var chimeStartAt = 0L

    /** 내장 스피커 출력 장치 — 못 찾으면 null(기본 라우팅) */
    private fun builtinSpeaker(): AudioDeviceInfo? = runCatching {
        (appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }.getOrNull()

    /** 🔊 미디어 볼륨 100% 미만이면 상향 (2026-09-27, 9/28 60→80%, 9/29 100% 사용자 지시) — 세션 시작 시
     *  설정이 USB 출력장치 볼륨에 먹었을 수 있어(마이크 꽂힘), 내장 스피커로 실제 재생 중인 시점에 한 번 더 보정 */
    private fun ensureSpeakerVolume() = runCatching {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = RuleEngineHolder.mediaVolumeTarget(max)   // 교사 t:"vol" 지정 % (2026-10-13)
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < target) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            Log.i(TAG, "🔊 재생 중 볼륨 가드 — $target/$max 로 상향")
        }
    }

    private val vibrator: Vibrator? by lazy {
        val v = if (Build.VERSION.SDK_INT >= 31) {
            (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        Log.i(TAG, "vibrator hasVibrator=${v?.hasVibrator()}")
        v
    }

    /** TTS 실제 발화 시작/종료 콜백 — AI 음성 마이크 재유입 구간을 판단단에 알림 (TTS 스레드에서 호출) */
    @Volatile var onSpeakingChanged: ((Boolean) -> Unit)? = null

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val r = tts.setLanguage(Locale.KOREAN)
            ready = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            tts.setSpeechRate(1.2f)    // 속도 (1.15→1.2, 약간만 빠르게 — 1.3은 급함)
            tts.setPitch(1.0f)         // 피치 기본값 유지 — 1.2로 올렸더니 포먼트 왜곡 "기계음 끊김" 발생(2026-08-26 되돌림).
                                       // 더 높은 목소리가 필요하면 피치시프트 말고 다른 보이스 선택으로 (자연스러움 보존)
            // 내장 스피커 강제 구조에선 이 리스너가 '합성' 완료 신호 — 완료 시 파일 재생으로 이어감.
            // (onSpeakingChanged는 딩동 시작/재생 종료에서 직접 관리 — 합성 타이밍과 무관)
            tts.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { onSynthDone(utteranceId) }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { onSynthFailed(utteranceId) }
                override fun onError(utteranceId: String?, errorCode: Int) { onSynthFailed(utteranceId) }
            })
            applySavedVoice()
            Log.i(TAG, "TTS init — ko 지원=$ready, 내장스피커=${builtinSpeaker() != null}")
        } else {
            Log.e(TAG, "TTS init 실패: $status")
        }
    }

    /** prefs에 저장된 목소리 적용 (init 시 1회). 엔진 업데이트로 사라진 이름이면 기본 음성 유지 */
    private fun applySavedVoice() {
        val name = appCtx.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString(PREF_VOICE_KEY, null) ?: return
        if (!applyVoiceByName(name)) Log.w(TAG, "저장된 TTS 음성 없음 — 기본 유지: $name")
    }

    /** 목소리 즉시 교체 (🔊 선택 다이얼로그 '저장' 시 세션 중에도 반영) */
    fun applyVoiceByName(name: String): Boolean {
        val v = runCatching { tts.voices?.firstOrNull { it.name == name } }.getOrNull() ?: return false
        tts.voice = v
        Log.i(TAG, "TTS 음성 적용: $name")
        return true
    }

    private fun synthFile(id: String) = File(appCtx.cacheDir, "tts_$id.wav")

    /** 합성 완료 (TTS 엔진 스레드) → 딩동 리드 시간을 채운 뒤 내장 스피커로 재생 */
    private fun onSynthDone(utteranceId: String?) {
        val id = utteranceId ?: return
        if (id != pendingUttId) { synthFile(id).delete(); return }   // 이미 다음 멘트로 넘어감
        val delay = (chimeStartAt + CHIME_LEAD_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        handler.postDelayed({ playSynth(id) }, delay)
    }

    private fun onSynthFailed(utteranceId: String?) {
        Log.w(TAG, "TTS 합성 실패: $utteranceId")
        utteranceId?.let { synthFile(it).delete() }
        if (utteranceId == pendingUttId) {
            pendingUttId = null
            onSpeakingChanged?.invoke(false)
        }
    }

    /** 합성된 WAV를 내장 스피커 강제로 재생 (main 스레드) */
    private fun playSynth(id: String) {
        if (id != pendingUttId) { synthFile(id).delete(); return }
        val f = synthFile(id)
        if (!f.exists() || f.length() < 100) { onSynthFailed(id); return }
        runCatching { currentPlayer?.release() }
        val mp = MediaPlayer()
        currentPlayer = mp
        runCatching {
            // ⚠ 미디어 스트림 고정 (2026-09-07): SONIFICATION은 STREAM_SYSTEM을 타는데 무음 모드에서
            // 시스템 스트림이 통째로 뮤트돼 개입 TTS가 무음이 됨(실측 dumpsys Muted:true). 구 tts.speak과
            // 동일하게 미디어 스트림으로 재생
            mp.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(f.absolutePath)
            mp.prepare()
            if (Build.VERSION.SDK_INT >= 28) builtinSpeaker()?.let { mp.preferredDevice = it }
            mp.setOnCompletionListener {
                runCatching { it.release() }
                if (currentPlayer === it) currentPlayer = null
                f.delete()
                if (id == pendingUttId) { pendingUttId = null; onSpeakingChanged?.invoke(false) }
            }
            mp.setOnErrorListener { p, _, _ ->
                runCatching { p.release() }
                if (currentPlayer === p) currentPlayer = null
                f.delete()
                if (id == pendingUttId) { pendingUttId = null; onSpeakingChanged?.invoke(false) }
                true
            }
            mp.start()
            ensureSpeakerVolume()   // 내장 스피커 재생 활성 시점 — USB에 먹힌 세션 시작 100% 보정
            // 라우팅 진단 (2026-09-07): 실제 출력장치 — TYPE_BUILTIN_SPEAKER(2)면 강제 성공
            if (Build.VERSION.SDK_INT >= 28) Log.i(TAG, "멘트 재생 — routed=${mp.routedDevice?.type} preferred=${mp.preferredDevice?.type}")
        }.onFailure {
            Log.w(TAG, "멘트 재생 실패: $it")
            runCatching { mp.release() }
            if (currentPlayer === mp) currentPlayer = null
            f.delete()
            if (id == pendingUttId) { pendingUttId = null; onSpeakingChanged?.invoke(false) }
        }
    }

    /** 딩동 차임 — 내장 스피커 강제 (SoundPool은 출력장치 지정 불가 → MediaPlayer로 교체).
     *  미디어 스트림 재생 (SONIFICATION=시스템 스트림은 무음 모드에서 뮤트, 2026-09-07 실측) */
    private fun playDing() {
        runCatching {
            val mp = MediaPlayer.create(
                appCtx, R.raw.ding_intervention,
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
                (appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
            ) ?: return
            if (Build.VERSION.SDK_INT >= 28) builtinSpeaker()?.let { mp.preferredDevice = it }
            mp.setOnCompletionListener { runCatching { it.release() } }
            mp.setOnErrorListener { p, _, _ -> runCatching { p.release() }; true }
            mp.start()
            ensureSpeakerVolume()   // 딩동도 동일 보정 — 멘트 없는 ding() 단독 호출 커버
        }
    }

    /** 개입 알림 촉각: 모터 있으면 진동, 없으면(BUZZ 설정 시) 110Hz 버즈 2회로 근사 */
    private fun hapticAlert() {
        val v = vibrator
        if (v != null && v.hasVibrator()) {
            runCatching {
                v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300), -1))
            }
            return
        }
        if (!BUZZ_WHEN_NO_VIBRATOR) return
        Thread {
            runCatching {
                val sr = 8000
                val burst = 250 * sr / 1000
                val gap = 120 * sr / 1000
                val buf = ShortArray(burst * 2 + gap)
                for (rep in 0..1) {
                    val off = rep * (burst + gap)
                    for (i in 0 until burst) {
                        val env = minOf(1f, i / (sr * 0.02f), (burst - i) / (sr * 0.02f))
                        buf[off + i] = (Math.sin(2.0 * Math.PI * 110.0 * i / sr) * 0.45 * env * 32767).toInt().toShort()
                    }
                }
                val track = android.media.AudioTrack.Builder()
                    .setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)   // 시스템 스트림 뮤트 회피 (2026-09-07)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        android.media.AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(buf.size * 2)
                    .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                    .build()
                builtinSpeaker()?.let { track.preferredDevice = it }   // 버즈도 내장 스피커 강제
                track.write(buf, 0, buf.size)
                track.play()
                Thread.sleep(900)
                track.release()
            }
        }.start()
    }

    /** 멘트 없는 딩동만 — RED 30초 지속 경보용. 차임 재유입 방지로 캡처 잠깐 억제 */
    fun ding() {
        onSpeakingChanged?.invoke(true)
        playDing()
        hapticAlert()
        handler.postDelayed({ onSpeakingChanged?.invoke(false) }, CHIME_SUPPRESS_MS)
    }

    /** @return 실제 발화 여부 (미준비/쿨다운이면 false). force=쿨다운 무시 (단계 시작 안내 등 흐름 제어) */
    fun speak(text: String, force: Boolean = false): Boolean {
        if (!ready || text.isBlank()) return false
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSpeakAt < MIN_GAP_MS) {
            Log.d(TAG, "쿨다운 스킵: $text")
            return false
        }
        lastSpeakAt = now
        // 이전 멘트 진행 중이면 중단 (구 QUEUE_FLUSH 의미) — 합성/재생 모두 정리
        runCatching { tts.stop() }
        pendingUttId?.let { synthFile(it).delete() }
        runCatching { currentPlayer?.release() }
        currentPlayer = null
        // 딩동 → 합성 완료 후 CHIME_LEAD_MS를 채워 멘트 재생 (차임 순간부터 캡처 억제)
        val id = "ai_$now"
        pendingUttId = id
        chimeStartAt = now
        onSpeakingChanged?.invoke(true)
        playDing()
        hapticAlert()
        val rc = tts.synthesizeToFile(text, Bundle(), synthFile(id), id)
        if (rc != TextToSpeech.SUCCESS) {
            Log.w(TAG, "synthesizeToFile 실패 rc=$rc")
            pendingUttId = null
            handler.postDelayed({ onSpeakingChanged?.invoke(false) }, CHIME_SUPPRESS_MS)
            return false
        }
        // 합성 무응답 워치독 — suppress가 영구히 걸려 STT 캡처가 죽는 것 방지
        handler.postDelayed({
            if (pendingUttId == id && currentPlayer == null) {
                Log.w(TAG, "TTS 합성 타임아웃 — 억제 해제: ${text.take(30)}")
                pendingUttId = null
                synthFile(id).delete()
                onSpeakingChanged?.invoke(false)
            }
        }, SYNTH_TIMEOUT_MS)
        return true
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        pendingUttId = null
        runCatching { currentPlayer?.release() }
        currentPlayer = null
        runCatching { appCtx.cacheDir.listFiles { f -> f.name.startsWith("tts_") }?.forEach { it.delete() } }
        runCatching { tts.stop(); tts.shutdown() }
    }
}
