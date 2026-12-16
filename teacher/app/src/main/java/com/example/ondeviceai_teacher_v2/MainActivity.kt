package com.example.ondeviceai_teacher_v2

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import kr.ondevice.classroom.DeviceSettings
import kr.ondevice.classroom.DevicePolicy
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 교사 대시보드 메인 (시안 대시보드_교사용_main.png).
 * 좌: 요약 패널(주제/진행시간/신호등 카운트/단계 흐름) · 우: 모둠 카드 그리드(탭 → 드릴다운 상세).
 * 🟡 = 교사 시각 경고(여기), 🔴 = AI가 이미 학생 개입했음을 표시 (최소 개입 원칙).
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /** 상세 화면의 추천 키워드 승인 → 연관어 cfg 브로드캐스트 훅 (전송 대수 반환) */
        @Volatile var configSender: ((String) -> Int)? = null
        /** 상세 화면 📢 수동 개입 → 해당 모둠 학생에 t:"miv" 전송 훅 (groupId, funcKey → 전송 대수) */
        @Volatile var manualIvSender: ((String, String) -> Int)? = null
        /** 상세 화면 ⏪ 이전 단계 되돌리기 → 해당 모둠 학생에 t:"stageback" 전송 훅 (2026-08-25) */
        @Volatile var stageBackSender: ((String) -> Int)? = null
        /** 상세 화면 🔊 음량 → 해당 모둠 학생에 t:"vol" 전송 훅 (groupId, pct → 전송 대수, 2026-10-13) */
        @Volatile var volumeSender: ((String, Int) -> Int)? = null
        /** 상세 화면 🎛 모둠별 AI 기능 on/off → 해당 모둠에만 cfg 전송 훅 (groupId, cfgJson → 전송 대수, 2026-09-04) */
        @Volatile var groupConfigSender: ((String, String) -> Int)? = null

        // 🧭 수업 설정 기본 프리셋 (2026-08-27) — 매뉴얼 데모 영상 대본과 동일 주제("인공지능 규칙").
        //   처음 설정 열 때(=저장된 값 없을 때) 빈칸 대신 채워 교사가 바로 쓰거나 수정. prefs에 저장되면 그게 우선.
        //   출처: tools/testaudio_out/manual_video/{topic,keywords}.txt — 문맥(맥락)만 신규 추가.
        const val DEFAULT_TOPIC = "인공지능을 바르게 활용하기 위한 우리 모둠의 규칙"
        const val DEFAULT_KEYWORDS = "인공지능, AI, 딥페이크, 개인정보, 저작권, 출처, 생성형, 규칙, 챗봇, 숙제"
        const val DEFAULT_CONTEXT =
            "학생들이 생성형 AI 챗봇을 숙제·과제에 쓸 때 딥페이크·개인정보·저작권·출처 표시 문제를 고려해 올바른 이용을 위한 모둠 규칙을 함께 정한다"
    }

    private lateinit var server: DashboardServer
    private lateinit var grid: GridLayout
    private lateinit var scrollGroups: ScrollView   // 그리드 래퍼 — 7모둠+ 카드 크기 유지 스크롤 (2026-09-14)
    private lateinit var btnCheckMode: Button
    // ✅ 준비 체크 모드 (2026-09-14) — 수업 전 모둠별 ①등록 ②음성확인 ③학생화면 진입 확인. 토글로 수업 화면 복귀
    private var checkMode = false
    private lateinit var tvServerInfo: TextView
    private lateinit var btnConnections: Button
    private lateinit var btnClassSettings: Button
    private lateinit var tvTopic: TextView
    private lateinit var tvClassTime: TextView
    private lateinit var tvCntGreen: TextView
    private lateinit var tvCntYellow: TextView
    private lateinit var tvCntRed: TextView
    private lateinit var activityProgress: ActivityProgressView
    private lateinit var legendBar: LinearLayout   // [제거 용이] 경고 지표 범례

    private val colGreen = Color.parseColor("#2E7D32")
    private val colYellow = Color.parseColor("#E09112")
    private val colRed = Color.parseColor("#C62828")
    private val colBlue = Color.parseColor("#1E88E5")
    private val colGray = Color.parseColor("#9E9E9E")

    // 수업 모형별 단계 이름 (교사 선택 → 학생에 cfg로 전달)
    // 2026-09-15 모형 문서(260818) Ⅲ 기준 개정: ③해결안 도출 ④최종 해결안 선정 (구 해결책 개발/실행 및 공유)
    private val cpsStages = listOf("문제 확인", "아이디어 생성", "해결안 도출", "최종 해결안 선정")
    private val debateStages = listOf("토론 주제 확인", "입장 공유", "근거·반박 토론", "정리")
    // ── 🔊 전체 학생기 음량 일괄 (2026-10-13) — 슬라이더 % → 승인된 전 학생기에 t:vol 브로드캐스트.
    //    모둠별 조절은 상세 화면 🔊 음량(타이틀 옆). 마지막 전송값은 앱 생존 동안 기억 ──
    private var lastGlobalVolumePct = 100
    private fun showGlobalVolumeDialog() {
        val label = TextView(this).apply {
            textSize = 16f
            setPadding(48, 24, 48, 0)
            text = "음량: $lastGlobalVolumePct%"
        }
        val seek = android.widget.SeekBar(this).apply {
            max = 100
            progress = lastGlobalVolumePct
            setPadding(48, 24, 48, 24)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    label.text = "음량: $p%"
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(label); addView(seek)
        }
        AlertDialog.Builder(this)
            .setTitle("🔊 전체 학생기 음량")
            .setView(box)
            .setNegativeButton("취소", null)
            .setPositiveButton("전송") { _, _ ->
                lastGlobalVolumePct = seek.progress
                val sent = server.broadcastSignal(
                    org.json.JSONObject().put("t", "vol").put("pct", seek.progress).toString())
                Toast.makeText(
                    this,
                    if (sent > 0) "전체 음량 ${seek.progress}% 전송 — ${sent}대" else "연결된 학생 기기가 없습니다",
                    Toast.LENGTH_SHORT,
                ).show()
            }.show()
    }

    private fun stagesFor(model: String) = if (model == "debate") debateStages else cpsStages
    private fun currentModel(): String =
        getSharedPreferences("class_settings", MODE_PRIVATE).getString("model", "cps") ?: "cps"

    // 메인 그리드 렌더 rate-limit — 6개 카드 재빌드가 0.3초마다면 메인스레드가 밀려 상세 진입이 늦어짐
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastRenderAt = 0L
    private var renderScheduled = false
    private fun scheduleRender() {
        val now = android.os.SystemClock.uptimeMillis()
        val since = now - lastRenderAt
        val interval = 1500L   // 6모둠 카드 그리드 재빌드가 무거워 1.5초 간격
        if (since >= interval) { lastRenderAt = now; render() }
        else if (!renderScheduled) {
            renderScheduled = true
            uiHandler.postDelayed({ renderScheduled = false; lastRenderAt = android.os.SystemClock.uptimeMillis(); render() }, interval - since)
        }
    }

    // ── 타이머 전용 로컬 틱 (render와 분리) ──
    // 문제: 수업시간/남은시간이 무거운 render() 안에서만 갱신 → snap·utt 폭주로 render가 밀리면 타이머가 같이 멈춤.
    // 해결: 1초마다 '마지막 snap + 경과 벽시계'로 외삽해 타이머 TextView만 갱신 (grid 재빌드 없음 → render가 밀려도 매초 흐름).
    private val clockTicker = object : Runnable {
        override fun run() {
            updateClocks()
            uiHandler.postDelayed(this, 1000)
        }
    }

    // ── 욕설감지 경보 — 해당 모둠 카드 보라 깜빡임(8초) + 진동 ──
    private val colPurple = Color.parseColor("#7C6BD6")
    private val profanityBlinkMs = 8_000L
    private val blinkTicker = object : Runnable {
        override fun run() {
            applyProfanityBlink()
            uiHandler.postDelayed(this, 450)
        }
    }

    private fun cardBg(borderColor: Int, fill: Int = Color.WHITE, strokePx: Int = 5) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = 18f
        setStroke(strokePx, borderColor)
    }

    /** 450ms마다: 욕설 경보 활성 카드는 보라 두꺼운 테두리+연보라 배경 점멸, 아니면 상태색 복원 */
    private fun applyProfanityBlink() {
        val now = System.currentTimeMillis()
        val groups = synchronized(GroupStore) { GroupStore.groups.values.toList() }
        for (i in 0 until grid.childCount) {
            val card = grid.getChildAt(i)
            val gid = card.tag as? String ?: continue
            val g = groups.firstOrNull { it.groupId == gid } ?: continue
            val root = card.findViewById<View>(R.id.cardRoot) ?: continue
            val overlay = card.findViewById<TextView>(R.id.tvProfanityOverlay)
            val prof = now - g.profanityAt < profanityBlinkMs
            val redPair = !prof && now - g.redPairBlinkAt < profanityBlinkMs   // 개입 2연속 (비속어 우선)
            if (prof || redPair) {
                val on = (now / 450) % 2 == 0L
                val accent = if (prof) colPurple else colRed
                val fill = if (prof) "#D8C9FF" else "#FFD4D4"
                root.background = if (on) cardBg(accent, Color.parseColor(fill), 18) else cardBg(accent, Color.WHITE, 8)
                overlay?.apply {
                    text = if (prof) "🟣 비속어 감지" else "🔴 AI 개입 연속"
                    setTextColor(accent)
                    visibility = View.VISIBLE
                }
            } else {
                overlay?.visibility = View.GONE
                val borderColor = when {
                    g.overall >= 2 -> colRed
                    g.overall == 1 -> colYellow
                    else -> colGreen
                }
                root.background = cardBg(borderColor)
            }
        }
    }

    private fun vibrateAlert() {
        val v = if (android.os.Build.VERSION.SDK_INT >= 31) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as android.os.Vibrator
        }
        if (!v.hasVibrator()) {
            // 진동 모터 없는 태블릿(S9FE SM-X516N 실측 "No vibrator found") — 110Hz 저주파 버즈로 근사.
            // 스피커·섀시가 물리적으로 떨려 책상 접촉면으로 촉각 일부 전달 (기존엔 early return으로
            // 차임 폴백조차 안 울리던 버그 → 수정)
            lowFreqBuzz()   // 순수 150Hz 저주파 버즈 — BEEP2 삑삑 동반 제거 (2026-08-26 사용자)
            return
        }
        // 최대 진폭 명시 + ALARM 용도 — 시스템 '터치/알림 진동' 세기 0 설정에도 울리게 (진동 안 옴 실측 수정)
        val effect = android.os.VibrationEffect.createWaveform(
            longArrayOf(0, 400, 200, 400, 200, 400),
            intArrayOf(0, 255, 0, 255, 0, 255),
            -1,
        )
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            v.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_ALARM))
        } else {
            v.vibrate(effect)
        }
        // 진동 가능 기기는 진동만 — 삑삑 동반 제거 (2026-08-26 사용자)
    }

    /** 저주파(기본 150Hz) 버즈 — 진동 모터 없는 기기의 유사 진동 (학생앱 TtsSpeaker.hapticAlert와 동일 파형).
     *  기본 2회(경보용). reps 지정 시 반복 (버즈 체감 테스트: adb --ez buzzTest true → 30초) */
    private fun lowFreqBuzz(reps: Int = 6, hz: Double = 150.0) {   // 경보 기본 2→6회(~2.2s): 2회는 너무 짧아 안 들림(2026-08-26)
        Thread {
            runCatching {
                val sr = 8000
                val burst = 250 * sr / 1000
                val gap = 120 * sr / 1000
                val buf = ShortArray((burst + gap) * reps)
                for (rep in 0 until reps) {
                    val off = rep * (burst + gap)
                    for (i in 0 until burst) {
                        val env = minOf(1f, i / (sr * 0.02f), (burst - i) / (sr * 0.02f))
                        buf[off + i] = (Math.sin(2.0 * Math.PI * hz * i / sr) * 0.85 * env * 32767).toInt().toShort()   // 진폭 0.5→0.85 (가청성)
                    }
                }
                // MODE_STREAM + USAGE_MEDIA — 대용량 STATIC 버퍼 실패(30s 테스트) 회피 + 미디어 볼륨 추종
                val track = android.media.AudioTrack.Builder()
                    .setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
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
                    .setBufferSizeInBytes(sr * 2)   // 1초 스트림 버퍼
                    .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                var off = 0
                while (off < buf.size) {
                    val n = track.write(buf, off, minOf(4000, buf.size - off))
                    if (n <= 0) break
                    off += n
                }
                Thread.sleep(300)
                track.stop(); track.release()
            }
        }.start()
    }

    // 띵동 차임 — 학생앱과 동일한 TONE_PROP_BEEP2 (비속어 경보·RED 30초 지속 ding 공용)
    private val chime by lazy {
        runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 90) }.getOrNull()
    }

    private fun dingChime() {
        runCatching { chime?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 350) }
    }

    /** snap 수신 이후 흐른 실제 시간을 더해 외삽 (연결 상태일 때만; 최대 8초 = 연결끊김 판정 창). */
    private fun updateClocks() {
        val groups = synchronized(GroupStore) { GroupStore.groups.values.toList() }
        val now = System.currentTimeMillis()
        fun drift(g: GroupStore.GroupState): Long =
            if (g.connected && g.snapWallAt > 0L) (now - g.snapWallAt).coerceIn(0L, 8000L) else 0L
        tvClassTime.text = mmss(groups.maxOfOrNull { it.elapsedMs + drift(it) } ?: 0L)
        for (i in 0 until grid.childCount) {
            val card = grid.getChildAt(i)
            val gid = card.tag as? String ?: continue
            val g = groups.firstOrNull { it.groupId == gid } ?: continue
            card.findViewById<TextView>(R.id.tvCardRemain)?.text =
                mmss((g.remainMs - drift(g)).coerceAtLeast(0L))
        }
        checkTeacherAlerts(groups, now)
    }

    // ── 교사 버즈(150Hz) 경보 — 트리거 3종 (2026-08-23 확정 4종 중 주제 '?'는 8/25 폐기:
    //  실세션 화제어가 잡어 위주라 무겹침이 상시 성립 = 상시등, 신호 가치 없음 실측) ──
    //  ① 비속어 감지(onProfanity 기존 경로)  ② 중첩발화 🟡 90초 연속  ③ 🔴 학생 개입 2연속(240s 내)
    private val OVERLAP_SUSTAIN_MS = 90_000L
    private val RED_PAIR_GAP_MS = 240_000L
    private fun checkTeacherAlerts(groups: List<GroupStore.GroupState>, now: Long) {
        for (g in groups) {
            if (!g.connected) { g.yellowSince = 0L; g.yellowAlerted = false; continue }
            // ② 중첩발화 🟡ⁿ 90초 연속 — 에피소드당 1회
            if ((g.levels["overlap"] ?: 0) >= 1) {
                if (g.yellowSince == 0L) g.yellowSince = now
                if (!g.yellowAlerted && now - g.yellowSince >= OVERLAP_SUSTAIN_MS) {
                    g.yellowAlerted = true
                    teacherBuzz("${g.groupId} 중첩(말끊기) ${OVERLAP_SUSTAIN_MS / 1000}초 지속")
                }
            } else { g.yellowSince = 0L; g.yellowAlerted = false }
            // ③ 🔴 학생 개입 2연속 (240s 내) — 같은 쌍 재경보 금지
            val reds = synchronized(g.interventions) { g.interventions.filter { it.level == "RED" } }
            if (reds.size >= 2) {
                val last = reds[reds.size - 1]; val prev = reds[reds.size - 2]
                if (last.ms - prev.ms <= RED_PAIR_GAP_MS && last.ms != g.redPairAlertMs) {
                    g.redPairAlertMs = last.ms
                    g.redPairBlinkAt = now   // 카드 빨강 깜빡 (2026-08-26 사용자)
                    teacherBuzz("${g.groupId} AI 개입 연속 2회 (${last.funcKo})")
                }
            }
        }
    }

    private fun teacherBuzz(msg: String) {
        vibrateAlert()
        android.widget.Toast.makeText(this, "⚠️ $msg", android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        DeviceSettings.fitWindow(this)
        // 버즈 체감 테스트: adb shell am start ... --ez buzzTest true → 30초 연속 버즈 (81회 × 370ms)
        if (intent.getBooleanExtra("buzzTest", false)) lowFreqBuzz(reps = 81, hz = intent.getIntExtra("buzzHz", 110).toDouble())
        GroupStore.relatedKeywords = (getSharedPreferences("class_settings", MODE_PRIVATE)
            .getString("relatedKeywords", "") ?: "").split(Regex("[,\\n]+")).map { it.trim() }.filter { it.isNotEmpty() }
        seedLessonPresets()   // 실증 차시 📂 프리셋 1회 시딩 (260930 이종장기·GMO + 261013 대학 CPS 신뢰관계)

        grid = findViewById(R.id.gridGroups)
        scrollGroups = findViewById(R.id.scrollGroups)
        val body = findViewById<LinearLayout>(R.id.dashboardBody)
        DeviceSettings.bind(this, findViewById(R.id.btnDevice), student = false) { policy ->
            devicePolicy = policy
            DeviceSettings.showDashboard(this, policy.desktop)
            if (body.width > 0) positionPanels(body)
        }
        body.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) positionPanels(body)
        }
        scrollGroups.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) scrollGroups.post { scheduleRender() }
        }
        btnCheckMode = findViewById(R.id.btnCheckMode)
        btnCheckMode.setOnClickListener {
            checkMode = !checkMode
            btnCheckMode.text = if (checkMode) "↩ 수업 화면으로" else "✅ 준비 상태 체크"
            lastRenderAt = 0L
            render()
        }
        tvServerInfo = findViewById(R.id.tvServerInfo)
        btnConnections = findViewById(R.id.btnConnections)
        btnClassSettings = findViewById(R.id.btnClassSettings)
        tvTopic = findViewById(R.id.tvTopic)
        tvClassTime = findViewById(R.id.tvClassTime)
        tvCntGreen = findViewById(R.id.tvCntGreen)
        tvCntYellow = findViewById(R.id.tvCntYellow)
        tvCntRed = findViewById(R.id.tvCntRed)
        activityProgress = findViewById(R.id.activityProgress)
        legendBar = findViewById(R.id.legendBar)
        setupWarningLegend()   // [제거 용이] 이 호출 + setupWarningLegend()만 지우면 범례 제거

        startForegroundService(android.content.Intent(this,DashboardReceiverService::class.java))
        server = DashboardHub.get(this)
        configSender = { json -> server.broadcastConfig(json) }
        // ▶ 교사 일괄 시작 (2026-08-24 파일럿: 세션 시작은 교사가, 전 모둠 동시에)
        findViewById<Button>(R.id.btnStartAll).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("수업 시작")
                .setMessage("연결된 모든 모둠 태블릿의 세션을 동시에 시작합니다.")
                .setPositiveButton("시작") { _, _ ->
                    val sent = server.broadcastSignal("{\"t\":\"start\"}")
                    Toast.makeText(this, if (sent > 0) "학생 ${sent}대에 시작 신호 전송" else "연결된 학생 기기가 없습니다", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("취소", null)
                .show()
        }
        manualIvSender = { gid, func -> server.sendManualIv(gid, func) }
        stageBackSender = { gid -> server.sendStageBack(gid) }
        volumeSender = { gid, pct -> server.sendVolume(gid, pct) }
        // 🔊 전체 학생기 음량 일괄 (2026-10-13) — 타이틀 옆 스피커 아이콘, t:vol 브로드캐스트
        findViewById<TextView>(R.id.btnVolumeAll).setOnClickListener { showGlobalVolumeDialog() }
        groupConfigSender = { gid, json -> server.sendConfigToGroup(gid, json) }
        // 연결 변화도 스로틀 경유 — 직통 render()는 hello/재접속 폭주 시 메인스레드 포화(실측 2026-07-23)
        server.onConnectionsChanged = { runOnUiThread { scheduleRender() } }
        server.start()
        findViewById<Button>(R.id.btnExportReport).setOnClickListener {
            startActivity(android.content.Intent(this,ReportActivity::class.java))
        }
        btnConnections.setOnClickListener { showConnectionManager() }
        btnClassSettings.setOnClickListener { showClassSettings() }
        findViewById<Button>(R.id.btnFuncToggle).setOnClickListener { showFuncToggles() }
        findViewById<Button>(R.id.btnEndClass).setOnClickListener { confirmEndClass() }
        findViewById<Button>(R.id.btnGroupResults).setOnClickListener { showGroupResults() }
        findViewById<Button>(R.id.btnPrevSessions).setOnClickListener { showPrevSessions() }
        render()

        // 데모 모드: adb shell am start … --ez demo true → 더미 모둠 6개 주입 (연결 불필요)
        if (intent.getBooleanExtra("demo", false)) DemoData.start()
    }

    override fun onResume() {
        super.onResume()
        if (!server.isRunning()) {
            startForegroundService(android.content.Intent(this,DashboardReceiverService::class.java))
            server=DashboardHub.get(this)
            server.onConnectionsChanged={ runOnUiThread { scheduleRender() } }
        }
        DeviceSettings.showDashboard(this, devicePolicy.desktop)
        GroupStore.onChanged = { scheduleRender() }
        GroupStore.onProfanity = { vibrateAlert(); applyProfanityBlink() }   // 비속어감지 → 띵동(+진동 가능 기기면 진동)+깜빡임
        GroupStore.onDing = { lowFreqBuzz(); scheduleRender() }               // 학생 RED 30초 지속 → 150Hz 저주파 버즈(구 BEEP2 삑삑 대체, 2026-08-26) + 이력 갱신
        lastRenderAt = android.os.SystemClock.uptimeMillis()
        render()
        uiHandler.removeCallbacks(clockTicker)
        uiHandler.post(clockTicker)   // 타이머 독립 구동 (render와 무관하게 매초)
        uiHandler.post(blinkTicker)   // 욕설 경보 점멸 (활성 카드 없으면 상태색만 재적용)
    }

    private lateinit var devicePolicy: DevicePolicy

    private fun positionPanels(body: LinearLayout) {
        val density = resources.displayMetrics.density
        val controls = findViewById<ScrollView>(R.id.dashboardControls)
        val stacked = body.width < 720 * density
        body.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        val match = LinearLayout.LayoutParams.MATCH_PARENT
        controls.layoutParams = if (stacked) {
            LinearLayout.LayoutParams(match, 0, 0.42f)
        } else {
            LinearLayout.LayoutParams((devicePolicy.profile.panelDp * density).toInt(), match)
        }
        scrollGroups.layoutParams = if (stacked) {
            LinearLayout.LayoutParams(match, 0, 0.58f).apply { topMargin = (8 * density).toInt() }
        } else {
            LinearLayout.LayoutParams(0, match, 1f).apply { marginStart = (14 * density).toInt() }
        }
    }

    override fun onPause() {
        super.onPause()
        if (!isChangingConfigurations) {
            GroupStore.onChanged = null
            // onProfanity/onDing은 여기서 null 안 함 — 모둠 세부화면(GroupDetailActivity)을 보는 동안에도
            // 다른 모둠 비속어·RED 버즈가 울리게 유지 (2026-08-26 사용자: 세부화면서 알림 놓침 수정). 정리는 onDestroy.
        }
        uiHandler.removeCallbacksAndMessages(null)
        renderScheduled = false
    }

    override fun onDestroy() {
        super.onDestroy()
        GroupStore.onChanged = null; GroupStore.onProfanity = null; GroupStore.onDing = null   // onPause 대신 여기서 정리
        server.onConnectionsChanged = null
        configSender=null;manualIvSender=null;stageBackSender=null;volumeSender=null;groupConfigSender=null
        runCatching { chime?.release() }
    }

    // localIp는 binder IPC(ConnectivityManager) — render마다 부르지 않게 30초 캐시
    private var cachedIp = "?"
    private var cachedIpAt = 0L
    private fun localIp(): String {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - cachedIpAt < 30_000L && cachedIp != "?") return cachedIp
        cachedIpAt = now
        cachedIp = try {
            val network = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val wifi = network.allNetworks.firstOrNull {
                network.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            (wifi ?: network.activeNetwork)?.let { network.getLinkProperties(it) }
                ?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: "주소 확인 중"
        } catch (e: Exception) { "?" }
        return cachedIp
    }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    /** ✅ 준비 체크 카드 (2026-09-14) — ①등록(이름) ②음성확인(학생 본인 탭) ③학생 화면 진입.
     *  구버전 학생앱(t:"ready" 미전송)은 hello roster로 ①만 표시, ②③은 ⬜ 유지 */
    private fun bindCheckCard(card: View, g: GroupStore.GroupState) {
        val enrolled = g.readyEnrolled ?: g.roster
        val verified = g.readyVerified.toSet()
        val allVerified = enrolled.isNotEmpty() && enrolled.all { it in verified }
        // Shizuku(AiAi 워치독 전제)도 준비 완료 조건 — 단 구버전 학생앱(-1 미보고)은 판정에서 제외
        val shizukuOk = g.readyShizuku == 2 || g.readyShizuku == -1
        val ready = allVerified && g.readyInDashboard && shizukuOk
        card.findViewById<TextView>(R.id.tvCheckGroupName).text =
            g.groupId + if (!g.connected) " (연결 끊김)" else ""
        card.findViewById<TextView>(R.id.tvCheckOverall).apply {
            when {
                !g.connected -> { text = "— 미연결"; setTextColor(colGray) }
                ready -> { text = "✅ 준비 완료"; setTextColor(colGreen) }
                enrolled.isEmpty() -> { text = "⬜ 준비 전"; setTextColor(colGray) }
                else -> { text = "🟡 준비 중"; setTextColor(colYellow) }
            }
        }
        card.findViewById<TextView>(R.id.tvCheckEnroll).text =
            if (enrolled.isEmpty()) "① 학생 등록 ⬜ — 아직 없음"
            else "① 학생 등록 ✅ ${enrolled.size}명 — ${enrolled.joinToString(", ")}"
        val names = enrolled.joinToString("  ") { if (it in verified) "$it ✅" else "$it ⬜" }
        card.findViewById<TextView>(R.id.tvCheckVerify).text = when {
            enrolled.isEmpty() -> "② 음성 확인 ⬜"
            !g.readySessionOn && !allVerified -> "② 음성 확인 ⏸ 세션 시작 전 — $names"
            allVerified -> "② 음성 확인 ✅ — $names"
            else -> "② 음성 확인 (${enrolled.count { it in verified }}/${enrolled.size}) — $names"
        }
        card.findViewById<TextView>(R.id.tvCheckScreen).text =
            "③ 학생 화면 이동 " + if (g.readyInDashboard) "✅" else "⬜"
        card.findViewById<TextView>(R.id.tvCheckShizuku).apply {
            when (g.readyShizuku) {
                2 -> { text = "④ Shizuku(adb 권한) ✅"; setTextColor(colGreen) }
                1 -> { text = "④ Shizuku(adb 권한) 🟡 실행 중 · 권한 없음"; setTextColor(colYellow) }
                0 -> { text = "④ Shizuku(adb 권한) 🔴 미실행 — 무선 디버깅으로 시작 필요"; setTextColor(colRed) }
                else -> { text = "④ Shizuku(adb 권한) — (구버전 앱, 미보고)"; setTextColor(colGray) }
            }
        }
        card.findViewById<View>(R.id.cardCheckRoot).background = cardBg(when {
            !g.connected -> colGray
            ready -> colGreen
            enrolled.isEmpty() -> colGray
            else -> colYellow
        })
    }

    private fun render() {
        // 모둠명 정렬 (2026-09-27 사용자): 접속(핑 도착) 순서가 아니라 이름순으로 카드 배치.
        // 숫자부는 수치 비교 — G1·G2·…·G10 (사전순이면 G10이 G2 앞에 옴)
        val groups = synchronized(GroupStore) {
            GroupStore.groups.values.sortedWith(
                compareBy({ Regex("\\d+").find(it.groupId)?.value?.toIntOrNull() ?: Int.MAX_VALUE },
                          { it.groupId })
            )
        }
        val candidates = server.connectionCandidates()
        val approved = candidates.count { it.approved }
        val pending = candidates.size - approved
        btnConnections.text = "🔗 연결 관리 ($approved/${candidates.size})" +
            if (pending > 0) " · 승인 대기 $pending" else ""
        tvServerInfo.text = "모둠 ${groups.count { it.connected }}/${groups.size} 연결 · " +
            "후보 ${candidates.size}대 — ${localIp()}:${server.port}"

        // 좌측 요약
        val first = groups.firstOrNull()
        tvTopic.text = groups.firstOrNull { it.topic.isNotBlank() }?.topic ?: "—"
        // 수업시간·카드 남은시간은 여기서 raw snap으로 쓰지 않음 — clockTicker의 외삽값을
        // 1.5초마다 과거값으로 되돌려 '1~2초 빠꾸' 톱니가 생김(실측). render 끝의 updateClocks()가 일임.
        tvCntGreen.text = groups.count { it.overall == 0 }.toString()
        tvCntYellow.text = groups.count { it.overall == 1 }.toString()
        tvCntRed.text = groups.count { it.overall >= 2 }.toString()
        activityProgress.setGroups(groups)
        activityProgress.setStageLabels(stagesFor(currentModel()))   // 모형별 단계 행 라벨
        // 모둠 카드
        grid.removeAllViews()
        val density = resources.displayMetrics.density
        val gridCols = devicePolicy.groupColumns((scrollGroups.width / density).toInt())
        if (grid.columnCount != gridCols) grid.columnCount = gridCols
        val margin = (4 * density).toInt()
        // Three rows on a large tablet. Allow labels and warnings to expand on small windows.
        val minCardHeight = (scrollGroups.height / 3 - 2 * margin).coerceAtLeast(0)
        fun cellParams(idx: Int) = GridLayout.LayoutParams().apply {
            width = 0
            columnSpec = GridLayout.spec(idx % gridCols, 1f)
            height = GridLayout.LayoutParams.WRAP_CONTENT
            rowSpec = GridLayout.spec(idx / gridCols, GridLayout.FILL)
            setMargins(margin, margin, margin, margin)
        }
        val inflater = LayoutInflater.from(this)
        groups.forEachIndexed { idx, g ->
            // ✅ 준비 체크 모드 — 같은 격자 자리에 체크 카드 (탭 시 동일하게 상세 진입)
            if (checkMode) {
                val card = inflater.inflate(R.layout.item_check_card, grid, false)
                card.minimumHeight = minCardHeight
                card.layoutParams = cellParams(idx)
                card.tag = g.groupId
                bindCheckCard(card, g)
                card.setOnClickListener {
                    startActivity(Intent(this, GroupDetailActivity::class.java).putExtra("groupId", g.groupId))
                }
                grid.addView(card)
                return@forEachIndexed
            }
            val card = inflater.inflate(R.layout.item_group_card, grid, false)
            card.minimumHeight = minCardHeight
            card.layoutParams = cellParams(idx)
            card.tag = g.groupId   // 로컬 타이머 틱이 카드별 남은시간을 in-place 갱신
            card.findViewById<TextView>(R.id.tvGroupName).text =
                g.groupId + if (!g.connected) " (연결 끊김)" else ""
            card.findViewById<TextView>(R.id.tvCardStage).apply {
                text = "현재 단계  ${g.stage}"
                setTextColor(stageColor(g.stageIdx))
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            card.findViewById<TextView>(R.id.tvCardRemain).text = mmss(g.remainMs)
            card.findViewById<TextView>(R.id.tvCardTopic).apply {
                // (구 그레이존 ❓ 병기는 8/25 폐기 — 실세션 화제어가 잡어 위주라 무겹침 상시 성립 = 상시등)
                text = if (g.topicRatio < 0) "—"
                else "${(g.topicRatio * 100).toInt()}%"
                // 검은색 고정 (2026-08-06 사용자: 남은시간·주제적합도 검정+확대 — 신호등 정보는 상태 라벨이 전달)
                setTextColor(android.graphics.Color.BLACK)
            }
            card.findViewById<TextView>(R.id.tvCardStatus).apply {
                when {
                    g.overall >= 2 -> { text = "개입필요"; setTextColor(colRed) }
                    g.overall == 1 -> { text = "주의"; setTextColor(colYellow) }
                    else -> { text = "안정"; setTextColor(colGreen) }
                }
            }
            val borderColor = when {
                g.overall >= 2 -> colRed
                g.overall == 1 -> colYellow
                else -> colGreen
            }
            card.findViewById<View>(R.id.cardRoot).background = cardBg(borderColor)
            // 하단 감지 사유 = 레벨>0 지표 전부를 칩으로 나열 (심각도순 🔴먼저, 칩마다 개별 신호등색).
            // 개수에 따라 글자·패딩 축소, weight로 폭 균등 분할 → 1개면 크게, 많으면 작게 (2026-08-26)
            val active = g.levels.filterValues { it > 0 }.entries.sortedByDescending { it.value }
            val reasonRow = card.findViewById<LinearLayout>(R.id.reasonRow)
            reasonRow.removeAllViews()
            if (active.isEmpty()) {
                reasonRow.visibility = View.INVISIBLE
            } else {
                reasonRow.visibility = View.VISIBLE
                val n = active.size
                active.forEachIndexed { i, e ->
                    val chip = makeReasonChip(e.key, e.value, n)
                    val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    if (i > 0) lp.marginStart = reasonDp(4f).toInt()
                    reasonRow.addView(chip, lp)
                }
            }
            // 화제어 — 우측 상단(모둠명 행), 최근 3분 수신분 합집합 최신 창 우선 최대 3개
            // (2026-08-17 사용자: 하단 감지사유(개입 현황) 칩을 가리지 않게 상단 배치)
            card.findViewById<TextView>(R.id.tvCardCloud).apply {
                val words = synchronized(g.slmClouds) {
                    g.slmClouds.filter { g.elapsedMs - it.first <= 180_000L }
                        .asReversed().flatMap { it.second }.distinct().take(3)
                }
                visibility = if (words.isEmpty()) View.GONE else View.VISIBLE
                text = "💬 " + words.joinToString(" · ")
            }
            // 추천 키워드·주제상황 ? 배지는 메인 카드에서 제외 (2026-08-10 사용자: 교수 논의 전 혼동 방지 — 상세 화면에만 유지)
            card.setOnClickListener {
                startActivity(Intent(this, GroupDetailActivity::class.java).putExtra("groupId", g.groupId))
            }
            grid.addView(card)
        }
        // Pad only the final row so a lone card keeps the same width.
        val slots = (groups.size + gridCols - 1) / gridCols * gridCols
        for (idx in groups.size until slots) {
            val ph = View(this).apply { layoutParams = cellParams(idx) }
            grid.addView(ph)
        }
        updateClocks()   // 방금 그린 카드/헤더 시계를 외삽값으로 즉시 정렬 (같은 프레임 — 튐 없음)
    }

    // ── 수업 설정 프리셋 (2026-08-27) — 여러 수업 설정을 이름(주제)별로 저장/불러오기 ──
    //   저장 시 class_settings 전체를 타입 태그와 함께 스냅샷해 class_presets[이름]에 보관.
    //   불러오기 = class_settings에 되쓰고 설정 다이얼로그를 다시 열어(기존 필드 채움 로직 재사용) 반영.
    private fun presetStore() = getSharedPreferences("class_presets", MODE_PRIVATE)
    private fun presetNames(): List<String> =   // "_" 시작 키는 내부 플래그(시딩 등) — 목록 제외
        presetStore().all.keys.filter { !it.startsWith("_") }.sorted()
    private fun deletePreset(name: String) = presetStore().edit().remove(name).apply()

    // ── 260930 실증 차시 프리셋 시딩 (교수자가 지정한 수업 주제·단계·키워드) ──
    //   임계치·기능 on/off 키는 넣지 않음 — 불러와도 민감도 설정은 기존 값 그대로 유지됨.
    //   AI 생성 3필드는 빈칸으로 리셋(이전 차시 키워드가 새 주제에 딸려가는 오염 방지 — 불러온 뒤 ✨ 생성).
    //   1회 시딩 플래그 — 교사가 삭제하면 재등장하지 않음
    private fun seedLessonPresets() {
        val store = presetStore()
        fun seed(name: String, model: String, stageMin: List<Int>, topic: String, context: String, keywords: String) {
            val snap = JSONObject()
            fun s(k: String, v: String) = snap.put(k, JSONObject().put("t", "s").put("v", v))
            fun i(k: String, v: Int) = snap.put(k, JSONObject().put("t", "i").put("v", v))
            s("model", model); s("topic", topic); s("context", context); s("keywords", keywords)
            s("aiKeywords", ""); s("aiRelated", ""); s("relatedKeywords", "")
            stageMin.forEachIndexed { idx, m -> i("stage$idx", m) }
            store.edit().putString(name, snap.toString()).apply()
        }
        // ── 261013 대학 CPS 차시 (출처: 실증 교수님 전달, 2026-10-13) — 키워드 30개·단계 5/10/15/10분 ──
        if (!store.getBoolean("_seeded_261013_cps", false)) {
            seed(
                "CPS 신뢰관계 형성",
                "cps", listOf(5, 10, 15, 10),
                "교사에게 자신의 생각이나 고민을 이야기하지 않는 학생들과 어떻게 신뢰 관계를 형성할 수 있을까?",
                "초등학교 5학년 학생이 최근 또래관계에서 소외되는 듯한 모습을 보이지만, 교사가 이유를 물으면 " +
                    "'괜찮아요', '아무 일도 없어요'라고 대답하는 상황에서 신뢰 관계 형성 방안을 탐색하는 CPS 수업",
                "불안, 두려움, 위축, 외로움, 불신, 심리적 안전감, 또래관계, 따돌림, 사회적 배제, 방관자, " +
                    "소속감, 학교폭력, 신뢰, 공감, 경청, 존중, 비밀보장, 일관성, 의사소통, 자기개방, " +
                    "비언어적 표현, 개방형 질문, 적극적 경청, 상담, 정서적 지지, 관계 회복, 학급 분위기, " +
                    "학생 자율성, 교사의 민감성, 도움 요청",
            )
            store.edit().putBoolean("_seeded_261013_cps", true).apply()
        }
        if (store.getBoolean("_seeded_260930", false)) return
        seed(
            "1차시 이종장기",
            "debate", listOf(3, 5, 17, 5),
            "이종장기이식 기술의 필요성",
            "만성적 장기 부족 해소와 감염병 위험·동물권 침해의 대립 속에서 이종장기이식 기술의 실용화를 " +
                "허용해야 하는가에 대해 의학적 효과성, 윤리적·안전성 기준 관점에서 토론",
            "돼지, 장기 이식, 장기 부족 사태, 이종 장기 이식, 형질전환 돼지, 유전자 교정, CRISPR, " +
                "거부 반응, 맞춤형 생명줄, 불법 장기 매매, 의료비 절감, 계획적 수술, 바이오 산업 발전, " +
                "기회의 평등성, 인수공통 감염병, 돼지 내인성 레트로바이러스, 동물권 침해, 장기 공장, " +
                "생명 경시, 정체성 혼란, 사회적 낙인, 의료 양극화, 빈부 격차, 대안 기술, 3D 바이오 프린팅, " +
                "인공장기, 법적·윤리적 미비, 사회적 합의, 면역 억제제, 골든타임, 장기 기증자, 생리적 구조 유사성",
        )
        seed(
            "2차시 GMO",
            "debate", listOf(3, 5, 17, 5),
            "GMO(유전자 재조합 식품)의 실용화와 허용 여부",
            "식량 위기 극복이라는 효과와 인체·생태계 안전성 우려가 대립하는 GMO 기술의 실용화에 대해, " +
                "학생들이 근거를 논박하며 스스로 판단 기준을 정립하는 토론",
            "GMO, 유전자 재조합 식품, 식량 위기, 품종 개량, 유전자 교정, 식량 부족 해결, 기아 극복, " +
                "영양가 향상, 골든 라이스, 기후변화 대응, 농약 사용 감소, 식품 가공 단가 절감, 바이오 연료, " +
                "인체 안전성 미검증, 알레르기 반응, 독성 유발, 생태계 교란, 슈퍼 잡초, 슈퍼 해충, " +
                "생물 다양성 감소, 유기농 농가 피해, 종자 독점, 글로벌 대기업, 소비자의 알 권리, " +
                "선택권 침해, 자연의 질서, 생명 존중 윤리",
        )
        store.edit().putBoolean("_seeded_260930", true).apply()
    }

    private fun savePreset(name: String) {
        val src = getSharedPreferences("class_settings", MODE_PRIVATE)
        val snap = JSONObject()
        for ((k, v) in src.all) {
            val o = JSONObject()
            when (v) {
                is String -> { o.put("t", "s"); o.put("v", v) }
                is Boolean -> { o.put("t", "b"); o.put("v", v) }
                is Int -> { o.put("t", "i"); o.put("v", v) }
                is Long -> { o.put("t", "l"); o.put("v", v) }
                is Float -> { o.put("t", "f"); o.put("v", v.toDouble()) }
                else -> continue   // 알 수 없는 타입은 건너뜀
            }
            snap.put(k, o)
        }
        presetStore().edit().putString(name, snap.toString()).apply()
    }

    /** 프리셋을 class_settings에 되쓰기 — 타입 태그로 putInt/putFloat 등 정확히 복원(타입 뒤섞임 크래시 방지) */
    private fun applyPreset(name: String) {
        val raw = presetStore().getString(name, null) ?: return
        val snap = JSONObject(raw)
        val dst = getSharedPreferences("class_settings", MODE_PRIVATE).edit()
        val it = snap.keys()
        while (it.hasNext()) {
            val k = it.next()
            val o = snap.getJSONObject(k)
            when (o.getString("t")) {
                "s" -> dst.putString(k, o.getString("v"))
                "b" -> dst.putBoolean(k, o.getBoolean("v"))
                "i" -> dst.putInt(k, o.getInt("v"))
                "l" -> dst.putLong(k, o.getLong("v"))
                "f" -> dst.putFloat(k, o.getDouble("v").toFloat())
            }
        }
        dst.apply()
        // 연관어 미러 즉시 반영 (onCreate에서 읽는 값과 동일 규칙)
        GroupStore.relatedKeywords = (getSharedPreferences("class_settings", MODE_PRIVATE)
            .getString("relatedKeywords", "") ?: "").split(Regex("[,\\n]+"))
            .map { s -> s.trim() }.filter { s -> s.isNotEmpty() }
    }

    /**
     * 수업 설정 — 토론 주제·교사 등록 키워드·단계별 시간·핵심 임계치를 입력하고,
     * 저장 시 연결(승인)된 학생 태블릿에 cfg로 실시간 전송(§교사→학생 역채널).
     */
    private fun showClassSettings() {
        val prefs = getSharedPreferences("class_settings", MODE_PRIVATE)
        val d = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
        }
        fun header(t: String) {
            panel.addView(TextView(this).apply {
                text = t
                setTextColor(Color.parseColor("#1D3557"))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, (12 * d).toInt(), 0, (2 * d).toInt())
            })
        }
        fun input(hint: String, value: String, numeric: Boolean): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(value)
                inputType = if (numeric) android.text.InputType.TYPE_CLASS_NUMBER else android.text.InputType.TYPE_CLASS_TEXT
                panel.addView(this)
            }
        // 개입 민감도 슬라이더: 라이브 라벨 + SeekBar 추가, 현재 step 반환하는 getter
        fun slider(steps: Int, initialStep: Int, valueText: (Int) -> String): () -> Int {
            val label = TextView(this).apply {
                setTextColor(Color.parseColor("#33475B")); textSize = 12f
                setPadding(0, (10 * d).toInt(), 0, 0)
            }
            val bar = SeekBar(this).apply { max = steps; progress = initialStep.coerceIn(0, steps) }
            label.text = valueText(bar.progress)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { label.text = valueText(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
            panel.addView(label)
            panel.addView(bar)
            return { bar.progress }
        }

        // 📂 저장된 수업 설정 불러오기 — 다이얼로그 맨 위. 선택 시 class_settings에 되쓰고 다이얼로그를 재구성.
        //   dlg는 아래에서 다이얼로그 생성 시 대입됨(클로저가 참조로 잡으므로 나중 대입 OK).
        var dlg: AlertDialog? = null
        panel.addView(Button(this).apply {
            text = "📂 저장된 수업 설정 불러오기"
            isAllCaps = false
            setOnClickListener {
                val names = presetNames()
                if (names.isEmpty()) {
                    Toast.makeText(this@MainActivity,
                        "저장된 수업 설정이 없어요 — 설정을 저장하면 주제 이름으로 여기에 쌓입니다",
                        Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("저장된 수업 설정 (${names.size})")
                    .setItems(names.toTypedArray()) { _, i ->
                        applyPreset(names[i])
                        dlg?.dismiss()
                        showClassSettings()   // 되불러온 값으로 다이얼로그 재구성(모든 필드 prefs에서 재로딩)
                        Toast.makeText(this@MainActivity, "'${names[i]}' 설정을 불러왔어요", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("삭제…") { _, _ ->
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("삭제할 설정 선택")
                            .setItems(names.toTypedArray()) { _, i ->
                                deletePreset(names[i])
                                Toast.makeText(this@MainActivity, "'${names[i]}' 삭제됨", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("닫기", null)
                            .show()
                    }
                    .setNegativeButton("닫기", null)
                    .show()
            }
        })

        header("📚 수업 모형")
        val rgModel = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.HORIZONTAL }
        val rbCps = android.widget.RadioButton(this).apply { id = View.generateViewId(); text = "CPS(창의적 문제해결)" }
        val rbDebate = android.widget.RadioButton(this).apply { id = View.generateViewId(); text = "토의·토론"; setPadding((16 * d).toInt(), 0, 0, 0) }
        rgModel.addView(rbCps); rgModel.addView(rbDebate)
        if (currentModel() == "debate") rbDebate.isChecked = true else rbCps.isChecked = true
        panel.addView(rgModel)

        header("💬 토론 주제")
        val etTopic = input("예: AI 채용 평가는 공정한가", prefs.getString("topic", DEFAULT_TOPIC) ?: DEFAULT_TOPIC, false)

        // 🧭 수업 맥락 1줄 (2026-08-27) — 축약 주제의 의미 오독 방지용. AI 키워드 생성 프롬프트에 주입
        //   (memory keyword-gen-prep-time-cloud-llm / todo-dashboard-context-field). 이전 저장값이 있으면
        //   그걸, 없으면 예시 기본값을 채워 빈칸을 없앰(교사가 바로 수정 가능).
        header("🧭 수업 맥락 (1줄 — 주제의 배경·상황. AI 키워드 생성 정확도를 높입니다)")
        val etContext = EditText(this).apply {
            hint = "예: 조별과제에서 일부만 참여하고 점수만 받는 무임승차를 역할분담·기여도 평가 관점에서 토론"
            setText(prefs.getString("context", DEFAULT_CONTEXT) ?: DEFAULT_CONTEXT)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            panel.addView(this)
        }

        header("🔑 교사 등록 키워드 (쉼표 또는 공백 구분)")
        val etKeywords = input("예: 인공지능, 공정성, 편향", prefs.getString("keywords", DEFAULT_KEYWORDS) ?: DEFAULT_KEYWORDS, false)

        // AI 생성 3필드 (2026-08-25, keygen 교사앱 이관 + 8/25 버튼 통합):
        //  · AI 키워드(T1 주제 특이어)·AI 범용어(T2) → cfg keygenT1/T2 → 학생 sLM 주제판정 사전(TopicTiers)
        //  · 연관어 → cfg relatedKeywords → 집중도 게이지 0.5 가중 (개입 아닌 표시·지표 채널)
        //    T2(범용어)를 연관어에 넣으면 아무 대화나 게이지가 올라 오염 → 연관어는 T1 상위 15개로 채움
        header("🤖 AI 생성 키워드 (T1 주제 특이어 — 학생 sLM 주제판정 사전에 전송)")
        val etAiKw = EditText(this).apply {
            hint = "✨ 생성 버튼으로 채움 (직접 수정 가능)"
            setText(prefs.getString("aiKeywords", "") ?: "")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            panel.addView(this)
        }
        header("🤖 AI 생성 범용어 (T2 — 주제 관련 일반어, sLM 판정 사전 전용)")
        val etAiRel = EditText(this).apply {
            hint = "✨ 생성 버튼으로 채움 (직접 수정 가능)"
            setText(prefs.getString("aiRelated", "") ?: "")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            panel.addView(this)
        }
        header("🧩 연관어 (집중도 게이지 보정 — AI 생성 시 키워드 상위 15개 자동 채움, 수정 가능)")
        val etRelated = EditText(this).apply {
            hint = "예: 알고리즘, 차별, 채용 면접"
            setText(prefs.getString("relatedKeywords", "") ?: "")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            panel.addView(this)
        }
        panel.addView(Button(this).apply {
            text = "✨ AI 생성 (키워드·범용어·연관어 한 번에)"
            isAllCaps = false
            setOnClickListener {
                if (!TeacherSlm.isAvailable(this@MainActivity)) {
                    Toast.makeText(
                        this@MainActivity,
                        "AI 생성은 sLM 모델 설치 후 지원 — 직접 입력해 주세요",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@setOnClickListener
                }
                val topic = etTopic.text.toString().trim()
                if (topic.isBlank()) {
                    Toast.makeText(this@MainActivity, "토론 주제를 먼저 입력해 주세요", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val ctx = etContext.text.toString().trim()   // 맥락 주입 — 축약 주제 오독 방지
                isEnabled = false
                text = "생성 중…(렌즈 10종, 수 분 소요 — 화면 켠 채 대기)"
                val t0 = android.os.SystemClock.uptimeMillis()
                TeacherSlm.generateTiers(this@MainActivity, topic, ctx) { tiers ->
                    runOnUiThread {
                        isEnabled = true
                        text = "✨ AI 생성 (키워드·범용어·연관어 한 번에)"
                        if (tiers == null) {
                            Toast.makeText(this@MainActivity, "AI 생성 실패 — 잠시 후 다시 시도해 주세요", Toast.LENGTH_LONG).show()
                        } else {
                            etAiKw.setText(tiers.first.joinToString(", "))
                            etAiRel.setText(tiers.second.joinToString(", "))
                            // 연관어 = T1 상위 15개(렌즈 등장수 순) — 기존 입력과 병합·중복 제거
                            val existing = etRelated.text.toString().split(Regex("[,\\n]+"))
                                .map { it.trim() }.filter { it.isNotEmpty() }
                            val merged = (existing + tiers.first.take(15))
                                .distinctBy { it.lowercase().replace(" ", "") }
                            etRelated.setText(merged.joinToString(", "))
                            val sec = (android.os.SystemClock.uptimeMillis() - t0) / 1000
                            Toast.makeText(this@MainActivity,
                                "AI 키워드 ${tiers.first.size}·범용어 ${tiers.second.size}·연관어 ${merged.size}개 채움 (${sec}초)",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        })

        header("👀 학생 화면 표시 (학생 대시보드에 보일 항목)")
        val swTopicFit = android.widget.Switch(this).apply {
            text = "학생 화면: 주제 적합도 표시"
            isChecked = prefs.getBoolean("showTopicFit", true)
            panel.addView(this)
        }
        val swTeamState = android.widget.Switch(this).apply {
            text = "학생 화면: 팀 상태 표시"
            isChecked = prefs.getBoolean("showTeamState", true)
            panel.addView(this)
        }

        header("⏱ 단계별 시간(분) — 모형 단계에 맞춰 표시")
        val stageKeys = listOf("stage0", "stage1", "stage2", "stage3")
        val stageDefaults = listOf(8, 10, 12, 10)
        val stageLabelViews = ArrayList<TextView>()
        val stageInputs = ArrayList<EditText>()
        for (i in 0 until 4) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (6 * d).toInt(), 0, 0)
            }
            val lab = TextView(this).apply {
                setTextColor(Color.parseColor("#33475B")); textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val et = EditText(this).apply {
                setText(prefs.getInt(stageKeys[i], stageDefaults[i]).toString())
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                hint = "분"; gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams((90 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            row.addView(lab); row.addView(et)
            panel.addView(row)
            stageLabelViews.add(lab); stageInputs.add(et)
        }
        fun refreshStageLabels() {
            val names = stagesFor(if (rbDebate.isChecked) "debate" else "cps")
            stageLabelViews.forEachIndexed { idx, tv -> tv.text = "${idx + 1}. ${names[idx]}" }
        }
        refreshStageLabels()
        rgModel.setOnCheckedChangeListener { _, _ -> refreshStageLabels() }

        header("🎚 개입 민감도 (슬라이더로 조절) — 현행 기준 표기 (2026-09-29 현행화)")
        // 침묵: 학생 내장 🟡 15초 / 🔴 20초. 슬라이더는 🔴(개입)만 조절
        val silStep = slider(55, prefs.getInt("silenceRedSec", 20) - 5) {
            "침묵 개입(🔴) 시간: ${5 + it}초  (기본 20초 · 경고 🟡는 15초 고정, 짧을수록 민감)"
        }
        // 발언독점(2026-09-03 v2) = 세션 누적 발화시간 점유율 — 학생 내장 컷 50% 🟡 / 60% 🔴.
        // 스위치 OFF일 때만 아래 슬라이더 점유율을 🟡 컷으로 전송(🔴 = +10%p, 학생 엔진 규칙).
        // ※ 구 "지니 계수" 표기는 폐기 — 판정은 점유율이며 지니는 표시 게이지 전용 (9/29 현행화)
        val swGiniAuto = android.widget.Switch(this).apply {
            text = "발언독점 컷: 기본값 사용 (권장 — 점유율 50% 경고·60% 개입)"
            isChecked = prefs.getBoolean("giniAuto", true)
            setPadding(0, (10 * d).toInt(), 0, 0)
            panel.addView(this)
        }
        // 슬라이더는 열 때마다 50%(학생 내장 🟡컷)에서 시작 — 저장값 복원 안 함 (2026-09-29 사용자:
        // 이전에 25% 등으로 내려둔 걸 까먹고 저장·전송하는 사고 방지. 스위치 켜짐이 기본이라 평소엔 미전송)
        val giniStep = slider(85, 40) {
            "발언독점 경고 컷(위 스위치 끌 때만 적용): 점유율 ${((0.10f + it / 100f) * 100).toInt()}%, " +
                "개입은 +10%p  (낮을수록 민감)"
        }
        // 주제이탈 = sLM 1분 요약과 주제어 겹침, 최근 3창 중 이탈 창 수로 판정 (커버리지 방식 8/24 폐기)
        val topicWarnStep = slider(9, prefs.getInt("topicWarnMin", 1) - 1) {
            "주제이탈 경고 시간: ${1 + it}분  (이탈 지속 시 🟡, 기본 1분)"
        }
        val topicRedStep = slider(14, prefs.getInt("topicRedMin", 2) - 1) {
            "주제이탈 개입 시간: ${1 + it}분  (이탈 지속 시 🔴, 기본 2분)"
        }
        // '주제 적합 컷'·'발언독점 분석 창' 슬라이더는 제거 (2026-09-29 사용자: 개입 판정에 안 쓰이는
        // 표시 전용 노브 — 혼란 방지). cfg 필드는 저장값/기본값 그대로 전송해 프로토콜·학생 동작 불변

        AlertDialog.Builder(this)
            .setTitle("수업 설정 · 연결된 학생에게 전송")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("취소", null)
            .setPositiveButton("저장·전송") { _, _ ->
                val topic = etTopic.text.toString().trim()
                val context = etContext.text.toString().trim()   // 🧭 수업 맥락 1줄
                val keywords = etKeywords.text.toString().split(Regex("[,\\s]+"))
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val relatedKeywords = etRelated.text.toString().split(Regex("[,\\n]+"))
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val aiKeywords = etAiKw.text.toString().split(Regex("[,\\n]+"))
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val aiRelated = etAiRel.text.toString().split(Regex("[,\\n]+"))
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val model = if (rbDebate.isChecked) "debate" else "cps"
                val stageNames = stagesFor(model)
                val stageMin = stageInputs.mapIndexed { i, e -> e.text.toString().toIntOrNull()?.coerceIn(1, 120) ?: stageDefaults[i] }
                val silRed = 5 + silStep()
                val giniThr = 0.10f + giniStep() / 100f
                // 슬라이더 제거된 표시 전용 노브 — 저장값/기본값 유지 전송 (프로토콜·학생 동작 불변)
                val topicCut = prefs.getFloat("topicCut", 0.50f)
                val giniWin = prefs.getInt("giniWinSec", 120)
                val topicWarnMin = 1 + topicWarnStep()
                val topicRedMin = (1 + topicRedStep()).coerceAtLeast(topicWarnMin)   // 개입이 경고보다 빠를 수 없음

                // 저장·전송 본체 — 연관어 리마인드 두 경로([생성 후 저장]/[그냥 저장])에서 재사용
                fun doSave(related: List<String>) {
                    prefs.edit().apply {
                        putString("model", model)
                        putString("topic", topic)
                        putString("context", context)   // 🧭 맥락 저장 → 다음에 설정 열 때 그대로 복원
                        putString("keywords", keywords.joinToString(", "))
                        putString("relatedKeywords", related.joinToString(", "))
                        putString("aiKeywords", aiKeywords.joinToString(", "))
                        putString("aiRelated", aiRelated.joinToString(", "))
                        GroupStore.relatedKeywords = related
                        putBoolean("showTopicFit", swTopicFit.isChecked)
                        putBoolean("showTeamState", swTeamState.isChecked)
                        stageKeys.forEachIndexed { i, k -> putInt(k, stageMin[i]) }
                        putInt("silenceRedSec", silRed)
                        putBoolean("giniAuto", swGiniAuto.isChecked)
                        putFloat("giniThr", giniThr)
                        putFloat("topicCut", topicCut)
                        putInt("giniWinSec", giniWin)
                        putInt("topicWarnMin", topicWarnMin)
                        putInt("topicRedMin", topicRedMin)
                    }.apply()

                    // 프리셋 스냅샷 — 주제 이름으로 저장(빈 주제는 '제목 없는 설정'). 📂 불러오기에서 재사용.
                    savePreset(topic.ifBlank { "제목 없는 설정" })

                    val cfg = JSONObject().apply {
                        put("t", "cfg")
                        put("model", model)
                        put("stageNames", JSONArray(stageNames))
                        if (topic.isNotEmpty()) put("topic", topic)
                        // 신규 필드(2026-08-27) — 수업 맥락 1줄. 학생 라이브 주제판정 재료로 활용 가능(선택).
                        // 구 학생앱은 무시(passive 필드 — 핑퐁 dedupe 영향 없음)
                        if (context.isNotEmpty()) put("context", context)
                        put("keywords", JSONArray(keywords))
                        // 신규 필드(2026-08 파일럿) — 학생측 수신 구현 완료. 기존 필드/타입은 변경 금지(핑퐁 dedupe).
                        put("relatedKeywords", JSONArray(related))
                        put("showTopicFit", swTopicFit.isChecked)
                        put("showTeamState", swTeamState.isChecked)
                        put("stageMin", JSONArray(stageMin))
                        put("silenceRedSec", silRed)
                        // giniAuto=true면 고정 지니값을 보내지 않음(학생 엔진이 단계별 기본값 사용). 구 학생앱은 giniAuto 무시
                        put("giniAuto", swGiniAuto.isChecked)
                        if (!swGiniAuto.isChecked) put("giniThr", giniThr.toDouble())
                        put("topicCut", topicCut.toDouble())
                        // 신규 필드(2026-08-25) — 구 학생앱은 무시. 발언독점 창(초, 기본 120)·
                        // 주제이탈 경고/개입 분(sum90 0겹침 연속, 기본 1/2 = 엔진 내장값)
                        put("giniWinSec", giniWin)
                        put("topicWarnMin", topicWarnMin)
                        put("topicRedMin", topicRedMin)
                        // 신규 필드(2026-08-25 keygen 이관) — 학생 sLM 주제판정 사전(TopicTiers) 합류용.
                        // 둘 다 비면 학생측 keygen 사전 제거(교사 필드가 원본). 구 학생앱은 무시
                        put("keygenT1", JSONArray(aiKeywords))
                        put("keygenT2", JSONArray(aiRelated))
                        // 신규 필드(2026-08-11 🎛 기능 토글) — 늦게 승인된 학생도 lastConfigJson으로
                        // 기능 on/off 상태를 받도록 수업설정 cfg에도 동봉 (구 학생앱은 무시)
                        put("disabledFuncs", JSONArray(toggleFuncKeys.filter { !prefs.getBoolean("fn_$it", true) }))
                        put("ttsEnabled", prefs.getBoolean("ttsEnabled", true))
                        put("recordingEnabled",prefs.getBoolean("recordingEnabled",false))
                    }
                    val sent = server.broadcastConfig(cfg.toString())
                    activityProgress.setStageLabels(stageNames)   // 교사 매트릭스 단계 라벨 즉시 반영
                    btnClassSettings.text = "⚙ ${if (model == "debate") "토의·토론" else "CPS"} · 단계 ${stageMin.joinToString("/")}분"
                    Toast.makeText(
                        this,
                        if (sent > 0) "설정을 학생 ${sent}대에 전송했습니다"
                        else "저장됨 · 아직 승인된 학생이 없어요 (학생 연결 승인 시 자동 적용됩니다)",
                        Toast.LENGTH_LONG,
                    ).show()
                }

                // 연관어 빈칸 리마인드 — 교사가 생성 버튼을 까먹은 채 저장하는 것 방지 (2026-08 파일럿)
                if (relatedKeywords.isEmpty() && topic.isNotEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("연관어가 비어 있어요")
                        .setMessage("sLM으로 연관어를 생성할까요? (약 10초)")
                        .setPositiveButton("생성 후 저장") { _, _ ->
                            if (!TeacherSlm.isAvailable(this)) {
                                Toast.makeText(this, "sLM 모델이 없어 연관어 없이 저장합니다", Toast.LENGTH_LONG).show()
                                doSave(relatedKeywords)
                                return@setPositiveButton
                            }
                            TeacherSlm.generateRelated(this, topic, keywords) { words ->
                                runOnUiThread {
                                    if (words.isNullOrEmpty()) {
                                        Toast.makeText(this, "연관어 생성 실패 — 연관어 없이 저장합니다", Toast.LENGTH_LONG).show()
                                        doSave(relatedKeywords)
                                    } else {
                                        doSave(words)
                                        Toast.makeText(this, "연관어 ${words.size}개 생성·포함 저장", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }
                        .setNegativeButton("그냥 저장") { _, _ -> doSave(relatedKeywords) }
                        .show()
                } else {
                    doSave(relatedKeywords)
                }
            }.create().also { dlg = it }.show()
    }

    // ── 🎛 개입 기능 개별 on/off (2026-08-11 파일럿) ─────────────────────
    // 학생 판단단(RuleEngine) funcKey와 1:1. 저장 시 꺼진 키만 disabledFuncs로 전송.
    private val toggleFuncKeys = listOf(
        "silence_mgmt", "gini_dominance", "neglect", "topic_focus",
        "question_prompt", "overlap", "profanity", "encourage",
    )

    private fun toggleFuncLabel(key: String) = when (key) {
        "silence_mgmt" -> "침묵관리"
        "gini_dominance" -> "발언독점"
        "neglect" -> "소외구성원"
        "topic_focus" -> "주제관리"
        "question_prompt" -> "질문유도"
        "overlap" -> "중첩발화"
        "profanity" -> "비속어감지"
        "encourage" -> "격려"
        else -> fnKo(key)
    }

    /**
     * 🎛 기능 켜기/끄기 — 기능별 Switch + AI TTS 전체 토글.
     * 저장 시 SharedPreferences(class_settings) 보관 + 승인된 학생에 cfg 전송.
     * cfg는 기존 필드/타입 불변, 신규 필드만: {"t":"cfg","disabledFuncs":[...],"ttsEnabled":bool}
     */
    private fun showFuncToggles() {
        val prefs = getSharedPreferences("class_settings", MODE_PRIVATE)
        val d = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), (8 * d).toInt())
        }
        val swRecording=android.widget.Switch(this).apply {
            text="음성 파일 저장 (수업 녹음·등록 음성)"
            isChecked=prefs.getBoolean("recordingEnabled",false)
            panel.addView(this)
        }
        panel.addView(TextView(this).apply {
            text="녹음 동의를 받은 수업에서 켜 주세요. 꺼도 마이크로 실시간 STT·화자 분석은 진행하며 전사·요약·수치는 저장합니다. 켜기는 다음 세션부터, 끄기는 즉시 적용됩니다."
            textSize=13f;setPadding(0,8,0,16)
        })
        val swTts = android.widget.Switch(this).apply {
            text = "🔊 AI 개입 음성(TTS) 전체"
            setTypeface(null, android.graphics.Typeface.BOLD)
            isChecked = prefs.getBoolean("ttsEnabled", true)
            setPadding(0, (4 * d).toInt(), 0, (10 * d).toInt())
            panel.addView(this)
        }
        val switches = toggleFuncKeys.associateWith { key ->
            android.widget.Switch(this).apply {
                text = "${if (key == "encourage") "💪" else reasonIcon(key)} ${toggleFuncLabel(key)}"
                isChecked = prefs.getBoolean("fn_$key", true)
                setPadding(0, (6 * d).toInt(), 0, 0)
                panel.addView(this)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("🎛 기능 켜기/끄기 · 연결된 학생에게 전송")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("취소", null)
            .setPositiveButton("저장·전송") { _, _ ->
                val disabled = toggleFuncKeys.filter { !switches.getValue(it).isChecked }
                prefs.edit().apply {
                    putBoolean("ttsEnabled", swTts.isChecked)
                    putBoolean("recordingEnabled",swRecording.isChecked)
                    toggleFuncKeys.forEach { putBoolean("fn_$it", switches.getValue(it).isChecked) }
                }.apply()
                val cfg = JSONObject().apply {
                    put("t", "cfg")
                    put("disabledFuncs", JSONArray(disabled))
                    put("ttsEnabled", swTts.isChecked)
                    put("recordingEnabled",swRecording.isChecked)
                }
                val sent = server.broadcastConfig(cfg.toString())
                Toast.makeText(
                    this,
                    if (sent > 0) "기능 설정을 학생 ${sent}대에 전송했습니다"
                    else "저장됨 · 아직 승인된 학생이 없어요 (학생 연결 승인 시 자동 적용됩니다)",
                    Toast.LENGTH_LONG,
                ).show()
            }.show()
    }

    /** 🏁 모둠 결과 모아보기 (2026-09-07 사용자) — 마무리 시간에 모둠별 의견·결론을 한 화면에서
     *  보며 코멘트할 수 있게. 모둠활동끝(fin) 최종요약 우선, 미수신 모둠은 최근 1분 요약으로 대체 표시 */
    private fun showGroupResults() {
        val groups = synchronized(GroupStore) { GroupStore.groups.values.toList() }
        if (groups.isEmpty()) {
            Toast.makeText(this, "아직 연결된 모둠이 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        val d = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), (8 * d).toInt())
        }
        for (g in groups.sortedBy { it.groupId }) {
            panel.addView(TextView(this).apply {
                text = "${g.groupId} 모둠" + if (g.finalSummary.isNotBlank()) "  🏁 활동 종료" else "  ⏳ 진행 중"
                textSize = 17f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(android.graphics.Color.parseColor(if (g.finalSummary.isNotBlank()) "#2E7D32" else "#8AA0B4"))
                setPadding(0, (10 * d).toInt(), 0, (2 * d).toInt())
            })
            val studs = synchronized(g.finalStudents) { g.finalStudents.toList() }
            val body = when {
                g.finalSummary.isNotBlank() -> g.finalSummary +
                    // 학생별 한줄 요약 (2026-09-07 — v5 4B 최종요약 확장, 생기부 참고용)
                    (if (studs.isEmpty()) "" else "\n\n👤 " + studs.joinToString("\n👤 ") { "${it.first}: ${it.second}" })
                g.slmSummary.isNotBlank() -> "(최근 1분 요약) ${g.slmSummary}"
                else -> "아직 요약이 없어요."
            }
            panel.addView(TextView(this).apply {
                text = body
                textSize = 15f
                setTextIsSelectable(true)
                setTextColor(android.graphics.Color.parseColor("#33475B"))
            })
        }
        AlertDialog.Builder(this)
            .setTitle("🏁 모둠 결과 모아보기")
            .setView(ScrollView(this).apply { addView(panel) })
            .setPositiveButton("닫기", null)
            .show()
    }

    /** 수업 끝 — 현재 수업 기록을 CSV(발화·개입)+TXT(요약)+JSON(복원용)으로 내보냄 */
    private fun confirmEndClass() {
        val hasData = synchronized(GroupStore) { GroupStore.groups.isNotEmpty() }
        if (!hasData) {
            Toast.makeText(this, "내보낼 수업 데이터가 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("⏹ 수업 끝 · 기록 내보내기")
            .setMessage("지금까지의 수업 기록을 저장할까요?\n\n• utterances.csv (발화 로그)\n• interventions.csv (개입 로그)\n• summary.txt (모둠별 요약)\n• session.json (이전 수업 다시 보기용)")
            .setNegativeButton("취소", null)
            .setPositiveButton("내보내기") { _, _ ->
                try {
                    val dir = SessionArchive.export(this)
                    AlertDialog.Builder(this)
                        .setTitle("내보내기 완료")
                        .setMessage("저장 위치:\n${dir.absolutePath}\n\n『📂 이전 수업』 버튼으로 언제든 다시 시각화할 수 있습니다.")
                        .setPositiveButton("확인", null)
                        .show()
                } catch (e: Exception) {
                    Toast.makeText(this, "내보내기 실패: $e", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    /** 이전 수업 — 저장된 세션을 골라 GroupStore로 복원, 기존 대시보드·상세 화면으로 그대로 시각화 */
    private fun showPrevSessions() {
        val sessions = SessionArchive.list(this)
        if (sessions.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("📂 이전 수업")
                .setMessage("저장된 이전 수업이 없습니다.\n\n수업 후 『⏹ 수업 끝』으로 내보내면 여기서 다시 볼 수 있어요.")
                .setPositiveButton("확인", null)
                .show()
            return
        }
        val labels = sessions.map { it.name.removePrefix("session_") }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("📂 이전 수업 선택 · 현재 화면 데이터는 대체됩니다")
            .setItems(labels) { _, which ->
                try {
                    val n = SessionArchive.load(sessions[which])
                    render()
                    Toast.makeText(this, "이전 수업 ${labels[which]} 불러옴 (모둠 $n) — 카드를 탭해 상세를 확인하세요", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "불러오기 실패: $e", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showConnectionManager() {
        val candidates = server.connectionCandidates()
        if (candidates.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("연결할 기기 선택")
                .setNeutralButton("로컬 Wi-Fi") { _,_->LessonLocalNetwork.show(this) }
                .setMessage("아직 연결을 요청한 학생 태블릿이 없습니다.\n\n학생 앱에서 ‘교사 연결’을 누른 뒤 다시 확인하세요.")
                .setPositiveButton("확인", null)
                .show()
            return
        }

        val labels = candidates.map {
            "${it.deviceName}  ·  ${it.groupId}\n${it.address}"
        }.toTypedArray()
        val selected = BooleanArray(candidates.size) { candidates[it].approved }
        AlertDialog.Builder(this)
            .setTitle("연결할 기기 선택 · 체크 후 적용")
            .setNeutralButton("로컬 Wi-Fi") { _,_->LessonLocalNetwork.show(this) }
            .setMultiChoiceItems(labels, selected) { _, which, checked -> selected[which] = checked }
            .setNegativeButton("취소", null)
            .setPositiveButton("적용") { _, _ ->
                candidates.forEachIndexed { index, candidate ->
                    server.setApproved(candidate.deviceId, selected[index])
                }
                render()
            }
            .show()
    }

    private fun fnKo(key: String) = when (key) {
        "gini_dominance" -> "발언독점"
        "neglect" -> "소외학생"
        "question_prompt" -> "질문유도"
        "topic_focus" -> "주제이탈"
        "silence_mgmt" -> "침묵"
        "volume" -> "발화볼륨"
        "overlap" -> "중첩발화"
        "profanity" -> "비속어감지"
        else -> key
    }

    private fun stageColor(stageIdx: Int) = when (stageIdx) {
        0 -> Color.parseColor("#1976D2") // 문제탐색: 파랑
        1 -> Color.parseColor("#7B1FA2") // 아이디어발산: 보라
        2 -> Color.parseColor("#111827") // 비판검토: 검정
        3 -> Color.parseColor("#00796B") // 해결안합의: 청록
        else -> colGray
    }

    private fun reasonDp(v: Float) = v * resources.displayMetrics.density

    /** 감지 사유 칩 1개 — level(1🟡/2🔴)로 개별 색, count가 많을수록 글자·패딩 축소.
     *  1개면 크게 읽히고, 2·3개로 늘면 작아지며 weight로 폭을 나눠 가짐 (2026-08-26 다중 개입 표시) */
    private fun makeReasonChip(key: String, level: Int, count: Int): TextView {
        val strong = level >= 2
        val accent = if (strong) colRed else colYellow
        val fill = if (strong) Color.parseColor("#FDECEA") else Color.parseColor("#FCF3E2")
        // 개수별 글자 크기: 1→18 / 2→15 / 3→13 / 4+→11 (sp). 많을수록 아이콘·라벨 간격도 축소
        val size = when (count) { 1 -> 18f; 2 -> 15f; 3 -> 13f; else -> 11f }
        val gap = if (count >= 3) "" else " "
        return TextView(this).apply {
            text = "${reasonIcon(key)}$gap${reasonText(key)}"
            textSize = size
            setTextColor(accent)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = android.view.Gravity.CENTER
            val padH = reasonDp(if (count >= 3) 5f else 9f).toInt()
            val padV = reasonDp(6f).toInt()
            setPadding(padH, padV, padH, padV)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = reasonDp(12f)
                setColor(fill)
                setStroke(reasonDp(1.5f).toInt(), accent)
            }
        }
    }

    private fun reasonIcon(key: String) = when (key) {
        "neglect" -> "👤"
        "gini_dominance" -> "⚖️"
        "question_prompt" -> "💬"
        "topic_focus" -> "🎯"
        "silence_mgmt" -> "⏸️"
        "volume" -> "🔈"
        "overlap" -> "🗣️"
        "profanity" -> "🟣"
        else -> "⚠️"
    }

    private fun reasonText(key: String) = when (key) {
        "neglect" -> "소외학생"
        "gini_dominance" -> "발언독점"
        "question_prompt" -> "질문유도"
        "topic_focus" -> "주제이탈"
        "silence_mgmt" -> "침묵"
        "volume" -> "발화볼륨"
        "overlap" -> "중첩발화"
        "profanity" -> "비속어감지"
        else -> fnKo(key)
    }

    // ─────────────────────────────────────────────────────────────────────
    // [제거 용이] 경고 지표 범례 — 교수 설문 후 삭제 가능.
    // 삭제하려면: activity_main.xml의 legend 블록 + 아래 3개 메서드 + onCreate의 setupWarningLegend() 호출만 지우면 됨.
    // ─────────────────────────────────────────────────────────────────────
    private val legendKeys = listOf(
        "neglect", "gini_dominance", "topic_focus", "silence_mgmt", "overlap", "volume", "question_prompt", "profanity",
    )

    private fun setupWarningLegend() {
        val d = resources.displayMetrics.density
        legendBar.removeAllViews()
        legendBar.addView(TextView(this).apply {
            text = "경고 지표 (탭하면 설명)"
            setTextColor(colGray)
            textSize = 12f
            setPadding((4 * d).toInt(), 0, (12 * d).toInt(), 0)
        })
        for (key in legendKeys) {
            legendBar.addView(TextView(this).apply {
                text = "${reasonIcon(key)} ${reasonText(key)}"
                textSize = 13f
                setTextColor(Color.parseColor("#1D3557"))
                setPadding((14 * d).toInt(), (7 * d).toInt(), (14 * d).toInt(), (7 * d).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.WHITE); cornerRadius = 11f * d; setStroke((1.5f * d).toInt(), Color.parseColor("#D6E0EA"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, 0, (7 * d).toInt(), 0) }
                setOnClickListener { showWarningDetail(key) }
            })
        }
    }

    private fun showWarningDetail(key: String) {
        AlertDialog.Builder(this)
            .setTitle("${reasonIcon(key)} ${reasonText(key)}")
            .setMessage(legendDetail(key))
            .setPositiveButton("확인", null)
            .show()
    }

    private fun legendDetail(key: String) = when (key) {
        "neglect" -> "소외학생 — 특정 학생이 오랫동안 발언이 없거나 발화 비율이 매우 낮을 때 감지합니다. 모둠에서 소외되는 구성원이 없는지 살펴보세요."
        "gini_dominance" -> "발언독점 — 한 학생이 대화를 과도하게 점유할 때 감지합니다(발화시간 지니계수 기준). 다른 학생의 의견을 유도해 주세요."
        "topic_focus" -> "주제이탈 — 최근 대화가 등록된 토론 주제·키워드에서 벗어났을 때 감지합니다."
        "silence_mgmt" -> "침묵 — 모둠 전체가 일정 시간 이상 말이 없을 때 감지합니다. 사고형 침묵인지 멈춤형 침묵인지 확인이 필요합니다."
        "overlap" -> "중첩발화 — 여러 학생이 동시에 말해 발화가 겹칠 때 감지합니다. 한 사람씩 말하도록 정리가 필요할 수 있습니다."
        "volume" -> "발화볼륨 — 특정 학생의 목소리가 모둠 평균보다 크게 지속될 때 감지합니다."
        "question_prompt" -> "질문유도 — 오랫동안 서로에게 질문이 오가지 않을 때 감지합니다. 질문은 사고를 확장합니다."
        "profanity" -> "비속어감지 — 대화에서 비속어가 감지되면 해당 모둠 카드가 보라색으로 깜빡이고 진동이 옵니다. 신호등 상태에는 반영되지 않고 학생에게 개입하지 않습니다(교사 확인용). 오탐 가능성이 있으니 직접 확인 후 지도해 주세요."
        else -> "경고 지표 설명."
    }
}
