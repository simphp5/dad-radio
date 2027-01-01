package com.fmbox.kodai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/** Speaks one reminder in Tamil (English if the phone has no Tamil voice). The radio goes quieter meanwhile. */
object Speaker {
    fun text(say: ChargeReminder.Say, percent: Int, tamil: Boolean) = when (say) {
        ChargeReminder.Say.CONNECT ->
            if (tamil) "போன் சார்ஜ் $percent சதவீதம் தான் உள்ளது. சார்ஜரை இணைக்கவும்." else "Battery is $percent percent. Please connect the charger."
        ChargeReminder.Say.REMOVE ->
            if (tamil) "போன் சார்ஜ் $percent சதவீதம் ஆகிவிட்டது. சார்ஜரை எடுத்துவிடவும்." else "Battery is $percent percent. Please remove the charger."
    }

    fun say(context: Context, say: ChargeReminder.Say, percent: Int) {
        val ctx = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val audio = ctx.getSystemService(AudioManager::class.java)
        val wake = ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kodaifm:voice")
        wake.acquire(40_000)
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        var tts: TextToSpeech? = null
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            tts?.shutdown()
            audio.abandonAudioFocusRequest(focus)
            if (wake.isHeld) wake.release()
        }
        tts = TextToSpeech(ctx) { ok ->
            main.post {                                // posted, so "tts" is set even if the answer came at once
                val t = tts
                if (ok != TextToSpeech.SUCCESS || t == null || finished) { Log.w("KodaiFm", "no voice on this phone"); finish(); return@post }
                val tamil = t.setLanguage(Locale("ta", "IN")) >= TextToSpeech.LANG_AVAILABLE
                if (!tamil) t.setLanguage(Locale.ENGLISH)
                t.setAudioAttributes(attrs)
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { main.post { finish() } }
                    @Deprecated("old API") override fun onError(id: String?) { main.post { finish() } }
                })
                audio.requestAudioFocus(focus)
                if (t.speak(text(say, percent, tamil), TextToSpeech.QUEUE_FLUSH, null, "charge") != TextToSpeech.SUCCESS) finish()
            }
        }
        main.postDelayed({ finish() }, 35_000)
    }
}
