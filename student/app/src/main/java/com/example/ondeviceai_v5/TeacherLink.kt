package com.example.ondeviceai_v5

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * 교사 대시보드 송신 링크 — 같은 Wi-Fi LAN에서 교사 앱(OndeviceAI_Teacher)의
 * NSD 광고("_kerisdash._tcp")를 자동 발견해 TCP 접속, 판단단 상태를 JSON 라인으로 푸시.
 *
 * - 비차단: send는 큐에 넣기만, 전송 실패/미연결 시 조용히 드롭(수업 파이프라인에 영향 0)
 * - 자동 재연결: 연결 끊기면 5초 간격 재시도(마지막 발견 주소), 발견 리스너 상시 유지
 * - 메시지 스키마는 교사 앱 GroupStore.kt와 계약 (hello/snap/iv/enc/utt)
 */
object TeacherLink {

    const val TAG = "TeacherLink"
    private const val SERVICE_TYPE = "_kerisdash._tcp."

    enum class ConnectionState {
        OFF,
        SEARCHING,
        FOUND,
        PENDING,
        CONNECTED,
        RETRYING,
        ERROR,
    }

    private val queue = LinkedBlockingQueue<String>(500)
    /** 연결 상태 문구 UI 싱크 (MainActivity가 설정) — 발견/연결/끊김 때만 호출 */
    @Volatile var statusSink: ((String) -> Unit)? = null
    /** 교사 일괄 시작(t:"start") 수신 훅 — MainActivity가 등록 (2026-08-24 파일럿 개선) */
    @Volatile var remoteStartSink: (() -> Unit)? = null
    /** 화면에 계속 표시할 실제 NSD/TCP 연결 상태. */
    @Volatile var stateSink: ((ConnectionState) -> Unit)? = null
    @Volatile var connectionState = ConnectionState.OFF
        private set
    @Volatile private var running = false
    // sendLoop 세대 토큰 — stop()/start() 빠른 반복 시 옛 스레드를 확실히 종료시킴.
    // (running만으로는 stop→start 사이 옛 스레드가 sleep/poll에 잠겨 running=true 복귀를 놓쳐 좀비 루프가 됨)
    @Volatile private var generation = 0
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var groupId = "G1"
    @Volatile private var deviceId = "unknown"
    @Volatile private var deviceName = "Android 태블릿"
    @Volatile private var hostPort: Pair<String, Int>? = null
    @Volatile private var lastHello: String? = null
    @Volatile private var lastReady: String? = null   // ✅ 준비 체크 상태 — 재접속 시 hello처럼 재전송
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var appCtx: Context? = null

    private fun publishState(state: ConnectionState, message: String? = null) {
        connectionState = state
        stateSink?.invoke(state)
        message?.let { statusSink?.invoke(it) }
    }

    fun start(context: Context, gid: String, address: Pair<String, Int>? = null) {
        if (running) return
        running = true
        LessonOutbox.init(context)
        appCtx = context.applicationContext   // cfg 수신 시 파일 기록용 (keygen 사전 등)
        groupId = gid
        deviceId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() } ?: "unknown"
        deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }.distinct().joinToString(" ").ifBlank { "Android 태블릿" }
        val myGen = ++generation
        hostPort = address
        if (address == null) {
            discover(context.applicationContext, myGen)
        } else {
            publishState(ConnectionState.FOUND, "교사 대시보드에 연결 중")
        }
        thread(name = "teacher-link") { sendLoop(myGen) }
    }

    private fun discover(app: Context, myGen: Int) {
        publishState(ConnectionState.SEARCHING, "교사 대시보드 탐색 중... (같은 Wi-Fi)")

        // NSD 발견 (일부 기기는 멀티캐스트 락 필요)
        try {
            val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("kerisdash").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { Log.w(TAG, "멀티캐스트 락 실패: $e") }

        try {
            nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
            discovery = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(s: NsdServiceInfo) {
                    if (myGen != generation || !s.serviceType.startsWith("_kerisdash")) return
                    @Suppress("DEPRECATION")
                    nsd?.resolveService(s, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(r: NsdServiceInfo) {
                            if (myGen != generation) return
                            val host = r.host?.hostAddress ?: return
                            hostPort = host to r.port
                            Log.i(TAG, "교사 대시보드 발견: $host:${r.port}")
                            publishState(ConnectionState.FOUND, "교사 대시보드 발견 ($host)")
                        }
                        override fun onResolveFailed(i: NsdServiceInfo, err: Int) {
                            if (myGen != generation) return
                            Log.w(TAG, "resolve 실패 $err")
                            publishState(ConnectionState.SEARCHING, "교사 대시보드 탐색 중... (같은 Wi-Fi)")
                        }
                    })
                }
                override fun onServiceLost(s: NsdServiceInfo) {}
                override fun onDiscoveryStarted(t: String) { Log.i(TAG, "NSD 탐색 시작") }
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, err: Int) {
                    if (myGen != generation) return
                    Log.e(TAG, "탐색 시작 실패 $err")
                    publishState(ConnectionState.ERROR, "교사 대시보드 탐색 실패 ($err)")
                }
                override fun onStopDiscoveryFailed(t: String, err: Int) {}
            }
            nsd?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (e: Exception) {
            Log.e(TAG, "NSD 초기화 실패", e)
            publishState(ConnectionState.ERROR, "교사 대시보드 탐색 초기화 실패")
        }
    }

    private fun sendLoop(myGen: Int) {
        while (running && myGen == generation) {
            val hp = hostPort
            if (hp == null) { Thread.sleep(1000); continue }
            var socket: Socket? = null
            try {
                val connectedSocket = Socket()
                socket = connectedSocket
                connectedSocket.connect(InetSocketAddress(hp.first, hp.second), 3000)
                if (generation != myGen) break
                activeSocket = connectedSocket   // stop()이 즉시 닫아 블로킹 read/poll을 깨울 수 있게
                val w = OutputStreamWriter(connectedSocket.getOutputStream(), Charsets.UTF_8)
                val reader = BufferedReader(InputStreamReader(connectedSocket.getInputStream(), Charsets.UTF_8))
                Log.i(TAG, "교사 대시보드 TCP 접속 ${hp.first}:${hp.second} — 승인 대기")
                publishState(ConnectionState.PENDING, "교사 대시보드 승인 대기 중")
                thread(name = "teacher-link-reply") {
                    try {
                        while (running && myGen == generation && !connectedSocket.isClosed) {
                            val line = reader.readLine() ?: break
                            if (myGen == generation) handleReply(line)
                        }
                    } catch (e: Exception) {
                        if (running) Log.d(TAG, "교사 응답 수신 종료: $e")
                    } finally {
                        runCatching { connectedSocket.close() }
                    }
                }
                lastHello?.let {
                    w.write(it + "\n")
                    w.flush()
                    queue.remove(it) // start 직후 offer된 같은 hello의 중복 전송 방지
                }
                lastReady?.let {   // ✅ 준비 체크 상태도 재접속 시 재전송 (교사 체크 탭 복원)
                    w.write(it + "\n")
                    w.flush()
                    queue.remove(it)
                }
                while (running && myGen == generation) {
                    val line = queue.poll(2, java.util.concurrent.TimeUnit.SECONDS)
                    if (line == null) {
                        // 유휴(세션 간) — 죽은 소켓은 트래픽 없인 감지 불가(실측: 상대 종료 후 무한 대기).
                        // ping으로 write 실패를 유도하고, 더 최신 주소가 발견됐으면 갈아탐
                        if (hostPort != hp) { Log.i(TAG, "새 대시보드 주소 발견 — 재접속"); break }
                        w.write("{\"t\":\"ping\",\"g\":\"$groupId\"}\n")
                        w.flush()
                        continue
                    }
                    w.write(line + "\n")
                    w.flush()
                }
            } catch (e: Exception) {
                Log.w(TAG, "연결 끊김/실패: $e — 5초 후 재시도")
                if (running && myGen == generation) publishState(ConnectionState.RETRYING, "교사 대시보드 연결 끊김 — 재시도 중")
                Thread.sleep(5000)
            } finally {
                if (myGen == generation) {
                    LessonOutbox.disconnect()
                    if (activeSocket === socket) activeSocket = null
                }
                runCatching { socket?.close() }
            }
        }
    }

    private fun handleReply(line: String) {
        runCatching {
            val o = JSONObject(line)
            when (o.optString("t")) {
                "link" -> when (o.optString("state")) {
                    "approved" -> {
                        Log.i(TAG, "교사 승인 완료")
                        publishState(ConnectionState.CONNECTED, "교사 대시보드 연결 승인됨")
                    }
                    "pending" -> publishState(ConnectionState.PENDING, "교사 대시보드 승인 대기 중")
                }
                "bundleEndpoint" -> hostPort?.let { LessonOutbox.connect(it.first,o.getInt("port"),o.getString("token"),o.getString("teacherId")) }
                "cfg" -> applyTeacherConfig(o)   // 교사 설정(주제·키워드·단계별시간·임계치) 실시간 반영
                "miv" -> RuleEngineHolder.manualIntervention(o.optString("func", "topic_focus"))   // 교사 수동 개입 (2026-08-17)
                "stageback" -> RuleEngineHolder.remoteStageBack()   // 교사 ⏪ 이전 단계 되돌리기 (2026-08-25)
                "vol" -> RuleEngineHolder.applyTeacherVolume(o.optInt("pct", 100), appCtx)   // 교사 🔊 음량 (2026-10-13)
                "start" -> {   // 교사 일괄 세션 시작 (2026-08-24 파일럿: 교사 버튼으로 전 모둠 동시 시작)
                    Log.i(TAG, "교사 일괄 시작 수신")
                    remoteStartSink?.invoke()
                }
            }
        }.onFailure { Log.w(TAG, "교사 응답 파싱 실패: ${line.take(80)}") }
    }

    /** 교사 대시보드 cfg 메시지 → 판단단에 반영. 없는 필드는 null(미변경). */
    private fun applyTeacherConfig(o: JSONObject) {
        appCtx?.let { c ->
            val prefs=c.getSharedPreferences("lesson_config",0);val merged=JSONObject(prefs.getString("json","{}")!!)
            o.keys().forEach { key -> merged.put(key,o.get(key)) };prefs.edit().putString("json",merged.toString()).apply()
        }
        LessonOutbox.record(JSONObject().put("t","configuration").put("configuration",o))
        if(o.has("recordingEnabled")) appCtx?.let { RecordingPolicy.set(it,o.getBoolean("recordingEnabled")) }
        val topic = if (o.has("topic")) o.optString("topic") else null
        // 수업 맥락 1줄 (2026-09-15) — ❓심의 판사 재료로 사용. 필드 없으면 미변경
        if (o.has("context")) RuleEngineHolder.topicContext = o.optString("context")
        val keywords = o.optJSONArray("keywords")?.let { a -> List(a.length()) { a.getString(it) } }
        val stageMin = o.optJSONArray("stageMin")?.let { a -> List(a.length()) { a.getInt(it) } }
        val stageNames = o.optJSONArray("stageNames")?.let { a -> List(a.length()) { a.getString(it) } }
        val silRed = if (o.has("silenceRedSec")) o.getInt("silenceRedSec") else null
        val giniThr = if (o.has("giniThr")) o.getDouble("giniThr").toFloat() else null
        // 확장 (2026-08-25 A안): giniAuto=true → 지니 고정 오버라이드 해제, 엔진 단계별 기본값 사용 (구 교사앱엔 없음=false)
        val giniAuto = o.optBoolean("giniAuto", false)
        val topicCut = if (o.has("topicCut")) o.getDouble("topicCut").toFloat() else null
        // 확장 (2026-08-05): 연관어(0.5 가중)·학생 대시보드 표시 토글 — 구 교사앱엔 없어도 무해(null=미변경)
        val relatedKw = o.optJSONArray("relatedKeywords")?.let { a -> List(a.length()) { a.getString(it) } }
        val showTopicFit = if (o.has("showTopicFit")) o.getBoolean("showTopicFit") else null
        val showTeamState = if (o.has("showTeamState")) o.getBoolean("showTeamState") else null
        // 확장 (2026-08-11): 🎛 개입 기능 개별 on/off + AI TTS 전체 토글 — 구 교사앱엔 없어도 무해(null=미변경)
        val disabledFuncs = o.optJSONArray("disabledFuncs")?.let { a -> List(a.length()) { a.getString(it) } }
        val ttsEnabled = if (o.has("ttsEnabled")) o.getBoolean("ttsEnabled") else null
        // 확장 (2026-08-25): 발언독점 창(초)·주제이탈 경고/개입 분 — 구 교사앱엔 없어도 무해(null=미변경)
        val giniWinSec = if (o.has("giniWinSec")) o.getInt("giniWinSec") else null
        val topicWarnMin = if (o.has("topicWarnMin")) o.getInt("topicWarnMin") else null
        val topicRedMin = if (o.has("topicRedMin")) o.getInt("topicRedMin") else null
        // 확장 (2026-08-25 keygen 교사앱 이관): AI 생성 키워드(T1)·연관어(T2) → sLM 주제판정 사전 합류.
        // 필드 자체가 없으면(구 교사앱) 미변경, 있으면 빈 목록이라도 반영(둘 다 비면 사전 제거)
        val kgT1 = o.optJSONArray("keygenT1")?.let { a -> List(a.length()) { a.getString(it) } }
        val kgT2 = o.optJSONArray("keygenT2")?.let { a -> List(a.length()) { a.getString(it) } }
        if (kgT1 != null || kgT2 != null) appCtx?.let { c ->
            TopicTiers.setGenerated(c, kgT1 ?: emptyList(), kgT2 ?: emptyList())
        }
        // 확장 (2026-09-14): 🧠 모둠별 sLM 모델 선택 — 필드 없으면(전역 cfg·구 교사앱) 미변경,
        // 있으면 ""(자동/E2B 기본)라도 반영. 다음 세션의 TopicSlm 모델 로드부터 적용
        val slmModel = if (o.has("slmModel")) o.optString("slmModel") else null
        Log.i(TAG, "교사 설정 수신: ${o.toString().take(160)}")
        RuleEngineHolder.applyTeacherConfig(topic, keywords, stageMin, silRed, giniThr, topicCut, stageNames,
            relatedKw, showTopicFit, showTeamState, disabledFuncs, ttsEnabled, giniAuto,
            giniWinSec, topicWarnMin, topicRedMin, slmModel)
    }

    @Volatile private var activeSessionId=""
    fun beginLesson(sid: String,roster: List<String>,topic: String) {
        activeSessionId=sid;queue.clear();sendHello(roster,topic)
    }
    private fun offer(o: JSONObject) {
        if(activeSessionId.isNotBlank() && !o.has("sessionId"))o.put("sessionId",activeSessionId)
        if(o.optString("t") !in setOf("iv","enc","ready")) LessonOutbox.record(o)
        if (!running) return
        if (!queue.offer(o.toString())) { queue.poll(); queue.offer(o.toString()) }   // 가득 차면 오래된 것 드롭
    }

    fun sendHello(roster: List<String>, topic: String) {
        val o = JSONObject().put("t", "hello").put("g", groupId)
            .put("deviceId", deviceId).put("deviceName", deviceName).put("sessionId",activeSessionId)
            .put("roster", JSONArray(roster)).put("topic", topic)
            .put("keywords", JSONArray(KeywordFixer.keywords()))
        val s = o.toString()
        // 내용이 같은 hello는 재전송하지 않음 — 교사 cfg 수신→hello 재전송→교사 cfg 재송신→…
        // 무한 핑퐁 루프 차단(실측: 교사 대시보드 메인스레드 포화로 렉/타이머 정지, 2026-07-23).
        // 재접속 시엔 sendLoop가 lastHello를 어차피 다시 보내므로 유실 걱정 없음.
        if (s == lastHello) return
        lastHello = s
        offer(o)
    }

    /** ✅ 준비 체크 상태 (신규 t:"ready", 2026-09-14 — 구버전 교사는 무시. 기존 필드/타입 변경 금지).
     *  등록 명단/음성확인 명단/학생 화면 진입/세션 시작 여부 — 변화 시마다 전송(동일 내용은 skip).
     *  교사 응답이 없는 단방향 보고라 hello↔cfg류 핑퐁 위험 없음 */
    fun sendReady(enrolled: List<String>, verified: List<String>, inDashboard: Boolean, sessionOn: Boolean,
                  shizuku: Int = -1) {
        val o = JSONObject().put("t", "ready").put("g", groupId)
            .put("enrolled", JSONArray(enrolled)).put("verified", JSONArray(verified))
            .put("dash", if (inDashboard) 1 else 0).put("on", if (sessionOn) 1 else 0)
            .put("shz", shizuku)   // Shizuku 0=미실행/1=권한없음/2=OK, -1=미확인 (2026-09-15)
        val s = o.toString()
        if (s == lastReady) return
        lastReady = s   // running 전이라도 보관 — 연결 시 sendLoop가 재전송
        offer(o)
    }

    fun sendSnapshot(s: RuleEngine.Snapshot) {
        val lv = JSONObject()
        // time_mgmt는 교사앱 fnKo 미등록 키 — 메인 카드 칩에 영문키 노출 방지 위해 lv에서 제외
        // (카드색은 overall, 사유는 개입이력 iv "시간관리"로 전달됨, 2026-09-30)
        s.levels.forEach { (k, v) -> if (k != "time_mgmt") lv.put(k, v) }
        offer(JSONObject().put("t", "snap").put("g", groupId)
            .put("ms", s.elapsedMs).put("stage", s.stageName).put("stageIdx", s.stageIndex)
            .put("remainMs", s.stageRemainMs).put("overall", s.overall).put("lv", lv)
            // ❓ 주제 심의 중 (2026-09-05 신규 필드 — 구 교사앱은 무시. 기존 필드/타입 변경 금지)
            .put("topicJudge", if (s.topicPending) 1 else 0)
            .put("topicRatio", s.topicRatio?.toDouble() ?: -1.0)
            .put("silenceSec", s.silenceSec.toDouble())
            .put("gini", s.gini.toDouble())   // 엔진 발언독점 지니값 → 교사 참여균형지수 연동
            // 확장 (2026-08-05): 구성원별 발화시간·주제집중도 — 교사 대시보드 원그래프용 (구 교사앱은 무시)
            .put("talkMs", JSONObject().apply { s.talkMs.forEach { (k, v) -> put(k, v) } })
            .put("spkTopic", JSONObject().apply { s.speakerTopic.forEach { (k, v) -> put(k, v.toDouble()) } }))
    }

    fun sendIntervention(iv: RuleEngine.Intervention) {
        offer(JSONObject().put("t", "iv").put("g", groupId).put("ms", iv.atMs)
            .put("funcKo", iv.funcKo).put("level", RuleEngine.LV_TAG[iv.level]).put("why", iv.why))
    }

    fun sendEncourage(msg: String) {
        offer(JSONObject().put("t", "enc").put("g", groupId).put("msg", msg))
    }

    /** RED 30초 지속 경보 — 교사 대시보드 띵동 (신규 t:"ding", 2026-08-07; 구버전 교사는 무시. 기존 필드/타입 변경 금지) */
    fun sendDing(ms: Long, why: String) {
        offer(JSONObject().put("t", "ding").put("g", groupId).put("ms", ms).put("why", why))
    }

    // ── sLM 산출물 (신규 t:"slm", 2026-08-10 — 구버전 교사는 무시) ──
    /** 최근 요약 — 교사 상세 대시보드 STT 오른쪽 패널 (2026-08-25부터 sum90이 1분마다 갱신) */
    fun sendSlmSummary(ms: Long, text: String) {
        offer(JSONObject().put("t", "slm").put("g", groupId).put("kind", "sum").put("ms", ms).put("text", text))
    }
    // sendSlmRecommend(5분 키워드 추천)는 2026-08-25 제거 — [[slm-topic-design-final]]

    // kind:"ver"(창 판정) 송신은 2026-08-17 폐기 — 1B 판정 신뢰불가 실측. 교사측 그레이존 '?'는
    // kind:"cloud" 화제어와 등록 키워드의 겹침으로 교사쪽이 코드 판정 (구버전 교사의 ver 수신부는 무해)

    /** 🏁 모둠활동 끝 — 전체 토론 최종 요약 (신규 t:"fin", 2026-09-03; 구버전 교사는 무시).
     *  교사 대시보드가 모둠 카드/상세에 '토론 결과 요약'으로 표시하는 용도 (교사앱 수신부 별도 구현 필요) */
    fun sendFinalSummary(ms: Long, text: String, students: List<Pair<String, String>> = emptyList()) {
        // 2026-09-07: students=[{n:이름, s:한줄요약}] 확장 — 학생별 요약(생기부 참고). 구버전 교사는 필드 무시
        val o = JSONObject().put("t", "fin").put("g", groupId).put("ms", ms).put("text", text)
        if (students.isNotEmpty()) o.put("students", org.json.JSONArray().apply {
            students.forEach { put(JSONObject().put("n", it.first).put("s", it.second)) }
        })
        offer(o)
    }

    /** 워드클라우드 화제어 (빈도 후보 중 sLM이 살린 것 — 잡담 소재 포함, 기능어 제거) */
    fun sendSlmCloud(ms: Long, words: List<String>) {
        offer(JSONObject().put("t", "slm").put("g", groupId).put("kind", "cloud").put("ms", ms)
            .put("words", org.json.JSONArray(words)))
    }

    fun sendUtterance(ev: UtteranceEvent, speakerScore: Float? = null) {
        offer(JSONObject().put("t", "utt").put("g", groupId)
            .put("s", ev.startMs).put("e", ev.endMs).put("sp", ev.speakerId)
            .put("text", ev.text).put("ovl", if (ev.overlap) 1 else 0)
            .put("speakerScore",speakerScore?.toDouble()).put("overlapMs",ev.overlapMs).put("secondSpeaker",ev.secondSpeakerId).put("confidence",ev.confidence.toDouble()).put("sessionId",ev.sessionId))
    }

    fun stop() {
        LessonOutbox.disconnect()
        running = false
        generation++                                 // 진행 중 sendLoop 무효화 (start가 뒤이어 running=true로 돌려도 옛 루프는 종료)
        runCatching { activeSocket?.close() }         // 블로킹 connect/read를 즉시 깨워 빠르게 종료
        activeSocket = null
        runCatching { discovery?.let { nsd?.stopServiceDiscovery(it) } }
        discovery = null
        runCatching { multicastLock?.release() }
        multicastLock = null
        hostPort = null
        queue.clear()
        publishState(ConnectionState.OFF)
    }
}
