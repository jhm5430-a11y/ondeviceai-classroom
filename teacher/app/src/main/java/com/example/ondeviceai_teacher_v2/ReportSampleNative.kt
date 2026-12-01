package com.example.ondeviceai_teacher_v2

import android.content.Context
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/** File-only tablet inference. The profile contains session-1-trained weights, never session-2 answers. */
object ReportSampleNative {
    const val VERSION="tablet-sense-profile-v1"
    private fun vector(a: JSONArray)=DoubleArray(a.length()) { a.getDouble(it) }
    internal fun probabilities(features: DoubleArray,profile: JSONObject): DoubleArray {
        val weights=profile.getJSONArray("coefficients");val bias=profile.getJSONArray("intercepts")
        val classes=profile.getJSONArray("classes")
        require(weights.length()==classes.length() && weights.length()==bias.length() && classes.length()>=3)
        val logits=DoubleArray(weights.length()) { i ->
            val w=vector(weights.getJSONArray(i));require(w.size==features.size)
            w.indices.sumOf { w[it]*features[it] }+bias.getDouble(i)
        }
        val top=logits.max();val values=logits.map { exp(it-top) };val total=values.sum()
        return DoubleArray(values.size).also { out ->
            require((0 until classes.length()).map { classes.getInt(it) }.sorted()==out.indices.toList())
            values.forEachIndexed { i,v -> out[classes.getInt(i)]=v/total }
        }
    }
    fun run(c: Context,fixture: File,job: File,source: JSONObject,progress: (String)->Unit): JSONObject {
        val manifest=JSONObject(File(fixture,"manifest.json").readText())
        require(manifest.getString("educationStage")=="middle" && manifest.getInt("reportCount")==1)
        val profile=JSONObject(File(fixture,"profile.json").readText())
        require(profile.getInt("trainSession")==1 && !profile.getBoolean("referenceOfTestUsed"))
        val names=(0 until profile.getJSONArray("names").length()).map { profile.getJSONArray("names").getString(it) }
        require(names==LessonReport(source).roster)
        val rows=manifest.getJSONArray("segments")
        require(rows.length()==source.getJSONArray("utterances").length())
        val files=manifest.getJSONArray("files")
        for(i in 0 until files.length()) {
            val f=files.getJSONObject(i);val file=File(fixture,f.getString("path"))
            require(file.canonicalPath.startsWith(fixture.canonicalPath+File.separator))
            check(LessonBundleIO.sha(file)==f.getString("sha256")) { "입력 파일 해시 불일치: ${file.name}" }
        }
        val models=manifest.getJSONArray("speakerModels")
        require(models.length()==2)
        val fingerprint=VERSION+":"+LessonBundleIO.sha(File(fixture,"manifest.json"))+":"+LessonBundleIO.sha(File(fixture,"profile.json"))
        val cached=File(job,"native_result.json")
        if(cached.isFile) return JSONObject(cached.readText()).also { check(it.getString("inputFingerprint")==fingerprint) }
        job.mkdirs();val units=File(job,"native_units").apply { mkdirs() }
        val features=Array(rows.length()) { arrayListOf<Double>() }
        for(m in 0 until models.length()) {
            val model=models.getJSONObject(m);val modelFile=File(c.filesDir,model.getString("path"))
            require(modelFile.canonicalPath.startsWith(c.filesDir.canonicalPath+File.separator))
            check(LessonBundleIO.sha(modelFile)==model.getString("sha256"))
            val extractor=SpeakerEmbeddingExtractor(config=SpeakerEmbeddingExtractorConfig(model=modelFile.absolutePath,numThreads=3,provider="cpu"))
            try {
                for(i in 0 until rows.length()) {
                    progress("화자 특징 ${m+1}/2 · ${i+1}/${rows.length()}")
                    val row=rows.getJSONObject(i);val file=File(fixture,row.getString("path"))
                    val save=File(units,"embedding_${m}_$i.json")
                    val v=if(save.isFile) vector(JSONObject(save.readText()).also { check(it.getString("inputFingerprint")==fingerprint) }.getJSONArray("vector")) else {
                        val start=System.currentTimeMillis()
                        val audio=RevisionWave(file).use { wav -> require(wav.samples<=16000*30);wav.readSamples(0,wav.samples.toInt()) }
                        val stream=extractor.createStream()
                        val raw=try { stream.acceptWaveform(audio,16000);stream.inputFinished();check(extractor.isReady(stream));extractor.compute(stream) }
                            finally { stream.release() }
                        val norm=sqrt(raw.sumOf { it.toDouble()*it });check(norm>0 && raw.all { it.isFinite() })
                        DoubleArray(raw.size) { raw[it]/norm }.also { out -> LessonBundleIO.writeJson(save,JSONObject()
                            .put("vector",JSONArray(out.toList())).put("elapsedMs",System.currentTimeMillis()-start)
                            .put("modelSha256",model.getString("sha256")).put("inputFingerprint",fingerprint)) }
                    }
                    v.forEach { features[i].add(it/sqrt(2.0)) }
                }
            } finally { extractor.release() }
        }
        val sttFolder=File(c.filesDir,"revision_models/sensevoice")
        for(name in listOf("model.int8.onnx","tokens.txt"))check(LessonBundleIO.sha(File(sttFolder,name))==manifest.getJSONObject("sttHashes").getString(name))
        val recognizer=RevisionStt(sttFolder,"sensevoice_ko_int8")
        val utterances=JSONArray();val audit=JSONArray();val talk=JSONObject()
        try {
            RevisionWave(File(fixture,"session.wav")).use { wav ->
                for(i in 0 until rows.length()) {
                    val row=rows.getJSONObject(i);val original=source.getJSONArray("utterances").getJSONObject(i)
                    require(row.getLong("s")==original.getLong("s") && row.getLong("e")==original.getLong("e"))
                    progress("SenseVoice 재전사 · ${i+1}/${rows.length()}")
                    val saved=File(units,"sense_$i.json")
                    val result=if(saved.isFile)JSONObject(saved.readText()).also { check(it.getString("inputFingerprint")==fingerprint) } else {
                        val start=System.currentTimeMillis();val parts=arrayListOf<String>();var s=row.getLong("s");val end=minOf(wav.durationMs,row.getLong("e"))
                        while(s<end) {
                            val e=minOf(end,s+6000);val audio=wav.readMs(maxOf(0,s-180),minOf(wav.durationMs,e+180))
                            if(audio.size>=4000)parts.add(recognizer.transcribe(audio).text.trim())
                            s=e
                        }
                        JSONObject().put("text",parts.filter { it.isNotBlank() }.joinToString(" "))
                            .put("elapsedMs",System.currentTimeMillis()-start).put("inputFingerprint",fingerprint)
                            .also { LessonBundleIO.writeJson(saved,it) }
                    }
                    val probability=probabilities(features[i].toDoubleArray(),profile)
                    val ranked=probability.indices.sortedByDescending { probability[it] };val best=ranked.first()
                    val margin=probability[best]-probability[ranked[1]]
                    val uncertain=margin<.08 || original.optInt("ovl")!=0 || row.getLong("e")-row.getLong("s")<500
                    val rawText=result.getString("text")
                    val accepted=RevisionTextEvidence.plausible(rawText,row.getLong("e")-row.getLong("s"))
                    val text=if(accepted)rawText else original.getString("text")
                    val u=JSONObject(original.toString()).put("sp",names[best]).put("text",text)
                        .put("speakerUncertain",uncertain).put("sttFallback",!accepted).put("evidenceId","u$i")
                    utterances.put(u);talk.put(names[best],talk.optLong(names[best])+row.getLong("e")-row.getLong("s"))
                    audit.put(JSONObject().put("id",i).put("s",row.getLong("s")).put("e",row.getLong("e"))
                        .put("oldSpeaker",original.getString("sp")).put("sp",names[best]).put("original",original.getString("text"))
                        .put("candidate",rawText).put("selectedText",text).put("speakerUncertain",uncertain).put("sttFallback",!accepted)
                        .put("probabilities",JSONArray(probability.toList())).put("margin",margin).put("elapsedMs",result.getLong("elapsedMs"))
                        .put("extra",false).put("engine","sensevoice_ko_int8"))
                }
            }
        } finally { recognizer.release() }
        val warnings=JSONArray().put("1차 수정 전사의 참고 음성으로 학습한 화자 프로필을 사용했습니다. 2차 정답 이름과 문장은 재분석 입력에 사용하지 않았습니다.")
            .put("기존 발화 경계의 ${rows.length()}개 구간을 재분석한 시안입니다. 원래 검출되지 않은 발화와 구간 내부 화자 교대는 별도 복원하지 않았습니다.")
            .put("생기부 문구와 보완 사항은 대화 기록에 근거한 교사 검토용 초안입니다. 화자 불확실·중첩·전사 복귀 구간은 개인 평가 근거에서 제외했습니다.")
        val out=JSONObject(source.toString()).put("utterances",utterances).put("talkMs",talk).put("revisionAudit",audit)
            .put("reportVariant","revised").put("nativeVersion",VERSION).put("inputFingerprint",fingerprint)
            .put("studentFeedbackRequested",true).put("dataWarnings",warnings).put("historicalDataWarnings",source.optJSONArray("dataWarnings"))
            .put("revisionMethod","SenseVoice 실제 원음 재전사 + CAM/ResNet 1차 학습 프로필 화자 식별")
            .put("nativeDevice",android.os.Build.MODEL).put("profileTrainingSession",1).put("reanalysisBlockedReason","")
        LessonBundleIO.writeJson(cached,out);return out
    }
}
