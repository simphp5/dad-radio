package com.fmbox.radio

import java.util.Calendar

/**
 * Tamil words: spoken messages, station names, and voice command parsing.
 * Same rules as the Raspberry Pi version (device/tamil.py), so both behave the same.
 */
object Tamil {
    // ---- YouTube / TV results are Tamil only, unless Dad names another language
    private val TAMIL_WORDS = listOf("tamil", "தமிழ்")
    private val OTHER_LANGS = listOf("english", "hindi", "telugu", "malayalam", "kannada", "bengali", "marathi", "urdu", "sanskrit",
        "ஆங்கில", "இங்கிலீஷ்", "இங்கிலிஷ்", "ஹிந்தி", "இந்தி", "தெலுங்கு", "மலையாள", "கன்னட", "பெங்காலி", "மராத்தி", "உருது", "சமஸ்கிருத")

    private fun hasOtherLanguage(q: String) = q.lowercase().let { l -> OTHER_LANGS.any { it in l } }
    private fun isTamil(text: String) = text.lowercase().let { l -> TAMIL_WORDS.any { it in l } } || text.any { it in '\u0B80'..'\u0BFF' }

    /** Adds "tamil" to a search unless it already says Tamil or names another language. */
    fun tamilQuery(q: String): String = if (hasOtherLanguage(q) || TAMIL_WORDS.any { it in q.lowercase() }) q else "$q tamil"

    /** Keeps Tamil results (Tamil script or "tamil" in the title); falls back to all if too few. */
    fun tamilFirst(query: String, results: List<YtItem>): List<YtItem> {
        if (hasOtherLanguage(query)) return results.take(8)
        val tamil = results.filter { isTamil(it.title) }
        return (if (tamil.size >= 3) tamil else tamil + results.filterNot { isTamil(it.title) }).take(8)
    }

    val SAY = mapOf(
        "hello" to "வணக்கம். வானொலிக்கு அடுத்து, முந்தைய பொத்தான்கள். யூடியூப் அல்லது டிவிக்கு, அந்த பொத்தானை அழுத்திக்கொண்டே பேசுங்கள்.",
        "hold_to_speak" to "யூடியூப் பொத்தானை அழுத்திக்கொண்டே, என்ன வேண்டும் என்று சொல்லுங்கள்.",
        "searching" to "தேடுகிறேன்",
        "not_heard" to "சரியாக கேட்கவில்லை. மீண்டும் சொல்லுங்கள்.",
        "not_found" to "கிடைக்கவில்லை. வேறு மாதிரி சொல்லுங்கள்.",
        "no_internet" to "இணைய இணைப்பு இல்லை",
        "fm" to "வானொலி",
        "tv" to "தொலைக்காட்சி",
        "yt" to "யூடியூப்",
        "off" to "நிறுத்தப்பட்டது",
        "vol_max" to "அதிகபட்ச சத்தம்",
        "message_from_son" to "உங்கள் மகனிடமிருந்து செய்தி",
        "battery_low" to "பேட்டரி குறைவாக உள்ளது. சார்ஜர் இணைப்பை பாருங்கள்.",
        "remote_on" to "ரிமோட் இணைந்தது",
    )

    fun timeText(): String {
        val c = Calendar.getInstance()
        val hr = c.get(Calendar.HOUR_OF_DAY)
        val h = if (hr % 12 == 0) 12 else hr % 12
        val part = when { hr < 12 -> "காலை"; hr < 16 -> "மதியம்"; hr < 19 -> "மாலை"; else -> "இரவு" }
        return "இப்போது $part $h மணி ${c.get(Calendar.MINUTE)} நிமிடம்"
    }

    // ------------------------------------------------------------ date: weekday, Tamil calendar and English calendar
    private val WEEKDAYS = listOf("ஞாயிற்றுக்கிழமை", "திங்கட்கிழமை", "செவ்வாய்க்கிழமை", "புதன்கிழமை", "வியாழக்கிழமை", "வெள்ளிக்கிழமை", "சனிக்கிழமை")
    private val TAMIL_MONTHS = listOf("சித்திரை", "வைகாசி", "ஆனி", "ஆடி", "ஆவணி", "புரட்டாசி", "ஐப்பசி", "கார்த்திகை", "மார்கழி", "தை", "மாசி", "பங்குனி")
    private val ENGLISH_MONTHS = listOf("ஜனவரி", "பிப்ரவரி", "மார்ச்", "ஏப்ரல்", "மே", "ஜூன்", "ஜூலை", "ஆகஸ்ட்", "செப்டம்பர்", "அக்டோபர்", "நவம்பர்", "டிசம்பர்")

    /** Sidereal (Lahiri) sun longitude at 18:00 IST of a day; the Tamil month is the sun's sign at sunset. */
    private fun siderealSun(y: Int, m: Int, d: Int): Double {
        val ms = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC")).apply { clear(); set(y, m - 1, d, 12, 30) }.timeInMillis
        val n = ms / 86_400_000.0 + 2440587.5 - 2451545.0
        val l = 280.460 + 0.9856474 * n
        val g = Math.toRadians(357.528 + 0.9856003 * n)
        val lam = l + 1.915 * Math.sin(g) + 0.020 * Math.sin(2 * g)
        val ayanamsa = 23.853 + n / 365.25 * 0.013969
        return ((lam - ayanamsa) % 360 + 360) % 360
    }

    /** Tamil month index (0 = சித்திரை) and day number for a date. Checked against 2026 dates (Chithirai 1 = Apr 14, Margazhi 1 = Dec 16). */
    fun tamilDate(y: Int, m: Int, d: Int): Pair<Int, Int> {
        val day = java.time.LocalDate.of(y, m, d)
        fun sign(x: java.time.LocalDate) = (siderealSun(x.year, x.monthValue, x.dayOfMonth) / 30).toInt()
        val month = sign(day)
        var k = 0
        while (k < 32 && sign(day.minusDays((k + 1).toLong())) == month) k++
        return month to k + 1
    }

    /** "இன்று செவ்வாய்க்கிழமை. தமிழ் தேதி மார்கழி 7. ஆங்கில தேதி டிசம்பர் 22, 2026" */
    fun dateText(): String {
        val c = Calendar.getInstance()
        val y = c.get(Calendar.YEAR); val m = c.get(Calendar.MONTH) + 1; val d = c.get(Calendar.DAY_OF_MONTH)
        val (tm, td) = tamilDate(y, m, d)
        return "இன்று ${WEEKDAYS[c.get(Calendar.DAY_OF_WEEK) - 1]}. தமிழ் தேதி ${TAMIL_MONTHS[tm]} $td. ஆங்கில தேதி ${ENGLISH_MONTHS[m - 1]} $d, $y"
    }

    // ------------------------------------------------------------ FM station names
    val CITY = linkedMapOf(
        "tamil nadu" to listOf("தமிழ்நாடு", "தமிழ் நாடு"),
        "chennai" to listOf("சென்னை", "மெட்ராஸ்"),
        "coimbatore" to listOf("கோயம்புத்தூர்", "கோவை"),
        "dharmapuri" to listOf("தர்மபுரி"),
        "kodaikanal" to listOf("கொடைக்கானல்"),
        "madurai" to listOf("மதுரை"),
        "nagercoil" to listOf("நாகர்கோவில்", "குமரி", "கன்னியாகுமரி"),
        "ooty" to listOf("ஊட்டி", "உதகை"),
        "tiruchirappalli" to listOf("திருச்சி", "திருச்சிராப்பள்ளி"),
        "tirunelveli" to listOf("திருநெல்வேலி", "நெல்லை"),
        "tuticorin" to listOf("தூத்துக்குடி"),
        "puducherry" to listOf("புதுச்சேரி", "பாண்டிச்சேரி", "புதுவை"),
        "karaikal" to listOf("காரைக்கால்"),
    )
    val KIND = linkedMapOf(
        "gold" to listOf("கோல்ட்", "கோல்டு", "gold"),
        "rainbow" to listOf("ரெயின்போ", "rainbow", "வானவில்"),
        "vb" to listOf("விவித", "பாரதி", "vividh"),
        "fm" to listOf("எஃப்எம்", "எஃப் எம்", "எப்எம்", "எப் எம்", "fm"),
    )
    private val FM_WORDS = listOf("வானொலி", "ரேடியோ", "radio", "ஆகாசவாணி", "ஆகாஷ்வாணி") + KIND.getValue("fm")
    val TV_WORDS = listOf("டிவி", "டீவி", "தொலைக்காட்சி", "tv", "செய்தி", "நியூஸ்", "news")

    fun stationTamilName(name: String): String {
        val low = name.lowercase()
        val city = CITY.entries.firstOrNull { low.contains(it.key) }?.value?.first() ?: ""
        val kind = when {
            "gold" in low -> "எஃப் எம் கோல்ட்"
            "rainbow" in low -> "எஃப் எம் ரெயின்போ"
            low.startsWith("vb ") -> "விவித பாரதி"
            low.endsWith(" fm") -> "வானொலி எஃப் எம்"
            else -> "வானொலி"
        }
        return if (city.isNotEmpty()) "$city $kind" else name
    }

    fun matchStation(text: String, stations: List<Station>): Int? {
        val t = text.lowercase()
        var best: Int? = null
        var bestScore = 0
        stations.forEachIndexed { i, s ->
            val low = s.name.lowercase()
            var score = 0
            for ((k, words) in CITY) if (k in low && (words + k).any { it.lowercase() in t }) score += 10
            for ((k, words) in KIND) {
                val inName = (k == "fm" && low.endsWith(" fm")) || (k != "fm" && k in low) || (k == "vb" && low.startsWith("vb "))
                val said = words.any { it.lowercase() in t }
                if (inName && said) score += if (k == "gold" || k == "vb") 9 else 3
                else if (inName) score -= 1
            }
            if (score > bestScore) { best = i; bestScore = score }
        }
        return if (bestScore >= 9) best else null
    }

    // ------------------------------------------------------------ TV channels
    // Empty url = found by searching YouTube for "<name> live" at play time.
    val DEFAULT_TV = listOf(
        TvChannel("சன் நியூஸ்", "https://www.youtube.com/@sunnewstamil/live", listOf("சன்", "sun")),
        TvChannel("நியூஸ் 7 தமிழ்", "https://www.youtube.com/@news7tamil/live", listOf("நியூஸ் 7", "நியூஸ் செவன்", "news 7", "news7")),
        TvChannel("புதிய தலைமுறை", "", listOf("புதிய தலைமுறை", "தலைமுறை")),
        TvChannel("தந்தி டிவி", "", listOf("தந்தி", "thanthi")),
        TvChannel("டிடி தமிழ்", "", listOf("டிடி", "பொதிகை", "தூர்தர்ஷன்", "dd")),
    )

    fun matchTv(text: String, channels: List<TvChannel>): Int? {
        val t = text.lowercase()
        val i = channels.indexOfFirst { c -> c.words.any { it.lowercase() in t } || c.name.lowercase() in t }
        return if (i >= 0) i else null
    }

    // ------------------------------------------------------------ commands
    sealed class Act {
        data class Fm(val index: Int?) : Act()
        data class Tv(val index: Int?) : Act()
        data class Yt(val query: String?) : Act()
        data class Cmd(val name: String) : Act()   // off, vol_up, vol_down, time, what, next, prev
        data class Call(val name: String) : Act()  // "மகனுக்கு போன் போடு": phone someone in the contacts
    }

    // ------------------------------------------------------------ voice dialling
    private val CALL_WORDS = setOf("போன்", "ஃபோன்", "கால்", "phone", "call", "போனு", "காலு")
    private val CALL_FILLER = setOf("பண்ணு", "போடு", "பண்ணுங்க", "போடுங்க", "பண்ணுங்கள்", "போடுங்கள்", "செய்", "செய்யுங்கள்",
        "to", "please", "அடி", "அடிங்க")

    /** "சத்யாவுக்கு போன் போடு" -> "சத்யா"; null when it is not a call request. */
    fun callName(t: String): String? {
        val words = t.split(" ").filter { it.isNotBlank() }
        val isCall = words.any { it in CALL_WORDS || it.startsWith("அழை") || it.startsWith("போன்") || it.startsWith("ஃபோன்") }
        if (!isCall) return null
        val rest = words.filterNot { it in CALL_WORDS || it in CALL_FILLER || it.startsWith("அழை") || it.startsWith("போன்") || it.startsWith("ஃபோன்") }
            .map { w -> listOf("வுக்கு", "யுக்கு", "க்கு", "கிட்ட", "இடம்", "ிடம்", "கு").fold(w) { acc, s -> if (acc.length > s.length + 1 && acc.endsWith(s)) acc.removeSuffix(s) else acc } }
        return rest.joinToString(" ").trim().ifEmpty { null }
    }

    private val TA_CONS = mapOf('க' to "k", 'ங' to "n", 'ச' to "s", 'ஞ' to "n", 'ட' to "t", 'ண' to "n", 'த' to "t", 'ந' to "n",
        'ப' to "p", 'ம' to "m", 'ய' to "y", 'ர' to "r", 'ல' to "l", 'வ' to "v", 'ழ' to "l", 'ள' to "l", 'ற' to "r", 'ன' to "n",
        'ஜ' to "s", 'ஷ' to "s", 'ஸ' to "s", 'ஹ' to "")

    /** Rough sound skeleton so "சத்யா" matches a contact saved as "Sathya" or "Sathiya". */
    fun skeleton(name: String): String {
        val s = name.lowercase()
        val latin = if (s.any { it in '\u0B80'..'\u0BFF' }) s.map { TA_CONS[it] ?: if (it in 'a'..'z') it.toString() else "" }.joinToString("")
        else s.replace("ph", "p").replace("th", "t").replace("sh", "s").replace("ch", "s").replace("zh", "l")
            .replace("kh", "k").replace("gh", "k").replace("dh", "t").replace("bh", "p")
            .map { c -> when (c) { 'c', 'g', 'q' -> "k"; 'd' -> "t"; 'b', 'f' -> "p"; 'w' -> "v"; 'z', 'j' -> "s"; 'x' -> "ks"
                'a', 'e', 'i', 'o', 'u', 'h' -> ""; in 'a'..'z' -> c.toString(); else -> "" } }.joinToString("")
        return latin.replace(Regex("(.)\\1+"), "$1")
    }

    /** Relation words that may stand for a contact saved under the other language. */
    val RELATIONS = mapOf("மகன்" to listOf("son", "magan"), "பையன்" to listOf("son"), "மகள்" to listOf("daughter", "magal"),
        "பொண்ணு" to listOf("daughter"), "மனைவி" to listOf("wife"), "அம்மா" to listOf("amma", "mother"),
        "டாக்டர்" to listOf("doctor", "dr"), "தம்பி" to listOf("thambi", "brother"), "அண்ணன்" to listOf("annan", "brother"))

    private fun has(t: String, words: List<String>) = words.any { it in t }

    fun parse(text: String, fm: List<Station>, tv: List<TvChannel>): Act? {
        val t = text.lowercase().replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return null
        callName(t)?.let { return Act.Call(it) }
        val sound = has(t, listOf("சத்த", "சவுண்ட்", "வால்யூம்", "ஒலி", "volume", "sound"))
        if (sound && has(t, listOf("கூட்டு", "அதிக", "ஏத்து", "ஏற்று", "பெருசு", "பெரிசு"))) return Act.Cmd("vol_up")
        if (sound && has(t, listOf("குறை", "கம்மி", "இறக்கு", "சின்ன"))) return Act.Cmd("vol_down")
        if (has(t, listOf("இன்று என்ன", "இன்னைக்கு என்ன", "இன்றைய சிறப்பு", "வானிலை", "பஞ்சாங்கம்"))) return Act.Cmd("today")
        if (has(t, listOf("நேரம்", "மணி என்ன", "மணி எவ்வளவு", "டைம்", "time"))) return Act.Cmd("time")
        if (has(t, listOf("நிறுத்து", "நிறுத்திடு", "ஆஃப்", "ஆப் பண்ணு", "stop"))) return Act.Cmd("off")
        if (has(t, listOf("என்ன ஓடுது", "என்ன பாட்டு", "என்ன நிகழ்ச்சி", "எது ஓடுது"))) return Act.Cmd("what")
        if (has(t, listOf("சேமித்த", "சேவ் பண்ணது")) && t.length < 25) return Act.Cmd("saved")
        if (has(t, listOf("சேமி", "சேவ்", "save")) && t.length < 25) return Act.Cmd("save")
        if (has(t, listOf("அடுத்த", "next")) && t.length < 25) return Act.Cmd("next")
        if (has(t, listOf("முந்தைய", "பின்னால", "previous")) && t.length < 25) return Act.Cmd("prev")

        if (t.startsWith("யூடியூப்") || t.startsWith("youtube")) {
            val q = t.replace(Regex("^(யூடியூப்|youtube)(ல|இல்|ில்)?\\s*"), "").trim()
            return Act.Yt(q.ifEmpty { null })
        }
        matchTv(t, tv)?.let { return Act.Tv(it) }
        matchStation(t, fm)?.let { return Act.Fm(it) }
        if (has(t, FM_WORDS) && t.length < 20) return Act.Fm(null)
        if (has(t, TV_WORDS) && t.length < 20) return Act.Tv(null)
        val q = t.replace(Regex("\\s*(போட்டு விடு|போடுங்க|போடு|வையுங்க|கேக்கணும்|கேட்கணும்|வேணும்|வேண்டும்)\\s*$"), "").trim()
        return Act.Yt(q.ifEmpty { t })
    }
}

data class Station(val name: String, val url: String, val state: String)
data class TvChannel(val name: String, val url: String, val words: List<String>)
data class YtItem(val title: String, val url: String)
