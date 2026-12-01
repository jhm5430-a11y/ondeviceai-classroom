package com.example.ondeviceai_teacher_v2

import java.io.File
import java.io.RandomAccessFile
import java.io.Closeable

/** Bounded reads of classroom PCM16, mono, 16 kHz. Never play audio or open a microphone. */
class RevisionWave(file: File): Closeable {
    private val f=RandomAccessFile(file,"r")
    private var offset=0L
    var samples=0L;private set
    val durationMs get()=samples*1000/16000
    init {
        try {
            fun tag()=ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            fun u32()=java.lang.Integer.reverseBytes(f.readInt()).toLong() and 0xffffffffL
            require(tag()=="RIFF");u32();require(tag()=="WAVE")
            var valid=false
            while(f.filePointer+8<=f.length()) {
                val name=tag();val size=u32();val start=f.filePointer
                require(size<=f.length()-start) { "녹음 파일이 완전히 저장되지 않았습니다" }
                if(name=="fmt ") {
                    require(size>=16)
                    val format=java.lang.Short.reverseBytes(f.readShort()).toInt() and 65535
                    val channels=java.lang.Short.reverseBytes(f.readShort()).toInt() and 65535
                    val rate=u32();u32();f.readShort();val bits=java.lang.Short.reverseBytes(f.readShort()).toInt() and 65535
                    require(format==1 && channels==1 && rate==16000L && bits==16) { "16kHz 모노 PCM16 녹음이 필요합니다" };valid=true
                }
                if(name=="data") { offset=start;samples=size/2;break }
                f.seek(start+size+(size%2))
            };require(valid && samples>0) { "유효한 음성이 없습니다" }
        } catch(e: Throwable) { f.close();throw e }
    }
    fun readSamples(start: Long,count: Int): FloatArray {
        require(count in 0..16000*30)
        val begin=start.coerceIn(0,samples);val n=minOf(count.toLong(),samples-begin).toInt()
        val bytes=ByteArray(n*2);f.seek(offset+begin*2);f.readFully(bytes)
        return FloatArray(n) { i -> (((bytes[2*i].toInt() and 255) or (bytes[2*i+1].toInt() shl 8)).toShort().toInt()/32768f) }
    }
    fun readMs(start: Long,end: Long)=readSamples(start.coerceAtLeast(0)*16,((end-start.coerceAtLeast(0)).coerceIn(0,30000)*16).toInt())
    override fun close()=f.close()
}
