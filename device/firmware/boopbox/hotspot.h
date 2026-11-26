// Wi-Fi. It is off nearly all the time: the phone talks to the box over Bluetooth. When songs
// have to move, the phone asks for the hotspot, joins it, sends, and the hotspot closes again.
//
// Bluetooth and Wi-Fi are never on together: the chip has not got the memory for both (Bluetooth
// takes 82 KB, Wi-Fi about 45 KB, and with everything else running there are about 110 KB).
// While the hotspot is open the phone says what it has to say over Wi-Fi instead (POST /cmd, see
// http.h), in the same words as over Bluetooth.
#pragma once

void linkBegin();
void linkEnd();
uint32_t hotspotWantedMs = 0;  // open the hotspot at this time (0 = no): after the answer has gone out over Bluetooth
uint32_t hotspotCloseMs = 0;   // close it at this time (0 = no): after the answer has gone out over Wi-Fi

bool hotspot = false;        // the hotspot is open
uint32_t hotspotUsedMs = 0;  // the last time something used it
bool serverStarted = false;
const uint32_t HOTSPOT_IDLE_MS = 120000;  // closes by itself after this long with nothing going on,
const uint32_t HOTSPOT_WAIT_MS = 60000;   // or this long after opening if no phone ever joined
bool hotspotJoined = false;               // a phone has been on it since it opened

// The hotspot's password: made from the box's secret, so only phones that were tapped on the
// box know it, and it never has to be sent anywhere.
String hotspotPassword() {
  static const char label[] = "boopbox-hotspot";
  uint8_t mac[32];
  secretMac((const uint8_t *)label, sizeof label - 1, mac);
  return toHex(mac, 8);  // 16 characters
}

void hotspotOpen() {
  hotspotUsedMs = millis();
  hotspotWantedMs = 0;
  if (hotspot) return;
  linkEnd();
  WiFi.mode(WIFI_AP);
  WiFi.softAP(apName.c_str(), hotspotPassword().c_str(), 1, 0, 2);
  hotspot = true;
  hotspotJoined = false;
  if (!serverStarted) {
    startServer();
    serverStarted = true;
  } else {
    server.begin();
  }
  Serial.printf("wifi: hotspot \"%s\" open, http://%s\n", apName.c_str(), WiFi.softAPIP().toString().c_str());
}

void hotspotClose() {
  if (!hotspot) return;
  hotspotCloseMs = 0;
  if (incoming.active) playerIncomingDone(incoming.uid);  // what was coming from the phone can't any more
  server.stop();
  WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_OFF);
  hotspot = false;
  Serial.println("wifi: hotspot closed");
  if (!napping) linkBegin();
}

bool hotspotIsOpen() {
  return hotspot;
}

// Call from the loop.
void serviceHotspot() {
  if (hotspotWantedMs && (int32_t)(millis() - hotspotWantedMs) >= 0) hotspotOpen();
  if (hotspotCloseMs && (int32_t)(millis() - hotspotCloseMs) >= 0) hotspotClose();
  if (!hotspot) return;
  static int lastPhones = 0;
  int phones = WiFi.softAPgetStationNum();
  if (phones != lastPhones) Serial.printf("hotspot: %d phone(s) connected\n", phones);
  lastPhones = phones;
  if (phones > 0) hotspotJoined = true;
  if (phones > 0 || incoming.active) hotspotUsedMs = millis();
  // (With the hotspot open Bluetooth is off, so a phone that never comes must not hold it open for long.)
  if (millis() - hotspotUsedMs > (hotspotJoined ? HOTSPOT_IDLE_MS : HOTSPOT_WAIT_MS)) {
    Serial.println("wifi: nobody is using the hotspot");
    hotspotClose();
  }
}
