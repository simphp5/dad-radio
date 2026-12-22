package com.fmbox.radio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * Keeps the old phone battery healthy while it stays on the charger all day:
 * charging is switched ON at or below [Config.chargeLow] % and OFF at or above [Config.chargeHigh] %.
 * The switch is the "FMBox-Charger" board (ESP32-C3 + relay on the USB cable's 5 V wire).
 * Safety: if the board hears nothing from the phone for 15 minutes it turns charging back ON by itself,
 * so a crashed app can never let the phone run flat.
 */
class Charger(private val ctx: Context, private val cfg: () -> Config, private val onChange: () -> Unit,
              private val warn: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    var percent = -1
        private set
    var plugged = false
        private set
    var wantCharge = true
        private set
    private var wantSince = System.currentTimeMillis()
    private var lastWarn = 0L
    private var lastLowSay = 0L
    var onLowBattery: () -> Unit = {}

    val link: BleLink = BleLink(ctx, "FMBox-Charger", onReady = { send() }, onState = { onChange() })
    val linked: Boolean get() = link.connected

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val p = if (level >= 0) level * 100 / scale else -1
            val pl = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (p != percent || pl != plugged) { percent = p; plugged = pl; decide(); onChange() }
        }
    }

    fun start() {
        ctx.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        link.start()
        tick()
    }

    fun stop() { runCatching { ctx.unregisterReceiver(receiver) }; link.stop(); main.removeCallbacksAndMessages(null) }

    private fun decide() {
        if (percent < 0) return
        val c = cfg()
        val want = when {
            percent <= c.chargeLow -> true
            percent >= c.chargeHigh -> false
            else -> wantCharge                       // in between: keep doing what we were doing
        }
        if (want != wantCharge) {
            wantCharge = want
            wantSince = System.currentTimeMillis()
            Log.i(TAG, "battery $percent%: charging ${if (want) "ON" else "OFF"}")
            send()
        }
    }

    private fun send() { link.write(SVC, SWITCH, byteArrayOf(if (wantCharge) 1 else 0)) }

    /** Every minute: repeat the command (keeps the board's safety timer happy) and check for problems. */
    private fun tick() {
        send()
        val now = System.currentTimeMillis()
        val problem = when {
            !link.connected && now - wantSince > 10 * 60_000 && wantCharge && !plugged -> "Charger switch not connected and phone is not charging"
            link.connected && wantCharge && !plugged && now - wantSince > 3 * 60_000 -> "Charging is ON but the phone is not charging: check the charger and cable"
            !wantCharge && plugged && now - wantSince > 3 * 60_000 -> "Charging should be OFF but the phone is still charging: check the relay"
            else -> null
        }
        if (problem != null && now - lastWarn > 60 * 60_000) { lastWarn = now; warn(problem) }
        if (percent in 0..15 && !plugged && now - lastLowSay > 60 * 60_000) { lastLowSay = now; onLowBattery() }
        main.postDelayed({ tick() }, 60_000)
    }

    companion object {
        private const val TAG = "charger"
        val SVC: UUID = UUID.fromString("6e400010-b5a3-f393-e0a9-e50e24dcca9e")
        val SWITCH: UUID = UUID.fromString("6e400011-b5a3-f393-e0a9-e50e24dcca9e")
    }
}
