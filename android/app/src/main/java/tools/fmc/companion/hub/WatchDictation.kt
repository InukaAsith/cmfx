package tools.fmc.companion.hub

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import tools.fmc.companion.DevLog
import tools.fmc.companion.wire.ImaAdpcm
import java.io.OutputStream
import java.util.concurrent.Executors

// Watch Replies' dictation: the watch records, sends IMA ADPCM blocks (`r1a`), and the phone's speech recognizer reads
// them through a pipe as its audio source (Android 13+), so the phone's own microphone stays off. The text goes back
// to the watch's draft, to be checked before it is sent. Nothing is recorded or kept.

object WatchDictation {
    private val main = Handler(Looper.getMainLooper())
    /** Writes to the pipe off the main thread: a full pipe would block it. */
    private val writer = Executors.newSingleThreadExecutor()

    private var recognizer: SpeechRecognizer? = null
    @Volatile private var out: OutputStream? = null
    /** The pipe's read end, handed to the recognizer: closed when the session ends, not before it has it. */
    private var source: ParcelFileDescriptor? = null
    private var decoder = ImaAdpcm()
    @Volatile private var lastSeq = -1
    private var context: Context? = null

    fun toggle(c: Context, language: String) = main.post {
        if (recognizer != null) finish() else start(c.applicationContext, language)
    }

    fun stop() = main.post { cancel() }

    fun audio(seq: Int, block: ByteArray) {
        val o = out ?: return
        writer.execute {
            val gap = if (lastSeq < 0) 0 else (seq - lastSeq - 1) and 0xFF
            lastSeq = seq
            try {
                // a few blocks lost on the air: silence in their place keeps the timing
                if (gap in 1..8) o.write(ByteArray(ImaAdpcm.BLOCK_PCM * gap))
                o.write(decoder.decode(block))
            } catch (_: Exception) { /* closed: the recognizer is done */ }
        }
    }

    private fun start(c: Context, language: String) {
        context = c
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !SpeechRecognizer.isRecognitionAvailable(c)) {
            DevLog.log(c, "dictation: needs Android 13 and a speech recognizer")
            Replies.voice(2)
            return
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        decoder = ImaAdpcm()
        lastSeq = -1
        out = ParcelFileDescriptor.AutoCloseOutputStream(write)
        val r = SpeechRecognizer.createSpeechRecognizer(c)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { Replies.voice(1) }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                Replies.voiceText(text)
                cancel()
            }
            override fun onError(error: Int) {
                DevLog.log(c, "dictation: recognizer error $error")
                Replies.voice(2)
                cancel()
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
            // the watch says when it's done: don't cut off at a pause
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
        }
        source = read
        r.startListening(intent)
    }

    /** The watch stopped recording: the end of the audio, then the result. */
    private fun finish() {
        val o = out
        out = null
        writer.execute { runCatching { o?.close() } }
        recognizer?.stopListening()
    }

    private fun cancel() {
        val o = out
        out = null
        writer.execute { runCatching { o?.close() } }
        recognizer?.destroy()
        recognizer = null
        runCatching { source?.close() }
        source = null
    }
}
