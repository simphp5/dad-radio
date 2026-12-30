/*
  FM Box handheld remote  (Seeed XIAO ESP32S3 + PDM mic module + 10 buttons + 3 AA alkaline cells)

  - 9 buttons, each between a pin and GND (internal pull-ups).
  - 10th button, TODAY (time, dates, festival, weather): no free pin can wake the board, so it pulls PREV and NEXT low together
    through two 1N5819 diodes (stripes to the button), its other leg to GND. PREV + NEXT low at once = TODAY.
  - Hold YOUTUBE or TV: Dad waits for the radio's beep, then speaks to the remote. The mic module (Adafruit 3492) sends his voice
    to the radio: 3V to 3V3, GND and SEL to GND, CLK to D6, DAT to D7. It cannot carry phone calls: this board has only
    Bluetooth LE, and Android gives call sound only to classic Bluetooth headsets.
  - With the XIAO ESP32S3 Sense board instead, set ADDED_MIC to false: it has its own mic. Unplug its camera (3 mA in deep sleep,
    says Seeed) and leave its microSD slot empty (it shares D8, D9 and D10 with POWER, CALL and MSG).
  - Hold NEXT 1.5 s = save the YouTube video that is playing. Hold PREV 1.5 s = play the saved videos.
  - CALL: tap = answer (loudspeaker) or cut; hold 5 s while ringing = decline.  MSG: today's bank messages.
  - After 1 minute without a press it deep-sleeps to save the cells; any button wakes it. The press that woke it
    is kept and sent once the radio has reconnected. To change the time, edit SLEEP_AFTER_MS.
  - Power: 3 x AA alkaline -> 1N5819 diode (stripe to the board) -> 5V pin, minus -> GND. Never the BAT pads.

  Arduino IDE: board "XIAO_ESP32S3", esp32 core by Espressif 3.x (not 4.x, its Bluetooth API differs), Tools > PSRAM: "OPI PSRAM".

  BLE protocol (the box's remote_ble.py is the other side):
    Service  6e400001-b5a3-f393-e0a9-e50e24dcca9e
    Buttons  6e400002-...  notify 2 bytes [event, button]
             event: 1 = tap, 2 = hold start (voice starts), 3 = hold end (voice ends), 4 = long press (5 s: power, call; 1.5 s: prev, next)
             button: 0 prev, 1 next, 2 youtube, 3 tv, 4 vol-, 5 vol+, 6 power, 7 call, 8 messages, 9 today
    Audio    6e400003-...  notify mu-law bytes, 16 kHz mono, only between hold start and hold end, only if REMOTE_MIC
*/
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>
#include <ESP_I2S.h>
#include "driver/rtc_io.h"

#define SVC_UUID   "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
#define BTN_UUID   "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
#define AUDIO_UUID "6e400003-b5a3-f393-e0a9-e50e24dcca9e"

// XIAO pins D0..D5, D8, D9, D10 (GPIO 1-9, all can wake from deep sleep)
const int NB = 9;
const int PINS[NB] = {1, 2, 3, 4, 5, 6, 7, 8, 9};   // prev, next, youtube, tv, vol-, vol+, power, call, messages
enum { B_PREV, B_NEXT, B_YT, B_TV, B_VDN, B_VUP, B_PWR, B_CALL, B_MSG, B_TODAY };
enum { EV_TAP = 1, EV_HOLD_START = 2, EV_HOLD_END = 3, EV_LONG = 4 };

const uint32_t HOLD_MS = 400, LONG_MS = 5000, SAVE_MS = 1500, REPEAT_MS = 300, SLEEP_AFTER_MS = 60UL * 1000;
const bool REMOTE_MIC = true;        // false: no mic on the remote
const bool ADDED_MIC = true;         // PDM mic module on D6 and D7; false: the Sense board's own mic

I2SClass i2s;
BLECharacteristic *btnChar, *audioChar;
BLE2902 *btnCccd, *audioCccd;
volatile bool connected = false;
uint32_t lastActivity = 0;

bool todayDown = false;              // PREV and NEXT are both low (or were, and are not both released yet)
struct Btn { bool down; uint32_t since; bool holdSent; uint32_t lastRepeat; } btn[NB];

// events not delivered yet (e.g. the press that woke the remote), sent in order once the box is listening
uint8_t pending[16][2]; int pendingN = 0;
uint32_t lastTry = 0;
bool delivered;                      // result of the last notify, set by ButtonCB

class ServerCB : public BLEServerCallbacks {
  void onConnect(BLEServer *s) { connected = true; }
  void onDisconnect(BLEServer *s) {
    connected = false;
    btnCccd->setNotifications(false);                         // the box must subscribe again after reconnecting
    audioCccd->setNotifications(false);
    BLEDevice::startAdvertising();
  }
};

class ButtonCB : public BLECharacteristicCallbacks {
  void onStatus(BLECharacteristic *c, Status s, uint32_t code) {
    delivered = (s == SUCCESS_NOTIFY || s == SUCCESS_INDICATE);   // fails until the box has subscribed
  }
};

bool deliver(uint8_t ev, uint8_t b) {
  if (!connected) return false;
  uint8_t msg[2] = {ev, b};
  delivered = true;
  btnChar->setValue(msg, 2);
  btnChar->notify();
  return delivered;
}

void sendEvent(uint8_t ev, uint8_t b) {
  if (pendingN == 0 && deliver(ev, b)) return;
  // Still connecting and Dad presses again: a second tap would undo the first (answer, then cut), so keep only one.
  if (ev == EV_TAP && b != B_PREV && b != B_NEXT && b != B_VDN && b != B_VUP)
    for (int k = 0; k < pendingN; k++) if (pending[k][0] == EV_TAP && pending[k][1] == b) return;
  if (pendingN < 16) { pending[pendingN][0] = ev; pending[pendingN][1] = b; pendingN++; }
}

void flushPending() {
  if (!pendingN || !connected || millis() - lastTry < 50) return;
  lastTry = millis();
  while (pendingN && deliver(pending[0][0], pending[0][1])) {
    pendingN--;
    memmove(pending[0], pending[1], pendingN * 2);
  }
}

uint8_t muLaw(int16_t s) {           // G.711 mu-law encoder
  const int BIAS = 0x84, CLIP = 32635;
  int sign = (s >> 8) & 0x80;
  if (sign) s = -s;
  if (s > CLIP) s = CLIP;
  s += BIAS;
  int exp = 7;
  for (int mask = 0x4000; (s & mask) == 0 && exp > 0; exp--, mask >>= 1) {}
  int mant = (s >> (exp + 3)) & 0x0F;
  return ~(sign | (exp << 4) | mant);
}

bool recording() { return btn[B_YT].holdSent && btn[B_YT].down || btn[B_TV].holdSent && btn[B_TV].down; }

void streamAudio() {
  static int16_t pcm[240];
  static uint8_t out[240];
  size_t got = i2s.readBytes((char *)pcm, sizeof(pcm)) / 2;
  if (!connected || pendingN || got == 0) return;              // the box must see HOLD_START first
  for (size_t i = 0; i < got; i++) out[i] = muLaw(pcm[i] * 4);   // *4 = mic gain
  audioChar->setValue(out, got);
  audioChar->notify();
}

void goToSleep() {
  uint64_t mask = 0;
  for (int i = 0; i < NB; i++) {
    mask |= 1ULL << PINS[i];
    rtc_gpio_pullup_en((gpio_num_t)PINS[i]);
    rtc_gpio_pulldown_dis((gpio_num_t)PINS[i]);
  }
  esp_sleep_enable_ext1_wakeup(mask, ESP_EXT1_WAKEUP_ANY_LOW);
  esp_deep_sleep_start();
}

void setup() {
  uint64_t woke = esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_EXT1 ? esp_sleep_get_ext1_wakeup_status() : 0;
  for (int i = 0; i < NB; i++) {
    rtc_gpio_deinit((gpio_num_t)PINS[i]);                     // back to a normal input after deep sleep
    pinMode(PINS[i], INPUT_PULLUP);
  }

  if (REMOTE_MIC) {
    if (ADDED_MIC) i2s.setPinsPdmRx(43, 44);                  // clock D6, data D7
    else i2s.setPinsPdmRx(42, 41);                            // the Sense board's own mic
    i2s.begin(I2S_MODE_PDM_RX, 16000, I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_MONO);
  }

  BLEDevice::init("FMBox-Remote");
  BLEDevice::setMTU(247);
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new ServerCB());
  BLEService *svc = server->createService(SVC_UUID);
  btnChar = svc->createCharacteristic(BTN_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  btnChar->addDescriptor(btnCccd = new BLE2902());
  btnChar->setCallbacks(new ButtonCB());
  audioChar = svc->createCharacteristic(AUDIO_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  audioChar->addDescriptor(audioCccd = new BLE2902());
  svc->start();
  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SVC_UUID);
  BLEDevice::startAdvertising();
  lastActivity = millis();

  // TODAY pulls PREV and NEXT low together
  const uint64_t both = 1ULL << PINS[B_PREV] | 1ULL << PINS[B_NEXT];
  if ((woke & both) == both) {
    woke &= ~both;
    todayDown = true;
    sendEvent(EV_TAP, B_TODAY);
  }
  // The press that woke the remote: if it is already over, send it as a tap. If still held, count it from the wake-up.
  for (int i = 0; i < NB; i++) {
    if (!(woke >> PINS[i] & 1)) continue;
    if (digitalRead(PINS[i]) == HIGH) { sendEvent(EV_TAP, i); continue; }
    btn[i] = {true, 0, false, lastActivity};
    if (i == B_VDN || i == B_VUP) sendEvent(EV_TAP, i);
  }
}

void loop() {
  uint32_t now = millis();
  bool prev = digitalRead(PINS[B_PREV]) == LOW, next = digitalRead(PINS[B_NEXT]) == LOW;
  if (prev && next && !todayDown) {                           // TODAY: acts at once, and is not a PREV or NEXT press
    todayDown = true;
    btn[B_PREV].down = btn[B_NEXT].down = false;
    sendEvent(EV_TAP, B_TODAY);
  } else if (!prev && !next) todayDown = false;
  if (todayDown) lastActivity = now;

  for (int i = 0; i < NB; i++) {
    if (todayDown && (i == B_PREV || i == B_NEXT)) continue;
    bool d = digitalRead(PINS[i]) == LOW;
    Btn &b = btn[i];
    if (d && !b.down) {                                       // pressed
      b.down = true; b.since = now; b.holdSent = false; b.lastRepeat = now;
      lastActivity = now;
      if (i == B_VDN || i == B_VUP) sendEvent(EV_TAP, i);      // volume acts at once
    } else if (d && b.down) {                                 // still held
      uint32_t held = now - b.since;
      if ((i == B_YT || i == B_TV) && !b.holdSent && held >= HOLD_MS) { b.holdSent = true; sendEvent(EV_HOLD_START, i); }
      if ((i == B_PWR || i == B_CALL) && !b.holdSent && held >= LONG_MS) { b.holdSent = true; sendEvent(EV_LONG, i); }
      if ((i == B_PREV || i == B_NEXT) && !b.holdSent && held >= SAVE_MS) { b.holdSent = true; sendEvent(EV_LONG, i); }
      if ((i == B_VDN || i == B_VUP) && held >= HOLD_MS && connected && !pendingN && now - b.lastRepeat >= REPEAT_MS) { b.lastRepeat = now; sendEvent(EV_TAP, i); }
      lastActivity = now;
    } else if (!d && b.down) {                                // released
      b.down = false;
      if (b.holdSent && (i == B_YT || i == B_TV)) sendEvent(EV_HOLD_END, i);
      else if (!b.holdSent && i != B_VDN && i != B_VUP) sendEvent(EV_TAP, i);
      b.holdSent = false;
    }
  }

  flushPending();

  if (REMOTE_MIC && recording()) streamAudio();
  else delay(10);

  if (now - lastActivity > SLEEP_AFTER_MS) goToSleep();
}
