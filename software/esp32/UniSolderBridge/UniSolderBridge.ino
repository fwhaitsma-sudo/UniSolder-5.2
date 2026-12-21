// UniSolder Bluetooth bridge for an ESP32 (ESP32-WROOM-32 dev board).
// Transparent link: Bluetooth Classic (SPP) <-> UART2 to the station, behind a PIN.
//   ESP GPIO16 (RX2) <- station UART2 TX (PIC pin 32)
//   ESP GPIO17 (TX2) -> station UART2 RX (PIC pin 31)
// The framing (0x7E, 64 bytes, CRC-8) is handled by the station and the phone; the bridge only moves bytes.
// Bluetooth pairing itself is "just works" (the precompiled Arduino core has no legacy PIN support), so the
// bridge asks for a PIN: after a phone connects, nothing is passed in either direction until the phone has sent
// the line "PIN:<pin>\n". Answers: "OK\n", "NO\n" (wrong, the link is closed) or "LOCK\n" (too many wrong tries).
// The PIN is 0000 until it is changed from the app (stored in the ESP32 flash).
// Optional Wi-Fi telemetry; disabled by default.
#include "BluetoothSerial.h"
#include <Preferences.h>
#include <WiFi.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include "WifiConfig.h"

static const char *BT_NAME = "UniSolder";
static const char *DEFAULT_PIN = "0000";   // used until the PIN is changed from the app; flashing the full file again resets it
static const int MAX_TRIES = 5;                 // wrong PINs in a row before the link is locked
static const unsigned long LOCK_MS = 60000;     // lock time

BluetoothSerial SerialBT;
Preferences prefs;
static String pin;
static uint8_t buf[256];
static bool unlocked = false;
static bool hadClient = false;
static char line[24];
static int lineLen = 0;
static int tries = 0;
static bool locked = false;
static int frameLeft = 0;
static bool inCtrl = false;
static char ctrl[24];
static int ctrlLen = 0;
static unsigned long lastByte = 0;
static unsigned long lockStart = 0;

// Read-only observer of station frames. Never forwards HTTP commands to UART.
static WebServer web(80);
static bool webStarted = false, mdnsStarted = false;
static bool wifiActive() { return WIFI_ENABLED && WIFI_SSID[0]; }
static uint8_t rxFrame[66];
static size_t rxCount = 0;
static unsigned long sampleAt = 0, keepAt = 0, rxAt = 0;
static bool haveSample = false;
static float tipTemp = 0, setTemp = 0, duty = 0;
static uint8_t crc8(const uint8_t *p) {
  uint8_t c = 0;
  for (int i = 0; i < 64; ++i) {
    c ^= p[i];
    for (int j = 0; j < 8; ++j) c = (c & 0x80) ? (c << 1) ^ 7 : c << 1;
  }
  return c;
}
static void observe(uint8_t b) {
  if (rxCount && millis() - rxAt > 200) rxCount = 0;
  rxAt = millis();
  if (!rxCount && b != 0x7E) return;
  rxFrame[rxCount++] = b;
  if (rxCount != sizeof(rxFrame)) return;
  const uint8_t *p = rxFrame + 1;
  if (crc8(p) == rxFrame[65]) {
    if (p[0] == 3) {
      setTemp = p[3] * 2.0f;
      tipTemp = p[4] * 0.5f + p[5] * 128.0f;
      duty = (p[32] + p[33] * 256) / 128.0f;
      sampleAt = millis(); haveSample = true;
    }
    rxCount = 0;
  } else {
    size_t i = 1;
    while (i < rxCount && rxFrame[i] != 0x7E) ++i;
    memmove(rxFrame, rxFrame + i, rxCount - i); rxCount -= i;
  }
}
static void drainStation() {
  if (!wifiActive()) { while (Serial2.available()) Serial2.read(); return; }
  for (int i = 0; i < 256 && Serial2.available(); ++i) observe((uint8_t)Serial2.read());
}
static void wifiSetup() {
  if (!WIFI_ENABLED || !WIFI_SSID[0]) return;
  WiFi.persistent(false);
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  web.on("/api/status", HTTP_GET, []() {
    web.sendHeader("Cache-Control", "no-store");
    if (!haveSample || millis() - sampleAt > 3000) {
      web.send(200, "application/json", "{\"valid\":false}"); return;
    }
    char json[160];
    snprintf(json, sizeof(json), "{\"valid\":true,\"temperature\":%.1f,\"setpoint\":%.1f,\"duty\":%.2f}", tipTemp, setTemp, duty);
    web.send(200, "application/json", json);
  });
  web.on("/", HTTP_GET, []() {
    web.send(200, "text/html", R"HTML(<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><title>UniSolder</title><style>body{font:20px system-ui;max-width:32rem;margin:3rem auto;padding:1rem}strong{font-size:3rem}</style><h1>UniSolder</h1><p id="status">Waiting for telemetry</p><strong id="temp">--</strong><p id="set"></p><script>async function update(){try{const r=await fetch('/api/status',{cache:'no-store'});const d=await r.json();document.getElementById('status').textContent=d.valid?'Live':'No fresh data';document.getElementById('temp').textContent=d.valid?d.temperature+' °C':'--';document.getElementById('set').textContent=d.valid?'Setpoint: '+d.setpoint+' °C | Duty: '+d.duty+'%':'';}catch(e){document.getElementById('status').textContent='Disconnected';document.getElementById('temp').textContent='--';document.getElementById('set').textContent='';}setTimeout(update,1000)}update()</script>)HTML");
  });
}
static void wifiLoop() {
  if (!WIFI_ENABLED || !WIFI_SSID[0]) return;
  if (WiFi.status() != WL_CONNECTED) {
    if (webStarted) { web.stop(); webStarted = false; }
    if (mdnsStarted) { MDNS.end(); mdnsStarted = false; }
    return;
  }
  if (!webStarted) { web.begin(); webStarted = true; mdnsStarted = MDNS.begin("unisolder"); if (mdnsStarted) MDNS.addService("http", "tcp", 80); }
  web.handleClient();
}

static void checkLine() {
  line[lineLen] = 0;
  lineLen = 0;
  if (locked && millis() - lockStart < LOCK_MS) {
    SerialBT.print("LOCK\n");
    delay(50);
    SerialBT.disconnect();
    return;
  }
  locked = false;
  String expected = String("PIN:") + pin;
  if (expected.equals(line)) {
    unlocked = true;
    tries = 0;
    SerialBT.print("OK\n");
    return;
  }
  if (++tries >= MAX_TRIES) {
    locked = true;
    lockStart = millis();
    tries = 0;
  }
  SerialBT.print("NO\n");
  delay(50);
  SerialBT.disconnect();
}

static void handleControl() {
  ctrl[ctrlLen] = 0;
  ctrlLen = 0;
  if (strncmp(ctrl, "SETPIN:", 7) == 0) {
    const char *p = ctrl + 7;
    int n = strlen(p);
    bool ok = n >= 4 && n <= 8;
    for (int i = 0; i < n; i++) if (p[i] < '0' || p[i] > '9') ok = false;
    if (ok) {
      pin = String(p);
      prefs.putString("pin", pin);
      SerialBT.print("OK\n");
      return;
    }
  }
  SerialBT.print("NO\n");
}

void setup() {
  prefs.begin("bridge", false);
  pin = prefs.getString("pin", DEFAULT_PIN);
  Serial.begin(115200);                                  // USB debug only; unused when installed in the station
  Serial2.setRxBufferSize(1024);
  Serial2.begin(115200, SERIAL_8N1, 16, 17);
  SerialBT.begin(BT_NAME);
  wifiSetup();
  pinMode(2, OUTPUT);                                    // on-board LED: on while a phone is connected and unlocked
}

void loop() {
  bool client = SerialBT.hasClient();
  if (client != hadClient) {                             // a phone connected or left: lock again, drop old bytes
    hadClient = client;
    unlocked = false;
    lineLen = 0;
    frameLeft = 0;
    inCtrl = false;
    while (SerialBT.available()) SerialBT.read();
    drainStation();
  }
  if (!client) {
    drainStation();
  } else if (!unlocked) {
    while (SerialBT.available() && !unlocked) {
      int b = SerialBT.read();
      if (b == '\n') checkLine();
      else if (b != '\r' && lineLen < (int)sizeof(line) - 1) line[lineLen++] = (char)b;
      else if (b != '\r') lineLen = 0;
    }
    drainStation();          // nothing goes to a phone that has not given the PIN
  } else {
    // phone -> station. Frames (0x7E + 64 bytes + CRC = 66 bytes) pass untouched. Outside a frame a line
    // "#SETPIN:<4 to 8 digits>\n" changes the PIN; any other stray byte is dropped.
    while (SerialBT.available()) {
      int b = SerialBT.read();
      lastByte = millis();
      if (frameLeft > 0) { Serial2.write((uint8_t)b); frameLeft--; }
      else if (inCtrl) {
        if (b == '\n') { inCtrl = false; handleControl(); }
        else if (b != '\r' && ctrlLen < (int)sizeof(ctrl) - 1) ctrl[ctrlLen++] = (char)b;
        else if (b != '\r') inCtrl = false;
      }
      else if (b == 0x7E) { Serial2.write((uint8_t)b); frameLeft = 65; }
      else if (b == '#') { inCtrl = true; ctrlLen = 0; }
    }
    if ((frameLeft > 0 || inCtrl) && millis() - lastByte > 200) { frameLeft = 0; inCtrl = false; }   // cut-off frame
    int n = Serial2.available();
    if (n > 0) {
      if (n > (int)sizeof(buf)) n = sizeof(buf);
      n = Serial2.readBytes(buf, n);
      if (wifiActive()) for (int i = 0; i < n; ++i) observe(buf[i]);
      SerialBT.write(buf, n);
    }
  }
  // Only generate the documented no-op when no Bluetooth client owns the link.
  if (!client && !SerialBT.hasClient() && webStarted && WiFi.status() == WL_CONNECTED && millis() - keepAt >= 1000) {
    uint8_t noop[66] = {0x7E}; // zero payload has zero CRC
    Serial2.write(noop, sizeof(noop));
    keepAt = millis();
  }
  wifiLoop();
  digitalWrite(2, (client && unlocked) ? HIGH : LOW);
  delay(1);
}
