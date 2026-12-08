// What taking a card off the reader does: stop, pause, or keep playing. It is chosen per card in
// the phone app (the card's own "card lifted off" setting, or the app's default, or the app's
// "for all cards" override), with the app's grace period: that long to put the card back before
// anything happens.
//
// The phone says it over the link ({"c":"lift"}, link.h) whenever the box has a card on it or
// playing, and after sending a card. The box keeps it beside the card's songs, in
// /cards/<UID>/lift (one line: "stop 3"), so it holds with no phone near. A card nothing was
// ever said about pauses at once, as the box always did.
//
// Everything here is called with the player's lock held (player.h).
#pragma once

enum : uint8_t { LIFT_PAUSE, LIFT_STOP, LIFT_KEEP };

// The rule last looked up or heard: of the card `uid`.
struct LiftRule {
  char uid[24] = "";
  uint8_t mode = LIFT_PAUSE;
  uint8_t graceSec = 0;
} lift;
uint32_t liftAtMs = 0;  // the playing card was taken away: its rule is carried out then (0 = nothing waiting)

const char *liftName(uint8_t mode) {
  return mode == LIFT_STOP ? "stop" : mode == LIFT_KEEP ? "keep" : "pause";
}

// -1 = not one of the three.
int liftModeOf(const String &name) {
  return name == "stop" ? LIFT_STOP : name == "pause" ? LIFT_PAUSE : name == "keep" ? LIFT_KEEP : -1;
}

// A card's number and nothing else (it becomes part of a file's path).
bool liftUidOk(const char *uid) {
  size_t n = strlen(uid);
  if (n < 1 || n > 20) return false;
  for (size_t i = 0; i < n; i++)
    if (!isxdigit((unsigned char)uid[i])) return false;
  return true;
}

String liftFile(const char *uid) {
  return String("/cards/") + uid + "/lift";
}

// Makes `lift` the rule of card `uid`: the one in hand if it is that card's, else the SD card's.
void liftRuleFor(const char *uid) {
  if (strcmp(lift.uid, uid) == 0) return;
  strlcpy(lift.uid, uid, sizeof lift.uid);
  lift.mode = LIFT_PAUSE;
  lift.graceSec = 0;
  if (!sdOk || !liftUidOk(uid) || !CARD.exists(liftFile(uid))) return;
  File f = CARD.open(liftFile(uid));
  if (!f) return;
  String line = f.readStringUntil('\n');
  f.close();
  line.trim();
  int space = line.indexOf(' ');
  int mode = liftModeOf(space < 0 ? line : line.substring(0, space));
  if (mode < 0) return;
  lift.mode = (uint8_t)mode;
  lift.graceSec = (uint8_t)constrain(space < 0 ? 0L : line.substring(space + 1).toInt(), 0L, 30L);
}

// The phone says what card `uid`'s rule is. False = not a rule.
bool liftSet(const char *uid, const String &modeName, long graceSec) {
  int mode = liftModeOf(modeName);
  if (mode < 0 || !liftUidOk(uid)) return false;
  uint8_t grace = (uint8_t)constrain(graceSec, 0L, 30L);
  liftRuleFor(uid);
  bool changed = lift.mode != mode || lift.graceSec != grace;
  lift.mode = (uint8_t)mode;
  lift.graceSec = grace;
  if (changed) Serial.printf("card %s: taken away = %s, after %u s\n", uid, liftName(lift.mode), lift.graceSec);
  // Kept with the card's songs once the box has them (sending a card clears its folder of
  // everything that is not a song, so the phone says it again after sending).
  if (sdOk && CARD.exists(String("/cards/") + uid) && (changed || !CARD.exists(liftFile(uid)))) {
    File f = CARD.open(liftFile(uid), FILE_WRITE);
    if (f) {
      f.printf("%s %u\n", liftName(lift.mode), lift.graceSec);
      f.close();
    }
  }
  return true;
}
