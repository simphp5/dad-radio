package com.fmbox.kodai

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** One simple screen: play / stop, auto-play switch, which speaker, and the one-time phone settings. */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var playButton: Button
    private lateinit var speakerButton: Button
    private lateinit var allowButton: Button
    private lateinit var batteryButton: Button
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        col.addView(text("Kodaikanal FM", 30f))
        status = text("", 18f).also(col::addView)
        playButton = button("") {
            if (FmService.status.isEmpty() || FmService.status == "Paused") FmService.start(this, FmService.ACTION_PLAY)
            else FmService.stop(this)
        }.also { it.textSize = 24f; it.minHeight = pad * 5; col.addView(it) }

        @SuppressLint("UseSwitchCompatOrMaterialCode")
        val auto = Switch(this).apply {
            text = "Play by itself when Bluetooth connects"
            textSize = 18f
            setPadding(0, pad, 0, pad / 2)
            isChecked = prefs.autoPlay
            setOnCheckedChangeListener { _, on -> prefs.autoPlay = on }
        }
        col.addView(auto)
        speakerButton = button("") { chooseSpeaker() }.also(col::addView)

        col.addView(text("Charging reminder", 20f).apply { setPadding(0, pad, 0, 0) })
        @SuppressLint("UseSwitchCompatOrMaterialCode")
        val reminder = Switch(this).apply {
            text = "Speak: connect the charger below ${ChargeReminder.LOW}%, remove it above ${ChargeReminder.HIGH}%"
            textSize = 18f
            setPadding(0, pad / 2, 0, pad / 2)
            isChecked = prefs.chargeReminder
            setOnCheckedChangeListener { _, on ->
                prefs.chargeReminder = on
                if (on) BatteryService.start(this@MainActivity) else BatteryService.stop(this@MainActivity)
            }
        }
        col.addView(reminder)
        col.addView(button("Test the voice") { Speaker.say(this, ChargeReminder.Say.CONNECT, 29) })

        col.addView(text("Do these once", 20f).apply { setPadding(0, pad, 0, 0) })
        allowButton = button("") { askPermissions() }.also(col::addView)
        batteryButton = button("") { askBattery() }.also(col::addView)
        if (Build.MANUFACTURER.equals("Xiaomi", true) || Build.MANUFACTURER.equals("Redmi", true))
            col.addView(button("3. Redmi: turn ON Autostart for Kodai FM") { openMiuiAutostart() })

        setContentView(ScrollView(this).apply { addView(col) })
        if (!allowed()) askPermissions()
        BatteryService.start(this)
    }

    override fun onResume() { super.onResume(); main.post(tick) }
    override fun onPause() { main.removeCallbacks(tick); super.onPause() }

    private fun refresh() {
        val s = FmService.status
        status.text = s.ifEmpty { "Off" }
        playButton.text = if (s.isEmpty() || s == "Paused") "▶  Play now" else "■  Stop"
        speakerButton.text = "Speaker: " + if (prefs.speaker.isEmpty()) "any Bluetooth speaker" else
            (paired().firstOrNull { it.second == prefs.speaker }?.first ?: prefs.speaker)
        allowButton.text = (if (allowed()) "✓ " else "") + "1. Allow Bluetooth and notification"
        val free = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        batteryButton.text = (if (free) "✓ " else "") + "2. Battery: no restrictions"
    }

    /** Name and address of the paired Bluetooth devices. */
    @SuppressLint("MissingPermission")
    private fun paired(): List<Pair<String, String>> = runCatching {
        getSystemService(BluetoothManager::class.java).adapter.bondedDevices.map { (it.name ?: it.address) to it.address }
    }.getOrDefault(emptyList())

    private fun chooseSpeaker() {
        if (!allowed()) { askPermissions(); return }
        val list = listOf("Any Bluetooth speaker" to "") + paired()
        if (list.size == 1) Toast.makeText(this, "Pair the speaker in the phone's Bluetooth settings first", Toast.LENGTH_LONG).show()
        AlertDialog.Builder(this).setTitle("Which speaker starts the radio?")
            .setSingleChoiceItems(list.map { it.first }.toTypedArray(), list.indexOfFirst { it.second == prefs.speaker }) { d, i ->
                prefs.speaker = list[i].second; refresh(); d.dismiss()
            }.show()
    }

    private fun needed() = buildList {
        if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun allowed() = needed().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askPermissions() {
        if (!allowed()) requestPermissions(needed().toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        // Android stops asking after two refusals; then only the settings page can allow it.
        val i = names.indexOf(Manifest.permission.BLUETOOTH_CONNECT)
        if (i >= 0 && results[i] != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(names[i])) openAppSettings()
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    /** Without MIUI's own "Autostart" switch, the phone does not wake the app when Bluetooth connects. */
    private fun openMiuiAutostart() {
        val i = Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
        runCatching { startActivity(i) }.onFailure { openAppSettings() }
    }

    private fun openAppSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    private fun text(s: String, size: Float) = TextView(this).apply { text = s; textSize = size }

    private fun button(s: String, onClick: (View) -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 16f; setOnClickListener(onClick)
    }
}
