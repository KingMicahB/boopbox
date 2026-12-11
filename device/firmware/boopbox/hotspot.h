// Wi-Fi. It is off nearly all the time: the phone talks to the box over Bluetooth. When songs
// have to move, the phone asks for Wi-Fi, sends, and the Wi-Fi closes again. There are two ways:
//
//   The home network. The box knows a few networks (their names and passwords come from the
//   phone, see "netadd" in link.h). The phone says where it is on its own Wi-Fi (address, port,
//   and a key made up for this one visit); the box joins a network it knows and calls the phone
//   there: "here I am". From the call the phone knows the box's address. Nothing changes on the
//   phone's side: it stays on its own Wi-Fi.
//
//   The box's own hotspot, when there is no network the box knows, the join fails, or the box
//   can't reach the phone on it (some networks keep their devices apart). The phone then has to
//   leave its Wi-Fi for the box's, which takes it much longer.
//
// When the home network did not work the box goes back to Bluetooth and says why, with the
// names of the networks it can hear ({"e":"wififail"} in link.h): the app can then ask the
// grown-up for the password of one of them.
//
// Bluetooth and Wi-Fi are never on together: the chip has not got the memory for both (Bluetooth
// takes 82 KB, Wi-Fi about 45 KB, and with everything else running there are about 110 KB).
// While Wi-Fi is on the phone says what it has to say over Wi-Fi instead (POST /cmd, see
// http.h), in the same words as over Bluetooth.
#pragma once

void linkBegin();
void linkEnd();
uint32_t hotspotWantedMs = 0;  // open the hotspot at this time (0 = no): after the answer has gone out over Bluetooth
uint32_t homeWantedMs = 0;     // join the home network at this time (0 = no), the same way
uint32_t lookWantedMs = 0;     // look around for networks at this time (0 = no), the same way
uint32_t hotspotCloseMs = 0;  // close Wi-Fi at this time (0 = no): after the answer has gone out over Wi-Fi

bool hotspot = false;        // Wi-Fi is on and the file server can be reached (the hotspot, or the home network)
bool wifiHome = false;       // ...and it is the home network
uint32_t hotspotUsedMs = 0;  // the last time something used it
bool serverStarted = false;
const uint32_t HOTSPOT_IDLE_MS = 120000;  // closes by itself after this long with nothing going on,
const uint32_t HOTSPOT_LOST_MS = 45000;   // or this long with nothing heard from a phone that was sending a card,
const uint32_t HOTSPOT_WAIT_MS = 60000;   // or this long after opening if no phone ever joined
bool hotspotJoined = false;               // a phone has been on it since it opened

// Joining the home network, step by step (serviceHotspot moves it along).
enum : uint8_t { HOME_NO, HOME_JOINING, HOME_CALLING };
uint8_t homeStep = HOME_NO;
uint32_t homeStepMs = 0;
bool homeFall = false;  // if the home network does not work: straight to the hotspot, not back to Bluetooth first
uint8_t homeCalls = 0;
int joinNet = 0;                         // which of the known networks is being joined
volatile int joinRefusals = 0;           // how often it has turned the box away this time
volatile bool joinOnlyPassword = true;   // ...and every time in the way a wrong password does
volatile uint32_t joinBeganMs = 0;       // when the last try began
volatile bool joinAgain = false;         // turned away: try again (from the loop)
const uint32_t HOME_JOIN_MS = 12000;  // this long to get onto the network
const int HOME_WEAKEST_DBM = -80;     // a network fainter than this is not tried
const uint8_t HOME_CALL_TRIES = 4;    // and this many tries to reach the phone on it

// Where the phone is on the home network, and the key it made up for this visit. On the home
// network everybody else is there too: the file server only listens to that address with that key.
struct PhoneAt {
  IPAddress ip;
  uint16_t port = 0;
  char key[40] = "";
} phoneAt;

// What went wrong the last time the home network was tried, for the phone ({"e":"wififail",...}).
String wifiReport;

// Changing from Bluetooth to Wi-Fi or back takes the chip a second in which the card reader gets
// no proper answers, and three looks without an answer would be taken for "the card is gone".
// So the reader is left alone while the radios change over (reader.h).
volatile bool radioChanging = false;

// The hotspot's password: made from the box's secret, so only phones that were tapped on the
// box know it, and it never has to be sent anywhere.
String hotspotPassword() {
  static const char label[] = "boopbox-hotspot";
  uint8_t mac[32];
  secretMac((const uint8_t *)label, sizeof label - 1, mac);
  return toHex(mac, 8);  // 16 characters
}

void serverUp() {
  if (!serverStarted) {
    startServer();
    serverStarted = true;
  } else {
    server.begin();
  }
}

void hotspotOpen() {
  hotspotUsedMs = millis();
  hotspotWantedMs = 0;
  if (hotspot || homeStep != HOME_NO) return;
  radioChanging = true;
  linkEnd();
  wifiAwake = true;
  WiFi.mode(WIFI_AP);
  WiFi.softAP(apName.c_str(), hotspotPassword().c_str(), 1, 0, 2);
  hotspot = true;
  wifiHome = false;
  hotspotJoined = false;
  serverUp();
  radioChanging = false;
  Serial.printf("wifi: hotspot \"%s\" open, http://%s\n", apName.c_str(), WiFi.softAPIP().toString().c_str());
}

void wifiOff() {
  radioChanging = true;
  if (serverStarted) server.stop();
  if (wifiHome || homeStep != HOME_NO) WiFi.disconnect(true, false);
  else WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_OFF);
  wifiAwake = false;
  hotspot = false;
  wifiHome = false;
  homeStep = HOME_NO;
  if (!napping) linkBegin();
  radioChanging = false;
}

void hotspotClose() {
  hotspotCloseMs = 0;
  if (!hotspot && homeStep == HOME_NO) return;
  if (incoming.active) playerIncomingDone(incoming.uid);  // what was coming from the phone can't any more
  bool home = wifiHome || homeStep != HOME_NO;
  wifiOff();
  Serial.println(home ? "wifi: left the home network" : "wifi: hotspot closed");
}

bool wifiBusy() {
  return hotspot || homeStep != HOME_NO || hotspotWantedMs || homeWantedMs || lookWantedMs;
}

bool hotspotIsOpen() {
  return hotspot;
}

// For the phone, which shows how good the connection is: the kind of Wi-Fi that is on, and how
// strongly the box hears the other side of it, in dBm (0 = not known).
const char *wifiKind() {
  return !hotspot ? "" : wifiHome ? "home" : "hot";
}

int wifiRssi() {
  if (!hotspot) return 0;
  if (wifiHome) return (int)WiFi.RSSI();
  wifi_sta_list_t phones;
  if (esp_wifi_ap_get_sta_list(&phones) != ESP_OK || phones.num == 0) return 0;
  return (int)phones.sta[0].rssi;
}

// ---------------------------------------------------------------- the home network

// The names of the networks the box can hear right now, strongest first, as a JSON list (the
// radio must be on, as a station). Also says which network the box knows is the strongest.
// The strongest transmitter of that network is remembered (its address, channel and strength):
// a network often has several, and the box has to join that very one. Left to itself the Wi-Fi
// part took a far one (heard at -82 dBm with one at -50 beside the box) and mostly failed.
uint8_t bestBssid[6];
int bestChannel = 0;
int bestRssi = -1000;
String seenDbm = "[]";  // how strongly each network of the last look was heard, in the order of its names

// `quick`: a shorter listen on each channel (a second and a half in all instead of up to four):
// a card is waiting to be fetched, and a network that is missed only means the hotspot.
String wifiLookAround(int &bestKnown, bool quick = false) {
  bestKnown = -1;
  bestRssi = -1000;
  String seen = "[";
  seenDbm = "[";
  int n = WiFi.scanNetworks(false, true, false, quick ? 120 : 300);
  int listed = 0;
  for (int i = 0; i < n; i++) {
    String ssid = WiFi.SSID(i);
    Serial.printf("wifi: hears \"%s\" on channel %d at %d dBm\n", ssid.c_str(), (int)WiFi.channel(i), (int)WiFi.RSSI(i));
    if (!ssid.length()) continue;
    int known = netFind(ssid.c_str());
    if (known >= 0 && WiFi.RSSI(i) > bestRssi) {
      bestRssi = WiFi.RSSI(i);
      bestKnown = known;
      bestChannel = WiFi.channel(i);
      memcpy(bestBssid, WiFi.BSSID(i), 6);
    }
    String entry = String("\"") + jsonEscape(ssid) + "\"";
    if (listed < 12 && seen.indexOf(entry) < 0) {  // (one network often has several transmitters)
      if (listed) seen += ",";
      if (listed) seenDbm += ",";
      seen += entry;
      seenDbm += String((int)WiFi.RSSI(i));
      listed++;
    }
  }
  WiFi.scanDelete();
  seenDbm += "]";
  return seen + "]";
}

// The home network did not work: back to Bluetooth, with the reason kept for the phone.
void homeFailed(const char *why, const String &seen) {
  Serial.printf("wifi: the home network did not work (%s)\n", why);
  wifiReport = String("{\"e\":\"wififail\",\"why\":\"") + why + "\",\"seen\":" + (seen.length() ? seen + ",\"dbm\":" + seenDbm : String("[]")) + "}";
  if (incoming.active) playerIncomingDone(incoming.uid);
  if (homeFall) {
    // The phone is waiting to send a card: the hotspot at once. (Going back to Bluetooth to say
    // so and then opening the hotspot took half a minute.) The reason is said when Bluetooth is back.
    homeFall = false;
    radioChanging = true;
    if (serverStarted && hotspot) server.stop();
    WiFi.disconnect(true, false);
    hotspot = false;
    wifiHome = false;
    homeStep = HOME_NO;
    radioChanging = false;
    Serial.println("wifi: the hotspot instead");
    hotspotOpen();
    return;
  }
  wifiOff();
}

// The phone wants to know which networks the box can hear (to offer them for the grown-up to
// pick one): Bluetooth off, a look around, Bluetooth back on, and the answer goes out when the
// phone has signed in again ({"e":"nets","seen":[...]}). About five seconds.
void lookAround() {
  lookWantedMs = 0;
  if (hotspot || homeStep != HOME_NO) return;
  Serial.println("wifi: looking around for networks");
  radioChanging = true;
  linkEnd();
  wifiAwake = true;
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);  // (a radio that dozes between the network's calls answers its sign-in too late)
  radioChanging = false;
  int best;
  String seen = wifiLookAround(best);
  Serial.printf("wifi: it hears %s\n", seen.c_str());
  wifiReport = String("{\"e\":\"nets\",\"seen\":") + seen + ",\"dbm\":" + seenDbm + "}";
  radioChanging = true;
  WiFi.mode(WIFI_OFF);
  wifiAwake = false;
  if (!napping) linkBegin();
  radioChanging = false;
}

void homeBegin() {
  homeWantedMs = 0;
  if (hotspot || homeStep != HOME_NO) return;
  hotspotUsedMs = millis();
  radioChanging = true;
  linkEnd();
  wifiAwake = true;
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);  // (a radio that dozes between the network's calls answers its sign-in too late)
  WiFi.setAutoReconnect(false);
  radioChanging = false;
  // A look around first (two seconds): which known network is here, and its strongest transmitter.
  int net = -1;
  String seen = wifiLookAround(net, true);
  if (net < 0 || bestRssi < HOME_WEAKEST_DBM) {
    homeStep = HOME_JOINING;  // (so that wifiOff knows which kind of Wi-Fi to take down)
    homeFailed(net < 0 ? "none" : "weak", seen);  // (too faint to be worth the wait: the hotspot is quicker)
    return;
  }
  static bool listening = false;
  if (!listening) {
    // A network often turns the box away once or twice before it lets it in (seen: reasons 2 and
    // 204 with the right password), so every time it does the box tries again, until the time is
    // up. Reasons 15 and 204 are what a wrong password gives.
    listening = true;
    WiFi.onEvent([](arduino_event_id_t, arduino_event_info_t info) {
      int reason = (int)info.wifi_sta_disconnected.reason;
      // (8: the box itself let go; and what comes right after a new try is that try clearing up)
      if (homeStep != HOME_JOINING || reason == 8 || millis() - joinBeganMs < 800) return;
      Serial.printf("wifi: turned away (reason %d)\n", reason);
      joinRefusals = joinRefusals + 1;
      if (reason != 15 && reason != 204) joinOnlyPassword = false;
      joinAgain = true;
    }, ARDUINO_EVENT_WIFI_STA_DISCONNECTED);
  }
  joinNet = net;
  joinRefusals = 0;
  joinOnlyPassword = true;
  joinAgain = false;
  joinBeganMs = millis() - 1000;
  Serial.printf("wifi: joining \"%s\" (transmitter %02X:%02X:%02X:%02X:%02X:%02X, channel %d, %d dBm)\n", nets[net].ssid, bestBssid[0], bestBssid[1],
                bestBssid[2], bestBssid[3], bestBssid[4], bestBssid[5], bestChannel, bestRssi);
  WiFi.begin(nets[net].ssid, nets[net].pass[0] ? nets[net].pass : nullptr, bestChannel, bestBssid);
  homeStep = HOME_JOINING;
  homeStepMs = millis();
}

// "Here I am": one short call to the phone. From it the phone learns the box's address.
bool callPhone() {
  NetworkClient call;
  if (!call.connect(phoneAt.ip, phoneAt.port, 1500)) return false;
  call.printf("GET /%s/here HTTP/1.0\r\nHost: %s\r\n\r\n", phoneAt.key, phoneAt.ip.toString().c_str());
  uint32_t start = millis();
  String line;
  while (millis() - start < 1500 && call.connected()) {
    while (call.available()) {
      char c = (char)call.read();
      if (c == '\n') {
        call.stop();
        return line.indexOf(" 200") > 0;
      }
      line += c;
    }
    delay(5);
  }
  call.stop();
  return false;
}

void serviceHome() {
  if (homeStep == HOME_JOINING) {
    if (joinAgain && WiFi.status() != WL_CONNECTED) {
      joinAgain = false;
      Serial.printf("wifi: trying again after %u ms\n", (unsigned)(millis() - homeStepMs));
      joinBeganMs = millis();
      WiFi.disconnect(false, false);
      WiFi.begin(nets[joinNet].ssid, nets[joinNet].pass[0] ? nets[joinNet].pass : nullptr, bestChannel, bestBssid);
    }
    if (WiFi.status() == WL_CONNECTED) {
      Serial.printf("wifi: let in after %u ms\n", (unsigned)(millis() - homeStepMs));
      Serial.printf("wifi: on \"%s\" as %s (%d dBm), calling the phone at %s\n", WiFi.SSID().c_str(), WiFi.localIP().toString().c_str(),
                    (int)WiFi.RSSI(), phoneAt.ip.toString().c_str());
      serverUp();
      hotspot = true;  // the phone may speak from the moment it has been called
      wifiHome = true;
      hotspotJoined = false;
      homeStep = HOME_CALLING;
      homeStepMs = millis() - 1000;
      homeCalls = 0;
    } else if (millis() - homeStepMs > HOME_JOIN_MS) {
      int best;
      uint8_t keep[6];
      memcpy(keep, bestBssid, 6);  // (the look below would overwrite what the retries go by; no matter here, kept tidy)
      WiFi.disconnect(false, false);
      String seen = wifiLookAround(best);
      memcpy(bestBssid, keep, 6);
      // "password" only when that is all the network ever said, and more than once.
      homeFailed(best < 0 ? "none" : joinOnlyPassword && joinRefusals >= 2 ? "password" : "join", seen);
    }
  } else if (homeStep == HOME_CALLING && millis() - homeStepMs > 600) {
    homeStepMs = millis();
    if (callPhone()) {
      homeStep = HOME_NO;
      hotspotJoined = true;
      hotspotUsedMs = millis();
      Serial.println("wifi: the phone answered, the home network is in use");
    } else if (++homeCalls >= HOME_CALL_TRIES) {
      homeFailed("phone", "");  // on the network, but the phone can't be reached on it
    }
  }
}

// Call from the loop.
void serviceHotspot() {
  if (lookWantedMs && (int32_t)(millis() - lookWantedMs) >= 0) lookAround();
  if (homeWantedMs && (int32_t)(millis() - homeWantedMs) >= 0) homeBegin();
  if (hotspotWantedMs && (int32_t)(millis() - hotspotWantedMs) >= 0) hotspotOpen();
  if (hotspotCloseMs && (int32_t)(millis() - hotspotCloseMs) >= 0) hotspotClose();
  if (homeStep != HOME_NO) {
    serviceHome();
    return;
  }
  if (!hotspot) return;
  if (wifiHome) {
    if (WiFi.status() != WL_CONNECTED) {
      Serial.println("wifi: the home network is gone");
      hotspotClose();
      return;
    }
  } else {
    static int lastPhones = 0;
    int phones = WiFi.softAPgetStationNum();
    if (phones != lastPhones) Serial.printf("hotspot: %d phone(s) connected\n", phones);
    lastPhones = phones;
    if (phones > 0) {
      hotspotJoined = true;
      hotspotUsedMs = millis();
    }
  }
  // (With Wi-Fi on Bluetooth is off, so a phone that never comes must not hold it open for long. Nor one
  // that was sending a card and has gone: the phone can only find the box again, and send the rest, over
  // Bluetooth.)
  uint32_t limit = !hotspotJoined ? HOTSPOT_WAIT_MS : incoming.active ? HOTSPOT_LOST_MS : HOTSPOT_IDLE_MS;
  if (millis() - hotspotUsedMs > limit) {
    Serial.println(incoming.active ? "wifi: the phone that was sending a card is gone, back to Bluetooth" : "wifi: nobody is using it");
    hotspotClose();
  }
}
