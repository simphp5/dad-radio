package com.fmbox.radio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar

/**
 * Phone calls on the radio phone: says who is calling, the CALL button answers (on loudspeaker) or cuts.
 * Needs the phone permissions given on the setup screen.
 */
class Calls(private val ctx: Context, private val onRinging: (String) -> Unit, private val onEnded: () -> Unit) {
    private val tm = ctx.getSystemService(TelephonyManager::class.java)
    private val telecom = ctx.getSystemService(TelecomManager::class.java)
    private val audio = ctx.getSystemService(AudioManager::class.java)
    @Volatile var ringing = false; private set
    @Volatile var inCall = false; private set
    val active get() = ringing || inCall

    @Suppress("DEPRECATION")
    private val listener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, number: String?) {
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> { ringing = true; onRinging(callerName(number)) }
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    ringing = false; inCall = true
                    android.os.Handler(ctx.mainLooper).postDelayed({ speaker() }, 1200)   // answered or dialled: loudspeaker
                }
                TelephonyManager.CALL_STATE_IDLE -> {
                    val was = active
                    ringing = false; inCall = false
                    runCatching { audio.isSpeakerphoneOn = false }
                    if (was) onEnded()
                }
            }
        }
    }

    /** Call on the main thread. */
    @Suppress("DEPRECATION")
    fun start() = runCatching { tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE) }.onFailure { Log.w(TAG, "no phone permission", it) }

    @Suppress("DEPRECATION")
    fun stop() = runCatching { tm.listen(listener, PhoneStateListener.LISTEN_NONE) }

    /** The CALL button: ringing = answer on loudspeaker; talking = cut. Returns false when there is no call. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun button(): Boolean = runCatching {
        when {
            ringing -> {
                telecom.acceptRingingCall()
                android.os.Handler(ctx.mainLooper).postDelayed({ speaker() }, 1200)
                true
            }
            inCall -> { if (Build.VERSION.SDK_INT >= 28) telecom.endCall(); true }
            else -> false
        }
    }.getOrElse { Log.w(TAG, "call button failed", it); active }

    /** Voice dialling: the contact (name to number) that sounds most like [spoken], or null. */
    fun find(spoken: String): Pair<String, String>? = runCatching {
        val want = Tamil.skeleton(spoken)
        val alias = Tamil.RELATIONS[spoken.trim()] ?: emptyList()
        var best: Pair<String, String>? = null; var bestScore = 99
        ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue; val num = c.getString(1) ?: continue
                val low = name.lowercase()
                val score = when {
                    low == spoken.lowercase().trim() || low.contains(spoken.lowercase().trim()) -> 0
                    alias.any { low == it || low.split(" ").contains(it) } -> 0
                    else -> {
                        val sk = Tamil.skeleton(name)
                        val first = Tamil.skeleton(name.split(" ").first())
                        when {
                            want.length >= 2 && (sk == want || first == want) -> 1
                            want.length >= 3 && (sk.startsWith(want) || first.startsWith(want)) -> 2
                            want.length >= 3 && distance(first, want) <= 1 -> 3
                            else -> 99
                        }
                    }
                }
                if (score < bestScore) { bestScore = score; best = name to num }
            }
        }
        best
    }.getOrElse { Log.w(TAG, "contact lookup failed", it); null }

    @SuppressLint("MissingPermission")
    fun ring(number: String) = runCatching { telecom.placeCall(Uri.fromParts("tel", number, null), null) }
        .onFailure { Log.w(TAG, "dial failed", it) }.isSuccess

    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    /** Hold CALL while it rings: decline. */
    @SuppressLint("MissingPermission")
    fun decline() = runCatching { if (Build.VERSION.SDK_INT >= 28 && active) telecom.endCall() }

    @Suppress("DEPRECATION")
    private fun speaker() = runCatching {
        audio.mode = AudioManager.MODE_IN_CALL
        audio.isSpeakerphoneOn = true
        audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0)
    }

    /** Contact name, else the number read in pairs, else "unknown number". */
    private fun callerName(number: String?): String {
        if (number.isNullOrBlank()) return "தெரியாத எண்"
        val name = runCatching {
            ctx.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return name ?: number.takeLast(10).chunked(2).joinToString(" ")
    }

    companion object { private const val TAG = "calls" }
}

/** Today's Canara Bank SMS, read out in Tamil. */
object BankSms {
    private const val TAG = "sms"

    data class Sms(val time: Long, val body: String)

    fun isCanara(address: String, body: String) =
        address.uppercase().let { "CANBNK" in it || "CANARA" in it || "CNRB" in it } || body.contains("canara", ignoreCase = true)

    /** All of today's messages count, and the Canara Bank ones (newest first). */
    fun today(ctx: Context): Pair<Int, List<Sms>> = runCatching {
        val midnight = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val out = mutableListOf<Sms>(); var all = 0
        ctx.contentResolver.query(Uri.parse("content://sms/inbox"), arrayOf("address", "body", "date"),
            "date >= ?", arrayOf(midnight.toString()), "date DESC")?.use { c ->
            while (c.moveToNext()) {
                all++
                val addr = c.getString(0) ?: ""; val body = c.getString(1) ?: ""
                if (isCanara(addr, body)) out += Sms(c.getLong(2), body)
            }
        }
        all to out
    }.getOrElse { Log.w(TAG, "can't read SMS (permission?)", it); 0 to emptyList() }

    private fun clock(t: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        val hr = c.get(Calendar.HOUR_OF_DAY); val h = if (hr % 12 == 0) 12 else hr % 12
        val part = when { hr < 12 -> "காலை"; hr < 16 -> "மதியம்"; hr < 19 -> "மாலை"; else -> "இரவு" }
        return "$part $h மணி ${c.get(Calendar.MINUTE)} நிமிடம்"
    }

    /** The whole spoken text for the MESSAGES button. Blocking: call on a background thread. */
    fun spoken(ctx: Context, geminiKey: String): String {
        val (all, list) = today(ctx)
        if (list.isEmpty()) return "இன்று உங்களுக்கு $all செய்திகள் வந்துள்ளன. அதில் வங்கி செய்தி எதுவும் இல்லை"
        // "Today you have 20 messages. 3 of them are from Canara Bank."
        val sb = StringBuilder("இன்று உங்களுக்கு $all செய்திகள் வந்துள்ளன. அதில் ${list.size} கனரா வங்கி செய்திகள். ")
        list.take(5).forEachIndexed { i, m ->
            sb.append("செய்தி ${i + 1}, ${clock(m.time)}. ").append(toTamil(geminiKey, m.body)).append(". ")
        }
        if (list.size > 5) sb.append("மீதமுள்ள செய்திகளை மகனிடம் கேளுங்கள். ")
        return sb.toString()
    }

    private fun hasOtp(body: String) = Regex("\\b(otp|one time password|verification code)\\b", RegexOption.IGNORE_CASE).containsMatchIn(body)
    private const val OTP_WARNING = "இது ரகசிய எண். வங்கி ஒருபோதும் இதைக் கேட்காது. யாரிடமும் சொல்லாதீர்கள்."

    /** Bank SMS in simple spoken Tamil. Gemini with a key; else Google Translate; else the original. */
    fun toTamil(key: String, body: String): String {
        if (key.isNotEmpty()) gemini(key, body)?.let { return it }
        val t = googleTranslate(body) ?: body
        return if (hasOtp(body)) "$t. $OTP_WARNING" else t
    }

    private fun gemini(key: String, body: String): String? = runCatching {
        val prompt = """
            Turn this Indian bank SMS into one or two short, simple spoken Tamil sentences for an elderly blind man.
            Say whether money was credited (வரவு) or debited (பற்று), the amount in rupees in words, from or to whom if given, and the balance if given.
            For an account or card number say only its last 4 digits. Write Tamil script only, no markdown.
            If it contains an OTP or code, do not read the code; instead say: "$OTP_WARNING"
            SMS: $body
        """.trimIndent()
        val req = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 1024)).toString()
        val c = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent").openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 12000; c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", key)
        c.outputStream.use { it.write(req.toByteArray()) }
        if (c.responseCode != 200) return null
        val parts = JSONObject(c.inputStream.bufferedReader().readText())
            .getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        (0 until parts.length()).map { parts.getJSONObject(it) }.filter { !it.optBoolean("thought") }
            .joinToString(" ") { it.optString("text") }.replace(Regex("[*#_`]"), "").trim().ifEmpty { null }
    }.getOrElse { Log.w(TAG, "gemini failed", it); null }

    private fun googleTranslate(body: String): String? = runCatching {
        // OTP digits are hidden before sending, so they are never read out
        val safe = if (hasOtp(body)) body.replace(Regex("\\b\\d{4,8}\\b"), "") else body
        val u = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ta&dt=t&q=" + URLEncoder.encode(safe, "UTF-8")
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 10000
        val arr = JSONArray(c.inputStream.bufferedReader().readText()).getJSONArray(0)
        (0 until arr.length()).joinToString("") { arr.getJSONArray(it).optString(0) }.trim().ifEmpty { null }
    }.getOrElse { Log.w(TAG, "translate failed", it); null }
}
