package com.example.ondeviceai_teacher_v2

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 모둠 상세 드릴다운 (시안 대시보드_교사용_각모둠.png).
 * 메인 그리드에서 모둠 카드 탭 → 참여 게이지·발언 분포·주제 적합성·침묵/중첩·AI 개입 이력·STT 로그.
 */
class GroupDetailActivity : AppCompatActivity() {

    companion object {
        /** 🔊 모둠별 마지막 전송 음량 % (2026-10-13) — 화면 재진입 시 슬라이더 시작값. 앱 재시작이면 100 */
        private val lastVolumePct = HashMap<String, Int>()
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        PhoneFit.overrideConfig(newBase)?.let { applyOverrideConfiguration(it) }
    }

    private lateinit var groupId: String
    private val colGreen = Color.parseColor("#2E7D32")
    private val colYellow = Color.parseColor("#E09112")
    private val colRed = Color.parseColor("#C62828")
    private val colGray = Color.parseColor("#9E9E9E")
    private val colPurple = Color.parseColor("#7C6BD6")   // 욕설감지 뱃지 (신호등 색과 구분)
    private val colBlue = Color.parseColor("#1565C0")     // 요약 속 교사 키워드 겹침 하이라이트 (2026-08-27)
    private val speakerColors = listOf("#1E88E5", "#2AB8A6", "#E09112", "#7C6BD6", "#C62828")
        .map { Color.parseColor(it) }

    // 렌더 rate-limit — GroupStore가 0.3초마다 바뀌어도 무거운 상세 render는 ~0.9초에 1번만
    // (발화/스냅 누적 시 render 비용↑ → 초당 3회면 메인스레드 밀려 렉·미갱신. 실측 피드백 2026-07-23)
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastRenderAt = 0L
    private var renderScheduled = false
    private val minRenderIntervalMs = 900L
    private val tokenSplit = Regex("[^가-힣a-zA-Z0-9]+")   // 한 번만 컴파일 (발화마다 새로 만들던 것 보정)
    private var lastTopicScore = -1   // 주제 적합도 마지막 유효값 (데이터 부족 시 0 튐 방지)
    private var lastHeavyAt = 0L      // 무거운 패널(뷰 재빌드) 마지막 갱신 시각 — 약한 기기 프리즈 방지
    private val heavyIntervalMs = 4000L
    private var talkWindowMode = true   // 발화비율 도넛: true=최근 창(독점개입 창), false=누적 전체 (2026-08-26)

    private fun scheduleRender() {
        val now = android.os.SystemClock.uptimeMillis()
        val since = now - lastRenderAt
        if (since >= minRenderIntervalMs) {
            lastRenderAt = now
            render()
        } else if (!renderScheduled) {
            renderScheduled = true
            uiHandler.postDelayed({
                renderScheduled = false
                lastRenderAt = android.os.SystemClock.uptimeMillis()
                render()
            }, minRenderIntervalMs - since)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_group_detail)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.apply {
                hide(android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
                systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        groupId = intent.getStringExtra("groupId") ?: "G1"
        findViewById<TextView>(R.id.tvDetailTitle).setOnClickListener { finish() }
        // 발화비율 도넛 데이터 토글 (최근 창 ↔ 누적) — 우측 상단 칩 탭 (2026-08-26)
        findViewById<TextView>(R.id.btnTalkMode).setOnClickListener { talkWindowMode = !talkWindowMode; lastHeavyAt = 0L; render() }
        // 📢 수동 주제 개입 (2026-08-17) — 확인 다이얼로그 → 해당 모둠 학생 태블릿에서 주제관리 멘트 발화.
        // 개입 이력 기록은 학생앱이 iv로 회신('주제관리(교사)')하므로 여기선 전송만 (이중 기록 방지)
        findViewById<TextView>(R.id.btnTopicIv).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("주제 개입")
                .setMessage("$groupId 학생 태블릿에서 주제 복귀 안내 멘트가 나옵니다. 실행할까요?")
                .setNegativeButton("취소", null)
                .setPositiveButton("실행") { _, _ ->
                    val sent = MainActivity.manualIvSender?.invoke(groupId, "topic_focus") ?: 0
                    android.widget.Toast.makeText(
                        this,
                        if (sent > 0) "주제 개입 전송 — ${sent}대" else "해당 모둠 학생 태블릿이 연결되어 있지 않아요",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }.show()
        }
        // ⏪ 이전 단계 되돌리기 (2026-08-25) — 확인 다이얼로그 → 해당 모둠 학생기 단계 후퇴.
        // 학생기에서 단계 시작 안내가 다시 발화되고, 단계·타이머는 snap으로 자동 갱신됨
        findViewById<TextView>(R.id.btnStageBack).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("이전 단계로 되돌리기")
                .setMessage("$groupId 모둠을 이전 단계로 되돌립니다. 학생 태블릿에서 해당 단계 안내가 다시 나옵니다. 실행할까요?")
                .setNegativeButton("취소", null)
                .setPositiveButton("실행") { _, _ ->
                    val sent = MainActivity.stageBackSender?.invoke(groupId) ?: 0
                    android.widget.Toast.makeText(
                        this,
                        if (sent > 0) "이전 단계 되돌리기 전송 — ${sent}대" else "해당 모둠 학생 태블릿이 연결되어 있지 않아요",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }.show()
        }
        // 🕘 세션 이력 (2026-09-04 학생 대시보드에서 이관) — 개입/요약/대화/최종요약 열람
        findViewById<TextView>(R.id.btnHistory).setOnClickListener { showHistoryMenu() }
        // 🎛 모둠별 AI 기능 개별 on/off (2026-09-04 — 학생측 전체 토글 대체) — 끄고 싶은 기능만 선택
        findViewById<TextView>(R.id.btnFuncToggle).setOnClickListener { showGroupFuncToggles() }
        // 🧠 모둠별 sLM 모델 선택 (2026-09-14) — 미선택은 자동(E2B). 세션 시작 전 전송해야 그 세션에 반영
        findViewById<TextView>(R.id.btnSlmModel).setOnClickListener { showSlmModelPicker() }
        // 🔊 학생기 음량 (2026-10-13) — 해당 모둠 학생 태블릿의 미디어(TTS) 음량 % 전송 (t:"vol" 일회성 신호)
        findViewById<TextView>(R.id.btnVolume).setOnClickListener { showVolumeDialog() }
        // ✋ 교사 직접 개입 기록 (2026-10-06) — 교사가 이 모둠에 몸으로 개입한 순간, 종류 한 번 탭으로 기록.
        // 학생 태블릿엔 아무것도 전송 안 함(기록 전용) — 사후 분석에서 교사/AI 개입 타임라인 비교 재료
        findViewById<TextView>(R.id.btnTeacherIv).setOnClickListener { showTeacherIvDialog() }
    }

    // ── 🔊 학생기 음량 (2026-10-13) — 슬라이더 % → 해당 모둠에 t:"vol" 전송. 전송한 값은 모둠별로
    //    기억해 다음에 같은 위치에서 시작 (앱 재시작 시 100%로 복귀 — 학생기도 세션 간 유지라 대칭) ──
    private fun showVolumeDialog() {
        val start = lastVolumePct.getOrDefault(groupId, 100)
        val label = TextView(this).apply {
            textSize = 16f
            setPadding(48, 24, 48, 0)
            text = "음량: $start%"
        }
        val seek = android.widget.SeekBar(this).apply {
            max = 100
            progress = start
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
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔊 $groupId 학생기 음량")
            .setView(box)
            .setNegativeButton("취소", null)
            .setPositiveButton("전송") { _, _ ->
                val pct = seek.progress
                lastVolumePct[groupId] = pct
                val sent = MainActivity.volumeSender?.invoke(groupId, pct) ?: 0
                android.widget.Toast.makeText(
                    this,
                    if (sent > 0) "음량 $pct% 전송 — ${sent}대" else "해당 모둠 학생 태블릿이 연결되어 있지 않아요",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }.show()
    }

    // ── ✋ 교사 직접 개입 기록 (2026-10-06) ──
    private val teacherIvTypes = arrayOf(
        "🤫 침묵 중재", "🗣 발언 독점 중재", "🤝 소외 학생 독려",
        "🧭 주제 복귀 지도", "❓ 질문 촉진", "🔥 과열·중첩 진정", "✋ 기타 지도",
    )
    private val teacherIvFuncs = arrayOf(
        "침묵관리", "발언독점", "소외구성원", "주제이탈", "질문유도", "중첩발화", "기타",
    )

    private fun showTeacherIvDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("✋ $groupId 직접 개입 기록 — 방금 하신 개입 종류를 탭하세요")
            .setItems(teacherIvTypes) { _, which ->
                val ms = GroupStore.addTeacherIv(groupId, teacherIvFuncs[which])
                lastHeavyAt = 0L; render()   // 개입 이력 패널 즉시 갱신
                android.widget.Toast.makeText(
                    this, "기록됨 — [${mmss(ms)}] ${teacherIvTypes[which]}", android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ── 🧠 모둠별 sLM 모델 선택 (2026-09-14) ──
    // 학생앱 TopicSlm이 세션 시작 시 모델 파일을 로드하므로, 세션 시작 전에 전송해야 그 세션부터 적용.
    // 토큰은 학생 slm/ 폴더의 파일명 부분일치("e4b"는 휴면 .litertlm.off도 깨워서 로드).
    private val slmModelOptions = listOf(
        "" to "자동 (기본 — E2B)",
        "e2b" to "E2B 고정 (라이브 표준)",
        "e4b" to "E4B (고성능 — S9FE+ 8GB, 스모크 전)",
    )

    private fun showSlmModelPicker() {
        val g = synchronized(GroupStore) { GroupStore.groups[groupId] }
        val labels = slmModelOptions.map { it.second }.toTypedArray()
        val cur = slmModelOptions.indexOfFirst { it.first == (g?.groupSlmModel ?: "") }.coerceAtLeast(0)
        var sel = cur
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🧠 $groupId sLM 모델 선택")
            .setSingleChoiceItems(labels, cur) { _, w -> sel = w }
            .setNegativeButton("취소", null)
            .setPositiveButton("적용·전송") { _, _ ->
                val token = slmModelOptions[sel].first
                synchronized(GroupStore) { GroupStore.groups[groupId]?.groupSlmModel = token }
                val cfg = org.json.JSONObject().put("t", "cfg").put("slmModel", token)
                val sent = MainActivity.groupConfigSender?.invoke(groupId, cfg.toString()) ?: 0
                android.widget.Toast.makeText(
                    this,
                    if (sent > 0) "$groupId sLM = ${slmModelOptions[sel].second} 전송 — ${sent}대 (세션 시작 전 적용 필요)"
                    else "해당 모둠 학생 태블릿이 연결되어 있지 않아요",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }.show()
    }

    // ── 🕘 세션 이력 (2026-09-04 — 학생 대시보드 🕘 3종을 교사 상세로 이관) ──

    private fun showHistoryMenu() {
        val items = arrayOf("🔔 개입 이력 (전체)", "📝 요약 이력 (1분 요약)", "💬 대화 이력 (STT 전사)", "🏁 최종 요약")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🕘 $groupId 세션 이력")
            .setItems(items) { _, which ->
                val g = synchronized(GroupStore) { GroupStore.groups[groupId] } ?: return@setItems
                when (which) {
                    0 -> {
                        val ivs = synchronized(g.interventions) { g.interventions.toList() }
                        showHistoryText("🔔 개입 이력 (${ivs.size}건)",
                            if (ivs.isEmpty()) "아직 개입이 없어요." else ivs.joinToString("\n") { iv ->
                                val badge = when {
                                    iv.funcKo == "욕설감지" -> "🟣"
                                    iv.level == "교사" -> "✋"
                                    iv.level == "RED" -> "🔴"
                                    iv.level == "FINISH" -> "🏁"
                                    else -> "🟡"
                                }
                                "$badge [${mmss(iv.ms)}] ${iv.funcKo} — ${iv.why}"
                            })
                    }
                    1 -> {
                        val sums = synchronized(g.slmSummaries) { g.slmSummaries.toList() }
                        showHistoryText("📝 요약 이력 (${sums.size}건)",
                            if (sums.isEmpty()) "아직 요약이 없어요. (세션 중 1분마다 갱신)"
                            else sums.joinToString("\n\n") { (ms, t) -> "🕘 [${mmss(ms)}]\n$t" })
                    }
                    2 -> {
                        val utts = synchronized(g.utterances) { g.utterances.toList() }
                        showHistoryText("💬 대화 이력 (최근 ${utts.size}건)",
                            if (utts.isEmpty()) "아직 기록된 발화가 없어요."
                            else utts.joinToString("\n") { "[${mmss(it.startMs)}] ${it.speaker}: ${it.text}" })
                    }
                    3 -> {
                        val studs = synchronized(g.finalStudents) { g.finalStudents.toList() }
                        showHistoryText("🏁 최종 요약",
                            if (g.finalSummary.isBlank()) "아직 모둠활동이 끝나지 않았어요. (학생 🏁 버튼 시 수신)"
                            else "[${mmss(g.finalSummaryMs)} 종료]\n\n${g.finalSummary}" +
                                // 학생별 한줄 요약 (2026-09-07 — 생기부 참고용)
                                (if (studs.isEmpty()) "" else "\n\n👤 학생별 한줄 요약\n" +
                                    studs.joinToString("\n") { "• ${it.first}: ${it.second}" }))
                    }
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showHistoryText(title: String, body: String) {
        val tv = TextView(this).apply {
            text = body
            textSize = 15f
            setTextColor(Color.parseColor("#33475B"))
            setTextIsSelectable(true)
            setPadding(48, 24, 48, 24)
        }
        val sv = android.widget.ScrollView(this).apply { addView(tv) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("닫기", null)
            .show()
        sv.post { sv.fullScroll(View.FOCUS_DOWN) }   // 최신 항목(아래)으로 스크롤
    }

    // ── 🎛 모둠별 AI 기능 개별 on/off (2026-09-04) ──
    // 버튼을 누르면 개입 기능 목록이 떠서 끄고 싶은 것만 개별 off — 해당 모둠에만 cfg 전송.
    // 메인 화면 🎛(전역)와 별개: 전역 저장·전송 시 전 모둠이 전역 상태로 덮이는 점 유의.

    private val groupFuncKeys = listOf(
        "silence_mgmt" to "침묵관리", "gini_dominance" to "발언독점", "neglect" to "소외구성원",
        "topic_focus" to "주제관리", "question_prompt" to "질문유도", "overlap" to "중첩발화",
        "profanity" to "비속어감지", "encourage" to "격려",
    )

    private fun showGroupFuncToggles() {
        val g = synchronized(GroupStore) { GroupStore.groups[groupId] }
        val prefs = getSharedPreferences("class_settings", MODE_PRIVATE)
        // 현재 상태: 모둠별 설정이 있으면 그것, 없으면 전역(fn_*) 상태에서 출발
        val disabledNow = g?.groupDisabledFuncs
            ?: groupFuncKeys.map { it.first }.filter { !prefs.getBoolean("fn_$it", true) }.toSet()
        val d = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), (8 * d).toInt())
        }
        panel.addView(TextView(this).apply {
            text = "$groupId 모둠에만 적용됩니다. 끈 기능은 감지·개입이 모두 멈춰요."
            textSize = 13f
            setTextColor(colGray)
            setPadding(0, 0, 0, (8 * d).toInt())
        })
        // 🔊 TTS 개입 음성 (2026-09-07 사용자) — 기능 감지는 두되 학생 태블릿 음성만 끄고 싶을 때
        val swTts = android.widget.Switch(this).apply {
            text = "🔊 AI 개입 음성(TTS)"
            setTypeface(null, android.graphics.Typeface.BOLD)
            isChecked = g?.groupTtsEnabled ?: prefs.getBoolean("ttsEnabled", true)
            setPadding(0, (4 * d).toInt(), 0, (10 * d).toInt())
            panel.addView(this)
        }
        val switches = groupFuncKeys.associate { (key, label) ->
            key to android.widget.Switch(this).apply {
                text = label
                isChecked = key !in disabledNow
                setPadding(0, (6 * d).toInt(), 0, 0)
                panel.addView(this)
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🎛 $groupId AI 개입 켜기/끄기")
            .setView(android.widget.ScrollView(this).apply { addView(panel) })
            .setNegativeButton("취소", null)
            .setPositiveButton("적용·전송") { _, _ ->
                val disabled = groupFuncKeys.map { it.first }.filter { !switches.getValue(it).isChecked }
                synchronized(GroupStore) {
                    GroupStore.groups[groupId]?.groupDisabledFuncs = disabled.toSet()
                    GroupStore.groups[groupId]?.groupTtsEnabled = swTts.isChecked
                }
                val cfg = org.json.JSONObject().put("t", "cfg")
                    .put("disabledFuncs", org.json.JSONArray(disabled))
                    .put("ttsEnabled", swTts.isChecked)
                val sent = MainActivity.groupConfigSender?.invoke(groupId, cfg.toString()) ?: 0
                android.widget.Toast.makeText(
                    this,
                    if (sent > 0) "$groupId 기능 설정 전송 — ${sent}대 (끔: ${if (disabled.isEmpty()) "없음" else disabled.size}개)"
                    else "해당 모둠 학생 태블릿이 연결되어 있지 않아요",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }.show()
    }

    override fun onResume() {
        super.onResume()
        GroupStore.onChanged = { scheduleRender() }
        lastRenderAt = android.os.SystemClock.uptimeMillis()
        // 진입 첫 프레임은 가벼운 패널만 그려 즉시 표시하고, 무거운 패널(뷰 재빌드·워드클라우드·
        // 개입효과 계산)은 첫 프레임 뒤로 미룸 — T870에서 '터치해도 안 열림' 체감 제거
        lastHeavyAt = android.os.SystemClock.uptimeMillis()   // 첫 render에서 heavy 건너뜀
        render()
        uiHandler.post { lastHeavyAt = 0L; render() }          // 다음 프레임에 heavy 포함 전체 렌더
    }

    override fun onPause() {
        super.onPause()
        if (!isChangingConfigurations) GroupStore.onChanged = null
        uiHandler.removeCallbacksAndMessages(null)
        renderScheduled = false
    }

    private fun mmss(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    private fun render() {
        val g = synchronized(GroupStore) { GroupStore.groups[groupId] } ?: return
        // 가벼운 것(헤더·게이지·카운트)은 매번, 무거운 것(발화바·워드클라우드·개입·STT로그)은 4초당 1번
        val nowUp = android.os.SystemClock.uptimeMillis()
        val heavy = nowUp - lastHeavyAt >= heavyIntervalMs
        if (heavy) lastHeavyAt = nowUp

        findViewById<TextView>(R.id.tvDetailTitle).text = "◀ ${g.groupId} 모둠 상세"
        findViewById<TextView>(R.id.tvDetailStage).text = g.stage
        findViewById<TextView>(R.id.tvDetailTime).text = mmss(g.elapsedMs)
        findViewById<TextView>(R.id.tvStageTiming).text = mmss(g.remainMs.coerceAtLeast(0L))
        findViewById<TextView>(R.id.tvDetailStatus).apply {
            when {
                g.overall >= 2 -> { text = "개입필요"; setTextColor(colRed) }
                g.overall == 1 -> { text = "주의"; setTextColor(colYellow) }
                else -> { text = "안정"; setTextColor(colGreen) }
            }
        }
        findViewById<TextView>(R.id.tvDetailAiCnt).text = "${g.aiInterventions}회"

        // 발화 비율 데이터: 최근 창(snapTalkMs = 독점개입 창) ↔ 누적 전체(talkMs) 토글 (2026-08-26 사용자).
        // 게이지(참여균형지수)는 엔진 롤링 gini(창 기준)라 토글 무관 — 도넛/비율 데이터만 바뀜.
        val winSec = getSharedPreferences("class_settings", MODE_PRIVATE).getInt("giniWinSec", 120)
        val snapWin = g.snapTalkMs
        val useWindow = talkWindowMode && !snapWin.isNullOrEmpty()
        val talkSnapshot = if (useWindow) LinkedHashMap(snapWin!!)
                           else synchronized(g.talkMs) { LinkedHashMap(g.talkMs) }   // bg 수신 스레드 동시접근 보호
        val total = talkSnapshot.values.sum().coerceAtLeast(1L)
        val entries = talkSnapshot.entries.sortedByDescending { it.value }
        val shares = entries.map { it.value.toDouble() / total }
        findViewById<TextView>(R.id.btnTalkMode).text = if (useWindow) "📊 최근 ${winSec}초" else "📊 누적 전체"
        // 참여 균형지수 = 100 - 엔진 발언독점 지니(롤링윈도우) → 개입 근거와 완전 일치.
        // gini 미수신(-1)이면 누적 발화분포로 폴백. 색은 발언독점 레벨(gini_dominance)로 연동.
        val domLevel = g.levels["gini_dominance"] ?: 0
        val balance = if (g.giniValue >= 0f) ((1f - g.giniValue) * 100).toInt().coerceIn(0, 100)
            else if (shares.isEmpty()) 100 else ((1.0 - normalizedGini(shares)) * 100).toInt().coerceIn(0, 100)
        val balColor = if (domLevel >= 2) colRed else if (domLevel == 1) colYellow else colGreen
        findViewById<SemiCircleGaugeView>(R.id.gaugeBalance).setGauge(balance, "참여 균형지수", balColor)

        // 구성원별 발언 비율 도넛 2×2 — roster 순서 고정으로 주제 카드와 구성원 위치·색 일치 (뷰 재빌드 → heavy에서만)
        if (heavy) {
            findViewById<TextView>(R.id.tvSpeakerShareLabel).text =
                if (useWindow) "구성원별 발언 비율 (최근 ${winSec}초)" else "구성원별 발언 비율 (누적)"
            val names = g.roster.ifEmpty { entries.map { it.key } }
            fillDonutGrid(
                findViewById(R.id.gridSpeakers),
                names.mapIndexed { i, name ->
                    val pct = ((talkSnapshot[name] ?: 0L) * 100 / total).toInt()
                    Triple(name, pct, speakerColors[i % speakerColors.size])
                },
            )
        }

        // 주제 적합성 — 데이터 부족(topicRatio<0)이면 0으로 튀지 않게 마지막 유효값 유지
        if (g.topicRatio >= 0f) lastTopicScore = (g.topicRatio * 100).toInt()
        val topicScore = lastTopicScore   // -1 = 아직 유효 데이터 없음
        val topicColor = when {
            topicScore < 0 -> colGray
            (g.levels["topic_focus"] ?: 0) >= 2 -> colRed
            (g.levels["topic_focus"] ?: 0) == 1 -> colYellow
            else -> colGreen
        }
        findViewById<SemiCircleGaugeView>(R.id.gaugeTopic)
            .setGauge(topicScore.coerceAtLeast(0), "주제 적합도", topicColor)
        findViewById<TextView>(R.id.tvTopicDrift).apply {
            val level = g.levels["topic_focus"] ?: 0
            // ❓ 심의 중 (2026-09-05): 임베딩 이탈 → 학생기 sLM 판사가 기각해야 🟡. 심의 동안 ❓ 표시.
            // (구 그레이존 '?'(8/25 폐기 — 화제어 무겹침 상시등)와 다름 — 이건 판사 대기 상태 20~45s 한정)
            when {
                level > 0 -> { text = "🎯 주제이탈"; setTextColor(if (level >= 2) colRed else colYellow) }
                g.topicJudging -> { text = "❓ AI 판정 중"; setTextColor(colBlue) }
                else -> { text = "✓ 주제 유지"; setTextColor(colGreen) }
            }
        }
        findViewById<TextView>(R.id.tvSilenceAlerts).text = "${g.silenceAlerts}회"
        findViewById<TextView>(R.id.tvSilenceNow).text = "현재 ${g.silenceSec.toInt()}초"
        findViewById<TextView>(R.id.tvOverlapCnt).text = "${g.overlapCount}회"

        // 발화 활성화 비율 도넛 — 발화 구간 병합 합 / 전체 경과 (침묵의 반대 지표). 침묵 감지 오른쪽에 표시.
        val actUtts = synchronized(g.utterances) { g.utterances.toList() }
        val elapsed = g.elapsedMs.coerceAtLeast(1L)
        val talkSum = mergeIntervals(actUtts.map { it.startMs to it.endMs }).sumOf { (it.second - it.first).coerceAtLeast(0L) }
        val activeRatio = (talkSum * 100 / elapsed).toInt().coerceIn(0, 100)
        // 색: 침묵감지 임계(silence_mgmt 레벨) + 발화 활성화 비율 기준 — 낮으면 빨강, 경고는 노랑
        val silLevel = g.levels["silence_mgmt"] ?: 0
        val actColor = when {
            silLevel >= 2 || activeRatio < 30 -> colRed
            silLevel == 1 || activeRatio < 50 -> colYellow
            else -> colGreen
        }
        findViewById<DonutChartView>(R.id.donutActivity).setDonut(activeRatio, "$activeRatio%", "발화 활성화", actColor)

        // ↓ 무거운 패널들(뷰 재빌드·워드클라우드·개입효과·STT로그) — 4초당 1번만
        if (heavy) {
        // AI 개입 이력 (최근 12)
        val ivPanel = findViewById<LinearLayout>(R.id.panelInterventions)
        ivPanel.removeAllViews()
        val ivs = synchronized(g.interventions) { g.interventions.takeLast(12).reversed() }
        if (ivs.isEmpty()) ivPanel.addView(dimText("아직 개입 없음", 15f))
        for (iv in ivs) {
            // 욕설감지는 신호등(빨강/노랑)과 구분되는 보라 뱃지 — 눈에 띄되 개입 색과 혼동 없게
            val profanity = iv.funcKo == "욕설감지"
            val badge = when {
                profanity -> "🟣"
                iv.level == "RED" -> "🔴"
                else -> "🟡"
            }
            val ivColor = if (profanity) colPurple else if (iv.level == "RED") colRed else colYellow
            val fnLabel = if (profanity) "비속어감지" else iv.funcKo   // 학생앱은 '욕설감지'로 보냄 — 교사 표기 통일
            ivPanel.addView(TextView(this).apply {
                text = "[${mmss(iv.ms)}] $badge $fnLabel"
                textSize = 15f
                setTextColor(ivColor)
                setPadding(0, 4, 0, 0)
            })
            // 사유는 다음 줄에 작은 글자로 — 한 줄에 들어오게 (넘치면 말줄임)
            if (iv.why.isNotBlank()) ivPanel.addView(TextView(this).apply {
                text = iv.why
                textSize = 12f
                setTextColor(ivColor)
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(56, 0, 0, 0)
            })
        }

        // 대화 키워드 워드클라우드 — sLM 화제어 필터가 있으면 그 단어만, 없으면 로컬 불용어 방식 폴백.
        // 필터 = 최근 3분 내 수신 화제어의 합집합 (2026-08-17: 창당 1~2단어로 바뀌어 마지막 수신분만
        // 쓰면 클라우드가 1~2단어로 쪼그라듦 — 3분 누적이 필터 어휘를 복원, 낡은 필터 잔존도 방지)
        val allUtts = synchronized(g.utterances) { g.utterances.toList() }
        val localKw = topKeywords(allUtts.takeLast(180))
        val cloudFilter = synchronized(g.slmClouds) {
            g.slmClouds.filter { g.elapsedMs - it.first <= 180_000L }.flatMap { it.second }.distinct()
        }
        val filtered = if (cloudFilter.isEmpty()) localKw else {
            val fset = cloudFilter.map { it.lowercase().replace(" ", "") }.toSet()
            val inter = localKw.filter { (w, _) -> w.lowercase().replace(" ", "") in fset }
            // 교집합이 빈약하면(토크나이즈 차이) sLM 목록 자체를 균등 가중으로 사용
            val base = if (inter.size >= 3) inter else cloudFilter.map { it to 2 }
            // 창당 화제어가 1~2단어라 sLM분만으로는 클라우드가 빈약 → 로컬 빈도(가중 1)로 7개까지 채움.
            // sLM분은 빈도 가중이 커서 크게, 채움분은 작게 렌더됨 (2026-08-17 개수 축소 보완)
            val bset = base.map { (w, _) -> w.lowercase().replace(" ", "") }.toSet()
            base + localKw.filter { (w, _) -> w.lowercase().replace(" ", "") !in bset }
                .take((7 - base.size).coerceAtLeast(0)).map { (w, _) -> w to 1 }
        }
        findViewById<WordCloudView>(R.id.wordCloud).setWords(filtered)

        // 구성원별 주제 적합 발화비율 도넛 2×2 — 학생 앱이 hello로 보낸 교사 등록 키워드를 기준으로 계산.
        val topicKeywords = g.topicKeywords.ifEmpty { topicTokens(g.topic) }
        val topicNames = g.roster.ifEmpty { allUtts.map { it.speaker }.distinct() }
        fillDonutGrid(
            findViewById(R.id.gridTopicSpeakers),
            topicNames.mapIndexed { i, name ->
                val ratio = topicFitRatio(allUtts.filter { it.speaker == name }, topicKeywords)
                Triple(name, ratio, speakerColors[i % speakerColors.size])
            },
        )

        // AI 개입 효과 — 🔴 개입 전후 60초 비교, 좋아진 지표만
        val fxPanel = findViewById<LinearLayout>(R.id.panelIvEffects)
        fxPanel.removeAllViews()
        val effects = g.interventionEffects().takeLast(8).reversed()
        if (effects.isEmpty()) fxPanel.addView(dimText("🔴 개입 발생 시 전후 변화를 집계합니다", 15f))
        for (fx in effects) {
            val head = "[${mmss(fx.iv.ms)}] ${fx.iv.funcKo}"
            val (body, color) = when {
                fx.pending -> "효과 집계 중…" to colGray
                fx.gains.isEmpty() -> "뚜렷한 변화 없음" to colGray
                else -> fx.gains.joinToString(" · ") to colGreen
            }
            fxPanel.addView(TextView(this).apply {
                text = "$head → $body"
                textSize = 15f
                setTextColor(color)
                setPadding(0, 4, 0, 0)
            })
        }

        // sLM 최근 3분 요약 (STT 오른쪽 패널) — 구버전 학생앱이면 기본 문구 유지
        // 추천 키워드 패널은 제거 (2026-08-17 사용자) — rec 수신·slmRecs 누적·approveRecommend는 보존(재도입 대비)
        // 2026-08-27: 요약 본문 중 교사 등록 키워드·연관어와 겹치는 단어를 파랑·볼드로 하이라이트
        // 🏁 모둠활동끝 최종요약이 수신되면 최근 요약 대신 표시 (2026-09-04 t:"fin" 수신부)
        findViewById<TextView>(R.id.tvSlmSummary).text = when {
            g.finalSummary.isNotBlank() ->
                android.text.SpannableStringBuilder("🏁 [${mmss(g.finalSummaryMs)} 활동 종료] ")
                    .append(highlightKeywords(g.finalSummary, g.topicKeywords + GroupStore.relatedKeywords))
            g.slmSummary.isBlank() ->
                if (g.lastSeenAt == 0L) "저장된 요약이 없습니다." else "요약 수집 중…"
            else -> android.text.SpannableStringBuilder("[${mmss(g.slmSummaryMs)} 기준] ")
                .append(highlightKeywords(g.slmSummary, g.topicKeywords + GroupStore.relatedKeywords))
        }

        // STT 대화 로그 (최근 14)
        val logPanel = findViewById<LinearLayout>(R.id.panelSttLog)
        logPanel.removeAllViews()
        val utts = synchronized(g.utterances) { g.utterances.takeLast(14).reversed() }
        if (utts.isEmpty()) logPanel.addView(dimText("발화 대기 중..."))
        for (u in utts) {
            val ci = g.roster.indexOf(u.speaker).let { if (it < 0) 4 else it }
            logPanel.addView(TextView(this).apply {
                text = "[${mmss(u.startMs)}] ${u.speaker}: ${u.text}"
                textSize = 13f
                setTextColor(speakerColors[ci % speakerColors.size])
                setPadding(0, 4, 0, 0)
            })
        }
        }   // if (heavy)
    }

    /** 구성원별 도넛 2×2 채움 — (이름, %, 색) 목록을 2개씩 행으로 배치, 컨테이너 높이를 weight로 꽉 채움. 홀수면 빈 칸으로 정렬 유지 */
    private fun fillDonutGrid(container: LinearLayout, items: List<Triple<String, Int, Int>>) {
        container.removeAllViews()
        if (items.isEmpty()) {
            container.addView(dimText("구성원 대기 중..."))
            return
        }
        // 인원 적응 (2026-09-07 사용자: 학생 수 확장 대비): 4인까지 2열(2×2), 5인+는 3열 —
        // weight 균등분할이라 행이 늘면 도넛이 자동 축소돼 6~9인 로스터도 수납
        val cols = if (items.size <= 4) 2 else 3
        items.chunked(cols).forEach { rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            rowItems.forEach { (name, pct, color) ->
                row.addView(DonutChartView(this).apply {
                    setDonut(pct, "$pct%", name, color, nameEmphasis = true)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                })
            }
            repeat(cols - rowItems.size) {
                row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f) })
            }
            container.addView(row)
        }
    }

    /** 추천 키워드 교사 승인 — 연관어(prefs)에 추가 + cfg로 전 학생 전파 ([[slm-topic-design-final]] §3: 자동 추가 금지, 수동 승인만) */
    private fun approveRecommend(word: String) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("연관어로 등록")
            .setMessage("'$word'를 연관어에 추가하고 학생 태블릿에 전파할까요?\n(주제 판정에 0.5 가중으로 반영됩니다)")
            .setNegativeButton("취소", null)
            .setPositiveButton("등록") { _, _ ->
                val prefs = getSharedPreferences("class_settings", MODE_PRIVATE)
                val cur = (prefs.getString("relatedKeywords", "") ?: "")
                    .split(Regex("[,\n]+")).map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                if (word !in cur) cur.add(word)
                prefs.edit().putString("relatedKeywords", cur.joinToString(", ")).apply()
                GroupStore.relatedKeywords = cur.toList()
                val cfg = org.json.JSONObject().put("t", "cfg")
                    .put("relatedKeywords", org.json.JSONArray(cur))
                val sent = MainActivity.configSender?.invoke(cfg.toString()) ?: 0
                android.widget.Toast.makeText(
                    this,
                    if (sent > 0) "'$word' 등록 — 학생 ${sent}대에 전파됨" else "'$word' 등록됨 (학생 연결 시 자동 적용)",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }.show()
    }

    private fun dimText(s: String, size: Float = 13f) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(colGray)
    }

    /** 겹치는/이어지는 발화 구간을 병합 → 합계로 실제 발화시간(중복 제거) 산출 */
    private fun mergeIntervals(intervals: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        if (intervals.isEmpty()) return emptyList()
        val sorted = intervals.filter { it.second > it.first }.sortedBy { it.first }
        val out = ArrayList<Pair<Long, Long>>()
        for (iv in sorted) {
            val last = out.lastOrNull()
            if (last != null && iv.first <= last.second) {
                out[out.size - 1] = last.first to maxOf(last.second, iv.second)
            } else out.add(iv)
        }
        return out
    }

    private fun normalizedGini(values: List<Double>): Double {
        if (values.size < 2 || values.sum() <= 0.0) return 0.0
        val sorted = values.sorted()
        val n = sorted.size
        var weighted = 0.0
        sorted.forEachIndexed { index, value -> weighted += (index + 1) * value }
        val raw = 2.0 * weighted / (n * sorted.sum()) - (n + 1.0) / n
        return (raw / (1.0 - 1.0 / n)).coerceIn(0.0, 1.0)
    }

    // ── 키워드 추출 (Mecab 없이 경량 처리: 조사 제거 + 불용어 필터) ──
    // 워드클라우드 불용어 — 대명사·지시어·접속어·조사성 어절·추임새 제외해 의미어(명사류)만 남김.
    // 파일럿 피드백(2026-08-05) 반영. 편집 쉽게 상수 리스트 유지 (1글자 어절은 길이 필터로 별도 제외).
    private val stopwords = setOf(
        // 접속어·담화표지
        "그래서", "그리고", "그런데", "근데", "그러면", "그럼", "그러니까", "그니까", "왜냐하면",
        "그렇지", "그렇게", "이렇게", "어떻게", "그때", "아까", "이제", "지금", "일단", "먼저", "다음",
        // 지시어·대명사
        "이거", "그거", "저거", "이게", "그게", "저게", "이건", "그건", "저건", "건데",
        "여기", "저기", "거기", "우리", "우리가", "뭔가", "하나", "한번",
        // 부사·강조·추임새
        "그냥", "약간", "조금", "진짜", "정말", "너무", "다시", "되게", "매우", "아주",
        // 서술·연결 어절
        "같아", "같은", "있어", "없어", "거야", "하면", "해서", "하고", "하는", "있는", "아니", "맞아",
        // 대답·감탄 (2글자 이상만 의미 있음 — '응','네','뭐','좀' 등 1글자는 길이 필터가 제외)
        "아니야", "맞아요", "그래요", "네네",
        // 반응어 (S9FE 데모 실측 2026-08-06: 워드클라우드에 '어때·좋아·했는지' 잔존)
        "어때", "좋아", "좋아요", "했는지", "그래", "알겠어", "맞다", "봤어", "볼까", "할까", "그치",
    )
    private val josa = listOf(
        "까지", "부터", "에서", "으로", "이랑", "한테", "처럼", "보다", "마다",
        "은", "는", "이", "가", "을", "를", "에", "의", "도", "로", "와", "과", "랑", "만", "요"
    )

    /**
     * 요약 본문에서 교사 등록 키워드·연관어와 겹치는 구간을 파랑·볼드로 칠한 Spannable 반환 (2026-08-27).
     * 부분일치(substring) — "규칙을"·"저작권은" 처럼 조사 붙은 형태도 어간을 하이라이트.
     * 긴 키워드 우선 적용(겹칠 때 더 긴 매치 유지), 대소문자 무시("AI"↔"ai"), 2글자 미만은 오탐 많아 제외.
     */
    private fun highlightKeywords(text: String, keywords: List<String>): CharSequence {
        if (text.isEmpty() || keywords.isEmpty()) return text
        val kws = keywords.map { it.trim() }.filter { it.length >= 2 }
            .distinctBy { it.lowercase().replace(" ", "") }
            .sortedByDescending { it.length }
        if (kws.isEmpty()) return text
        val sp = android.text.SpannableString(text)
        val lower = text.lowercase()
        for (kw in kws) {
            val k = kw.lowercase()
            var from = 0
            while (true) {
                val idx = lower.indexOf(k, from)
                if (idx < 0) break
                val end = idx + kw.length
                sp.setSpan(android.text.style.ForegroundColorSpan(colBlue), idx, end,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sp.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), idx, end,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                from = end
            }
        }
        return sp
    }

    private fun topicTokens(topic: String): List<String> = topic
        .split(tokenSplit)
        .map { it.trim().lowercase() }
        .filter { it.length >= 2 && it !in stopwords }
        .distinct()

    private fun topicFitRatio(utts: List<GroupStore.UttRec>, keywords: List<String>): Int {
        if (utts.isEmpty() || keywords.isEmpty()) return 0
        val keys = keywords.map { it.lowercase().replace(" ", "") }.filter { it.isNotBlank() }
        val eligible = utts.filter { it.text.count { ch -> ch.isLetterOrDigit() } >= 4 }
        if (eligible.isEmpty()) return 0
        val matched = eligible.count { utterance ->
            val text = utterance.text.lowercase().replace(" ", "")
            keys.any { key -> key in text || (key.length >= 2 && text.contains(key)) }
        }
        return (matched * 100 / eligible.size).coerceIn(0, 100)
    }

    private fun topKeywords(utts: List<GroupStore.UttRec>, n: Int = 10): List<Pair<String, Int>> {
        val cnt = HashMap<String, Int>()
        for (u in utts) {
            for (raw in u.text.split(tokenSplit)) {
                var w = raw
                if (w.length >= 3) {
                    for (j in josa) if (w.endsWith(j) && w.length - j.length >= 2) {
                        w = w.dropLast(j.length); break
                    }
                }
                if (w.length < 2 || w in stopwords) continue
                cnt[w] = (cnt[w] ?: 0) + 1
            }
        }
        return cnt.entries.sortedByDescending { it.value }.take(n).map { it.key to it.value }
    }
}
