package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Build audio-only inputs from any newly received lesson, on the device itself. */
object DeviceRevisionInputs {
    val version get()=DeviceAudioRevision.VERSION+"/"+DeviceDiarization.VERSION+"/"+DeviceTranscription.VERSION
    fun config(c: Context)=File(c.filesDir,"revision_models/audio_revision_policy.json")
    fun enabled(c: Context)=config(c).isFile
    internal fun educationStage(source: JSONObject): String {
        // Explicit metadata always wins; legacy imports used a structured session label.
        val explicit=source.optString("educationStage").trim()
        if(explicit.isNotEmpty())return explicit
        return if(Regex("중등_[0-9]+차_(준)?실증_[0-9]+모둠").matches(source.optString("sessionId")))"middle" else ""
    }
    fun unavailable(c: Context,dir: File,source: JSONObject): String? {
        if(educationStage(source)!="middle")return "이 수정 방식은 현재 중등 자료에서 검증했습니다."
        if(!File(dir,"audio/session.wav").isFile)return "원본 녹음이 필요합니다."
        if(!File(dir,"enrollment/names.txt").isFile)return "화자 등록 음성이 필요합니다."
        if(!config(c).isFile)return "검증된 공통 화자 설정이 필요합니다."
        if(!File(c.filesDir,"revision_models/whisper_large_v3_attention/manifest.json").isFile)return "대형 음성 인식 모델이 필요합니다."
        return null
    }
    fun fingerprint(c: Context,dir: File): String {
        val enrollment=File(dir,"enrollment").listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()
        val ensemble=JSONObject(config(c).readText()).optString("sttPolicy")==DeviceTranscriptEnsemble.VERSION
        val secondary=if(ensemble)listOf("model.int8.onnx","tokens.txt").joinToString { LessonBundleIO.sha(File(c.filesDir,"revision_models/sensevoice/$it")) } else "none"
        return version+":"+secondary+":"+LessonBundleIO.sha(config(c))+":"+LessonBundleIO.sha(File(c.filesDir,"revision_models/whisper_large_v3_attention/manifest.json"))+":"+LessonBundleIO.sha(File(dir,"source.json"))+":"+LessonBundleIO.sha(File(dir,"audio/session.wav"))+
            ":"+enrollment.joinToString { it.name+":"+LessonBundleIO.sha(it) }
    }
    private fun displayName(name: String)=when(name.trim()) { "ㅇㄴㄴ성"->"인성";"깆하준"->"김하준";"최해"->"최해인";else->name.trim() }
    fun prepare(c: Context,dir: File,job: File): JSONObject {
        val external=c.getExternalFilesDir(null)!!;val source=JSONObject(File(dir,"source.json").readText())
        unavailable(c,dir,source)?.let { error(it) }
        require(dir.canonicalFile.parentFile==File(external,"completed_lessons").canonicalFile)
        val configuration=JSONObject(config(c).readText());require(configuration.getString("version")==DeviceDiarization.VERSION)
        val fingerprint=fingerprint(c,dir);val input=File(job,"input.json")
        if(input.isFile)check(JSONObject(input.readText()).getString("fingerprint")==fingerprint)
        else LessonBundleIO.writeJson(input,JSONObject().put("fingerprint",fingerprint))
        fun entry(f: File)=JSONObject().put("path",f.relativeTo(external).path).put("sha256",LessonBundleIO.sha(f))
        val roster=source.getJSONArray("roster");val original=(0 until roster.length()).map { roster.getString(it) }
        val enrolled=File(dir,"enrollment/names.txt").readLines();val clips=File(dir,"enrollment").listFiles() ?: error("등록 음성이 없습니다")
        val enrollment=JSONArray(original.map { n ->
            val index=enrolled.indexOf(n);require(index>=0) { "등록 이름을 확인해 주세요: $n" }
            val slot=index+1;val files=clips.filter { it.name=="enroll_$slot.wav" || it.name.matches(Regex("enroll_${slot}_[0-9]+\\.wav")) }.sortedBy { it.name }
            require(files.isNotEmpty()) { "등록 음성이 없습니다: $n" };JSONArray(files.map { entry(it) })
        })
        val audio=File(dir,"audio/session.wav");val duration=RevisionWave(audio).use { it.durationMs }
        val item=JSONObject().put("fixture","lesson").put("role","report").put("sourceLesson",dir.name).put("names",JSONArray(original.map(::displayName)))
            .put("audio",entry(audio)).put("enrollment",enrollment).put("ranges",JSONArray().put(JSONObject().put("s",0).put("e",duration)))
        val plan=JSONObject().put("version",DeviceDiarization.VERSION).put("referenceLabelsExported",false).put("transcriptsExported",false)
            .put("speakerModels",configuration.getJSONArray("speakerModels")).put("items",JSONArray().put(item))
        val planFile=File(job,"device_plan.json");LessonBundleIO.writeJson(planFile,plan)
        LessonBundleIO.writeJson(File(job,"selected_policy.json"),JSONObject().put("version",DeviceDiarization.VERSION)
            .put("devicePlanSha256",LessonBundleIO.sha(planFile)).put("runtimeInputFingerprint",fingerprint).put("policy",configuration.getJSONObject("policy"))
            .put("selectedOn","development groups only").put("sttPolicy",configuration.optString("sttPolicy","large")).put("calibrationProvenance",configuration.getJSONObject("calibrationProvenance")))
        return item
    }
    fun run(c: Context,dir: File,job: File,progress: (String)->Unit): JSONObject {
        val item=prepare(c,dir,job)
        return DeviceAudioRevision.reviseAt(c,job,item,job,progress)
    }
}
