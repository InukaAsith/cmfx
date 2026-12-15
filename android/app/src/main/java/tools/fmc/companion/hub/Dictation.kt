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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tools.fmc.companion.hubkit.VoiceProto
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// Voice typing and recordings from any watch app (HubKit VoiceProto; iOS Dictation.swift): the watch's mic comes as
// ADPCM, Android's speech recognizer reads it through a pipe (Android 13+; the phone's own mic stays off), and the
// words go back as they come. A recording is also kept (Recorder's History): Recordings/ in CMFX's files, a .wav and
// its words beside it. A WhatsApp voice note: the samples kept in memory and sent when it ends.

object Dictation {
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()

    private var app: String? = null
    private var record = false
    private var note: ShortArrayBuilder? = null
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var out: OutputStream? = null
    private var source: ParcelFileDescriptor? = null
    private var wav: RandomAccessFile? = null
    private var wavFile: File? = null
    private var samples = 0
    /** the watch's blocks in order, its gaps filled */
    private var order = VoiceProto.Order()
    private var heard = ""
    private var sent = ""
    private var sentAt = 0L
    private var ended = false
    private var finished = true
    private var gen = 0
    private var pinger: Job? = null
    private lateinit var ctx: Context

    fun folder(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "Recordings")

    fun receive(context: Context, m: ByteArray, name: String) {
        ctx = context.applicationContext
        val ask = VoiceProto.parse(m) ?: return
        main.post {
            when (ask) {
                is VoiceProto.Ask.Start -> start(name, ask.record)
                is VoiceProto.Ask.Audio -> audio(ask.seq, ask.block)
                VoiceProto.Ask.End -> end()
                VoiceProto.Ask.Cancel -> stop(keepFile = false)
            }
        }
    }

    private fun start(name: String, rec: Boolean) {
        stop(keepFile = false)
        gen++
        app = name
        record = rec
        heard = ""; sent = ""; samples = 0
        order = VoiceProto.Order()
        ended = false; finished = false
        note = if (rec && name == WhatsApp.app) ShortArrayBuilder() else null
        if (rec && note == null) openFile()
        // the watch sends its messages after a frame from the phone: ask often while it talks
        val g = gen
        pinger = Hub.scope.launch {
            while (gen == g && !finished) {
                runCatching { Hub.ping() }
                delay(40)
            }
        }
        if (!rec) watchdog(40_000)
        if (note != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !SpeechRecognizer.isRecognitionAvailable(ctx)) {
            if (!rec) problem("Speech recognition is not available on this phone")
            return
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        source = read
        out = ParcelFileDescriptor.AutoCloseOutputStream(write)
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(b: Bundle?) = result(g, b, final = false)
            override fun onResults(b: Bundle?) = result(g, b, final = true)
            override fun onError(error: Int) { if (g == gen && !finished) failed() }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
            // a recording runs as long as the watch records: no end on silence
            if (rec) putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 60_000L)
        })
    }

    private fun audio(seq: Int, block: ByteArray) {
        if (app == null || ended) return
        val pcm = order.take(seq, VoiceProto.decode(block))
        if (pcm.isEmpty()) return
        samples += pcm.size
        note?.add(pcm)
        wav?.let { f -> writer.execute { runCatching { f.write(le(pcm)) } } }
        val o = out ?: return
        // the recognizer takes 16 kHz: each sample and the one halfway to the next
        val up = ShortArray(pcm.size * 2)
        for (i in pcm.indices) {
            up[2 * i] = pcm[i]
            up[2 * i + 1] = ((pcm[i] + (if (i + 1 < pcm.size) pcm[i + 1] else pcm[i])) / 2).toShort()
        }
        writer.execute { runCatching { o.write(le(up)) } }
    }

    private fun end() {
        if (app == null || ended) return
        ended = true
        val o = out
        out = null
        // the end of the audio: the recognizer gives its final words
        writer.execute { runCatching { o?.close() } }
        if (recognizer == null) return finish()
        recognizer?.stopListening()
        watchdog(10_000)
    }

    private fun watchdog(ms: Long) {
        val g = gen
        main.postDelayed({ if (gen == g && !finished) finish() }, ms)
    }

    private fun result(g: Int, b: Bundle?, final: Boolean) {
        if (g != gen || finished) return
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotEmpty() }?.let {
            // a recording's recognizer may restart: what it heard before stays
            heard = if (record && final && heard.isNotEmpty() && !it.startsWith(heard)) "$heard $it" else it
        }
        if (final && (!record || ended)) return finish()
        if (heard != sent && System.currentTimeMillis() - sentAt > 250) {
            sent = heard
            sentAt = System.currentTimeMillis()
            send(VoiceProto.text(VoiceProto.PARTIAL, heard))
        }
    }

    /** The recognizer stopped early (silence, no network): what it has is shown, the end finishes it. */
    private fun failed() { if (ended) finish() }

    private fun finish() {
        if (finished || app == null) return
        finished = true
        val a = app!!
        val n = note
        when {
            n != null -> {
                note = null
                Hub.scope.launch {
                    val said = WhatsApp.sendVoice(n.toArray(), VoiceProto.rate.toInt())
                    runCatching { Hub.send(a, VoiceProto.text(VoiceProto.FINAL, said)) }
                }
            }
            record -> {
                val secs = samples / VoiceProto.rate.toInt()
                val name = saveFile()
                send(VoiceProto.text(VoiceProto.FINAL, name?.let { "Saved $it (${secs / 60}:%02d)".format(secs % 60) } ?: "Not saved"))
            }
            heard.isEmpty() -> send(VoiceProto.text(VoiceProto.PROBLEM, "Didn't catch that"))
            else -> send(VoiceProto.text(VoiceProto.FINAL, heard))
        }
        stop(keepFile = true)
    }

    private fun problem(why: String) {
        send(VoiceProto.text(VoiceProto.PROBLEM, why))
        finished = true
        stop(keepFile = false)
    }

    private fun send(m: ByteArray) {
        val a = app ?: return
        Hub.scope.launch { runCatching { Hub.send(a, m) } }
    }

    private fun stop(keepFile: Boolean) {
        recognizer?.destroy()
        recognizer = null
        val o = out
        out = null
        writer.execute { runCatching { o?.close() } }
        source?.let { s -> main.postDelayed({ runCatching { s.close() } }, 500) }
        source = null
        val w = wav; val f = wavFile
        wav = null
        if (w != null) writer.execute { runCatching { w.close() }; if (!keepFile) f?.delete() }
        if (!keepFile) wavFile = null
        pinger?.cancel()
        finished = true
        app = null
    }

    // ---- recordings

    private fun openFile() {
        val dir = folder(ctx).apply { mkdirs() }
        val f = File(dir, ".recording-$gen.wav")
        runCatching {
            val r = RandomAccessFile(f, "rw")
            r.setLength(0)
            r.write(ByteArray(44)) // the header, written at the end
            wav = r; wavFile = f
        }
    }

    /** The recording under its date, with the words beside it; its name, null if nothing was kept. */
    private fun saveFile(): String? {
        val w = wav ?: return null
        val f = wavFile ?: return null
        wav = null; wavFile = null
        val words = heard
        val n = samples
        val name = "Recording " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date())
        val dest = File(f.parentFile, "$name.wav")
        writer.execute {
            runCatching {
                w.seek(0); w.write(wavHeader(n, VoiceProto.rate.toInt())); w.close()
                if (n == 0) f.delete() else {
                    f.renameTo(dest)
                    if (words.isNotEmpty()) File(f.parentFile, "$name.txt").writeText(words)
                }
            }
        }
        return if (n == 0) null else name.removePrefix("Recording ")
    }

    fun wavHeader(samples: Int, rate: Int): ByteArray {
        val data = samples * 2
        fun i32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        fun i16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        return "RIFF".toByteArray() + i32(36 + data) + "WAVE".toByteArray() + "fmt ".toByteArray() + i32(16) + i16(1) + i16(1) +
            i32(rate) + i32(rate * 2) + i16(2) + i16(16) + "data".toByteArray() + i32(data)
    }

    private fun le(s: ShortArray): ByteArray {
        val b = ByteArray(s.size * 2)
        for (i in s.indices) { b[2 * i] = s[i].toByte(); b[2 * i + 1] = (s[i].toInt() shr 8).toByte() }
        return b
    }
}

/** Samples kept as they come (a voice note). */
class ShortArrayBuilder {
    private var a = ShortArray(8000 * 10)
    private var n = 0
    fun add(s: ShortArray) {
        if (n + s.size > a.size) a = a.copyOf(maxOf(a.size * 2, n + s.size))
        s.copyInto(a, n); n += s.size
    }
    fun toArray() = a.copyOf(n)
}
