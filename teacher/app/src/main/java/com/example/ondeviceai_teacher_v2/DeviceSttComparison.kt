package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Fixed first range of each predeclared split, independent acoustic hypotheses, optional ID-only E4B. */
object DeviceSttComparison {
    fun run(c: Context,root: File,progress: (String)->Unit) {
        val planFile=File(root,"device_plan.json");val plan=JSONObject(planFile.readText());val items=plan.getJSONArray("items")
        val candidates=JSONArray();var id=0
        for(i in 0 until items.length()) {
            val item=items.getJSONObject(i);if(item.getString("role")=="report")continue
            val fixture=item.getString("fixture");require(fixture.matches(Regex("[a-zA-Z0-9_-]+")))
            val work=File(root,"stt_comparison/$fixture").apply { mkdirs() }
            val speech=JSONObject(File(root,"calibration/$fixture/range_0/features/speech.json").readText()).getJSONArray("spans")
            val spans=(0 until speech.length()).map { speech.getJSONObject(it).let { r->DeviceDiarization.Span(r.getLong("s"),r.getLong("e")) } }
            val wave=DeviceAudioRevision.checked(c.getExternalFilesDir(null)!!,item.getJSONObject("audio"))
            val large=DeviceTranscription.run(c,wave,spans,JSONArray(),File(work,"large")) { progress("$fixture · $it") }
            LessonBundleIO.writeJson(File(work,"large.json"),large)
            val raw=large.getJSONArray("rawAsr")
            val model=File(c.filesDir,"revision_models/sensevoice")
            val modelHash=LessonBundleIO.sha(File(model,"model.int8.onnx"))+":"+LessonBundleIO.sha(File(model,"tokens.txt"))
            var sense: RevisionStt?=null
            try { RevisionWave(wave).use { w ->
                for(k in 0 until raw.length()) {
                    val row=raw.getJSONObject(k);val saved=File(work,"sense_$k.json")
                    val fingerprint=large.getString("fingerprint")+":"+modelHash+":"+row.getLong("s")+":"+row.getLong("e")
                    progress("$fixture · SenseVoice 독립 후보 ${k+1}/${raw.length()}")
                    val result=if(saved.isFile)JSONObject(saved.readText()).also { check(it.getString("fingerprint")==fingerprint) }
                        else {
                            if(sense==null)sense=RevisionStt(model,"sensevoice_ko_int8")
                            val r=sense!!.transcribe(w.readMs(row.getLong("s"),row.getLong("e")))
                            JSONObject().put("fingerprint",fingerprint).put("text",r.text).put("elapsedMs",r.elapsedMs).put("device",android.os.Build.MODEL)
                                .also { LessonBundleIO.writeJson(saved,it) }
                        }
                    candidates.put(JSONObject().put("id",id++).put("fixture",fixture).put("role",item.getString("role"))
                        .put("s",row.getLong("s")).put("e",row.getLong("e")).put("sp","확인 필요").put("speakerUncertain",true).put("ovl",0).put("extra",false)
                        .put("hypotheses",JSONArray().put(JSONObject().put("id","original").put("status","ok").put("text",row.getString("text")))
                            .put(JSONObject().put("id","sensevoice").put("status","ok").put("text",result.getString("text")))))
                }
            } } finally { sense?.release() }
        }
        val input=JSONObject().put("revisionCandidates",candidates).put("devicePlanSha256",LessonBundleIO.sha(planFile))
            .put("referenceTextUsed",false).put("device",android.os.Build.MODEL)
        LessonBundleIO.writeJson(File(root,"stt_comparison/candidates.json"),input)
        // All native acoustic models have been released before E4B is initialized.
        val selected=ReportAnalysis(c,progress).selectTranscription(File(root,"stt_comparison/slm").apply { mkdirs() },input)
        LessonBundleIO.writeJson(File(root,"stt_comparison/selected.json"),selected)
    }
}
