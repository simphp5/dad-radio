package com.fmbox.app

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val box = FmBoxClient()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)   // for the "Dad" remote voice
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { Surface { App(box, this) } } }
    }
}

private fun loadSettings(ctx: Context): Settings {
    val p = ctx.getSharedPreferences("fmbox", Context.MODE_PRIVATE)
    return Settings(
        p.getString("host", "")!!, p.getInt("port", 8883),
        p.getString("user", "")!!, p.getString("pass", "")!!, p.getString("device", "")!!,
    )
}

private fun saveSettings(ctx: Context, s: Settings) {
    ctx.getSharedPreferences("fmbox", Context.MODE_PRIVATE).edit()
        .putString("host", s.host).putInt("port", s.port).putString("user", s.user)
        .putString("pass", s.pass).putString("device", s.deviceId).apply()
}

@Composable
fun App(box: FmBoxClient, ctx: Context) {
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(loadSettings(ctx)) }
    var tab by remember { mutableIntStateOf(if (settings.host.isEmpty()) 4 else 0) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(settings) {
        // Keep trying until the first connection works (Paho only auto-reconnects after a first success)
        while (settings.host.isNotEmpty() && !box.connected.value) {
            error = runCatching { box.connect(settings) }.exceptionOrNull()?.let { e ->
                // Show the real reason (e.g. "connection refused", "timed out"), not only Paho's summary
                listOfNotNull(e.message, e.cause?.let { it.javaClass.simpleName + ": " + it.message }).joinToString(" — ") +
                    "\nRetrying every 15 s. If it never connects on mobile data, try port 8884."
            }
            if (error == null) break
            kotlinx.coroutines.delay(15_000)
        }
        if (box.connected.value) error = null
    }

    Scaffold(bottomBar = {
        NavigationBar {
            listOf("Remote" to Icons.Default.Radio, "States" to Icons.Default.Map,
                "Speaker" to Icons.Default.Bluetooth, "Network" to Icons.Default.Wifi,
                "Setup" to Icons.Default.Settings, "Dad" to Icons.Default.TouchApp)
                .forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, label) }, label = { Text(label) })
                }
        }
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) {
            error?.let { Text("Connection error: $it", color = MaterialTheme.colorScheme.error) }
            when (tab) {
                0 -> RemoteScreen(box) { scope.launch { it() } }
                1 -> StatesScreen(box) { scope.launch { it() } }
                2 -> SpeakerScreen(box) { scope.launch { it() } }
                3 -> NetworkScreen(box, settings, ctx) { scope.launch { it() } }
                4 -> SetupScreen(settings) { saveSettings(ctx, it); settings = it; tab = 0 }
                5 -> DadRemoteScreen(box, ctx) { scope.launch { it() } }
            }
        }
    }
}

@Composable
fun RemoteScreen(box: FmBoxClient, run: (suspend () -> Unit) -> Unit) {
    val st by box.status.collectAsState()
    val stations by box.stations.collectAsState()
    val connected by box.connected.collectAsState()

    Text(if (!connected) "Connecting…" else if (!st.online) "Device offline" else if (!st.power) "Off" else "Playing",
        color = MaterialTheme.colorScheme.primary)
    Text(st.station ?: "-", fontSize = 26.sp, fontWeight = FontWeight.Bold)
    Text("${mapOf("fm" to "FM", "tv" to "TV", "yt" to "YouTube")[st.mode]} · ${st.index + 1} of ${st.count} · Volume ${st.volume}${if (st.muted) " (muted)" else ""}")
    val heard by box.heard.collectAsState()
    heard?.let { Text("Dad last said: \"$it\"", fontSize = 13.sp) }
    if (st.battery >= 0) Text("Phone battery ${st.battery}% ${if (st.charging) "(charging)" else ""} • " +
        "remote ${if (st.remoteLink) "on" else "off"} • charger switch ${if (st.chargerLink) "ok" else "not found"}", fontSize = 13.sp)
    val alert by box.alert.collectAsState()
    alert?.let { Text("⚠ $it", fontSize = 13.sp, color = androidx.compose.ui.graphics.Color(0xFFC0392B)) }
    Spacer(Modifier.height(16.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        RemoteButton(Icons.Default.PowerSettingsNew, "Power") { run { box.command("power") } }
        RemoteButton(Icons.Default.SkipPrevious, "Prev") { run { box.command("prev") } }
        RemoteButton(Icons.Default.SkipNext, "Next") { run { box.command("next") } }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        RemoteButton(Icons.Default.VolumeDown, "Vol -") { run { box.command("vol_down") } }
        RemoteButton(Icons.Default.VolumeOff, "Mute") { run { box.command("mute") } }
        RemoteButton(Icons.Default.VolumeUp, "Vol +") { run { box.command("vol_up") } }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        listOf("fm" to "FM", "tv" to "TV", "yt" to "YouTube").forEach { (m, label) ->
            FilterChip(selected = st.mode == m, onClick = { run { box.playIndex(0, m) } }, label = { Text(label) })
        }
    }
    var msg by remember { mutableStateOf("") }
    OutlinedTextField(msg, { msg = it }, label = { Text("Tamil text: speak it, or search YouTube") },
        modifier = Modifier.fillMaxWidth())
    Row {
        TextButton(onClick = { val m = msg; msg = ""; run { box.sayToDad(m) } }, enabled = msg.isNotBlank()) { Text("Say to Dad") }
        TextButton(onClick = {
            val m = msg; msg = ""
            run { if (m.startsWith("http")) box.playUrl(m.trim()) else box.searchForDad(m) }
        }, enabled = msg.isNotBlank()) { Text("Play on YouTube") }
    }
    val lists by box.lists.collectAsState()
    val shown = lists[st.mode] ?: stations
    Spacer(Modifier.height(8.dp))
    LazyColumn {
        if (st.history.isNotEmpty()) item { Text("Recently played: " + st.history.take(3).joinToString(" | "), fontSize = 12.sp) }
        itemsIndexed(shown) { i, name ->
            ListItem(
                headlineContent = { Text(name, fontWeight = if (i == st.index) FontWeight.Bold else null) },
                leadingContent = { Text("${i + 1}") },
                modifier = Modifier.clickable { run { box.playIndex(i) } },
            )
        }
    }
}

@Composable
fun RemoteButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(8.dp)) {
        FilledTonalIconButton(onClick = onClick, modifier = Modifier.size(64.dp)) { Icon(icon, label) }
        Text(label, fontSize = 12.sp)
    }
}

@Composable
fun StatesScreen(box: FmBoxClient, run: (suspend () -> Unit) -> Unit) {
    val st by box.status.collectAsState()
    var catalog by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var selected by remember(st.states) { mutableStateOf(st.states.toSet()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        runCatching { loadCatalog() }.onSuccess { catalog = it }.onFailure { loadError = it.message }
    }

    Text("Pick states. Only their stations go to the remote.", fontWeight = FontWeight.Bold)
    loadError?.let { Text("Could not load list: $it", color = MaterialTheme.colorScheme.error) }
    val count = selected.sumOf { catalog[it]?.size ?: 0 }
    Button(onClick = { run { box.setStates(catalog.keys.filter { it in selected }) } },
        enabled = selected.isNotEmpty(), modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("Send to device ($count stations)")
    }
    LazyColumn {
        items(catalog.keys.toList()) { state ->
            val on = state in selected
            ListItem(
                headlineContent = { Text(state) },
                supportingContent = { Text("${catalog[state]?.size} stations") },
                leadingContent = { Checkbox(checked = on, onCheckedChange = null) },
                modifier = Modifier.clickable { selected = if (on) selected - state else selected + state },
            )
        }
    }
}

@Composable
fun SpeakerScreen(box: FmBoxClient, run: (suspend () -> Unit) -> Unit) {
    val st by box.status.collectAsState()
    val devices by box.btDevices.collectAsState()
    val scanning by box.btScanning.collectAsState()

    Text("Current speaker: ${st.speaker.ifEmpty { "none" }}")
    Text("Put your speaker in pairing mode, then scan.")
    Button(onClick = { run { box.btScan() } }, enabled = !scanning, modifier = Modifier.padding(vertical = 8.dp)) {
        Text(if (scanning) "Scanning… (about 12 s)" else "Scan for speakers")
    }
    LazyColumn {
        items(devices) { d ->
            ListItem(
                headlineContent = { Text(d.name) }, supportingContent = { Text(d.mac) },
                trailingContent = { TextButton(onClick = { run { box.btPair(d.mac) } }) { Text("Use") } },
            )
        }
    }
}

@Composable
fun SetupScreen(current: Settings, onSave: (Settings) -> Unit) {
    var host by remember { mutableStateOf(current.host) }
    var port by remember { mutableStateOf(current.port.toString()) }
    var user by remember { mutableStateOf(current.user) }
    var pass by remember { mutableStateOf(current.pass) }
    var dev by remember { mutableStateOf(current.deviceId) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Enter the same values as /etc/fmbox/config.json on the device.")
        OutlinedTextField(host, { host = it.trim() }, label = { Text("MQTT broker host") }, singleLine = true)
        OutlinedTextField(port, { port = it }, label = { Text("Port") }, singleLine = true)
        OutlinedTextField(user, { user = it.trim() }, label = { Text("Username") }, singleLine = true)
        OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation())
        OutlinedTextField(dev, { dev = it.trim() }, label = { Text("Device ID") }, singleLine = true)
        Button(onClick = { onSave(Settings(host, port.toIntOrNull() ?: 8883, user, pass, dev)) }) { Text("Save and connect") }
    }
}

@Composable
fun NetworkScreen(box: FmBoxClient, settings: Settings, ctx: Context, run: (suspend () -> Unit) -> Unit) {
    val st by box.status.collectAsState()
    val connected by box.connected.collectAsState()
    val nets by box.wifiNets.collectAsState()
    val saved by box.wifiSaved.collectAsState()
    val msg by box.wifiMsg.collectAsState()
    var pick by remember { mutableStateOf<String?>(null) }
    var pass by remember { mutableStateOf("") }
    var hotspotMode by remember { mutableStateOf(false) }
    var hotspotMsg by remember { mutableStateOf<String?>(null) }
    val n = st.net

    if (!hotspotMode) {
        Text("Using: ${when (n.active) { "wifi" -> "Wi-Fi (${n.ssid})"; "4g" -> "4G"; else -> "no internet" }}",
            fontWeight = FontWeight.Bold)
        Text("Wi-Fi ${if (n.wifiOk) "OK" else "not working"} · 4G ${if (n.cellOk) "OK" else "not working"}")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Prefer:")
            listOf("4g" to "4G (smooth sound)", "wifi" to "Wi-Fi (saves data)").forEach { (v, label) ->
                FilterChip(selected = n.prefer == v, onClick = { run { box.netPrefer(v) } },
                    label = { Text(label) }, modifier = Modifier.padding(start = 6.dp))
            }
        }
        Row {
            Button(onClick = { run { box.wifiScan() } }, enabled = connected) { Text("Scan Wi-Fi") }
            TextButton(onClick = { hotspotMode = true }) { Text("Box offline? Hotspot setup") }
        }
        msg?.let { Text(it) }
    } else {
        Text("Hotspot setup", fontWeight = FontWeight.Bold)
        Text("1. Wait until the box says \"Wi-Fi setup mode\" (about 3 minutes without internet).")
        Text("2. Join Wi-Fi \"FMBox-Setup\" on this phone (password fmbox1234). Stay connected if Android warns about no internet.")
        Text("3. Pick your home Wi-Fi below.")
        Row {
            Button(onClick = {
                run {
                    hotspotMsg = runCatching { box.parseWifi(HotspotSetup.scan(ctx, settings.deviceId)); "Found networks" }
                        .getOrElse { it.message }
                }
            }) { Text("Scan from box") }
            TextButton(onClick = { hotspotMode = false }) { Text("Back") }
        }
        hotspotMsg?.let { Text(it) }
    }

    pick?.let { ssid ->
        AlertDialog(
            onDismissRequest = { pick = null },
            title = { Text(ssid) },
            text = { OutlinedTextField(pass, { pass = it }, label = { Text("Wi-Fi password") },
                visualTransformation = PasswordVisualTransformation()) },
            confirmButton = {
                TextButton(onClick = {
                    val p = pass; pick = null; pass = ""
                    run {
                        if (hotspotMode) hotspotMsg = runCatching {
                            HotspotSetup.sendWifi(ctx, settings.deviceId, ssid, p)
                            "Sent. The box is joining $ssid. Switch your phone back to normal Wi-Fi."
                        }.getOrElse { it.message }
                        else box.wifiAdd(ssid, p)
                    }
                }) { Text("Connect") }
            },
        )
    }

    LazyColumn {
        items(nets) { w ->
            ListItem(
                headlineContent = { Text(w.ssid) },
                supportingContent = { Text("Signal ${w.signal}%${if (w.ssid in saved) " · saved" else ""}") },
                trailingContent = {
                    if (w.ssid in saved && !hotspotMode)
                        TextButton(onClick = { run { box.wifiForget(w.ssid) } }) { Text("Forget") }
                },
                modifier = Modifier.clickable { pick = w.ssid },
            )
        }
    }
}
