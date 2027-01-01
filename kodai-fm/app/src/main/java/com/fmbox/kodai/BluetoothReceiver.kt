package com.fmbox.kodai

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Android wakes this up when a Bluetooth device connects, even if the app is closed.
 * (Android allows starting the radio from here because of the Bluetooth broadcast and the "no restrictions" battery setting.)
 */
class BluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {}
            A2DP_CHANGED ->
                if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) != BluetoothProfile.STATE_CONNECTED) return
            else -> return
        }
        val prefs = Prefs(ctx)
        if (!prefs.autoPlay) return
        @Suppress("DEPRECATION")
        val dev: BluetoothDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) ?: return
        if (prefs.speaker.isNotEmpty() && dev.address != prefs.speaker) return
        if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED && !maybeSpeaker(dev)) return
        runCatching { FmService.start(ctx, FmService.ACTION_SPEAKER) }
            .onFailure { Log.w("KodaiFm", "could not start", it) }
    }

    /** False for watches, keyboards and so on. The service still waits for real sound output before it plays. */
    @SuppressLint("MissingPermission")
    private fun maybeSpeaker(dev: BluetoothDevice): Boolean = runCatching {
        val c = dev.bluetoothClass?.majorDeviceClass
        // Small gadgets (bands, tags) use Bluetooth LE and often do not say what they are.
        if (dev.type == BluetoothDevice.DEVICE_TYPE_LE && c != BluetoothClass.Device.Major.AUDIO_VIDEO) return@runCatching false
        c == null || c == BluetoothClass.Device.Major.AUDIO_VIDEO || c == BluetoothClass.Device.Major.UNCATEGORIZED
    }.getOrDefault(true)

    private companion object {
        const val A2DP_CHANGED = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
    }
}
