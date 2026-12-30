package com.fmbox.radio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Settings typed in once on the setup screen (by the son). */
data class Config(
    val deviceId: String = "fmbox1",
    val mqttHost: String = "",
    val mqttPort: Int = 8883,
    val mqttUser: String = "",
    val mqttPass: String = "",
    val mqttTls: Boolean = true,
    val googleKey: String = "",          // optional Google Cloud key: better Tamil speech recognition
    val geminiKey: String = "",          // optional free Gemini key (aistudio.google.com): Tamil intro before each video
    val dadTown: String = "",            // Dad's town, for the weather on the TODAY button
    val chargeLow: Int = 30,             // start charging at or below this %
    val chargeHigh: Int = 80,            // stop charging at or above this %
) {
    companion object {
        fun load(ctx: Context): Config {
            val p = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)
            return Config(
                deviceId = p.getString("deviceId", "fmbox1")!!, mqttHost = p.getString("mqttHost", "")!!, mqttPort = p.getInt("mqttPort", 8883),
                mqttUser = p.getString("mqttUser", "")!!, mqttPass = p.getString("mqttPass", "")!!, mqttTls = p.getBoolean("mqttTls", true),
                googleKey = p.getString("googleKey", "")!!, geminiKey = p.getString("geminiKey", "")!!,
                dadTown = p.getString("dadTown", "")!!,
                chargeLow = p.getInt("chargeLow", 30), chargeHigh = p.getInt("chargeHigh", 80),
            )
        }
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences("config", Context.MODE_PRIVATE).edit()
            .putString("deviceId", deviceId).putString("mqttHost", mqttHost).putInt("mqttPort", mqttPort)
            .putString("mqttUser", mqttUser).putString("mqttPass", mqttPass).putBoolean("mqttTls", mqttTls)
            .putString("googleKey", googleKey).putInt("chargeLow", chargeLow).putInt("chargeHigh", chargeHigh)
            .putString("geminiKey", geminiKey).putString("dadTown", dadTown)
            .apply()
    }
}

/** What survives a restart: mode, station, volume, lists. Saved as JSON in a file. */
class State {
    var states = mutableListOf("TAMIL NADU", "PUDUCHERRY")
    var tv: MutableList<TvChannel> = Tamil.DEFAULT_TV.toMutableList()
    var mode = "fm"
    val index = mutableMapOf("fm" to 0, "tv" to 0, "yt" to 0, "saved" to 0)
    var ytResults = mutableListOf<YtItem>()
    var ytQuery = ""
    var saved = mutableListOf<YtItem>()             // Dad's saved YouTube videos
    var volume = 70
    var muted = false
    var power = true

    fun toJson(): JSONObject = JSONObject()
        .put("states", JSONArray(states))
        .put("tv", JSONArray(tv.map { tvJson(it) }))
        .put("mode", mode)
        .put("index", JSONObject(index as Map<*, *>))
        .put("yt_results", JSONArray(ytResults.map { JSONObject().put("title", it.title).put("url", it.url) }))
        .put("saved", JSONArray(saved.map { JSONObject().put("title", it.title).put("url", it.url) }))
        .put("yt_query", ytQuery).put("volume", volume).put("muted", muted).put("power", power)

    companion object {
        fun tvJson(c: TvChannel) = JSONObject().put("name", c.name).put("url", c.url).put("words", JSONArray(c.words))

        fun tvFrom(o: JSONObject) = TvChannel(
            o.getString("name"), o.optString("url"),
            o.optJSONArray("words")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
        )

        fun fromJson(j: JSONObject) = State().apply {
            j.optJSONArray("states")?.let { a -> states = (0 until a.length()).map { a.getString(it) }.toMutableList() }
            j.optJSONArray("tv")?.let { a -> tv = (0 until a.length()).map { tvFrom(a.getJSONObject(it)) }.toMutableList() }
            mode = j.optString("mode", "fm")
            j.optJSONObject("index")?.let { o -> for (k in listOf("fm", "tv", "yt", "saved")) index[k] = o.optInt(k, 0) }
            j.optJSONArray("yt_results")?.let { a ->
                ytResults = (0 until a.length()).map { a.getJSONObject(it).let { o -> YtItem(o.getString("title"), o.getString("url")) } }.toMutableList()
            }
            j.optJSONArray("saved")?.let { a ->
                saved = (0 until a.length()).map { a.getJSONObject(it).let { o -> YtItem(o.getString("title"), o.getString("url")) } }.toMutableList()
            }
            ytQuery = j.optString("yt_query")
            volume = j.optInt("volume", 70)
            muted = j.optBoolean("muted")
            power = j.optBoolean("power", true)
        }
    }
}
