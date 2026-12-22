/*
  FM Box charger switch: keeps the old radio phone between 30% and 80% battery.

  Board : ESP32-C3 SuperMini (or any ESP32-C3), Arduino "esp32 by Espressif" 3.x, board "ESP32C3 Dev Module",
          USB CDC On Boot: Enabled.
  Relay : 1-channel 5 V relay module (with transistor/optocoupler, 3.3 V input OK).

  Wiring (all low voltage, 5 V USB only, no cable cutting):
    IN : USB Type-C female breakout (6-pin, with 5.1k resistors), fed by a 5 V 2 A phone charger
    OUT: USB-A female breakout; the phone's own charging cable plugs in here
    USB-C VBUS -> relay COM;  relay NC -> USB-A VBUS
    USB-C VBUS -> ESP32-C3 "5V" pin and relay VCC
    All GNDs joined (USB-C, USB-A, ESP32-C3, relay)
    ESP32-C3 GPIO 3 -> relay IN
    On the USB-A board join D- and D+ together, so the phone sees a wall charger and charges fast.
    (NC = "normally closed": with the relay OFF the phone charges. So if this board fails, the phone still charges.)

  Bluetooth LE name "FMBox-Charger".
    Service 6e400010-b5a3-f393-e0a9-e50e24dcca9e
    Switch  6e400011-...  write 1 byte: 1 = charge, 0 = stop charging
  Safety: if the phone sends nothing for 15 minutes, charging goes back ON.
  The on-board LED (GPIO 8, on when LOW) is lit while charging is stopped.
*/
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>

#define SVC_UUID    "6e400010-b5a3-f393-e0a9-e50e24dcca9e"
#define SWITCH_UUID "6e400011-b5a3-f393-e0a9-e50e24dcca9e"
const int RELAY_PIN = 3;
const int LED_PIN = 8;
const bool RELAY_ACTIVE_HIGH = true;          // set false if your relay module switches on a LOW input
const uint32_t FAILSAFE_MS = 15UL * 60 * 1000;

volatile uint32_t lastCmd = 0;
volatile bool charging = true;

void setCharging(bool on) {
  charging = on;
  bool relayOn = !on;                         // relay energised = 5 V cut = not charging
  digitalWrite(RELAY_PIN, relayOn == RELAY_ACTIVE_HIGH ? HIGH : LOW);
  digitalWrite(LED_PIN, relayOn ? LOW : HIGH);
  Serial.printf("charging %s\n", on ? "ON" : "OFF");
}

class SwitchCB : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    String v = c->getValue();
    if (v.length() < 1) return;
    lastCmd = millis();
    setCharging(v[0] != 0);
  }
};

class ServerCB : public BLEServerCallbacks {
  void onDisconnect(BLEServer *s) override { BLEDevice::startAdvertising(); }
};

void setup() {
  Serial.begin(115200);
  pinMode(RELAY_PIN, OUTPUT);
  pinMode(LED_PIN, OUTPUT);
  setCharging(true);

  BLEDevice::init("FMBox-Charger");
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new ServerCB());
  BLEService *svc = server->createService(SVC_UUID);
  BLECharacteristic *sw = svc->createCharacteristic(SWITCH_UUID,
      BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_READ);
  sw->setCallbacks(new SwitchCB());
  svc->start();
  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SVC_UUID);
  BLEDevice::startAdvertising();
  lastCmd = millis();
}

void loop() {
  if (!charging && millis() - lastCmd > FAILSAFE_MS) {
    Serial.println("no word from the phone: charging back ON (safety)");
    setCharging(true);
  }
  delay(1000);
}
