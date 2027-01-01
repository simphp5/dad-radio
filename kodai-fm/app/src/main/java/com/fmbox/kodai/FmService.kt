package com.fmbox.kodai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Plays Kodaikanal FM. Lives only while the radio is on; stops when the speaker goes away. */
@OptIn(UnstableApi::class)
class FmService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var wake: PowerManager.WakeLock

    private var wanted = false       // the radio should be playing (false = paused or waiting for the speaker)
    private var errors = 0
    private val retry = Runnable { if (wanted) load() }
    private val giveUp = Runnable { if (!wanted) stopSelf() }

    private val devices = object : AudioDeviceCallback() {
        // Also called once at the start with everything already connected.
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            if (waitingForSpeaker && added.any(::isBluetooth)) play()
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            // Speaker switched off or out of range: stop, never continue on the phone's own speaker.
            if (removed.any(::isBluetooth) && !speakerConnected()) stopSelf()
        }
    }
    private var waitingForSpeaker = false

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        audio = getSystemService(AudioManager::class.java)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Radio", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(this, "KodaiFm").apply {
            setCallback(object : MediaSession.Callback() {     // buttons on the speaker and lock screen
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = stopSelf()
            })
            setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, STATION)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Akashvani").build())
        }
        show("Waiting for the speaker")
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kodaifm:radio").apply { acquire() }
        player = ExoPlayer.Builder(this).setWakeMode(C.WAKE_MODE_NETWORK).setHandleAudioBecomingNoisy(true).build().apply {
            // true = pause for phone calls and continue after them
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) { errors = 0; show("Playing") }
                }
                override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
                    // another app took over the sound, or the speaker went away
                    if (!ready && wanted && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) pause()
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_BUFFERING && wanted) show("Connecting…")
                    if (state == Player.STATE_ENDED) retryLater()
                }
                override fun onPlayerError(e: PlaybackException) {
                    Log.w("KodaiFm", "player error", e)
                    retryLater()
                }
            })
        }
        audio.registerAudioDeviceCallback(devices, main)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        show(status)                         // Android wants the notification again after every start
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_PLAY -> play()
            else -> if (!wanted) {           // a Bluetooth device connected
                if (speakerConnected()) play()
                else {
                    waitingForSpeaker = true
                    main.removeCallbacks(giveUp)
                    main.postDelayed(giveUp, 30_000)   // it was not a speaker
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun play() {
        waitingForSpeaker = false
        main.removeCallbacks(giveUp)
        if (wanted) return
        wanted = true
        errors = 0
        load()
    }

    private fun pause() {
        wanted = false
        main.removeCallbacks(retry)
        player.stop()                        // live radio: play starts again from "now", not from the old place
        show("Paused")
    }

    private fun load() {
        show("Connecting…")
        val http = DefaultHttpDataSource.Factory().setUserAgent(BROWSER_UA).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000).setReadTimeoutMs(20_000)
        player.setMediaSource(HlsMediaSource.Factory(http).createMediaSource(MediaItem.fromUri(prefs.streamUrl)))
        player.prepare()
        player.play()
    }

    /** No internet yet, or a server problem: keep trying. Every third failure, look up the station's address again. */
    private fun retryLater() {
        if (!wanted) return
        errors++
        show("No signal. Check the internet. Trying again…")
        if (errors % 3 == 0) thread { refreshUrl() }
        main.removeCallbacks(retry)
        main.postDelayed(retry, if (errors < 6) 5_000 else 30_000)
    }

    private fun refreshUrl() {
        runCatching {
            val c = URL(Prefs.CATALOG_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 15_000
            val url = try { findStation(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() }
            if (url != null) prefs.streamUrl = url
        }.onFailure { Log.w("KodaiFm", "station list", it) }
    }

    private fun speakerConnected() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any(::isBluetooth)

    private fun isBluetooth(d: AudioDeviceInfo) = d.isSink && when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> true
        else -> false
    }

    private fun show(text: String) {
        status = text
        val state = when (text) {
            "Playing" -> PlaybackState.STATE_PLAYING
            "Paused" -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_BUFFERING
        }
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
            .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
        session.isActive = true
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, FmService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle(STATION).setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play).setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", stop).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, n)
    }

    override fun onDestroy() {
        wanted = false
        main.removeCallbacksAndMessages(null)
        audio.unregisterAudioDeviceCallback(devices)
        player.release()
        session.release()
        wake.release()
        status = ""
        super.onDestroy()
    }

    override fun onBind(i: Intent?): IBinder? = null

    companion object {
        const val STATION = "Kodaikanal FM"
        const val ACTION_PLAY = "play"
        const val ACTION_STOP = "stop"
        const val ACTION_SPEAKER = "speaker"
        private const val CHANNEL = "radio"
        private const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

        /** What the radio is doing, for the screen. Empty = off. */
        @Volatile var status = ""
            private set

        fun start(ctx: Context, action: String) {
            ctx.startForegroundService(Intent(ctx, FmService::class.java).setAction(action))
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, FmService::class.java)) }

        /** Kodaikanal's stream address in the Akashvani station list. */
        fun findStation(json: String): String? {
            val a = JSONArray(json)
            return (0 until a.length()).map { a.getJSONObject(it) }
                .firstOrNull { it.optString("name").contains("Kodaikanal", ignoreCase = true) }
                ?.optString("stream_url")?.takeIf { it.startsWith("https://") }
        }
    }
}
