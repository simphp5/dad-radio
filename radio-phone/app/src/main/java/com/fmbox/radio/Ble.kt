package com.fmbox.radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Bluetooth LE links, both made by our own small ESP32 boards:
 *  - "FMBox-Remote": Dad's hand remote (remote/fmbox_remote). Buttons + voice audio.
 *  - "FMBox-Charger": the charging switch (charger/fmbox_charger). Turns the USB charging on/off.
 * Each link reconnects by itself (the remote sleeps after 5 minutes; a key press wakes it).
 */
@SuppressLint("MissingPermission")
class BleLink(
    private val ctx: Context,
    private val name: String,
    private val onReady: (BluetoothGatt) -> Unit,
    private val onNotify: (UUID, ByteArray) -> Unit = { _, _ -> },
    private val onState: (Boolean) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    var gatt: BluetoothGatt? = null
        private set
    var connected = false
        private set
    private var scanning = false
    private var stopped = false
    private val pendingCccd = ArrayDeque<BluetoothGattDescriptor>()

    fun start() { stopped = false; scan() }

    fun stop() { stopped = true; stopScan(); gatt?.close(); gatt = null }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            if (r.device.name == name || r.scanRecord?.deviceName == name) {
                stopScan()
                connect(r.device)
            }
        }
        override fun onScanFailed(code: Int) { Log.w(TAG, "$name scan failed $code"); retry() }
    }

    private fun scan() {
        if (stopped || scanning || connected) return
        val sc = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return retry(10000)
        runCatching {
            sc.startScan(listOf(ScanFilter.Builder().setDeviceName(name).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
            scanning = true
            main.postDelayed({ if (scanning) { stopScan(); retry(3000) } }, 20000)   // Android limits long scans
        }.onFailure { Log.w(TAG, "scan error", it); retry(10000) }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
    }

    private fun retry(ms: Long = 3000) { if (!stopped) main.postDelayed({ scan() }, ms) }

    private fun connect(d: BluetoothDevice) {
        Log.i(TAG, "connecting $name")
        gatt?.close()
        gatt = d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                g.requestMtu(247)                       // bigger packets for the voice audio
            } else {
                g.close()
                main.post {
                    if (gatt == g) gatt = null
                    if (connected) { connected = false; onState(false) }
                    retry(1000)
                }
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                connected = true
                Log.i(TAG, "$name ready")
                onReady(g)
                onState(true)
            }
        }
        @Deprecated("old API")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            onNotify(c.uuid, c.value ?: return)
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { writeNextCccd(g) }
        }
    }

    /** Turn on notifications for these characteristics (one at a time, as Android requires). */
    fun enableNotify(g: BluetoothGatt, service: UUID, vararg chars: UUID) {
        val svc = g.getService(service) ?: run { Log.w(TAG, "$name: service missing"); return }
        for (u in chars) {
            val c = svc.getCharacteristic(u) ?: continue
            g.setCharacteristicNotification(c, true)
            c.getDescriptor(CCCD)?.let { pendingCccd.addLast(it) }
        }
        writeNextCccd(g)
    }

    @Suppress("DEPRECATION")
    private fun writeNextCccd(g: BluetoothGatt) {
        val d = pendingCccd.removeFirstOrNull() ?: return
        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        g.writeDescriptor(d)
    }

    @Suppress("DEPRECATION")
    fun write(service: UUID, char: UUID, value: ByteArray): Boolean {
        val g = gatt ?: return false
        val c = g.getService(service)?.getCharacteristic(char) ?: return false
        c.value = value
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        return g.writeCharacteristic(c)
    }

    companion object {
        private const val TAG = "ble"
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}

/** Dad's hand remote: 7 buttons and a mic. Same protocol as remote/fmbox_remote.ino. */
class HandRemote(ctx: Context, private val box: Box) {
    private val audio = ByteArrayOutputStream()
    private var collecting = false
    val link: BleLink = BleLink(ctx, "FMBox-Remote",
        onReady = { g -> linkRef().enableNotify(g, SVC, BTN, AUDIO) },
        onNotify = { uuid, data -> onData(uuid, data) },
        onState = { up -> box.remoteConnected(up) })

    private fun linkRef(): BleLink = link

    private var holdAt = 0L

    private fun onData(uuid: UUID, data: ByteArray) {
        if (uuid == AUDIO) {
            if (collecting) synchronized(audio) { for (b in data) { val s = MULAW[b.toInt() and 0xFF]; audio.write(s and 0xFF); audio.write(s shr 8 and 0xFF) } }
            return
        }
        if (uuid != BTN || data.size < 2 || data[1] >= BUTTONS.size) return
        val ev = data[0].toInt()
        val name = BUTTONS[data[1].toInt()]
        box.main.post {
            when (ev) {
                TAP -> box.handle(when (name) { "youtube" -> "youtube_tap"; "tv" -> "tv_tap"; else -> name })
                // Hold YouTube/TV: Dad speaks into the remote's own mic; its audio comes over Bluetooth LE
                HOLD_START -> if (name == "youtube" || name == "tv") {
                    holdAt = System.currentTimeMillis()
                    synchronized(audio) { audio.reset() }
                    collecting = true
                    box.talkPressed()
                }
                HOLD_END -> if (name == "youtube" || name == "tv") {
                    collecting = false
                    val pcm = synchronized(audio) { audio.toByteArray() }
                    box.talkReleasedRemote(if (name == "youtube") "yt" else "tv", pcm)
                }
                LONG -> when (name) {
                    "power" -> box.handle("power", false)
                    "call" -> box.handle("call_decline")
                    "next" -> box.handle("save")       // hold NEXT 1.5 s: save the YouTube video playing now
                    "prev" -> box.handle("saved")      // hold PREV 1.5 s: play the saved videos
                }
            }
        }
    }

    fun start() = link.start()
    fun stop() = link.stop()

    companion object {
        val SVC: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val BTN: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val AUDIO: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val BUTTONS = listOf("prev", "next", "youtube", "tv", "vol_down", "vol_up", "power", "call", "messages", "today")
        const val TAP = 1; const val HOLD_START = 2; const val HOLD_END = 3; const val LONG = 4

        /** G.711 mu-law to 16-bit PCM. */
        val MULAW = IntArray(256) { i ->
            val b = i.inv() and 0xFF
            val sign = b and 0x80
            val exp = (b shr 4) and 0x07
            val mant = b and 0x0F
            val s = (((mant shl 3) + 0x84) shl exp) - 0x84
            if (sign != 0) -s else s
        }
    }
}
