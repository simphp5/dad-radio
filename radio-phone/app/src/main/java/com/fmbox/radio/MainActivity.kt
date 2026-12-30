package com.fmbox.radio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Setup screen, used once by the son. Dad never needs the screen.
 * Steps: permissions -> keypad (accessibility) -> battery "no restrictions" -> settings -> Start.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Setup() } }
    }

    private fun askPermissions() {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS, Manifest.permission.READ_SMS)
        if (Build.VERSION.SDK_INT >= 31) p += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else p += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(p.toTypedArray(), 1)
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName))
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    /** MIUI has its own "Autostart" switch; without it the radio does not start after a restart. */
    private fun openMiuiAutostart() {
        val i = Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
        runCatching { startActivity(i) }.onFailure {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    @Composable
    private fun Setup() {
        var c by remember { mutableStateOf(Config.load(this)) }
        var status by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            while (true) {
                val b = RadioService.box
                status = if (b == null) "Radio is stopped" else
                    "Radio running • ${b.stations.size} FM stations • battery ${b.charger.percent}% " +
                    (if (b.charger.plugged) "charging" else "not charging") +
                    "\nHand remote: ${if (b.remote.link.connected) "connected" else "not found"}" +
                    " • Charger switch: ${if (b.charger.linked) "connected" else "not found"}" +
                    "\nSon's app link (MQTT): " + (if (b.mqttConnected) "connected" else (b.mqttError ?: "not connected"))
                delay(2000)
            }
        }
        Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Dad's radio – setup", style = MaterialTheme.typography.headlineSmall)
            Text(status)

            Text("1. Allow access", style = MaterialTheme.typography.titleMedium)
            Button(onClick = { askPermissions() }, Modifier.fillMaxWidth()) { Text("Allow mic, Bluetooth, calls and SMS") }
            Button(onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, Modifier.fillMaxWidth()) {
                Text("Turn on \"Dad's radio keypad\" (only if using a keypad)")
            }
            Button(onClick = { askBattery() }, Modifier.fillMaxWidth()) { Text("Battery: no restrictions") }
            Button(onClick = { openMiuiAutostart() }, Modifier.fillMaxWidth()) { Text("MIUI Autostart: turn ON") }

            Text("2. Settings", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(c.deviceId, { c = c.copy(deviceId = it.trim()) }, label = { Text("Device ID (same as in your app)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.mqttHost, { c = c.copy(mqttHost = it.trim()) }, label = { Text("MQTT broker host (your VPS or EMQX)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.mqttPort.toString(), { c = c.copy(mqttPort = it.toIntOrNull() ?: 8883) }, label = { Text("MQTT port") }, modifier = Modifier.fillMaxWidth())
            Row { Text("TLS (ssl)", Modifier.padding(top = 12.dp, end = 8.dp)); Switch(c.mqttTls, { c = c.copy(mqttTls = it) }) }
            OutlinedTextField(c.mqttUser, { c = c.copy(mqttUser = it.trim()) }, label = { Text("MQTT user") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.mqttPass, { c = c.copy(mqttPass = it) }, label = { Text("MQTT password") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.googleKey, { c = c.copy(googleKey = it.trim()) }, label = { Text("Google Cloud key (for remote voice, optional)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.dadTown, { c = c.copy(dadTown = it) }, label = { Text("Dad's town (for the weather), e.g. Tirunelveli") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.geminiKey, { c = c.copy(geminiKey = it.trim()) }, label = { Text("Gemini key (free, aistudio.google.com): Tamil intro before each video") }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(c.chargeLow.toString(), { c = c.copy(chargeLow = it.toIntOrNull() ?: 30) }, label = { Text("Charge ON at %") }, modifier = Modifier.weight(1f))
                OutlinedTextField(c.chargeHigh.toString(), { c = c.copy(chargeHigh = it.toIntOrNull() ?: 80) }, label = { Text("Charge OFF at %") }, modifier = Modifier.weight(1f))
            }
            Button(onClick = { c.save(this@MainActivity); RadioService.start(this@MainActivity, RadioService.ACTION_RELOAD) }, Modifier.fillMaxWidth()) {
                Text("Save and start radio")
            }

            Text("3. Test", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { RadioService.box?.handle("prev") }) { Text("◀ Prev") }
                OutlinedButton(onClick = { RadioService.box?.handle("next") }) { Text("Next ▶") }
                OutlinedButton(onClick = { RadioService.box?.handle("tv_tap") }) { Text("TV") }
                OutlinedButton(onClick = { RadioService.box?.handle("what_time") }) { Text("Time") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { RadioService.box?.handle("vol_down") }) { Text("Vol –") }
                OutlinedButton(onClick = { RadioService.box?.handle("vol_up") }) { Text("Vol +") }
                OutlinedButton(onClick = { RadioService.box?.handle("power") }) { Text("Power") }
            }
            OutlinedButton(onClick = { stopService(Intent(this@MainActivity, RadioService::class.java)) }) { Text("Stop radio") }
            Text("Pair Dad's Bluetooth player once in the phone's Bluetooth settings. The phone reconnects to it by itself.")
        }
    }
}
