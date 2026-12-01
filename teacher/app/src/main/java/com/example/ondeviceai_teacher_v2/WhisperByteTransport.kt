package com.example.ondeviceai_teacher_v2

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/** sherpa 1.13.2 normalizes individual byte-BPE tokens and deletes incomplete UTF-8.
 * Carry each byte as a valid private-use character through the existing JNI ABI;
 * reconstruct UTF-8 only after token concatenation. Vocabulary IDs/weights stay unchanged.
 * This is lossless encoding, not text correction and not a language-specific dictionary.
 */
internal object WhisperByteTransport {
    const val VERSION="utf8-pua-v1"
    private const val BASE=0xE000
    data class Decoded(val text: String,val tokens: List<String>,val times: List<Float>,val durations: List<Float>)
    internal fun encode(bytes: ByteArray)=buildString { bytes.forEach { append((BASE+(it.toInt() and 255)).toChar()) } }
    private fun bytes(text: String)=ByteArray(text.length) { i ->
        require(text[i].code in BASE..BASE+255) { "Whisper byte transport was altered" }
        (text[i].code-BASE).toByte()
    }
    fun tokenFile(original: File): File {
        val encoded=buildString {
            original.forEachLine { line ->
                if(line.isNotBlank()) {
                    val split=line.lastIndexOf(' ');require(split>0)
                    val token=line.substring(0,split);val id=line.substring(split+1).trim();require(id.toInt()>=0)
                    val raw=if(token=="=")byteArrayOf() else Base64.getDecoder().decode(token)
                    val transport=if(raw.isEmpty())"=" else Base64.getEncoder().encodeToString(encode(raw).toByteArray(Charsets.UTF_8))
                    append(transport).append(' ').append(id).append('\n')
                }
            }
        }
        val out=File(original.parentFile,original.name+".$VERSION")
        if(!out.isFile || out.readText()!=encoded)out.writeText(encoded)
        return out
    }
    private fun strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch(_: java.nio.charset.CharacterCodingException) { null }
    fun decode(text: String,tokens: List<String>,times: List<Float>,durations: List<Float>): Decoded {
        require(tokens.joinToString("")==text) { "Whisper text/token byte transport mismatch" }
        val whole=bytes(text)
        val decoded=strict(whole)
        // Never silently remove malformed output bytes or fabricate word timing.
        if(decoded==null)return Decoded(whole.toString(Charsets.UTF_8),emptyList(),emptyList(),emptyList())
        val output=ArrayList<String>();val starts=ArrayList<Float>();val lengths=ArrayList<Float>()
        val timed=times.size==tokens.size && times.isNotEmpty()
        val durationKnown=timed && durations.size==tokens.size
        val pending=ByteArrayOutputStream();var first=0
        for(i in tokens.indices) {
            pending.write(bytes(tokens[i]))
            val joined=strict(pending.toByteArray()) ?: continue
            output.add(joined)
            if(timed)starts.add(times[first])
            if(durationKnown)lengths.add((times[i]+durations[i]-times[first]).coerceAtLeast(0f))
            pending.reset();first=i+1
        }
        check(pending.size()==0 && output.joinToString("")==decoded)
        return Decoded(decoded,output,starts,lengths)
    }
}
