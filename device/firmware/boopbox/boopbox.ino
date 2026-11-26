// BoopBox firmware. Stage 2: tap a card and it plays, plus Wi-Fi (set up from a phone over
// Bluetooth) and a file server for the SD card, which is how the phone app puts cards on the box.
//
// Board: ESP32 Audio Kit V2.2 (ESP32-A1S, 4 MB PSRAM). Build with
//   arduino-cli compile --fqbn esp32:esp32:esp32:PSRAM=enabled,PartitionScheme=huge_app
// Needs the library ESP32-audioI2S (4.0.1), which decodes MP3, M4A / AAC, FLAC, OGG / Opus and WAV.
//
// Cards:
//   A card's sound files live in /cards/<UID>/ on the SD card (UID = the card's own number, in
//   capital hex with no spaces, the same as the phone app shows it). They play in name order.
//   Card on the reader      -> plays from the first file
//   Card taken away         -> pause
//   Same card back          -> carries on where it stopped; another card starts from its beginning
//   A card with no folder   -> nothing plays; its UID is printed and shown in /info
//
// Network:
//   No Wi-Fi saved: the box advertises "PROV_BoopBox-XXXX" over Bluetooth. Espressif's
//     "ESP BLE Provisioning" phone app (and later the BoopBox app) connects with the pairing
//     code the box prints, lists the networks the box can see and sends the chosen one's
//     password. The box saves it and joins.
//   Wi-Fi saved: the box joins it and answers at http://boopbox.local. If it can't join within
//     JOIN_TIMEOUT_MS it also opens its own hotspot "BoopBox-XXXX" (password AP_PASSWORD,
//     http://192.168.4.1), and keeps trying the home network.
//
// Serial commands (115200 baud, one per line):
//   forget                 forget the saved Wi-Fi; the box restarts into Bluetooth setup
//   status                 network, address, SD card, reader, what is playing
//   scan                   the Wi-Fi networks the box can see
//   ls [folder]            list a folder on the SD card
//   cp <file> <new file>   copy a file on the SD card, e.g. cp /test.wav /cards/04A1B2C3/001.wav
//   card <UID>             as if that card was put on the reader ("card off" = taken away)
//   play <file>            play one file, e.g. play /test.wav
//   stop                   stop playing
//   vol <0-33>             loudness (there is no volume knob in this stage)
//   quiet                  stop / start printing what the sound decoder says
//
// HTTP:
//   GET    /info                  {"name":..,"ip":..,"mode":"home"|"hotspot","sdFreeMB":..,
//                                  "card":UID on the reader,"lastCard":..,"playing":UID}
//   GET    /files?path=/cards     the folder's entries, as JSON
//   PUT    /files/cards/04A1B2C3/01.mp3   body = the file; parent folders are made. The path
//                                 is part of the address here: the web server library only
//                                 reads "?path=" after an upload's body has already arrived.
//   DELETE /files?path=...        a file, or a folder and everything in it
// Paths must start with /cards/ or be /test.* and may not contain "..".

#include <WiFi.h>
#include <WiFiProv.h>
#include <esp_wifi.h>
#include <esp_srp.h>
#include <WebServer.h>
#include <uri/UriGlob.h>
#include <ESPmDNS.h>
#include <SD.h>
#include <SD_MMC.h>
#include <SPI.h>
#include <Wire.h>
#include <Audio.h>
#include <vector>
#include <algorithm>

const int PIN_SD_CLK = 14, PIN_SD_MISO = 2, PIN_SD_MOSI = 15, PIN_SD_CS = 13;
// The kit's card slot sits on the ESP32's own SD controller pins (clock 14, command 15, data 2).
// That controller (SD_MMC, one data line) is tried first: talking to the card over SPI on the
// same pins held uploads to 670 KB/s. SPI stays as the fallback.
fs::FS *card = &SD;
bool cardFast = false;  // mounted through the SD controller
#define CARD (*card)
// On the kit already: the codec's settings port, its sound port and the amplifier's switch.
const int PIN_CODEC_SDA = 33, PIN_CODEC_SCL = 32;
const int PIN_I2S_BCK = 27, PIN_I2S_WS = 25, PIN_I2S_DOUT = 26, PIN_I2S_MCLK = 0;
const int PIN_AMP_ENABLE = 21;
const uint8_t ES8388_ADDR = 0x10;
// The card reader (PN532, switches "1 0" = I2C) on the ESP32's second I2C port.
const int PIN_READER_SDA = 18, PIN_READER_SCL = 23;
const uint8_t PN532_I2C_ADDR = 0x24;
const int DEFAULT_VOLUME = 18;  // 0 quietest .. 33 loudest
const char *HOST_NAME = "boopbox";
const char *AP_PASSWORD = "boopboxsetup";  // hotspot password, at least 8 characters
const uint32_t JOIN_TIMEOUT_MS = 20000;
// Identifies the box to the setup app over Bluetooth (any fixed 16 bytes).
uint8_t PROV_UUID[16] = {0x42, 0x6f, 0x6f, 0x70, 0x42, 0x6f, 0x78, 0x2d, 0x70, 0x72, 0x6f, 0x76, 0x2d, 0x76, 0x30, 0x31};

WebServer server(80);
bool sdOk = false;
bool hotspot = false;       // our own hotspot is open
bool provisioning = false;  // waiting for Wi-Fi details over Bluetooth
volatile bool online = false;
uint32_t joinStartMs = 0;
String boxId;               // last four hex digits of the MAC, e.g. "403F"
String apName, provName, pairingCode;
uint32_t sdFreeMb = 0;

// Written by the reader and player tasks, read by /info and "status". Plain text, no String:
// they are read from another task.
char cardOnReader[24] = "";  // the card lying on the reader now
char lastCard[24] = "";      // the last card seen, still there or not
char playingCard[24] = "";   // the card whose files are loaded
bool readerFound = false;
int volume = DEFAULT_VOLUME;

// ---------------------------------------------------------------- SD card

bool mountCard() {
  pinMode(PIN_SD_CS, INPUT_PULLUP);  // the card's fourth data line: held high, it stays out of SPI mode
  if (SD_MMC.begin("/sdcard", true)) {  // true = one data line
    card = &SD_MMC;
    cardFast = true;
    return true;
  }
  SD_MMC.end();
  // A card that was once spoken to over SPI stays in SPI mode until its power is cut, and a
  // restart of the ESP32 alone does not cut it. So: SPI now, the fast way from the next power-up.
  card = &SD;
  cardFast = false;
  SPI.begin(PIN_SD_CLK, PIN_SD_MISO, PIN_SD_MOSI, PIN_SD_CS);
  return SD.begin(PIN_SD_CS, SPI, 20000000);
}

bool allowedPath(const String &p) {
  if (p.indexOf("..") >= 0 || p.indexOf('\\') >= 0) return false;
  return p == "/cards" || p.startsWith("/cards/") || p.startsWith("/test.");
}

// Makes every folder above `path`.
void makeParents(const String &path) {
  int slash = 0;
  while ((slash = path.indexOf('/', slash + 1)) > 0) {
    String dir = path.substring(0, slash);
    File there = CARD.open(dir);
    bool isFile = there && !there.isDirectory();
    if (there) there.close();
    if (isFile) CARD.remove(dir);  // a file where the folder should be (an older firmware's uploads left those)
    if (!CARD.exists(dir)) CARD.mkdir(dir);
  }
}

bool removeTree(const String &path) {
  File f = CARD.open(path);
  if (!f) return false;
  bool isDir = f.isDirectory();
  if (!isDir) {
    f.close();
    return CARD.remove(path);
  }
  for (File e = f.openNextFile(); e; e = f.openNextFile()) {
    String child = path + "/" + e.name();
    e.close();
    removeTree(child);
  }
  f.close();
  return CARD.rmdir(path);
}

String jsonEscape(const String &s) {
  String out;
  for (char c : s) {
    if (c == '"' || c == '\\') out += '\\';
    out += c;
  }
  return out;
}

// ---------------------------------------------------------------- codec (same as the bench tests)

bool codecWrite(uint8_t reg, uint8_t value) {
  Wire.beginTransmission(ES8388_ADDR);
  Wire.write(reg);
  Wire.write(value);
  return Wire.endTransmission() == 0;
}

bool codecVolume(uint8_t v) {
  if (v > 33) v = 33;
  bool ok = true;
  for (uint8_t reg = 0x2E; reg <= 0x31; reg++) ok &= codecWrite(reg, v);
  return ok;
}

bool codecBegin(uint8_t volume) {
  static const uint8_t setup[][2] = {
    {0x19, 0x04}, {0x01, 0x50}, {0x02, 0x00}, {0x08, 0x00}, {0x04, 0xC0}, {0x00, 0x12},
    {0x17, 0x18}, {0x18, 0x02}, {0x26, 0x00}, {0x27, 0x90}, {0x2A, 0x90}, {0x2B, 0x80},
    {0x2D, 0x00}, {0x1A, 0x00}, {0x1B, 0x00}, {0x03, 0xFF},
  };
  bool ok = true;
  for (auto &rv : setup) ok &= codecWrite(rv[0], rv[1]);
  ok &= codecVolume(volume);
  ok &= codecWrite(0x04, 0x3C);
  ok &= codecWrite(0x02, 0xF0);
  ok &= codecWrite(0x02, 0x00);
  ok &= codecWrite(0x19, 0x00);
  return ok;
}

// ---------------------------------------------------------------- player
//
// The sound library reads the file in audio.loop() and decodes in a task of its own. Everything
// that touches `audio` or the track list holds playerLock: the player task (which calls
// audio.loop() all the time), the reader task (card on / off), and the main loop (serial
// commands, and uploads that replace a card's files).

Audio audio;
SemaphoreHandle_t playerLock;
std::vector<String> tracks;       // the loaded card's files, full paths, in playing order
int trackIndex = 0;
bool trackLoaded = false;         // a card (or a single file) is loaded and not finished
bool trackPaused = false;
volatile bool trackEnded = false; // the library reached the end of the file
bool audioChatty = true;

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

void playerStop() {
  PlayerGuard g;
  audio.stopSong();
  trackLoaded = false;
  trackPaused = false;
  tracks.clear();
  playingCard[0] = 0;
}

// Starts tracks[i], or the next one that can be opened. False = nothing left to play.
bool startTrack(int i) {
  audio.stopSong();
  audio.loop();  // lets the library hand over anything it still had to say about the old file
  for (; i < (int)tracks.size(); i++) {
    trackEnded = false;
    if (audio.connecttoFS(CARD, tracks[i].c_str())) {
      trackIndex = i;
      trackLoaded = true;
      trackPaused = false;
      Serial.printf("play: %s (%d of %d)\n", tracks[i].c_str(), i + 1, (int)tracks.size());
      return true;
    }
    Serial.printf("play: can't play %s, skipping it\n", tracks[i].c_str());
  }
  trackLoaded = false;
  trackPaused = false;
  Serial.println("play: the end");
  return false;
}

// A card was put on the reader.
void playerCardOn(const char *uid) {
  PlayerGuard g;
  if (trackLoaded && strcmp(playingCard, uid) == 0) {  // the same card back: carry on
    if (trackPaused) {
      audio.pauseResume();
      trackPaused = false;
      Serial.println("play: carrying on");
    }
    return;
  }
  std::vector<String> found;
  if (sdOk) listTracks(String("/cards/") + uid, found);
  if (found.empty()) {
    Serial.printf("card %s: nothing on the SD card for it. Send it from the app.\n", uid);
    return;  // whatever was paused stays loaded, for when its own card comes back
  }
  tracks = found;
  strlcpy(playingCard, uid, sizeof playingCard);
  Serial.printf("card %s: %d file(s)\n", uid, (int)tracks.size());
  startTrack(0);
}

// The card was taken away.
void playerCardOff() {
  PlayerGuard g;
  if (trackLoaded && !trackPaused && playingCard[0] && audio.isRunning()) {
    audio.pauseResume();
    trackPaused = true;
    Serial.println("play: paused (the same card carries on, another starts over)");
  }
}

// One file by itself (the "play" serial command).
void playerPlayFile(const String &path) {
  PlayerGuard g;
  tracks.clear();
  tracks.push_back(path);
  playingCard[0] = 0;
  startTrack(0);
}

// Lets go of `uid`'s files before they are replaced or deleted.
void playerReleaseCard(const String &uid) {
  PlayerGuard g;
  if (uid.length() && uid == playingCard) {
    Serial.printf("play: stopped, card %s is being changed\n", playingCard);
    playerStop();
  }
}

// "04A1B2C3" from "/cards/04A1B2C3/001.mp3" (or from "/cards/04A1B2C3"); "" for any other path.
String cardOfPath(const String &path) {
  if (!path.startsWith("/cards/")) return "";
  int end = path.indexOf('/', 7);
  return end < 0 ? path.substring(7) : path.substring(7, end);
}

void playerTask(void *) {
  uint32_t silentSince = 0;
  for (;;) {
    {
      PlayerGuard g;
      audio.loop();
      if (trackLoaded && !trackPaused) {
        if (trackEnded) {
          silentSince = 0;
          startTrack(trackIndex + 1);
        } else if (!audio.isRunning()) {
          // Stopped with no "end of file" (a file the decoder gave up on): move on after a moment.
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

void startPlayer() {
  playerLock = xSemaphoreCreateRecursiveMutex();
  pinMode(PIN_AMP_ENABLE, OUTPUT);
  digitalWrite(PIN_AMP_ENABLE, HIGH);
  Wire.begin(PIN_CODEC_SDA, PIN_CODEC_SCL, 100000);
  bool codecOk = codecBegin(volume);
  Serial.printf("codec: %s\n", codecOk ? "ok" : "NO ANSWER");
  Audio::audio_info_callback = onAudioEvent;
  audio.setPinout(PIN_I2S_BCK, PIN_I2S_WS, PIN_I2S_DOUT, PIN_I2S_MCLK);
  audio.setVolume(21);  // the library's own loudness stays at full; the codec does the volume
  xTaskCreatePinnedToCore(playerTask, "player", 12288, nullptr, 2, nullptr, 1);
}

// ---------------------------------------------------------------- card reader (PN532 over I2C, as in test 4)

const uint8_t PN532_ACK[6] = {0x00, 0x00, 0xFF, 0x00, 0xFF, 0x00};
const uint8_t PN532_NACK[6] = {0x00, 0x00, 0xFF, 0xFF, 0x00, 0x00};

// Looks for one PN532 frame in raw[0..n). Copies its data (starting with the 0xD5 marker) to out.
// Returns the data length, 0 for an ACK frame, -1 for a damaged frame, -2 if more bytes are needed.
int parseFrame(const uint8_t *raw, int n, uint8_t *out, int maxOut) {
  int i = 0;
  while (i + 1 < n && !(raw[i] == 0x00 && raw[i + 1] == 0xFF)) i++;
  if (i + 3 >= n) return -2;
  uint8_t len = raw[i + 2], lcs = raw[i + 3];
  if (len == 0x00 && lcs == 0xFF) return 0;
  if ((uint8_t)(len + lcs) != 0) return -1;
  if (i + 4 + len + 1 > n) return -2;
  uint8_t sum = 0;
  for (int k = 0; k <= len; k++) sum += raw[i + 4 + k];  // data + its checksum byte
  if (sum != 0) return -1;
  int copy = len < maxOut ? len : maxOut;
  memcpy(out, raw + i + 4, copy);
  return copy;
}

void readerSend(const uint8_t *bytes, int n) {
  Wire1.beginTransmission(PN532_I2C_ADDR);
  Wire1.write(bytes, n);
  Wire1.endTransmission();
}

// The reader says when it has something: one status byte, 0x01 = ready.
bool readerReady() {
  if (Wire1.requestFrom(PN532_I2C_ADDR, (size_t)1, true) != 1) return false;
  return (Wire1.read() & 0x01) != 0;
}

// Waits until the reader is ready, then reads `want` bytes (after the status byte) into raw.
// Returns the number read, or -1 if the reader never became ready.
int readerRead(uint8_t *raw, uint8_t want, uint32_t timeoutMs) {
  uint32_t start = millis();
  delay(1);
  while (!readerReady()) {
    if (millis() - start > timeoutMs) return -1;
    delay(3);
  }
  size_t got = Wire1.requestFrom(PN532_I2C_ADDR, (size_t)(want + 1), true);
  if (got > 0) Wire1.read();  // the status byte again
  int n = 0;
  while (Wire1.available() && n < want) raw[n++] = Wire1.read();
  return n;
}

// Waits for one frame from the reader: its acknowledgement if `ack`, otherwise its answer.
// Same return values as parseFrame, with -2 = nothing in time.
int readerFrame(uint8_t *out, int maxOut, uint32_t timeoutMs, bool ack) {
  uint8_t raw[48];
  int n = 0;
  if (ack) {
    n = readerRead(raw, 6, timeoutMs);
    return n < 0 ? -2 : parseFrame(raw, n, out, maxOut);
  }
  // Read the frame's first five bytes to learn its length, ask the reader to send the frame
  // again (a NACK does that), then read exactly the whole frame.
  n = readerRead(raw, 5, timeoutMs);
  if (n < 0) return -2;
  if (n < 5 || raw[0] != 0x00 || raw[1] != 0x00 || raw[2] != 0xFF) return -1;
  if ((uint8_t)(raw[3] + raw[4]) != 0) return -1;
  int total = 5 + raw[3] + 2;
  if (total > (int)sizeof raw) return -1;
  readerSend(PN532_NACK, sizeof PN532_NACK);
  n = readerRead(raw, total, 100);
  return n < 0 ? -2 : parseFrame(raw, n, out, maxOut);
}

// Sends one command and waits for its answer. Returns the number of answer bytes copied to
// `answer` (after the two-byte "answer to command X" header), or -1.
int readerCommand(const uint8_t *cmd, uint8_t n, uint8_t *answer, int maxAnswer, uint32_t timeoutMs) {
  uint8_t frame[40], data[40];
  if (n + 8 > (int)sizeof frame) return -1;
  uint8_t len = n + 1;
  uint8_t sum = 0xD4;
  int k = 0;
  frame[k++] = 0x00;
  frame[k++] = 0x00;
  frame[k++] = 0xFF;
  frame[k++] = len;
  frame[k++] = (uint8_t)(0x100 - len);
  frame[k++] = 0xD4;  // "from the host"
  for (uint8_t i = 0; i < n; i++) {
    frame[k++] = cmd[i];
    sum += cmd[i];
  }
  frame[k++] = (uint8_t)(0x100 - sum);
  frame[k++] = 0x00;

  readerSend(frame, k);

  if (readerFrame(data, sizeof data, 100, true) != 0) return -1;  // the reader must acknowledge first
  int got = readerFrame(data, sizeof data, timeoutMs, false);
  if (got == -2) readerSend(PN532_ACK, sizeof PN532_ACK);  // no answer in time: cancel the command
  if (got < 2 || data[0] != 0xD5 || data[1] != (uint8_t)(cmd[0] + 1)) return -1;
  int copy = got - 2 < maxAnswer ? got - 2 : maxAnswer;
  if (copy > 0) memcpy(answer, data + 2, copy);
  return copy;
}

bool readerBegin() {
  uint8_t answer[8];
  bool found = false;
  for (int attempt = 0; attempt < 3 && !found; attempt++) {
    static const uint8_t getFirmware[] = {0x02};
    if (readerCommand(getFirmware, 1, answer, sizeof answer, 200) >= 4 && answer[0] == 0x32) {
      Serial.printf("reader: found PN532, firmware %u.%u\n", answer[1], answer[2]);
      found = true;
    }
  }
  if (!found) return false;
  static const uint8_t normalMode[] = {0x14, 0x01, 0x14, 0x01};        // SAMConfiguration
  static const uint8_t fewRetries[] = {0x32, 0x05, 0xFF, 0x01, 0x02};  // give up quickly when no card
  bool ok = readerCommand(normalMode, sizeof normalMode, answer, sizeof answer, 200) >= 0;
  ok &= readerCommand(fewRetries, sizeof fewRetries, answer, sizeof answer, 200) >= 0;
  if (!ok) Serial.println("reader: answered, but refused its settings");
  return ok;
}

// One look for a card. True with its UID if one is there.
bool readCard(uint8_t *uid, uint8_t &uidLen) {
  static const uint8_t findCard[] = {0x4A, 0x01, 0x00};  // one ISO 14443-A card
  uint8_t answer[24];
  int n = readerCommand(findCard, sizeof findCard, answer, sizeof answer, 400);
  // answer: count, target number, SENS_RES (2), SEL_RES, UID length, UID...
  if (n < 6 || answer[0] != 1) return false;
  uidLen = answer[5];
  if (uidLen == 0 || uidLen > 10 || 6 + uidLen > n) return false;
  memcpy(uid, answer + 6, uidLen);
  return true;
}

void readerFieldOff() {
  static const uint8_t rfOff[] = {0x32, 0x01, 0x00};
  uint8_t answer[4];
  readerCommand(rfOff, sizeof rfOff, answer, sizeof answer, 100);
}

// The card on the reader changed: `uid` is the new one, "" = none.
void cardChanged(const char *uid) {
  if (cardOnReader[0]) playerCardOff();
  strlcpy(cardOnReader, uid, sizeof cardOnReader);
  if (uid[0]) {
    strlcpy(lastCard, uid, sizeof lastCard);
    Serial.printf("card on: %s\n", uid);
    playerCardOn(uid);
  } else {
    Serial.println("card off");
  }
}

void readerTask(void *) {
  Wire1.begin(PIN_READER_SDA, PIN_READER_SCL, 100000);
  Wire1.setTimeOut(50);
  uint8_t misses = 0;
  bool complained = false;
  for (;;) {
    if (!readerFound) {
      readerFound = readerBegin();
      if (!readerFound) {
        if (!complained) Serial.println("reader: NO ANSWER (check its wires and switches; trying again every 5 s)");
        complained = true;
        vTaskDelay(pdMS_TO_TICKS(5000));
        continue;
      }
    }
    uint8_t raw[10], len = 0;
    bool present = readCard(raw, len);
    readerFieldOff();
    if (present) {
      misses = 0;
      char uid[24];
      for (uint8_t i = 0; i < len; i++) snprintf(uid + 2 * i, 3, "%02X", raw[i]);
      if (strcmp(uid, cardOnReader) != 0) cardChanged(uid);
    } else if (cardOnReader[0] && ++misses >= 3) {  // three empty looks in a row = really gone
      misses = 0;
      cardChanged("");
    }
    vTaskDelay(pdMS_TO_TICKS(50));
  }
}

// ---------------------------------------------------------------- HTTP

String uploadPath;
File uploadFile;
size_t uploadBytes = 0;
volatile bool uploadFailed = false;
uint32_t uploadStartMs = 0;

// An upload's bytes go from the network into a big buffer, and a task of its own writes them to
// the SD card in large blocks. Writing each small network packet straight to the card made the
// phone wait for the card after every packet, which halved the speed.
const size_t UPLOAD_QUEUE_BYTES = 256 * 1024;  // in the PSRAM
const size_t UPLOAD_BLOCK_BYTES = 32 * 1024;   // one write to the card
StreamBufferHandle_t uploadQueue = nullptr;
uint8_t *uploadBlock = nullptr;
enum : uint8_t { WRITER_IDLE, WRITER_TAKING, WRITER_FINISHING, WRITER_DROPPING };
volatile uint8_t writerState = WRITER_IDLE;  // set by the web server, back to idle by the writer task
volatile uint32_t writerMs = 0;              // time spent writing to the card, for the log

void uploadWriterTask(void *) {
  for (;;) {
    uint8_t state = writerState;
    if (state == WRITER_IDLE) {
      vTaskDelay(pdMS_TO_TICKS(5));
      continue;
    }
    size_t waiting = xStreamBufferBytesAvailable(uploadQueue);
    if (state == WRITER_DROPPING) {
      xStreamBufferReset(uploadQueue);
      writerState = WRITER_IDLE;
    } else if (waiting >= UPLOAD_BLOCK_BYTES || (state == WRITER_FINISHING && waiting > 0)) {
      size_t n = xStreamBufferReceive(uploadQueue, uploadBlock, UPLOAD_BLOCK_BYTES, 0);
      uint32_t t = millis();
      if (!uploadFailed && uploadFile.write(uploadBlock, n) != n) uploadFailed = true;
      writerMs = writerMs + (millis() - t);
      vTaskDelay(1);  // over SPI a write keeps the processor busy: leave room for everything else
    } else if (state == WRITER_FINISHING) {
      writerState = WRITER_IDLE;  // everything is on the card
    } else {
      vTaskDelay(1);
    }
  }
}

// Tells the writer task to finish (or drop) what it has, and waits for it.
void uploadWriterStop(uint8_t how) {
  if (writerState == WRITER_IDLE) return;
  writerState = how;
  uint32_t start = millis();
  while (writerState != WRITER_IDLE && millis() - start < 30000) delay(1);
  if (writerState != WRITER_IDLE) uploadFailed = true;
}

bool uploadWriterBegin() {
  if (!uploadQueue) {
    static StaticStreamBuffer_t control;
    uint8_t *storage = (uint8_t *)ps_malloc(UPLOAD_QUEUE_BYTES + 1);
    uploadBlock = (uint8_t *)ps_malloc(UPLOAD_BLOCK_BYTES);
    if (!storage || !uploadBlock) return false;
    uploadQueue = xStreamBufferCreateStatic(UPLOAD_QUEUE_BYTES + 1, 1, storage, &control);
    xTaskCreatePinnedToCore(uploadWriterTask, "sdwriter", 4096, nullptr, 2, nullptr, 1);
  }
  xStreamBufferReset(uploadQueue);
  writerMs = 0;
  writerState = WRITER_TAKING;
  return true;
}

void sendError(int code, const char *why) {
  server.send(code, "application/json", String("{\"error\":\"") + why + "\"}");
}

void handleInfo() {
  String ip = online ? WiFi.localIP().toString() : WiFi.softAPIP().toString();
  server.send(200, "application/json",
              String("{\"name\":\"BoopBox-") + boxId + "\",\"ip\":\"" + ip + "\",\"mode\":\"" +
                  (online ? "home" : "hotspot") + "\",\"sd\":" + (sdOk ? "true" : "false") +
                  ",\"sdFreeMB\":" + String(sdFreeMb) + ",\"reader\":" + (readerFound ? "true" : "false") +
                  ",\"card\":\"" + cardOnReader + "\",\"lastCard\":\"" + lastCard + "\",\"playing\":\"" +
                  playingCard + "\"}");
}

// Counting the free space reads the card's whole table the first time (seconds on a big card),
// so it is done at start-up and after changes, not while /info waits.
void measureFreeSpace() {
  uint64_t total = cardFast ? SD_MMC.totalBytes() : SD.totalBytes();
  uint64_t used = cardFast ? SD_MMC.usedBytes() : SD.usedBytes();
  sdFreeMb = sdOk ? (uint32_t)((total - used) >> 20) : 0;
}

void handleList() {
  String path = server.hasArg("path") ? server.arg("path") : "/cards";
  if (!sdOk) return sendError(503, "no SD card");
  if (!allowedPath(path)) return sendError(400, "path not allowed");
  File dir = CARD.open(path);
  if (!dir || !dir.isDirectory()) return sendError(404, "no such folder");
  String out = "[";
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    if (out.length() > 1) out += ",";
    out += String("{\"name\":\"") + jsonEscape(e.name()) + "\",\"dir\":" + (e.isDirectory() ? "true" : "false") +
           ",\"size\":" + String((uint32_t)e.size()) + "}";
    e.close();
  }
  dir.close();
  server.send(200, "application/json", out + "]");
}

void handleDelete() {
  String path = server.arg("path");
  if (!sdOk) return sendError(503, "no SD card");
  if (!allowedPath(path) || path == "/cards") return sendError(400, "path not allowed");
  if (!CARD.exists(path)) return sendError(404, "not found");
  playerReleaseCard(cardOfPath(path));
  if (!removeTree(path)) return sendError(500, "could not delete");
  measureFreeSpace();
  server.send(200, "application/json", "{\"ok\":true}");
}

// Called while a PUT body streams in.
void handleUploadData() {
  HTTPRaw &raw = server.raw();
  if (raw.status == RAW_START) {
    uploadPath = WebServer::urlDecode(server.uri().substring(6));  // what follows "/files"
    uploadBytes = 0;
    uploadFailed = !sdOk || !allowedPath(uploadPath) || uploadPath.endsWith("/");
    if (!uploadFailed) {
      playerReleaseCard(cardOfPath(uploadPath));  // a file that is open for playing can't be replaced
      makeParents(uploadPath);
      String part = uploadPath + ".part";  // renamed when complete, so a cut-off upload never looks finished
      CARD.remove(part);
      uploadFile = CARD.open(part, FILE_WRITE);
      uploadFailed = !uploadFile || !uploadWriterBegin();
      uploadStartMs = millis();
    }
  } else if (raw.status == RAW_WRITE) {
    // Waits here while the buffer is full, which is what slows the phone down to the card's pace.
    if (!uploadFailed && xStreamBufferSend(uploadQueue, raw.buf, raw.currentSize, pdMS_TO_TICKS(10000)) != raw.currentSize) uploadFailed = true;
    uploadBytes += raw.currentSize;
  } else if (raw.status == RAW_END) {
    uploadWriterStop(WRITER_FINISHING);
    if (uploadFile) uploadFile.close();
    if (!uploadFailed) {
      CARD.remove(uploadPath);
      uploadFailed = !CARD.rename(uploadPath + ".part", uploadPath);
    }
  } else if (raw.status == RAW_ABORTED) {
    uploadWriterStop(WRITER_DROPPING);
    if (uploadFile) uploadFile.close();
    CARD.remove(uploadPath + ".part");
    uploadFailed = true;
  }
}

void handleUploadDone() {
  if (uploadFailed) return sendError(500, "upload failed (path, SD card full, or no card)");
  uint32_t ms = max((uint32_t)1, (uint32_t)(millis() - uploadStartMs));
  Serial.printf("upload: %s, %u bytes in %u ms (%u KB/s; the card took %u ms)\n", uploadPath.c_str(), (unsigned)uploadBytes,
                (unsigned)ms, (unsigned)(uploadBytes / 1024 * 1000 / ms), (unsigned)writerMs);
  measureFreeSpace();
  server.send(200, "application/json", String("{\"ok\":true,\"bytes\":") + String((uint32_t)uploadBytes) + "}");
}

void startServer() {
  server.on("/info", HTTP_GET, handleInfo);
  server.on("/files", HTTP_GET, handleList);
  server.on("/files", HTTP_DELETE, handleDelete);
  server.on(UriGlob("/files/*"), HTTP_PUT, handleUploadDone, handleUploadData);
  server.onNotFound([] { sendError(404, "unknown address"); });
  server.begin();
}

// ---------------------------------------------------------------- network

// Runs on the Wi-Fi task, not the main loop: keep it short.
void onNetEvent(arduino_event_t *e) {
  switch (e->event_id) {
    case ARDUINO_EVENT_WIFI_STA_GOT_IP:
      online = true;
      Serial.printf("wifi: joined, http://%s.local or http://%s\n", HOST_NAME,
                    IPAddress(e->event_info.got_ip.ip_info.ip.addr).toString().c_str());
      break;
    case ARDUINO_EVENT_WIFI_STA_DISCONNECTED: {
      online = false;
      static uint8_t lastReason = 0;
      uint8_t reason = e->event_info.wifi_sta_disconnected.reason;
      if (reason != lastReason) Serial.printf("wifi: not joined (reason %u)\n", reason);
      lastReason = reason;
      break;
    }
    case ARDUINO_EVENT_PROV_START:
      Serial.printf("setup: Bluetooth setup is open as \"%s\", pairing code %s\n", provName.c_str(), pairingCode.c_str());
      break;
    case ARDUINO_EVENT_PROV_CRED_RECV:  // never print the password
      Serial.printf("setup: got Wi-Fi \"%s\" from the phone, joining...\n",
                    (const char *)e->event_info.prov_cred_recv.ssid);
      break;
    case ARDUINO_EVENT_PROV_CRED_FAIL:
      Serial.println(e->event_info.prov_fail_reason == NETWORK_PROV_WIFI_STA_AUTH_ERROR
                         ? "setup: wrong Wi-Fi password, try again from the phone"
                         : "setup: that Wi-Fi network wasn't found, try again from the phone");
      break;
    case ARDUINO_EVENT_PROV_CRED_SUCCESS: Serial.println("setup: Wi-Fi saved"); break;
    case ARDUINO_EVENT_PROV_END:
      provisioning = false;
      WiFi.setAutoReconnect(true);  // from now on Arduino's Wi-Fi does the reconnecting
      Serial.println("setup: Bluetooth setup closed");
      break;
    default: break;
  }
}

bool haveSavedWifi() {
  wifi_config_t conf = {};
  return esp_wifi_get_config(WIFI_IF_STA, &conf) == ESP_OK && conf.sta.ssid[0] != 0;
}

uint32_t lastHomeTryMs = 0;
const uint32_t HOME_RETRY_MS = 120000;

void startHotspot() {
  // Joining attempts make the radio hop channels, which stalls anyone on the hotspot. So while
  // the hotspot is open the box only tries the home network now and then, with no phone on it.
  WiFi.setAutoReconnect(false);
  WiFi.disconnect(false, false);
  WiFi.mode(WIFI_AP_STA);
  WiFi.softAP(apName.c_str(), AP_PASSWORD);
  hotspot = true;
  lastHomeTryMs = millis();
  Serial.printf("wifi: hotspot \"%s\" (password %s), http://%s\n", apName.c_str(), AP_PASSWORD,
                WiFi.softAPIP().toString().c_str());
}

void stopHotspot() {
  WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  hotspot = false;
  Serial.println("wifi: on the home network, hotspot closed");
}

void startNetwork() {
  uint64_t mac = ESP.getEfuseMac();  // the chip's factory address: the same on every start
  char id[5];
  snprintf(id, sizeof id, "%02X%02X", (uint8_t)(mac >> 32), (uint8_t)(mac >> 40));
  boxId = id;
  apName = "BoopBox-" + boxId;
  provName = "PROV_BoopBox-" + boxId;   // Espressif's setup app lists devices whose name starts "PROV_"
  pairingCode = "boop" + boxId;         // to be printed on the box's label later
  pairingCode.toLowerCase();

  WiFi.onEvent(onNetEvent);
  WiFi.mode(WIFI_STA);
  WiFi.setHostname(HOST_NAME);
  if (haveSavedWifi()) {
    Serial.println("wifi: joining the saved network...");
    WiFi.begin();
  } else {
    Serial.println("wifi: none saved, opening Bluetooth setup");
    provisioning = true;
    // The setup manager retries the join itself; Arduino's own retry on top of it makes the two
    // collide ("sta is connecting") and the join never gets through.
    WiFi.setAutoReconnect(false);
    // This core only has Security 2, which wants an SRP salt and verifier made from a user name and
    // the pairing code, not the code itself. The setup app's default Security 2 user name is
    // "wifiprov". WiFiProv passes its `pop` argument straight through as the security parameters.
    static network_prov_security2_params_t sec2 = {};
    static char *salt = nullptr, *verifier = nullptr;
    int verifierLen = 0;
    if (!salt) {
      const char *user = "wifiprov";
      if (esp_srp_gen_salt_verifier(user, strlen(user), pairingCode.c_str(), pairingCode.length(), &salt, 16,
                                    &verifier, &verifierLen) != ESP_OK) {
        Serial.println("setup: could not prepare the pairing code");
        return;
      }
      sec2.salt = salt;
      sec2.salt_len = 16;
      sec2.verifier = verifier;
      sec2.verifier_len = verifierLen;
    }
    WiFiProv.beginProvision(NETWORK_PROV_SCHEME_BLE, NETWORK_PROV_SCHEME_HANDLER_NONE, NETWORK_PROV_SECURITY_2,
                            (const char *)&sec2, provName.c_str(), NULL, PROV_UUID, false);
  }
  joinStartMs = millis();
}

// Call from the loop: names the box on the network once it's joined, and opens the hotspot
// if a saved network can't be reached.
void serviceNetwork() {
  static bool mdnsUp = false;
  if (online && !mdnsUp) {
    mdnsUp = MDNS.begin(HOST_NAME);
    MDNS.addService("http", "tcp", 80);
    MDNS.addService("boopbox", "tcp", 80);  // the app looks for this one
  }
  if (!online && !hotspot && !provisioning && millis() - joinStartMs > JOIN_TIMEOUT_MS) {
    Serial.println("wifi: can't reach the saved network, opening the hotspot");
    startHotspot();
  }
  if (hotspot) {
    int phones = WiFi.softAPgetStationNum();
    static int lastPhones = 0;
    if (phones != lastPhones) Serial.printf("hotspot: %d phone(s) connected\n", phones);
    lastPhones = phones;
    if (online && phones == 0) stopHotspot();
    else if (!online && phones == 0 && millis() - lastHomeTryMs > HOME_RETRY_MS) {
      lastHomeTryMs = millis();
      WiFi.begin();  // one attempt; it either joins (and the hotspot closes) or gives up
    }
  }
}

// ---------------------------------------------------------------- serial commands

void listFolder(const String &path) {
  File dir = CARD.open(path);
  if (!dir || !dir.isDirectory()) {
    Serial.printf("ls: no folder %s\n", path.c_str());
    return;
  }
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    Serial.printf("  %s%s  %u\n", e.name(), e.isDirectory() ? "/" : "", (unsigned)e.size());
    e.close();
  }
  dir.close();
}

void command(String line) {
  line.trim();
  if (line == "forget") {
    esp_wifi_restore();  // clears the saved network
    Serial.println("wifi: forgotten, restarting into Bluetooth setup");
    delay(300);
    ESP.restart();
  } else if (line == "status") {
    if (online) Serial.printf("wifi: home network \"%s\", %s\n", WiFi.SSID().c_str(), WiFi.localIP().toString().c_str());
    else if (provisioning) Serial.printf("wifi: waiting for Bluetooth setup as \"%s\", pairing code %s\n", provName.c_str(), pairingCode.c_str());
    else Serial.println("wifi: not joined yet");
    if (hotspot) {
      uint8_t primary = 0;
      wifi_second_chan_t second = WIFI_SECOND_CHAN_NONE;
      wifi_bandwidth_t width = WIFI_BW20;
      esp_wifi_get_channel(&primary, &second);
      esp_wifi_get_bandwidth(WIFI_IF_AP, &width);
      Serial.printf("hotspot: \"%s\", %s, channel %u, %s MHz wide\n", apName.c_str(), WiFi.softAPIP().toString().c_str(),
                    primary, width == WIFI_BW40 ? "40" : "20");
      wifi_sta_list_t phones = {};
      if (esp_wifi_ap_get_sta_list(&phones) == ESP_OK)
        for (int i = 0; i < phones.num; i++) Serial.printf("hotspot: a phone, heard at %d dBm\n", phones.sta[i].rssi);
    }
    Serial.printf("sd: %s, %u MB free\n", !sdOk ? "none" : cardFast ? "ok" : "ok, the slow way (SPI)", (unsigned)sdFreeMb);
    Serial.printf("reader: %s, card on it: %s, last card: %s\n", readerFound ? "ok" : "NO ANSWER",
                  cardOnReader[0] ? cardOnReader : "none", lastCard[0] ? lastCard : "none");
    {
      PlayerGuard g;
      if (!trackLoaded) Serial.println("play: nothing");
      else
        Serial.printf("play: %s %s (%d of %d), %u s in, card %s, volume %d of 33\n", trackPaused ? "paused" : "playing",
                      tracks[trackIndex].c_str(), trackIndex + 1, (int)tracks.size(), (unsigned)audio.getAudioCurrentTime(),
                      playingCard[0] ? playingCard : "none", volume);
    }
    Serial.printf("memory: %u free, %u free PSRAM\n", (unsigned)ESP.getFreeHeap(), (unsigned)ESP.getFreePsram());
  } else if (line.startsWith("card ")) {
    String uid = line.substring(5);
    uid.trim();
    uid.toUpperCase();
    if (uid == "OFF") playerCardOff();
    else playerCardOn(uid.c_str());
  } else if (line.startsWith("play ")) {
    String path = line.substring(5);
    path.trim();
    playerPlayFile(path);
  } else if (line.startsWith("cp ")) {
    // For the bench, where the computer can't write to the SD card: cp /test.wav /cards/04A1B2C3/001.wav
    int space = line.indexOf(' ', 3);
    String from = line.substring(3, space < 0 ? line.length() : space), to = space < 0 ? "" : line.substring(space + 1);
    to.trim();
    File in = CARD.open(from);
    if (!in || in.isDirectory() || !to.startsWith("/")) {
      Serial.println("cp: cp <file> <new file>, both starting with /");
    } else {
      playerReleaseCard(cardOfPath(to));
      makeParents(to);
      File out = CARD.open(to, FILE_WRITE);
      static uint8_t buf[4096];
      size_t n, total = 0;
      while (out && (n = in.read(buf, sizeof buf)) > 0 && out.write(buf, n) == n) total += n;
      Serial.printf("cp: %u of %u bytes to %s\n", (unsigned)total, (unsigned)in.size(), to.c_str());
      if (out) out.close();
    }
    if (in) in.close();
  } else if (line == "stop") {
    playerStop();
    Serial.println("play: stopped");
  } else if (line.startsWith("vol ")) {
    volume = constrain((int)line.substring(4).toInt(), 0, 33);
    codecVolume(volume);
    Serial.printf("volume %d of 33\n", volume);
  } else if (line == "quiet") {
    audioChatty = !audioChatty;
    Serial.printf("decoder messages %s\n", audioChatty ? "on" : "off");
  } else if (line == "scan") {
    bool wasJoining = !online && !provisioning && !hotspot;
    if (wasJoining) {  // a scan fails while a join attempt is running
      WiFi.setAutoReconnect(false);
      WiFi.disconnect(false, false);
      delay(200);
    }
    int n = WiFi.scanNetworks();
    if (wasJoining) {
      WiFi.setAutoReconnect(true);
      WiFi.begin();
    }
    Serial.printf("scan: %d networks (signal in dBm: -50 strong, -70 fair, -80 weak)\n", n);
    for (int i = 0; i < n; i++)
      Serial.printf("  %-32s  %4d dBm  channel %2d  %s\n", WiFi.SSID(i).c_str(), WiFi.RSSI(i), WiFi.channel(i),
                    WiFi.encryptionType(i) == WIFI_AUTH_OPEN ? "open" : "");
    WiFi.scanDelete();
  } else if (line.startsWith("ls")) {
    String path = line.length() > 3 ? line.substring(3) : "/";
    path.trim();
    listFolder(path);
  } else if (line.length()) {
    Serial.println("commands: status | scan | forget | ls [folder] | cp <file> <new file> | card <UID> | card off | play <file> | stop | vol <0-33> | quiet");
  }
}

// ---------------------------------------------------------------- main

void setup() {
  Serial.begin(115200);
  delay(300);
  Serial.println();
  Serial.println("BoopBox firmware, stage 2: cards play; Bluetooth Wi-Fi setup and SD file server");
  sdOk = mountCard();
  Serial.printf("sd: %s\n", !sdOk ? "NOT FOUND" : cardFast ? "mounted" : "mounted the slow way (SPI): unplug the box and plug it back in for fast uploads");
  if (sdOk && !CARD.exists("/cards")) CARD.mkdir("/cards");
  measureFreeSpace();
  startPlayer();
  xTaskCreatePinnedToCore(readerTask, "reader", 10240, nullptr, 2, nullptr, 1);
  startNetwork();
  startServer();
}

void loop() {
  serviceNetwork();
  server.handleClient();
  static String line;
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '\n' || c == '\r') {
      if (line.length()) command(line);
      line = "";
    } else {
      line += c;
    }
  }
  delay(1);
}
