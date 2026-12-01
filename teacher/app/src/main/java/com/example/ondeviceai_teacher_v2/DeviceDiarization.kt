package com.example.ondeviceai_teacher_v2

import android.content.Context
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/** Audio-only features and anonymous clustering. There is no transcript/reference-label input. */
object DeviceDiarization {
    const val VERSION="device-dual-cluster-v2"
    private const val FEATURE_VERSION="device-dual-cluster-v1"
    data class Span(val s: Long,val e: Long)
    data class Frame(val s: Long,val e: Long,val voicedMs: Long)
    data class Features(val fingerprint: String,val names: List<String>,val speech: List<Span>,val frames: List<Frame>,
        val vectors: List<List<FloatArray>>,val scores: List<List<FloatArray>>,val scaleAgreement: List<List<Boolean>>)
    data class Policy(val resnetWeight: Double,val clusterWeight: Double,val minMargin: Double,val minScore: Double=.25,val clusterSimilarity: Double=.70) {
        fun json()=JSONObject().put("resnetWeight",resnetWeight).put("clusterWeight",clusterWeight).put("minMargin",minMargin).put("minScore",minScore).put("clusterSimilarity",clusterSimilarity)
        companion object { fun read(o: JSONObject)=Policy(o.getDouble("resnetWeight"),o.getDouble("clusterWeight"),o.getDouble("minMargin"),o.optDouble("minScore",.25),o.optDouble("clusterSimilarity",.70)) }
    }
    private fun dot(a: FloatArray,b: FloatArray): Double { require(a.size==b.size);return a.indices.sumOf { a[it].toDouble()*b[it] } }
    private fun normal(a: FloatArray): FloatArray { val n=sqrt(a.sumOf { it.toDouble()*it });require(n>1e-8 && n.isFinite());return FloatArray(a.size) { (a[it]/n).toFloat() } }
    private fun values(a: JSONArray)=FloatArray(a.length()) { a.getDouble(it).toFloat() }
    private fun best(a: FloatArray)=a.indices.maxBy { a[it] }
    private fun margin(a: FloatArray): Double { val s=a.sortedDescending();return (s[0]-s[1]).toDouble() }
    internal fun union(spans: List<Span>): List<Span> {
        val out=ArrayList<Span>()
        for(s in spans.sortedBy { it.s })if(s.e>s.s) {
            val last=out.lastOrNull()
            if(last!=null && s.s<=last.e)out[out.lastIndex]=Span(last.s,maxOf(last.e,s.e)) else out.add(s)
        }
        return out
    }
    fun extract(c: Context,waveFile: File,enrollment: List<List<File>>,names: List<String>,models: List<File>,work: File,
                fromMs: Long=0,toMs: Long=Long.MAX_VALUE,progress: (String)->Unit): Features {
        require(names.size>=2 && names.distinct().size==names.size && enrollment.size==names.size && enrollment.all { it.isNotEmpty() } && models.size==2)
        work.mkdirs()
        val fingerprint=FEATURE_VERSION+":"+LessonBundleIO.sha(waveFile)+":"+names.joinToString("|")+":"+enrollment.flatten().joinToString { LessonBundleIO.sha(it) }+
            ":"+models.joinToString { LessonBundleIO.sha(it) }+":$fromMs:$toMs:hop500:windows1500,3000:weights0.7,0.3"
        val speechFile=File(work,"speech.json")
        val speech=if(speechFile.isFile) {
            val o=JSONObject(speechFile.readText());check(o.getString("fingerprint")==fingerprint)
            val a=o.getJSONArray("spans");(0 until a.length()).map { a.getJSONObject(it).let { r->Span(r.getLong("s"),r.getLong("e")) } }
        } else {
            progress("기기 VAD · 음성 구간 검출")
            val spans=ArrayList<Span>();val vad=RevisionVad(c.assets)
            try { RevisionWave(waveFile).use { w ->
                val end=minOf(w.durationMs,toMs);require(fromMs>=0 && end>fromMs)
                fun drain() { while(true) {
                    val seg=vad.poll() ?: break;val s=fromMs+seg.start*1000L/16000
                    spans.add(Span(s,minOf(end,s+seg.samples.size*1000L/16000)))
                } }
                var pos=fromMs*16;val last=end*16
                while(pos<last) { val n=minOf(512L,last-pos).toInt();vad.accept(w.readSamples(pos,n));pos+=n;drain() }
                vad.flush();drain()
            } } finally { vad.release() }
            union(spans).also { merged -> LessonBundleIO.writeJson(speechFile,JSONObject().put("fingerprint",fingerprint)
                .put("device",android.os.Build.MODEL).put("spans",JSONArray(merged.map { JSONObject().put("s",it.s).put("e",it.e) }))) }
        }
        if(speech.isEmpty())return Features(fingerprint,names,emptyList(),emptyList(),List(2){emptyList()},List(2){emptyList()},List(2){emptyList()})
        val frames=ArrayList<Frame>();var s=speech.first().s/500*500
        while(s<speech.last().e) {
            val voiced=speech.sumOf { (minOf(s+500,it.e)-maxOf(s,it.s)).coerceAtLeast(0) }
            if(voiced>0)frames.add(Frame(s,s+500,voiced));s+=500
        }
        val vectors=ArrayList<List<FloatArray>>();val scores=ArrayList<List<FloatArray>>();val agreements=ArrayList<List<Boolean>>()
        for(m in models.indices) {
            progress("기기 화자 모델 ${m+1}/2 준비")
            val extractor=SpeakerEmbeddingExtractor(config=SpeakerEmbeddingExtractorConfig(model=models[m].absolutePath,numThreads=3,provider="cpu"))
            fun embedding(audio: FloatArray): FloatArray {
                require(audio.size>=8000)
                val stream=extractor.createStream()
                val raw=try { stream.acceptWaveform(audio,16000);stream.inputFinished();check(extractor.isReady(stream));extractor.compute(stream) } finally { stream.release() }
                return normal(raw)
            }
            val mv=ArrayList<FloatArray>();val ms=ArrayList<FloatArray>();val ma=ArrayList<Boolean>()
            try {
                val enrolled=enrollment.map { files ->
                    val v=files.map { f->RevisionWave(f).use { w->embedding(w.readSamples(0,minOf(w.samples,16000*12L).toInt())) } }
                    normal(FloatArray(v[0].size) { k->v.sumOf { it[k].toDouble() }.toFloat()/v.size })
                }
                RevisionWave(waveFile).use { w ->
                    for(batch in frames.indices.chunked(64)) {
                        val cache=File(work,"features_${m}_${batch.first()}.json")
                        val a=if(cache.isFile) {
                            val old=JSONObject(cache.readText());check(old.getString("fingerprint")==fingerprint);old.getJSONArray("rows")
                        } else {
                            val fresh=JSONArray()
                            for(i in batch) {
                                if(i%16==0)progress("기기 음향 특징 ${m+1}/2 · ${i+1}/${frames.size}")
                                val center=(frames[i].s+frames[i].e)/2
                                val short=embedding(w.readMs(maxOf(0,center-750),minOf(w.durationMs,center+750)))
                                val long=embedding(w.readMs(maxOf(0,center-1500),minOf(w.durationMs,center+1500)))
                                val ss=FloatArray(names.size) { dot(short,enrolled[it]).toFloat() };val ls=FloatArray(names.size) { dot(long,enrolled[it]).toFloat() }
                                val mixed=normal(FloatArray(short.size) { .7f*short[it]+.3f*long[it] })
                                fresh.put(JSONObject().put("index",i).put("vector",JSONArray(mixed.toList()))
                                    .put("scores",JSONArray(names.indices.map { .7*ss[it]+.3*ls[it] })).put("scaleAgreement",best(ss)==best(ls)))
                            }
                            LessonBundleIO.writeJson(cache,JSONObject().put("fingerprint",fingerprint).put("device",android.os.Build.MODEL).put("rows",fresh));fresh
                        }
                        require(a.length()==batch.size)
                        for(j in 0 until a.length()) { val row=a.getJSONObject(j);check(row.getInt("index")==batch[j]);mv.add(values(row.getJSONArray("vector")));ms.add(values(row.getJSONArray("scores")));ma.add(row.getBoolean("scaleAgreement")) }
                    }
                }
            } finally { extractor.release() }
            vectors.add(mv);scores.add(ms);agreements.add(ma)
        }
        return Features(fingerprint,names,speech,frames,vectors,scores,agreements)
    }
    private data class Cluster(val members: MutableList<Int>,val vector: FloatArray,val scores: FloatArray,val consistent: Boolean)
    private fun clusters(f: Features,vectors: List<FloatArray>,base: List<FloatArray>,threshold: Double): List<Cluster> {
        val eligible=f.frames.indices.filter { f.frames[it].voicedMs>=400 && f.scaleAgreement.all { a->a[it] } }
        if(eligible.size<2)return emptyList()
        // A uniform-in-time cap controls cost; no speaker-specific count or quota is imposed.
        val anchors=if(eligible.size<=160)eligible else (0 until 160).map { eligible[it*(eligible.size-1)/159] }.distinct()
        val members=anchors.map { mutableListOf(it) };val active=BooleanArray(anchors.size) { true }
        val similarity=Array(anchors.size) { i->DoubleArray(anchors.size) { j->dot(vectors[anchors[i]],vectors[anchors[j]]) } }
        while(true) {
            var first=-1;var second=-1;var score=threshold
            for(i in anchors.indices)if(active[i])for(j in i+1 until anchors.size)if(active[j] && similarity[i][j]>score) { first=i;second=j;score=similarity[i][j] }
            if(first<0)break
            val ni=members[first].size;val nj=members[second].size
            for(k in anchors.indices)if(active[k] && k!=first && k!=second) {
                val avg=(similarity[first][k]*ni+similarity[second][k]*nj)/(ni+nj)
                similarity[first][k]=avg;similarity[k][first]=avg
            }
            members[first].addAll(members[second]);active[second]=false
        }
        return anchors.indices.filter { active[it] }.map { k ->
            val ids=members[k];val vector=normal(FloatArray(vectors[0].size) { d->ids.sumOf { vectors[it][d].toDouble() }.toFloat()/ids.size })
            val scores=FloatArray(f.names.size) { n->ids.sumOf { base[it][n].toDouble() }.toFloat()/ids.size }
            val winner=best(scores);val agreement=ids.count { best(base[it])==winner }.toDouble()/ids.size
            val span=ids.maxOf { f.frames[it].s }-ids.minOf { f.frames[it].s }
            Cluster(ids,vector,scores,ids.size>=2 && span>=2000 && agreement>=.8 && margin(scores)>=.06)
        }
    }
    fun predict(f: Features,p: Policy): JSONObject {
        require(p.resnetWeight in 0.0..1.0 && p.clusterWeight in 0.0..0.3 && p.minMargin in 0.0..0.2 && p.minScore in 0.0..1.0 && p.clusterSimilarity in .4..1.0)
        val base=f.frames.indices.map { i->FloatArray(f.names.size) { n->((1-p.resnetWeight)*f.scores[0][i][n]+p.resnetWeight*f.scores[1][i][n]).toFloat() } }
        val vectors=f.frames.indices.map { i->
            val a=f.vectors[0][i];val b=f.vectors[1][i]
            FloatArray(a.size+b.size) { k->if(k<a.size)(a[k]*sqrt(1-p.resnetWeight)).toFloat() else (b[k-a.size]*sqrt(p.resnetWeight)).toFloat() }
        }
        val clusters=if(p.clusterWeight>0)clusters(f,vectors,base,p.clusterSimilarity) else emptyList()
        val adjusted=base.map { it.copyOf() };val clusterIds=IntArray(f.frames.size) { -1 }
        for(i in f.frames.indices)if(margin(base[i])<.15 && clusters.isNotEmpty()) {
            val ranked=clusters.indices.map { it to dot(vectors[i],clusters[it].vector) }.sortedByDescending { it.second }
            val top=ranked.first();val c=clusters[top.first]
            if(c.consistent && top.second>=p.clusterSimilarity && top.second-(ranked.getOrNull(1)?.second ?: 0.0)>=.06) {
                for(n in f.names.indices)adjusted[i][n]=((1-p.clusterWeight)*base[i][n]+p.clusterWeight*c.scores[n]).toFloat()
                clusterIds[i]=top.first
            }
        }
        val winners=IntArray(adjusted.size) { best(adjusted[it]) };val raw=winners.copyOf()
        for(i in 1 until winners.lastIndex)if(f.frames[i-1].e==f.frames[i].s && f.frames[i].e==f.frames[i+1].s &&
            raw[i-1]==raw[i+1] && raw[i]!=raw[i-1] && margin(adjusted[i])<.08 && adjusted[i][raw[i]]-adjusted[i][raw[i-1]]<.04)winners[i]=raw[i-1]
        val spans=JSONArray();val audit=JSONArray();val talk=JSONObject();var unknownMs=0L;var uncertainAssignedMs=0L
        for(i in f.frames.indices) {
            val frame=f.frames[i];val winner=winners[i];val delta=margin(adjusted[i])
            val confident=adjusted[i][winner]>=p.minScore && delta>1e-6 && delta>=p.minMargin
            val name=if(confident)f.names[winner] else "확인 필요"
            // A point estimate for speaking-time diagnostics is not reliable evidence for judging a student.
            val evidenceCertain=confident && delta>=.08 && f.scores.all { best(it[i])==winner }
            audit.put(JSONObject().put("s",frame.s).put("e",frame.e).put("sp",name).put("candidate",f.names[winner]).put("scores",JSONArray(adjusted[i].toList()))
                .put("margin",delta).put("speakerUncertain",!evidenceCertain).put("cluster",clusterIds[i]).put("smoothed",winner!=raw[i]))
            for(speech in f.speech) {
                val s=maxOf(frame.s,speech.s);val e=minOf(frame.e,speech.e);if(e<=s)continue
                val last=spans.optJSONObject(spans.length()-1)
                if(last!=null && last.getString("sp")==name && last.getLong("e")==s && last.getBoolean("speakerUncertain")==!evidenceCertain)last.put("e",e)
                else spans.put(JSONObject().put("s",s).put("e",e).put("sp",name).put("text","").put("speakerUncertain",!evidenceCertain).put("ovl",0))
                if(confident) { talk.put(name,talk.optLong(name)+e-s);if(!evidenceCertain)uncertainAssignedMs+=e-s } else unknownMs+=e-s
            }
        }
        for(name in f.names)if(!talk.has(name))talk.put(name,0L)
        return JSONObject().put("version",VERSION).put("device",android.os.Build.MODEL).put("featureFingerprint",f.fingerprint).put("policy",p.json())
            .put("speakerTimingUtterances",spans).put("talkMs",talk).put("unknownSpeechMs",unknownMs).put("uncertainAssignedMs",uncertainAssignedMs).put("speechMs",f.speech.sumOf { it.e-it.s })
            .put("clusterCount",clusters.size).put("trustedClusters",clusters.count { it.consistent }).put("frameAudit",audit)
            .put("referenceLabelsUsed",false).put("speakerCountForced",false).put("targetShareUsed",false)
    }
}
