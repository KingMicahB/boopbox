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
//             "napAfter":1,"deepAfter":5,"offDeep":0,"napLook":500,"offLook":2000,"name":"Kids' room"}   any of these
//                                                       ("name":"" = no name; the power ones: power.h)
//             also "volPer":1,"volBurst":0,"songPer":1,"songBurst":300,"volQuick":0,"songQuick":0: how the
//             knobs are read (knobs.h); "beep":1 = a short tone when a turn has been taken
//   {"c":"state"}                                       -> {"e":"state",...}
//   {"c":"play"} {"c":"pause"} {"c":"next"} {"c":"prev"} {"c":"stop"}
//   {"c":"vol","v":12}   {"c":"seek","by":-10}   {"c":"sleep","min":20}   (0 = no sleep timer)
//   {"c":"card","uid":"04A1B2C3"}                       play that card, as if it had been put on the box
//   {"c":"wifi","on":1}                                 -> {"e":"wifi","on":1,"home":0,"ssid":..,"ip":..}: the hotspot
//   {"c":"wifi","on":1,"home":1,"phone":"192.168.1.23","port":8123,"key":"<32 hex>"}
//                                                       -> {"e":"wifi","on":1,"home":1,..}: the box joins a network it
//                                                       knows and calls the phone there (GET /<key>/here); with no
//                                                       network known the answer says "home":0 and it is the hotspot.
//                                                       If the home network does not work the box comes back to
//                                                       Bluetooth and says {"e":"wififail","why":"none"|"weak"|"password"|"join"|
//                                                       "phone","seen":["names it can hear"]} at the next sign-in.
//                                                       With "fall":1 it does not come back first: it opens its
//                                                       hotspot at once (the answer says "fall":1 too), and the
//                                                       "wififail" is said when Bluetooth is next on.
//   {"c":"netadd","ssid":"Home","nonce":"<16 bytes hex>","pass":"<scrambled, hex>"}   a network the box may join
//   {"c":"scan"}                                        -> ok; the box goes off Bluetooth for a few seconds to look,
//                                                       and says {"e":"nets","seen":["names it can hear"]} at the next sign-in
//   {"c":"netdel","ssid":"Home"}                      (the names it knows are in {"e":"settings"}: "nets")
//   {"c":"coming","uid":"04A1B2C3"}                     the phone has that card and is about to send it
//   {"c":"incoming","uid":"04A1B2C3","base":"http://192.168.4.2:8123/04A1B2C3/","names":"001.mp3,002.mp3"}
//                                                       the phone is sending this card; until a song
//                                                       has landed it can be played from base + name
//   {"c":"done","uid":"04A1B2C3"}                       all of it has been sent
// The cards on the box (cards.h):
//   {"c":"cards"}                                       -> one {"e":"cardinfo",...} per card, then
//                                                       {"e":"cards","n":12,"sdFreeMB":51234}
//   {"c":"cards","after":"04A1B2C3","max":20}           the same in pieces: the cards after that one
//                                                       ("more":1 in the last line = there are more)
//   {"c":"cardget","uid":"04A1B2C3"}                    -> {"e":"cardinfo","uid":..,"name":"Gruffalo","n":11,
//                                                       "kb":48211,"done":1,"lift":"pause","grace":3,
//                                                       "again":"continue","song":2,"sec":41,
//                                                       "files":["001.mp3",...]}
//                                                       (done 0 = only part of it has arrived; again "" =
//                                                       nothing said; song / sec = its kept place, if any)
//   {"c":"cardset","uid":"04A1B2C3","lift":"keep","grace":3,"again":"restart","shuffle":0,"sleep":0,"place":0}
//                                                       its rules, any of them (lift.h); "place":0 forgets
//                                                       where it had got to, "song":2,"sec":41 sets it.
//                                                       Answer: its {"e":"cardinfo"}
//   {"c":"cardrm","uid":"04A1B2C3"}                     the box forgets the card: its songs are deleted
//   Adding a card, or giving one other songs, is the sending that was there already: "wifi",
//   then its files over Wi-Fi (http.h), "incoming" / "done". Songs are too big for Bluetooth.
//   {"c":"nocard","uid":"04A1B2C3"}                     the phone has nothing for that card
//   {"c":"lift","uid":"04A1B2C3","mode":"stop","grace":3,"again":"continue","shuffle":0,"sleep":0}
//                                                       what taking that card away does: "stop", "pause" or
//                                                       "keep" (playing: a card that is only tapped), after
//                                                       that many seconds to put it back; and, if said, what
//                                                       touching the box with it again does: "continue" or
//                                                       "restart"; its songs in a new order each time; and
//                                                       a sleep timer of its own, in minutes (lift.h)
// Box to phone:
//   {"e":"card","uid":"04A1B2C3","have":0}              a card was put on that the box has not got
//                                                       (have 1: only part of it)
//   {"e":"state","uid":..,"card":..,"i":0,"n":11,"on":1,"paused":0,"pos":12,"dur":138,"vol":18,
//    "limit":33,"bed":0,"sleep":0,"fromPhone":0}        whenever something changes, and every 5 s while playing
//                                                       ("wait":1 = the song is still on its way from the phone)
//   {"e":"ok","id":7}   {"e":"err","id":7,"why":"..."}
#pragma once

BLEStream linkStream(1024);
SemaphoreHandle_t linkLock = nullptr;
bool linkUp = false;              // Bluetooth is switched on
volatile bool linkConnected = false;
volatile bool linkAuthed = false;
volatile bool linkStateWanted = false;  // something changed: tell the phone from the main loop
volatile uint32_t linkAuthedMs = 0;  // when the phone signed in
uint8_t linkNonce[16];
String linkLine;
#if BOOPBOX_HEADPHONES
void headphonesCommand(const String &m);
void headphonesStop();
#endif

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

String settingsJsonRest();

// {"e":"settings","nets":[the Wi-Fi networks the box knows, by name],...}
String settingsJson() {
  String known = "[";
  for (int i = 0; i < netCount; i++) known += String(i ? "," : "") + "\"" + jsonEscape(nets[i].ssid) + "\"";
  return String("{\"e\":\"settings\",\"nets\":") + known + "]," + settingsJsonRest().substring(1);
}

String settingsJsonRest() {
  return String("{\"e\":\"settings\",\"maxVol\":") + settings.maxVolume + ",\"bedOn\":" + (settings.bedOn ? 1 : 0) +
         ",\"bedStart\":" + settings.bedStart + ",\"bedEnd\":" + settings.bedEnd + ",\"bedVol\":" + settings.bedVolume +
         ",\"bedSleep\":" + settings.bedSleepMin + ",\"napAfter\":" + settings.napAfterMin + ",\"deepAfter\":" +
         settings.deepAfterMin + ",\"offDeep\":" + (settings.offDeep ? 1 : 0) + ",\"napLook\":" + settings.napLookMs + ",\"offLook\":" + settings.offLookMs + ",\"volPer\":" + settings.knobVolPer + ",\"volBurst\":" + settings.knobVolBurstMs + ",\"songPer\":" + settings.knobSongPer + ",\"songBurst\":" + settings.knobSongBurstMs + ",\"volQuick\":" + (settings.knobVolQuick ? 1 : 0) + ",\"songQuick\":" + (settings.knobSongQuick ? 1 : 0) + ",\"beep\":" + (settings.knobBeep ? 1 : 0) + ",\"name\":\"" + jsonEscape(settings.name) + "\",\"clock\":" + (clockKnown ? minutesNow() : -1) + ",\"sdFreeMB\":" + String(sdFreeMb) + "}";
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
    linkAuthedMs = millis();
    if (!settings.paired) {
      settings.paired = true;
      settingsChanged();
    }
    Serial.println("link: phone connected");
    linkSend(String("{\"e\":\"auth\",\"ok\":1,\"mac\":\"") + toHex(mine, sizeof mine) + "\"}");
    linkSendState();
    if (wifiReport.length()) {  // the home network was tried and did not work: the phone hears why
      linkSend(wifiReport);
      wifiReport = "";
    }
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
    settings.offDeep = jsonNum(m, "offDeep", settings.offDeep) != 0;
    settings.napLookMs = constrain(jsonNum(m, "napLook", settings.napLookMs), 100, 5000);
    settings.knobVolPer = constrain(jsonNum(m, "volPer", settings.knobVolPer), 1, 6);
    settings.knobVolBurstMs = constrain(jsonNum(m, "volBurst", settings.knobVolBurstMs), 0, 2000);
    settings.knobSongPer = constrain(jsonNum(m, "songPer", settings.knobSongPer), 1, 6);
    settings.knobSongBurstMs = constrain(jsonNum(m, "songBurst", settings.knobSongBurstMs), 0, 2000);
    settings.knobVolQuick = jsonNum(m, "volQuick", settings.knobVolQuick) != 0;
    settings.knobSongQuick = jsonNum(m, "songQuick", settings.knobSongQuick) != 0;
    settings.knobBeep = jsonNum(m, "beep", settings.knobBeep) != 0;
    long offLook = jsonNum(m, "offLook", settings.offLookMs);
    settings.offLookMs = offLook <= 0 ? 0 : constrain(offLook, 500, 10000);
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
  } else if (c == "card") {
    // The phone starts a card, as if it had been put on the box (and with nothing to lift: it
    // plays until something else stops it). A card the box has not got is asked for as always.
    String uid = jsonStr(m, "uid");
    if (!liftUidOk(uid.c_str())) {
      linkReply(m, false, "no such card");
    } else {
      linkReply(m, true, "");
      playerCardOn(uid.c_str());
      linkSendState();
    }
  } else if (c == "vol") {
    setVolume((int)jsonNum(m, "v", settings.volume), true);  // (from the phone: nothing = quiet, not a pause)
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
    // "home":1 with where the phone is: join a network the box knows and call the phone there.
    // Without one the box knows (or with nothing said about the phone) it is the hotspot.
    bool home = false;
    if (on && !hotspot && homeStep == HOME_NO) {
      String key = jsonStr(m, "key");
      long port = jsonNum(m, "port", 0);
      home = jsonNum(m, "home", 0) != 0 && netCount > 0 && port > 0 && port < 65536 && key.length() >= 16 && key.length() < sizeof phoneAt.key &&
             phoneAt.ip.fromString(jsonStr(m, "phone"));
      if (home) {
        phoneAt.port = (uint16_t)port;
        strlcpy(phoneAt.key, key.c_str(), sizeof phoneAt.key);
        wifiReport = "";
        homeFall = jsonNum(m, "fall", 0) != 0;
        homeWantedMs = (millis() + 400) | 1;
      } else {
        hotspotWantedMs = (millis() + 400) | 1;
      }
    }
    if (!on && (hotspot || homeStep != HOME_NO)) hotspotCloseMs = (millis() + 400) | 1;
    String out = String("{\"e\":\"wifi\",\"on\":") + (on ? 1 : 0) + ",\"home\":" + (home ? 1 : 0) + ",\"fall\":" + (home && homeFall ? 1 : 0) + ",\"nets\":" + netCount + ",\"ssid\":\"" + apName +
                 "\",\"ip\":\"192.168.4.1\"";
    if (jsonHas(m, "id")) out += ",\"id\":" + String(jsonNum(m, "id", 0));
    linkSend(out + "}");
  } else if (c == "incoming") {
    String uid = jsonStr(m, "uid");
    playerIncoming(uid.c_str(), jsonStr(m, "base"), jsonStr(m, "names"));
    linkReply(m, true, "");
  } else if (c == "done") {
    playerIncomingDone(jsonStr(m, "uid").c_str());
    linkReply(m, true, "");
  } else if (c == "cards") {
    cardsList(jsonStr(m, "after"), (int)jsonNum(m, "max", 0), m);
  } else if (c == "cardget" || c == "cardset" || c == "cardrm") {
    String uid = jsonStr(m, "uid"), out;
    uid.toUpperCase();
    const char *why = nullptr;
    {
      PlayerGuard g;  // (let go again before anything is sent)
      if (!sdOk) why = "no SD card";
      else if (!liftUidOk(uid.c_str()) || !CARD.exists(String("/cards/") + uid)) why = "no such card";
      else if (c == "cardrm") {
        if (!cardRemove(uid.c_str())) why = "could not delete it";
      } else {
        if (c == "cardset" && !liftSet(uid.c_str(), jsonStr(m, "lift"), jsonNum(m, "grace", -1), jsonStr(m, "again"), jsonNum(m, "shuffle", -1),
                                       jsonNum(m, "sleep", -1)))
          why = "not a rule";
        if (!why && c == "cardset" && jsonHas(m, "place") && jsonNum(m, "place", 1) == 0) placeForget(uid.c_str());
        // The phone knows where the card had got to (it was played there since): the box picks it up from there.
        if (!why && c == "cardset" && jsonHas(m, "song")) {
          int song = (int)jsonNum(m, "song", 0);
          uint32_t sec = (uint32_t)jsonNum(m, "sec", 0);
          // (The card is playing this moment, most likely because it has just woken the box: it jumps there.)
          if (trackLoaded && strcasecmp(uid.c_str(), playingCard) == 0 && song >= 0 && song < (int)tracks.size()) startTrack(song, sec);
          else placeWrite(uid.c_str(), song, sec);
        }
        if (!why) out = cardJson(uid.c_str(), c == "cardget");
      }
    }
    if (why || !out.length()) {
      linkReply(m, !why, why ? why : "");
      linkSendState();
    } else {
      if (jsonHas(m, "id")) out = out.substring(0, out.length() - 1) + ",\"id\":" + String(jsonNum(m, "id", 0)) + "}";
      linkSend(out);
    }
  } else if (c == "lift") {
    PlayerGuard g;
    linkReply(m, liftSet(jsonStr(m, "uid").c_str(), jsonStr(m, "mode"), jsonNum(m, "grace", 0), jsonStr(m, "again"), jsonNum(m, "shuffle", -1),
                         jsonNum(m, "sleep", -1)),
              "not a card and stop, pause or keep");
  } else if (c == "nocard") {
    Serial.printf("card %s: the phone has nothing for it\n", jsonStr(m, "uid").c_str());
    playerAnswered(jsonStr(m, "uid").c_str(), false);
  } else if (c == "coming") {
    playerAnswered(jsonStr(m, "uid").c_str(), true);
    linkReply(m, true, "");
  } else if (c == "netadd") {
    // The password comes scrambled with the box's secret (the Bluetooth link itself is not
    // secret): each 32 bytes of it are mixed with HMAC(secret, "boopbox-wifi" + nonce + block number).
    String ssid = jsonStr(m, "ssid"), hex = jsonStr(m, "pass");
    uint8_t nonce[16], mixed[64], stream[32], seed[12 + 16 + 1];
    size_t n = hex.length() / 2;
    bool ok = ssid.length() > 0 && ssid.length() <= 32 && n <= sizeof mixed && fromHex(jsonStr(m, "nonce"), nonce, sizeof nonce) && fromHex(hex, mixed, n);
    char pass[65] = "";
    if (ok) {
      memcpy(seed, "boopbox-wifi", 12);
      memcpy(seed + 12, nonce, 16);
      for (size_t i = 0; i < n; i++) {
        if (i % 32 == 0) {
          seed[28] = (uint8_t)(i / 32);
          secretMac(seed, sizeof seed, stream);
        }
        pass[i] = (char)(mixed[i] ^ stream[i % 32]);
      }
      pass[n] = 0;
      ok = netAdd(ssid.c_str(), pass);
    }
    if (ok) Serial.printf("wifi: the phone gave the network \"%s\" (%d known now)\n", ssid.c_str(), netCount);
    linkReply(m, ok, "not a network name and password");
  } else if (c == "scan") {
    // Which networks can the box hear? The answer comes after the look, at the next sign-in.
    bool can = !hotspot && homeStep == HOME_NO && !hotspotWantedMs && !homeWantedMs;
    if (can) lookWantedMs = (millis() + 400) | 1;
    linkReply(m, can, "busy fetching a card");
  } else if (c == "netdel") {
    netForget(jsonStr(m, "ssid").c_str());
    linkReply(m, true, "");
#if BOOPBOX_HEADPHONES
  } else if (c == "hp") {  // Bluetooth headphones: headphones.h
    headphonesCommand(m);
#endif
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
  answer += playerStateJson() + "\n";  // (also for "state": over Bluetooth that one is answered later, from the loop)
  linkAuthed = wasAuthed;
  linkHttpAnswer = nullptr;
  linkStateWanted = false;
  return answer;
}

// ---------------------------------------------------------------- on, off, and the loop's share

// Every time the Bluetooth radio speaks or listens it draws a burst of current, and wired
// earphones play that as a tick. Left to themselves the box calls out 25 to 50 times a second
// when no phone is connected, and a connected phone is spoken with 20 to 30 times a second: a
// fast ticking under the music. So while sound is coming out of earphones, the box calls out and
// speaks with the phone only about once a second (the price: a button in the app takes up to
// that long to arrive). Through the loudspeaker, and while nothing plays, the link is brisk.
uint16_t linkQuietMs = 1000;                // "pace <ms>" on the serial port changes it, to listen
volatile uint16_t linkConnHandle = 0xFFFF;  // the connection, for asking the phone to change pace
int8_t linkAdvPace = -1;                    // what calling out is set to: -1 not yet, 0 brisk, 1 quiet
int8_t linkConnPace = -1;                   // what this connection has been asked for, the same way

void serviceLinkPace() {
  bool quiet = outputsOn && earphones;  // (through the loudspeaker the clicks are not heard: stay brisk)
  if (linkAdvPace != (int8_t)quiet) {
    BLEAdvertising advertising = BLE.getAdvertising();
    bool callingOut = !linkConnected;
    if (callingOut) advertising.stop();
    advertising.setInterval(quiet ? linkQuietMs : 150, quiet ? linkQuietMs + linkQuietMs / 4 : 250);
    if (callingOut) advertising.start();
    linkAdvPace = quiet;
  }
  if (!linkReady()) {
    linkConnPace = -1;
    return;
  }
  // Not straight after the phone has connected: it is still finding its way round the box then,
  // which at a slow pace would take many seconds.
  if (linkConnPace == (int8_t)quiet || millis() - linkAuthedMs < 1500 || linkConnHandle == 0xFFFF) return;
  if (quiet || linkConnPace == 1) {  // (a link that was never slowed down is left as the phone set it up)
    BLEConnParams pace;
    pace.maxInterval = quiet ? min(3200, linkQuietMs * 4 / 5) : 40;  // in units of 1.25 ms
    pace.minInterval = quiet ? max(6, pace.maxInterval * 3 / 4) : 24;
    pace.latency = 0;
    pace.timeout = quiet ? min(3200, max(600, linkQuietMs * 6 / 10)) : 400;  // in units of 10 ms
    BTStatus status = BLE.createServer().updateConnParams(linkConnHandle, pace);
    if (!status) Serial.printf("link: could not ask the phone for a %s pace (%s)\n", quiet ? "quiet" : "brisk", status.toString());
  }
  linkConnPace = quiet;
}

void linkBegin() {
  if (linkUp || hotspot) return;
  if (!linkLock) linkLock = xSemaphoreCreateMutex();
  linkStream.onConnect([](const BLEConnInfo &connection) {
    linkConnHandle = connection.getHandle();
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
  linkAdvPace = -1;
  linkConnPace = -1;
  if (linkUp) {
    BLE.createServer().onConnParamsUpdate([](BLEServer &, const BLEConnInfo &connection) {
      Serial.printf("link: the phone is spoken with every %u ms now\n", (unsigned)(connection.getInterval() * 5 / 4));
    });
  }
  if (!linkUp) Serial.printf("link: Bluetooth did not start (%s)\n", status.toString());
  else Serial.printf("link: Bluetooth on as \"%s\"\n", apName.c_str());
  settingsEnsureSecret();
}

void linkEnd() {
  if (!linkUp) return;
#if BOOPBOX_HEADPHONES
  headphonesStop();  // the headphone part first, in good order (headphones.h)
#endif
  linkStream.end();
  BLE.end(false);
  linkUp = false;
  linkConnected = false;
  linkAuthed = false;
}

// Call from the loop.
void serviceLink() {
  if (!linkUp) return;
  serviceLinkPace();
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
