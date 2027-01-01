package com.fmbox.kodai

import android.content.Context

/** The few things the app remembers. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("kodai", Context.MODE_PRIVATE)

    var autoPlay: Boolean
        get() = p.getBoolean("auto", true)
        set(v) = p.edit().putBoolean("auto", v).apply()

    /** Bluetooth address of the only speaker that starts the radio; empty = any speaker. */
    var speaker: String
        get() = p.getString("speaker", "") ?: ""
        set(v) = p.edit().putString("speaker", v).apply()

    var streamUrl: String
        get() = p.getString("url", null) ?: DEFAULT_URL
        set(v) = p.edit().putString("url", v).apply()

    /** Spoken reminder to connect or remove the charger. */
    var chargeReminder: Boolean
        get() = p.getBoolean("reminder", true)
        set(v) = p.edit().putBoolean("reminder", v).apply()

    companion object {
        const val DEFAULT_URL = "https://radio.wavespb.com/live/eef8fc0421c2cc48/eef8fc0421c2cc48.m3u8"
        /** Refreshed daily; used to find the new address if Akashvani changes it. */
        const val CATALOG_URL = "https://raw.githubusercontent.com/codito/akashvani/master/stations.json"
    }
}
