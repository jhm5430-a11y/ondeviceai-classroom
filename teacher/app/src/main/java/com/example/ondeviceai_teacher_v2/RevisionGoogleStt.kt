package com.example.ondeviceai_teacher_v2

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Android on-device recognition with a PCM pipe only. No cloud or microphone fallback. */
class RevisionGoogleStt(private val context: Context) : AutoCloseable {
    data class Result(val text: String, val error: String?, val elapsedMs: Long)
    private var recognizer: SpeechRecognizer? = null // main executor only
    companion object {
        fun available(c: Context): Boolean = Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(c) }.getOrDefault(false)
    }
    @Synchronized fun transcribe(audio: FloatArray): Result {
        check(Looper.myLooper() != Looper.getMainLooper())
        if (!available(context)) return Result("", "on-device file recognition unavailable", 0)
        require(audio.size in 1..16000*30)
        val began=System.currentTimeMillis(); val latch=CountDownLatch(1); val ended=AtomicBoolean(false)
        val result=AtomicReference(Result("", "not completed", 0))
        val pipe=ParcelFileDescriptor.createPipe()
        fun finish(text: String, error: String?) {
            if (!ended.compareAndSet(false,true)) return
            result.set(Result(text,error,System.currentTimeMillis()-began))
            runCatching { pipe[0].close() }; runCatching { pipe[1].close() }; latch.countDown()
        }
        context.mainExecutor.execute {
            if (ended.get()) return@execute
            try {
                val sr=recognizer ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { recognizer=it }
                sr.setRecognitionListener(object: RecognitionListener {
                    override fun onResults(b: Bundle) = finish(b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty(),null)
                    override fun onError(error: Int) { finish("","android error $error");runCatching { sr.destroy() };recognizer=null }
                    override fun onPartialResults(b: Bundle) {} // Never publish partial output after timeout/error.
                    override fun onReadyForSpeech(b: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(v: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(t: Int,b: Bundle?) {}
                })
                val intent=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE,"ko-KR")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE,pipe[0])
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE,16000)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT,1)
                }
                sr.startListening(intent)
                thread(name="revision-pcm-pipe") {
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                            val bytes=ByteArray(audio.size*2)
                            for(i in audio.indices) {
                                val value=(audio[i].coerceIn(-1f,1f)*32767).toInt()
                                bytes[2*i]=value.toByte();bytes[2*i+1]=(value shr 8).toByte()
                            }
                            out.write(bytes)
                        }
                    } catch(e: Exception) { if(!ended.get())finish("","PCM input failed: ${e.javaClass.simpleName}") }
                }
            } catch(e: Exception) { finish("","file recognition failed: ${e.javaClass.simpleName}") }
        }
        try {
            if(!latch.await(audio.size/16000L+10,TimeUnit.SECONDS)) {
                finish("","file recognition timeout")
                context.mainExecutor.execute { runCatching { recognizer?.destroy() };recognizer=null }
            }
        } catch(e: InterruptedException) {
            finish("","interrupted");close();Thread.currentThread().interrupt();throw e
        }
        return result.get()
    }
    override fun close() {
        context.mainExecutor.execute { runCatching { recognizer?.destroy() };recognizer=null }
    }
}
