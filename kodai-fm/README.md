# Kodai FM

Small Android app (8.0 and newer): when a Bluetooth speaker connects, it plays Akashvani Kodaikanal live.
When the speaker disconnects, it stops.

Set up once on the phone: install, open, tap the numbered buttons (Bluetooth permission, battery, and on Redmi also
Autostart). Without Autostart, MIUI does not wake the app when Bluetooth connects.

- `BluetoothReceiver` is woken by Android on a Bluetooth connection and starts `FmService`.
- `FmService` waits until sound really goes to Bluetooth, then plays. It retries when the internet drops, and looks up
  the station's address again in the codito/akashvani list if it stops working.
- The stream is about 135 MB per hour (measured 1 January 2027; it carries a video track too).
- Do not use it on the same phone as Dad's radio (`radio-phone/`): both would play together.

Build: `./gradlew assembleDebug`. Tests: `./gradlew testDebugUnitTest`.
