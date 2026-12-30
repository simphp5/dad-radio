package com.fmbox.radio

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.util.Calendar

/**
 * The TODAY (இன்று) button: time, English and Tamil date, tithi and star, today's festivals and
 * special days (pournami, amavasai, ekadasi, pradosham...), a little aanmiga information, Rahu kalam,
 * the weather in Dad's town, and the next special day.
 *
 * Tithi and star are worked out on the phone from the sun and moon positions (no internet needed);
 * they can be a few hours off near a change, so a festival may rarely land a day early or late.
 */
object Today {
    private const val TAG = "today"

    private val TITHI = listOf("பிரதமை", "துவிதியை", "திருதியை", "சதுர்த்தி", "பஞ்சமி", "சஷ்டி", "சப்தமி", "அஷ்டமி",
        "நவமி", "தசமி", "ஏகாதசி", "துவாதசி", "திரயோதசி", "சதுர்த்தசி")
    private val STARS = listOf("அஸ்வினி", "பரணி", "கார்த்திகை", "ரோகிணி", "மிருகசீரிஷம்", "திருவாதிரை", "புனர்பூசம்", "பூசம்",
        "ஆயில்யம்", "மகம்", "பூரம்", "உத்திரம்", "அஸ்தம்", "சித்திரை", "சுவாதி", "விசாகம்", "அனுஷம்", "கேட்டை", "மூலம்",
        "பூராடம்", "உத்திராடம்", "திருவோணம்", "அவிட்டம்", "சதயம்", "பூரட்டாதி", "உத்திரட்டாதி", "ரேவதி")
    // Sunday first. Deity of the day, Rahu kalam, Emagandam (for a 6 AM sunrise, as printed in Tamil calendars)
    private val DAY_GOD = listOf("ஞாயிறு சூரிய பகவானுக்கு உகந்த நாள்", "திங்கள் சிவபெருமானுக்கு உகந்த நாள்",
        "செவ்வாய் முருகப்பெருமானுக்கு உகந்த நாள்", "புதன் பெருமாளுக்கு உகந்த நாள்",
        "வியாழன் குரு பகவான், தட்சிணாமூர்த்திக்கு உகந்த நாள்", "வெள்ளி அம்மன், மகாலட்சுமிக்கு உகந்த நாள்",
        "சனி பெருமாள், சனீஸ்வர பகவானுக்கு உகந்த நாள்")
    private val RAHU = listOf("மாலை 4:30 முதல் 6 மணி வரை", "காலை 7:30 முதல் 9 மணி வரை", "மதியம் 3 முதல் 4:30 வரை",
        "மதியம் 12 முதல் 1:30 வரை", "மதியம் 1:30 முதல் 3 மணி வரை", "காலை 10:30 முதல் 12 மணி வரை", "காலை 9 முதல் 10:30 வரை")
    private val EMA = listOf("மதியம் 12 முதல் 1:30 வரை", "காலை 10:30 முதல் 12 மணி வரை", "காலை 9 முதல் 10:30 வரை",
        "காலை 7:30 முதல் 9 மணி வரை", "காலை 6 முதல் 7:30 வரை", "மதியம் 3 முதல் 4:30 வரை", "மதியம் 1:30 முதல் 3 மணி வரை")

    // ------------------------------------------------------------ sun and moon
    /** Days since J2000 at a time given in UTC hours/minutes of [d]. */
    private fun days(d: LocalDate, h: Int, m: Int) = d.toEpochDay() + 2440587.5 + (h + m / 60.0) / 24.0 - 2451545.0
    private fun norm(x: Double) = ((x % 360) + 360) % 360
    private fun sun(n: Double): Double {
        val g = Math.toRadians(357.528 + 0.9856003 * n)
        return 280.460 + 0.9856474 * n + 1.915 * Math.sin(g) + 0.020 * Math.sin(2 * g)
    }
    private fun moon(n: Double): Double {
        val mp = Math.toRadians(134.963 + 13.064993 * n); val m = Math.toRadians(357.529 + 0.98560028 * n)
        val dd = Math.toRadians(297.850 + 12.190749 * n); val f = Math.toRadians(93.272 + 13.229350 * n)
        return 218.316 + 13.176396 * n + 6.289 * Math.sin(mp) + 1.274 * Math.sin(2 * dd - mp) + 0.658 * Math.sin(2 * dd) +
            0.214 * Math.sin(2 * mp) - 0.186 * Math.sin(m) - 0.114 * Math.sin(2 * f)
    }
    private fun ayanamsa(n: Double) = 23.853 + n / 365.25 * 0.013969

    /** Tithi 0..29 (14 = pournami, 29 = amavasai) at an IST hour of the day. */
    fun tithi(d: LocalDate, istHour: Double = 6.0): Int {
        val utc = istHour - 5.5
        val n = days(d, 0, 0) + utc / 24.0
        return (norm(moon(n) - sun(n)) / 12).toInt()
    }
    fun star(d: LocalDate): Int { val n = days(d, 0, 30); return (norm(moon(n) - ayanamsa(n)) / (360.0 / 27)).toInt() }
    private fun sunSign(d: LocalDate): Int { val n = days(d, 0, 30); return (norm(sun(n) - ayanamsa(n)) / 30).toInt() }

    /** Lunar month = the sun's sign at the new moon that started it (4 = Bhadrapada, 5 = Ashvin, 9 = Magha ...). */
    private fun lunarMonth(d: LocalDate): Int {
        for (k in 0..31) {
            val x = d.minusDays(k.toLong())
            if (tithi(x) <= 4 && tithi(x.minusDays(1)) >= 25) return sunSign(x)
        }
        return sunSign(d)
    }

    // ------------------------------------------------------------ special days
    fun specials(d: LocalDate): List<String> {
        val out = mutableListOf<String>()
        val t = tithi(d); val s = star(d)
        val (tm, td) = Tamil.tamilDate(d.year, d.monthValue, d.dayOfMonth)
        val lm = lunarMonth(d)
        // festivals
        if (tm == 8 && Tamil.tamilDate(d.plusDays(1).year, d.plusDays(1).monthValue, d.plusDays(1).dayOfMonth).first == 9) out += "போகிப் பண்டிகை"
        if (tm == 9 && td == 1) out += "தைப் பொங்கல்"
        if (tm == 9 && td == 2) out += "மாட்டுப் பொங்கல்"
        if (tm == 9 && td == 3) out += "காணும் பொங்கல்"
        if (tm == 0 && td == 1) out += "தமிழ்ப் புத்தாண்டு"
        if (tm == 3 && td == 18) out += "ஆடிப் பெருக்கு"
        if (lm == 4 && tithi(d, 12.0) == 3) out += "விநாயகர் சதுர்த்தி"
        if (lm == 3 && tithi(d, 23.9) == 22) out += "கிருஷ்ண ஜெயந்தி"
        if (lm == 4 && t == 29) out += "மகாளய அமாவாசை"
        if (lm == 5 && t == 8) out += "சரஸ்வதி பூஜை, ஆயுத பூஜை"
        if (lm == 5 && t == 9) out += "விஜயதசமி"
        if (lm == 5 && t == 28) out += "தீபாவளி"
        if (lm == 6 && t == 5) out += "கந்த சஷ்டி, சூரசம்ஹாரம்"
        if (lm == 9 && tithi(d, 23.9) == 28) out += "மகா சிவராத்திரி"
        if (lm == 11 && t == 8) out += "ஸ்ரீ ராம நவமி"
        if (tm == 8 && t == 10) out += "வைகுண்ட ஏகாதசி"
        if (tm == 9 && t == 29) out += "தை அமாவாசை"
        if (tm == 3 && t == 29) out += "ஆடி அமாவாசை"
        if (tm == 0 && t == 14) out += "சித்ரா பௌர்ணமி"
        if (tm == 9 && s == 7) out += "தைப்பூசம்"
        if (tm == 11 && s == 11) out += "பங்குனி உத்திரம்"
        if (tm == 1 && s == 15) out += "வைகாசி விசாகம்"
        if (tm == 7 && s == 2) out += "திருக்கார்த்திகை தீபம்"
        if (tm == 8 && s == 5) out += "ஆருத்ரா தரிசனம்"
        if (tm == 10 && s == 9) out += "மாசி மகம்"
        if (tm == 3 && s == 10) out += "ஆடிப் பூரம்"
        // national days
        when (d.monthValue to d.dayOfMonth) {
            1 to 1 -> out += "ஆங்கிலப் புத்தாண்டு"; 1 to 26 -> out += "குடியரசு தினம்"; 8 to 15 -> out += "சுதந்திர தினம்"
            10 to 2 -> out += "காந்தி ஜெயந்தி"; 12 to 25 -> out += "கிறிஸ்துமஸ்"
        }
        // every month
        if (t == 14) out += "பௌர்ணமி"
        if (t == 29) out += "அமாவாசை"
        if (t == 10 || t == 25) out += "ஏகாதசி விரதம்"
        if (tithi(d, 18.0).let { it == 12 || it == 27 }) out += "பிரதோஷம்"
        if (t == 5) out += "சஷ்டி விரதம்"
        if (tithi(d, 21.0) == 18) out += "சங்கடஹர சதுர்த்தி"
        if (tithi(d, 23.9) == 28 && "மகா சிவராத்திரி" !in out) out += "மாத சிவராத்திரி"
        if (s == 2) out += "கிருத்திகை"
        return out.distinct()
    }

    private fun tithiName(t: Int) = when (t) {
        14 -> "பௌர்ணமி"; 29 -> "அமாவாசை"
        else -> (if (t < 15) "வளர்பிறை " else "தேய்பிறை ") + TITHI[t % 15]
    }

    /** Next pournami/amavasai or festival after today, as "N நாளில் X". */
    private fun next(d: LocalDate): String? {
        for (k in 1..45) {
            val x = d.plusDays(k.toLong())
            val sp = specials(x).filter { it != "கிருத்திகை" && it != "சஷ்டி விரதம்" }
            if (sp.isNotEmpty()) return (if (k == 1) "நாளை" else "இன்னும் $k நாளில்") + " ${sp.first()}"
        }
        return null
    }

    // ------------------------------------------------------------ weather (Open-Meteo, free, no key)
    private val WEATHER = mapOf(0 to "வானம் தெளிவாக உள்ளது", 1 to "பெரும்பாலும் தெளிவு", 2 to "சிறிது மேகமூட்டம்", 3 to "மேகமூட்டம்",
        45 to "பனிமூட்டம்", 48 to "பனிமூட்டம்", 51 to "லேசான தூறல்", 53 to "தூறல்", 55 to "அதிக தூறல்",
        61 to "லேசான மழை", 63 to "மழை", 65 to "கனமழை", 80 to "இடையிடையே மழை", 81 to "மழை", 82 to "கனமழை",
        95 to "இடியுடன் மழை", 96 to "இடியுடன் கனமழை", 99 to "இடியுடன் கனமழை")

    private fun get(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 8000
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    /** Weather in Dad's town; the town's position is looked up once and kept. Blocking. */
    fun weather(ctx: Context, town: String, full: Boolean): String? = runCatching {
        if (town.isBlank()) return null
        val p = ctx.getSharedPreferences("town", Context.MODE_PRIVATE)
        if (p.getString("name", "") != town) {
            val r = get("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&countryCode=IN&name=" + URLEncoder.encode(town, "UTF-8"))
                .getJSONArray("results").getJSONObject(0)
            p.edit().putString("name", town).putString("lat", r.getDouble("latitude").toString())
                .putString("lon", r.getDouble("longitude").toString()).apply()
        }
        val w = get("https://api.open-meteo.com/v1/forecast?latitude=${p.getString("lat", "")}&longitude=${p.getString("lon", "")}" +
            "&current=temperature_2m,weather_code&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=Asia%2FKolkata&forecast_days=1")
        val cur = w.getJSONObject("current"); val day = w.getJSONObject("daily")
        val now = "இப்போது ${Math.round(cur.getDouble("temperature_2m"))} டிகிரி, ${WEATHER[cur.getInt("weather_code")] ?: ""}"
        if (!full) return "வானிலை: $now"
        val rain = day.getJSONArray("precipitation_probability_max").optInt(0, 0)
        "வானிலை: $now. இன்று அதிகபட்சம் ${Math.round(day.getJSONArray("temperature_2m_max").getDouble(0))}, " +
            "குறைந்தபட்சம் ${Math.round(day.getJSONArray("temperature_2m_min").getDouble(0))} டிகிரி. " +
            (if (rain >= 50) "மழை வர வாய்ப்பு அதிகம், $rain சதவீதம். குடை எடுத்துச் செல்லுங்கள்" else if (rain >= 20) "மழை வர சிறிது வாய்ப்பு, $rain சதவீதம்" else "மழை வாய்ப்பு குறைவு")
    }.getOrElse { Log.w(TAG, "weather failed", it); null }

    // ------------------------------------------------------------ what is spoken
    /** First press of the day: everything. Later presses: time, today's special, weather now, next special day. Blocking. */
    fun spoken(ctx: Context, town: String): String {
        val prefs = ctx.getSharedPreferences("today_btn", Context.MODE_PRIVATE)
        val d = LocalDate.now()
        val first = prefs.getString("day", "") != d.toString()
        prefs.edit().putString("day", d.toString()).apply()
        val wd = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1
        val sp = specials(d)
        val parts = mutableListOf(Tamil.timeText())
        if (first) {
            parts += Tamil.dateText()
            parts += "திதி ${tithiName(tithi(d))}. நட்சத்திரம் ${STARS[star(d)]}"
            parts += if (sp.isEmpty()) "இன்று சிறப்பு நாள் எதுவும் இல்லை" else "இன்று ${sp.joinToString(", ")}"
            parts += DAY_GOD[wd]
            parts += "ராகு காலம் ${RAHU[wd]}. எமகண்டம் ${EMA[wd]}"
            weather(ctx, town, true)?.let { parts += it }
        } else {
            if (sp.isNotEmpty()) parts += "இன்று ${sp.joinToString(", ")}"
            parts += "ராகு காலம் ${RAHU[wd]}"
            weather(ctx, town, false)?.let { parts += it }
        }
        next(d)?.let { parts += it }
        return parts.joinToString(". ")
    }
}
