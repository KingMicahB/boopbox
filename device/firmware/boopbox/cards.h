// The cards the box has, for the phone: which they are, what one of them holds, and forgetting
// one. Asked for over the link ({"c":"cards"}, "cardget", "cardset", "cardrm": link.h), which
// works over Bluetooth and, while Wi-Fi is on, over POST /cmd alike.
//
// A card is its folder on the SD card, /cards/<UID>/: its songs ("001.mp3", ...), card.json
// (written last by the app, with the card's name and the songs' titles), and the box's own two
// small files beside them: "lift" (the card's rules) and "place" (where it had got to), lift.h.
//
// Songs themselves do not come over Bluetooth (far too slow): a new card, or other songs for a
// card, are sent the way they always were, over Wi-Fi (http.h).
//
// Everything here is called with the player's lock held, or from the main loop.
#pragma once

extern String *linkHttpAnswer;  // link.h
void linkSend(const String &json);
bool jsonHas(const String &m, const char *key);
long jsonNum(const String &m, const char *key, long fallback);
String jsonStr(const String &m, const char *key);

// The card's name as the app wrote it into card.json ("" = none, or the card is not complete).
String cardName(const char *uid) {
  File f = CARD.open(String("/cards/") + uid + "/card.json");
  if (!f) return "";
  char head[200];  // {"name":"...", comes first
  size_t n = f.read((uint8_t *)head, sizeof head - 1);
  f.close();
  if (n > sizeof head - 1) n = 0;
  head[n] = 0;
  String text = head;
  // (A name cut off by the 200 bytes loses its end, and may not end in half a letter.)
  String name = jsonStr(text, "name");
  int len = name.length();
  while (len > 0 && n == sizeof head - 1 && ((uint8_t)name[len - 1] & 0x80)) len--;
  return name.substring(0, len);
}

// {"e":"cardinfo",...} of one card. `files` = with the names of its songs.
String cardJson(const char *uid, bool files) {
  String folder = String("/cards/") + uid;
  int songs = 0;
  uint64_t bytes = 0;
  bool complete = false;
  String names;
  File dir = CARD.open(folder);
  if (dir && dir.isDirectory()) {
    std::vector<String> found;
    for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
      String name = e.name();
      if (!e.isDirectory() && e.size() > 0 && isSoundFile(name)) {
        songs++;
        bytes += e.size();
        if (files && found.size() < 300) found.push_back(name);
      } else if (name == "card.json") {
        complete = true;
      }
      e.close();
    }
    std::sort(found.begin(), found.end(), [](const String &a, const String &b) { return strcasecmp(a.c_str(), b.c_str()) < 0; });
    for (size_t i = 0; i < found.size(); i++) names += String(i ? "," : "") + "\"" + jsonEscape(found[i]) + "\"";
  }
  if (dir) dir.close();
  // (Its rules are read without disturbing the rule in hand, which is the playing card's.)
  LiftRule kept = lift;
  lift.uid[0] = 0;
  liftRuleFor(uid);
  LiftRule rule = lift;
  lift = kept;
  String out = String("{\"e\":\"cardinfo\",\"uid\":\"") + uid + "\",\"name\":\"" + jsonEscape(cardName(uid)) + "\",\"n\":" + songs +
               ",\"kb\":" + String((uint32_t)((bytes + 1023) >> 10)) + ",\"done\":" + (complete ? 1 : 0) + ",\"lift\":\"" + liftName(rule.mode) +
               "\",\"grace\":" + rule.graceSec + ",\"again\":\"" + againName(rule.again) + "\",\"shuffle\":" + (rule.shuffle ? 1 : 0) +
               ",\"sleep\":" + rule.sleepMin;
  int song = 0;
  uint32_t sec = 0;
  if (placeRead(uid, song, sec)) out += String(",\"song\":") + song + ",\"sec\":" + String(sec);
  if (strcmp(uid, playingCard) == 0) out += ",\"loaded\":1";
  if (files) out += ",\"files\":[" + names + "]";
  return out + "}";
}

// Every card, one line each, in the order of their numbers; then a last line that says how many.
// `after` = only the cards after that number, `max` = at most so many (0 = all): for a phone that
// would rather ask in pieces. `m` = the phone's message, for its "id".
void cardsList(const String &after, int max = 0, const String &m = "") {
  std::vector<String> uids;
  if (sdOk) {
    File dir = CARD.open("/cards");
    for (File e = dir ? dir.openNextFile() : File(); e; e = dir.openNextFile()) {
      String uid = e.name();
      if (e.isDirectory() && liftUidOk(uid.c_str()) && (!after.length() || strcasecmp(uid.c_str(), after.c_str()) > 0)) uids.push_back(uid);
      e.close();
    }
    if (dir) dir.close();
  }
  std::sort(uids.begin(), uids.end(), [](const String &a, const String &b) { return strcasecmp(a.c_str(), b.c_str()) < 0; });
  size_t count = max > 0 && (size_t)max < uids.size() ? (size_t)max : uids.size();
  for (size_t i = 0; i < count; i++) {
    String line;
    {
      PlayerGuard g;  // (taken card by card, and let go before the radio: a long list must not hold up the music)
      line = cardJson(uids[i].c_str(), false);
    }
    linkSend(line);
  }
  String out = String("{\"e\":\"cards\",\"n\":") + (int)count + ",\"more\":" + (count < uids.size() ? 1 : 0) + ",\"sdFreeMB\":" + String(sdFreeMb);
  if (m.length() && jsonHas(m, "id")) out += ",\"id\":" + String(jsonNum(m, "id", 0));
  linkSend(out + "}");
}

// The box forgets a card: its songs and everything beside them. False = it could not be deleted.
bool cardRemove(const char *uid) {
  playerReleaseCard(uid);
  if (incoming.active && strcmp(incoming.uid, uid) == 0) playerIncomingDone(uid);  // (it was on its way: no more of it is played)
  if (strcmp(lift.uid, uid) == 0) lift.uid[0] = 0;
  bool gone = removeTree(String("/cards/") + uid);
  measureFreeSpace();
  Serial.printf("card %s: %s\n", uid, gone ? "forgotten (the phone asked)" : "could not be deleted");
  return gone;
}
