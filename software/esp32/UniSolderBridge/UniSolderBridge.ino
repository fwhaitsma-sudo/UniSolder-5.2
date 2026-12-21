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
#include <WebSocketsServer.h>
#include <atomic>
#include <esp_timer.h>
#include <esp_ota_ops.h>
#include <mbedtls/sha256.h>
#include <WebServer.h>
#include <ESPmDNS.h>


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
static char ctrl[224];
static int ctrlLen = 0;
static unsigned long lastByte = 0;
static unsigned long lockStart = 0;

// Read-only observer of station frames. Never forwards HTTP commands to UART.
static WebServer web(80);
static bool webStarted = false, mdnsStarted = false;
static struct { char ssid[33]; char key[64]; uint8_t enabled; } network = {};
static bool wifiActive() { return network.enabled && network.ssid[0]; }
static bool replyPending = false, configError = false;
static unsigned long retryAt = 0;
static uint8_t rxFrame[66];
static size_t rxCount = 0;
static uint32_t sampleSeq=0;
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
      sampleAt = millis(); haveSample = true; ++sampleSeq;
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
// A paired, PIN-unlocked phone authorizes one exact file for 3 minutes.
static const char bridgeVersion[] = "US52C-OTA-1.2";
static uint8_t expectedHash[32];
static bool armed=false, writing=false, installed=false;
static uint32_t armedAt=0, rebootAt=0;
static esp_ota_handle_t otaHandle;
static const esp_partition_t *targetSlot=nullptr;
static size_t received=0;
static mbedtls_sha256_context digest;
static bool authorized() {
  return armed && unlocked && SerialBT.hasClient() && millis()-armedAt < 180000;
}
static void cancelUpload() {
  if (writing) {
    esp_ota_abort(otaHandle);
    mbedtls_sha256_free(&digest);
    writing=false;
  }
  armed=false;
}
static bool authorizeFile(const char *hex) {
  cancelUpload();
  if (strlen(hex)!=64 || !wifiActive() || WiFi.status()!=WL_CONNECTED || installed) return false;
  const char *digits="0123456789abcdef";
  for (int i=0;i<32;i++) {
    const char *a=strchr(digits,hex[i*2]), *b=strchr(digits,hex[i*2+1]);
    if (!a || !b) return false;
    expectedHash[i]=(a-digits)*16+(b-digits);
  }
  armedAt=millis();
  armed=true;
  return true;
}
static void uploadChunk() {
  HTTPUpload &u=web.upload();
  if (!authorized()) { cancelUpload(); return; }
  if (u.status==UPLOAD_FILE_START) {
    targetSlot=esp_ota_get_next_update_partition(nullptr);
    if (writing || !targetSlot || u.name!="firmware" || !u.filename.endsWith(".bin") ||
        u.filename.endsWith(".merged.bin")) { cancelUpload(); return; }
    received=0;
    return;
  }
  if (u.status==UPLOAD_FILE_WRITE) {
    if (!targetSlot || !u.currentSize || received+u.currentSize>targetSlot->size) { cancelUpload(); return; }
    if (!writing) {
      if (u.buf[0]!=0xe9 || esp_ota_begin(targetSlot,OTA_WITH_SEQUENTIAL_WRITES,&otaHandle)!=ESP_OK) {
        cancelUpload(); return;
      }
      writing=true;
      mbedtls_sha256_init(&digest);
      if (mbedtls_sha256_starts(&digest,0)) { cancelUpload(); return; }
    }
    if (mbedtls_sha256_update(&digest,u.buf,u.currentSize) ||
        esp_ota_write(otaHandle,u.buf,u.currentSize)!=ESP_OK) { cancelUpload(); return; }
    received+=u.currentSize;
    return;
  }
  if (u.status!=UPLOAD_FILE_END || !writing) { cancelUpload(); return; }
  uint8_t actual[32];
  if (mbedtls_sha256_finish(&digest,actual) || memcmp(actual,expectedHash,32) ||
      received!=u.totalSize || !authorized()) { cancelUpload(); return; }
  mbedtls_sha256_free(&digest);
  writing=armed=false;
  if (esp_ota_end(otaHandle)==ESP_OK && esp_ota_set_boot_partition(targetSlot)==ESP_OK) {
    installed=true;
    rebootAt=millis();
  }
}
static void otaRoutes() {
  web.on("/update",HTTP_GET,[](){
    web.sendHeader("Cache-Control","no-store");
    if (!authorized()) { web.send(403,"text/plain","Select the OTA binary in the Bluetooth app first."); return; }
    web.send(200,"text/html",R"WEB(<meta name="viewport" content="width=device-width,initial-scale=1"><h2>UniSolder ESP32 update</h2>Keep power on and Bluetooth connected. Select the same OTA file.<form method="post" enctype="multipart/form-data"><input type="file" name="firmware" accept=".bin" required><button>Install and restart</button></form>)WEB");
  });
  web.on("/update",HTTP_POST,[](){
    cancelUpload();
    web.send(installed?200:403,"text/plain",installed?"Verified. Restarting bridge.":"Rejected. Authorize the correct OTA file again.");
  },uploadChunk);
}

static bool scanning=false;
static int scanIndex=0;
static uint32_t scanAt=0;
static void finishScan() {
  scanning=false;
  WiFi.scanDelete();
  if (!wifiActive()) WiFi.mode(WIFI_OFF);
}
static void scanTick() {
  if (!scanning) return;
  if (!unlocked) { finishScan(); return; }
  int n=WiFi.scanComplete();
  if (n==WIFI_SCAN_RUNNING && millis()-scanAt<15000) return;
  uint8_t f[66]={0x7e,0xfe,'W','S'};
  while (scanIndex<n) {
    int i=scanIndex++;
    String name=WiFi.SSID(i);
    if (!name.length() || name.length()>32) continue;
    f[4]=1;
    f[5]=(int8_t)WiFi.RSSI(i);
    f[6]=(uint8_t)WiFi.encryptionType(i);
    f[7]=name.length();
    memcpy(f+8,name.c_str(),name.length());
    break;
  }
  if (!f[4]) { f[4]=n<0?3:2; finishScan(); }
  f[65]=crc8(f+1);
  SerialBT.write(f,sizeof(f));
}

static void formatStatus(char *json) {
    bool live = haveSample && millis()-sampleAt <= 3000;
    char data[128] = {};
    if (live) snprintf(data,sizeof(data),",\"temperature\":%.1f,\"setpoint\":%.1f,\"duty\":%.2f",tipTemp,setTemp,duty);

    snprintf(json,320,"{\"seq\":%lu,\"valid\":%s,\"version\":\"%s\",\"uptime\":%lu,\"bt\":%s,\"rssi\":%d%s}",
      (unsigned long)sampleSeq,live?"true":"false",bridgeVersion,(unsigned long)(esp_timer_get_time()/1000000),
      unlocked && SerialBT.hasClient()?"true":"false",(int)WiFi.RSSI(),data);
}

// Keep socket writes off the Bluetooth/UART loop. A slow connection gets
// the most recent sample, without building an unbounded queue.
static QueueHandle_t streamQueue=nullptr;
static std::atomic<bool> streaming(false);
static void streamWorker(void *) {
  static WebSocketsServer ws(81);
  bool running=false;
  char message[320];
  for (;;) {
    if (!streaming.load()) {
      if (running) { ws.close(); running=false; }
      vTaskDelay(pdMS_TO_TICKS(40));
      continue;
    }
    if (!running) { ws.begin(); running=true; }
    ws.loop();
    if (xQueueReceive(streamQueue,message,0)==pdTRUE) ws.broadcastTXT(message);
    vTaskDelay(pdMS_TO_TICKS(5));
  }
}
static void publishStatus() {
  if (!streamQueue) return;
  static uint32_t lastSeq=0, sentAt=0;
  uint32_t elapsed=millis()-sentAt;
  if (elapsed<90 || (sampleSeq==lastSeq && elapsed<1000)) return;
  char message[320]={};
  formatStatus(message);
  xQueueOverwrite(streamQueue,message);
  sentAt=millis();
  lastSeq=sampleSeq;
}

static void wifiSetup() {
  otaRoutes();
  streamQueue=xQueueCreate(1,320);
  if (streamQueue && xTaskCreate(streamWorker,"ws",6144,nullptr,1,nullptr)!=pdPASS) {
    vQueueDelete(streamQueue);
    streamQueue=nullptr;
  }
  WiFi.persistent(false);

  web.on("/api/status", HTTP_GET, []() {
    web.sendHeader("Cache-Control", "no-store");
    char json[320];
    formatStatus(json);
    web.send(200,"application/json",json);
  });
  web.on("/",HTTP_GET,[](){
    web.sendHeader("Cache-Control","no-store");
    web.send_P(200,"text/html; charset=utf-8",R"HTML(<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>UniSolder · Monitor</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#090b0e;color:#f5f6f7;font:15px system-ui,sans-serif;font-variant-numeric:tabular-nums;color-scheme:dark}
main{width:min(100%,960px);margin:auto;padding:16px}
header,.row,footer,summary{display:flex;align-items:center;justify-content:space-between;gap:8px}
header{margin:4px 0 20px}b{font-size:21px;letter-spacing:-.7px}b span,.gold{color:#ffb454}
#status{margin-left:auto;font-size:13px;border-radius:20px;padding:5px 11px;background:#282c33}
#status.live{background:#10312c;color:#68e0bc}
details{position:relative}summary{cursor:pointer;min-height:40px;padding:0 10px;background:#191e24;border-radius:10px;font-size:13px}summary::-webkit-details-marker{display:none}
aside{position:absolute;z-index:2;right:0;top:46px;background:#222933;padding:18px;border-radius:12px;width:245px;box-shadow:0 12px 30px #0009}
a{color:#7edcff}p{margin:10px 0;color:#c4cbd3}
section{min-width:0;background:#13171c;border:1px solid #252a32;border-radius:18px;margin:12px 0;padding:18px}
small,footer,aside,.key{font-size:13px;color:#aab4c0}strong{font-size:clamp(23px,5vw,36px);display:block;font-weight:550;letter-spacing:-1px}
#temp{font-size:clamp(54px,14vw,86px);letter-spacing:-3px;line-height:1.16;color:#ffb454;margin:4px 0 18px}
.metrics{display:grid;grid-template-columns:1fr 1fr;gap:20px;border-top:1px solid #30353c;padding-top:14px}
meter{width:100%}#bar{height:5px;background:#323740;border-radius:4px;margin-top:8px;overflow:hidden}#fill{width:0;height:100%;background:#67d8bd}
h2{font-size:16px;font-weight:550;margin:0}.key{display:flex;gap:18px;margin:10px 0}.blue{color:#82c7ff}
canvas{display:block;width:100%;height:175px}#power{height:100px;margin-top:12px}
footer{flex-wrap:wrap;padding:6px 3px}footer span{white-space:nowrap}#info{border-top:1px solid #272e37;margin-top:8px;padding-top:14px}
@media(min-width:730px){main{padding:30px}.grid{display:grid;grid-template-columns:35% 1fr;gap:16px}.hero{grid-row:span 2;display:flex;flex-direction:column;justify-content:center}.metrics{grid-template-columns:1fr}#temp{font-size:clamp(44px,6.1vw,58px)}section{margin:0}footer{margin-top:14px}}
@media(max-width:370px){main{padding:10px}section{padding:13px}b{font-size:18px}}
</style>
<main><header><b>Uni<span>Solder</span></b><span id="status">Waiting</span><details><summary>Settings</summary><aside>ESP32 bridge<p>Authorize the OTA file over Bluetooth in the Android app first.</p><a href="/update">Firmware update →</a></aside></details></header>
<div class="grid">
<section class="hero"><small>Tip temperature</small><strong id="temp">—</strong>
<div class="metrics"><div><small>Setpoint</small><strong id="set">—</strong></div>
<div><small>Heater duty</small><strong id="duty">—</strong><div id="bar"><div id="fill"></div></div></div></div></section>
<section><div class="row"><h2>Temperature</h2><small>60 s · °C</small></div>
<div class="key"><span class="gold">━ Tip</span><span class="blue">┄ Setpoint</span></div><canvas id="heat" aria-label="Tip and setpoint history"></canvas></section>
<section><div class="row"><h2>Heater duty</h2><small>60 s · %</small></div><canvas id="power" aria-label="Heater duty history"></canvas></section></div>
<footer><span id="rate">Connecting…</span></footer><footer><span id="wifi">Wi-Fi —</span><span id="bt">Bluetooth —</span></footer>
<footer id="info"><span id="fw">ESP32</span><span id="up">Uptime —</span></footer></main>
<script>
const el=id=>document.getElementById(id),put=(id,v)=>el(id).textContent=v;
let points=[],boot=-1,lastSeq=-1,arrivals=[],transport='Connecting',lastDraw=0;
function plot(id,now){
 const c=el(id),w=c.clientWidth,h=c.clientHeight,r=devicePixelRatio||1;
 if(c.width!==Math.round(w*r)||c.height!==Math.round(h*r)){c.width=Math.round(w*r);c.height=Math.round(h*r)}
 const g=c.getContext('2d');g.setTransform(r,0,0,r,0,0);g.clearRect(0,0,w,h);
 const heat=id==='heat',vals=points.flatMap(p=>[p.temperature,p.setpoint]);
 const lo=heat&&vals.length?Math.max(0,Math.floor((Math.min(...vals)-10)/25)*25):0;
 const hi=heat?(vals.length?Math.max(lo+50,Math.ceil((Math.max(...vals)+10)/25)*25):500):100;
 const x=t=>34+(w-49)*(1+(t-now)/60000),y=v=>9+(h-32)*(hi-v)/(hi-lo);
 g.font='10px system-ui';g.fillStyle='#9ca9b9';g.strokeStyle='#303640';g.textAlign='right';
 for(let i=0;i<=2;i++){let v=lo+i*(hi-lo)/2;g.fillText(v,30,y(v)+4);g.beginPath();g.moveTo(34,y(v));g.lineTo(w-15,y(v));g.stroke()}
 g.textAlign='center';for(let i=0;i<=60;i+=15)g.fillText(i?'-'+i:'now',x(now-i*1000),h-3);
 function line(field,color,dash){
 g.strokeStyle=color;g.lineWidth=2;g.setLineDash(dash);g.beginPath();let last;
 for(const p of points){let X=x(p.t),Y=y(p[field]);if(!last||p.t-last>1800||p.gap)g.moveTo(X,Y);else g.lineTo(X,Y);last=p.t}
 g.stroke();g.setLineDash([]);let p=points.at(-1);if(p){g.fillStyle=color;g.beginPath();g.arc(x(p.t),y(p[field]),3,0,7);g.fill()}}
 if(heat){line('setpoint','#82c7ff',[5,4]);line('temperature','#ffb454',[])}else line('duty','#67d8bd',[])
}
let gap=true;
function render(d){
 const now=performance.now(),ok=d&&d.valid;
 put('status',ok?'● Live':d?'No data':'Offline');el('status').className=ok?'live':'';
 put('temp',ok?d.temperature.toFixed(1)+' °C':'—');put('set',ok?d.setpoint+' °C':'—');
 put('duty',ok?d.duty.toFixed(1)+'%':'—');el('fill').style.width=(ok?Math.min(100,d.duty):0)+'%';
 if(d){
 if(d.uptime<boot){points=[];lastSeq=-1;arrivals=[]}boot=d.uptime;
 put('wifi','Wi-Fi  '+d.rssi+' dBm');put('bt','Bluetooth  '+(d.bt?'connected':'inactive'));
 put('fw',d.version);put('up','Uptime  '+Math.floor(boot/3600)+'h '+Math.floor(boot/60)%60+'m '+boot%60+'s');
 }else{put('wifi','Wi-Fi —');put('bt','Bluetooth —');put('up','Uptime —')}
 if(ok && (d.seq===undefined || d.seq!==lastSeq)){
   points.push({...d,t:now,gap});arrivals.push(now);lastSeq=d.seq;gap=false
 }
 if(!ok)gap=true;
 if(!started){plot('heat',now);plot('power',now)}
}
let started=false,sock=null,attempt=0,lastMessage=0,retry=0,polling=false,lastPoll=-2000;
function animate(now){
 if(now-lastDraw>=32){
  lastDraw=now;
  while(points.length && now-points[0].t>60000)points.shift();
  while(arrivals.length && now-arrivals[0]>=5000)arrivals.shift();
  plot('heat',now);plot('power',now)
 }
 requestAnimationFrame(animate)
}
function connect(){
 attempt=performance.now();retry=attempt+10000;
 let ws;
 try{ws=new WebSocket('ws://'+location.hostname+':81/')}catch(e){return}
 sock=ws;
 ws.onmessage=e=>{
  if(sock!==ws)return;
  try{const d=JSON.parse(e.data);lastMessage=performance.now();transport='WebSocket';render(d)}catch(err){ws.close()}
 };
 ws.onclose=()=>{if(sock===ws){sock=null;lastMessage=0;gap=true;retry=performance.now()+8000}};
 ws.onerror=()=>ws.close()
}
async function fallback(){
 polling=true;lastPoll=performance.now();
 const ctrl=new AbortController(),timer=setTimeout(()=>ctrl.abort(),2200);
 try{
  const res=await fetch('/api/status',{cache:'no-store',signal:ctrl.signal});
  if(!res.ok)throw Error();
  const d=await res.json();
  if(!lastMessage){transport='HTTP';render(d)}
 }catch(e){if(!lastMessage){transport='Offline';render(null)}}
 finally{clearTimeout(timer);polling=false}
}
function check(){
 const now=performance.now();
 if(sock && now-(lastMessage||attempt)>3200){
  const old=sock;sock=null;old.close();lastMessage=0;gap=true;retry=now+8000;render(null)
 }
 if(!sock && now>=retry)connect();
 if(!lastMessage && (!sock||now-attempt>1300) && !polling && now-lastPoll>=1000)fallback();
 put('rate',transport+' · '+(arrivals.length/5).toFixed(1)+' Hz (5 s)')
}
function tick(){
 started=true;requestAnimationFrame(animate);check();setInterval(check,250)
}
tick()
</script></html>)HTML");
  });
}
static void wifiLoop() {
  if (!wifiActive()) return;
  if (WiFi.status() != WL_CONNECTED) {
    if (millis() - retryAt >= 30000) { retryAt = millis(); WiFi.reconnect(); }
    if (webStarted) { web.stop(); webStarted = false; }
    if (mdnsStarted) { MDNS.end(); mdnsStarted = false; }
    return;
  }
  if (!webStarted) { web.begin(); webStarted = true; mdnsStarted = MDNS.begin("unisolder"); if (mdnsStarted) MDNS.addService("http", "tcp", 80); }
  web.handleClient();
}

static void applyNetwork() {
  if (webStarted) { web.stop(); webStarted = false; }
  if (mdnsStarted) { MDNS.end(); mdnsStarted = false; }
  if (WiFi.getMode() != WIFI_OFF) WiFi.disconnect(true);
  if (!wifiActive()) return;
  retryAt = millis();
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.begin(network.ssid, network.key);
}

static bool decodeHex(const char *src, char *out, size_t minLen, size_t maxLen) {
  size_t n = strlen(src);
  if (n % 2 || n < minLen*2 || n > maxLen*2) return false;
  const char *digits = "0123456789abcdef";
  for (size_t i=0; i<n; i+=2) {
    const char *a = strchr(digits,src[i]), *b = strchr(digits,src[i+1]);
    if (!a || !b) return false;
    out[i/2] = (a-digits)*16 + (b-digits);
    if (!out[i/2]) return false;
  }
  out[n/2] = 0;
  return true;
}

static bool configureNetwork(char *arg) {
  if (!strcmp(arg,"STATUS")) return true;
  auto next = network;
  if (!strcmp(arg,"OFF")) next.enabled = 0;
  else if (!strcmp(arg,"ON") && next.ssid[0]) next.enabled = 1;
  else if (!strcmp(arg,"FORGET")) next = {};
  else if (!strncmp(arg,"SET:",4)) {
    char *sep = strchr(arg+4, ':');
    if (!sep) return false;
    *sep = 0;
    next = {};
    if (!decodeHex(arg+4,next.ssid,1,32) || !decodeHex(sep+1,next.key,8,63)) return false;
    next.enabled = 1;
  } else return false;
  if (prefs.putBytes("wifi", &next, sizeof(next)) != sizeof(next)) return false;
  network = next;
  applyNetwork();
  return true;
}

static void sendNetworkStatus() {
  uint8_t f[66] = {0x7e,0xfe,'W','F'};
  bool online = wifiActive() && WiFi.status() == WL_CONNECTED;
  f[4] = configError ? 4 : !network.ssid[0] ? 0 : !wifiActive() ? 1 : online ? 3 : 2;
  if (online) {
    IPAddress ip = WiFi.localIP();
    for (int i=0;i<4;i++) f[5+i] = ip[i];
  }
  memcpy(f+9,bridgeVersion,sizeof(bridgeVersion));
  f[32]=authorized();
  f[65] = crc8(f+1);
  SerialBT.write(f,sizeof(f));
  replyPending = false;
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
  if (!strncmp(ctrl,"WIFI:",5)) {
    if (!strcmp(ctrl+5,"SCAN")) {
      if (scanning) finishScan();
      WiFi.mode(WIFI_STA);
      WiFi.scanDelete();
      WiFi.scanNetworks(true,false,false,200);
      scanIndex=0;
      scanning=true;
      scanAt=millis();
      return;
    }
    if (!strncmp(ctrl+5,"OTA:",4)) configError=!authorizeFile(ctrl+9);
    else {
      if (strcmp(ctrl+5,"STATUS")) cancelUpload();
      configError = !configureNetwork(ctrl+5);
    }
    memset(ctrl,0,sizeof(ctrl));
    replyPending = true;
    return;
  }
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
  if (prefs.getBytesLength("wifi") == sizeof(network)) {
    prefs.getBytes("wifi",&network,sizeof(network));
    network.ssid[32] = network.key[63] = 0;
    applyNetwork();
  }
  pinMode(2, OUTPUT);                                    // on-board LED: on while a phone is connected and unlocked
}

void loop() {
  bool client = SerialBT.hasClient();
  if (client != hadClient) {                             // a phone connected or left: lock again, drop old bytes
    cancelUpload();
    hadClient = client;
    replyPending = false;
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
    if ((frameLeft > 0 || inCtrl) && millis() - lastByte > 1500) { frameLeft = 0; inCtrl = false; }   // cut-off frame
    int n = Serial2.available();
    if (n > 0) {
      if (n > (int)sizeof(buf)) n = sizeof(buf);
      n = Serial2.readBytes(buf, n);
      for (int i = 0; i < n; ++i) observe(buf[i]);
      SerialBT.write(buf, n);
    }
  }
  // Only generate the documented no-op when no Bluetooth client owns the link.
  if (!client && !SerialBT.hasClient() && webStarted && WiFi.status() == WL_CONNECTED && millis() - keepAt >= 1000) {
    uint8_t noop[66] = {0x7E}; // zero payload has zero CRC
    Serial2.write(noop, sizeof(noop));
    keepAt = millis();
  }
  if (replyPending && unlocked && (!rxCount || millis()-rxAt > 200)) sendNetworkStatus();
  if (scanning && (!unlocked || !rxCount || millis()-rxAt>200)) scanTick();
  if (armed && !authorized()) cancelUpload();
  if (installed && millis()-rebootAt>1000) ESP.restart();
  if (!installed) wifiLoop();
  bool active=webStarted && !armed && !installed && wifiActive();
  streaming.store(active);
  if (active) publishStatus();
  digitalWrite(2, (client && unlocked) ? HIGH : LOW);
  delay(1);
}
