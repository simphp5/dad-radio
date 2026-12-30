package com.fmbox.radio

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * A short spoken Tamil introduction before each YouTube video, so Dad knows what is coming:
 * for a film song the film, year, music director, singers, lyricist, hero, heroine and director;
 * for a full film also the story in one line and why it is known; for anything else what it is and who made it.
 *
 * With a free Gemini key (aistudio.google.com) Gemini writes it in Tamil. Without a key, or if Gemini fails,
 * the details are picked out of the video's description (music labels list them there), else just the title.
 * Intros are kept, so each video costs at most one Gemini call.
 */
object Intro {
    private const val TAG = "intro"
    private val MODELS = listOf("gemini-2.5-flash", "gemini-flash-latest", "gemini-2.0-flash")

    fun get(ctx: Context, key: String, url: String, p: Media.Playable): String {
        val prefs = ctx.getSharedPreferences("intros", Context.MODE_PRIVATE)
        val id = "i" + url.hashCode()
        prefs.getString(id, null)?.let { return it }
        val text = (if (key.isNotEmpty()) gemini(key, p) else null) ?: fromDescription(p)
        if (prefs.all.size > 500) prefs.edit().clear().apply()
        prefs.edit().putString(id, text).apply()
        return text
    }

    // ------------------------------------------------------------ Gemini
    private fun prompt(p: Media.Playable) = """
        You introduce a YouTube video, in spoken Tamil, to an elderly blind Tamil man just before it plays.
        Title: ${p.title}
        Channel: ${p.uploader}
        Length: ${p.seconds / 60} minutes
        Description: ${p.description.take(1500)}

        Write 2 to 4 short, simple spoken sentences in Tamil script only. Write every name in Tamil letters, no English letters.
        - Film song: say the song's first words or name, then film name and year, music director, singers, lyricist, hero, heroine, director.
        - Full film: film name and year, director, music director, hero and heroine, the story in one line, and why it is well known (awards, a big hit, famous songs).
        - Anything else (news, speech, devotional, comedy, interview): say what it is about and who is speaking or who made it.
        Only say facts you are sure of; leave out anything you are not sure of. No greetings, no lists, no markdown. Output only the sentences.
    """.trimIndent()

    private fun gemini(key: String, p: Media.Playable): String? {
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt(p))))))
            .put("generationConfig", JSONObject().put("temperature", 0.3).put("maxOutputTokens", 2048))
            .toString()
        for (model in MODELS) {
            val text = runCatching {
                val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent").openConnection() as HttpURLConnection
                c.connectTimeout = 6000; c.readTimeout = 12000
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode != 200) {
                    Log.w(TAG, "$model: HTTP ${c.responseCode} ${c.errorStream?.bufferedReader()?.readText()?.take(200)}")
                    if (c.responseCode != 404) return null      // bad key or daily limit: no point trying other models
                    return@runCatching null
                }
                val parts = JSONObject(c.inputStream.bufferedReader().readText())
                    .getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                (0 until parts.length()).map { parts.getJSONObject(it) }
                    .filter { !it.optBoolean("thought") }.joinToString(" ") { it.optString("text") }
                    .replace(Regex("[*#_`]"), "").replace(Regex("\\s+"), " ").trim()
            }.getOrElse { Log.w(TAG, "$model failed", it); null }
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    // ------------------------------------------------------------ no key: read the description
    private val FIELDS = listOf(
        "படம்" to Regex("^(movie|film|album)\\s*(name)?\\s*[:\\-–]\\s*(.+)$", RegexOption.IGNORE_CASE),
        "இசை" to Regex("^(music|music director|composer|music composed by|music by)\\s*[:\\-–]\\s*(.+)$", RegexOption.IGNORE_CASE),
        "பாடியவர்கள்" to Regex("^(singers?|sung by|vocals?|singer\\(s\\))\\s*[:\\-–]\\s*(.+)$", RegexOption.IGNORE_CASE),
        "பாடல் வரிகள்" to Regex("^(lyrics?|lyricist|lyrics by|written by)\\s*[:\\-–]\\s*(.+)$", RegexOption.IGNORE_CASE),
        "நடிப்பு" to Regex("^(star ?cast|starring|cast|actors?)\\s*[:\\-–]\\s*(.+)$", RegexOption.IGNORE_CASE),
        "இயக்கம்" to Regex("^(director|directed by|direction)\\s*[:\\-–]\\s*(.+)$", RegexOption.IGNORE_CASE),
    )

    fun fromDescription(p: Media.Playable): String {
        val found = linkedMapOf<String, String>()
        for (raw in p.description.lines()) {
            val line = raw.trim().replace(Regex("^[^\\p{L}]+"), "")     // drop bullets and emoji in front
            for ((label, re) in FIELDS) {
                if (label in found) continue
                val m = re.find(line) ?: continue
                found[label] = m.groupValues.last().trim().take(80)
            }
        }
        val year = Regex("\\b(19[4-9]\\d|20[0-4]\\d)\\b").find(p.description)?.value
        val parts = mutableListOf(p.title)
        found["படம்"]?.let { parts += "படம் $it" + (year?.let { y -> ", $y" } ?: "") }
        for (k in listOf("இசை", "பாடியவர்கள்", "பாடல் வரிகள்", "நடிப்பு", "இயக்கம்")) found[k]?.let { parts += "$k $it" }
        return parts.joinToString(". ")
    }
}
