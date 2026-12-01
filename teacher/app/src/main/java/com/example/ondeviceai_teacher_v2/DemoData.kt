package com.example.ondeviceai_teacher_v2

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/**
 * 데모 모드 — 연결(NSD/TCP) 없이 GroupStore에 더미 모둠 6개를 주입해 화면 시연/캡처용.
 * 실행: adb shell am start -n com.example.ondeviceai_teacher_v2/.MainActivity --ez demo true
 * 주입은 실제 프로토콜 JSON 라인을 GroupStore.onMessage로 흘림 → 실수신과 동일 경로 렌더.
 * 시나리오: 경국대 중등 토의토론 대본 주제, 수업 17:20 경과, 비판검토 단계.
 *  1모둠 안정 / 2모둠 안정(중첩 2회) / 3모둠 주의(소외) / 4모둠 개입필요(주제이탈 RED)
 *  5모둠 안정(발언독점 RED 개입 → 회복 효과 표시) / 6모둠 주의(침묵)
 */
object DemoData {

    private const val NOW = 1_040_000L           // 경과 17:20
    private const val REMAIN = 160_000L          // 단계 남은 2:40
    private const val TOPIC = "AI가 작성한 보고서나 발표자료를 학습자의 산출물로 인정할 수 있는가"
    private val TOPIC_KEYWORDS = listOf("AI", "보고서", "발표자료", "학습자", "산출물", "인정", "조건", "직접 작성", "출처", "평가")

    private val handler = Handler(Looper.getMainLooper())
    private var started = false

    fun start() {
        if (started) return
        started = true
        inject()
        keepAlive()
    }

    // ── 메시지 빌더 (TeacherLink 스키마와 동일) ─────────────────────────
    private fun send(o: JSONObject) = GroupStore.onMessage(o.toString())

    private fun hello(g: String, roster: List<String>) = send(
        JSONObject().put("t", "hello").put("g", g)
            .put("roster", JSONArray(roster)).put("topic", TOPIC)
            .put("keywords", JSONArray(TOPIC_KEYWORDS)))

    private fun snap(
        g: String, ms: Long, lv: Map<String, Int>, topic: Double, silence: Double = 0.0,
        talkMs: Map<String, Long>? = null, spkTopic: Map<String, Double>? = null,
    ) {
        val l = JSONObject(); lv.forEach { (k, v) -> l.put(k, v) }
        val o = JSONObject().put("t", "snap").put("g", g).put("ms", ms)
            .put("stage", "비판검토").put("stageIdx", 2).put("remainMs", REMAIN)
            .put("overall", lv.values.maxOrNull() ?: 0).put("lv", l)
            .put("topicRatio", topic).put("silenceSec", silence)
        // 신규 optional 필드 (구성원별 발화 ms / 주제 집중도) — 원그래프 데모용
        talkMs?.let { m -> val t = JSONObject(); m.forEach { (k, v) -> t.put(k, v) }; o.put("talkMs", t) }
        spkTopic?.let { m -> val t = JSONObject(); m.forEach { (k, v) -> t.put(k, v) }; o.put("spkTopic", t) }
        send(o)
    }

    private fun utt(g: String, s: Long, e: Long, sp: String, text: String, ovl: Boolean = false) = send(
        JSONObject().put("t", "utt").put("g", g).put("s", s).put("e", e)
            .put("sp", sp).put("text", text).put("ovl", if (ovl) 1 else 0))

    private fun iv(g: String, ms: Long, fn: String, level: String, why: String) = send(
        JSONObject().put("t", "iv").put("g", g).put("ms", ms)
            .put("funcKo", fn).put("level", level).put("why", why))

    /** 스냅 이력 버스트 — 0..NOW 20s 간격, 이후 최종 스냅이 현재 상태를 결정 */
    private fun history(g: String, topicAt: (Long) -> Double) {
        var ms = 0L
        while (ms < NOW) { snap(g, ms, emptyMap(), topicAt(ms)); ms += 20_000 }
    }

    private fun inject() {
        // ── 1모둠: 안정, 균형 참여 ─────────────────────────────────────
        hello("1모둠", listOf("하준", "수아", "지호", "윤서"))
        history("1모둠") { 0.84 + (it % 60_000) / 1_000_000.0 }
        utt("1모둠", 882_000, 891_000, "하준", "AI가 쓴 부분을 표시하는 조건이면 인정할 수 있을 것 같아.")
        utt("1모둠", 893_000, 900_000, "수아", "그럼 자기 말로 설명할 수 있어야 한다는 조건도 넣자.")
        utt("1모둠", 903_000, 913_000, "지호", "핵심 내용이랑 결론은 직접 쓰고 AI는 참고만 하는 건 어때?")
        utt("1모둠", 916_000, 924_000, "윤서", "출처를 밝히면 표절이랑은 다르게 볼 수 있지 않을까?")
        utt("1모둠", 927_000, 938_000, "하준", "반대 입장에서는 실력 확인이 어렵다는 게 제일 큰 근거야.")
        utt("1모둠", 941_000, 950_000, "수아", "그 반론에는 구두 설명으로 검증하자고 답할 수 있어.")
        utt("1모둠", 954_000, 963_000, "윤서", "수정 과정을 남기면 어디까지 직접 했는지 확인이 되지.")
        utt("1모둠", 967_000, 978_000, "지호", "좋아, 그럼 인정 조건을 세 가지로 정리해 보자.")
        utt("1모둠", 982_000, 992_000, "하준", "AI 사용 공개, 핵심 직접 작성, 내용 설명 가능. 이렇게.")
        utt("1모둠", 996_000, 1_006_000, "수아", "왜 그 조건이 필요한지 이유도 같이 적어 두자.")
        utt("1모둠", 1_010_000, 1_020_000, "윤서", "그럼 평가 불공정 문제도 어느 정도 해결되는 것 같아.")
        snap("1모둠", NOW, emptyMap(), 0.87,
            talkMs = mapOf("하준" to 31_000L, "수아" to 28_000L, "지호" to 26_000L, "윤서" to 25_000L),
            spkTopic = mapOf("하준" to 0.90, "수아" to 0.86, "지호" to 0.84, "윤서" to 0.88))

        // ── 2모둠: 안정, 활발(중첩 2회) ────────────────────────────────
        hello("2모둠", listOf("민재", "서윤", "도현", "예은"))
        history("2모둠") { 0.78 }
        utt("2모둠", 890_000, 900_000, "민재", "AI 초안을 그대로 내는 건 내 산출물이라고 보기 어려워.")
        utt("2모둠", 902_000, 912_000, "서윤", "근데 앞으로는 AI를 쓰는 능력도 실력의 일부 아닐까?")
        utt("2모둠", 911_000, 918_000, "도현", "맞아, 그래서 활용 범위를 정하는 게 중요하다니까.", ovl = true)
        utt("2모둠", 921_000, 931_000, "예은", "직접 고친 부분이 남아 있는지를 기준으로 삼으면 어때?")
        utt("2모둠", 934_000, 945_000, "민재", "그러면 수정 과정을 제출하게 하는 조건이 필요하겠네.")
        utt("2모둠", 944_000, 951_000, "서윤", "그거 좋다, 과정 제출!", ovl = true)
        utt("2모둠", 955_000, 966_000, "도현", "반대 근거였던 학습 부족 문제도 그걸로 반박이 돼.")
        utt("2모둠", 970_000, 981_000, "예은", "그럼 우리 모둠 입장은 조건부 찬성으로 정리하자.")
        utt("2모둠", 985_000, 997_000, "민재", "조건은 사용 공개랑 수정 과정 제출, 두 개가 핵심이야.")
        utt("2모둠", 1_002_000, 1_014_000, "서윤", "발표 때 예상 반론에 어떻게 답할지도 나눠서 준비하자.")
        // 욕설감지는 앱 시작 6초 뒤 발생 — 메인 화면이 뜬 상태에서 보라 점멸+띵동 경보를 눈으로 확인 가능하게
        handler.postDelayed({ iv("2모둠", 948_000, "욕설감지", "YELLOW", "부적절한 언어 감지 (도현)") }, 6_000)
        // RED 30초 지속 ding은 16초 뒤 (4모둠 주제이탈 지속 시나리오) — 교사 띵동 + 개입이력 '지속경고'
        handler.postDelayed({
            send(JSONObject().put("t", "ding").put("g", "4모둠").put("ms", 1_010_000L).put("why", "RED 34초 지속 (주제이탈)"))
        }, 16_000)

        // sLM 산출물 데모 (2026-08-10) — 1모둠 요약+추천, 3모둠 그레이존 ?(주제 정상 + 연속 틀림 2창)
        send(JSONObject().put("t", "slm").put("g", "1모둠").put("kind", "sum").put("ms", 1_020_000L)
            .put("text", "AI 산출물 인정 조건으로 사용 공개와 수정 과정 제출을 논의하며 조건부 찬성으로 좁혀지는 중."))
        // 전 모둠 3분 요약 더미 (상세 화면 확인용)
        send(JSONObject().put("t", "slm").put("g", "2모둠").put("kind", "sum").put("ms", 1_020_000L)
            .put("text", "수정 과정 제출을 인정 조건으로 합의하고 발표 역할 분담을 정리하는 중."))
        send(JSONObject().put("t", "slm").put("g", "3모둠").put("kind", "sum").put("ms", 1_020_000L)
            .put("text", "직접 작성 기준을 두고 찬반이 갈렸으며 지아의 참여가 적어 의견 확인이 필요함."))
        send(JSONObject().put("t", "slm").put("g", "4모둠").put("kind", "sum").put("ms", 1_020_000L)
            .put("text", "AI 영상 앱 이야기로 흐름이 벗어나 주제 복귀 유도가 필요한 상황."))
        send(JSONObject().put("t", "slm").put("g", "5모둠").put("kind", "sum").put("ms", 1_020_000L)
            .put("text", "발언이 고르게 회복되었고 출처 표기 조건을 결론문에 반영하기로 함."))
        send(JSONObject().put("t", "slm").put("g", "6모둠").put("kind", "sum").put("ms", 1_020_000L)
            .put("text", "침묵이 길어졌다가 재개되어 평가 기준 항목을 하나씩 확정하는 중."))
        send(JSONObject().put("t", "slm").put("g", "1모둠").put("kind", "rec").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("표절 기준", "수정 이력"))))
        send(JSONObject().put("t", "slm").put("g", "5모둠").put("kind", "rec").put("ms", 990_000L)
            .put("words", JSONArray(listOf("자기 평가"))))
        // 화제어 (kind:cloud) — 메인 2x3 카드 💬 줄 + 상세 워드클라우드 필터 + 그레이존 '?' 재료 (2026-08-17)
        // 3모둠 = 그레이존 시연: 룰엔진 주제 정상인데 최근 2창 화제어가 키워드·연관어와 무겹침 → '?'
        send(JSONObject().put("t", "slm").put("g", "1모둠").put("kind", "cloud").put("ms", 990_000L)
            .put("words", JSONArray(listOf("조건", "직접", "설명"))))
        send(JSONObject().put("t", "slm").put("g", "1모둠").put("kind", "cloud").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("출처", "표시"))))
        send(JSONObject().put("t", "slm").put("g", "2모둠").put("kind", "cloud").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("수정 과정", "발표", "반론"))))
        send(JSONObject().put("t", "slm").put("g", "3모둠").put("kind", "cloud").put("ms", 990_000L)
            .put("words", JSONArray(listOf("급식", "매점"))))
        send(JSONObject().put("t", "slm").put("g", "3모둠").put("kind", "cloud").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("축구", "손흥민"))))
        send(JSONObject().put("t", "slm").put("g", "4모둠").put("kind", "cloud").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("영상 앱", "자막", "편집"))))
        send(JSONObject().put("t", "slm").put("g", "5모둠").put("kind", "cloud").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("출처", "결론문", "평가"))))
        send(JSONObject().put("t", "slm").put("g", "6모둠").put("kind", "cloud").put("ms", 1_020_000L)
            .put("words", JSONArray(listOf("평가 기준", "항목"))))
        snap("2모둠", NOW, emptyMap(), 0.78,
            talkMs = mapOf("민재" to 34_000L, "서윤" to 30_000L, "도현" to 22_000L, "예은" to 24_000L),
            spkTopic = mapOf("민재" to 0.82, "서윤" to 0.79, "도현" to 0.76, "예은" to 0.80))

        // ── 3모둠: 주의 — 소외(지아 저참여) ────────────────────────────
        hello("3모둠", listOf("시우", "하은", "준서", "지아"))
        history("3모둠") { 0.74 }
        utt("3모둠", 850_000, 853_000, "지아", "응, 나도 그렇게 생각해.")
        utt("3모둠", 886_000, 898_000, "시우", "AI가 만든 발표자료를 그대로 내면 뭘 배웠는지 알 수 없잖아.")
        utt("3모둠", 901_000, 912_000, "하은", "그래서 조건 없이 인정하는 건 어렵다는 쪽으로 모이는 것 같아.")
        utt("3모둠", 915_000, 927_000, "준서", "조건을 붙인다면 어떤 조건이 제일 중요할까?")
        utt("3모둠", 930_000, 942_000, "시우", "본인이 이해했는지를 설명으로 확인하는 게 제일 확실하지.")
        utt("3모둠", 946_000, 957_000, "하은", "그럼 발표 때 질문을 받아서 답하는 방식도 괜찮겠다.")
        utt("3모둠", 961_000, 973_000, "준서", "평가 기준에 AI 사용 공개 여부도 넣어야 한다고 봐.")
        utt("3모둠", 977_000, 989_000, "시우", "좋아, 그러면 기준별로 근거를 하나씩 정리해 보자.")
        utt("3모둠", 993_000, 1_005_000, "하은", "먼저 공개 의무부터. 이유는 정직성 확보고.")
        utt("3모둠", 1_009_000, 1_021_000, "준서", "다음은 직접 수정. 이유는 학습 과정 보장이지.")
        iv("3모둠", 980_000, "소외구성원", "YELLOW", "지아 누적 발화 4% ≤ 13% (무발언 190s)")
        snap("3모둠", NOW, mapOf("neglect" to 1), 0.74,
            talkMs = mapOf("시우" to 41_000L, "하은" to 36_000L, "준서" to 33_000L, "지아" to 4_000L),
            spkTopic = mapOf("시우" to 0.81, "하은" to 0.78, "준서" to 0.80, "지아" to 0.35))

        // ── 4모둠: 개입필요 — 주제이탈 RED (영상앱 잡담) ────────────────
        hello("4모둠", listOf("이준", "소율", "건우", "나윤"))
        history("4모둠") { ms -> if (ms < 840_000) 0.72 else 0.72 - (ms - 840_000) / 500_000.0 }
        utt("4모둠", 852_000, 863_000, "이준", "AI를 썼다고 무조건 제외하면 안 된다고 봐. 앞으로도 계속 쓸 텐데.")
        utt("4모둠", 866_000, 877_000, "소율", "맞아, 어떻게 써야 하는지 알려 주는 게 더 현실적이지.")
        utt("4모둠", 881_000, 890_000, "건우", "그래도 실제로 그렇게 만든 자료를 보면 좀 헷갈리긴 해.")
        utt("4모둠", 893_000, 904_000, "소율", "근데 어제 본 영상에서는 결과물이 진짜 엄청 화려하게 나오더라.")
        utt("4모둠", 907_000, 917_000, "건우", "맞아, 템플릿도 많고 배경도 자동으로 바꿔 주던데.")
        utt("4모둠", 920_000, 931_000, "이준", "어떤 건 목소리까지 만들어 주잖아. 거의 영상 만드는 앱 같아.")
        utt("4모둠", 934_000, 941_000, "나윤", "그런 기능은 신기하긴 하다.")
        utt("4모둠", 945_000, 956_000, "소율", "우리 반에도 그런 거 써 본 애 있을 것 같은데.")
        utt("4모둠", 960_000, 971_000, "건우", "나도 한번 해 보고 싶어. 준비할 때 엄청 편할 것 같아.")
        utt("4모둠", 975_000, 986_000, "나윤", "근데 그러다 보면 직접 만드는 재미는 없어질 수도 있겠다.")
        utt("4모둠", 1_012_000, 1_024_000, "소율", "잠깐, 지금은 기능 얘기보다 그걸 내 과제로 볼 수 있는지가 주제잖아.")
        iv("4모둠", 910_000, "주제이탈", "YELLOW", "주제집중도 0.44 < 0.50 (단계 비판검토)")
        iv("4모둠", 990_000, "주제이탈", "RED", "주제집중도 0.31 < 0.37 (단계 비판검토)")
        snap("4모둠", NOW, mapOf("topic_focus" to 2), 0.31,
            talkMs = mapOf("이준" to 26_000L, "소율" to 38_000L, "건우" to 30_000L, "나윤" to 16_000L),
            spkTopic = mapOf("이준" to 0.52, "소율" to 0.38, "건우" to 0.30, "나윤" to 0.41))

        // ── 5모둠: 안정 + 과거 발언독점 RED 개입 → 회복 효과 ────────────
        hello("5모둠", listOf("유찬", "서아", "민준", "다은"))
        history("5모둠") { 0.80 }
        // 개입(8:20) 전 60s: 유찬 독점(화자 2명)
        utt("5모둠", 445_000, 460_000, "유찬", "그러니까 내 말은, AI가 만든 걸 인정하면 안 된다는 거야. 왜냐하면…")
        utt("5모둠", 468_000, 480_000, "유찬", "그리고 또 하나, 평가가 불공정해져. 이게 제일 큰 문제라니까.")
        utt("5모둠", 485_000, 488_000, "서아", "음, 그런가…")
        // 개입(500s) 후 60s: 4인 모두 발화, 점유 분산
        utt("5모둠", 502_000, 512_000, "유찬", "아, 미안. 다른 사람 생각도 들어 보자.")
        utt("5모둠", 514_000, 524_000, "서아", "나는 조건을 붙이면 일부는 인정할 수 있다고 생각해.")
        utt("5모둠", 526_000, 538_000, "민준", "직접 고치고 이해한 부분이 남아 있으면 되는 거 아닐까?")
        utt("5모둠", 540_000, 548_000, "다은", "사용 사실을 밝히는 것도 조건에 들어가야 해.")
        utt("5모둠", 550_000, 556_000, "서아", "그럼 조건부 찬성 쪽으로 정리해 보자.")
        // 최근 3분: 균형 참여 지속
        utt("5모둠", 894_000, 905_000, "민준", "예상 반론 정리해 보자. 첫째는 실력 확인이 어렵다는 거.")
        utt("5모둠", 908_000, 919_000, "다은", "그건 구두 설명이랑 수정 기록으로 반박할 수 있어.")
        utt("5모둠", 923_000, 934_000, "유찬", "둘째는 학습이 부족해진다는 건데, 여기엔 뭐라고 하지?")
        utt("5모둠", 938_000, 950_000, "서아", "AI 결과를 고치는 과정 자체가 학습이라고 답하면 돼.")
        utt("5모둠", 954_000, 966_000, "민준", "좋아, 근거까지 붙여서 발표 자료에 넣자.")
        utt("5모둠", 970_000, 982_000, "다은", "마지막으로 조건 세 개를 문장으로 다듬어 보자.")
        utt("5모둠", 986_000, 998_000, "유찬", "AI 사용 공개, 핵심 직접 작성, 설명 가능. 완성이네.")
        iv("5모둠", 500_000, "발언독점", "RED", "Gini 0.41 ≥ 0.30 (단계 비판검토, 최다발화 유찬)")
        snap("5모둠", NOW, emptyMap(), 0.82,
            talkMs = mapOf("유찬" to 30_000L, "서아" to 27_000L, "민준" to 29_000L, "다은" to 26_000L),
            spkTopic = mapOf("유찬" to 0.85, "서아" to 0.83, "민준" to 0.87, "다은" to 0.84))

        // ── 6모둠: 주의 — 침묵 진행 중 ─────────────────────────────────
        hello("6모둠", listOf("태윤", "수빈", "현우", "아린"))
        history("6모둠") { 0.70 }
        utt("6모둠", 902_000, 913_000, "태윤", "조건 없이 인정하자는 입장은 우리 중엔 없는 거지?")
        utt("6모둠", 917_000, 927_000, "수빈", "응, 다들 조건이 필요하다는 쪽이었어.")
        utt("6모둠", 931_000, 943_000, "현우", "그럼 어떤 조건을 몇 개나 둘지가 남은 문제네.")
        utt("6모둠", 947_000, 958_000, "아린", "너무 많으면 지키기 어려우니까 세 개 이내로 하자.")
        utt("6모둠", 962_000, 974_000, "태윤", "공개, 직접 수정, 설명. 이 셋이면 충분할 것 같은데.")
        utt("6모둠", 978_000, 990_000, "현우", "각 조건이 왜 필요한지 이유를 붙여야 발표가 되지.")
        utt("6모둠", 1_005_000, 1_012_000, "수빈", "정리하고 나니까 좀 된 것 같긴 한데…")
        utt("6모둠", 1_016_000, 1_023_000, "아린", "음… 다음은 뭘 얘기하지.")
        iv("6모둠", 1_038_000, "침묵관리", "YELLOW", "침묵 15s 경과 (단계 비판검토)")
        snap("6모둠", NOW, mapOf("silence_mgmt" to 1), 0.70, silence = 17.0,
            talkMs = mapOf("태윤" to 20_000L, "수빈" to 14_000L, "현우" to 18_000L, "아린" to 13_000L),
            spkTopic = mapOf("태윤" to 0.74, "수빈" to 0.70, "현우" to 0.72, "아린" to 0.68))
    }

    /** connected(8s) 유지를 위해 5s마다 ping — GroupStore는 lastSeenAt 갱신용으로만 소비 */
    private fun keepAlive() {
        for (g in listOf("1모둠", "2모둠", "3모둠", "4모둠", "5모둠", "6모둠"))
            send(JSONObject().put("t", "ping").put("g", g))
        handler.postDelayed({ keepAlive() }, 5_000)
    }
}
