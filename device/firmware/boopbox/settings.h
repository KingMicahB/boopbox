// What the box remembers through a power cut (in the ESP32's own flash), and its clock.
#pragma once

struct Settings {
  uint8_t volume = 18;      // 0 quietest .. 33 loudest
  uint8_t maxVolume = 33;   // the grown-up's limit
  bool bedOn = false;       // bedtime: a lower limit and a sleep timer between two times of day
  uint16_t bedStart = 19 * 60, bedEnd = 7 * 60;  // minutes from midnight
  uint8_t bedVolume = 14;
  uint16_t bedSleepMin = 30;  // a card tapped at bedtime stops after this long (0 = plays on)
  // The box runs from a battery and has no switch (power.h).
  uint16_t napAfterMin = 1;   // nothing playing for this long: low power, a card or a knob wakes it (0 = never)
  uint16_t deepAfterMin = 5;  // and after this long: off, only a knob wakes it (0 = never)
  bool offDeep = false;       // off = the chip's deepest sleep: least current, but only knob 2 wakes it
  uint16_t napLookMs = 500;   // in low power the reader is looked at this often
  uint16_t offLookMs = 2000;  // "off" is a slower nap: a look this often, so a card still wakes the box (0 = really off)
  bool readerSleeps = false;  // off: the reader is sent to its own power-down too (reader.h says why that is a choice)
  // How the two knobs are read (knobs.h): this many clicks make one step (1 = every click), and
  // clicks that follow one another faster than the "burst" time count as one (0 = every click counts).
  uint8_t knobVolPer = 1;
  uint16_t knobVolBurstMs = 0;
  uint8_t knobSongPer = 1;
  uint16_t knobSongBurstMs = 300;  // a quick flick of the song knob is one song, not three
  // What a quick turn is, when there is a "burst" time: false = one step, as above. true = something of its
  // own: on the volume knob it pauses (down) or plays (up), and only a slow turn changes the volume; on the
  // song knob it is the next or the last song, and a slow turn moves within the song.
  bool knobVolQuick = false;
  bool knobSongQuick = false;
  bool knobBeep = false;  // a short tone over the song when the song knob, or a quick turn, has been taken
  // The box's secret. A phone gets it when it is tapped on the reader, and proves it knows it
  // every time it connects over Bluetooth. The hotspot's password is made from it too.
  uint8_t secret[16] = {0};
  bool haveSecret = false;
  bool paired = false;      // some phone has been given the secret
  // The name the grown-up gave the box in the app ("" = none: it goes by "BoopBox-C7D8"). It is
  // only what the app shows: over Bluetooth and as a hotspot the box keeps its own name.
  char name[41] = "";
} settings;

Preferences prefs;
uint32_t settingsDirtyMs = 0;  // when something changed that is not saved yet (0 = all saved)

// The Wi-Fi networks the box may join to fetch songs (hotspot.h). The phone hands them over.
struct KnownNet {
  char ssid[33];
  char pass[65];
};
const int MAX_NETS = 4;
KnownNet nets[MAX_NETS];
int netCount = 0;

void netsLoad() {
  size_t got = prefs.getBytes("nets", nets, sizeof nets);
  netCount = got % sizeof(KnownNet) == 0 ? (int)(got / sizeof(KnownNet)) : 0;
  for (int i = 0; i < netCount; i++) {
    nets[i].ssid[sizeof nets[i].ssid - 1] = 0;
    nets[i].pass[sizeof nets[i].pass - 1] = 0;
  }
}

void netsSave() {
  if (netCount) prefs.putBytes("nets", nets, sizeof(KnownNet) * netCount);
  else prefs.remove("nets");
}

int netFind(const char *ssid) {
  for (int i = 0; i < netCount; i++)
    if (strcmp(nets[i].ssid, ssid) == 0) return i;
  return -1;
}

bool netForget(const char *ssid) {
  int at = netFind(ssid);
  if (at < 0) return false;
  for (int i = at; i + 1 < netCount; i++) nets[i] = nets[i + 1];
  netCount--;
  netsSave();
  return true;
}

// Remembers a network (or its new password). With the list full the oldest one makes room.
bool netAdd(const char *ssid, const char *pass) {
  if (!ssid[0] || strlen(ssid) > 32 || strlen(pass) > 64) return false;
  netForget(ssid);
  if (netCount == MAX_NETS) netForget(nets[0].ssid);
  strlcpy(nets[netCount].ssid, ssid, sizeof nets[netCount].ssid);
  strlcpy(nets[netCount].pass, pass, sizeof nets[netCount].pass);
  netCount++;
  netsSave();
  return true;
}

void settingsLoad() {
  prefs.begin("boopbox", false);
  settings.volume = prefs.getUChar("vol", settings.volume);
  settings.maxVolume = prefs.getUChar("maxVol", settings.maxVolume);
  settings.bedOn = prefs.getBool("bedOn", settings.bedOn);
  settings.bedStart = prefs.getUShort("bedStart", settings.bedStart);
  settings.bedEnd = prefs.getUShort("bedEnd", settings.bedEnd);
  settings.bedVolume = prefs.getUChar("bedVol", settings.bedVolume);
  settings.bedSleepMin = prefs.getUShort("bedSleep", settings.bedSleepMin);
  settings.napAfterMin = prefs.getUShort("napAfter", settings.napAfterMin);
  settings.deepAfterMin = prefs.getUShort("deepAfter", settings.deepAfterMin);
  // A box that was set up before it ran from a battery (low power after 5 minutes, off after two
  // hours) gets the battery's times once; what the app sets after that stays.
  if (prefs.getUChar("powerV", 0) < 2) {
    settings.napAfterMin = 1;
    settings.deepAfterMin = 5;
    prefs.putUShort("napAfter", settings.napAfterMin);
    prefs.putUShort("deepAfter", settings.deepAfterMin);
    prefs.putUChar("powerV", 2);
  }
  settings.offDeep = prefs.getBool("offDeep", settings.offDeep);
  settings.napLookMs = prefs.getUShort("napLook", settings.napLookMs);
  settings.offLookMs = prefs.getUShort("offLook", settings.offLookMs);
  settings.readerSleeps = prefs.getBool("rdSleeps", settings.readerSleeps);
  settings.knobVolPer = constrain(prefs.getUChar("volPer", settings.knobVolPer), 1, 6);
  settings.knobVolBurstMs = min((int)prefs.getUShort("volBurst", settings.knobVolBurstMs), 2000);
  settings.knobSongPer = constrain(prefs.getUChar("songPer", settings.knobSongPer), 1, 6);
  settings.knobSongBurstMs = min((int)prefs.getUShort("songBurst", settings.knobSongBurstMs), 2000);
  settings.knobVolQuick = prefs.getBool("volQuick", settings.knobVolQuick);
  settings.knobSongQuick = prefs.getBool("songQuick", settings.knobSongQuick);
  settings.knobBeep = prefs.getBool("knobBeep", settings.knobBeep);
  settings.paired = prefs.getBool("paired", false);
  if (prefs.isKey("name")) prefs.getString("name", settings.name, sizeof settings.name);
  settings.haveSecret = prefs.getBytes("secret", settings.secret, sizeof settings.secret) == sizeof settings.secret;
  netsLoad();
}

void settingsSave() {
  prefs.putUChar("vol", settings.volume);
  prefs.putUChar("maxVol", settings.maxVolume);
  prefs.putBool("bedOn", settings.bedOn);
  prefs.putUShort("bedStart", settings.bedStart);
  prefs.putUShort("bedEnd", settings.bedEnd);
  prefs.putUChar("bedVol", settings.bedVolume);
  prefs.putUShort("bedSleep", settings.bedSleepMin);
  prefs.putUShort("napAfter", settings.napAfterMin);
  prefs.putUShort("deepAfter", settings.deepAfterMin);
  prefs.putBool("offDeep", settings.offDeep);
  prefs.putUShort("napLook", settings.napLookMs);
  prefs.putUShort("offLook", settings.offLookMs);
  prefs.putBool("rdSleeps", settings.readerSleeps);
  prefs.putUChar("volPer", settings.knobVolPer);
  prefs.putUShort("volBurst", settings.knobVolBurstMs);
  prefs.putUChar("songPer", settings.knobSongPer);
  prefs.putUShort("songBurst", settings.knobSongBurstMs);
  prefs.putBool("volQuick", settings.knobVolQuick);
  prefs.putBool("songQuick", settings.knobSongQuick);
  prefs.putBool("knobBeep", settings.knobBeep);
  prefs.putBool("paired", settings.paired);
  prefs.putString("name", settings.name);
  settingsDirtyMs = 0;
}

// Takes the name the grown-up typed: no line breaks or other control characters, no spaces at
// the ends, and no longer than fits (40 bytes; a letter that would be cut in half is left out).
void settingsSetName(const String &wanted) {
  String clean;
  for (char c : wanted) {
    if ((uint8_t)c >= 0x20 && c != 0x7F) clean += c;
  }
  clean.trim();
  size_t n = min((size_t)clean.length(), sizeof settings.name - 1);
  if (n < clean.length()) {
    while (n > 0 && ((uint8_t)clean[n] & 0xC0) == 0x80) n--;  // not in the middle of a UTF-8 letter
  }
  memcpy(settings.name, clean.c_str(), n);
  settings.name[n] = 0;
}

// Saved a few seconds after the last change, so a turn of the volume knob is one write, not thirty.
void settingsChanged() {
  settingsDirtyMs = millis() | 1;
}

void serviceSettings() {
  if (settingsDirtyMs && millis() - settingsDirtyMs > 3000) settingsSave();
}

// Makes the secret the first time (call once the radio is on: that is what makes the random
// numbers truly random).
void settingsEnsureSecret() {
  if (settings.haveSecret) return;
  esp_fill_random(settings.secret, sizeof settings.secret);
  prefs.putBytes("secret", settings.secret, sizeof settings.secret);
  settings.haveSecret = true;
}

// HMAC-SHA256 with the box's secret as the key.
void secretMac(const uint8_t *data, size_t len, uint8_t out[32]) {
  uint8_t pad[64], inner[32];
  SHA256Builder sha;
  memset(pad, 0x36, sizeof pad);
  for (size_t i = 0; i < sizeof settings.secret; i++) pad[i] ^= settings.secret[i];
  sha.begin();
  sha.add(pad, sizeof pad);
  sha.add(data, len);
  sha.calculate();
  sha.getBytes(inner);
  memset(pad, 0x5C, sizeof pad);
  for (size_t i = 0; i < sizeof settings.secret; i++) pad[i] ^= settings.secret[i];
  sha.begin();
  sha.add(pad, sizeof pad);
  sha.add(inner, sizeof inner);
  sha.calculate();
  sha.getBytes(out);
}

String toHex(const uint8_t *bytes, size_t n) {
  String out;
  char pair[3];
  for (size_t i = 0; i < n; i++) {
    snprintf(pair, sizeof pair, "%02x", bytes[i]);
    out += pair;
  }
  return out;
}

// Fills `out` from hex text; false unless it is exactly `n` bytes of hex.
bool fromHex(const String &hex, uint8_t *out, size_t n) {
  if (hex.length() != 2 * n) return false;
  for (size_t i = 0; i < n; i++) {
    char pair[3] = {hex[2 * i], hex[2 * i + 1], 0};
    char *end = nullptr;
    out[i] = (uint8_t)strtol(pair, &end, 16);
    if (end != pair + 2) return false;
  }
  return true;
}

// ---------------------------------------------------------------- the clock
//
// The box has no clock of its own: the phone tells it the time whenever it connects. Until then
// (after a power cut, with no phone near) bedtime does not apply.

bool clockKnown = false;
int64_t clockOffsetSec = 0;  // seconds since 1970 (local time) when millis() was 0

void clockSet(int64_t epochSec, int tzMinutes) {
  clockOffsetSec = epochSec + (int64_t)tzMinutes * 60 - (int64_t)(millis() / 1000);
  clockKnown = true;
}

int minutesNow() {
  int64_t local = clockOffsetSec + (int64_t)(millis() / 1000);
  return (int)((local % 86400) / 60);
}

bool bedtimeNow() {
  if (!settings.bedOn || !clockKnown) return false;
  int now = minutesNow();
  if (settings.bedStart <= settings.bedEnd) return now >= settings.bedStart && now < settings.bedEnd;
  return now >= settings.bedStart || now < settings.bedEnd;  // through midnight
}

int volumeLimit() {
  int limit = settings.maxVolume;
  if (bedtimeNow() && settings.bedVolume < limit) limit = settings.bedVolume;
  return limit;
}
