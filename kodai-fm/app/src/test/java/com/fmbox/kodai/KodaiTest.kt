package com.fmbox.kodai

import android.app.Application
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowBluetoothDevice
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34])      // Redmi 9 (Android 10) and a newer phone
class KodaiTest {
    private lateinit var app: Application
    private val audio get() = shadowOf(app.getSystemService(AudioManager::class.java))
    private val speaker by lazy {
        AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build().also {
            // The fake device has no direction; a real speaker is an output (AudioPort.ROLE_SINK = 2).
            val port = ReflectionHelpers.getField<Any>(it, "mPort")
            ReflectionHelpers.setField(Class.forName("android.media.AudioPort"), port, "mRole", 2)
            check(it.isSink)
        }
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("android.permission.BLUETOOTH_CONNECT")
    }

    private fun device(address: String, major: Int): BluetoothDevice = ShadowBluetoothDevice.newInstance(address).also {
        val c = BluetoothClass::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(major)
        shadowOf(it).setBluetoothClass(c)
    }

    private fun connect(d: BluetoothDevice): Intent? {
        BluetoothReceiver().onReceive(app, Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, d))
        return shadowOf(app).nextStartedService
    }

    @Test fun speakerStartsRadioButWatchDoesNot() {
        assertEquals(FmService.ACTION_SPEAKER, connect(device("00:11:22:33:44:55", BluetoothClass.Device.Major.AUDIO_VIDEO))?.action)
        assertNull(connect(device("00:11:22:33:44:66", BluetoothClass.Device.Major.WEARABLE)))
    }

    @Test fun a2dpDisconnectDoesNotStart() {
        val i = Intent("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device("00:11:22:33:44:55", BluetoothClass.Device.Major.AUDIO_VIDEO))
        BluetoothReceiver().onReceive(app, i.putExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED))
        assertNull(shadowOf(app).nextStartedService)
        BluetoothReceiver().onReceive(app, i.putExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_CONNECTED))
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun switchAndChosenSpeakerAreRespected() {
        val a = device("00:11:22:33:44:55", BluetoothClass.Device.Major.AUDIO_VIDEO)
        val b = device("00:11:22:33:44:66", BluetoothClass.Device.Major.AUDIO_VIDEO)
        Prefs(app).speaker = b.address
        assertNull(connect(a)); assertNotNull(connect(b))
        Prefs(app).autoPlay = false
        assertNull(connect(b))
    }

    @Test fun playsWhenSpeakerSoundIsReadyAndStopsWhenItGoes() {
        val s = Robolectric.buildService(FmService::class.java, Intent(FmService.ACTION_SPEAKER)).create().startCommand(0, 1)
        ShadowLooper.idleMainLooper()
        assertEquals("Waiting for the speaker", FmService.status)
        audio.addOutputDevice(speaker, true)
        ShadowLooper.idleMainLooper()
        assertNotEquals("Waiting for the speaker", FmService.status)
        assertFalse(shadowOf(s.get()).isStoppedBySelf)
        audio.removeOutputDevice(speaker, true)
        ShadowLooper.idleMainLooper()
        assertTrue(shadowOf(s.get()).isStoppedBySelf)
        s.destroy()
        assertEquals("", FmService.status)
    }

    @Test fun givesUpWhenNoSpeakerAppears() {
        val s = Robolectric.buildService(FmService::class.java, Intent(FmService.ACTION_SPEAKER)).create().startCommand(0, 1)
        ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
        assertTrue(shadowOf(s.get()).isStoppedBySelf)
        s.destroy()
    }

    @Test fun screenOpens() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ShadowLooper.idleMainLooper(); assertNotNull(it.get()) }
    }

    @Test fun findsStation() {
        val list = """[{"name":"FM Gold Chennai","stream_url":"https://x/a"},{"name":"Akashvani Kodaikanal","stream_url":"https://x/k"}]"""
        assertEquals("https://x/k", FmService.findStation(list))
        assertNull(FmService.findStation("[]"))
    }
}
