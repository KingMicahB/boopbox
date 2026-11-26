// The Bluetooth link to the phone app: how the box asks the phone for a card it does not have,
// and how the phone sees and steers what the box is doing.
//
// It is a serial line over Bluetooth LE (the "Nordic UART" service every BLE tool knows), with
// one JSON object per line in each direction.
//
// The phone first proves it knows the box's secret (which it got when it was tapped on the box):
//   phone  {"c":"hi"}
//   box    {"e":"hello","box":"C7D8","fw":3,"nonce":"<16 bytes hex>"}
//   phone  {"c":"auth","nonce":"<16 bytes hex>","mac":"<HMAC-SHA256(secret, box nonce + phone nonce) hex>"}
//   box    {"e":"auth","ok":1,"mac":"<HMAC-SHA256(secret, phone nonce + box nonce) hex>"}
// Until then every other command is refused.
//
// Phone to box ("id" is optional and comes back in the answer):
//   {"c":"time","epoch":1795651200,"tz":120}          the time, and minutes east of UTC
//   {"c":"get"}                                         -> {"e":"settings",...,"name":"Kids' room"}
//   {"c":"set","maxVol":24,"bedOn":1,"bedStart":1140,"bedEnd":420,"bedVol":14,"bedSleep":30,
//             "napAfter":5,"deepAfter":120,"name":"Kids' room"}   any of these ("name":"" = no name)
//   {"c":"state"}                                       -> {"e":"state",...}
//   {"c":"play"} {"c":"pause"} {"c":"next"} {"c":"prev"} {"c":"stop"}
//   {"c":"vol","v":12}   {"c":"seek","by":-10}   {"c":"sleep","min":20}   (0 = no sleep timer)
//   {"c":"wifi","on":1}                                 -> {"e":"wifi","on":1,"ssid":..,"ip":..}
//   {"c":"incoming","uid":"04A1B2C3","base":"http://192.168.4.2:8123/04A1B2C3/","names":"001.mp3,002.mp3"}
//                                                       the phone is sending this card; until a song
//                                                       has landed it can be played from base + name
//   {"c":"done","uid":"04A1B2C3"}                       all of it has been sent
//   {"c":"nocard","uid":"04A1B2C3"}                     the phone has nothing for that card
// Box to phone:
//   {"e":"card","uid":"04A1B2C3","have":0}              a card was put on that the box has not got
//                                                       (have 1: only part of it)
//   {"e":"state","uid":..,"card":..,"i":0,"n":11,"on":1,"paused":0,"pos":12,"dur":138,"vol":18,
//    "limit":33,"bed":0,"sleep":0,"fromPhone":0}        whenever something changes, and every 5 s while playing
//   {"e":"ok","id":7}   {"e":"err","id":7,"why":"..."}
#pragma once

BLEStream linkStream(1024);
SemaphoreHandle_t linkLock = nullptr;
bool linkUp = false;              // Bluetooth is switched on
volatile bool linkConnected = false;
volatile bool linkAuthed = false;
volatile bool linkStateWanted = false;  // something changed: tell the phone from the main loop
uint8_t linkNonce[16];
String linkLine;

bool linkReady() {
  return linkUp && linkConnected && linkAuthed;
}

// ---------------------------------------------------------------- tiny JSON (flat objects only)

// The text after "key": in `m`, or -1.
int jsonValueAt(const String &m, const char *key) {
  String needle = String("\"") + key + "\"";
  int at = m.indexOf(needle);
  if (at < 0) return -1;
  at = m.indexOf(':', at + needle.length());
  if (at < 0) return -1;
  at++;
  while (at < (int)m.length() && m[at] == ' ') at++;
  return at;
}

bool jsonHas(const String &m, const char *key) {
  return jsonValueAt(m, key) >= 0;
}

String jsonStr(const String &m, const char *key) {
  int at = jsonValueAt(m, key);
  if (at < 0 || m[at] != '"') return "";
  String out;
  for (at++; at < (int)m.length() && m[at] != '"'; at++) {
    if (m[at] == '\\' && at + 1 < (int)m.length()) at++;
    out += m[at];
  }
  return out;
}

long jsonNum(const String &m, const char *key, long fallback) {
  int at = jsonValueAt(m, key);
  if (at < 0) return fallback;
  if (m[at] == '"') at++;
  if (at >= (int)m.length() || !(isdigit((unsigned char)m[at]) || m[at] == '-')) return fallback;
  return atol(m.c_str() + at);
}

// ---------------------------------------------------------------- sending

String *linkHttpAnswer = nullptr;  // set while a command that came over Wi-Fi is handled: answers go there

void linkSend(const String &json) {
  if (linkHttpAnswer) {
    *linkHttpAnswer += json;
    *linkHttpAnswer += '\n';
    return;
  }
  if (!linkUp || !linkConnected) return;
  xSemaphoreTake(linkLock, portMAX_DELAY);
  linkStream.write((const uint8_t *)json.c_str(), json.length());
  linkStream.write((uint8_t)'\n');
  linkStream.flush();
  xSemaphoreGive(linkLock);
}

// Asked for from any task; sent from the main loop (see serviceLink), so that nothing that holds
// the player's lock ever waits for the radio.
void linkSendState() {
  linkStateWanted = true;
}

void linkSendCard(const char *uid, bool have) {
  if (!linkReady()) return;
  linkSend(String("{\"e\":\"card\",\"uid\":\"") + uid + "\",\"have\":" + (have ? "1" : "0") + "}");
}

void linkReply(const String &m, bool ok, const char *why) {
  String out = ok ? "{\"e\":\"ok\"" : String("{\"e\":\"err\",\"why\":\"") + why + "\"";
  if (jsonHas(m, "id")) out += ",\"id\":" + String(jsonNum(m, "id", 0));
  linkSend(out + "}");
}

String settingsJson() {
  return String("{\"e\":\"settings\",\"maxVol\":") + settings.maxVolume + ",\"bedOn\":" + (settings.bedOn ? 1 : 0) +
         ",\"bedStart\":" + settings.bedStart + ",\"bedEnd\":" + settings.bedEnd + ",\"bedVol\":" + settings.bedVolume +
         ",\"bedSleep\":" + settings.bedSleepMin + ",\"napAfter\":" + settings.napAfterMin + ",\"deepAfter\":" +
         settings.deepAfterMin + ",\"name\":\"" + jsonEscape(settings.name) + "\",\"clock\":" + (clockKnown ? minutesNow() : -1) + ",\"sdFreeMB\":" + String(sdFreeMb) + "}";
}

// ---------------------------------------------------------------- what the phone says

void linkHandle(const String &m) {
  String c = jsonStr(m, "c");
  noteActivity();
  if (c == "hi") {
    esp_fill_random(linkNonce, sizeof linkNonce);
    linkAuthed = false;
    linkSend(String("{\"e\":\"hello\",\"box\":\"") + boxId + "\",\"fw\":" + FIRMWARE_VERSION + ",\"nonce\":\"" + toHex(linkNonce, sizeof linkNonce) + "\"}");
    return;
  }
  if (c == "auth") {
    uint8_t ours[16], theirs[16], claimed[32], both[32], expect[32];
    memcpy(ours, linkNonce, sizeof ours);
    esp_fill_random(linkNonce, sizeof linkNonce);  // one try per nonce
    bool ok = fromHex(jsonStr(m, "nonce"), theirs, sizeof theirs) && fromHex(jsonStr(m, "mac"), claimed, sizeof claimed);
    if (ok) {
      memcpy(both, ours, 16);
      memcpy(both + 16, theirs, 16);
      secretMac(both, sizeof both, expect);
      uint8_t diff = 0;
      for (int i = 0; i < 32; i++) diff |= expect[i] ^ claimed[i];
      ok = diff == 0;
    }
    if (!ok) {
      Serial.println("link: a phone that does not know the box's secret was turned away");
      linkSend("{\"e\":\"auth\",\"ok\":0}");
      return;
    }
    uint8_t mine[32];  // and the box proves the same to the phone, the other way round
    memcpy(both, theirs, 16);
    memcpy(both + 16, ours, 16);
    secretMac(both, sizeof both, mine);
    linkAuthed = true;
    if (!settings.paired) {
      settings.paired = true;
      settingsChanged();
    }
    Serial.println("link: phone connected");
    linkSend(String("{\"e\":\"auth\",\"ok\":1,\"mac\":\"") + toHex(mine, sizeof mine) + "\"}");
    linkSendState();
    // A card may have been put on before the phone was there (it is what woke the box, say): ask now.
    if (cardOnReader[0] && sdOk && !CARD.exists(String("/cards/") + cardOnReader + "/card.json")) {
      linkSendCard(cardOnReader, CARD.exists(String("/cards/") + cardOnReader));
    }
    return;
  }
  if (!linkAuthed) return linkReply(m, false, "not signed in");

  if (c == "time") {
    int at = jsonValueAt(m, "epoch");
    if (at < 0) return linkReply(m, false, "no time given");
    clockSet((int64_t)atoll(m.c_str() + at), (int)jsonNum(m, "tz", 0));
    linkReply(m, true, "");
  } else if (c == "get") {
    linkSend(settingsJson());
  } else if (c == "set") {
    settings.maxVolume = constrain(jsonNum(m, "maxVol", settings.maxVolume), 1, 33);
    settings.bedOn = jsonNum(m, "bedOn", settings.bedOn) != 0;
    settings.bedStart = constrain(jsonNum(m, "bedStart", settings.bedStart), 0, 1439);
    settings.bedEnd = constrain(jsonNum(m, "bedEnd", settings.bedEnd), 0, 1439);
    settings.bedVolume = constrain(jsonNum(m, "bedVol", settings.bedVolume), 1, 33);
    settings.bedSleepMin = constrain(jsonNum(m, "bedSleep", settings.bedSleepMin), 0, 600);
    settings.napAfterMin = constrain(jsonNum(m, "napAfter", settings.napAfterMin), 0, 600);
    settings.deepAfterMin = constrain(jsonNum(m, "deepAfter", settings.deepAfterMin), 0, 6000);
    if (jsonHas(m, "name")) {
      settingsSetName(jsonStr(m, "name"));
      Serial.printf("name: \"%s\"\n", settings.name);
    }
    settingsChanged();
    if (settings.volume > volumeLimit()) setVolume(volumeLimit());
    linkReply(m, true, "");
    linkSendState();
  } else if (c == "state") {
    linkSendState();
  } else if (c == "play") {
    playerResume();
    linkReply(m, true, "");
  } else if (c == "pause") {
    playerPause();
    linkReply(m, true, "");
  } else if (c == "next" || c == "prev") {
    playerSkip(c == "next" ? 1 : -1);
    linkReply(m, true, "");
  } else if (c == "stop") {
    playerStop();
    linkReply(m, true, "");
  } else if (c == "vol") {
    setVolume((int)jsonNum(m, "v", settings.volume));
    linkReply(m, true, "");
  } else if (c == "seek") {
    playerSeekBy((int)jsonNum(m, "by", 0));
    linkReply(m, true, "");
  } else if (c == "sleep") {
    long minutes = jsonNum(m, "min", 0);
    sleepAtMs = minutes > 0 ? (millis() + (uint32_t)minutes * 60000UL) | 1 : 0;
    linkReply(m, true, "");
    linkSendState();
  } else if (c == "wifi") {
    // The radio changes over a moment later, once this answer has gone out.
    bool on = jsonNum(m, "on", 1) != 0;
    if (on && !hotspot) hotspotWantedMs = (millis() + 400) | 1;
    if (!on && hotspot) hotspotCloseMs = (millis() + 400) | 1;
    String out = String("{\"e\":\"wifi\",\"on\":") + (on ? 1 : 0) + ",\"ssid\":\"" + apName + "\",\"ip\":\"192.168.4.1\"";
    if (jsonHas(m, "id")) out += ",\"id\":" + String(jsonNum(m, "id", 0));
    linkSend(out + "}");
  } else if (c == "incoming") {
    String uid = jsonStr(m, "uid");
    playerIncoming(uid.c_str(), jsonStr(m, "base"), jsonStr(m, "names"));
    linkReply(m, true, "");
  } else if (c == "done") {
    playerIncomingDone(jsonStr(m, "uid").c_str());
    linkReply(m, true, "");
  } else if (c == "nocard") {
    Serial.printf("card %s: the phone has nothing for it\n", jsonStr(m, "uid").c_str());
  } else {
    linkReply(m, false, "unknown command");
  }
}

// A command that came over the hotspot (POST /cmd). Whoever is on the hotspot knew its password,
// which is made from the box's secret: that is the sign-in.
String linkHandleHttp(const String &m) {
  String answer;
  bool wasAuthed = linkAuthed;
  linkHttpAnswer = &answer;
  linkAuthed = true;
  linkHandle(m);
  if (jsonStr(m, "c") != "state") answer += playerStateJson() + "\n";
  linkAuthed = wasAuthed;
  linkHttpAnswer = nullptr;
  linkStateWanted = false;
  return answer;
}

// ---------------------------------------------------------------- on, off, and the loop's share

void linkBegin() {
  if (linkUp || hotspot) return;
  if (!linkLock) linkLock = xSemaphoreCreateMutex();
  linkStream.onConnect([](const BLEConnInfo &) {
    linkConnected = true;
    linkAuthed = false;
    Serial.println("link: something connected over Bluetooth");
  });
  linkStream.onDisconnect([](const BLEConnInfo &, uint8_t) {
    linkConnected = false;
    linkAuthed = false;
    Serial.println("link: Bluetooth connection closed");
  });
  BTStatus status = linkStream.begin(apName);
  linkUp = (bool)status;
  if (!linkUp) Serial.printf("link: Bluetooth did not start (%s)\n", status.toString());
  else Serial.printf("link: Bluetooth on as \"%s\"\n", apName.c_str());
  settingsEnsureSecret();
}

void linkEnd() {
  if (!linkUp) return;
  linkStream.end();
  BLE.end(false);
  linkUp = false;
  linkConnected = false;
  linkAuthed = false;
}

// Call from the loop.
void serviceLink() {
  if (!linkUp) return;
  while (linkStream.available()) {
    char ch = (char)linkStream.read();
    if (ch == '\n' || ch == '\r') {
      if (linkLine.length()) linkHandle(linkLine);
      linkLine = "";
    } else if (linkLine.length() < 4000) {
      linkLine += ch;
    }
  }
  static uint32_t lastStateMs = 0;
  bool playing = trackLoaded && !trackPaused;
  if (linkReady() && (linkStateWanted || (playing && millis() - lastStateMs > 5000))) {
    linkStateWanted = false;
    lastStateMs = millis();
    linkSend(playerStateJson());
  }
}
