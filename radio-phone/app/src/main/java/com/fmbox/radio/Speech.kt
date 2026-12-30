package com.fmbox.radio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Tamil voice in and out.
 * - Speaking: Android's own text-to-speech in Tamil (free, works offline once the Tamil voice is
 *   downloaded in Settings > Text-to-speech > Speech Services by Google > Install voice data > Tamil).
 * - Listening, phone mic (keypad): Android's speech recognizer in Tamil (free).
 * - Listening, hand remote: the remote sends its own audio, so it is sent to Google Cloud
 *   Speech-to-Text if a key is set (best), else to Google's free unofficial endpoint.
 */
class Speech(private val ctx: Context, private val key: () -> String, private val geminiKey: () -> String = { "" }) {
    private val main = Handler(Looper.getMainLooper())
    private val done = mutableMapOf<String, () -> Unit>()
    private var ttsReady = false
    private var counter = 0
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(ctx) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                val r = tts.setLanguage(Locale("ta", "IN"))
                if (r < 0) Log.w(TAG, "Tamil voice missing: install it in Settings > Text-to-speech")
                tts.setSpeechRate(0.9f)
                tts.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = finish(id)
            @Deprecated("old API") override fun onError(id: String) = finish(id)
            override fun onError(id: String, code: Int) = finish(id)
        })
    }

    private fun finish(id: String) {
        val cb = synchronized(done) { done.remove(id) } ?: return
        main.post(cb)
    }

    /** Speak Tamil text, then run [then] on the main thread. */
    fun say(text: String, then: (() -> Unit)? = null) {
        Log.i(TAG, "say: $text")
        if (!ttsReady) { main.postDelayed({ say(text, then) }, 500); return }
        val id = "u${counter++}"
        synchronized(done) { done.clear(); if (then != null) done[id] = then }   // a new message replaces the old one
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
    }

    fun stopSpeaking() { synchronized(done) { done.clear() }; tts.stop() }

    // ---------------------------------------------------------------- phone mic (keypad hold)
    private var recognizer: SpeechRecognizer? = null
    private var micResult: ((String) -> Unit)? = null

    /** Start listening on the phone mic. Call on the main thread. */
    fun startPhoneMic(onText: (String) -> Unit) {
        micResult = onText
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(ctx).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle) {
                val text = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                micResult?.invoke(text); micResult = null
            }
            override fun onError(error: Int) { micResult?.invoke(""); micResult = null }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ta-IN")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
        })
    }

    fun stopPhoneMic() = recognizer?.stopListening()
    fun cancelPhoneMic() { micResult = null; recognizer?.cancel() }

    // ---------------------------------------------------------------- remote audio (16 kHz PCM)
    /** Speech to text for 16-bit 16 kHz mono PCM (little endian). Blocking: call on a background thread. */
    fun recognizePcm(pcm: ByteArray): String = runCatching {
        // Google Cloud key (best) -> free Gemini key -> Google's old free endpoint (may stop working any day)
        when {
            key().isNotEmpty() -> cloud(pcm)
            geminiKey().isNotEmpty() -> gemini(pcm) ?: free(pcm)
            else -> free(pcm)
        }
    }.getOrElse { Log.w(TAG, "recognize failed", it); "" }.trim().also { Log.i(TAG, "heard: $it") }

    private fun cloud(pcm: ByteArray): String {
        val body = JSONObject()
            .put("config", JSONObject().put("encoding", "LINEAR16").put("sampleRateHertz", 16000)
                .put("languageCode", "ta-IN").put("alternativeLanguageCodes", org.json.JSONArray(listOf("en-IN"))))
            .put("audio", JSONObject().put("content", Base64.encodeToString(pcm, Base64.NO_WRAP)))
        val c = URL("https://speech.googleapis.com/v1p1beta1/speech:recognize?key=${key()}").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10000; c.readTimeout = 20000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val res = JSONObject(c.inputStream.use { it.readBytes().decodeToString() })
        val results = res.optJSONArray("results") ?: return ""
        return (0 until results.length()).joinToString(" ") {
            results.getJSONObject(it).getJSONArray("alternatives").getJSONObject(0).optString("transcript")
        }
    }

    /** Google's free endpoint (the one Chrome used). No key needed, but it may stop working any day. */
    /** Tamil speech to text with Gemini (free key from aistudio.google.com): the audio goes as a small WAV. */
    private fun gemini(pcm: ByteArray): String? = runCatching {
        val wav = java.io.ByteArrayOutputStream().apply {
            fun le(v: Int, n: Int) { for (k in 0 until n) write(v shr (8 * k) and 0xFF) }
            write("RIFF".toByteArray()); le(36 + pcm.size, 4); write("WAVEfmt ".toByteArray()); le(16, 4); le(1, 2); le(1, 2)
            le(16000, 4); le(32000, 4); le(2, 2); le(16, 2); write("data".toByteArray()); le(pcm.size, 4); write(pcm)
        }.toByteArray()
        val body = JSONObject().put("contents", org.json.JSONArray().put(JSONObject().put("parts", org.json.JSONArray()
            .put(JSONObject().put("text", "Write down exactly what is said in this Tamil voice command, in Tamil script. Output only the words, nothing else. If nothing is said, output nothing."))
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", Base64.encodeToString(wav, Base64.NO_WRAP)))))))
            .put("generationConfig", JSONObject().put("temperature", 0).put("maxOutputTokens", 1024)).toString()
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent").openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 15000; c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", geminiKey())
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode != 200) { Log.w(TAG, "gemini stt HTTP ${c.responseCode}"); return null }
        val parts = JSONObject(c.inputStream.bufferedReader().readText())
            .getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        (0 until parts.length()).map { parts.getJSONObject(it) }.filter { !it.optBoolean("thought") }
            .joinToString(" ") { it.optString("text") }.trim()
    }.getOrElse { Log.w(TAG, "gemini stt failed", it); null }

    private fun free(pcm: ByteArray): String {
        val be = ByteArray(pcm.size)                      // audio/l16 is big endian
        for (i in 0 until pcm.size - 1 step 2) { be[i] = pcm[i + 1]; be[i + 1] = pcm[i] }
        val c = URL("https://www.google.com/speech-api/v2/recognize?client=chromium&lang=ta-IN&key=AIzaSyBOti4mM-6x9WDnZIjIeyEU21OpBXqWBgw")
            .openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10000; c.readTimeout = 20000
        c.setRequestProperty("Content-Type", "audio/l16; rate=16000")
        c.outputStream.use { it.write(be) }
        val lines = c.inputStream.use { it.readBytes().decodeToString() }.lines()
        for (line in lines) {
            val r = runCatching { JSONObject(line).getJSONArray("result") }.getOrNull() ?: continue
            if (r.length() > 0) return r.getJSONObject(0).getJSONArray("alternative").getJSONObject(0).optString("transcript")
        }
        return ""
    }

    fun close() { tts.shutdown(); recognizer?.destroy() }

    companion object { private const val TAG = "speech" }
}
