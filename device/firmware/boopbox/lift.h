// A card's two rules, chosen per card in the phone app.
//
// What taking it off the reader does: stop, pause, or keep playing ("keep" makes it a card that
// is only tapped; the other two are cards that have to stay on). With the app's grace period:
// that long to put the card back before anything happens.
//
// What touching the box with it again does: "continue" (it picks up where it stopped, also after
// other cards and after the box was off: the place is kept beside its songs, in
// /cards/<UID>/place) or "restart" (always from its first song; for a tapped card also when it
// is tapped again while it plays). A card nothing was said about carries on if its songs are
// still loaded and otherwise starts from the beginning, as the box always did.
//
// The phone says them over the link ({"c":"lift"} and {"c":"cardset"}, link.h). The box keeps
// them beside the card's songs, in /cards/<UID>/lift (one line: "stop 3 restart"), so they hold
// with no phone near. A card nothing was ever said about pauses at once.
//
// Everything here is called with the player's lock held (player.h).
#pragma once

enum : uint8_t { LIFT_PAUSE, LIFT_STOP, LIFT_KEEP };
enum : uint8_t { AGAIN_UNSAID, AGAIN_CONTINUE, AGAIN_RESTART };

// The rule last looked up or heard: of the card `uid`.
struct LiftRule {
  char uid[24] = "";
  uint8_t mode = LIFT_PAUSE;
  uint8_t graceSec = 0;
  uint8_t again = AGAIN_UNSAID;
} lift;
uint32_t liftAtMs = 0;  // the playing card was taken away: its rule is carried out then (0 = nothing waiting)

const char *liftName(uint8_t mode) {
  return mode == LIFT_STOP ? "stop" : mode == LIFT_KEEP ? "keep" : "pause";
}

// -1 = not one of the three.
int liftModeOf(const String &name) {
  return name == "stop" ? LIFT_STOP : name == "pause" ? LIFT_PAUSE : name == "keep" ? LIFT_KEEP : -1;
}

const char *againName(uint8_t again) {
  return again == AGAIN_CONTINUE ? "continue" : again == AGAIN_RESTART ? "restart" : "";
}

// -1 = neither.
int againOf(const String &name) {
  return name == "continue" ? AGAIN_CONTINUE : name == "restart" ? AGAIN_RESTART : -1;
}

// A card's number and nothing else (it becomes part of a file's path).
bool liftUidOk(const char *uid) {
  size_t n = strlen(uid);
  if (n < 1 || n > 20) return false;
  for (size_t i = 0; i < n; i++)
    if (!isalnum((unsigned char)uid[i])) return false;  // (letters too: a card with no sticker yet is "shelf<number>" in the app)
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
  lift.again = AGAIN_UNSAID;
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
  int second = space < 0 ? -1 : line.indexOf(' ', space + 1);
  int again = second < 0 ? -1 : againOf(line.substring(second + 1));
  if (again >= 0) lift.again = (uint8_t)again;
}

// The phone says what card `uid`'s rules are; "" or a negative number = leave that one as it is.
// False = not a card, or not a rule.
bool liftSet(const char *uid, const String &modeName, long graceSec, const String &againWord) {
  int mode = modeName.length() ? liftModeOf(modeName) : -2;
  int again = againWord.length() ? againOf(againWord) : -2;
  if (mode == -1 || again == -1 || !liftUidOk(uid)) return false;
  liftRuleFor(uid);
  LiftRule was = lift;
  if (mode >= 0) lift.mode = (uint8_t)mode;
  if (graceSec >= 0) lift.graceSec = (uint8_t)constrain(graceSec, 0L, 30L);
  if (again >= 0) lift.again = (uint8_t)again;
  bool changed = lift.mode != was.mode || lift.graceSec != was.graceSec || lift.again != was.again;
  if (changed) {
    Serial.printf("card %s: taken away = %s, after %u s; touched again = %s\n", uid, liftName(lift.mode), lift.graceSec,
                  lift.again == AGAIN_UNSAID ? "as ever" : againName(lift.again));
  }
  // Kept with the card's songs once the box has them (sending a card clears its folder of
  // everything that is not a song, so the phone says it again after sending).
  if (sdOk && CARD.exists(String("/cards/") + uid) && (changed || !CARD.exists(liftFile(uid)))) {
    File f = CARD.open(liftFile(uid), FILE_WRITE);
    if (f) {
      f.printf("%s %u %s\n", liftName(lift.mode), lift.graceSec, againName(lift.again));
      f.close();
    }
  }
  return true;
}

// ---------------------------------------------------------------- a card's place
//
// Where a "continue" card had got to: /cards/<UID>/place, one line, "<song, counted from 0>
// <seconds into it>". Written when the card stops sounding and at each new song; taken away when
// the card has played to its end.

String placeFile(const char *uid) {
  return String("/cards/") + uid + "/place";
}

void placeWrite(const char *uid, int song, uint32_t sec) {
  if (!sdOk || !liftUidOk(uid) || !CARD.exists(String("/cards/") + uid)) return;
  File f = CARD.open(placeFile(uid), FILE_WRITE);
  if (!f) return;
  f.printf("%d %u\n", song, (unsigned)sec);
  f.close();
}

void placeForget(const char *uid) {
  if (sdOk && liftUidOk(uid) && CARD.exists(placeFile(uid))) CARD.remove(placeFile(uid));
}

// False = the card has no place kept (it starts from the beginning).
bool placeRead(const char *uid, int &song, uint32_t &sec) {
  if (!sdOk || !liftUidOk(uid) || !CARD.exists(placeFile(uid))) return false;
  File f = CARD.open(placeFile(uid));
  if (!f) return false;
  String line = f.readStringUntil('\n');
  f.close();
  line.trim();
  int space = line.indexOf(' ');
  if (space < 1) return false;
  song = (int)line.substring(0, space).toInt();
  sec = (uint32_t)line.substring(space + 1).toInt();
  return song >= 0;
}
