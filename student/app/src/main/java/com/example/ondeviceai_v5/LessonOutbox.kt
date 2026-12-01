package com.example.ondeviceai_v5

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import org.json.JSONArray
import java.io.*
import java.net.Socket
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Full session disk journal and durable, resumable delivery, separate from bounded live UI. */
object LessonOutbox {
    private val worker=Executors.newSingleThreadScheduledExecutor()
    private var ctx: Context?=null
    private var current: File?=null
    private var journal: BufferedWriter?=null
    private var journalFailed=false
    private var ending=false
    private var metadata=JSONObject()
    private data class Endpoint(val host: String,val port: Int,val token: String,val teacherId: String)
    @Volatile private var endpoint: Endpoint?=null
    @Volatile var status="자료 전송 대기"
        private set
    @Volatile var statusSink: ((String)->Unit)?=null
    private fun status(s: String) { status=s;statusSink?.invoke(s);RuleEngineHolder.setDeliveryStatus(s) }
    private fun root(c: Context)=File(c.filesDir,"lesson_outbox").apply { mkdirs() }
    @Synchronized fun init(c: Context) {
        if(ctx!=null)return
        ctx=c.applicationContext;RecordingPolicy.init(c)
        worker.scheduleWithFixedDelay({ runCatching { preparePending();deliver() } },5,15,TimeUnit.SECONDS)
    }
    @Synchronized fun begin(c: Context,sid: String,gid: String,roster: List<String>,topic: String) {
        init(c);check(journal==null) { "이전 수업 자료 마감 중입니다" }
        journalFailed=false;ending=false
        RecordingPolicy.begin()
        val id=UUID.randomUUID().toString();val dir=File(root(c),id).apply { mkdirs() };current=dir
        metadata=JSONObject().put("id",id).put("sessionId",sid).put("groupId",gid)
            .put("deviceId",Settings.Secure.getString(c.contentResolver,Settings.Secure.ANDROID_ID))
            .put("roster",JSONArray(roster)).put("topic",topic).put("startedAt",System.currentTimeMillis())
            .put("recordingEnabled",RecordingPolicy.allowed())
            .put("destinationTeacherId",endpoint?.teacherId ?: "")
            .put("settings",JSONObject(c.getSharedPreferences("lesson_config",0).getString("json","{}")!!))
        LessonBundleIO.writeJson(File(dir,"session.json"),metadata)
        journal=File(dir,"events.jsonl").bufferedWriter()
        // Copy only enrollment slots matching this session's roster. Old research files stay untouched.
        if(RecordingPolicy.allowed()) {
            val bank=File(c.getExternalFilesDir("enroll_bank"),"recent")
            val names=File(bank,"names.txt").takeIf { it.isFile }?.readLines() ?: emptyList()
            names.forEachIndexed { i,name -> if(name in roster) bank.listFiles()?.filter { it.name=="enroll_${i+1}.wav" || it.name.startsWith("enroll_${i+1}_") }?.forEach { f ->
                val dst=File(dir,"enrollment/${f.name}");dst.parentFile?.mkdirs();f.copyTo(dst,true)
            } }
            if(File(dir,"enrollment").exists())File(dir,"enrollment/names.txt").writeText(names.joinToString("\n"))
        }
    }
    @Synchronized fun markEnding() { ending=true }
    @Synchronized fun enrollment(slot: Int,name: String,file: File) {
        val dir=current ?: return
        if(!RecordingPolicy.allowed())return
        val target=File(dir,"enrollment/enroll_${slot+1}.wav");target.parentFile?.mkdirs();file.copyTo(target,true)
        val names=File(dir,"enrollment/names.txt")
        val rows=names.takeIf { it.isFile }?.readLines()?.toMutableList() ?: mutableListOf()
        while(rows.size<=slot)rows.add("-");rows[slot]=name;names.writeText(rows.joinToString("\n"))
    }
    @Synchronized fun record(o: JSONObject) {
        val w=journal ?: return
        if(ending && o.optString("t") in setOf("hello","configuration"))return
        if(o.has("sessionId") && o.optString("sessionId")!=metadata.optString("sessionId")) return
        try { w.write(o.toString());w.newLine();w.flush() }
        catch(e: IOException) { journalFailed=true;status("자료 저장 실패: 저장 공간을 확인해 주세요");throw e }
    }
    /** Called only after capture + inference + final summary callbacks have drained. */
    @Synchronized fun seal(duration: Long) {
        val c=ctx ?: error("초기화 필요");val dir=current ?: error("수업 자료 없음")
        check(!journalFailed) { "일부 수업 기록 저장 실패 · 저장 공간과 원본 확인 필요" }
        journal?.close();journal=null
        val sid=metadata.getString("sessionId")
        val allow=RecordingPolicy.allowed();metadata.put("recordingEnabled",allow).put("durationMs",duration).put("endedAt",System.currentTimeMillis())
        val files=linkedMapOf("events.jsonl" to File(dir,"events.jsonl"))
        File(c.getExternalFilesDir("logs"),"").listFiles()?.filter { it.isFile && it.name.contains(sid) }?.forEach { files["logs/${it.name}"]=it }
        if(allow) {
            File(c.getExternalFilesDir("recordings"),"session_$sid.wav").takeIf { it.isFile }?.let { files["audio/session.wav"]=it }
            File(c.getExternalFilesDir("segments"),"").listFiles()?.filter { it.isFile && it.name.contains(sid) }?.forEach { files["segments/${it.name}"]=it }
            File(dir,"enrollment").walkTopDown().filter { it.isFile }.forEach { files["enrollment/${it.name}"]=it }
        }
        metadata.put("audioPresent",files.containsKey("audio/session.wav"))
        LessonBundleIO.writeJson(File(dir,"session.json"),metadata)
        val refs=JSONObject();files.forEach { (name,file) -> refs.put(name,file.absolutePath) }
        LessonBundleIO.writeJson(File(dir,"sealed.json"),JSONObject().put("metadata",metadata).put("files",refs))
        current=null;RecordingPolicy.end();status("활동이 끝났어요. 자료를 선생님께 전송 대기 중이에요.")
        worker.execute { runCatching { preparePending();deliver() }.onFailure { status("자료 준비 실패 · 원본은 학생 태블릿에 보관되어 있어요.") } }
    }
    private fun preparePending() {
        val c=ctx ?: return
        root(c).listFiles()?.filter { File(it,"sealed.json").isFile && !File(it,"pending.json").exists() }?.forEach { dir ->
            status("수업 자료 묶음을 준비하고 있어요.")
            val sealed=JSONObject(File(dir,"sealed.json").readText());val m=sealed.getJSONObject("metadata");val refs=sealed.getJSONObject("files")
            val files=refs.keys().asSequence().associateWith { File(refs.getString(it)) }
            val bundle=File(dir,"delivery.zip");LessonBundleIO.pack(bundle,m,files)
            LessonBundleIO.writeJson(File(dir,"pending.json"),JSONObject().put("id",m.getString("id")).put("destinationTeacherId",m.optString("destinationTeacherId")).put("groupId",m.getString("groupId")).put("sha256",LessonBundleIO.sha(bundle)).put("bytes",bundle.length()))
        }
    }

    @Synchronized fun hasWork(): Boolean {
        if(current!=null)return true
        val c=ctx ?: return false
        return root(c).listFiles()?.any { File(it,"sealed.json").isFile && !File(it,"delivered.json").isFile } ?: false
    }
    fun connect(host: String,port: Int,token: String,teacherId: String) { endpoint=Endpoint(host,port,token,teacherId);worker.execute { runCatching { deliver() } } }
    fun disconnect() { endpoint=null }
    private fun deliver() {
        val c=ctx ?: return;val ep=endpoint ?: return
        root(c).listFiles()?.filter { File(it,"pending.json").isFile && !File(it,"delivered.json").exists() }?.sortedBy { it.lastModified() }?.forEach { dir ->
            val job=JSONObject(File(dir,"pending.json").readText());val zip=File(dir,"delivery.zip")
            val destination=job.optString("destinationTeacherId")
            if(destination.isNotBlank() && destination!=ep.teacherId)return@forEach
            if(destination.isBlank()) { job.put("destinationTeacherId",ep.teacherId);LessonBundleIO.writeJson(File(dir,"pending.json"),job) }
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(ep.host,ep.port),5000);socket.soTimeout=120000
                    val input=DataInputStream(BufferedInputStream(socket.getInputStream()));val out=DataOutputStream(BufferedOutputStream(socket.getOutputStream(),65536))
                    out.writeUTF(JSONObject(job.toString()).put("token",ep.token).toString());out.flush()
                    val reply=JSONObject(input.readUTF());check(!reply.has("error")) { reply.optString("error") }
                    val offset=reply.getLong("offset");require(offset in 0..zip.length())
                    RandomAccessFile(zip,"r").use { f -> f.seek(offset);val b=ByteArray(65536);var sent=offset;var last=-1
                        while(true) { val n=f.read(b);if(n<0)break;check(endpoint==ep) { "연결 변경" };out.write(b,0,n);sent+=n
                            val pct=(sent*100/zip.length().coerceAtLeast(1)).toInt();if(pct/5!=last) { last=pct/5;status("선생님께 수업 자료 전송 중 · $pct%") }
                        }
                    };out.flush()
                    val ack=JSONObject(input.readUTF());check(ack.optString("sha256")==job.getString("sha256") && ack.optBoolean("complete")) { ack.optString("error","수신 확인 실패") }
                    LessonBundleIO.writeJson(File(dir,"delivered.json"),ack)
                    status("선생님 태블릿에 자료 전달 완료! 오늘 활동 수고했어요.")
                }
            } catch(e: Exception) { status("전송 대기 · ${e.message?.take(70) ?: "연결 확인 필요"}. 원본은 보관되어 있어요.");android.util.Log.w("LessonOutbox","전송 재시도",e) }
        }
    }
}
