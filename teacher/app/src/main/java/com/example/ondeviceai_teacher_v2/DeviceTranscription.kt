package com.example.ondeviceai_teacher_v2

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Fresh waveform recognition on the tablet. No prior transcript or target speaking ratio input. */
object DeviceTranscription {
    const val VERSION="large-attention-byte-safe-v3"
    data class Chunk(val s: Long,val e: Long)
    data class Word(val text: String,val s: Long,val e: Long,val aligned: Boolean,val timestampOnly: Boolean=false)
    internal fun chunks(speech: List<DeviceDiarization.Span>,duration: Long): List<Chunk> {
        // Boundaries prefer VAD silence; do not split simply because the speaker changes.
        val pieces=ArrayList<Chunk>()
        for(span in speech) {
            var s=span.s
            while(s<span.e) { val e=minOf(span.e,s+23000);pieces.add(Chunk(s,e));s=e }
        }
        val merged=ArrayList<Chunk>()
        for(piece in pieces) {
            val previous=merged.lastOrNull()
            if(previous!=null && piece.s-previous.e<=1200 && piece.e-previous.s<=23000)
                merged[merged.lastIndex]=Chunk(previous.s,piece.e)
            else merged.add(piece)
        }
        // Real context padding, divided at the midpoint of a gap to avoid duplicate decoding.
        return merged.mapIndexed { i,p ->
            val previous=merged.getOrNull(i-1);val next=merged.getOrNull(i+1)
            val left=previous?.let { (it.e+p.s)/2 } ?: 0
            val right=next?.let { (p.e+it.s)/2 } ?: duration
            Chunk(maxOf(left,p.s-300,0),minOf(right,p.e+400,duration)).also { require(it.e-it.s in 1..23700) }
        }
    }
    internal fun words(text: String,tokens: List<String>,times: List<Float>,durations: List<Float>,chunk: Chunk): List<Word> {
        if(text.isBlank())return emptyList()
        val valid=tokens.joinToString("")==text && tokens.size==times.size && (durations.isEmpty() || times.size==durations.size) && times.isNotEmpty() &&
            times.all { it.isFinite() && it>=0 } && durations.all { it.isFinite() && it>=0 } && times.zipWithNext().all { it.second>=it.first }
        if(!valid)return listOf(Word(text.trim(),chunk.s,chunk.e,false))
        val starts=ArrayList<Int>();var offset=0
        for(token in tokens) { starts.add(offset);offset+=token.length }
        return Regex("\\S+").findAll(text).map { match ->
            val indices=tokens.indices.filter { starts[it]<match.range.last+1 && starts[it]+tokens[it].length>match.range.first }
            if(indices.isEmpty())Word(match.value,chunk.s,chunk.e,false)
            else {
                val s=(chunk.s+(times[indices.first()]*1000).toLong()).coerceIn(chunk.s,chunk.e)
                val pointTimes=durations.isEmpty()
                val e=(chunk.s+((times[indices.last()]+(durations.getOrNull(indices.last()) ?: 0f))*1000).toLong()).coerceIn(s,chunk.e)
                Word(match.value,s,e,(e>s || pointTimes) && s<chunk.e,pointTimes)
            }
        }.toList().also { out->check(out.joinToString("") { it.text }==text.filterNot { it.isWhitespace() }) }
    }
    internal fun attribute(words: List<Word>,timing: JSONArray): JSONArray {
        val spans=(0 until timing.length()).map { timing.getJSONObject(it) };val out=JSONArray()
        for(word in words) {
            val durations=linkedMapOf<String,Long>();val trustedDurations=linkedMapOf<String,Long>();var total=0L
            for(span in spans) {
                // A timestamp-only token is a point observation, not a fabricated word duration.
                val probeEnd=if(word.timestampOnly && word.s==word.e)word.s+1 else word.e
                val d=(minOf(probeEnd,span.getLong("e"))-maxOf(word.s,span.getLong("s"))).coerceAtLeast(0)
                if(d>0) { val name=span.getString("sp");durations[name]=(durations[name] ?: 0)+d;total+=d
                    if(!span.optBoolean("speakerUncertain"))trustedDurations[name]=(trustedDurations[name] ?: 0)+d }
            }
            val ranked=durations.entries.sortedByDescending { it.value };val top=ranked.firstOrNull()
            val certain=word.aligned && top!=null && top.key!="확인 필요" && total>0 && top.value.toDouble()/total>=.70 &&
                total.toDouble()/(word.e-word.s).coerceAtLeast(1)>=.20
            val name=if(certain)top!!.key else "확인 필요"
            val evidenceCertain=certain && (trustedDurations[name] ?: 0).toDouble()/total>=.70
            val last=out.optJSONObject(out.length()-1)
            if(last!=null && last.getString("sp")==name && last.getBoolean("speakerUncertain")==!evidenceCertain && word.s-last.getLong("e") in 0..800 && word.e-last.getLong("s")<=8000 &&
                !last.getString("text").endsWith("?") && !last.getString("text").endsWith(".") && !last.getString("text").endsWith("!")) {
                last.put("e",word.e).put("text",last.getString("text")+" "+word.text)
            } else out.put(JSONObject().put("s",word.s).put("e",word.e).put("text",word.text).put("sp",name).put("ovl",0)
                .put("speakerUncertain",!evidenceCertain).put("wordTimingUncertain",!word.aligned).put("wordTimingBasis",if(word.timestampOnly)"token_timestamps" else "token_intervals").put("sttFallback",false))
        }
        for(i in 0 until out.length())out.getJSONObject(i).put("evidenceId","u$i")
        return out
    }
    fun run(c: Context,wave: File,speech: List<DeviceDiarization.Span>,timing: JSONArray,work: File,progress: (String)->Unit): JSONObject {
        work.mkdirs();val model=File(c.filesDir,"revision_models/whisper_large_v3_attention")
        val manifestFile=File(model,"manifest.json");val manifest=JSONObject(manifestFile.readText());val files=manifest.getJSONArray("files")
        for(i in 0 until files.length()) { val f=files.getJSONObject(i);check(LessonBundleIO.sha(File(model,f.getString("name")))==f.getString("sha256")) }
        val fingerprint=VERSION+":"+LessonBundleIO.sha(wave)+":"+LessonBundleIO.sha(manifestFile)
        val allWords=ArrayList<Word>();val raw=JSONArray();var totalInference=0L
        RevisionWave(wave).use { wav ->
            val chunks=chunks(speech,wav.durationMs)
            var recognizer: RevisionStt?=null
            try {
                for((i,chunk) in chunks.withIndex()) {
                    progress("Whisper large-v3 실제 기기 전사 · ${i+1}/${chunks.size} · ${chunk.s/1000}초")
                    val file=File(work,"chunk_$i.json")
                    val row=if(file.isFile)JSONObject(file.readText()).also { check(it.getString("fingerprint")==fingerprint && it.getLong("s")==chunk.s && it.getLong("e")==chunk.e) }
                    else {
                        if(recognizer==null)recognizer=RevisionStt(model,"whisper_large_v3_ko_int8",wordTimestamps=true)
                        val result=recognizer!!.transcribe(wav.readMs(chunk.s,chunk.e))
                        JSONObject().put("fingerprint",fingerprint).put("s",chunk.s).put("e",chunk.e).put("text",result.text)
                            .put("tokens",JSONArray(result.tokens)).put("timestamps",JSONArray(result.timestamps)).put("durations",JSONArray(result.durations))
                            .put("elapsedMs",result.elapsedMs).put("device",android.os.Build.MODEL).also { LessonBundleIO.writeJson(file,it) }
                    }
                    val t=row.getJSONArray("tokens");val a=row.getJSONArray("timestamps");val d=row.getJSONArray("durations")
                    allWords.addAll(words(row.getString("text"),(0 until t.length()).map { t.getString(it) },(0 until a.length()).map { a.getDouble(it).toFloat() },
                        (0 until d.length()).map { d.getDouble(it).toFloat() },chunk))
                    totalInference+=row.getLong("elapsedMs");raw.put(row)
                }
            } finally { recognizer?.release() }
        }
        val utterances=attribute(allWords,timing)
        val original=(0 until raw.length()).joinToString("") { raw.getJSONObject(it).getString("text") }.filterNot { it.isWhitespace() }
        val assembled=(0 until utterances.length()).joinToString("") { utterances.getJSONObject(it).getString("text") }.filterNot { it.isWhitespace() }
        check(original==assembled) { "단어-화자 연결 중 본문 변경" }
        return JSONObject().put("version",VERSION).put("fingerprint",fingerprint).put("utterances",utterances).put("rawAsr",raw).put("elapsedMs",totalInference)
            .put("referenceTextUsed",false).put("oldTranscriptFallback",false).put("device",android.os.Build.MODEL).put("textPreservedDuringSpeakerAssignment",true)
    }
}
