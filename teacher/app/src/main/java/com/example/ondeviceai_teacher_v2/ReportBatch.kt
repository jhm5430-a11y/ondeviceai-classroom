package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A disk-backed, explicitly selected set of lessons. Completed artifacts are the checkpoints. */
object ReportBatch {
    class Paused: RuntimeException("전체 분석 일시정지")
    fun planFile(c: Context)=File(c.getExternalFilesDir(null),"report_batch_plan.json")
    fun stateFile(c: Context)=File(c.getExternalFilesDir(null),"report_batch_state.json")
    fun plan(c: Context)=runCatching { JSONObject(planFile(c).readText()).getJSONArray("items") }.getOrNull()
    @Synchronized fun state(file: File)=runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
    @Synchronized fun update(file: File,status: String,message: String,resetPause: Boolean=false) {
        val o=state(file).put("state",status).put("message",message).put("updatedAt",System.currentTimeMillis())
        if(resetPause)o.put("pauseRequested",false)
        LessonBundleIO.writeJson(file,o)
    }
    @Synchronized fun pause(c: Context) {
        val f=stateFile(c);LessonBundleIO.writeJson(f,state(f).put("pauseRequested",true).put("message","현재 처리 구간이 끝나면 잠시 멈춥니다."))
    }
    fun check(file: File) { if(state(file).optBoolean("pauseRequested"))throw Paused() }
    fun contains(c: Context,dir: File): Boolean=plan(c)?.let { a -> (0 until a.length()).any { a.getJSONObject(it).optString("dir")==dir.name } } ?: false
    fun shouldResume(c: Context)=plan(c)!=null && state(stateFile(c)).optString("state")=="running" && !state(stateFile(c)).optBoolean("pauseRequested")
    fun directory(root: File,item: JSONObject): File {
        val name=item.getString("dir");require(name.matches(Regex("[A-Za-z0-9_-]+"))) { "수업 경로가 올바르지 않습니다" }
        return File(root,name)
    }
    /** One item failing never discards the rest. A pause escapes only between safe checkpoints. */
    fun execute(root: File,items: JSONArray,state: File,process: (File,Boolean,String)->Unit) {
        var completed=0;var limited=0;var failed=0
        try {
            for(i in 0 until items.length()) {
                check(state)
                val item=items.getJSONObject(i);val label=item.getString("label")
                try {
                    val dir=directory(root,item)
                    require(File(dir,"source.json").isFile) { "수업 자료가 없습니다" }
                    update(state,"running","${i+1}/${items.length()} · $label")
                    if(!File(dir,"report_complete.json").isFile)process(dir,false,label)
                    require(File(dir,"report_complete.json").isFile) { "원문 보고서 생성 실패" }
                    check(state)
                    if(item.optBoolean("revision")) {
                        if(ReportRevisions.latest(dir)==null)process(dir,true,label)
                        require(ReportRevisions.latest(dir)!=null) { "수정본 생성 실패" }
                        completed++
                    } else limited++
                    LessonBundleIO.writeJson(File(dir,"batch_result.json"),JSONObject().put("state",if(item.optBoolean("revision"))"complete" else "limited").put("note",item.optString("note")))
                } catch(e: Paused) { throw e }
                  catch(e: Throwable) {
                    failed++
                    runCatching { LessonBundleIO.writeJson(File(directory(root,item),"batch_result.json"),JSONObject().put("state","error").put("message",e.message)) }
                }
            }
            update(state,if(failed==0)"complete" else "needs_review","전체 처리 종료 · 원문·수정본 $completed · 원문만 $limited · 오류 $failed")
        } catch(e: Paused) { update(state,"paused","전체 분석을 잠시 멈췄습니다. 시작/이어하기로 계속할 수 있습니다.") }
    }
}
