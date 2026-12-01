package com.example.ondeviceai_v5

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * 학생용 대시보드 (시안 대시보드_학생용.png 기반) — 출력단 ④의 학생 화면 선행 구현.
 * MainActivity에서 세션을 돌린 상태로 이 화면을 띄워 모둠 태블릿처럼 사용.
 *
 * 최소 개입 원칙: 🔴 RED·격려만 말풍선/TTS로 학생에게 노출. 🟡 YELLOW는 학생 화면에
 * 어떤 경고도 띄우지 않음(교사 대시보드 몫 — 미구현, 로그만 남음).
 */
class StudentDashboardActivity : AppCompatActivity(), RuleEngine.Listener {

    private lateinit var tvDashTopic: TextView
    private lateinit var tvAiMessage: TextView
    private lateinit var circularTimer: CircularTimerView
    private lateinit var tvStageName: TextView
    private lateinit var tvTotalElapsed: TextView
    private lateinit var tvTeamState: TextView
    private lateinit var tvTeamStateIcon: TextView
    private lateinit var tvTopicFit: TextView
    private lateinit var tvTopicFitIcon: TextView
    private lateinit var stageDots: List<TextView>
    private lateinit var cardAi: android.widget.LinearLayout
    private lateinit var ivRobot: android.widget.ImageView
    private lateinit var btnNextStage: Button
    // 🎤 목소리 확인 패널은 제거 (2026-09-27 사용자) — 음성확인은 메인화면 🎤 확인 버튼으로만
    private var simulateUntil = 0L   // 개입 재현(로봇 빨강) 유지 시각 — 이 동안 실시간 스냅샷이 덮어쓰지 않게
    private var encourageUntil = 0L  // 격려 표시 중엔 스냅샷이 화면을 빨강으로 못 덮게
    // 💚 말풍선에 떠 있는 메시지가 격려/안내 계열이면 true — RED 지속 중이어도 AI 도움말 카드를
    // 빨갛게 물들이지 않음 (2026-09-07 사용자: 격려하는데 빨간 화면이 뜸 — 12s 창 만료 후 재빨강 문제)
    @Volatile private var lastMsgIsEncourage = true
    // 주제 적합도 단계별 회복(히스테리시스): 악화는 즉시, 회복은 한 단계씩 → 낮음→보통→높음 (경고 단계를 건너뛰지 않게)
    private var displayedTopicLevel = 0
    private var lastTopicStepMs = 0L
    private val topicStepDwellMs = 2500L

    // 예시 화면(세션 시작 전) 단계 미리보기 진행 상태 (2026-09-27 사용자) — 표시만 진행, 끝에서 멈춤.
    // 실제 세션/데이터엔 영향 없음(engine==null일 때만 동작). onResume 진입 시 0으로 리셋.
    private var demoStageIndex = 0
    private var demoFinished = false

    // 색: 시안 팔레트 근사
    private val colGreen = Color.parseColor("#2E7D32")
    private val colOrange = Color.parseColor("#E09112")
    private val colRed = Color.parseColor("#C62828")
    private val colBlue = Color.parseColor("#1E88E5")
    private val colTeal = Color.parseColor("#2AB8A6")
    private val colGray = Color.parseColor("#9E9E9E")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterImmersiveMode()
        setContentView(R.layout.activity_student_dashboard)

        tvDashTopic = findViewById(R.id.tvDashTopic)
        tvAiMessage = findViewById(R.id.tvAiMessage)
        circularTimer = findViewById(R.id.circularTimer)
        tvStageName = findViewById(R.id.tvStageName)
        tvTotalElapsed = findViewById(R.id.tvTotalElapsed)
        tvTeamState = findViewById(R.id.tvTeamState)
        tvTeamStateIcon = findViewById(R.id.tvTeamStateIcon)
        tvTopicFit = findViewById(R.id.tvTopicFit)
        tvTopicFitIcon = findViewById(R.id.tvTopicFitIcon)
        stageDots = listOf(
            findViewById(R.id.tvStage0), findViewById(R.id.tvStage1),
            findViewById(R.id.tvStage2), findViewById(R.id.tvStage3),
        )
        cardAi = findViewById(R.id.cardAi)
        ivRobot = findViewById(R.id.ivRobot)

        // 다음 단계 ▶ / 🏁 모둠활동 끝 (2026-09-03: 마지막 단계에선 종료 버튼으로 전환)
        btnNextStage = findViewById(R.id.btnNextStage)
        btnNextStage.setOnClickListener {
            val lastIdx = RuleEngineHolder.currentStageNames.size - 1
            if (RuleEngineHolder.engine != null) {
                // 세션 중: 실제 단계 진행 / 마지막 단계면 모둠활동 끝
                if (lastStageIndex >= lastIdx) confirmFinishActivity()
                else RuleEngineHolder.engine?.advanceStage()
            } else {
                // 예시 화면(세션 전, 2026-09-27): 단계 표시만 진행, 마지막에서 멈춤 (리셋 없음)
                if (demoFinished) return@setOnClickListener
                if (demoStageIndex >= lastIdx) demoFinished = true else demoStageIndex++
                renderIdle()
            }
        }

        // 🎛 AI 기능 토글·🕘 이력 3종은 교사 대시보드로 이관 (2026-09-04) — 9/4 실험에서
        // 학생이 세션 중 AI를 임의로 꺼 개입 이력이 유실됨. 제어·열람은 교사 대시보드에서.

        // ❓ 단계 안내 (2026-08-25) — 현재 단계에서 뭘 해야 하는지 팝업 (TTS 없음, 안내 문구 공유)
        findViewById<Button>(R.id.btnStageGuide).setOnClickListener {
            // 세션 중이면 실제 단계(lastStageIndex), 예시 화면이면 미리보기 단계(demoStageIndex)
            val idx = if (RuleEngineHolder.engine == null) demoStageIndex else lastStageIndex
            val name = RuleEngineHolder.currentStageNames.getOrNull(idx) ?: "토론"
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("❓ 지금은 '$name' 단계")
                .setMessage(RuleEngineHolder.stageGuide(name))
                .setPositiveButton("알겠어요", null)
                .show()
        }
        // 주제 텍스트 탭 → 교사가 토론 주제 문구 직접 입력
        tvDashTopic.setOnClickListener { promptTopicTitle() }
        // 로봇 탭 개입 재현은 제거함 — 수업 중 학생이 재미로 반복 탭하는 문제 (2026-08-28)
    }

    // 교사 대시보드 토글 반영 — 팀 상태·주제 적합도 표시 켜고 끔 (2026-08-05 교수님 피드백)
    private fun applyDisplayToggles() {
        findViewById<android.view.View>(R.id.rowTeamState).visibility =
            if (RuleEngineHolder.studentShowTeamState) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<android.view.View>(R.id.rowTopicFit).visibility =
            if (RuleEngineHolder.studentShowTopicFit) android.view.View.VISIBLE else android.view.View.GONE
    }

    // 🎤 음질(SNR) 표시는 제거 (2026-09-04 사용자) — audioSnrDb 측정 자체는 MainActivity에 유지

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        RuleEngineHolder.uiListener = this
        // 교사 cfg 도착 시 주제/단계 표시 갱신
        RuleEngineHolder.onConfigApplied = {
            runOnUiThread {
                renderTopicTitle()
                applyDisplayToggles()
                if (RuleEngineHolder.engine == null) renderIdle()
            }
        }
        applyDisplayToggles()
        demoStageIndex = 0; demoFinished = false   // 예시 미리보기 진행 초기화 (화면 재진입마다)
        renderIdle()
        // ✅ 준비 체크 ③ 학생 화면 진입 보고 — 음성확인 패널은 제거됨(메인화면 🎤 버튼으로만)
        RuleEngineHolder.setInDashboard(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveMode() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onPause() {
        super.onPause()
        if (RuleEngineHolder.uiListener === this) RuleEngineHolder.uiListener = null
        RuleEngineHolder.onConfigApplied = null
        RuleEngineHolder.setInDashboard(false)   // ✅ 준비 체크 ③ 화면 이탈 보고
    }

    /** 🏁 모둠활동 끝 확인 (2026-09-03) — 마지막 단계에서만 진입 */
    private fun confirmFinishActivity() {
        if (RuleEngineHolder.groupActivityFinished) return
        AlertDialog.Builder(this)
            .setTitle("🏁 모둠활동 끝")
            .setMessage("모둠활동을 마칠까요?\n전체 토론 요약이 선생님 대시보드로 전송됩니다.")
            .setPositiveButton("끝내기") { _, _ ->
                RuleEngineHolder.finishGroupActivity()
                tvAiMessage.text = RuleEngineHolder.lastAiMessage
                btnNextStage.isEnabled = false
                btnNextStage.text = "활동 종료됨"
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun promptTopicTitle() {
        val input = EditText(this).apply {
            hint = "토론 주제 (예: AI 윤리, 우리 반 규칙 만들기)"
            setText(RuleEngineHolder.topicTitle)
        }
        AlertDialog.Builder(this)
            .setTitle("토론 주제 입력")
            .setView(input)
            .setPositiveButton("확인") { _, _ ->
                RuleEngineHolder.topicTitle = input.text.toString().trim()
                TeacherLink.sendHello(
                    RuleEngineHolder.currentRoster(),
                    RuleEngineHolder.topicTitle.ifBlank { KeywordFixer.keywords().joinToString(" · ") },
                )
                renderTopicTitle()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun renderTopicTitle() {
        val t = RuleEngineHolder.topicTitle
        tvDashTopic.text = when {
            t.isNotBlank() -> t
            KeywordFixer.keywords().isNotEmpty() -> KeywordFixer.keywords().joinToString(" · ")
            else -> "주제 키워드를 등록해 주세요"
        }
    }

    /** 엔진 미가동/스냅샷 도착 전 초기 화면 */
    private fun renderIdle() {
        renderTopicTitle()
        tvAiMessage.text = RuleEngineHolder.lastAiMessage
        ivRobot.setImageResource(R.drawable.robot_green)
        if (RuleEngineHolder.engine == null) {
            // 실제 세션의 첫 Snapshot이 도착하면 아래 예시 값은 즉시 실데이터로 교체된다.
            val names = RuleEngineHolder.currentStageNames
            val lastIdx = names.size - 1
            circularTimer.setTime(3 * 60_000L + 42_000L, 5 * 60_000L)
            // 예시 단계 미리보기 진행 (2026-09-27 사용자) — 버튼으로 단계 표시만 넘김
            tvStageName.text = if (demoFinished) "예시 미리보기 종료 · 수업을 시작해 주세요"
                else "${names.getOrElse(demoStageIndex) { "" }} · 예시 화면"
            tvTotalElapsed.text = "⏳ 수업 전체 18:42 남음"
            stageDots.forEachIndexed { i, tv ->
                tv.text = "● ${names.getOrElse(i) { "" }}"
                tv.setTextColor(when {
                    demoFinished -> colTeal
                    i < demoStageIndex -> colTeal
                    i == demoStageIndex -> colBlue
                    else -> colGray
                })
            }
            btnNextStage.isEnabled = !demoFinished
            btnNextStage.text = when {
                demoFinished -> "예시 종료됨"
                demoStageIndex >= lastIdx -> "🏁 모둠활동 끝"
                else -> "다음 단계 ▶"
            }
            tvTeamStateIcon.text = "✅"
            tvTeamState.text = "잘 진행 중"
            tvTeamState.setTextColor(colGreen)
            tvTopicFitIcon.text = "▮▮▮"
            tvTopicFitIcon.setTextColor(colGreen)
            tvTopicFit.text = "높음"
            tvTopicFit.setTextColor(colGreen)
        }
    }

    private fun mmss(ms: Long): String = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

    // ── RuleEngine.Listener (tick 스레드에서 호출됨) ──

    @Volatile private var lastStageIndex = 0   // ❓ 단계 안내 팝업용 현재 단계 (스냅샷 동기화)

    override fun onSnapshot(s: RuleEngine.Snapshot) {
        lastStageIndex = s.stageIndex
        runOnUiThread {
            circularTimer.setTime(s.stageRemainMs, s.stageDurationMs)
            tvStageName.text = s.stageName
            // 학생이 수업 전체 남은 시간을 알 수 있게 우측 상단에 표시
            tvTotalElapsed.text = "⏳ 수업 전체 ${mmss(s.totalRemainMs)} 남음"
            stageDots.forEachIndexed { i, tv ->
                tv.text = "● ${RuleEngineHolder.currentStageNames.getOrElse(i) { "" }}"
                tv.setTextColor(when {
                    i < s.stageIndex -> colTeal
                    i == s.stageIndex -> colBlue
                    else -> colGray
                })
            }

            // 🏁 마지막 단계 → '모둠활동 끝' 버튼으로 전환 (2026-09-03)
            val lastIdx = RuleEngineHolder.currentStageNames.size - 1
            if (RuleEngineHolder.groupActivityFinished) {
                btnNextStage.isEnabled = false
                btnNextStage.text = "활동 종료됨"
            } else {
                btnNextStage.isEnabled = true
                btnNextStage.text = if (s.stageIndex >= lastIdx) "🏁 모둠활동 끝" else "다음 단계 ▶"
            }

            // 팀 상태 + 로봇 색: RED에서만 학생에게 표시 변화 (YELLOW는 학생에게 비노출)
            // 개입 재현(simulate)·격려 표시 중에는 실시간 스냅샷이 로봇/상태를 덮어쓰지 않게 건너뜀
            val now = System.currentTimeMillis()
            if (now >= simulateUntil && now >= encourageUntil) {
                // 말풍선은 lastAiMessage 단일 출처로 동기화 — 단계 시작 안내(콜백 없는 발화,
                // 2026-08-24)도 여기서 반영됨. RED·격려 콜백 경로와 동일 텍스트라 덮어쓰기 무해
                tvAiMessage.text = RuleEngineHolder.lastAiMessage
                // 소외구성원은 학생 화면 비노출 (2026-08-24) — 로봇·팀상태 판정에서 제외
                val studentOverall = s.levels.filterKeys { it != "neglect" }.values.maxOrNull() ?: 0
                if (studentOverall >= 2) {
                    if (lastMsgIsEncourage) {
                        // 💚 격려·안내 메시지가 떠 있는 동안엔 팀상태만 빨강, AI 도움말 카드는 초록 유지
                        ivRobot.setImageResource(R.drawable.robot_green)
                        tvAiMessage.setBackgroundResource(R.drawable.bg_bubble)
                        cardAi.setBackgroundResource(R.drawable.bg_card)
                    } else {
                        ivRobot.setImageResource(R.drawable.robot_red)     // 개입 중: 로봇 빨강
                        tvAiMessage.setBackgroundResource(R.drawable.bg_bubble_red)
                        cardAi.setBackgroundResource(R.drawable.bg_card_red)   // 개입 중: AI 도움말 칸 빨간 강조
                    }
                    tvTeamStateIcon.text = "🤖"
                    tvTeamState.text = "AI가 함께하고 있어요"
                    tvTeamState.setTextColor(colRed)
                } else {
                    ivRobot.setImageResource(R.drawable.robot_green)   // 평상시: 로봇 초록
                    tvTeamStateIcon.text = "✅"
                    tvTeamState.text = "잘 진행 중"
                    tvTeamState.setTextColor(colGreen)
                    tvAiMessage.setBackgroundResource(R.drawable.bg_bubble)
                    cardAi.setBackgroundResource(R.drawable.bg_card)
                }
            }

            // 주제 적합도 — 악화(레벨↑)는 즉시, 회복(레벨↓)은 한 단계씩(경고 단계 거쳐 회복)
            val topicTarget = s.levels["topic_focus"] ?: 0
            if (topicTarget >= displayedTopicLevel) {
                displayedTopicLevel = topicTarget
                lastTopicStepMs = now
            } else if (now - lastTopicStepMs >= topicStepDwellMs) {
                displayedTopicLevel -= 1
                lastTopicStepMs = now
            }
            // ❓ 심의 중 병기 (2026-09-15 사용자 지시) — 임베딩 이탈 감지 후 sLM 판사 대기 동안
            // 레벨은 홀드(0)되므로, 적합도 옆에 ❓를 붙여 심의 중임을 학생 화면에도 드러냄
            val judging = if (s.topicPending) " ❓" else ""
            when (displayedTopicLevel) {
                0 -> {
                    tvTopicFitIcon.text = "▮▮▮"; tvTopicFitIcon.setTextColor(colGreen)
                    tvTopicFit.text = "높음$judging"; tvTopicFit.setTextColor(colGreen)
                }
                1 -> {
                    tvTopicFitIcon.text = "▮▮▯"; tvTopicFitIcon.setTextColor(colOrange)
                    tvTopicFit.text = "보통$judging"; tvTopicFit.setTextColor(colOrange)
                }
                else -> {
                    tvTopicFitIcon.text = "▮▯▯"; tvTopicFitIcon.setTextColor(colRed)
                    tvTopicFit.text = "낮음$judging"; tvTopicFit.setTextColor(colRed)
                }
            }
        }
    }

    override fun onIntervention(iv: RuleEngine.Intervention) {
        if (iv.level < 2) return   // YELLOW는 학생 화면 비노출
        if (iv.funcKey == "neglect") return   // 소외구성원은 교사 전용 (2026-08-24 — 낙인 방지)
        lastMsgIsEncourage = false   // RED 멘트가 말풍선을 차지 → 빨간 강조 허용 (2026-09-07)
        runOnUiThread { tvAiMessage.text = RuleEngineHolder.lastAiMessage }
    }

    override fun onEncourage(kind: RuleEngine.EncourageKind) {
        lastMsgIsEncourage = true   // 격려가 말풍선 차지하는 동안 빨간 강조 금지 (2026-09-07)
        runOnUiThread {
            // 격려는 긍정 개입 → 초록 화면·초록 로봇 강제. 12초 유지 — 차임(0.9s)+멘트 재생이
            // 5초를 넘겨 중간에 RED 스냅샷이 도로 빨갛게 덮던 문제 수정 (2026-08-24 사용자)
            encourageUntil = System.currentTimeMillis() + 12000L
            ivRobot.setImageResource(R.drawable.robot_green)
            tvAiMessage.text = RuleEngineHolder.lastAiMessage
            tvAiMessage.setBackgroundResource(R.drawable.bg_bubble)
            cardAi.setBackgroundResource(R.drawable.bg_card)
            tvTeamStateIcon.text = "✅"
            tvTeamState.text = "잘 진행 중"
            tvTeamState.setTextColor(colGreen)
        }
    }
}
