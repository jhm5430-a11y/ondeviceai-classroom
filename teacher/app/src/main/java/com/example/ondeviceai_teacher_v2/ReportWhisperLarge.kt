package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Audio-only large-v3 re-recognition. Existing speaker timings are retained for participation metrics. */
object ReportWhisperLarge {
    const val VERSION="tablet-whisper-large-v3-int8-v1"
    internal fun groups(rows: List<JSONObject>): List<List<JSONObject>> {
        val out=ArrayList<MutableList<JSONObject>>()
        for(r in rows) {
            val previous=out.lastOrNull();val last=previous?.lastOrNull()
            if(previous!=null && last!=null && r.getString("sp")==last.getString("sp") && r.optInt("ovl")==0 && last.optInt("ovl")==0 &&
                r.getLong("s")>=last.getLong("s") && r.getLong("s")<=last.getLong("e")+1200 && r.getLong("e")>=last.getLong("e") &&
                r.getLong("e")-previous.first().getLong("s")<=24000)previous.add(r) else out.add(arrayListOf(r))
        }
        return out
    }
    fun run(c: Context,fixture: File,job: File,smoke: Boolean,progress: (String)->Unit): JSONObject {
        val baseFile=File(fixture,"result/native_result.json");val base=JSONObject(baseFile.readText())
        require(base.getString("nativeVersion")==ReportSampleNative.VERSION && base.getString("educationStage")=="middle")
        val modelDir=File(c.filesDir,"revision_models/whisper_large_v3")
        val manifestFile=File(modelDir,"manifest.json");val manifest=JSONObject(manifestFile.readText())
        val files=manifest.getJSONArray("files")
        require((0 until files.length()).map { files.getJSONObject(it).getString("name") }.toSet()==setOf("large-v3-encoder.int8.onnx","large-v3-decoder.int8.onnx","large-v3-tokens.txt"))
        progress("Whisper large-v3 모델·원음 확인")
        for(i in 0 until files.length()) { val f=files.getJSONObject(i);check(LessonBundleIO.sha(File(modelDir,f.getString("name")))==f.getString("sha256")) }
        val wavFile=File(fixture,"session.wav")
        val fingerprint=VERSION+":"+LessonBundleIO.sha(manifestFile)+":"+LessonBundleIO.sha(baseFile)+":"+LessonBundleIO.sha(wavFile)
        val a=base.getJSONArray("utterances");val original=(0 until a.length()).map { a.getJSONObject(it) }
        val batches=groups(original);require(batches.flatten().size==original.size)
        job.mkdirs();val units=File(job,"whisper_units").apply { mkdirs() }
        val cache=File(job,"native_result.json")
        if(!smoke && cache.isFile)return JSONObject(cache.readText()).also { check(it.getString("inputFingerprint")==fingerprint) }
        progress("Whisper large-v3 INT8 로딩")
        val loadStart=System.currentTimeMillis();val recognizer=RevisionStt(modelDir,"whisper_large_v3_ko_int8")
        val loadMs=System.currentTimeMillis()-loadStart;val outputs=JSONArray();val audit=JSONArray()
        val smokeIndex=batches.indexOfFirst { it.last().getLong("e")-it.first().getLong("s")>=8000 }.coerceAtLeast(0)
        try {
            RevisionWave(wavFile).use { wave ->
                for((index,batch) in batches.withIndex()) {
                    if(smoke && index!=smokeIndex)continue
                    val s=batch.first().getLong("s");val e=batch.last().getLong("e")
                    val cropS=maxOf(0,s-180);val cropE=minOf(wave.durationMs,e+180)
                    val file=File(units,"chunk_$index.json")
                    progress("Whisper large-v3 재전사 · ${index+1}/${batches.size} · ${LessonReport.clock(s)}")
                    val result=if(file.isFile)JSONObject(file.readText()).also { check(it.getString("inputFingerprint")==fingerprint) } else {
                        val r=recognizer.transcribe(wave.readMs(cropS,cropE))
                        JSONObject().put("inputFingerprint",fingerprint).put("index",index).put("s",s).put("e",e)
                            .put("cropStart",cropS).put("cropEnd",cropE).put("text",r.text.trim()).put("elapsedMs",r.elapsedMs).put("rtf",r.rtf)
                            .put("engine","whisper_large_v3_ko_int8").put("device",android.os.Build.MODEL)
                            .also { LessonBundleIO.writeJson(file,it) }
                    }
                    if(smoke) {
                        val diagnostic=JSONObject(result.toString()).put("loadMs",loadMs).put("groupCount",batches.size)
                        LessonBundleIO.writeJson(File(job,"smoke.json"),diagnostic);return diagnostic
                    }
                    val raw=result.getString("text");val accepted=RevisionTextEvidence.plausible(raw,e-s)
                    val uncertain=batch.any { it.optBoolean("speakerUncertain") }
                    val ids=JSONArray(batch.map { it.getString("evidenceId") })
                    val row=JSONObject(batch.first().toString()).put("s",s).put("e",e).put("text",if(accepted)raw else "[음성 인식 불확실]")
                        .put("evidenceId","u$index").put("speakerUncertain",uncertain).put("sttFallback",!accepted).put("sourceUtteranceIds",ids)
                    outputs.put(row);audit.put(JSONObject(result.toString()).put("sourceUtteranceIds",ids).put("accepted",accepted).put("sp",row.getString("sp")))
                }
            }
        } finally { recognizer.release() }
        val warnings=JSONArray().put("Whisper large-v3 INT8로 태블릿에서 녹음을 다시 인식했습니다. 정답 전사문이나 단어 치환표를 입력하지 않았습니다.")
            .put("같은 화자의 연속 구간을 최대 24초로 연결해 문맥을 살렸습니다. 발언 시간과 비율은 앞서 분석한 화자별 원래 시간 구간으로 계산했습니다.")
            .put("비어 있거나 반복 등 문제가 확인된 전사는 음성 인식 불확실로 표시했습니다. 자동 전사와 학생 이름은 교사 확인이 필요합니다.")
        val out=JSONObject(base.toString()).put("utterances",outputs).put("speakerTimingUtterances",a).put("revisionAudit",audit)
            .put("nativeVersion",VERSION).put("inputFingerprint",fingerprint).put("nativeDevice",android.os.Build.MODEL)
            .put("transcriptionEngineLabel","Whisper large-v3 INT8").put("transcriptionNote","Whisper large-v3 INT8의 원음 재인식 결과입니다. 같은 화자의 연속 발언은 문맥을 유지하도록 연결했습니다. †는 화자 확인이 필요한 구간이며, 인식이 불확실한 구간은 별도로 표시했습니다.")
            .put("revisionMethod","Whisper large-v3 INT8 원음 재전사; 기존 1차 학습 화자 프로필 배정 유지").put("dataWarnings",warnings)
            .put("whisperModelManifest",manifest).put("whisperLoadMs",loadMs)
        LessonBundleIO.writeJson(cache,out);return out
    }
}
