package com.example.ondeviceai_teacher_v2

import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Original artifacts never move or change. Only an atomically published pointer selects a completed revision. */
object ReportRevisions {
    fun latest(dir: File): File? = runCatching {
        val id=JSONObject(File(dir,"revision_latest.json").readText()).getString("id")
        require(id.matches(Regex("[a-f0-9-]{36}")))
        File(dir,"revisions/$id").takeIf { File(it,"complete.json").isFile }
    }.getOrNull()
    fun status(dir: File)=runCatching { JSONObject(File(dir,"revision_status.json").readText()) }.getOrNull()
    @Synchronized fun job(dir: File, expectedFingerprint: String? = null,nativeVersion: String=ReportReanalysis.VERSION): File {
        val state=status(dir);val old=state?.optString("id")
        if(old!=null && old.matches(Regex("[a-f0-9-]{36}")) &&
            state.optString("nativeVersion",ReportReanalysis.VERSION)==nativeVersion) {
            val f=File(dir,"revisions/$old")
            val input=File(f,"input.json")
            val compatible=!input.isFile || runCatching {
                val fingerprint=JSONObject(input.readText()).getString("fingerprint")
                fingerprint.startsWith(nativeVersion+":") && (expectedFingerprint==null || fingerprint==expectedFingerprint)
            }.getOrDefault(false)
            if(f.isDirectory && !File(f,"complete.json").exists() && compatible)return f
        }
        return File(dir,"revisions/${UUID.randomUUID()}").apply { mkdirs() }
    }
    fun publish(dir: File,job: File,pages: Int) {
        check(job.parentFile==File(dir,"revisions") && File(job,"report/수정된_수업보고서.pdf").isFile)
        LessonBundleIO.writeJson(File(job,"complete.json"),JSONObject().put("pages",pages).put("createdAt",System.currentTimeMillis()))
        LessonBundleIO.writeJson(File(dir,"revision_latest.json"),JSONObject().put("id",job.name))
    }
}
