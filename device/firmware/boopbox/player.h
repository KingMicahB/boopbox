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

// The card the phone is sending right now: its songs can be had at `base` + "001.mp3" until
// they have landed on the SD card.
struct Incoming {
  bool active = false;
  char uid[24] = "";
  String base;
} incoming;

bool hotspotIsOpen();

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

// Sets the loudness, never above the grown-up's limit (or bedtime's).
void setVolume(int v) {
  v = constrain(v, 0, volumeLimit());
  if (v != settings.volume) {
    settings.volume = v;
    settingsChanged();
  }
  codecVolume(v);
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
  if (CARD.exists(path)) {
    trackFromPhone = false;
    return audio.connecttoFS(CARD, path.c_str(), startSec ? (int32_t)startSec : -1);
  }
  // (Only with the hotspot open: without Wi-Fi there is no network to ask, and asking crashes.)
  if (incoming.active && hotspotIsOpen() && cardOfPath(path) == incoming.uid) {
    String url = incoming.base + path.substring(path.lastIndexOf('/') + 1);
    trackFromPhone = true;
    return audio.connecttohost(url.c_str());
  }
  return false;
}

void playerStop() {
  PlayerGuard g;
  audio.stopSong();
  trackLoaded = false;
  trackPaused = false;
  trackFromPhone = false;
  tracks.clear();
  playingCard[0] = 0;
  sleepAtMs = 0;
  linkSendState();
}

// Starts tracks[i], or the next one that can be opened. False = nothing left to play.
bool startTrack(int i) {
  audio.stopSong();
  audio.loop();  // lets the library hand over anything it still had to say about the old song
  for (; i < (int)tracks.size(); i++) {
    if (openTrack(i, 0)) {
      trackIndex = i;
      trackLoaded = true;
      trackPaused = false;
      Serial.printf("play: %s (%d of %d)%s\n", tracks[i].c_str(), i + 1, (int)tracks.size(), trackFromPhone ? ", from the phone" : "");
      linkSendState();
      return true;
    }
    Serial.printf("play: can't play %s, skipping it\n", tracks[i].c_str());
  }
  trackLoaded = false;
  trackPaused = false;
  trackFromPhone = false;
  Serial.println("play: the end");
  linkSendState();
  return false;
}

void playerPause() {
  PlayerGuard g;
  if (!trackLoaded || trackPaused) return;
  pausedAtSec = audio.getAudioCurrentTime();
  if (audio.isRunning()) audio.pauseResume();
  trackPaused = true;
  linkSendState();
}

void playerResume() {
  PlayerGuard g;
  if (!trackLoaded || !trackPaused) return;
  if (trackFromPhone && CARD.exists(tracks[trackIndex])) {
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
  if (trackLoaded && !trackPaused) audio.setTimeOffset(seconds);
}

void startSleepTimerIfBedtime() {
  sleepAtMs = bedtimeNow() && settings.bedSleepMin ? (millis() + settings.bedSleepMin * 60000UL) | 1 : 0;
}

// A card was put on the reader.
void playerCardOn(const char *uid) {
  PlayerGuard g;
  noteActivity();
  if (trackLoaded && strcmp(playingCard, uid) == 0) {  // the same card back: carry on
    if (trackPaused) {
      playerResume();
      Serial.println("play: carrying on");
    }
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
    startTrack(0);
  } else {
    Serial.printf("card %s: not on the SD card%s\n", uid, linkReady() ? ", asking the phone" : " and no phone is connected");
    // whatever was paused stays loaded, for when its own card comes back
  }
  if (!complete) linkSendCard(uid, !found.empty());
}

// The card was taken away.
void playerCardOff() {
  PlayerGuard g;
  if (trackLoaded && !trackPaused && playingCard[0]) {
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
  incoming.active = true;
  strlcpy(incoming.uid, uid, sizeof incoming.uid);
  incoming.base = base;
  if (trackLoaded && strcmp(playingCard, uid) == 0) {
    // Already playing what the SD card had of it: keep playing, with the other songs now in reach.
    String current = tracks[trackIndex];
    tracks = list;
    for (int i = 0; i < (int)tracks.size(); i++)
      if (tracks[i] == current) trackIndex = i;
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
  if (trackLoaded && !trackFromPhone && tracks[trackIndex] == path) {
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
  s += ",\"pos\":" + String(trackLoaded ? (trackPaused ? pausedAtSec : audio.getAudioCurrentTime()) : 0);
  s += ",\"dur\":" + String(trackLoaded ? audio.getAudioFileDuration() : 0);
  s += ",\"vol\":" + String(settings.volume) + ",\"limit\":" + String(volumeLimit());
  s += ",\"bed\":" + String(bedtimeNow() ? 1 : 0);
  s += ",\"sleep\":" + String(sleepAtMs ? (int)((int32_t)(sleepAtMs - millis()) / 1000) : 0);
  s += ",\"fromPhone\":" + String(trackFromPhone ? 1 : 0) + "}";
  return s;
}

// The reader task only says which card it sees (wantedCard); the player task acts on it. So the
// reader and knob tasks get by with small stacks, and only this one needs a big one. (The chip's
// own memory is tight: Bluetooth alone takes 82 KB of it.)
char wantedCard[24] = "";
void serviceKnobs();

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
      if (millis() - knobsMs > 30) {
        knobsMs = millis();
        serviceKnobs();
      }
      audio.loop();
      if (trackLoaded && !trackPaused) {
        noteActivity();
        if (trackEnded) {
          silentSince = 0;
          startTrack(trackIndex + 1);
        } else if (!audio.isRunning()) {
          // Stopped with no "end of song" (a file the decoder gave up on, a stream that broke):
          // move on after a moment.
          if (!silentSince) silentSince = millis();
          else if (millis() - silentSince > 3000) {
            silentSince = 0;
            Serial.printf("play: %s stopped by itself\n", tracks[trackIndex].c_str());
            startTrack(trackIndex + 1);
          }
        } else {
          silentSince = 0;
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
    if ((trackLoaded && !trackPaused) || outputsHeld) {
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
