package com.example.ondeviceai_teacher_v2

import android.app.*
import android.content.*
import android.os.*
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap

/** Foreground local analysis, sequential groups, disk checkpoints survive process restarts. */
class ReportService: Service() {
    private val worker=Executors.newSingleThreadExecutor()
    private val queued=ConcurrentHashMap.newKeySet<String>()
    @Volatile private var latestStartId=0
    private var wake: PowerManager.WakeLock?=null
    private var batchLabel: String?=null
    private fun renewWake() { wake?.let { if(it.isHeld)it.release();it.acquire(2*60*60*1000L) } }
    private fun batchProgress(message: String) {
        val label=batchLabel ?: return
        val state=ReportBatch.stateFile(this);ReportBatch.check(state)
        ReportBatch.update(state,"running","$label · $message")
    }
    private fun runBatch() {
        val plan=ReportBatch.plan(this) ?: return
        ReportBatch.execute(LessonRepository.root(this),plan,ReportBatch.stateFile(this)) { dir,revised,label ->
            batchLabel=label;renewWake()
            try { if(revised)revise(dir) else original(dir) }
            catch(e: ReportBatch.Paused) { throw e }
            catch(e: Throwable) {
                if(!revised)LessonBundleIO.writeJson(File(dir,"report_status.json"),JSONObject().put("state","error").put("message",e.message))
                throw e
            } finally { batchLabel=null }
        }
    }
    companion object {
        const val RENDER_VERSION=3
        fun batch(c: Context,start: Boolean=true) {
            if(ReportBatch.plan(c)==null)return
            if(start)ReportBatch.update(ReportBatch.stateFile(c),"running","전체 분석 준비 중",true)
            c.startForegroundService(Intent(c,ReportService::class.java).putExtra("batch",true))
        }
        fun revise(c: Context,dir: File) {
            c.startForegroundService(Intent(c,ReportService::class.java).putExtra("dir",dir.name).putExtra("revised",true))
        }
        fun enqueue(c: Context,dir: File) {
            if(File(dir,"report_complete.json").isFile)return // Completed originals are immutable, including older renderer versions.
            c.startForegroundService(Intent(c,ReportService::class.java).putExtra("dir",dir.name))
        }
    }
    private fun revise(dir: File) {
        val audioOnly=DeviceRevisionInputs.enabled(this)
        val version=if(audioOnly)DeviceRevisionInputs.version else ReportReanalysis.VERSION
        val fingerprint=runCatching { if(audioOnly)DeviceRevisionInputs.fingerprint(this,dir) else ReportReanalysis.fingerprint(this,dir) }.getOrNull()
        val job=ReportRevisions.job(dir,fingerprint,version)
        var wakeRenewed=SystemClock.elapsedRealtime()
        fun progress(message: String,state: String="running") {
            batchProgress(message)
            if(SystemClock.elapsedRealtime()-wakeRenewed>30*60*1000L) { renewWake();wakeRenewed=SystemClock.elapsedRealtime() }
            LessonBundleIO.writeJson(File(dir,"revision_status.json"),JSONObject().put("id",job.name).put("state",state).put("message",message).put("nativeVersion",version))
            getSystemService(NotificationManager::class.java).notify(806,notification(message))
        }
        try {
            check(File(dir,"report_complete.json").isFile) { "원문 보고서가 먼저 완성되어야 합니다" }
            val original=JSONObject(File(dir,"source.json").readText())
            progress("녹음·등록 음성 확인 중")
            val native=if(audioOnly)DeviceRevisionInputs.run(this,dir,job) { progress(it) }
                else ReportReanalysis.run(this,dir,job,original) { progress(it) }
            val analyzed=File(job,"analyzed.json")
            val cached=if(analyzed.isFile)JSONObject(analyzed.readText()) else null
            val result=if(cached!=null && ReportSummaryEvidence.reusable(native,cached))cached else ReportAnalysis(this) { progress(it) }.run(job,native).also { LessonBundleIO.writeJson(analyzed,it) }
            val report=LessonReport(result);val out=File(job,"report").apply { mkdirs() }
            progress("수정된 보고서 표·그래프 배치 중")
            val pdf=File(out,"수정된_수업보고서.pdf");val pages=ReportPdf(this).write(report.blocks(),pdf)
            ReportPdf.previews(pdf) { p,n->progress("수정된 보고서 페이지 확인 · $p/$n") }
            File(out,"STT_수정문.txt").writeText(report.utterances.joinToString("\n") { report.stt(it) })
            if(audioOnly)LessonBundleIO.writeJson(File(out,"음성_재분석_처리정보.json"),JSONObject().put("version",version)
                .put("device",Build.MODEL).put("referenceTextUsed",false).put("referenceSpeakerLabelsUsed",false)
                .put("policy",result.getJSONObject("globalSpeakerPolicy")).put("unknownSpeechMs",result.getLong("unknownSpeechMs")))
            else {
            val audit=result.getJSONArray("revisionAudit")
            File(out,"STT_원문_수정본_비교.txt").writeText((0 until audit.length()).joinToString("\n\n") { i->
                val a=audit.getJSONObject(i)
                "[${LessonReport.clock(a.getLong("s"))}]\n원문 ${a.getString("oldSpeaker")}: ${a.getString("original")}\n수정 ${a.getString("sp")}: ${a.optString("selectedText").ifBlank { if(a.getString("selected")=="B")a.getString("candidate") else a.getString("original") }}\n${a.optString("reason")}" })
            }
            ReportRevisions.publish(dir,job,pages)
            progress("수정된 보고서 $pages 쪽 · 원문 보고서 보존","complete")
        } catch(e: ReportBatch.Paused) { throw e }
          catch(e: Throwable) {
            android.util.Log.e("ReportService","재분석 실패",e)
            progress("재분석 실패: ${e.message ?: "다시 시도해 주세요"}","error")
        }
    }
    private fun original(dir: File) {
        if(File(dir,"report_complete.json").exists())return
        fun progress(s: String) {
            batchProgress(s)
            LessonBundleIO.writeJson(File(dir,"report_status.json"),JSONObject().put("state","running").put("message",s))
            getSystemService(NotificationManager::class.java).notify(806,notification(s))
        }
        val source=JSONObject(File(dir,"source.json").readText())
        val analyzed=File(dir,"analyzed.json")
        val result=if(analyzed.isFile)JSONObject(analyzed.readText()) else ReportAnalysis(this,::progress).run(dir,source).also { LessonBundleIO.writeJson(analyzed,it) }
        progress("보고서 표·그래프 배치 중")
        val report=LessonReport(result);val out=File(dir,"report").apply { mkdirs() }
        val pdf=File(out,"수업종료_보고서.pdf");val raw=File(out,"STT_원문_수업중요약포함.pdf")
        val pages=ReportPdf(this).write(report.blocks(),pdf)
        ReportPdf.previews(pdf) { p,n -> progress("보고서 페이지 확인 · $p/$n") }
        ReportPdf(this).write(report.rawBlocks(),raw)
        ReportPdf.previews(raw)
        File(out,"STT_원문.txt").writeText(report.utterances.joinToString("\n") { report.stt(it) })
        File(out,"수업중_저장요약.txt").writeText(report.summaries.joinToString("\n\n") { "[${LessonReport.clock(it.first)}] ${it.second}" })
        LessonBundleIO.writeJson(File(dir,"report_complete.json"),JSONObject().put("rendererVersion",RENDER_VERSION).put("pages",pages).put("createdAt",System.currentTimeMillis()).put("pdf",pdf.name))
        LessonBundleIO.writeJson(File(dir,"report_status.json"),JSONObject().put("state","complete").put("message","PDF $pages 쪽 · 전체 페이지 이미지 생성 완료"))
        GroupStore.applyReport(report.g,result.optString("sessionId"))
    }
    override fun onBind(intent: Intent?)=null
    override fun onCreate() {
        super.onCreate()
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("lesson_report","수업 보고서",NotificationManager.IMPORTANCE_LOW))
        startForeground(806,notification("수업 자료 분석 준비"))
        wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Teacher:report").apply { acquire(2*60*60*1000L) }
    }
    private fun notification(text: String)=Notification.Builder(this,"lesson_report").setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("수업 보고서 만들기").setContentText(text).setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this,0,Intent(this,ReportActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        latestStartId=startId
        if(intent?.getBooleanExtra("batch",false)==true) {
            if(queued.add("__batch__"))worker.execute {
                try { runBatch() }
                catch(e: Throwable) { ReportBatch.update(ReportBatch.stateFile(this),"error","전체 분석 오류: ${e.message}") }
                finally { queued.remove("__batch__");if(queued.isEmpty())stopSelf(latestStartId) }
            }
            return START_REDELIVER_INTENT
        }
        val name=intent?.getStringExtra("dir")
        val dirs=if(name==null)LessonRepository.list(this).filterNot { File(it,"report_complete.json").exists() } else LessonRepository.list(this).filter { it.name==name }
        if(dirs.isEmpty()) { stopSelf(startId);return START_NOT_STICKY }
        val revision=intent?.getBooleanExtra("revised",false)==true
        dirs.forEach { dir -> if(queued.add(dir.name))worker.execute {
            try {
                if(revision) { revise(dir);return@execute }
                renewWake();original(dir)
            } catch(e: Throwable) {
                android.util.Log.e("ReportService","보고서 생성 실패",e)
                LessonBundleIO.writeJson(File(dir,"report_status.json"),JSONObject().put("state","error").put("message",e.message ?: "분석 실패 · 다시 시도해 주세요"))
            } finally {
                queued.remove(dir.name)
                if(queued.isEmpty())stopSelf(latestStartId)
            }
        } }
        return START_REDELIVER_INTENT
    }
    override fun onDestroy() { worker.shutdown();wake?.let { if(it.isHeld)it.release() };super.onDestroy() }
}
