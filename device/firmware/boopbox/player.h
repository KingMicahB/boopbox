// Playing a card's songs: from the SD card, or straight from the phone while a card that the
// box did not have yet is still being copied over.
//
// The sound library reads its file (or web address) in audio.loop() and decodes in a task of its
// own. Everything that touches `audio` or the track list holds playerLock: the player task (which
// calls audio.loop() all the time), the reader task (card on / off), the controls task (knobs),
// and the main loop (serial and phone commands, uploads).
#pragma once

Audio audio;
SemaphoreHandle_t playerLock;
std::vector<String> tracks;        // the loaded card's songs: full paths on the SD card, in playing order.
                                   // While a card is coming from the phone a song may not be there yet.
int trackIndex = 0;
bool trackLoaded = false;          // a card (or a single file) is loaded and not finished
bool trackPaused = false;
bool trackFromPhone = false;       // the song playing now is being streamed from the phone
uint32_t pausedAtSec = 0;          // where the song was when it was paused
volatile bool trackEnded = false;  // the library reached the end of the song
bool audioChatty = false;
uint32_t sleepAtMs = 0;            // the sleep timer: playing pauses then (0 = no timer)
uint32_t cardOffMs = 0;            // when a card last left the reader

// A song that is still on its way from the phone is waited for, not skipped: the player task
// tries it again (from the SD card once it has landed there, else from the phone) until it
// plays, or until the phone has stopped sending.
bool trackWaiting = false;         // tracks[trackIndex] could not be opened yet
uint32_t waitTriedMs = 0;          // when it was last tried,
uint32_t waitStreamMs = 0;         // and when it was last asked of the phone
uint32_t resumeAtSec = 0;          // where to pick it up (a song from the phone that broke off part-way)
uint32_t seekWhenReadySec = 0;     // a song from the phone is jumped to here once it has begun to play
uint32_t heardSec = 0;             // how far the song had got, and how long it is, as last seen while it ran
uint32_t heardOfSec = 0;

// The box's own two sounds (further down): one of them is sounding, and it took the place of a
// paused song, which has to be opened again to carry on.
bool jingleOn = false;
uint32_t jingleMs = 0;
bool trackDisplaced = false;

// The card the phone is sending right now: its songs can be had at `base` + "001.mp3" until
// they have landed on the SD card.
struct Incoming {
  bool active = false;
  char uid[24] = "";
  String base;
  std::vector<String> tracks;  // its songs in order, as full paths on the SD card
} incoming;

bool hotspotIsOpen();
const char *wifiKind();
int wifiRssi();
bool wifiBusy();  // Wi-Fi is on or coming on: the phone can't be asked over Bluetooth, and is fetching a card already

struct PlayerGuard {
  PlayerGuard() { xSemaphoreTakeRecursive(playerLock, portMAX_DELAY); }
  ~PlayerGuard() { xSemaphoreGiveRecursive(playerLock); }
};

// Called by the library from inside audio.loop().
void onAudioEvent(Audio::msg_t m) {
  if (m.e == Audio::evt_eof) trackEnded = true;
  else if (m.e == Audio::evt_log) Serial.printf("audio: %s\n", m.msg);
  else if (m.e == Audio::evt_info && audioChatty) Serial.printf("audio: %s\n", m.msg);
}

// ---------------------------------------------------------------- volume

void playerPause();
void playerResume();
bool volumePaused = false;  // paused because the volume was turned down to nothing
bool quietPlays = false;    // the phone turned the volume to nothing: it plays on, unheard

// Sets the loudness, never above the grown-up's limit (or bedtime's). Turned down to nothing on
// the box's own knob is a pause (the box has no other way to say "stop for now", and a paused box
// can go to sleep); turning it up again carries on. The phone has a pause button of its own, so
// when the phone turns it down to nothing (`fromPhone`) the box plays on without a sound, until
// the volume is changed again.
void setVolume(int v, bool fromPhone = false) {
  v = constrain(v, 0, volumeLimit());
  quietPlays = fromPhone && v == 0;
  if (v != settings.volume) {
    settings.volume = v;
    settingsChanged();
  }
  codecVolume(v);
  if (playerLock) {
    xSemaphoreTakeRecursive(playerLock, portMAX_DELAY);
    if (v == 0 && !quietPlays && trackLoaded && !trackPaused) {
      playerPause();
      volumePaused = true;
      Serial.println("play: paused (the volume is at nothing)");
    } else if (v > 0 && volumePaused) {
      volumePaused = false;
      // (Not a card that has to stay on and has been taken away meanwhile.)
      bool mayPlay = !playingCard[0] || strcmp(cardOnReader, playingCard) == 0;
      if (!mayPlay) {
        liftRuleFor(playingCard);
        mayPlay = lift.mode == LIFT_KEEP;
      }
      if (trackLoaded && trackPaused && mayPlay) {
        playerResume();
        Serial.println("play: carrying on (the volume is up again)");
      }
    }
    xSemaphoreGiveRecursive(playerLock);
  }
  linkSendState();
}

// ---------------------------------------------------------------- the songs of a card

// The file types the sound library plays. (The app sends .m4b audiobooks named .m4a.)
bool isSoundFile(const String &name) {
  String n = name;
  n.toLowerCase();
  if (n.endsWith(".part")) return false;
  static const char *types[] = {".mp3", ".m4a", ".aac", ".wav", ".flac", ".ogg", ".oga", ".opus"};
  for (const char *t : types)
    if (n.endsWith(t)) return true;
  return false;
}

// The sound files in `folder`, in name order.
void listTracks(const String &folder, std::vector<String> &out) {
  out.clear();
  File dir = CARD.open(folder);
  if (!dir || !dir.isDirectory()) return;
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    if (!e.isDirectory() && e.size() > 0 && isSoundFile(e.name())) out.push_back(folder + "/" + e.name());
    e.close();
  }
  dir.close();
  std::sort(out.begin(), out.end(), [](const String &a, const String &b) { return strcasecmp(a.c_str(), b.c_str()) < 0; });
}

// Opens tracks[i] at `startSec`: from the SD card when it is there, else from the phone.
bool openTrack(int i, uint32_t startSec) {
  const String &path = tracks[i];
  trackEnded = false;
  jingleOn = false;
  trackDisplaced = false;
  if (CARD.exists(path)) {
    trackFromPhone = false;
    return audio.connecttoFS(CARD, path.c_str(), startSec ? (int32_t)startSec : -1);
  }
  // (Only with the hotspot open: without Wi-Fi there is no network to ask, and asking crashes.)
  if (incoming.active && hotspotIsOpen() && cardOfPath(path) == incoming.uid) {
    String url = incoming.base + path.substring(path.lastIndexOf('/') + 1);
    waitStreamMs = millis();
    if (!audio.connecttohost(url.c_str())) return false;
    trackFromPhone = true;
    seekWhenReadySec = min(startSec, (uint32_t)65000);  // (the library counts a jump in 16 bits of seconds)
    return true;
  }
  return false;
}

// tracks[i] is not on the SD card yet, but the phone is sending its card.
bool onItsWay(int i) {
  return incoming.active && cardOfPath(tracks[i]) == incoming.uid;
}

// Nothing can be played of tracks[i] right now: wait for it (see serviceWaitingTrack).
void waitForTrack(int i, uint32_t atSec) {
  audio.stopSong();
  trackIndex = i;
  trackLoaded = true;
  trackWaiting = true;
  trackFromPhone = false;
  trackEnded = false;
  resumeAtSec = atSec;
  seekWhenReadySec = 0;
  waitTriedMs = millis();
  Serial.printf("play: waiting for %s to come from the phone%s\n", tracks[i].c_str(), atSec ? " (to carry on where it broke off)" : "");
  linkSendState();
}

// Keeps the loaded card's place on the SD card, if it is a card that continues (lift.h).
void placeKeep() {
  if (!trackLoaded || !playingCard[0]) return;
  liftRuleFor(playingCard);
  if (lift.again != AGAIN_CONTINUE) return;
  placeWrite(playingCard, trackIndex, trackWaiting ? resumeAtSec : trackPaused ? pausedAtSec : audio.getAudioCurrentTime());
}

void playerStop() {
  PlayerGuard g;
  volumePaused = false;
  placeKeep();
  audio.stopSong();
  trackLoaded = false;
  trackPaused = false;
  trackFromPhone = false;
  trackWaiting = false;
  trackDisplaced = false;
  jingleOn = false;
  tracks.clear();
  playingCard[0] = 0;
  sleepAtMs = 0;
  linkSendState();
}

// Starts tracks[i] (`atSec` seconds into it), or the next one that can be opened. False = nothing
// left to play.
bool startTrack(int i, uint32_t atSec = 0) {
  audio.stopSong();
  audio.loop();  // lets the library hand over anything it still had to say about the old song
  trackWaiting = false;
  trackFromPhone = false;
  resumeAtSec = seekWhenReadySec = heardSec = heardOfSec = 0;
  for (; i < (int)tracks.size(); i++, atSec = 0) {
    if (openTrack(i, atSec)) {
      trackIndex = i;
      trackLoaded = true;
      trackPaused = false;
      Serial.printf("play: %s (%d of %d)%s\n", tracks[i].c_str(), i + 1, (int)tracks.size(), trackFromPhone ? ", from the phone" : "");
      if (playingCard[0]) {  // a card that continues: its place is kept song by song
        liftRuleFor(playingCard);
        if (lift.again == AGAIN_CONTINUE) placeWrite(playingCard, i, atSec);
      }
      if (settings.volume == 0 && !quietPlays) {  // nothing would be heard: it waits for the volume to be turned up
        playerPause();
        volumePaused = true;
        Serial.println("play: waiting, the volume is at nothing");
      }
      linkSendState();
      return true;
    }
    if (onItsWay(i)) {  // the phone could not be reached this moment, or has only just begun
      trackPaused = false;
      waitForTrack(i, atSec);
      return true;
    }
    Serial.printf("play: can't play %s, skipping it\n", tracks[i].c_str());
  }
  trackLoaded = false;
  trackPaused = false;
  trackFromPhone = false;
  if (playingCard[0]) placeForget(playingCard);  // played to its end: next time from the beginning
  Serial.println("play: the end");
  linkSendState();
  return false;
}

void playerPause() {
  PlayerGuard g;
  if (!trackLoaded || trackPaused) return;
  if (trackWaiting) {  // nothing is sounding: only remember not to start when the song comes
    pausedAtSec = resumeAtSec;
    trackPaused = true;
    placeKeep();
    linkSendState();
    return;
  }
  pausedAtSec = audio.getAudioCurrentTime();
  if (audio.isRunning()) audio.pauseResume();
  trackPaused = true;
  placeKeep();
  linkSendState();
}

void playerResume() {
  PlayerGuard g;
  if (!trackLoaded || !trackPaused) return;
  if (settings.volume == 0 && !quietPlays) {  // nothing would be heard: it carries on when the volume is turned up
    volumePaused = true;
    return;
  }
  if (trackWaiting) {
    trackPaused = false;
    waitTriedMs = waitStreamMs = millis() - 60000;  // try it at once
  } else if (trackDisplaced) {
    // One of the box's own sounds was played meanwhile: open the song again where it was.
    audio.stopSong();
    audio.loop();
    if (openTrack(trackIndex, pausedAtSec)) trackPaused = false;
    else startTrack(trackIndex + 1);
  } else if (trackFromPhone && CARD.exists(tracks[trackIndex])) {
    // The song finished arriving while it was paused: carry on from the SD card's copy.
    audio.stopSong();
    audio.loop();
    if (openTrack(trackIndex, pausedAtSec)) trackPaused = false;
    else startTrack(trackIndex + 1);
  } else {
    audio.pauseResume();
    trackPaused = false;
  }
  noteActivity();
  linkSendState();
}

// The next song (+1) or the one before (-1). Back goes to the start of this song first.
void playerSkip(int direction) {
  PlayerGuard g;
  if (!trackLoaded) return;
  int target = trackIndex + direction;
  if (direction < 0 && audio.getAudioCurrentTime() > 3) target = trackIndex;
  if (target < 0) target = 0;
  if (target >= (int)tracks.size()) return;
  bool wasPaused = trackPaused;
  if (startTrack(target) && wasPaused) playerPause();
  noteActivity();
}

// Back or forward inside the song.
void playerSeekBy(int seconds) {
  PlayerGuard g;
  if (trackLoaded && !trackPaused && !trackWaiting) audio.setTimeOffset(seconds);
}

// ---------------------------------------------------------------- the box's own two sounds
//
// "Got it, fetching" (two rising notes) when the phone says it has the card and is about to send
// it, and a sad "waa waa" when nobody has it. They are worked out once and kept as two small
// files on the SD card, because files are what the sound library plays.
const char *SOUND_YES = "/sounds/fetching1.wav";
const char *SOUND_NO = "/sounds/unknown1.wav";
char askedCard[24] = "";      // the card the phone has been asked about and has not answered for yet
uint32_t askedMs = 0;

struct SoundNote {
  float from, to;  // pitch at its start and end, Hz (0 = silence)
  uint16_t ms;
  bool brassy;     // with overtones and a wobble, like a trombone; else a plain soft tone
};

bool soundMake(const char *path, const SoundNote *notes, int count) {
  const int rate = 22050;
  int total = 0;
  for (int i = 0; i < count; i++) total += rate * notes[i].ms / 1000;
  int16_t *pcm = (int16_t *)ps_malloc(total * 2);
  if (!pcm) return false;
  int at = 0;
  float phase = 0;
  for (int k = 0; k < count; k++) {
    int n = rate * notes[k].ms / 1000;
    for (int i = 0; i < n; i++, at++) {
      if (notes[k].from <= 0) {
        pcm[at] = 0;
        continue;
      }
      float freq = notes[k].from + (notes[k].to - notes[k].from) * i / n;
      if (notes[k].brassy) freq *= 1.0f + 0.012f * sinf(2 * PI * 5.5f * i / rate);
      phase += 2 * PI * freq / rate;
      if (phase > 2 * PI) phase -= 2 * PI;
      float v = notes[k].brassy ? (sinf(phase) + 0.5f * sinf(2 * phase) + 0.33f * sinf(3 * phase) + 0.2f * sinf(4 * phase)) / 2.03f : sinf(phase);
      float fade = min(1.0f, min(i / (rate * 0.015f), (n - i) / (rate * 0.05f)));
      pcm[at] = (int16_t)(v * fade * 9000);
    }
  }
  uint32_t bytes = total * 2, riff = 36 + bytes, fmtLen = 16, byteRate = rate * 2, sampleRate = rate;
  uint16_t pcmFormat = 1, channels = 1, blockAlign = 2, bits = 16;
  File f = CARD.open(path, FILE_WRITE);
  bool ok = (bool)f;
  if (ok) {
    f.write((const uint8_t *)"RIFF", 4);
    f.write((const uint8_t *)&riff, 4);
    f.write((const uint8_t *)"WAVEfmt ", 8);
    f.write((const uint8_t *)&fmtLen, 4);
    f.write((const uint8_t *)&pcmFormat, 2);
    f.write((const uint8_t *)&channels, 2);
    f.write((const uint8_t *)&sampleRate, 4);
    f.write((const uint8_t *)&byteRate, 4);
    f.write((const uint8_t *)&blockAlign, 2);
    f.write((const uint8_t *)&bits, 2);
    f.write((const uint8_t *)"data", 4);
    f.write((const uint8_t *)&bytes, 4);
    ok = f.write((const uint8_t *)pcm, bytes) == bytes;
    f.close();
  }
  free(pcm);
  if (!ok) CARD.remove(path);
  return ok;
}

// Call once the SD card is in: makes the two files if they are not there.
void soundsEnsure() {
  if (!sdOk) return;
  if (!CARD.exists("/sounds")) CARD.mkdir("/sounds");
  static const SoundNote yes[] = {{0, 0, 30, false}, {587, 587, 110, false}, {0, 0, 50, false}, {880, 880, 190, false}, {0, 0, 60, false}};
  static const SoundNote no[] = {{0, 0, 30, false}, {311, 294, 380, true}, {0, 0, 70, false}, {262, 185, 720, true}, {0, 0, 60, false}};
  if (!CARD.exists(SOUND_YES)) soundMake(SOUND_YES, yes, 5);
  if (!CARD.exists(SOUND_NO)) soundMake(SOUND_NO, no, 5);
}

// Plays one of the two, unless a song is sounding. A song that lies paused keeps its place.
void playJingle(const char *path) {
  PlayerGuard g;
  if (!sdOk || napping || (trackLoaded && !trackPaused && !trackWaiting)) return;
  bool displaces = trackLoaded && trackPaused && !trackWaiting;
  audio.stopSong();
  if (!audio.connecttoFS(CARD, path)) return;
  if (displaces) trackDisplaced = true;
  jingleOn = true;
  jingleMs = millis();
  noteActivity();
}

// The phone has said whether it has the card it was asked about.
void playerAnswered(const char *uid, bool has) {
  PlayerGuard g;
  if (strcmp(askedCard, uid) == 0) askedCard[0] = 0;
  if (strcmp(cardOnReader, uid) != 0) return;  // taken away again meanwhile
  playJingle(has ? SOUND_YES : SOUND_NO);
}

void startSleepTimerIfBedtime() {
  sleepAtMs = bedtimeNow() && settings.bedSleepMin ? (millis() + settings.bedSleepMin * 60000UL) | 1 : 0;
}

// A card was put on the reader.
void playerCardOn(const char *uid) {
  PlayerGuard g;
  noteActivity();
  if (trackLoaded && strcmp(playingCard, uid) == 0) {  // the same card again
    // Back within its time to be put back, or after a blink of the reader: it was never away.
    bool neverAway = liftAtMs != 0 || millis() - cardOffMs < 700;
    liftAtMs = 0;
    liftRuleFor(uid);
    if (lift.again == AGAIN_RESTART && !neverAway) {
      Serial.println("play: the same card again, starting over");
      startSleepTimerIfBedtime();
      startTrack(0);
    } else if (trackPaused) {
      playerResume();
      Serial.println("play: carrying on");
    }
    return;
  }
  placeKeep();  // (of the card that was loaded until now, if it is one that continues)
  if (incoming.active && strcmp(incoming.uid, uid) == 0) {
    // The phone is in the middle of sending this very card (it was lifted and put back, or the
    // reader lost sight of it for a moment): play it, each song from wherever it is by now.
    tracks = incoming.tracks;
    strlcpy(playingCard, uid, sizeof playingCard);
    Serial.printf("card %s: %d song(s), still coming from the phone\n", uid, (int)tracks.size());
    startSleepTimerIfBedtime();
    startTrack(0);
    return;
  }
  String folder = String("/cards/") + uid;
  std::vector<String> found;
  bool complete = false;
  if (sdOk) {
    listTracks(folder, found);
    complete = !found.empty() && CARD.exists(folder + "/card.json");  // the app writes card.json last
  }
  if (!found.empty()) {
    tracks = found;
    strlcpy(playingCard, uid, sizeof playingCard);
    Serial.printf("card %s: %d song(s)%s\n", uid, (int)tracks.size(), complete ? "" : " so far");
    startSleepTimerIfBedtime();
    // A card that continues picks up where it stopped, whatever played in between (lift.h).
    int song = 0;
    uint32_t sec = 0;
    liftRuleFor(uid);
    // The card's own sleep timer, unless bedtime's is the sooner one.
    if (lift.sleepMin) {
      uint32_t at = (millis() + lift.sleepMin * 60000UL) | 1;
      if (!sleepAtMs || (int32_t)(at - sleepAtMs) < 0) sleepAtMs = at;
    }
    if (lift.shuffle && tracks.size() > 1) {
      for (size_t i = tracks.size() - 1; i > 0; i--) std::swap(tracks[i], tracks[esp_random() % (i + 1)]);
      Serial.printf("card %s: its songs in a new order\n", uid);
    }
    if (!lift.shuffle && lift.again == AGAIN_CONTINUE && placeRead(uid, song, sec) && song < (int)tracks.size()) {
      Serial.printf("card %s: carrying on at song %d, %u s in\n", uid, song + 1, (unsigned)sec);
    } else {
      song = 0;
      sec = 0;
    }
    startTrack(song, sec);
  } else {
    Serial.printf("card %s: not on the SD card%s\n", uid, linkReady() ? ", asking the phone" : " and no phone is connected");
    // whatever was paused stays loaded, for when its own card comes back
  }
  if (!complete) linkSendCard(uid, !found.empty());
  if (found.empty()) {
    if (linkReady()) {  // the phone's answer brings a sound (playerAnswered), and so does no answer (servicePlayer)
      strlcpy(askedCard, uid, sizeof askedCard);
      askedMs = millis();
    } else if (!wifiBusy()) {  // (with Wi-Fi coming on, the phone is already fetching a card: no sad sound for a card that was only nudged)
      playJingle(SOUND_NO);
    }
  }
}

// The card was taken away.
void playerCardOff() {
  PlayerGuard g;
  askedCard[0] = 0;
  cardOffMs = millis();
  // Only the card whose songs are loaded matters (cardOnReader is still the card that went).
  if (trackLoaded && playingCard[0] && strcmp(cardOnReader, playingCard) == 0) {
    liftRuleFor(playingCard);
    if (lift.mode == LIFT_KEEP) Serial.println("play: carries on without its card");
    else liftAtMs = (millis() + lift.graceSec * 1000UL) | 1;  // see serviceLift
  }
}

// The playing card was taken away and the time to put it back is up: do what the app chose for
// it (lift.h). Called by the player task all the time.
void serviceLift() {
  if (!liftAtMs || (int32_t)(millis() - liftAtMs) < 0) return;
  liftAtMs = 0;
  if (!trackLoaded || !playingCard[0]) return;
  if (strcmp(cardOnReader, playingCard) == 0) return;  // it is back, or another card plays by now
  liftRuleFor(playingCard);  // (asked again: the phone may have said something else meanwhile)
  if (lift.mode == LIFT_STOP) {
    Serial.println("play: stopped (its card was taken away)");
    playerStop();
  } else if (lift.mode == LIFT_PAUSE && !trackPaused) {
    playerPause();
    Serial.println("play: paused (the same card carries on, another starts over)");
  }
}

// The phone has this card and is sending it: `names` are its songs in order ("001.mp3,002.m4a"),
// each to be had at `base` + name until it has landed in the card's folder.
void playerIncoming(const char *uid, const String &base, const String &names) {
  PlayerGuard g;
  std::vector<String> list;
  int start = 0;
  while (start < (int)names.length()) {
    int comma = names.indexOf(',', start);
    if (comma < 0) comma = names.length();
    String name = names.substring(start, comma);
    name.trim();
    if (name.length() && isSoundFile(name) && name.indexOf('/') < 0) list.push_back(String("/cards/") + uid + "/" + name);
    start = comma + 1;
  }
  if (list.empty()) return;
  if (strcmp(askedCard, uid) == 0) askedCard[0] = 0;
  incoming.active = true;
  strlcpy(incoming.uid, uid, sizeof incoming.uid);
  incoming.base = base;
  incoming.tracks = list;
  if (trackLoaded && strcmp(playingCard, uid) == 0) {
    // Already playing what the SD card had of it: keep playing, with the other songs now in reach.
    String current = tracks[trackIndex];
    tracks = list;
    for (int i = 0; i < (int)tracks.size(); i++)
      if (tracks[i] == current) trackIndex = i;
    if (trackWaiting) waitTriedMs = waitStreamMs = millis() - 60000;
    return;
  }
  if (strcmp(cardOnReader, uid) != 0) return;  // the card has been taken away again: it still gets copied
  tracks = list;
  strlcpy(playingCard, uid, sizeof playingCard);
  Serial.printf("card %s: %d song(s) coming from the phone\n", uid, (int)tracks.size());
  startSleepTimerIfBedtime();
  startTrack(0);
}

// The phone has finished sending the card (or gave up): nothing can be streamed from it any more.
void playerIncomingDone(const char *uid) {
  PlayerGuard g;
  if (!incoming.active || strcmp(incoming.uid, uid) != 0) return;
  if (trackLoaded && trackFromPhone && strcmp(playingCard, uid) == 0 && CARD.exists(tracks[trackIndex])) {
    // The song still coming from the phone carries on from the SD card, so the Wi-Fi can close.
    uint32_t at = trackPaused ? pausedAtSec : audio.getAudioCurrentTime();
    bool wasPaused = trackPaused;
    audio.stopSong();
    audio.loop();
    if (openTrack(trackIndex, at)) {
      trackPaused = false;
      if (wasPaused) playerPause();
      Serial.printf("play: %s carries on from the SD card at %u s\n", tracks[trackIndex].c_str(), (unsigned)at);
    }
  }
  incoming.active = false;
  incoming.tracks.clear();
  if (trackWaiting) waitTriedMs = millis() - 60000;  // it is on the SD card by now, or it never will be
}

// One file by itself (the "play" serial command).
void playerPlayFile(const String &path) {
  PlayerGuard g;
  tracks.clear();
  tracks.push_back(path);
  playingCard[0] = 0;
  startTrack(0);
}

// Lets go of `uid`'s files before they are deleted.
void playerReleaseCard(const String &uid) {
  PlayerGuard g;
  if (uid.length() && uid == playingCard) {
    Serial.printf("play: stopped, card %s is being changed\n", playingCard);
    playerStop();
  }
}

// Lets go of one file before it is replaced (a file that is open for playing can't be).
void playerReleaseFile(const String &path) {
  PlayerGuard g;
  if (trackLoaded && !trackFromPhone && !trackWaiting && tracks[trackIndex] == path) {
    Serial.printf("play: stopped, %s is being replaced\n", path.c_str());
    playerStop();
  }
}

// What is going on, for the phone: {"e":"state",...}
String playerStateJson() {
  PlayerGuard g;
  String s = "{\"e\":\"state\",\"uid\":\"";
  s += playingCard;
  s += "\",\"card\":\"";
  s += cardOnReader;
  s += "\",\"i\":" + String(trackLoaded ? trackIndex : 0) + ",\"n\":" + String(trackLoaded ? (int)tracks.size() : 0);
  s += ",\"on\":" + String(trackLoaded ? 1 : 0) + ",\"paused\":" + String(trackPaused ? 1 : 0);
  s += ",\"pos\":" + String(!trackLoaded ? 0 : trackWaiting ? resumeAtSec : trackPaused ? pausedAtSec : audio.getAudioCurrentTime());
  s += ",\"dur\":" + String(trackLoaded && !trackWaiting ? audio.getAudioFileDuration() : 0);
  s += ",\"wait\":" + String(trackLoaded && trackWaiting ? 1 : 0);
  s += ",\"vol\":" + String(settings.volume) + ",\"limit\":" + String(volumeLimit());
  s += ",\"bed\":" + String(bedtimeNow() ? 1 : 0);
  s += ",\"sleep\":" + String(sleepAtMs ? (int)((int32_t)(sleepAtMs - millis()) / 1000) : 0);
  s += ",\"fromPhone\":" + String(trackFromPhone ? 1 : 0);
  // While Wi-Fi is on: which kind, and how strongly the box hears the other side (the home
  // network's transmitter, or the phone on the box's hotspot). 0 = not known.
  if (hotspotIsOpen()) s += String(",\"wifi\":\"") + wifiKind() + "\",\"rssi\":" + String(wifiRssi());
  s += "}";
  return s;
}

// The reader task only says which card it sees (wantedCard); the player task acts on it. So the
// reader and knob tasks get by with small stacks, and only this one needs a big one. (The chip's
// own memory is tight: Bluetooth alone takes 82 KB of it.)
char wantedCard[24] = "";
void serviceKnobs();

// The song the box is waiting for: is it there now? Called by the player task all the time.
void serviceWaitingTrack() {
  if (millis() - waitTriedMs < 400) return;
  waitTriedMs = millis();
  int i = trackIndex;
  bool landed = CARD.exists(tracks[i]);
  if (!landed) {
    if (!onItsWay(i)) {
      Serial.printf("play: %s never came\n", tracks[i].c_str());
      startTrack(i + 1);
      return;
    }
    if (!hotspotIsOpen() || millis() - waitStreamMs < 2500) return;  // the phone is asked every few seconds
  }
  uint32_t at = resumeAtSec;
  if (!openTrack(i, at)) return;
  trackWaiting = false;
  heardSec = at;
  heardOfSec = 0;
  Serial.printf("play: %s (%d of %d)%s", tracks[i].c_str(), i + 1, (int)tracks.size(), trackFromPhone ? ", from the phone" : "");
  if (at) Serial.printf(", carrying on at %u s", (unsigned)at);
  Serial.println();
  linkSendState();
}

// The song that is playing stopped before its end. One that comes from the phone (or has just
// landed from it) is picked up again where it was; anything else is given up on.
void trackBrokeOff(const char *how) {
  Serial.printf("play: %s %s\n", tracks[trackIndex].c_str(), how);
  if (trackFromPhone && (onItsWay(trackIndex) || CARD.exists(tracks[trackIndex]))) waitForTrack(trackIndex, heardSec);
  else startTrack(trackIndex + 1);
}

void applyCardChange() {
  char now[24];
  strlcpy(now, wantedCard, sizeof now);
  if (strcmp(now, cardOnReader) == 0) return;
  if (cardOnReader[0]) playerCardOff();
  strlcpy(cardOnReader, now, sizeof cardOnReader);
  if (now[0]) {
    if (napping) napWakeSound();  // a card wakes the box: sound first, so it starts at once
    strlcpy(lastCard, now, sizeof lastCard);
    Serial.printf("card on: %s\n", now);
    playerCardOn(now);
  } else {
    Serial.println("card off");
  }
  linkSendState();
}

void playerTask(void *) {
  uint32_t silentSince = 0, knobsMs = 0;
  for (;;) {
    {
      PlayerGuard g;
      applyCardChange();
      serviceLift();
      if (millis() - knobsMs > 30) {
        knobsMs = millis();
        serviceKnobs();
      }
      audio.loop();
      if (jingleOn) {
        noteActivity();
        if (!audio.isRunning() || millis() - jingleMs > 5000) jingleOn = false;
      }
      if (trackLoaded && !trackPaused) {
        noteActivity();
        if (trackWaiting) {
          silentSince = 0;
          serviceWaitingTrack();
        } else if (trackEnded) {
          silentSince = 0;
          // (A song from the phone whose connection broke can look like one that ended.)
          if (trackFromPhone && heardOfSec > 30 && heardSec + 15 < heardOfSec) trackBrokeOff("broke off before its end");
          else startTrack(trackIndex + 1);
        } else if (!audio.isRunning()) {
          // Stopped with no "end of song" (a file the decoder gave up on, a stream that broke):
          // move on after a moment.
          if (!silentSince) silentSince = millis();
          else if (millis() - silentSince > (trackFromPhone ? 1000u : 3000u)) {
            silentSince = 0;
            trackBrokeOff("stopped by itself");
          }
        } else {
          silentSince = 0;
          uint32_t at = audio.getAudioCurrentTime(), of = audio.getAudioFileDuration();
          if (seekWhenReadySec) {
            // A song from the phone that is picked up part-way: jump there once it has begun.
            if (of && at >= 1) {
              audio.setAudioPlayTime((uint16_t)seekWhenReadySec);
              seekWhenReadySec = 0;
            }
          } else {
            heardSec = at;
            heardOfSec = of;
          }
        }
      } else {
        silentSince = 0;
      }
    }
    vTaskDelay(1);
  }
}

// From the main loop: the outputs go off a moment after the sound stops and on as it starts,
// and once a second the sleep timer and the volume limit (bedtime may have begun).
void servicePlayer() {
  // Earphones put in or pulled out (the same reading for a moment: the plug scrapes on its way).
  static uint32_t plugChangedMs = 0;
  bool plugged = digitalRead(PIN_EARPHONE_SWITCH) == LOW;
  if (plugged == earphones) {
    plugChangedMs = 0;
  } else if (!plugChangedMs) {
    plugChangedMs = millis() | 1;
  } else if (millis() - plugChangedMs > 80) {
    plugChangedMs = 0;
    earphones = plugged;
    ampSet();
    Serial.printf("earphones: %s\n", earphones ? "plugged in (the loudspeaker is off, Bluetooth goes easy while sound plays)" : "out");
  }
  static uint32_t quietSinceMs = 0;
  if (!napping) {
    if ((trackLoaded && !trackPaused) || outputsHeld || jingleOn) {
      quietSinceMs = 0;
      soundOutputs(true);
    } else if (!quietSinceMs) {
      quietSinceMs = millis() | 1;
    } else if (millis() - quietSinceMs > 1500) {
      soundOutputs(false);
    }
  }
  static uint32_t lastMs = 0;
  if (millis() - lastMs < 1000) return;
  lastMs = millis();
  if (sleepAtMs && (int32_t)(millis() - sleepAtMs) >= 0) {
    sleepAtMs = 0;
    Serial.println("play: sleep timer, pausing");
    playerPause();
  }
  if (settings.volume > volumeLimit()) setVolume(volumeLimit());
  // The phone was asked for a card and has said nothing (out of reach after all, or busy).
  if (askedCard[0] && millis() - askedMs > 7000 && !wifiBusy()) {
    PlayerGuard g;
    bool still = strcmp(askedCard, cardOnReader) == 0 && !incoming.active;
    askedCard[0] = 0;
    if (still) playJingle(SOUND_NO);
  }
}

void startPlayer() {
  playerLock = xSemaphoreCreateRecursiveMutex();
  pinMode(PIN_AMP_ENABLE, OUTPUT);
  digitalWrite(PIN_AMP_ENABLE, HIGH);
  Wire.begin(PIN_CODEC_SDA, PIN_CODEC_SCL, 100000);
  if (settings.volume > volumeLimit()) settings.volume = volumeLimit();
  bool codecOk = codecBegin(settings.volume);
  Serial.printf("codec: %s\n", codecOk ? "ok" : "NO ANSWER");
  Audio::audio_info_callback = onAudioEvent;
  audio.setPinout(PIN_I2S_BCK, PIN_I2S_WS, PIN_I2S_DOUT, PIN_I2S_MCLK);
  audio.setVolume(21);  // the library's own loudness stays at full; the codec does the volume
  xTaskCreatePinnedToCore(playerTask, "player", 9216, nullptr, 2, &playerTaskHandle, 1);
}
