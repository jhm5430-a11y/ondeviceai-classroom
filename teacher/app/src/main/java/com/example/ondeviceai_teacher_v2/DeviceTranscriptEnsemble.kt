package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Copy one of two fresh acoustic hypotheses exactly; reference text is never an input. */
object DeviceTranscriptEnsemble {
    const val VERSION="large-sense-id-only-v1"
    fun run(c: Context,wave: File,large: JSONObject,timing: JSONArray,work: File,progress: (String)->Unit): JSONObject {
        work.mkdirs();val raw=large.getJSONArray("rawAsr");val rows=JSONArray();val senseRows=ArrayList<JSONObject>()
        val model=File(c.filesDir,"revision_models/sensevoice")
        val fingerprint=VERSION+":"+large.getString("fingerprint")+":"+LessonBundleIO.sha(File(model,"model.int8.onnx"))+":"+LessonBundleIO.sha(File(model,"tokens.txt"))
        var recognizer: RevisionStt?=null
        try { RevisionWave(wave).use { wav ->
            for(i in 0 until raw.length()) {
                val original=raw.getJSONObject(i);val s=original.getLong("s");val e=original.getLong("e")
                progress("SenseVoice 독립 음성 인식 · ${i+1}/${raw.length()}")
                val file=File(work,"sense_$i.json")
                val row=if(file.isFile)JSONObject(file.readText()).also { check(it.getString("fingerprint")==fingerprint && it.getLong("s")==s && it.getLong("e")==e) }
                    else {
                        if(recognizer==null)recognizer=RevisionStt(model,"sensevoice_ko_int8")
                        val result=recognizer!!.transcribe(wav.readMs(s,e))
                        JSONObject().put("fingerprint",fingerprint).put("s",s).put("e",e).put("text",result.text)
                            .put("tokens",JSONArray(result.tokens)).put("timestamps",JSONArray(result.timestamps)).put("durations",JSONArray(result.durations))
                            .put("elapsedMs",result.elapsedMs).put("device",android.os.Build.MODEL).also { LessonBundleIO.writeJson(file,it) }
                    }
                senseRows.add(row)
                rows.put(JSONObject().put("id",i).put("s",s).put("e",e).put("sp","확인 필요").put("speakerUncertain",true).put("ovl",0).put("extra",false)
                    .put("hypotheses",JSONArray().put(JSONObject().put("id","original").put("status","ok").put("text",original.getString("text")))
                        .put(JSONObject().put("id","sensevoice").put("status","ok").put("text",row.getString("text")))))
            }
        } } finally { recognizer?.release() }
        val input=JSONObject().put("revisionCandidates",rows).put("referenceTextUsed",false).put("inputFingerprint",fingerprint)
        val decision=ReportAnalysis(c,progress).selectTranscription(File(work,"selection").apply { mkdirs() },input)
        LessonBundleIO.writeJson(File(work,"selection.json"),decision)
        val audit=decision.getJSONArray("revisionAudit");val choices=(0 until audit.length()).map { audit.getJSONObject(it) }.associateBy { it.getInt("id") }
        val selectedRaw=JSONArray();val words=ArrayList<DeviceTranscription.Word>();var changed=0;var noTiming=0
        for(i in 0 until raw.length()) {
            val selected=choices.getValue(i);val useSense=selected.getString("selected")=="sensevoice"
            val r=if(useSense)senseRows[i] else raw.getJSONObject(i)
            check(r.getString("text")==selected.getString("selectedText"))
            if(useSense)changed++
            val t=r.getJSONArray("tokens");val a=r.getJSONArray("timestamps");val d=r.getJSONArray("durations")
            val part=DeviceTranscription.words(r.getString("text"),(0 until t.length()).map { t.getString(it) },
                (0 until a.length()).map { a.getDouble(it).toFloat() },(0 until d.length()).map { d.getDouble(it).toFloat() },DeviceTranscription.Chunk(r.getLong("s"),r.getLong("e")))
            if(part.any { !it.aligned })noTiming++
            words.addAll(part);selectedRaw.put(JSONObject(r.toString()).put("selectedEngine",if(useSense)"sensevoice_ko_int8" else "whisper_large_v3_ko_int8"))
        }
        val utterances=DeviceTranscription.attribute(words,timing)
        check((0 until selectedRaw.length()).joinToString("") { selectedRaw.getJSONObject(it).getString("text") }.filterNot { it.isWhitespace() }==
            (0 until utterances.length()).joinToString("") { utterances.getJSONObject(it).getString("text") }.filterNot { it.isWhitespace() })
        return JSONObject(large.toString()).put("version",VERSION).put("fingerprint",fingerprint).put("utterances",utterances)
            .put("baseRawAsr",raw).put("rawAsr",selectedRaw).put("ensembleAudit",audit).put("senseSelectedChunks",changed).put("chunksWithoutUsableWordTiming",noTiming)
            .put("elapsedMs",large.getLong("elapsedMs")+senseRows.sumOf { it.getLong("elapsedMs") }).put("referenceTextUsed",false).put("textPreservedDuringSpeakerAssignment",true)
    }
}
