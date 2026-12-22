package com.fmbox.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

data class Settings(val host: String, val port: Int, val user: String, val pass: String, val deviceId: String)

data class DeviceStatus(
    val online: Boolean = false, val power: Boolean = false, val station: String? = null,
    val index: Int = 0, val count: Int = 0, val volume: Int = 0, val muted: Boolean = false,
    val states: List<String> = emptyList(), val speaker: String = "",
    val net: NetStatus = NetStatus(),
    val mode: String = "fm",
    val history: List<String> = emptyList(),
    val battery: Int = -1,              // phone radio only
    val charging: Boolean = false,
    val chargerLink: Boolean = false,
    val remoteLink: Boolean = false,
)

data class NetStatus(
    val active: String? = null, val prefer: String = "4g", val wifiOk: Boolean = false,
    val cellOk: Boolean = false, val ssid: String? = null, val hotspot: Boolean = false,
)

data class WifiNet(val ssid: String, val signal: Int, val secure: Boolean)

data class BtDevice(val mac: String, val name: String)

/**
 * Broker address from host + port. A full address (with "://") is used as it is.
 * 1883 = plain MQTT, 8883 = MQTT over TLS, 8000/8083 = WebSocket, 8884/8084/443 = secure WebSocket
 * (WebSocket often gets through mobile networks that block 1883/8883).
 */
fun brokerUri(host: String, port: Int, tls: Boolean): String = when {
    "://" in host -> host
    port == 1883 -> "tcp://$host:$port"
    port == 8000 || port == 8083 -> "ws://$host:$port/mqtt"
    port == 8884 || port == 8084 || port == 443 -> "wss://$host:$port/mqtt"
    tls -> "ssl://$host:$port"
    else -> "tcp://$host:$port"
}

/**
 * Some brokers publish an IPv6 address that refuses connections (broker.hivemq.com did on Dec 22),
 * and Android tries IPv6 first. So list the broker's IPv4 addresses after the name; Paho tries each in turn.
 * TLS still checks the certificate against the real broker name.
 */
fun addIpv4Fallback(opts: org.eclipse.paho.client.mqttv3.MqttConnectOptions, uri: String) {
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

const val CATALOG_URL = "https://raw.githubusercontent.com/codito/akashvani/master/stations.json"

/** Downloads the full Akashvani list and returns state -> station names. */
suspend fun loadCatalog(): Map<String, List<String>> = withContext(Dispatchers.IO) {
    val arr = JSONArray(URL(CATALOG_URL).readText())
    (0 until arr.length()).map { arr.getJSONObject(it) }
        .groupBy({ it.getString("state") }, { it.getString("name") })
        .toSortedMap()
}

/** Talks to the device through the MQTT broker. Topics: fmbox/<deviceId>/{cmd,status,stations,bt_devices} */
class FmBoxClient {
    val status = MutableStateFlow(DeviceStatus())
    val stations = MutableStateFlow<List<String>>(emptyList())
    val btDevices = MutableStateFlow<List<BtDevice>>(emptyList())
    val btScanning = MutableStateFlow(false)
    val wifiNets = MutableStateFlow<List<WifiNet>>(emptyList())
    val wifiSaved = MutableStateFlow<List<String>>(emptyList())
    val wifiMsg = MutableStateFlow<String?>(null)
    val lists = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val heard = MutableStateFlow<String?>(null)
    val alert = MutableStateFlow<String?>(null)
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private var client: MqttClient? = null
    private var base = ""

    suspend fun connect(s: Settings) = withContext(Dispatchers.IO) {
        runCatching { client?.disconnect() }
        base = "fmbox/${s.deviceId}"
        val uri = brokerUri(s.host, s.port, tls = true)
        val c = MqttClient(uri, "app-" + System.currentTimeMillis(), MemoryPersistence())
        c.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                _connected.value = true
                c.subscribe("$base/#", 1)
            }
            override fun connectionLost(cause: Throwable?) { _connected.value = false }
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            override fun messageArrived(topic: String, msg: MqttMessage) = onMessage(topic, String(msg.payload))
        })
        c.connect(MqttConnectOptions().apply {
            if (s.user.isNotEmpty()) { userName = s.user; password = s.pass.toCharArray() }
            isAutomaticReconnect = true
            isCleanSession = true
            connectionTimeout = 15
            addIpv4Fallback(this, uri)
        })
        client = c
    }

    private fun onMessage(topic: String, body: String) = runCatching {
        when (topic.removePrefix("$base/")) {
            "status" -> {
                val j = JSONObject(body)
                val st = j.optJSONArray("states") ?: JSONArray()
                status.value = DeviceStatus(
                    online = j.optBoolean("online"), power = j.optBoolean("power"),
                    station = j.optString("station").takeIf { it.isNotEmpty() && it != "null" },
                    index = j.optInt("index"), count = j.optInt("count"),
                    volume = j.optInt("volume"), muted = j.optBoolean("muted"),
                    states = (0 until st.length()).map { st.getString(it) },
                    speaker = j.optString("speaker"),
                    net = j.optJSONObject("net")?.let { n ->
                        NetStatus(
                            active = n.optString("active").takeIf { it.isNotEmpty() && it != "null" },
                            prefer = n.optString("prefer", "4g"), wifiOk = n.optBoolean("wifi_ok"),
                            cellOk = n.optBoolean("4g_ok"),
                            ssid = n.optString("ssid").takeIf { it.isNotEmpty() && it != "null" },
                            hotspot = n.optBoolean("hotspot"),
                        )
                    } ?: NetStatus(),
                    mode = j.optString("mode", "fm"),
                    history = j.optJSONArray("history")?.let { h ->
                        (0 until h.length()).map {
                            val e = h.getJSONObject(it)
                            java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                                .format(java.util.Date(e.optLong("t") * 1000)) + "  " + e.optString("name")
                        }
                    } ?: emptyList(),
                    battery = j.optInt("battery", -1), charging = j.optBoolean("charging"),
                    chargerLink = j.optBoolean("charger_link"), remoteLink = j.optBoolean("remote_link"),
                )
            }
            "stations" -> {
                val a = JSONArray(body)
                stations.value = (0 until a.length()).map { a.getString(it) }
            }
            "wifi" -> parseWifi(JSONObject(body))
            "lists" -> {
                val j = JSONObject(body)
                fun names(a: JSONArray?, key: String? = null) =
                    a?.let { (0 until it.length()).map { i -> if (key == null) it.getString(i) else it.getJSONObject(i).getString(key) } } ?: emptyList()
                lists.value = mapOf("fm" to names(j.optJSONArray("fm")), "tv" to names(j.optJSONArray("tv"), "name"),
                    "yt" to names(j.optJSONArray("yt")))
            }
            "heard" -> heard.value = JSONObject(body).optString("text")
            "alert" -> alert.value = JSONObject(body).optString("text")
            "bt_devices" -> {
                val j = JSONObject(body)
                if (j.has("scanning")) btScanning.value = j.getBoolean("scanning")
                j.optJSONArray("devices")?.let { a ->
                    btDevices.value = (0 until a.length()).map {
                        val d = a.getJSONObject(it); BtDevice(d.getString("mac"), d.getString("name"))
                    }
                }
            }
        }
    }.let { }

    fun parseWifi(j: JSONObject) {
        j.optJSONArray("networks")?.let { a ->
            wifiNets.value = (0 until a.length()).map {
                val n = a.getJSONObject(it); WifiNet(n.getString("ssid"), n.optInt("signal"), n.optBoolean("secure"))
            }
        }
        j.optJSONArray("saved")?.let { a -> wifiSaved.value = (0 until a.length()).map { a.getString(it) } }
        if (j.has("added")) wifiMsg.value =
            if (j.optBoolean("ok")) "Joined ${j.getString("added")}" else "Saved ${j.getString("added")}, could not join now: ${j.optString("msg")}"
    }

    private suspend fun send(json: JSONObject) = withContext(Dispatchers.IO) {
        runCatching { client?.publish("$base/cmd", MqttMessage(json.toString().toByteArray()).apply { qos = 1 }) }
    }

    suspend fun command(cmd: String) = send(JSONObject().put("cmd", cmd))
    suspend fun playIndex(i: Int, mode: String = status.value.mode) =
        send(JSONObject().put("cmd", "play").put("mode", mode).put("index", i))
    suspend fun voice(text: String, context: String) =
        send(JSONObject().put("cmd", "voice").put("text", text).put("context", context))
    suspend fun sayToDad(text: String) = send(JSONObject().put("cmd", "say").put("text", text))
    suspend fun searchForDad(q: String) = send(JSONObject().put("cmd", "search").put("query", q))
    suspend fun playUrl(url: String) = send(JSONObject().put("cmd", "play_url").put("url", url))
    suspend fun setStates(states: List<String>) =
        send(JSONObject().put("cmd", "set_states").put("states", JSONArray(states)))
    suspend fun btScan() = send(JSONObject().put("cmd", "bt_scan"))
    suspend fun btPair(mac: String) = send(JSONObject().put("cmd", "bt_pair").put("mac", mac))
    suspend fun wifiScan() = send(JSONObject().put("cmd", "wifi_scan"))
    suspend fun wifiAdd(ssid: String, pass: String) =
        send(JSONObject().put("cmd", "wifi_add").put("ssid", ssid).put("password", pass))
    suspend fun wifiForget(ssid: String) = send(JSONObject().put("cmd", "wifi_forget").put("ssid", ssid))
    suspend fun netPrefer(v: String) = send(JSONObject().put("cmd", "net_prefer").put("value", v))
}

/**
 * First-time Wi-Fi setup when the box has no internet (no 4G): the box opens a hotspot "FMBox-Setup".
 * The phone joins that hotspot, then this sends the home Wi-Fi to http://10.42.0.1:8080/wifi.
 * The request is forced over Wi-Fi, because Android sends traffic over mobile data when Wi-Fi has no internet.
 */
object HotspotSetup {
    private const val BASE = "http://10.42.0.1:8080"

    private fun open(ctx: Context, url: String): HttpURLConnection {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: error("Phone is not on Wi-Fi. Join FMBox-Setup first.")
        return (wifi.openConnection(URL(url)) as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 20000 }
    }

    suspend fun scan(ctx: Context, deviceId: String): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(open(ctx, "$BASE/wifi/scan?token=$deviceId").inputStream.bufferedReader().readText())
    }

    suspend fun sendWifi(ctx: Context, deviceId: String, ssid: String, pass: String): String = withContext(Dispatchers.IO) {
        val c = open(ctx, "$BASE/wifi")
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use {
            it.write(JSONObject().put("token", deviceId).put("ssid", ssid).put("password", pass).toString().toByteArray())
        }
        if (c.responseCode == 403) error("Wrong device ID")
        c.inputStream.bufferedReader().readText()
    }
}
