"""Bluetooth LE link to the handheld FM Box remote (remote/fmbox_remote.ino).

Connects to the remote named "FMBox-Remote", turns its button events into box actions,
and collects the voice audio (mu-law, 16 kHz) while YouTube or TV is held.
Reconnects by itself when the remote sleeps or goes out of range.
"""

import asyncio
import threading
import time
import wave

BTN_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
AUDIO_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
NAME = "FMBox-Remote"
BUTTONS = ["prev", "next", "youtube", "tv", "vol_down", "vol_up", "power"]
TAP, HOLD_START, HOLD_END, LONG = 1, 2, 3, 4


def log(*a):
    print("[remote]", *a, flush=True)


def mulaw_decode(b):
    b = ~b & 0xFF
    sign, exp, mant = b & 0x80, (b >> 4) & 0x07, b & 0x0F
    s = ((mant << 3) + 0x84) << exp
    s -= 0x84
    return -s if sign else s


MULAW_TABLE = [mulaw_decode(i) for i in range(256)]


def write_wav(path, mulaw_bytes):
    import struct
    pcm = struct.pack(f"<{len(mulaw_bytes)}h", *(MULAW_TABLE[b] for b in mulaw_bytes))
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(pcm)
    return len(mulaw_bytes) / 16000


class RemoteLink:
    def __init__(self, box, rec_path):
        self.box = box
        self.rec_path = rec_path
        self.audio = bytearray()
        self.collecting = False
        self.connected = False

    def start(self):
        threading.Thread(target=lambda: asyncio.run(self._run()), daemon=True).start()

    def on_button(self, _char, data: bytearray):
        if len(data) < 2 or data[1] >= len(BUTTONS):
            return
        ev, name = data[0], BUTTONS[data[1]]
        log("event", ev, name)
        box = self.box
        if ev == TAP:
            action = {"youtube": "youtube_tap", "tv": "tv_tap"}.get(name, name)
            threading.Thread(target=box.handle, args=(action,), daemon=True).start()
        elif ev == HOLD_START and name in ("youtube", "tv"):
            self.audio = bytearray()
            self.collecting = True
            box.talk_pressed(external=True)
        elif ev == HOLD_END and name in ("youtube", "tv"):
            self.collecting = False
            secs = write_wav(self.rec_path, bytes(self.audio))
            box.talk_released("yt" if name == "youtube" else "tv", secs=secs)
        elif ev == LONG and name == "power":
            box.handle("shutdown")

    def on_audio(self, _char, data: bytearray):
        if self.collecting:
            self.audio.extend(data)

    async def _run(self):
        try:
            from bleak import BleakClient, BleakScanner
        except ImportError:
            log("bleak not installed, handheld remote disabled")
            return
        while True:
            try:
                dev = await BleakScanner.find_device_by_name(NAME, timeout=10)
                if not dev:
                    await asyncio.sleep(2)
                    continue
                async with BleakClient(dev) as client:
                    self.connected = True
                    log("connected")
                    await client.start_notify(BTN_UUID, self.on_button)
                    await client.start_notify(AUDIO_UUID, self.on_audio)
                    while client.is_connected:
                        await asyncio.sleep(1)
            except Exception as e:
                log("link error:", e)
            self.connected = False
            await asyncio.sleep(2)
