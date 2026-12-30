package com.fmbox.radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL

/**
 * The radio itself: same behaviour as the Raspberry Pi box (device/fmbox.py), on an Android phone.
 * All state changes happen on the main thread; network work runs in the background.
 */
class Box(private val ctx: Context) {
    val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var cfg = Config.load(ctx)
    private val stateFile = File(ctx.filesDir, "state.json")
    private val catalogFile = File(ctx.filesDir, "stations_all.json")
    val state: State = runCatching { State.fromJson(JSONObject(stateFile.readText())) }.getOrElse { State() }
    var stations: List<Station> = emptyList()
        private set
    private val history = ArrayDeque<JSONObject>()

    val speech = Speech(ctx, { cfg.googleKey }, { cfg.geminiKey })
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val player = ExoPlayer.Builder(ctx).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
        addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) { if (s == Player.STATE_ENDED) onEnded() }
            override fun onPlayerError(e: PlaybackException) { onError(e) }
        })
    }
    private var tuneGen = 0                 // bumps on every new tune, so a slow old lookup is ignored
    private var loaded = false              // something is loaded in the player
    private var busy = false                // a voice command is being handled
    private var errors = 0

    val remote = HandRemote(ctx, this)
    val calls = Calls(ctx, { name -> main.post { ringing(name) } }, { main.post { callEnded() } })
    val charger = Charger(ctx, { cfg }, { publishStatus() }, { msg -> alert(msg) })
    private var mqtt: MqttAsyncClient? = null
    @Volatile var mqttError: String? = null      // shown on the setup screen
    val mqttConnected get() = mqtt?.isConnected == true
    private val topic get() = "fmbox/${cfg.deviceId}"

    // ------------------------------------------------------------ start / stop
    fun start() {
        charger.onLowBattery = { say(Tamil.SAY.getValue("battery_low")) }
        remote.start()
        charger.start()
        calls.start()
        startMqtt()
        scope.launch { refreshStations() }
        say(Tamil.SAY.getValue("hello"), resume = false) { tune(announce = true) }
        main.postDelayed(object : Runnable {           // daily station list refresh
            override fun run() { scope.launch { refreshStations() }; main.postDelayed(this, 24 * 3600_000L) }
        }, 24 * 3600_000L)
    }

    fun stop() {
        remote.stop(); charger.stop(); calls.stop()
        runCatching { mqtt?.disconnect() }
        player.release(); speech.close(); scope.cancel()
        main.removeCallbacksAndMessages(null)
    }

    fun reloadConfig() { cfg = Config.load(ctx); runCatching { mqtt?.disconnect() }; startMqtt() }

    // ------------------------------------------------------------ lists
    private fun items(mode: String = state.mode): List<Any> = when (mode) {
        "fm" -> stations; "tv" -> state.tv; "saved" -> state.saved; else -> state.ytResults
    }

    private fun current(): Any? {
        val l = items(); if (l.isEmpty()) return null
        return l[Math.floorMod(state.index.getValue(state.mode), l.size)]
    }

    private fun nameOf(item: Any?): String = when (item) {
        is Station -> item.name; is TvChannel -> item.name; is YtItem -> item.title; else -> ""
    }

    private fun spokenName(item: Any?): String = if (item is Station) Tamil.stationTamilName(item.name) else nameOf(item)

    private suspend fun refreshStations() {
        val catalog = withContext(Dispatchers.IO) {
            runCatching {
                val text = URL(CATALOG_URL).readText()
                JSONArray(text).also { if (it.length() > 0) catalogFile.writeText(text) }
            }.getOrElse { Log.w(TAG, "catalog download failed, using cache"); runCatching { JSONArray(catalogFile.readText()) }.getOrNull() }
        } ?: return
        fun norm(s: String) = s.uppercase().replace(" ", "").replace("&", "AND")
        val wanted = state.states.map { norm(it) }
        stations = (0 until catalog.length()).map { catalog.getJSONObject(it) }
            .filter { norm(it.optString("state")) in wanted }
            .map { Station(it.getString("name"), it.getString("stream_url"), it.optString("state")) }
            .sortedBy { wanted.indexOf(norm(it.state)) }
        Log.i(TAG, "${stations.size} FM stations")
        publishLists()
        if (state.mode == "fm" && state.power && !loaded && !speechBusy) tune(announce = false)
    }

    private var speechBusy = false

    // ------------------------------------------------------------ speaking and playing
    /** Speak, then go back to what was playing (or run [then]). */
    fun say(text: String, resume: Boolean = true, then: (() -> Unit)? = null) {
        player.pause()
        speechBusy = true
        speech.say(text) {
            speechBusy = false
            when {
                then != null -> then()
                resume && state.power && loaded && !calls.active -> player.play()
            }
        }
    }

    // ------------------------------------------------------------ phone calls (CALL button answers on loudspeaker / cuts)
    private fun ringing(name: String) {
        player.pause()
        say("$name அழைக்கிறார். பேச, அழைப்பு பட்டனை அழுத்துங்கள்", resume = false)
        pub("alert", JSONObject().put("msg", "Call ringing on Dad's radio: $name").put("t", System.currentTimeMillis() / 1000))
    }

    private fun callEnded() { say("அழைப்பு முடிந்தது") }

    /** Hold NEXT: keep the YouTube video playing now in Dad's saved list. */
    private fun saveCurrent() {
        val y = current() as? YtItem
        if (y == null || !state.power) return say("யூடியூப் வீடியோ ஓடும்போது மட்டும் சேமிக்க முடியும்")
        if (state.saved.any { it.url == y.url }) return say("இது ஏற்கனவே சேமிக்கப்பட்டுள்ளது")
        state.saved.add(0, y)
        while (state.saved.size > 100) state.saved.removeAt(state.saved.size - 1)
        save(); publishLists()
        say("சேமிக்கப்பட்டது. மொத்தம் ${state.saved.size}")
    }

    private fun readBankMessages() {
        say("செய்திகளை பார்க்கிறேன்", resume = false)
        scope.launch {
            val text = withContext(Dispatchers.IO) { BankSms.spoken(ctx, cfg.geminiKey) }
            say(text)
        }
    }

    private fun tune(announce: Boolean = true, prefix: String = "") {
        val item = current()
        if (item == null || !state.power) {
            if (item == null && state.power) say(Tamil.SAY.getValue("not_found"), resume = false)
            return
        }
        val gen = ++tuneGen
        val mode = state.mode
        val spoken = (if (prefix.isNotEmpty()) "$prefix. " else "") + spokenName(item)
        scope.launch {
            val playable: Media.Playable? = when (item) {
                is Station -> Media.Playable(item.url, Media.BROWSER_UA, true)
                is TvChannel -> withContext(Dispatchers.IO) {
                    (if (item.url.isNotEmpty()) Media.resolve(item.url) else null)
                        ?: Media.findLive(item.name)?.let { Media.resolve(it.url) }
                }
                is YtItem -> withContext(Dispatchers.IO) { Media.resolve(item.url) }
                else -> null
            }
            if (gen != tuneGen) return@launch            // something newer was asked meanwhile
            if (playable == null) { say(spokenName(item) + ". " + Tamil.SAY.getValue("not_found"), resume = false); return@launch }
            Log.i(TAG, "playing ${nameOf(item)} ${playable.url.take(80)}")
            load(playable)
            // Before a YouTube video: a short Tamil introduction (film, year, music, singers, cast...)
            val said = if (announce && item is YtItem && !playable.live)
                (if (prefix.isNotEmpty()) "$prefix. " else "") + withContext(Dispatchers.IO) { Intro.get(ctx, cfg.geminiKey, item.url, playable) }
                else spoken
            if (gen != tuneGen) return@launch
            val go = { if (gen == tuneGen && state.power && !calls.active) { player.play(); applyVolume() } }
            if (announce) say(said, resume = false, then = go) else go()
            history.addFirst(JSONObject().put("t", System.currentTimeMillis() / 1000).put("mode", mode).put("name", nameOf(item)))
            while (history.size > 20) history.removeLast()
            publishStatus()
        }
    }

    private fun load(p: Media.Playable) {
        val http = DefaultHttpDataSource.Factory().setUserAgent(p.userAgent).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000).setReadTimeoutMs(20000)
        val mi = MediaItem.Builder().setUri(p.url).apply {
            if (p.url.contains(".m3u8") || p.url.contains("/hls")) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        player.setMediaSource(DefaultMediaSourceFactory(http).createMediaSource(mi))
        player.prepare()
        player.playWhenReady = false
        loaded = true
    }

    private fun onEnded() {
        if (!state.power) return
        if ((state.mode == "yt" || state.mode == "saved") && items().size > 1) step(1) else main.postDelayed({ tune(announce = false) }, 3000)
    }

    private fun onError(e: PlaybackException) {
        Log.w(TAG, "player error", e)
        if (!state.power) return
        errors++
        val wait = if (errors < 5) 5000L else 30000L
        main.postDelayed({ if (state.power && !player.isPlaying) tune(announce = false) }, wait)
    }

    private fun applyVolume() {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val v = if (state.muted) 0 else (state.volume * max + 50) / 100
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v.coerceIn(0, max), 0)
    }

    private fun step(delta: Int) {
        val l = items(); if (l.isEmpty()) return say(Tamil.SAY.getValue("not_found"), resume = false)
        val m = state.mode
        state.index[m] = Math.floorMod(state.index.getValue(m) + delta, l.size)
        tune()
    }

    private fun setMode(mode: String, index: Int? = null, prefix: String = "") {
        state.mode = mode
        if (index != null) state.index[mode] = index
        state.power = true
        errors = 0
        tune(prefix = prefix)
    }

    private fun youtube(query: String) {
        say(Tamil.SAY.getValue("searching") + ". " + query, resume = false)
        scope.launch {
            val results = withContext(Dispatchers.IO) { Tamil.tamilFirst(query, Media.search(Tamil.tamilQuery(query), 12)) }
            if (results.isEmpty()) return@launch say(Tamil.SAY.getValue("not_found"), resume = false)
            state.ytResults = results.toMutableList()
            state.ytQuery = query
            publishLists()
            setMode("yt", 0)
            save()
        }
    }

    // ------------------------------------------------------------ one entry point for keys, remote, voice, app
    fun handle(action: String, arg: Any? = null) {
        val s = state
        Log.i(TAG, "action $action $arg")
        when (action) {
            "power" -> {
                s.power = if (arg is Boolean) arg else !s.power
                if (s.power) tune() else { tuneGen++; player.stop(); loaded = false; say(Tamil.SAY.getValue("off"), resume = false) }
            }
            // Prev/Next follow what is playing: FM stations, TV channels or YouTube videos
            "next", "prev" -> if (!s.power) setMode("fm", prefix = Tamil.SAY.getValue("fm"))
                              else step(if (action == "next") 1 else -1)
            "call" -> if (!calls.button()) say("அழைப்பு எதுவும் இல்லை")
            "call_decline" -> calls.decline()
            "messages" -> readBankMessages()
            "today" -> scope.launch { say(withContext(Dispatchers.IO) { Today.spoken(ctx, cfg.dadTown.trim()) }) }
            "save" -> saveCurrent()
            "saved" -> if (s.saved.isEmpty()) say("சேமித்த வீடியோ எதுவும் இல்லை. யூடியூப் ஓடும்போது அடுத்து பட்டனை அழுத்திப் பிடியுங்கள்")
                       else setMode("saved", 0, "சேமித்தவை, ${s.saved.size}")
            "unsave" -> (current() as? YtItem)?.let { y -> s.saved.removeAll { it.url == y.url }; save(); publishLists(); say("நீக்கப்பட்டது") }
            "skip", "back" -> step(if (action == "skip") 1 else -1)
            // YouTube / TV buttons: tap to switch to it; tap again to go back to FM
            "youtube_tap" -> when {
                (s.mode == "yt" || s.mode == "saved") && s.power -> setMode("fm", prefix = Tamil.SAY.getValue("fm"))
                s.ytResults.isNotEmpty() -> setMode("yt", prefix = Tamil.SAY.getValue("yt"))
                else -> say(Tamil.SAY.getValue("hold_to_speak"))
            }
            "tv_tap" -> if (s.mode == "tv" && s.power) setMode("fm", prefix = Tamil.SAY.getValue("fm"))
                        else setMode("tv", prefix = Tamil.SAY.getValue("tv"))
            "play" -> { val o = arg as? JSONObject; setMode(o?.optString("mode", s.mode) ?: s.mode, o?.optInt("index", 0) ?: 0) }
            "vol_up" -> { s.volume = minOf(100, s.volume + 5); s.muted = false; applyVolume(); if (s.volume == 100) say(Tamil.SAY.getValue("vol_max")) }
            "vol_down" -> { s.volume = maxOf(5, s.volume - 5); applyVolume() }
            "mute" -> { s.muted = !s.muted; applyVolume() }
            "time" -> say(Tamil.timeText())
            "what_time" -> whatsOn()
            "what" -> say(if (s.power && current() != null) spokenName(current()) else Tamil.SAY.getValue("off"))
            "set_states" -> {
                val o = arg as JSONObject
                o.optJSONArray("states")?.let { a -> s.states = (0 until a.length()).map { a.getString(it) }.toMutableList() }
                s.index["fm"] = 0
                save()
                scope.launch { refreshStations(); if (s.mode == "fm") tune() }
            }
            "set_tv" -> {
                (arg as JSONObject).optJSONArray("channels")?.let { a -> s.tv = (0 until a.length()).map { State.tvFrom(a.getJSONObject(it)) }.toMutableList() }
                publishLists()
            }
            "search" -> youtube(arg.toString())
            "say" -> say(Tamil.SAY.getValue("message_from_son") + ". " + arg)
            "play_url" -> {
                val o = arg as JSONObject
                s.ytResults = mutableListOf(YtItem(o.optString("title").ifEmpty { "யூடியூப்" }, o.getString("url")))
                publishLists()
                setMode("yt", 0)
            }
            "bt_scan" -> publishBt()
        }
        save()
        publishStatus()
    }

    // ------------------------------------------------------------ voice
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }

    /** YouTube/TV held: stop the sound so the mic hears only Dad, and beep. */
    fun talkPressed() {
        if (busy) return
        speech.stopSpeaking()
        player.pause()
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
    }

    /** Keypad or hand-remote hold: listen on the radio phone's own mic (it sits near Dad). */
    fun talkPressedPhone(ctx: String? = null) {
        if (busy) return
        phoneCtx = ctx
        player.pause()
        speech.stopSpeaking()
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        main.postDelayed({ speech.startPhoneMic { text -> if (text.isNotBlank() || !micCancelled) voiceCommand(phoneCtx, text) } }, 200)
        micCancelled = false
    }
    private var phoneCtx: String? = null
    private var micCancelled = false
    fun talkReleasedPhone(ctx: String) { phoneCtx = ctx; speech.stopPhoneMic() }

    /** A very short press on the remote's YouTube/TV hold: no speech, just say what's on. */
    fun talkCancelledPhone() { micCancelled = true; speech.cancelPhoneMic(); whatsOn() }

    /** "What's on": the first 4 times each day say time, day and date (Tamil + English calendar), then what is playing;
     *  after that only the time, then what is playing. */
    private fun whatsOn() {
        val prefs = ctx.getSharedPreferences("whats_on", Context.MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val count = if (prefs.getString("day", "") == today) prefs.getInt("count", 0) else 0
        prefs.edit().putString("day", today).putInt("count", count + 1).apply()
        val item = current()
        val playing = if (item != null && state.power) spokenName(item) else Tamil.SAY.getValue("off")
        say(if (count < 4) Tamil.timeText() + ". " + Tamil.dateText() + ". " + playing else Tamil.timeText() + ". " + playing)
    }

    /** Remote hold ended: the voice audio arrived over Bluetooth. */
    fun talkReleasedRemote(ctx: String, pcm: ByteArray) {
        val secs = pcm.size / 32000.0
        if (secs < 0.7) {                                    // a short tap: say what is playing and the time
            whatsOn()
            return
        }
        if (busy) return
        busy = true
        scope.launch {
            val text = withContext(Dispatchers.IO) { speech.recognizePcm(pcm) }
            busy = false
            voiceCommand(ctx, text)
        }
    }

    private fun voiceCommand(context: String?, text: String) {
        pub("heard", JSONObject().put("text", text).put("t", System.currentTimeMillis() / 1000))
        if (!online()) return say(Tamil.SAY.getValue("no_internet"))
        if (text.isBlank()) return say(Tamil.SAY.getValue("not_heard"))
        var act = Tamil.parse(text, stations, state.tv) ?: return say(Tamil.SAY.getValue("not_heard"))
        if (context == "yt" && (act is Tamil.Act.Fm || act is Tamil.Act.Tv)) act = Tamil.Act.Yt(text)
        if (context == "tv" && act is Tamil.Act.Tv && act.index == null && text.trim().lowercase() !in Tamil.TV_WORDS) act = Tamil.Act.Yt(text)
        Log.i(TAG, "voice: $context '$text' -> $act")
        if (context == "tv" && act is Tamil.Act.Yt) {       // TV button, channel not in the list: find it live on YouTube
            say(Tamil.SAY.getValue("searching") + ". " + text, resume = false)
            scope.launch {
                val live = withContext(Dispatchers.IO) { Media.findLive(Tamil.tamilQuery(text)) }
                    ?: return@launch say(Tamil.SAY.getValue("not_found"))
                state.ytResults = mutableListOf(live)
                setMode("yt", 0); save()
            }
            return
        }
        when (act) {
            is Tamil.Act.Cmd -> {
                val a = when (act.name) { "off" -> "power"; "next" -> "skip"; "prev" -> "back"; else -> act.name }
                handle(a, if (act.name == "off") false else null)
                if (act.name in listOf("vol_up", "vol_down", "mute") && state.power && loaded) player.play()
            }
            is Tamil.Act.Fm -> setMode("fm", act.index, if (act.index == null) Tamil.SAY.getValue("fm") else "")
            is Tamil.Act.Tv -> setMode("tv", act.index, if (act.index == null) Tamil.SAY.getValue("tv") else "")
            is Tamil.Act.Yt -> if (act.query != null) youtube(act.query) else setMode("yt")
            is Tamil.Act.Call -> {
                val name = act.name
                scope.launch {
                    val who = withContext(Dispatchers.IO) { calls.find(name) }
                    if (who == null) say("$name என்ற பெயர் தொடர்புகளில் இல்லை")
                    else say("${who.first} அவர்களுக்கு அழைக்கிறேன்", resume = false) {
                        if (!calls.ring(who.second)) say("அழைக்க முடியவில்லை")
                    }
                }
            }
        }
        save(); publishStatus()
    }

    fun remoteConnected(up: Boolean) {
        if (up) tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
        publishStatus()
    }

    // ------------------------------------------------------------ helpers
    private fun save() = runCatching { stateFile.writeText(state.toJson().toString()) }

    private fun online(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun netStatus(): JSONObject {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val cell = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        return JSONObject().put("active", if (wifi) "wifi" else if (cell) "4g" else JSONObject.NULL)
            .put("wifi_ok", wifi).put("4g_ok", cell).put("prefer", "wifi").put("hotspot", false)
    }

    private fun alert(msg: String) {
        Log.w(TAG, "alert: $msg")
        pub("alert", JSONObject().put("text", msg).put("t", System.currentTimeMillis() / 1000))
    }

    // ------------------------------------------------------------ MQTT (the son's app)
    private fun pub(sub: String, payload: Any, retain: Boolean = false) {
        val c = mqtt ?: return
        if (!c.isConnected) return
        runCatching { c.publish("$topic/$sub", MqttMessage(payload.toString().toByteArray()).apply { qos = 1; isRetained = retain }) }
    }

    fun publishStatus() {
        val item = current()
        pub("status", JSONObject()
            .put("online", true).put("power", state.power).put("mode", state.mode)
            .put("index", state.index[state.mode]).put("station", if (item != null) nameOf(item) else JSONObject.NULL)
            .put("count", items().size).put("volume", state.volume).put("muted", state.muted)
            .put("states", JSONArray(state.states)).put("speaker", "")
            .put("net", netStatus()).put("history", JSONArray(history.take(10)))
            .put("device", "phone").put("battery", charger.percent).put("charging", charger.plugged)
            .put("charge_wanted", charger.wantCharge).put("charger_link", charger.linked)
            .put("remote_link", remote.link.connected), retain = true)
    }

    private fun publishLists() {
        pub("stations", JSONArray(stations.map { it.name }), retain = true)
        pub("lists", JSONObject().put("fm", JSONArray(stations.map { it.name }))
            .put("tv", JSONArray(state.tv.map { State.tvJson(it) }))
            .put("yt", JSONArray(state.ytResults.map { it.title })).put("yt_query", state.ytQuery)
            .put("saved", JSONArray(state.saved.map { it.title })), retain = true)
    }

    @SuppressLint("MissingPermission")
    private fun publishBt() {
        val bonded = runCatching { ctx.getSystemService(BluetoothManager::class.java).adapter.bondedDevices }.getOrNull() ?: emptySet()
        pub("bt_devices", JSONObject().put("scanning", false).put("devices",
            JSONArray(bonded.map { JSONObject().put("mac", it.address).put("name", it.name ?: it.address) }))
            .put("note", "Pair Dad's Bluetooth player once in the phone's Bluetooth settings; it reconnects by itself."))
    }

    private fun startMqtt() {
        if (cfg.mqttHost.isBlank()) { Log.i(TAG, "no MQTT broker set: son's app control off"); return }
        Thread { connectMqtt() }.start()        // name lookup must not run on the main thread
    }

    private fun connectMqtt() {
        val h = cfg.mqttHost; val p = cfg.mqttPort
        val uri = when {                       // same rules as the son's app
            "://" in h -> h
            p == 1883 -> "tcp://$h:$p"
            p == 8000 || p == 8083 -> "ws://$h:$p/mqtt"
            p == 8884 || p == 8084 || p == 443 -> "wss://$h:$p/mqtt"
            cfg.mqttTls -> "ssl://$h:$p"
            else -> "tcp://$h:$p"
        }
        val c = MqttAsyncClient(uri, cfg.deviceId + "-phone", MemoryPersistence())
        c.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                mqttError = null
                runCatching { c.subscribe("$topic/cmd", 1) }
                main.post { publishStatus(); publishLists() }
            }
            override fun connectionLost(cause: Throwable?) { mqttError = "lost: $cause" }
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            override fun messageArrived(t: String, msg: MqttMessage) {
                val data = runCatching { JSONObject(String(msg.payload)) }.getOrNull() ?: return
                main.post { onAppCommand(data) }
            }
        })
        val opts = MqttConnectOptions().apply {
            isAutomaticReconnect = true; isCleanSession = true; keepAliveInterval = 60; connectionTimeout = 15
            if (cfg.mqttUser.isNotEmpty()) { userName = cfg.mqttUser; password = cfg.mqttPass.toCharArray() }
            setWill("$topic/status", JSONObject().put("online", false).toString().toByteArray(), 1, true)
            addIpv4Fallback(this, uri)
        }
        val listener = object : org.eclipse.paho.client.mqttv3.IMqttActionListener {
            override fun onSuccess(t: org.eclipse.paho.client.mqttv3.IMqttToken?) { mqttError = null }
            override fun onFailure(t: org.eclipse.paho.client.mqttv3.IMqttToken?, e: Throwable?) {
                Log.w(TAG, "mqtt connect failed", e)
                mqttError = "$uri: ${e?.message} ${e?.cause ?: ""}"
                main.postDelayed({ if (mqtt === c && !c.isConnected) runCatching { c.connect(opts, null, this) } }, 30_000)
            }
        }
        runCatching { c.connect(opts, null, listener) }.onFailure { mqttError = "$uri: $it" }
        mqtt = c
    }

    private fun onAppCommand(data: JSONObject) {
        Log.i(TAG, "app cmd: $data")
        when (val cmd = data.optString("cmd")) {
            "set_states", "set_tv", "play", "play_url" -> handle(cmd, data)
            "wifi_scan", "wifi_add", "wifi_forget", "net_prefer" ->
                pub("wifi", JSONObject().put("added", data.optString("ssid", "Wi-Fi")).put("ok", false)
                    .put("msg", "On the phone radio, set Wi-Fi in the phone's own Settings. The Jio SIM works as backup by itself."))
            "bt_pair" -> publishBt()
            "set_town" -> { cfg = cfg.copy(dadTown = data.optString("value").trim()); cfg.save(ctx) }
            "set_gemini_key" -> { cfg = cfg.copy(geminiKey = data.optString("value").trim()); cfg.save(ctx) }
            // A second phone used as Dad's remote ("Dad" screen in the son's app)
            "talk_start" -> talkPressed()
            "voice" -> voiceCommand(data.optString("context").ifEmpty { null }, data.optString("text"))
            "power" -> handle("power", if (data.has("value")) data.optBoolean("value") else null)
            else -> handle(cmd, data.opt("text") ?: data.opt("query") ?: data.opt("value"))
        }
    }

    companion object {
        private const val TAG = "box"
        const val CATALOG_URL = "https://raw.githubusercontent.com/codito/akashvani/master/stations.json"
    }
}

/**
 * Some brokers publish an IPv6 address that refuses connections (broker.hivemq.com did on Dec 22),
 * and Android tries IPv6 first. So list the broker's IPv4 addresses after the name; Paho tries each in turn.
 * TLS still checks the certificate against the real broker name.
 */
private fun addIpv4Fallback(opts: org.eclipse.paho.client.mqttv3.MqttConnectOptions, uri: String) {
    val u = runCatching { java.net.URI(uri) }.getOrNull() ?: return
    val host = u.host ?: return
    val v4 = runCatching { java.net.InetAddress.getAllByName(host).filterIsInstance<java.net.Inet4Address>() }
        .getOrDefault(emptyList())
    opts.serverURIs = (listOf(uri) + v4.map { uri.replaceFirst("://$host", "://" + it.hostAddress) }).distinct().toTypedArray()
    if (u.scheme == "ssl" || u.scheme == "wss") {
        val check = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
        opts.isHttpsHostnameVerificationEnabled = false
        opts.sslHostnameVerifier = javax.net.ssl.HostnameVerifier { _, session -> check.verify(host, session) }
    }
}
