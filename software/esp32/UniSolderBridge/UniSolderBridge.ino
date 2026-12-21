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
#include <mbedtls/ssl.h>
#include <mbedtls/platform_util.h>
#include <lwip/sockets.h>
#include <fcntl.h>
#include <atomic>
#include <esp_timer.h>
#include <esp_system.h>
#include <esp_attr.h>
#include <esp_core_dump.h>
#include <esp_ota_ops.h>
#include <mbedtls/sha256.h>
#include <WebServer.h>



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
static bool webStarted = false;
static struct { char ssid[33]; char key[64]; uint8_t enabled; } network = {};
static bool wifiActive() { return network.enabled && network.ssid[0]; }
static bool replyPending = false, configError = false;
static unsigned long retryAt = 0;
static uint8_t rxFrame[66];
static uint16_t diagnostic[6]={};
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
      duty = (p[32] + p[33] * 256) * (100.0f/65536.0f);
      // Same raw fields as Android DeviceLink. Keep these aligned with the TLS sample.
      for(int i=0;i<4;i++)diagnostic[i]=uint16_t(p[6+2*i]) | (uint16_t(p[7+2*i])<<8);
      diagnostic[4]=p[14]?1:0;
      diagnostic[5]=uint16_t(p[15]) | (uint16_t(p[16])<<8);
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
static const char bridgeVersion[] = "US52C-OTA-1.5a";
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

static void formatStatus(char *json, bool control) {
    bool live = haveSample && millis()-sampleAt <= 3000;
    char data[176] = {};
    if (live) snprintf(data,sizeof(data),",\"temperature\":%.1f,\"setpoint\":%.1f,\"duty\":%.2f,\"diag\":[%u,%u,%u,%u,%u,%u]",tipTemp,setTemp,duty,
        (unsigned)diagnostic[0],(unsigned)diagnostic[1],(unsigned)diagnostic[2],
        (unsigned)diagnostic[3],(unsigned)diagnostic[4],(unsigned)diagnostic[5]);

    snprintf(json,320,"{\"seq\":%lu,\"valid\":%s,\"version\":\"%s\",\"uptime\":%lu,\"bt\":%s,\"rssi\":%d%s}",
      (unsigned long)sampleSeq,live?"true":"false",bridgeVersion,(unsigned long)(esp_timer_get_time()/1000000),
      control?"true":"false",(int)WiFi.RSSI(),data);
}

// Port 8443: one fresh SPP grant or the explicitly paired read-only key.
// The TLS worker owns its socket; the loop alone can touch the PIC UART.
struct Grant { uint32_t id; uint8_t key[32]; };
struct Request { uint32_t id, at; uint16_t degrees; };
static QueueHandle_t grants=nullptr, commands=nullptr, samples=nullptr;
static std::atomic<uint32_t> sessionId(0);
static uint32_t issued=0, issuedAt=0, confirmAt=0;
static int confirmed=0;
static bool privateReply=false, pairReply=false, revokeReply=false;
static uint8_t viewKey[32]={};
static bool pairedView=false;
static std::atomic<uint32_t> controlId(0), streamingId(0);
static bool canControl(uint32_t id) {
  return id && id==sessionId.load() && id==controlId.load() && unlocked && SerialBT.hasClient();
}
static void dropControl() {
  controlId.store(0); confirmed=0; privateReply=false; pairReply=false;
}
static void revokeSession() {
  sessionId.store(0);
  dropControl();
}
static bool forgetViewer() {
  revokeSession();
  pairedView=false;
  mbedtls_platform_zeroize(viewKey,sizeof(viewKey));
  return !prefs.isKey("viewer") || prefs.remove("viewer");
}
static int tlsRandom(void*,unsigned char *p,size_t n) {
  esp_fill_random(p,n); return 0;
}
// Retain only public diagnostic state in RTC RAM, never credentials.
static RTC_NOINIT_ATTR volatile uint32_t retainedMagic;
static RTC_NOINIT_ATTR volatile uint32_t retainedCode;
static RTC_NOINIT_ATTR volatile uint32_t retainedIO;
static uint8_t bootTag;
static std::atomic<uint32_t> tlsReport(0);
static std::atomic<uint32_t> tlsIO(0);
static void reportStage(char stage, int code=0) {
  uint32_t v=(uint32_t(stage)<<16) | (uint32_t(code<0?-code:code)&65535);
  retainedCode=v;
  tlsReport.store(v);
}
static uint32_t crashPC=0;
static uint32_t crashStep=0;
static RTC_NOINIT_ATTR volatile uint32_t stepInfo;
static void recordStep(uint8_t step) {
  // Retain stage, stack low-water mark in 128 byte units and largest heap block in KiB.
  stepInfo=(uint32_t(step)<<16) |
    (uint32_t(uxTaskGetStackHighWaterMark(nullptr)/128 & 255)<<8) |
    ((ESP.getMaxAllocHeap()/1024)&255);
}
static void reportBoot() {
  if(esp_reset_reason()==ESP_RST_PANIC && retainedMagic==0x1352cbbc) {
    crashStep=stepInfo;
#if defined(CONFIG_ESP_COREDUMP_ENABLE_TO_FLASH) && defined(CONFIG_ESP_COREDUMP_DATA_FORMAT_ELF)
    esp_core_dump_summary_t summary={};
    if(esp_core_dump_get_summary(&summary)==ESP_OK) crashPC=summary.exc_pc;
#endif
  }
  stepInfo=0;
  bootTag=(uint8_t)esp_random();
  if(esp_reset_reason()!=ESP_RST_POWERON && retainedMagic==0x1352cbbc &&
     (retainedCode>>16)>='A' && (retainedCode>>16)<='Z') {
    tlsReport.store(retainedCode);
    tlsIO.store(retainedIO&255);
  } else {
    retainedIO=0;
    reportStage('B');
  }
  retainedMagic=0x1352cbbc;
}
static void noteTraffic(unsigned bit) {
  retainedIO=tlsIO.fetch_or(bit)|bit;
}
static int tlsTx(void *ctx,const unsigned char *p,size_t n) {
  if((tlsReport.load()>>16)=='H')recordStep(3);
  int rc=send(*(int*)ctx,p,n,0);
  if(rc>0)noteTraffic(2);
  return rc<0 && (errno==EAGAIN || errno==EWOULDBLOCK || errno==EINTR) ? MBEDTLS_ERR_SSL_WANT_WRITE : rc;
}
static int tlsRx(void *ctx,unsigned char *p,size_t n) {
  int rc=recv(*(int*)ctx,p,n,0);
  if(rc>0) { noteTraffic(1); if((tlsReport.load()>>16)=='H')recordStep(2); }
  return rc<0 && (errno==EAGAIN || errno==EWOULDBLOCK || errno==EINTR) ? MBEDTLS_ERR_SSL_WANT_READ : rc;
}
static bool pendingIO(int rc) {
  return rc==MBEDTLS_ERR_SSL_WANT_READ || rc==MBEDTLS_ERR_SSL_WANT_WRITE;
}
static std::atomic<uint32_t> setupMemory(0);
static bool servePeer(int fd, uint32_t id, mbedtls_ssl_config *config) {
  // Single TLS worker owns these objects. Keep context storage outside its call stack.
  static mbedtls_ssl_context ssl;
  mbedtls_ssl_init(&ssl);
  bool ok=false;
  // Two hex bytes: free heap and largest block in KiB before TLS setup.
  const unsigned largest=ESP.getMaxAllocHeap()/1024;
  setupMemory.store(((ESP.getFreeHeap()/1024 & 255)<<8) | (largest & 255));
  reportStage('P',largest);
  int setupResult=mbedtls_ssl_setup(&ssl,config);
  if (setupResult) reportStage('M',setupResult);
  else {
    recordStep(1);
    reportStage('H',ESP.getMaxAllocHeap()/1024);
    mbedtls_ssl_set_bio(&ssl,&fd,tlsTx,tlsRx,nullptr);
    uint32_t start=millis();
    while(sessionId.load()==id && millis()-start<18000) {
      int rc=mbedtls_ssl_handshake(&ssl);
      if(!rc){recordStep(4);ok=true;streamingId.store(id);reportStage('S');break;}
      if(!pendingIO(rc)) {reportStage('E',rc);break;}
      delay(5);
    }
    if(!ok && millis()-start>=18000) reportStage('T',18);
    else if(!ok && (tlsReport.load()>>16)=='H') reportStage('X');
    char msg[320]; uint8_t input[2]; size_t got=0;
    uint32_t lastInput=millis();
    while(ok && sessionId.load()==id && millis()-lastInput<8000) {
      int rc=mbedtls_ssl_read(&ssl,input+got,2-got);
      if(rc>0) {
        got+=rc;
        if(got==2) {
          got=0; lastInput=millis();
          uint16_t t=(uint16_t(input[0])<<8)|input[1];
          if(t) {
            if(id!=controlId.load() || t<100 || t>400) break;
            Request req={id,lastInput,t};
            xQueueOverwrite(commands,&req);
          }
        }
      } else if(!pendingIO(rc)) break;
      if(xQueueReceive(samples,msg,pdMS_TO_TICKS(10))==pdTRUE) {
        size_t n=strlen(msg);msg[n++]='\n';
        uint32_t begin=millis();
        do {
          rc=mbedtls_ssl_write(&ssl,(unsigned char*)msg,n);
          if(!pendingIO(rc))break;
          delay(5);
        }while(sessionId.load()==id && millis()-begin<1800);
        if(rc!=(int)n) break;
      }
    }
  }
  streamingId.store(0);
  mbedtls_ssl_free(&ssl);
  return ok;
}
static void privateWorker(void*) {
  Grant g;
  const int suites[]={MBEDTLS_TLS_PSK_WITH_AES_128_GCM_SHA256,0};
  const unsigned char identity[]="UniSolder";
  for(;;) {
    if(xQueueReceive(grants,&g,portMAX_DELAY)!=pdTRUE) continue;

    if(!g.id || g.id!=sessionId.load()) { mbedtls_platform_zeroize(g.key,32); continue; }
    static mbedtls_ssl_config cfg;
    mbedtls_ssl_config_init(&cfg);
    int rc=mbedtls_ssl_config_defaults(&cfg,MBEDTLS_SSL_IS_SERVER,MBEDTLS_SSL_TRANSPORT_STREAM,MBEDTLS_SSL_PRESET_DEFAULT);
    mbedtls_ssl_conf_rng(&cfg,tlsRandom,nullptr);
    mbedtls_ssl_conf_ciphersuites(&cfg,suites);
    mbedtls_ssl_conf_max_tls_version(&cfg,MBEDTLS_SSL_VERSION_TLS1_2);
    mbedtls_ssl_conf_min_tls_version(&cfg,MBEDTLS_SSL_VERSION_TLS1_2);
    if(!rc)rc=mbedtls_ssl_conf_psk(&cfg,g.key,sizeof(g.key),identity,sizeof(identity)-1);
    mbedtls_platform_zeroize(g.key,sizeof(g.key));
    if(rc) reportStage('C',rc);
    int server=rc?-1:socket(AF_INET,SOCK_STREAM,IPPROTO_TCP);
    if(server<0 && !rc)reportStage('N',errno);
    if(server>=0) {
      sockaddr_in addr={};addr.sin_family=AF_INET;addr.sin_port=htons(8443);
      int yes=1;setsockopt(server,SOL_SOCKET,SO_REUSEADDR,&yes,sizeof(yes));
      if(!bind(server,(sockaddr*)&addr,sizeof(addr)) && !listen(server,1) && fcntl(server,F_SETFL,O_NONBLOCK)==0) {
        reportStage('L');
        uint32_t start=millis();
        while(sessionId.load()==g.id && (controlId.load()!=g.id || millis()-start<35000)) {
          int peer=accept(server,nullptr,nullptr);
          if(peer<0){delay(25);continue;}
          if(fcntl(peer,F_SETFL,O_NONBLOCK)!=0){reportStage('N',errno);::close(peer);continue;}
          setsockopt(peer,IPPROTO_TCP,TCP_NODELAY,&yes,sizeof(yes));
          bool done=servePeer(peer,g.id,&cfg);
          ::close(peer);
          if(done)break;
          delay(250);
        }
      } else reportStage('N',errno);
      ::close(server);
    }
    mbedtls_ssl_config_free(&cfg);
    uint32_t old=g.id; sessionId.compare_exchange_strong(old,0);
  }
}
static void sendGrant(uint8_t *f) {
  bool pair=pairReply;
  revokeSession();
  tlsIO.store(0); retainedIO=0;
  if(!unlocked || !SerialBT.hasClient() || !grants || pin.length()!=8 || armed || WiFi.status()!=WL_CONNECTED) {
    reportStage('D',!grants?1:pin.length()!=8?2:armed?3:4);
    f[4]=4;return;
  }
  xQueueReset(samples);xQueueReset(commands);
  Grant g={};g.id=++issued;
  esp_fill_random(g.key,32);
  if(pair) {
    if(prefs.putBytes("viewer",g.key,32)!=32) {
      f[4]=4;mbedtls_platform_zeroize(g.key,32);return;
    }
    memcpy(viewKey,g.key,32);pairedView=true;
    f[31]=0x56;
  } else controlId.store(g.id);
  memcpy(f+33,g.key,32);
  reportStage('A');
  issuedAt=millis();
  sessionId.store(g.id);
  xQueueOverwrite(grants,&g);
  mbedtls_platform_zeroize(g.key,sizeof(g.key));
}
static void privateTick() {
  if(armed || installed || !wifiActive() || WiFi.status()!=WL_CONNECTED) {
    if(sessionId.load())revokeSession();
    return;
  }
  uint32_t id=sessionId.load();
  if(!id) {
    if(privateReply || replyPending)return;
    static uint32_t lastTry=0;
    if(!pairedView || !grants || pin.length()!=8 || millis()-lastTry<750)return;
    lastTry=millis();
    Grant g={}; g.id=++issued;
    memcpy(g.key,viewKey,32);
    xQueueReset(samples);xQueueReset(commands);
    dropControl();
    sessionId.store(g.id);
    xQueueOverwrite(grants,&g);
    mbedtls_platform_zeroize(g.key,32);
    return;
  }
  if(controlId.load()==id && (!canControl(id) || millis()-issuedAt>=1800000)) {
    if(!pairedView || streamingId.load()!=id){ revokeSession();return; }
    dropControl();
  }
  if(streamingId.load()!=id)return;
  // The PIC stops live frames after 3 seconds. Command zero only maintains the UART link.
  if(!frameLeft && !inCtrl && !SerialBT.available() && millis()-keepAt>=1000 && millis()-lastByte>100) {
    uint8_t idle[66]={0x7e};idle[65]=crc8(idle+1);
    Serial2.write(idle,66);keepAt=millis();
  }
  static uint32_t sent=0,seq=0;
  if(millis()-sent>=90 && (seq!=sampleSeq || millis()-sent>=1000)){
    char json[320]={};formatStatus(json,canControl(id));
    xQueueOverwrite(samples,json);
    sent=millis();seq=sampleSeq;
  }
  Request req;
  if(!frameLeft && !inCtrl && !SerialBT.available() && xQueueReceive(commands,&req,0)==pdTRUE) {
    if(!canControl(req.id) || millis()-req.at>500 || req.degrees!=confirmed ||
       millis()-confirmAt>4000 || !haveSample || millis()-sampleAt>500 || setTemp<=0 || tipTemp<1 || tipTemp>480) return;
    confirmed=0;
    uint8_t f[66]={0x7e,0x11,(uint8_t)req.degrees,(uint8_t)(req.degrees>>8)};
    f[65]=crc8(f+1); Serial2.write(f,66);
  }
}

static void wifiSetup() {
  WiFi.persistent(false);
  otaRoutes();
  grants=xQueueCreate(1,sizeof(Grant));
  samples=xQueueCreate(1,320);
  commands=xQueueCreate(1,sizeof(Request));
  if(!grants || !samples || !commands || xTaskCreate(privateWorker,"private",10240,nullptr,1,nullptr)!=pdPASS) grants=nullptr;
}
static void wifiLoop() {
  if(!wifiActive()) return;
  if(WiFi.status()!=WL_CONNECTED) {
    if(millis()-retryAt>=30000){retryAt=millis(); WiFi.reconnect();}
    cancelUpload();
  }
  if(armed && authorized()) {
    if(!webStarted){web.begin();webStarted=true;}
    web.handleClient();
  } else if(webStarted){web.stop();webStarted=false;}
}

static void applyNetwork() {
  if (webStarted) { web.stop(); webStarted = false; }
  revokeSession();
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
  else if (!strcmp(arg,"FORGET")) { if(!forgetViewer())return false; next = {}; }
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
  f[32]=authorized();
  if(privateReply) { privateReply=false; sendGrant(f); }
  if(revokeReply && !pairedView)f[31]=0x52;
  revokeReply=false;
  const uint8_t viewerStatus=f[31];
  uint32_t report=tlsReport.load();
  static unsigned page=0;
  unsigned detail=(crashStep || crashPC) ? page++ % (crashPC ? 3 : 2) : 0;
  static bool showMemory=false;
  if((report>>16)!='M') showMemory=false;
  if(!detail && (report>>16)=='M' && (showMemory=!showMemory))
    snprintf((char*)f+9,23,"1.5a B%02X R%02X F%04X",(unsigned)bootTag,(unsigned)esp_reset_reason(),(unsigned)setupMemory.load());
  else if(detail==1) snprintf((char*)f+9,23,"1.5a B%02X R04 D%06X",(unsigned)bootTag,(unsigned)crashStep);
  else if(detail==2) snprintf((char*)f+9,23,"1.5a B%02X R04 P%08X",(unsigned)bootTag,(unsigned)crashPC);
  else snprintf((char*)f+9,23,"%.4s B%02X R%02X %c%04X I%X",bridgeVersion+10,
    (unsigned)bootTag,(unsigned)esp_reset_reason(),(int)(report>>16),
    (unsigned)(report&65535),(unsigned)(tlsIO.load()&3));
  f[31]=viewerStatus;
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
  if(!strcmp(ctrl,"VIEWPAIR")) {pairReply=privateReply=replyPending=true;configError=false;return;}
  if(!strcmp(ctrl,"PRIVATE")) {
    pairReply=false;
    privateReply=replyPending=true;configError=false;return;
  }
  if(!strcmp(ctrl,"ENDPRIVATE")) {revokeSession();return;}
  if(!strncmp(ctrl,"CONFIRM:",8) && canControl(sessionId.load())) {
    confirmed=atoi(ctrl+8);confirmAt=millis();return;
  }
  if (!strncmp(ctrl,"WIFI:",5)) {
    if(strcmp(ctrl+5,"STATUS"))revokeSession();
    if (!strcmp(ctrl+5,"VIEWOFF")) {
      configError=!forgetViewer();revokeReply=!configError;replyPending=true;return;
    }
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
      if(!forgetViewer()){SerialBT.print("NO\n");return;}
      pin = String(p);
      prefs.putString("pin", pin);
      SerialBT.print("OK\n");
      return;
    }
  }
  SerialBT.print("NO\n");
}

void setup() {
  reportBoot();
  prefs.begin("bridge", false);
  pin = prefs.getString("pin", DEFAULT_PIN);
  pairedView=pin.length()==8 && prefs.getBytesLength("viewer")==32 && prefs.getBytes("viewer",viewKey,32)==32;
  Serial2.setRxBufferSize(1024);
  Serial2.begin(115200, SERIAL_8N1, 16, 17);
  // SPP uses Classic only. Release unused BLE controller memory before Wi-Fi starts.
  SerialBT.begin(BT_NAME, false, true);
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
    if(controlId.load() && (!pairedView || streamingId.load()!=controlId.load()))revokeSession();
    dropControl();
    revokeReply=false;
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
  if (replyPending && unlocked && (!rxCount || millis()-rxAt > 200)) sendNetworkStatus();
  if (scanning && (!unlocked || !rxCount || millis()-rxAt>200)) scanTick();
  if (armed && !authorized()) cancelUpload();
  if (installed && millis()-rebootAt>1000) ESP.restart();
  if (!installed) wifiLoop();
  privateTick();
  digitalWrite(2, (client && unlocked) ? HIGH : LOW);
  delay(1);
}
