package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import kotlin.concurrent.thread

/** Authenticated binary upload, independent from dashboard messages; at most two open files. */
class LessonInbox(private val context: Context, private val onComplete: (File)->Unit = { ReportService.enqueue(context,it) }, private val authorize: (String)->String?) {
    private var server: ServerSocket?=null
    private val slots=Semaphore(2)
    private val active=ConcurrentHashMap.newKeySet<String>()
    private val sockets=ConcurrentHashMap.newKeySet<Socket>()
    val port: Int get()=server?.localPort ?: 0
    fun start() {
        val ss=ServerSocket(0);server=ss
        thread(name="lesson-inbox") { while(!ss.isClosed) {
            try { val socket=ss.accept()
                if(!slots.tryAcquire()) { socket.close();continue }
                sockets.add(socket)
                thread(name="lesson-receive") { try { receive(socket) } finally { sockets.remove(socket);slots.release() } }
            } catch(e: Exception) { if(!ss.isClosed)android.util.Log.w("LessonInbox","수신 오류",e) }
        } }
    }
    fun stop() { runCatching { server?.close() };sockets.forEach { runCatching { it.close() } } }
    private fun receive(socket: Socket) { socket.use {
        socket.soTimeout=120000
        val input=DataInputStream(BufferedInputStream(socket.getInputStream(),65536));val output=DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        var key: String?=null
        try {
            val request=JSONObject(input.readUTF());val token=request.getString("token")
            val device=authorize(token) ?: error("승인되지 않은 연결")
            val id=request.getString("id");require(id.matches(Regex("[a-f0-9-]{36}")))
            val sha=request.getString("sha256");require(sha.matches(Regex("[a-f0-9]{64}")))
            val size=request.getLong("bytes");require(size in 1..LessonBundleIO.MAX_BYTES)
            // Device-bound namespace prevents one approved device overwriting another's session.
            val name=java.security.MessageDigest.getInstance("SHA-256").digest(device.toByteArray()).take(8).joinToString("") { "%02x".format(it.toInt() and 255) }+"_"+id
            require(active.add(name)) { "이미 수신 중" };key=name
            val root=LessonRepository.root(context);val final=File(root,name)
            val partial=File(root,".$name.$sha.part")
            val old=File(final,"receipt.json").takeIf { it.isFile }?.let { JSONObject(it.readText()) }
            if(old!=null)require(old.getString("sha256")==sha) { "같은 수업 ID의 자료가 다릅니다" }
            val offset=if(old!=null)size else partial.length().coerceAtMost(size)
            output.writeUTF(JSONObject().put("offset",offset).toString());output.flush()
            if(old==null) {
                require(root.usableSpace>size-offset+size+32*1024*1024) { "교사 태블릿 저장 공간 부족" }
                RandomAccessFile(partial,"rw").use { f -> f.setLength(offset);f.seek(offset);val b=ByteArray(65536);var remaining=size-offset
                    while(remaining>0) { require(authorize(token)==device) { "승인이 해제되었습니다" };val n=input.read(b,0,minOf(b.size.toLong(),remaining).toInt());if(n<0)throw EOFException();f.write(b,0,n);remaining-=n }
                    f.fd.sync()
                }
                if(LessonBundleIO.sha(partial)!=sha) { partial.delete();error("전송 무결성 검사 실패 · 처음부터 다시 전송") }
                val staging=File(root,".$name.extract");if(staging.exists())staging.deleteRecursively()
                val manifest=LessonBundleIO.unpack(partial,staging)
                try {
                    require(manifest.getString("id")==id && manifest.getString("deviceId")==device)
                    require(manifest.getString("groupId")==request.getString("groupId"))
                    LessonRepository.buildSource(staging)
                    LessonBundleIO.writeJson(File(staging,"receipt.json"),JSONObject().put("complete",true).put("sha256",sha).put("receivedAt",System.currentTimeMillis()))
                    check(staging.renameTo(final));partial.delete()
                } catch(e: Exception) { staging.deleteRecursively();throw e }
            }
            output.writeUTF(File(final,"receipt.json").readText());output.flush()
            onComplete(final)
        } catch(e: Exception) {
            android.util.Log.w("LessonInbox","자료 수신 보류",e)
            runCatching { output.writeUTF(JSONObject().put("error",e.message ?: "전송 실패").toString());output.flush() }
        } finally { key?.let { active.remove(it) } }
    } }
}

object LessonRepository {
    fun root(c: Context)=File(c.getExternalFilesDir(null),"completed_lessons").apply { mkdirs() }
    fun list(c: Context): List<File> = root(c).listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && File(it,"source.json").isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()
    /** Reads one completed group's complete disk journal. Never populates bounded dashboard history. */
    fun buildSource(dir: File): JSONObject {
        val m=JSONObject(File(dir,"manifest.json").readText())
        val topicSamples=JSONArray();val spans=JSONArray();val us=JSONArray();val snaps=JSONArray();val sums=JSONArray();val ivs=JSONArray();var stages=JSONArray();val talk=JSONObject()
        var stage="";var index=-999;var elapsed=m.optLong("durationMs")
        var topic=m.optString("topic");var roster=m.getJSONArray("roster")
        val seenIv=HashSet<String>()
        require(File(dir,"events.jsonl").length()<=64L*1024*1024) { "수업 텍스트 자료가 너무 큽니다" }
        File(dir,"events.jsonl").useLines { lines -> lines.forEach { line ->
            require(line.length<2*1024*1024);val o=JSONObject(line)
            when(o.optString("t")) {
                "topicSample" -> topicSamples.put(o)
                "overlapSpan" -> spans.put(o)
                "hello" -> { topic=o.optString("topic",topic);roster=o.optJSONArray("roster") ?: roster }
                "utt" -> { us.put(o);val sp=o.optString("sp");talk.put(sp,talk.optLong(sp)+(o.optLong("e")-o.optLong("s")).coerceAtLeast(0));elapsed=maxOf(elapsed,o.optLong("e")) }
                "snap" -> {
                    snaps.put(o);elapsed=maxOf(elapsed,o.optLong("ms"))
                    val next=o.optString("stage");val idx=o.optInt("stageIdx")
                    if(next!=stage || idx!=index) { stages.put(JSONObject().put("ms",if(stages.length()==0)0 else o.optLong("ms")).put("index",idx).put("name",next));stage=next;index=idx }
                }
                "slm" -> if(o.optString("kind")=="sum") sums.put(o)
                "iv" -> {
                    val key="${o.optLong("ms")}|${o.optString("funcKo")}|${o.optString("level")}|${o.optString("why")}"
                    if(seenIv.add(key))ivs.put(o)
                }
            }
        } }
        val guides=(0 until ivs.length()).map { ivs.getJSONObject(it) }
            .filter { it.optString("level")=="GUIDE" && it.optString("stage").isNotBlank() }
            .sortedBy { it.optLong("ms") }
        if(guides.isNotEmpty()) {
            stages=JSONArray()
            if(guides.first().optLong("ms")>0)stages.put(JSONObject().put("ms",0).put("index",-1).put("name","준비(첫 안내 전)"))
            var previous=""
            guides.forEachIndexed { i,o -> val name=o.getString("stage")
                if(name!=previous) { stages.put(JSONObject().put("ms",o.optLong("ms")).put("index",i).put("name",name));previous=name }
            }
        }
        val source=JSONObject().put("reportSchema",2).put("reportCompleteFromStart",true).put("groupId",m.getString("groupId"))
            .put("settings",m.optJSONObject("settings") ?: JSONObject()).put("sessionId",m.getString("sessionId")).put("roster",roster).put("topic",topic).put("elapsedMs",elapsed)
            .put("topicSamples",topicSamples).put("overlapSpans",spans).put("utterances",us).put("snapHistory",snaps).put("slmSummaries",sums).put("interventions",ivs).put("stages",stages)
            .put("talkMs",talk).put("recordingEnabled",m.optBoolean("recordingEnabled")).put("audioPresent",m.optBoolean("audioPresent"))
        LessonBundleIO.writeJson(File(dir,"source.json"),source);return source
    }
}
