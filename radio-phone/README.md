# Dad's radio on an old Redmi 9 phone

The Redmi 9 replaces the Raspberry Pi box. It plays Akashvani FM (Tamil Nadu + Puducherry), Tamil TV news
(live audio from YouTube) and YouTube to Dad's Bluetooth player. Everything is spoken in Tamil.
The phone's own 4G (Jio SIM) and Wi-Fi are used, with Android switching between them by itself.

Dad controls it with:
- **Hand remote** (`remote/fmbox_remote`, XIAO ESP32S3 Sense). 9 buttons: the 7 radio buttons, CALL and MESSAGES. Holding YouTube or TV uses the phone's own mic, so keep the phone near Dad.
- or a **Bluetooth number keypad** (optional). Its voice uses the phone's mic, so the phone must be near him.
  Layout: 7 YouTube, 9 TV, 4 / 6 FM prev / next, 1 / 3 volume, 0 power, 5 what's playing + time. Hold 7 or 9 and speak.
  (The Redmi 9 has one micro-USB port, needed for charging, so a wired USB keypad can't be used.)

The son controls it from the same phone app as before (`android/`), over MQTT. The topics are the same as the Pi box,
and the son's app now also shows the phone's battery, the remote and the charger switch.

## Battery: charge only from 30% to 80%
The Redmi 9 has no charge limit of its own, so `charger/fmbox_charger` (ESP32-C3 + 5 V relay on the USB cable's red wire)
switches charging. No cable cutting: power goes in through a USB-C breakout board and out through a USB-A breakout board (D+ and D- joined so the phone charges fast). The app turns charging ON at 30% and OFF at 80% (you can change both numbers on the setup screen).
If the app or board fails, the relay drops and the phone simply charges (safe). The son's app shows a warning
if charging does not behave. Wiring: `pictures/6-charger-switch-wiring.png`.

## Build the app (APK)
Either:
- **GitHub (no Android Studio):** push the `fm-device` folder to a GitHub repo, open *Actions > Build apps > Run workflow*,
  then download `apks` from the finished run. It builds both apps.
- **Android Studio:** open the `radio-phone` folder, then *Build > Build APK(s)*.

## Set up the Redmi 9 (once)
1. Put the Jio SIM in and join the home Wi-Fi. Turn on mobile data.
2. **Settings > Lock screen > Screen lock: None.** (With a PIN, Android won't start the radio after a restart until someone unlocks.)
3. **Tamil voice:** Settings > Additional settings > Languages > Text-to-speech > Google > Install voice data > Tamil (India).
   Make sure the Google app is installed and updated (it does the Tamil listening for the keypad).
4. Pair Dad's Bluetooth player in the phone's Bluetooth settings. Turn on Location (Android 10/11 needs it to find the remote).
5. Install the APK, open **Dad's radio** and go down the screen:
   - Allow mic and Bluetooth.
   - Battery: no restrictions. MIUI Autostart: ON. Also in Recent apps, pull the app down to **lock** it.
   - Keypad only: turn on *Dad's radio keypad* in Accessibility.
   - Settings: device ID (same as in the son's app), MQTT broker (your VPS or EMQX), and optionally a Google Cloud key.
   - Tap **Save and start radio**. It says வணக்கம் and plays.
6. Put the phone on the charger switch, near a socket, within about 10 m of Dad's chair and his Bluetooth player.

## Voice from the hand remote
The remote sends its own audio, which Android's free recognizer can't take, so it goes to:
- **Google Cloud Speech-to-Text** if you add a key (best; 60 free minutes a month, then about ₹2 a minute), or
- Google's free unofficial endpoint, which works without a key but could stop working one day.

## Notes
- YouTube links come from NewPipeExtractor. When YouTube changes something and YouTube/TV stop playing,
  update the NewPipeExtractor version in `app/build.gradle.kts` and build again. FM is not affected.
- Playing YouTube outside YouTube's apps is against YouTube's terms. It's fine for family use, but it can break.
- Not yet tried on a real phone. The Tamil word matching gives the same results as the Pi version.
