package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Shared implementation for file-based tablet revision and its reproducible validation runner. */
object DeviceAudioRevision {
    const val VERSION="audio-only-large-v3"
    fun checked(root: File,entry: JSONObject): File {
        val f=File(root,entry.getString("path"));require(f.canonicalPath.startsWith(root.canonicalPath+File.separator))
        check(LessonBundleIO.sha(f)==entry.getString("sha256")) { "입력 해시 불일치: ${f.name}" };return f
    }
    fun features(c: Context,plan: JSONObject,item: JSONObject,range: JSONObject,work: File,progress: (String)->Unit): DeviceDiarization.Features {
        require(!plan.getBoolean("referenceLabelsExported") && !plan.getBoolean("transcriptsExported"))
        val external=c.getExternalFilesDir(null)!!
        val names=item.getJSONArray("names").let { a->(0 until a.length()).map { a.getString(it) } }
        val enrollment=item.getJSONArray("enrollment").let { a->(0 until a.length()).map { i->a.getJSONArray(i).let { b->(0 until b.length()).map { checked(external,b.getJSONObject(it)) } } } }
        val models=plan.getJSONArray("speakerModels").let { a->(0 until a.length()).map { checked(c.filesDir,a.getJSONObject(it)) } }
        return DeviceDiarization.extract(c,checked(external,item.getJSONObject("audio")),enrollment,names,models,work,range.getLong("s"),range.getLong("e"),progress)
    }
    fun calibrate(c: Context,root: File,progress: (String)->Unit) {
        val file=File(root,"device_plan.json");val plan=JSONObject(file.readText());val hash=LessonBundleIO.sha(file)
        require(plan.getString("version")==DeviceDiarization.VERSION)
        val items=plan.getJSONArray("items");val policies=plan.getJSONArray("policyCandidates")
        for(i in 0 until items.length()) {
            val item=items.getJSONObject(i);if(item.getString("role")=="report")continue
            val id=item.getString("fixture");require(id.matches(Regex("[a-zA-Z0-9_-]+")))
            val ranges=item.getJSONArray("ranges")
            for(r in 0 until ranges.length()) {
                val namespace=plan.optString("calibrationOutput","calibration");require(namespace.matches(Regex("[a-zA-Z0-9_-]+")))
                val work=File(root,"$namespace/$id/range_$r").apply { mkdirs() };val output=File(work,"predictions.json")
                if(output.isFile) { check(JSONObject(output.readText()).getString("planSha256")==hash);continue }
                val f=features(c,plan,item,ranges.getJSONObject(r),File(root,"calibration/$id/range_$r/features")) { progress("$id · ${r+1}/${ranges.length()} · $it") }
                val results=JSONArray()
                for(k in 0 until policies.length()) {
                    val p=policies.getJSONObject(k);progress("$id · 공통 정책 ${k+1}/${policies.length()} 계산")
                    results.put(DeviceDiarization.predict(f,DeviceDiarization.Policy.read(p)).put("policyId",p.getString("id")))
                }
                LessonBundleIO.writeJson(output,JSONObject().put("fixture",id).put("range",ranges.getJSONObject(r)).put("role",item.getString("role"))
                    .put("planSha256",hash).put("device",android.os.Build.MODEL).put("predictions",results))
            }
        }
    }
    fun revise(c: Context,root: File,item: JSONObject,progress: (String)->Unit): JSONObject =
        reviseAt(c,root,item,File(root,"reports/"+item.getString("fixture")),progress)
    fun reviseAt(c: Context,root: File,item: JSONObject,work: File,progress: (String)->Unit): JSONObject {
        require(item.getString("role")=="report")
        val planFile=File(root,"device_plan.json");val plan=JSONObject(planFile.readText())
        val selectedFile=File(root,"selected_policy.json");val selected=JSONObject(selectedFile.readText())
        check(selected.getString("devicePlanSha256")==LessonBundleIO.sha(planFile))
        require(selected.getString("selectedOn")=="development groups only")
        val id=item.getString("fixture");require(id.matches(Regex("[a-zA-Z0-9_-]+")))
        work.mkdirs()
        val fingerprint=VERSION+":"+LessonBundleIO.sha(planFile)+":"+LessonBundleIO.sha(selectedFile)+":"+id+":"+DeviceTranscription.VERSION+":"+LessonBundleIO.sha(File(c.filesDir,"revision_models/whisper_large_v3_attention/manifest.json"))
        val cached=File(work,"native_source.json")
        if(cached.isFile)return JSONObject(cached.readText()).also { check(it.getString("inputFingerprint")==fingerprint) }
        val f=features(c,plan,item,item.getJSONArray("ranges").getJSONObject(0),File(work,"features"),progress)
        progress("두 음성 모델·군집·연속성으로 전체 화자 배정")
        val diarization=DeviceDiarization.predict(f,DeviceDiarization.Policy.read(selected.getJSONObject("policy")))
        LessonBundleIO.writeJson(File(work,"diarization.json"),diarization)
        val external=c.getExternalFilesDir(null)!!;val audio=checked(external,item.getJSONObject("audio"))
        val large=DeviceTranscription.run(c,audio,f.speech,diarization.getJSONArray("speakerTimingUtterances"),File(work,"asr"),progress)
        val ensemble=selected.optString("sttPolicy")==DeviceTranscriptEnsemble.VERSION
        val transcription=if(ensemble)DeviceTranscriptEnsemble.run(c,audio,large,diarization.getJSONArray("speakerTimingUtterances"),File(work,"ensemble"),progress) else large
        LessonBundleIO.writeJson(File(work,"transcription.json"),transcription)
        // Only session metadata/logs are copied. Old text, speaker assignments, shares and summaries are not inference inputs.
        val sourceFile=File(external,"completed_lessons/"+item.getString("sourceLesson")+"/source.json")
        require(sourceFile.canonicalPath.startsWith(File(external,"completed_lessons").canonicalPath+File.separator))
        val old=JSONObject(sourceFile.readText());require(DeviceRevisionInputs.educationStage(old)=="middle")
        val source=JSONObject()
        for(key in listOf("reportSchema","reportCompleteFromStart","historicalImport","groupId","sessionId","topic","elapsedMs",
            "interventions","stages","recordingEnabled","audioPresent","educationStage"))if(old.has(key))source.put(key,old.get(key))
        if(old.optString("educationStage").isBlank())source.put("educationStage","middle")
            .put("educationStageProvenance","legacy structured sessionId")
        val uncertain=diarization.getLong("uncertainAssignedMs");val unknown=diarization.getLong("unknownSpeechMs");val speech=diarization.getLong("speechMs")
        val warnings=JSONArray().put("이번 수정본은 녹음과 등록 음성을 태블릿에서 새로 분석했습니다. 수정 전사문은 자동 분석의 입력으로 사용하지 않았습니다.")
            .put("발화 비율은 이름이 배정된 음성 시간의 합을 분모로 계산합니다. 확인 필요 음성은 ${unknown/1000}초이며, 전체 검출 음성 ${speech/1000}초와 구분합니다.")
            .put("이름 배정 시간 중 ${uncertain/1000}초는 두 모델의 일치나 점수 차이가 충분하지 않은 추정입니다. 비율에는 포함하되 해당 발언은 개인 평가 근거에서 제외합니다.")
            .put("동시 발화의 개별 목소리를 분리하는 기능은 없으며, 교사·안내 음성이 학생으로 잘못 배정될 가능성이 남아 있습니다. 자동 이름과 전사는 교사 확인이 필요합니다.")
            .put("주제 적합도와 AI 경고·개입은 수업 당시 저장된 로그입니다. 새 전사로 경고를 다시 판정한 결과가 아닙니다.")
            .put("발화량만으로 개인의 참여 태도를 평가하지 않습니다. 화자 또는 시각이 불확실한 발언은 개인 평가 근거에서 제외했습니다.")
        if(transcription.optInt("chunksWithoutUsableWordTiming")>0)
            warnings.put("일부 전사문은 단어 시각을 확인할 수 없어 화자 확인 필요로 남겼습니다. 해당 문장은 개인 평가 근거에서 제외했습니다.")
        source.put("roster",item.getJSONArray("names")).put("utterances",transcription.getJSONArray("utterances"))
            .put("talkMs",diarization.getJSONObject("talkMs")).put("speakerTimingUtterances",diarization.getJSONArray("speakerTimingUtterances"))
            .put("unknownSpeechMs",unknown).put("uncertainAssignedMs",uncertain).put("speechMs",speech).put("snapHistory",old.optJSONArray("snapHistory") ?: JSONArray()).put("slmSummaries",JSONArray())
            .put("overlapAnalysisUnavailable",true)
            .put("transcriptionNote",(if(ensemble)"Whisper large-v3와 SenseVoice로 태블릿에서 각각 인식한 뒤, 실제 후보 중 하나를 선택한 전사입니다." else "Whisper large-v3로 원음을 태블릿에서 새로 인식한 전사입니다.")+" 두 음성 모델·음성 군집·발화 연속성으로 화자를 대조했습니다. †는 화자 확인이 필요한 구간이며 개인 평가 근거에서 제외합니다. 수업 당시 원문으로 되돌린 문장은 없습니다.")
            .put("reportVariant","revised").put("studentFeedbackRequested",true).put("inputFingerprint",fingerprint).put("nativeVersion",VERSION)
            .put("nativeDevice",android.os.Build.MODEL).put("dataWarnings",warnings).put("reanalysisBlockedReason","")
            .put("reportMethodNote","녹음의 음성 인식과 화자 분석을 모두 태블릿에서 다시 실행한 수정본입니다. 등록 음성 대조, 음성 군집과 발화 연속성을 함께 검토했습니다. 전사와 이름은 자동 분석 결과입니다.")
            .put("referenceTextUsed",false).put("referenceSpeakerLabelsUsed",false).put("globalSpeakerPolicy",selected.getJSONObject("policy"))
        LessonBundleIO.writeJson(cached,source);return source
    }

}
