// BoopBox firmware. Stage 1: Wi-Fi (set up from a phone over Bluetooth) and a file server for
// the SD card.
//
// Board: ESP32 Audio Kit V2.2 (ESP32-A1S, 4 MB PSRAM). Build with
//   arduino-cli compile --fqbn esp32:esp32:esp32:PSRAM=enabled,PartitionScheme=huge_app
//
// Network:
//   No Wi-Fi saved: the box advertises "PROV_BoopBox-XXXX" over Bluetooth. Espressif's
//     "ESP BLE Provisioning" phone app (and later the BoopBox app) connects with the pairing
//     code the box prints, lists the networks the box can see and sends the chosen one's
//     password. The box saves it and joins.
//   Wi-Fi saved: the box joins it and answers at http://boopbox.local. If it can't join within
//     JOIN_TIMEOUT_MS it also opens its own hotspot "BoopBox-XXXX" (password AP_PASSWORD,
//     http://192.168.4.1), and keeps trying the home network.
//
// Serial commands (115200 baud, one per line):
//   forget                 forget the saved Wi-Fi; the box restarts into Bluetooth setup
//   status                 network, address, SD card
//   ls [folder]            list a folder on the SD card
//
// HTTP:
//   GET    /info                  {"name":..,"ip":..,"mode":"home"|"hotspot","sdFreeMB":..}
//   GET    /files?path=/cards     the folder's entries, as JSON
//   PUT    /files?path=/cards/04A1B2C3/01.mp3   body = the file; parent folders are made
//   DELETE /files?path=...        a file, or a folder and everything in it
// Paths must start with /cards/ or be /test.* and may not contain "..".

#include <WiFi.h>
#include <WiFiProv.h>
#include <esp_wifi.h>
#include <esp_srp.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include <SD.h>
#include <SPI.h>

const int PIN_SD_CLK = 14, PIN_SD_MISO = 2, PIN_SD_MOSI = 15, PIN_SD_CS = 13;
const char *HOST_NAME = "boopbox";
const char *AP_PASSWORD = "boopboxsetup";  // hotspot password, at least 8 characters
const uint32_t JOIN_TIMEOUT_MS = 20000;
// Identifies the box to the setup app over Bluetooth (any fixed 16 bytes).
uint8_t PROV_UUID[16] = {0x42, 0x6f, 0x6f, 0x70, 0x42, 0x6f, 0x78, 0x2d, 0x70, 0x72, 0x6f, 0x76, 0x2d, 0x76, 0x30, 0x31};

WebServer server(80);
bool sdOk = false;
bool hotspot = false;       // our own hotspot is open
bool provisioning = false;  // waiting for Wi-Fi details over Bluetooth
volatile bool online = false;
uint32_t joinStartMs = 0;
String boxId;               // last four hex digits of the MAC, e.g. "403F"
String apName, provName, pairingCode;

// ---------------------------------------------------------------- SD card

bool mountCard() {
  SPI.begin(PIN_SD_CLK, PIN_SD_MISO, PIN_SD_MOSI, PIN_SD_CS);
  return SD.begin(PIN_SD_CS, SPI, 20000000);
}

bool allowedPath(const String &p) {
  if (p.indexOf("..") >= 0 || p.indexOf('\\') >= 0) return false;
  return p == "/cards" || p.startsWith("/cards/") || p.startsWith("/test.");
}

// Makes every folder above `path`.
void makeParents(const String &path) {
  int slash = 0;
  while ((slash = path.indexOf('/', slash + 1)) > 0) {
    String dir = path.substring(0, slash);
    if (!SD.exists(dir)) SD.mkdir(dir);
  }
}

bool removeTree(const String &path) {
  File f = SD.open(path);
  if (!f) return false;
  bool isDir = f.isDirectory();
  if (!isDir) {
    f.close();
    return SD.remove(path);
  }
  for (File e = f.openNextFile(); e; e = f.openNextFile()) {
    String child = path + "/" + e.name();
    e.close();
    removeTree(child);
  }
  f.close();
  return SD.rmdir(path);
}

String jsonEscape(const String &s) {
  String out;
  for (char c : s) {
    if (c == '"' || c == '\\') out += '\\';
    out += c;
  }
  return out;
}

// ---------------------------------------------------------------- HTTP

String uploadPath;
File uploadFile;
size_t uploadBytes = 0;
bool uploadFailed = false;

void sendError(int code, const char *why) {
  server.send(code, "application/json", String("{\"error\":\"") + why + "\"}");
}

void handleInfo() {
  String ip = online ? WiFi.localIP().toString() : WiFi.softAPIP().toString();
  uint64_t freeMb = sdOk ? (SD.totalBytes() - SD.usedBytes()) >> 20 : 0;
  server.send(200, "application/json",
              String("{\"name\":\"BoopBox-") + boxId + "\",\"ip\":\"" + ip + "\",\"mode\":\"" +
                  (online ? "home" : "hotspot") + "\",\"sd\":" + (sdOk ? "true" : "false") +
                  ",\"sdFreeMB\":" + String((uint32_t)freeMb) + "}");
}

void handleList() {
  String path = server.hasArg("path") ? server.arg("path") : "/cards";
  if (!sdOk) return sendError(503, "no SD card");
  if (!allowedPath(path)) return sendError(400, "path not allowed");
  File dir = SD.open(path);
  if (!dir || !dir.isDirectory()) return sendError(404, "no such folder");
  String out = "[";
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    if (out.length() > 1) out += ",";
    out += String("{\"name\":\"") + jsonEscape(e.name()) + "\",\"dir\":" + (e.isDirectory() ? "true" : "false") +
           ",\"size\":" + String((uint32_t)e.size()) + "}";
    e.close();
  }
  dir.close();
  server.send(200, "application/json", out + "]");
}

void handleDelete() {
  String path = server.arg("path");
  if (!sdOk) return sendError(503, "no SD card");
  if (!allowedPath(path) || path == "/cards") return sendError(400, "path not allowed");
  if (!SD.exists(path)) return sendError(404, "not found");
  if (!removeTree(path)) return sendError(500, "could not delete");
  server.send(200, "application/json", "{\"ok\":true}");
}

// Called while a PUT body streams in.
void handleUploadData() {
  HTTPRaw &raw = server.raw();
  if (raw.status == RAW_START) {
    uploadPath = server.arg("path");
    uploadBytes = 0;
    uploadFailed = !sdOk || !allowedPath(uploadPath) || uploadPath.endsWith("/");
    if (!uploadFailed) {
      makeParents(uploadPath);
      String part = uploadPath + ".part";  // renamed when complete, so a cut-off upload never looks finished
      SD.remove(part);
      uploadFile = SD.open(part, FILE_WRITE);
      uploadFailed = !uploadFile;
    }
  } else if (raw.status == RAW_WRITE) {
    if (!uploadFailed && uploadFile.write(raw.buf, raw.currentSize) != raw.currentSize) uploadFailed = true;
    uploadBytes += raw.currentSize;
  } else if (raw.status == RAW_END) {
    if (uploadFile) uploadFile.close();
    if (!uploadFailed) {
      SD.remove(uploadPath);
      uploadFailed = !SD.rename(uploadPath + ".part", uploadPath);
    }
  } else if (raw.status == RAW_ABORTED) {
    if (uploadFile) uploadFile.close();
    SD.remove(uploadPath + ".part");
    uploadFailed = true;
  }
}

void handleUploadDone() {
  if (uploadFailed) return sendError(500, "upload failed (path, SD card full, or no card)");
  Serial.printf("upload: %s, %u bytes\n", uploadPath.c_str(), (unsigned)uploadBytes);
  server.send(200, "application/json", String("{\"ok\":true,\"bytes\":") + String((uint32_t)uploadBytes) + "}");
}

void startServer() {
  server.on("/info", HTTP_GET, handleInfo);
  server.on("/files", HTTP_GET, handleList);
  server.on("/files", HTTP_DELETE, handleDelete);
  server.on("/files", HTTP_PUT, handleUploadDone, handleUploadData);
  server.onNotFound([] { sendError(404, "unknown address"); });
  server.begin();
}

// ---------------------------------------------------------------- network

// Runs on the Wi-Fi task, not the main loop: keep it short.
void onNetEvent(arduino_event_t *e) {
  switch (e->event_id) {
    case ARDUINO_EVENT_WIFI_STA_GOT_IP:
      online = true;
      Serial.printf("wifi: joined, http://%s.local or http://%s\n", HOST_NAME,
                    IPAddress(e->event_info.got_ip.ip_info.ip.addr).toString().c_str());
      break;
    case ARDUINO_EVENT_WIFI_STA_DISCONNECTED: {
      online = false;
      static uint8_t lastReason = 0;
      uint8_t reason = e->event_info.wifi_sta_disconnected.reason;
      if (reason != lastReason) Serial.printf("wifi: not joined (reason %u)\n", reason);
      lastReason = reason;
      break;
    }
    case ARDUINO_EVENT_PROV_START:
      Serial.printf("setup: Bluetooth setup is open as \"%s\", pairing code %s\n", provName.c_str(), pairingCode.c_str());
      break;
    case ARDUINO_EVENT_PROV_CRED_RECV:  // never print the password
      Serial.printf("setup: got Wi-Fi \"%s\" from the phone, joining...\n",
                    (const char *)e->event_info.prov_cred_recv.ssid);
      break;
    case ARDUINO_EVENT_PROV_CRED_FAIL:
      Serial.println(e->event_info.prov_fail_reason == NETWORK_PROV_WIFI_STA_AUTH_ERROR
                         ? "setup: wrong Wi-Fi password, try again from the phone"
                         : "setup: that Wi-Fi network wasn't found, try again from the phone");
      break;
    case ARDUINO_EVENT_PROV_CRED_SUCCESS: Serial.println("setup: Wi-Fi saved"); break;
    case ARDUINO_EVENT_PROV_END:
      provisioning = false;
      WiFi.setAutoReconnect(true);  // from now on Arduino's Wi-Fi does the reconnecting
      Serial.println("setup: Bluetooth setup closed");
      break;
    default: break;
  }
}

bool haveSavedWifi() {
  wifi_config_t conf = {};
  return esp_wifi_get_config(WIFI_IF_STA, &conf) == ESP_OK && conf.sta.ssid[0] != 0;
}

uint32_t lastHomeTryMs = 0;
const uint32_t HOME_RETRY_MS = 120000;

void startHotspot() {
  // Joining attempts make the radio hop channels, which stalls anyone on the hotspot. So while
  // the hotspot is open the box only tries the home network now and then, with no phone on it.
  WiFi.setAutoReconnect(false);
  WiFi.disconnect(false, false);
  WiFi.mode(WIFI_AP_STA);
  WiFi.softAP(apName.c_str(), AP_PASSWORD);
  hotspot = true;
  lastHomeTryMs = millis();
  Serial.printf("wifi: hotspot \"%s\" (password %s), http://%s\n", apName.c_str(), AP_PASSWORD,
                WiFi.softAPIP().toString().c_str());
}

void stopHotspot() {
  WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  hotspot = false;
  Serial.println("wifi: on the home network, hotspot closed");
}

void startNetwork() {
  uint64_t mac = ESP.getEfuseMac();  // the chip's factory address: the same on every start
  char id[5];
  snprintf(id, sizeof id, "%02X%02X", (uint8_t)(mac >> 32), (uint8_t)(mac >> 40));
  boxId = id;
  apName = "BoopBox-" + boxId;
  provName = "PROV_BoopBox-" + boxId;   // Espressif's setup app lists devices whose name starts "PROV_"
  pairingCode = "boop" + boxId;         // to be printed on the box's label later
  pairingCode.toLowerCase();

  WiFi.onEvent(onNetEvent);
  WiFi.mode(WIFI_STA);
  WiFi.setHostname(HOST_NAME);
  if (haveSavedWifi()) {
    Serial.println("wifi: joining the saved network...");
    WiFi.begin();
  } else {
    Serial.println("wifi: none saved, opening Bluetooth setup");
    provisioning = true;
    // The setup manager retries the join itself; Arduino's own retry on top of it makes the two
    // collide ("sta is connecting") and the join never gets through.
    WiFi.setAutoReconnect(false);
    // This core only has Security 2, which wants an SRP salt and verifier made from a user name and
    // the pairing code, not the code itself. The setup app's default Security 2 user name is
    // "wifiprov". WiFiProv passes its `pop` argument straight through as the security parameters.
    static network_prov_security2_params_t sec2 = {};
    static char *salt = nullptr, *verifier = nullptr;
    int verifierLen = 0;
    if (!salt) {
      const char *user = "wifiprov";
      if (esp_srp_gen_salt_verifier(user, strlen(user), pairingCode.c_str(), pairingCode.length(), &salt, 16,
                                    &verifier, &verifierLen) != ESP_OK) {
        Serial.println("setup: could not prepare the pairing code");
        return;
      }
      sec2.salt = salt;
      sec2.salt_len = 16;
      sec2.verifier = verifier;
      sec2.verifier_len = verifierLen;
    }
    WiFiProv.beginProvision(NETWORK_PROV_SCHEME_BLE, NETWORK_PROV_SCHEME_HANDLER_NONE, NETWORK_PROV_SECURITY_2,
                            (const char *)&sec2, provName.c_str(), NULL, PROV_UUID, false);
  }
  joinStartMs = millis();
}

// Call from the loop: names the box on the network once it's joined, and opens the hotspot
// if a saved network can't be reached.
void serviceNetwork() {
  static bool mdnsUp = false;
  if (online && !mdnsUp) {
    mdnsUp = MDNS.begin(HOST_NAME);
    MDNS.addService("http", "tcp", 80);
    MDNS.addService("boopbox", "tcp", 80);  // the app looks for this one
  }
  if (!online && !hotspot && !provisioning && millis() - joinStartMs > JOIN_TIMEOUT_MS) {
    Serial.println("wifi: can't reach the saved network, opening the hotspot");
    startHotspot();
  }
  if (hotspot) {
    int phones = WiFi.softAPgetStationNum();
    static int lastPhones = 0;
    if (phones != lastPhones) Serial.printf("hotspot: %d phone(s) connected\n", phones);
    lastPhones = phones;
    if (online && phones == 0) stopHotspot();
    else if (!online && phones == 0 && millis() - lastHomeTryMs > HOME_RETRY_MS) {
      lastHomeTryMs = millis();
      WiFi.begin();  // one attempt; it either joins (and the hotspot closes) or gives up
    }
  }
}

// ---------------------------------------------------------------- serial commands

void listFolder(const String &path) {
  File dir = SD.open(path);
  if (!dir || !dir.isDirectory()) {
    Serial.printf("ls: no folder %s\n", path.c_str());
    return;
  }
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    Serial.printf("  %s%s  %u\n", e.name(), e.isDirectory() ? "/" : "", (unsigned)e.size());
    e.close();
  }
  dir.close();
}

void command(String line) {
  line.trim();
  if (line == "forget") {
    esp_wifi_restore();  // clears the saved network
    Serial.println("wifi: forgotten, restarting into Bluetooth setup");
    delay(300);
    ESP.restart();
  } else if (line == "status") {
    if (online) Serial.printf("wifi: home network \"%s\", %s\n", WiFi.SSID().c_str(), WiFi.localIP().toString().c_str());
    else if (provisioning) Serial.printf("wifi: waiting for Bluetooth setup as \"%s\", pairing code %s\n", provName.c_str(), pairingCode.c_str());
    else Serial.println("wifi: not joined yet");
    if (hotspot) Serial.printf("hotspot: \"%s\", %s\n", apName.c_str(), WiFi.softAPIP().toString().c_str());
    Serial.printf("sd: %s\n", sdOk ? "ok" : "none");
  } else if (line == "scan") {
    bool wasJoining = !online && !provisioning;
    if (wasJoining) {  // a scan fails while a join attempt is running
      WiFi.setAutoReconnect(false);
      WiFi.disconnect(false, false);
      delay(200);
    }
    int n = WiFi.scanNetworks();
    if (wasJoining) {
      WiFi.setAutoReconnect(true);
      WiFi.begin();
    }
    Serial.printf("scan: %d networks (signal in dBm: -50 strong, -70 fair, -80 weak)\n", n);
    for (int i = 0; i < n; i++)
      Serial.printf("  %-32s  %4d dBm  channel %2d  %s\n", WiFi.SSID(i).c_str(), WiFi.RSSI(i), WiFi.channel(i),
                    WiFi.encryptionType(i) == WIFI_AUTH_OPEN ? "open" : "");
    WiFi.scanDelete();
  } else if (line.startsWith("ls")) {
    String path = line.length() > 3 ? line.substring(3) : "/";
    path.trim();
    listFolder(path);
  } else if (line.length()) {
    Serial.println("commands: forget | status | scan | ls [folder]");
  }
}

// ---------------------------------------------------------------- main

void setup() {
  Serial.begin(115200);
  delay(300);
  Serial.println();
  Serial.println("BoopBox firmware, stage 1: Bluetooth Wi-Fi setup and SD file server");
  sdOk = mountCard();
  Serial.printf("sd: %s\n", sdOk ? "mounted" : "NOT FOUND");
  if (sdOk && !SD.exists("/cards")) SD.mkdir("/cards");
  startNetwork();
  startServer();
}

void loop() {
  serviceNetwork();
  server.handleClient();
  static String line;
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '\n' || c == '\r') {
      if (line.length()) command(line);
      line = "";
    } else {
      line += c;
    }
  }
  delay(1);
}
