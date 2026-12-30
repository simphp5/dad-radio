# Test with two phones (before buying any parts)

Redmi 9 = the radio. Redmi 11 = Dad's remote. They talk through a free test MQTT broker on the internet,
so the Redmi 11 can be next to it or in another town.

## Test broker (no VPS needed for testing)
- Host `broker.hivemq.com`, port `8883`, TLS ON, username and password empty.
- It is a free **public** test broker: pick a hard-to-guess Device ID, for example `sathiya-dad-4827`,
  and use the same ID on both phones. For daily use later, move to your own VPS (Mosquitto) or EMQX with a password.

## Redmi 9 (radio)
1. Install the **Dad's radio** APK (allow "install unknown apps").
2. Settings > Lock screen > Screen lock: **None**.
3. Text-to-speech: Google > Install voice data > **Tamil**. Google app installed and updated.
4. Optional: pair a Bluetooth speaker. Without one, the sound comes from the phone's own speaker.
5. Open the app and tap, top to bottom: *Allow mic and Bluetooth* (also turn Location on), *Battery: no restrictions*, *MIUI Autostart: ON*.
6. Settings: Device ID, broker host, port 8883, TLS on, user/password empty, Google key empty. Tap **Save and start radio**.
7. You should hear வணக்கம், then an FM station.

## Redmi 11 (remote)
1. Install the **FM Box** APK. Allow the microphone.
2. *Setup* tab: same broker host, port 8883, user/password empty, same Device ID. Save.
3. *Remote* tab should show the station playing on the Redmi 9.
4. *Dad* tab = big remote buttons.

## What to try
| On the Redmi 11 | The Redmi 9 should |
|---|---|
| Tap Next ▶ / ◀ Prev | say the station name in Tamil and play it |
| Tap TV | say தொலைக்காட்சி and play Sun News. ▶ / ◀ = next / previous channel |
| Hold YouTube, say "இளையராஜா பாடல்கள்", let go | say தேடுகிறேன், then play songs. Tap ▶ / ◀ = next / previous video. Tap YouTube again = back to FM |
| Hold TV, say "புதிய தலைமுறை" | find the live channel and play it |
| Hold YouTube, say "சத்தத்தை கூட்டு" | turn the volume up |
| Tap What's on? | first 4 times a day: time, day, Tamil and English date, then what is playing. After that: time, then what is playing |
| Tap Power | say நிறுத்தப்பட்டது and stop. Tap again to start |
| Hold YouTube, say "சத்யாவுக்கு போன் போடு" | say the contact name and ring them on loudspeaker |
| Ring the Redmi 9 from another phone | say who is calling. Dad tab *Call* = answer on loudspeaker, *Call* again = cut |
| Dad tab *Bank messages* | say "today N messages, M Canara Bank", then read the bank ones in Tamil |
| Play a film song | first say film, year, music, singers... in Tamil (best with a Gemini key) |
| Remote tab: type Tamil text, *Say to Dad* | speak it after "உங்கள் மகனிடமிருந்து செய்தி" |
| Turn the Redmi 9 off and on | start by itself and play the last station |

Also try with the Redmi 11 on mobile data, away from home Wi-Fi.

## Ignore during this test
- "Charger switch not found" and charging warnings: the switch isn't built yet.
- "Hand remote: not found": the remote isn't built yet.

## If something fails
Tell me what you did, what you heard, and what the Redmi 11's *Remote* tab shows ("Dad last said" helps a lot).
