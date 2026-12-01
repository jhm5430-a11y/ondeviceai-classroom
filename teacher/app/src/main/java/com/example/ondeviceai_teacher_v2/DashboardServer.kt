package com.example.ondeviceai_teacher_v2

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 교사 대시보드 수신 서버 — TCP 서버 + NSD(mDNS) 광고.
 *
 * TCP 접속 자체는 연결 후보 등록까지만 수행한다. 학생 hello의 deviceId/deviceName을 받은 뒤
 * 교사가 연결 관리 화면에서 승인한 세션만 GroupStore로 전달한다.
 */
class DashboardServer(private val context: Context) {

    companion object {
        const val TAG = "DashboardServer"
        const val SERVICE_TYPE = "_kerisdash._tcp."
        const val SERVICE_NAME = "KERIS-Teacher"
    }

    data class ConnectionCandidate(
        val deviceId: String,
        val deviceName: String,
        val groupId: String,
        val address: String,
        val approved: Boolean,
    )

    private class ClientSession(val socket: Socket) {
        val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
        @Volatile var deviceId = ""
        @Volatile var deviceName = "학생 태블릿"
        @Volatile var groupId = "G?"
        @Volatile var approved = false
        val transferToken=java.util.UUID.randomUUID().toString()
        @Volatile var helloLine: String? = null
    }

    private val teacherId=context.getSharedPreferences("lesson_identity",0).let { prefs ->
        prefs.getString("teacherId",null) ?: java.util.UUID.randomUUID().toString().also { prefs.edit().putString("teacherId",it).apply() }
    }
    private val inbox=LessonInbox(context) { token -> clients.firstOrNull { it.approved && it.transferToken==token }?.deviceId }
    private var serverSocket: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<ClientSession>()
    private val approvedIds = ConcurrentHashMap.newKeySet<String>()
    // 마지막으로 교사가 전송한 설정(cfg) — 승인/재접속하는 학생에게 자동 재전송해 뒤늦게 연결돼도 반영됨
    @Volatile private var lastConfigJson: String? = null
    @Volatile private var running = false
    private var nsd: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    @Volatile var onConnectionsChanged: (() -> Unit)? = null
    @Volatile var port: Int = 0
        private set

    fun start() {
        if (running) return
        running = true
        val prefs=context.getSharedPreferences("class_settings",0)
        lastConfigJson=JSONObject(prefs.getString("lastWireConfig","{\"t\":\"cfg\"}")!!)
            .put("recordingEnabled",prefs.getBoolean("recordingEnabled",false)).toString()
        inbox.start()
        val ss = ServerSocket(0)
        serverSocket = ss
        port = ss.localPort
        Log.i(TAG, "수신 서버 시작 port=$port")

        thread(name = "dash-accept") {
            while (running) {
                try {
                    val session = ClientSession(ss.accept())
                    clients.add(session)
                    Log.i(TAG, "연결 후보 TCP 접속: ${session.socket.inetAddress.hostAddress}")
                    notifyConnectionsChanged()
                    thread(name = "dash-client") { readLoop(session) }
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "accept 오류: $e")
                }
            }
        }

        try {
            nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                setPort(this@DashboardServer.port)
            }
            regListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) { Log.i(TAG, "NSD 광고 등록: ${i.serviceName}") }
                override fun onRegistrationFailed(i: NsdServiceInfo, err: Int) { Log.e(TAG, "NSD 등록 실패: $err") }
                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, err: Int) {}
            }
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (e: Exception) {
            Log.e(TAG, "NSD 광고 실패", e)
        }
    }

    fun connectionCandidates(): List<ConnectionCandidate> = clients
        .filter { it.deviceId.isNotBlank() }
        .distinctBy { it.deviceId }
        .map {
            ConnectionCandidate(
                deviceId = it.deviceId,
                deviceName = it.deviceName,
                groupId = it.groupId,
                address = it.socket.inetAddress.hostAddress ?: "?",
                approved = approvedIds.contains(it.deviceId),
            )
        }

    fun approvedConnectionCount(): Int = connectionCandidates().count { it.approved }

    fun pendingConnectionCount(): Int = connectionCandidates().count { !it.approved }

    fun setApproved(deviceId: String, approved: Boolean) {
        if (approved) TeacherSlm.release()   // 학생 승인 = 수업 시작 임박 → sLM RAM 즉시 반환 (이중 안전망)
        if (approved) approvedIds.add(deviceId) else approvedIds.remove(deviceId)
        val affected = clients.filter { it.deviceId == deviceId }
        affected.forEach { session ->
            session.approved = approved
            sendLinkState(session, if (approved) "approved" else "pending")
            if (approved) {
                session.helloLine?.let { GroupStore.onMessage(it) }
            }
        }
        if (!approved) {
            affected.map { it.groupId }.distinct().forEach { groupId ->
                val anotherApproved = clients.any { it.groupId == groupId && it.approved }
                if (!anotherApproved) GroupStore.removeGroup(groupId)
            }
        }
        Log.i(TAG, "기기 승인 변경: $deviceId approved=$approved")
        notifyConnectionsChanged()
    }

    private fun readLoop(session: ClientSession) {
        try {
            val br = BufferedReader(InputStreamReader(session.socket.getInputStream(), Charsets.UTF_8))
            while (running) {
                val line = br.readLine() ?: break
                if (line.isBlank()) continue
                val o = try {
                    JSONObject(line)
                } catch (e: Exception) {
                    Log.w(TAG, "메시지 파싱 실패: ${line.take(80)} — $e")
                    continue
                }
                if (o.optString("t") == "hello") {
                    registerCandidate(session, o, line)
                } else if (session.approved) {
                    GroupStore.onMessage(line)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "클라이언트 종료: $e")
        } finally {
            clients.remove(session)
            runCatching { session.socket.close() }
            Log.i(TAG, "연결 후보 해제: ${session.deviceName}")
            notifyConnectionsChanged()
        }
    }

    private fun registerCandidate(session: ClientSession, o: JSONObject, line: String) {
        // 같은 세션에서 내용까지 같은 hello가 반복되면 무시 — 학생 hello↔교사 cfg 핑퐁 루프 차단.
        // (실측 2026-07-23: hello 57연발 → 매 건 무스로틀 render로 교사 메인스레드 포화 → 렉/타이머 정지)
        if (session.helloLine == line) return

        val fallbackId = "${session.socket.inetAddress.hostAddress}:${o.optString("g", "G?")}"
        session.deviceId = o.optString("deviceId", fallbackId).ifBlank { fallbackId }
        session.deviceName = o.optString("deviceName", "학생 태블릿").ifBlank { "학생 태블릿" }
        session.groupId = o.optString("g", "G?")
        val firstHello = session.helloLine == null
        session.helloLine = line

        // 같은 기기가 재접속하면 이전 소켓을 닫아 중복 후보/중복 데이터 수신을 막는다.
        clients.filter { it !== session && it.deviceId == session.deviceId }.forEach {
            runCatching { it.socket.close() }
        }
        session.approved = approvedIds.contains(session.deviceId)
        // link 상태 + cfg 재전송은 세션 첫 hello에만 — roster/주제 갱신 hello마다 cfg를 되쏘면
        // 학생 applyTeacherConfig→hello 재전송과 맞물려 무한 루프가 된다.
        if (firstHello) sendLinkState(session, if (session.approved) "approved" else "pending")
        if (session.approved) GroupStore.onMessage(line)
        Log.i(TAG, "연결 후보 등록: ${session.deviceName} (${session.groupId}) approved=${session.approved}")
        notifyConnectionsChanged()
    }

    private fun sendLinkState(session: ClientSession, state: String) {
        thread(name = "dash-link-state") {
            runCatching {
                synchronized(session.writer) {
                    session.writer.write(JSONObject().put("t", "link").put("state", state).toString() + "\n")
                    session.writer.flush()
                }
            }.onFailure { Log.d(TAG, "승인 상태 전송 실패: $it") }
        }
        // 승인된 세션엔 마지막 설정도 곧바로 재전송 (뒤늦게 연결된 학생 반영) — 모둠별 off 합집합 병합
        // (2026-09-29: 재접속 학생이 전역본만 받아 모둠별 🎛 설정이 증발하던 버그 수정)
        if (state == "approved") {
            lastConfigJson?.let { sendRaw(session, mergeGroupInto(it, session.groupId)) }
            sendRaw(session,JSONObject().put("t","bundleEndpoint").put("teacherId",teacherId).put("port",inbox.port).put("token",session.transferToken).toString())
        }
    }

    private fun sendRaw(session: ClientSession, json: String) {
        thread(name = "dash-cfg") {
            runCatching {
                synchronized(session.writer) { session.writer.write(json + "\n"); session.writer.flush() }
            }.onFailure { Log.d(TAG, "설정 전송 실패: $it") }
        }
    }

    // ── cfg 꺼짐 합집합 병합 (2026-09-29 — 9/15 전역↔모둠별 덮어쓰기 버그 수정) ──
    // 규칙: 기능 꺼짐은 합집합(전역 off ∪ 모둠별 off), TTS는 둘 다 켜져야 켜짐.
    //  · 전역 끄기 = "그 기능이 전 태블릿에서 고장" 최후의 수단 → 모둠별 전송이 되살리면 안 됨
    //  · 모둠별 끄기 → 전역 저장·전송(키워드 추가 등)이 되살리면 안 됨 (9/15 G3 사고)
    // 와이어 프로토콜·필드·전송 트리거 무변경 — 내용만 병합. 병합 실패 시 원본 그대로(fail-safe).

    private fun offSetOf(o: JSONObject): List<String>? {
        val arr = o.optJSONArray("disabledFuncs") ?: return null
        return (0 until arr.length()).map { arr.getString(it) }
    }

    /** 전역 cfg → 학생별 병합: 그 학생 모둠의 모둠별 🎛 off를 합집합으로 얹음 */
    private fun mergeGroupInto(globalCfgJson: String, groupId: String): String = runCatching {
        val g = synchronized(GroupStore) { GroupStore.groups[groupId] } ?: return globalCfgJson
        val gOff = g.groupDisabledFuncs
        val gTts = g.groupTtsEnabled
        if (gOff.isNullOrEmpty() && gTts != false) return globalCfgJson
        val o = JSONObject(globalCfgJson)
        val globalOff = offSetOf(o) ?: return globalCfgJson   // 기능 상태 없는 cfg는 병합 대상 아님
        o.put("disabledFuncs", org.json.JSONArray((globalOff + (gOff ?: emptySet())).distinct()))
        if (gTts == false) o.put("ttsEnabled", false)
        o.toString()
    }.getOrDefault(globalCfgJson)

    /** 모둠별 cfg → 전역(lastConfigJson)에서 꺼진 기능·TTS off를 합집합으로 얹음 */
    private fun mergeGlobalInto(groupCfgJson: String): String = runCatching {
        val last = lastConfigJson ?: return groupCfgJson
        val g = JSONObject(last)
        val globalOff = offSetOf(g) ?: return groupCfgJson
        val o = JSONObject(groupCfgJson)
        val groupOff = offSetOf(o) ?: return groupCfgJson
        o.put("disabledFuncs", org.json.JSONArray((groupOff + globalOff).distinct()))
        if (g.has("ttsEnabled") && !g.getBoolean("ttsEnabled")) o.put("ttsEnabled", false)
        o.toString()
    }.getOrDefault(groupCfgJson)

    /** 수동 개입 명령(t:"miv")을 해당 모둠의 승인 세션에만 전송 (2026-08-17 — 상세 화면 📢 버튼).
     *  @return 전송 대상 수 (0 = 해당 모둠 학생 미연결) */
    fun sendManualIv(groupId: String, func: String): Int {
        val json = org.json.JSONObject().put("t", "miv").put("func", func).toString()
        val targets = clients.filter { it.approved && it.groupId == groupId }.distinctBy { it.deviceId }
        targets.forEach { sendRaw(it, json) }
        Log.i(TAG, "수동 개입($func) → $groupId ${targets.size}대")
        return targets.size
    }

    /** 이전 단계 되돌리기(t:"stageback")를 해당 모둠의 승인 세션에만 전송 (2026-08-25 — 상세 화면 ⏪ 버튼).
     *  구버전 학생앱은 미지의 t를 무시하므로 하위 호환 안전. @return 전송 대상 수 */
    fun sendStageBack(groupId: String): Int {
        val json = org.json.JSONObject().put("t", "stageback").toString()
        val targets = clients.filter { it.approved && it.groupId == groupId }.distinctBy { it.deviceId }
        targets.forEach { sendRaw(it, json) }
        Log.i(TAG, "이전 단계 되돌리기 → $groupId ${targets.size}대")
        return targets.size
    }

    /** 🔊 학생기 미디어 음량 %(t:"vol")를 해당 모둠 승인 세션에만 전송 (2026-10-13 — 상세 화면 🔊 버튼).
     *  miv/stageback과 같은 일회성 신호 — lastConfigJson(cfg 병합 경로)은 건드리지 않음.
     *  구버전 학생앱은 미지의 t를 무시하므로 하위 호환 안전. @return 전송 대상 수 */
    fun sendVolume(groupId: String, pct: Int): Int {
        val json = org.json.JSONObject().put("t", "vol").put("pct", pct.coerceIn(0, 100)).toString()
        val targets = clients.filter { it.approved && it.groupId == groupId }.distinctBy { it.deviceId }
        targets.forEach { sendRaw(it, json) }
        Log.i(TAG, "음량 ${pct}% → $groupId ${targets.size}대")
        return targets.size
    }

    /** 🎛 모둠별 cfg(예: disabledFuncs)를 해당 모둠 승인 세션에만 전송 (2026-09-04 상세 화면 🎛 버튼).
     *  lastConfigJson은 건드리지 않음 — 전역 재전송 기본값을 모둠별 설정이 덮지 않게.
     *  전역에서 꺼진 기능은 합집합으로 유지(전역 끄기 = 최후의 수단, 2026-09-29). @return 전송 대상 수 */
    fun sendConfigToGroup(groupId: String, cfgJson: String): Int {
        val merged = mergeGlobalInto(cfgJson)
        val targets = clients.filter { it.approved && it.groupId == groupId }.distinctBy { it.deviceId }
        targets.forEach { sendRaw(it, merged) }
        Log.i(TAG, "모둠별 cfg → $groupId ${targets.size}대: ${merged.take(80)}")
        return targets.size
    }

    /** 교사 설정(cfg) JSON을 승인된 모든 학생 세션에 전송 — 학생별로 그 모둠의 🎛 off를
     *  합집합 병합해 전송 (2026-09-29: 전역 저장·전송이 모둠별 off를 되돌리던 9/15 버그 수정).
     *  lastConfigJson은 순수 전역본 유지. @return 전송 대상 수 */
    fun broadcastConfig(cfgJson: String): Int {
        val merged=JSONObject(lastConfigJson ?: "{}")
        val incoming=JSONObject(cfgJson);incoming.keys().forEach { merged.put(it,incoming.get(it)) }
        lastConfigJson = merged.toString()
        context.getSharedPreferences("class_settings",0).edit().putString("lastWireConfig",lastConfigJson).apply()
        val targets = clients.filter { it.approved }.distinctBy { it.deviceId }
        targets.forEach { sendRaw(it, mergeGroupInto(lastConfigJson!!, it.groupId)) }
        Log.i(TAG, "cfg 브로드캐스트 → ${targets.size}대 (모둠별 off 병합)")
        return targets.size
    }

    /** 일회성 신호(예: {"t":"start"})를 승인 학생에 전송하되 lastConfigJson은 건드리지 않음.
     *  (2026-08-25 버그 수정: 수업 시작 신호가 lastConfigJson을 덮어써 이후 지각 승인 학생이
     *   수업 설정 대신 start를 재수신하던 문제 — 시작 신호는 재전송 대상이 아님) */
    fun broadcastSignal(json: String): Int {
        val targets = clients.filter { it.approved }.distinctBy { it.deviceId }
        targets.forEach { sendRaw(it, json) }
        Log.i(TAG, "신호 브로드캐스트 → ${targets.size}대: ${json.take(40)}")
        return targets.size
    }

    private fun notifyConnectionsChanged() {
        onConnectionsChanged?.invoke()
    }

    fun isRunning()=running

    fun stop() {
        inbox.stop()
        running = false
        runCatching { regListener?.let { nsd?.unregisterService(it) } }
        runCatching { serverSocket?.close() }
        clients.forEach { runCatching { it.socket.close() } }
        clients.clear()
        onConnectionsChanged = null
    }
}
