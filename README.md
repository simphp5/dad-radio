# FM Box: Tamil talking radio (FM + TV + YouTube) for a blind listener

> **Now using an old Redmi 9 phone instead of the Pi box (20 Dec 2026):** see `radio-phone/README.md`, `charger/` and `docs/Redmi9-radio-shopping-list-and-wiring.pdf`. The Pi box below still works if you ever prefer it.


Raspberry Pi 5 + 4G dongle and/or Wi-Fi + 7 big buttons + USB mic + Bluetooth speaker.
Everything the box does is spoken in Tamil, so no screen is needed. The son manages it from the phone app.

- `device/` runs on the Pi (Python). `setup.sh` installs everything.
- `android/` is the phone app (Kotlin, Jetpack Compose). Open the folder in Android Studio.

## Buttons (30 mm arcade buttons; one leg to the GPIO pin, other leg to any GND pin)
| Button | GPIO | Tap | Hold and speak |
| --- | --- | --- | --- |
| PREV | 6 | Previous station / TV channel / YouTube video (whatever is playing) | |
| NEXT | 13 | Next station / TV channel / YouTube video (whatever is playing) | |
| YOUTUBE | 5 | Switch to YouTube (last search); tap again = back to FM | Search YouTube: "இளையராஜா பாடல்கள்" |
| TV | 21 | Switch to TV; tap again = back to FM | Say a channel: "சன் நியூஸ்", "தந்தி டிவி" |
| VOL - | 19 | Quieter (hold = keep going) | |
| VOL + | 26 | Louder (hold = keep going) | |
| POWER | 20 | On / off | Hold 5 s = safe shutdown |
| CALL (remote D9) | – | Ringing: answer on loudspeaker. In a call: cut. Hold 5 s while ringing: decline | |
| MSG (remote D10) | – | "Today 20 messages, 3 from Canara Bank", then reads the bank ones in Tamil | |

Spoken commands that work on YouTube or TV button: "சத்தம் கூட்டு / குறை", "மணி என்ன" (time),
"என்ன ஓடுது" (what is playing), "நிறுத்து" (stop), "அடுத்த பாட்டு" (next).
Before each YouTube video a short Tamil intro is spoken (film, year, music, singers, lyricist, cast, director); with a free Gemini key (aistudio.google.com) it is written by Gemini, otherwise taken from the video description.
YouTube and TV searches are Tamil only, unless Dad names another language ("ஆங்கில பாடல்கள்", "Hindi songs").
Tip: put a different shape or bump on each button top (or a rubber dot) so they can be told apart by touch.

## Tamil voice (speech.google_key in config)
- Best: a Google Cloud API key with "Speech-to-Text" and "Text-to-Speech" enabled.
  Speech-to-Text: 60 free minutes a month, then about US$0.016 a minute. Text-to-Speech: 4 million free
  characters a month (spoken phrases are cached, so this stays free). Needs a card on the Google account.
- Without a key the box uses free unofficial Google endpoints. Fine for testing; may stop working.
- USB mic: run `arecord -l`, put e.g. `plughw:CARD=Device,DEV=0` in `speech.mic_device`.

## YouTube note
YouTube playback uses yt-dlp, updated every night by setup.sh. Playing YouTube outside YouTube's apps is
against YouTube's terms. For family use the risk is low, but it can break for a few days when YouTube changes.
Run yt-dlp on the box itself, not on a VPS: YouTube blocks data-centre addresses much more often.

## Own VPS instead of EMQX (optional)
On the VPS: `sudo apt install mosquitto`, add a password file (`mosquitto_passwd -c /etc/mosquitto/passwd fmbox`),
a listener on 8883 with your website's Let's Encrypt certificate, and `allow_anonymous false`.
Then put the VPS address in `mqtt.host` on the box and in the app.

## 1. Broker (free, 5 minutes)
1. Make a free EMQX Serverless deployment at https://www.emqx.com/en/cloud/serverless-mqtt
   (free each month: 1 million connection minutes, 1 GB traffic; plenty for one box and one phone).
2. Add one username and password under Access Control.
3. Note the address (ends in `emqxsl.com`) and port 8883.

## 2. Pi
1. Flash Raspberry Pi OS Lite (64-bit) with Raspberry Pi Imager. Turn on SSH and set Wi-Fi for first setup.
2. Plug the 4G dongle into a USB port. Most dongles show up as a network card by themselves.
   Check with `ip addr` (look for `usb0` or `eth1`) and `ping -c3 google.com` with Wi-Fi off.
   EC200U only: if no network card appears, send `AT+QCFG="usbnet",1` to `/dev/ttyUSB2` once and replug.
3. Wire the 7 buttons (table above), the USB mic, and optionally an IR receiver (OUT to GPIO17, VCC 3.3 V, GND).
4. Copy the `device` folder to the Pi and run `sudo bash setup.sh`.
5. Edit `/etc/fmbox/config.json`: unique `device_id`, broker host, username, password, Google key, mic.
6. Reboot. Optional IR remote: learn it with
   `sudo systemctl stop fmbox; sudo -u fmbox python3 /opt/fmbox/fmbox.py --learn-ir`
   Press each button, copy the codes into `ir_keys`, then `sudo systemctl start fmbox`.
7. Logs: `journalctl -u fmbox -f`

## 2b. Wi-Fi and 4G together
- The box uses both. `network.prefer` in config (or the app's Network tab) picks which one is used first:
  `4g` = smoothest sound (default), `wifi` = saves mobile data. If the preferred one stops working,
  it switches to the other within about 30 seconds, and back again when it returns.
- Add Wi-Fi from the app (Network tab > Scan Wi-Fi) while the box is online on 4G.
- No 4G dongle and no known Wi-Fi? After 3 minutes offline the box says "Wi-Fi setup mode" and opens
  a hotspot `FMBox-Setup` (password `fmbox1234`, change it in config). Join it from the phone, open the app,
  Network tab > "Box offline? Hotspot setup", pick your Wi-Fi.
- Sound stutters on Wi-Fi? The Pi Zero's Wi-Fi and Bluetooth share one radio. Fixes, in order:
  1. Prefer 4G.
  2. Add a USB Bluetooth 5 dongle (for example TP-Link UB500) and turn off the built-in one by adding
     `dtoverlay=disable-bt` to `/boot/firmware/config.txt`. With the 4G dongle too, you need a small
     USB OTG hub, since the Pi Zero has one USB port.

## 3. Phone app
1. Open `android/` in Android Studio, let it sync, and press Run.
2. Setup tab: enter the same broker host, username, password and device ID.
3. Speaker tab: put the speaker in pairing mode, Scan, tap Use.
4. States tab: tick Tamil Nadu and Puducherry, Send to device.
5. Network tab: add home Wi-Fi and choose 4G or Wi-Fi first.

## MQTT topics (`fmbox/<device_id>/...`)
| Topic | Who sends | Body |
| --- | --- | --- |
| `cmd` | app | `{"cmd":"say","text":"அப்பா, ..."}` speaks a message to Dad; `{"cmd":"search","query":".."}` plays YouTube; `{"cmd":"play_url","url":".."}`; `{"cmd":"set_tv","channels":[{"name","url","words"}]}`; `{"cmd":"play","mode":"tv","index":0}`; `{"cmd":"next"}` and `prev`, `vol_up`, `vol_down`, `mute`, `power`, `shutdown`; `{"cmd":"play","index":3}`; `{"cmd":"set_states","states":["TAMIL NADU","PUDUCHERRY"]}`; `{"cmd":"bt_scan"}`; `{"cmd":"bt_pair","mac":"AA:BB:.."}` |
| `status` | device, retained | power, station, index, count, volume, muted, states, speaker, online |
| `stations` | device, retained | list of station names in remote order |
| `lists` | device, retained | FM, TV and current YouTube lists |
| `heard` | device | what Dad last said (to help fix voice problems) |
| `bt_devices` | device | scan results and pairing result |
| `cmd` (network) | app | `{"cmd":"wifi_scan"}`, `{"cmd":"wifi_add","ssid":"..","password":".."}`, `{"cmd":"wifi_forget","ssid":".."}`, `{"cmd":"net_prefer","value":"4g"}` |
| `wifi` | device | Wi-Fi scan results, saved networks, join result |

Station list source: https://github.com/codito/akashvani (stations.json, refreshed daily).

## Hand remote (optional, remote/)
Seeed XIAO ESP32S3 + PDM mic module (Adafruit 3492: 3V to 3V3, GND and SEL to GND, CLK to D6, DAT to D7) + 10 buttons (9 to D0–D5 and D8–D10, other leg to GND; the 10th, TODAY, to D0 and D1 through two 1N5819, stripes to the button, other leg to GND) + 3 AA alkaline cells: plus through a 1N5819 diode
(stripe to the board) to the 5V pin, minus to GND, never the BAT pads. The mic carries Dad's voice while he holds YOUTUBE or TV;
it cannot carry phone calls, because the board has only Bluetooth LE. The XIAO ESP32S3 Sense also works with its own mic: set `ADDED_MIC = false`, unplug its camera and leave the microSD slot empty.
Hold next 1.5 s = save the YouTube video, hold prev 1.5 s = play the saved ones (Redmi 9 radio).
Arduino IDE: install "esp32 by Espressif" 3.x, board XIAO_ESP32S3, PSRAM "OPI PSRAM", open
`remote/fmbox_remote/fmbox_remote.ino`, upload. The box finds "FMBox-Remote" by itself (device/remote_ble.py).
Button order: D0 prev, D1 next, D2 YouTube, D3 TV, D4 vol-, D5 vol+, D8 power, D9 call, D10 messages, D0+D1 today (the last three work with the Redmi 9 radio only).

## Power
The box has no battery. It runs from the wall with the official Raspberry Pi 27 W USB-C adapter (5 V 5 A).
When power comes on it starts by itself, says hello in Tamil and plays the last station.
After a power cut it simply starts again when power returns. Use a good A2 class microSD card,
because sudden power cuts are hard on cheap cards.
The hand remote runs on 3 AA alkaline cells.
