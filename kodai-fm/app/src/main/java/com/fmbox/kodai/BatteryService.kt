package com.fmbox.kodai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Watches the battery and speaks: "connect the charger" below 30%, "remove the charger" above 80%.
 * A normal app cannot switch charging itself. Android tells the battery level only to a running app, so this stays on.
 */
class BatteryService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val reminder = ChargeReminder()
    private var percent = -1
    private var plugged = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level < 0 || scale <= 0) return
            percent = level * 100 / scale
            plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            check()
        }
    }

    private val again = Runnable { check() }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("battery", "Charging reminder", NotificationManager.IMPORTANCE_MIN))
        registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "battery").setContentTitle("Charging reminder is on")
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging).setContentIntent(open).setOngoing(true).build()
        // Android may refuse when it restarts the service by itself; opening the app or a phone restart starts it again.
        if (runCatching { startForeground(2, n) }.onFailure { Log.w("KodaiFm", "cannot run", it) }.isFailure ||
            !Prefs(this).chargeReminder) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    private fun check() {
        main.removeCallbacks(again)
        if (percent < 0 || !Prefs(this).chargeReminder) return
        // Never talk into a phone call: look again in a minute.
        if (getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL) { main.postDelayed(again, 60_000); return }
        reminder.check(percent, plugged, SystemClock.elapsedRealtime())?.let { Speaker.say(this, it, percent) }
        main.postDelayed(again, ChargeReminder.GAP_MS)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    override fun onBind(i: Intent?): IBinder? = null

    companion object {
        fun start(ctx: Context) {
            if (!Prefs(ctx).chargeReminder) return
            runCatching { ctx.startForegroundService(Intent(ctx, BatteryService::class.java)) }
                .onFailure { Log.w("KodaiFm", "could not start the reminder", it) }
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, BatteryService::class.java)) }
    }
}

/** Start the reminder again after the phone restarts or the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) BatteryService.start(ctx)
    }
}
