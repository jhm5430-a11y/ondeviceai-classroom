package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

/** File-only second transcription plus registered CAM++ matching; no speech service, TTS or audio output. */
object ReportReanalysis {
    const val VERSION="native-v2-ensemble"
    internal fun optionalModels(c: Context): List<Pair<String,File>> = listOf(
        "sensevoice_ko_int8" to File(c.filesDir,"revision_models/sensevoice"),
        "whisper_small_ko_int8" to File(c.filesDir,"revision_models/whisper")
    ).filter { (engine,dir) -> modelFiles(engine).all { File(dir,it).isFile && File(dir,it).length()>0 } }
    private fun modelFiles(engine: String)=if(engine=="sensevoice_ko_int8")listOf("model.int8.onnx","tokens.txt")
        else listOf("small-encoder.int8.onnx","small-decoder.int8.onnx","small-tokens.txt")
    internal fun fingerprint(c: Context,dir: File): String = VERSION+":"+
        LessonBundleIO.sha(File(dir,"source.json"))+LessonBundleIO.sha(File(dir,"audio/session.wav"))+
        File(dir,"enrollment").listFiles()!!.filter { it.isFile }.sortedBy { it.name }.joinToString { it.name+LessonBundleIO.sha(it) }+
        optionalModels(c).joinToString { (engine,folder)->engine+modelFiles(engine).joinToString { LessonBundleIO.sha(File(folder,it)) } }+
        ":google-file="+RevisionGoogleStt.available(c)+":"+android.os.Build.FINGERPRINT
    fun unavailable(dir: File,source: JSONObject): String? {
        source.optString("reanalysisBlockedReason").takeIf { it.isNotBlank() }?.let { return it }
        if(!source.optBoolean("recordingEnabled") || !File(dir,"audio/session.wav").isFile)return "녹음 파일이 없어 음성 재분석을 할 수 없습니다."
        val names=File(dir,"enrollment/names.txt").takeIf { it.isFile }?.readLines() ?: return "등록 음성이 없습니다."
        val roster=LessonReport(source).roster
        if(roster.isEmpty())return "등록된 학생 명단이 없습니다."
        for(name in roster) {
            val i=names.indexOf(name)
            if(i<0 || clips(dir,i).isEmpty())return "$name 학생의 등록 음성이 없습니다."
        };return null
    }
    private fun clips(dir: File,slot: Int)=File(dir,"enrollment").listFiles()?.filter {
        it.isFile && (it.name=="enroll_${slot+1}.wav" || it.name.matches(Regex("enroll_${slot+1}_[0-9]+\\.wav")))
    }?.sortedBy { it.name } ?: emptyList()
    fun run(c: Context,dir: File,job: File,source: JSONObject,progress: (String)->Unit): JSONObject {
        unavailable(dir,source)?.let { error(it) }
        val optional=optionalModels(c)
        val fingerprint=fingerprint(c,dir)
        val inputFile=File(job,"input.json")
        if(inputFile.isFile)check(JSONObject(inputFile.readText()).getString("fingerprint")==fingerprint) { "재분석 입력이 바뀌었습니다. 원본 파일을 확인해 주세요." }
        else LessonBundleIO.writeJson(inputFile,JSONObject().put("fingerprint",fingerprint))
        val complete=File(job,"native.json")
        if(complete.exists()) { val cached=JSONObject(complete.readText());check(cached.getString("inputFingerprint")==fingerprint);return cached }
        val model=File(c.filesDir,"revision_moonshine").apply { mkdirs() }
        for(name in listOf("encoder_model.ort","decoder_model_merged.ort","tokens.txt")) {
            val f=File(model,name)
            if(!f.exists()) { val tmp=File(model,name+".tmp");c.assets.open("moonshine_ko/$name").use { input->tmp.outputStream().use { input.copyTo(it,65536);it.fd.sync() } };check(tmp.renameTo(f)) }
        }
        val r=LessonReport(source);val names=File(dir,"enrollment/names.txt").readLines()
        val candidates=JSONArray();val work=File(job,"native_units").apply { mkdirs() }
        val speaker=RevisionSpeaker(c.assets)
        var stt: RevisionStt?=null
        try {
            for(name in r.roster) {
                val audio=clips(dir,names.indexOf(name)).map { f->RevisionWave(f).use { it.readSamples(0,minOf(it.samples,16000L*12).toInt()) } }
                check(speaker.enrollMany(name,audio)) { "$name 등록 음성의 품질을 확인해 주세요" }
            }
            stt=RevisionStt(model)
            RevisionWave(File(dir,"audio/session.wav")).use { wav ->
                fun candidate(index: Int,s: Long,e: Long,original: String,oldSpeaker: String,overlap: Int,extra: Boolean) {
                    val cache=File(work,"%05d.json".format(index))
                    if(cache.exists()) { candidates.put(JSONObject(cache.readText()));return }
                    var text=StringBuilder();val scores=linkedMapOf<String,Double>();val weights=linkedMapOf<String,Long>()
                    var start=s
                    while(start<e) {
                        val end=minOf(e,start+6000)
                        // Preserve the existing speech boundaries; read real context, never synthetic padding.
                        val audio=wav.readMs(maxOf(0,start-180),minOf(wav.durationMs,end+180))
                        if(audio.size>=4000) {
                            val t=stt!!.transcribe(audio).text.trim();if(t.isNotBlank()) { if(text.isNotEmpty())text.append(' ');text.append(t) }
                            speaker.scoreAll(wav.readMs(maxOf(0,start-300),minOf(wav.durationMs,end+300))).forEach { (name,value)->
                                scores[name]=(scores[name] ?: 0.0)+value*(end-start);weights[name]=(weights[name] ?: 0L)+(end-start)
                            }
                        };start=end
                    }
                    val ranked=scores.map { it.key to it.value/(weights[it.key] ?: 1L).coerceAtLeast(1) }.sortedByDescending { it.second }
                    val best=ranked.firstOrNull();val margin=(best?.second ?: 0.0)-(ranked.getOrNull(1)?.second ?: 0.0)
                    val confident=best!=null && best.second>=.30 && margin>=.08 && overlap==0
                    val selected=if(confident || oldSpeaker !in r.roster)best?.first ?: error("화자 대조 실패 · ${LessonReport.clock(s)} 구간 확인 필요") else oldSpeaker
                    val o=JSONObject().put("id",index).put("s",s).put("e",e).put("original",original).put("candidate",text.toString())
                        .put("oldSpeaker",oldSpeaker).put("sp",selected).put("speakerUncertain",!confident).put("ovl",overlap).put("extra",extra)
                        .put("scores",JSONArray(ranked.map { JSONObject().put("name",it.first).put("cosine",it.second) }))
                        .put("hypotheses",JSONArray().put(JSONObject().put("id","original").put("engine",source.optString("sttEngine","recorded_stt"))
                            .put("text",original).put("status","ok").put("provenance","수업 당시 저장된 STT; 새 Google 재인식으로 표시하지 않음"))
                            .put(JSONObject().put("id","moonshine").put("engine","moonshine_tiny_ko").put("text",text.toString()).put("status","ok")))
                    LessonBundleIO.writeJson(cache,o);candidates.put(o)
                }
                for((i,u) in r.utterances.withIndex()) {
                    progress("전사·등록 화자 재분석 · ${i+1}/${r.utterances.size}")
                    require(u.endMs<=wav.durationMs+1000) { "녹음 길이가 전사 시간보다 짧습니다. 원본을 확인해 주세요." }
                    candidate(i,u.startMs,minOf(u.endMs,wav.durationMs),u.text,u.speaker,if(u.overlap)1 else 0,false)
                }
                // Inspect untranscribed VAD regions too; additions are explicitly marked for review.
                progress("원문에 없는 음성 구간 확인 중")
                val vad=RevisionVad(c.assets)
                try {
                    var index=r.utterances.size
                    fun drain() { while(true) {
                        val seg=vad.poll() ?: break;val a=seg.start.toLong()*1000/16000;val z=minOf(wav.durationMs,a+seg.samples.size*1000L/16000)
                        var gaps=listOf(a to z)
                        for(u in r.utterances)gaps=gaps.flatMap { (s,e)->
                            if(u.endMs<=s || u.startMs>=e)listOf(s to e) else listOf(s to minOf(e,u.startMs),maxOf(s,u.endMs) to e).filter { it.second>it.first }
                        }
                        for((s,e) in gaps.filter { it.second-it.first>=500 }) { candidate(index++,s,e,"","",0,true) }
                    } }
                    var pos=0L
                    while(pos<wav.samples) { vad.accept(wav.readSamples(pos,minOf(512L,wav.samples-pos).toInt()));pos+=512;drain() };vad.flush();drain()
                } finally { vad.release() }
            }
        } finally { stt?.release();speaker.release() }
        // Load one recognizer at a time. Release all native models before E4B.
        for((engine,folder) in optional) {
            val recognizer=RevisionStt(folder,engine)
            try {
                RevisionWave(File(dir,"audio/session.wav")).use { wav ->
                    for(i in 0 until candidates.length()) {
                        val row=candidates.getJSONObject(i);val cache=File(work,"%05d_%s.json".format(row.getInt("id"),engine))
                        progress("독립 STT 후보 · $engine · ${i+1}/${candidates.length()}")
                        val hypothesis=if(cache.isFile)JSONObject(cache.readText()) else {
                            val began=System.currentTimeMillis();val texts=ArrayList<String>();var start=row.getLong("s");val end=row.getLong("e")
                            while(start<end) {
                                val stop=minOf(end,start+6000)
                                val audio=wav.readMs(maxOf(0,start-180),minOf(wav.durationMs,stop+180))
                                if(audio.size>=4000)recognizer.transcribe(audio).text.trim().takeIf { it.isNotBlank() }?.let { texts.add(it) }
                                start=stop
                            }
                            JSONObject().put("id",engine).put("engine",engine).put("text",texts.joinToString(" "))
                                .put("status","ok").put("elapsedMs",System.currentTimeMillis()-began).also { LessonBundleIO.writeJson(cache,it) }
                        }
                        row.getJSONArray("hypotheses").put(hypothesis)
                    }
                }
            } finally { recognizer.release() }
        }
        val googleAvailable=RevisionGoogleStt.available(c)
        if(googleAvailable) RevisionGoogleStt(c).use { google ->
            var consecutiveErrors=0
            RevisionWave(File(dir,"audio/session.wav")).use { wav ->
                for(i in 0 until candidates.length()) {
                    val row=candidates.getJSONObject(i);val cache=File(work,"%05d_google.json".format(row.getInt("id")))
                    progress("독립 STT 후보 · Google on-device · ${i+1}/${candidates.length()}")
                    val h=if(cache.isFile)JSONObject(cache.readText()) else {
                        val texts=ArrayList<String>();var start=row.getLong("s");val end=row.getLong("e")
                        var error: String?=if(consecutiveErrors>=3)"on-device recognizer unavailable after repeated failures" else null
                        var elapsed=0L
                        while(start<end && error==null) {
                            val stop=minOf(end,start+6000)
                            val r=google.transcribe(wav.readMs(maxOf(0,start-180),minOf(wav.durationMs,stop+180)))
                            elapsed+=r.elapsedMs;error=r.error
                            if(r.text.isNotBlank())texts.add(r.text)
                            start=stop
                        }
                        JSONObject().put("id","google_ondevice").put("engine","google_ondevice_file")
                            .put("text",if(error==null)texts.joinToString(" ") else "")
                            .put("status",if(error==null)"ok" else "unavailable").put("elapsedMs",elapsed)
                            .put("error",error ?: JSONObject.NULL).also { LessonBundleIO.writeJson(cache,it) }
                    }
                    consecutiveErrors=if(h.optString("status")=="ok")0 else consecutiveErrors+1
                    row.getJSONArray("hypotheses").put(h)
                }
            }
        }
        val result=JSONObject(source.toString()).put("revisionCandidates",candidates).put("inputFingerprint",fingerprint).put("reportVariant","revised")
            .put("revisionMethod","저장 STT + 독립 음성 인식 후보 · 등록음 화자 대조 · E4B 후보 ID 선택")
            .put("nativeVersion",VERSION).put("sttEngines",JSONArray(listOf("recorded_stt","moonshine_tiny_ko")+optional.map { it.first }))
            .put("googleFileRecognitionAvailable",googleAvailable)
        LessonBundleIO.writeJson(complete,result);return result
    }
}
