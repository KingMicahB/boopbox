// BoopBox firmware, stage 3: a card on the reader plays; the phone app is the box's companion
// over Bluetooth.
//
// Board: ESP32 Audio Kit V2.2 (ESP32-A1S, 4 MB PSRAM). Build with
//   arduino-cli compile --fqbn esp32:esp32:esp32:PSRAM=enabled,PartitionScheme=huge_app
// Needs the library ESP32-audioI2S (4.0.1), which decodes MP3, M4A / AAC, FLAC, OGG / Opus and WAV.
//
// Cards (player.h, reader.h):
//   A card's songs live in /cards/<UID>/ on the SD card (UID = the card's own number, in capital
//   hex with no spaces, the same as the phone app shows it). They play in name order.
//   Card on the reader      -> plays from the first song
//   Card taken away         -> pause
//   Same card back          -> carries on where it stopped; another card starts from its beginning
//   A card the box has not got -> the box asks the phone for it over Bluetooth. The phone
//                              answers with where the songs can be had, the box plays the first
//                              one from the phone at once, and the phone copies the whole card
//                              to the SD card meanwhile, so next time the box needs no phone.
// Knobs (knobs.h): knob 1 = volume, knob 2 = next song / back.
// Phone (link.h): Bluetooth LE, always on while the box is awake. Wi-Fi (hotspot.h, http.h) is
//   off until the phone asks for the box's hotspot to send songs, and closes again afterwards.
// Pairing (reader.h): hold the phone, with the BoopBox app, on the reader.
// Power (power.h): naps when nothing plays (a card or a knob wakes it), later switches off
//   (knob 2 wakes it).
//
// Serial commands (115200 baud, one per line):
//   status                 SD card, reader, what is playing, phone, power
//   ls [folder]            list a folder on the SD card
//   cp <file> <new file>   copy a file on the SD card, e.g. cp /test.wav /cards/04A1B2C3/001.wav
//   rm <file or folder>    delete it (only inside /cards), e.g. rm /cards/04A1B2C3 to make the box forget a card
//   card <UID>             as if that card was put on the reader ("card off" = taken away)
//   play <file>            play one file, e.g. play /test.wav
//   stop | pause | resume | next | prev
//   vol <0-33>             loudness
//   hotspot on | off       open / close the hotspot by hand (prints its password)
//   secret                 the box's secret, for testing the Bluetooth link from a computer
//   unpair                 make a new secret: every phone has to be tapped on the box again
//   nap <minutes> | deep <minutes>   when to nap / switch off (0 = never); "nap now", "deep now"
//   say <json>             a command as the phone would send it over Bluetooth (link.h)
//   quiet                  start / stop printing what the sound decoder says
//   field pulse | field steady   the reader's radio field off between looks (ticks in earphones) or left on
//   look <ms>              how often a card resting on the reader is asked whether it is still there
//   pace <ms>              how often Bluetooth speaks while sound plays (each time is a tick in earphones)
//   rfpower <1-63>         how strong the reader's radio field is (63 = full; until the next restart)
//   steady on|off|auto     the processor stays awake instead of dozing between jobs (an even current,
//                          no whine in earphones); auto = while the sound outputs are on
//   amp off|on             the loudspeaker amplifier alone (the earphone socket stays as it is)
//   reader off|on, bt off|on, outputs hold|auto   switch one thing off at a time to hear what
//                          it adds to the sound (outputs hold = left on when nothing plays)

#include <WiFi.h>
#include <esp_wifi.h>
#include <WebServer.h>
#include <uri/UriGlob.h>
#include <SD.h>
#include <SD_MMC.h>
#include <SPI.h>
#include <Wire.h>
#include <Audio.h>
#include <Preferences.h>
#include <BLE.h>
#include <SHA2Builder.h>
#include <esp_sleep.h>
#include <esp_mac.h>
#include <driver/uart.h>
#include <driver/gpio.h>
#include <esp_freertos_hooks.h>
#include <vector>
#include <algorithm>

// 1 = build in the try at Bluetooth headphones (see "a try at Bluetooth headphones" below). It
// keeps the older half of Bluetooth, which headphones speak, from being thrown away at start,
// and that costs memory all the time: leave at 0 for the box as it is used.
// Measured 2026-11-26 with a phone signed in: 55.8 KB free without it, 38.3 KB with that half
// kept, 37.1 KB once sound for headphones was started and it had looked round. Not measured:
// a headphone actually connected and playing.
#define BOOPBOX_HEADPHONE_TEST 0
#if BOOPBOX_HEADPHONE_TEST
#include <esp32-hal-alloc-bt-classic-mem.h>
#include <esp_gap_bt_api.h>
#include <esp_a2dp_api.h>
#include <esp_avrc_api.h>
#endif

#define FIRMWARE_VERSION 3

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
const int PIN_EARPHONE_SWITCH = 39;  // the kit's earphone socket has a switch on this pin: low = earphones in
const uint8_t ES8388_ADDR = 0x10;
// The card reader (PN532, switches "1 0" = I2C) on the ESP32's second I2C port.
const int PIN_READER_SDA = 18, PIN_READER_SCL = 23;
const uint8_t PN532_I2C_ADDR = 0x24;
// The knobs, {CLK, DT}: knob 1 volume, knob 2 next song / back.
const int KNOB_PINS[2][2] = {{22, 5}, {19, 36}};

bool sdOk = false;
uint32_t sdFreeMb = 0;
String boxId;   // last four hex digits of the chip's address, e.g. "C7D8"
String apName;  // "BoopBox-C7D8": the box's name over Bluetooth and its hotspot's name

// Written by the reader and player tasks, read by others. Plain text, no String: they are read
// from another task.
char cardOnReader[24] = "";  // the card lying on the reader now
char lastCard[24] = "";      // the last card seen, still there or not
char playingCard[24] = "";   // the card whose songs are loaded
bool readerFound = false;
volatile bool napping = false;
WebServer server(80);  // the file server, reachable only while the hotspot is open (http.h)
TaskHandle_t playerTaskHandle = nullptr, readerTaskHandle = nullptr, knobTaskHandle = nullptr;

// The processor dozes whenever it has nothing to do and is woken a thousand times a second
// (the knobs, the player, the system's own clock). Dozing and waking is a current that goes up
// and down a thousand times a second, and the earphone output plays that as a whine. So while
// the sound outputs are on the processor does not doze: it draws more, but evenly. With the
// outputs off (nothing playing, and the nap) it dozes as before.
volatile int8_t steadyMode = -1;  // -1 = as said above; "steady on|off|auto" on the serial port: 1 = always awake, 0 = always dozing
extern bool outputsOn;            // codec.h

// Asked by the system each time a processor core has nothing to do: true = doze until the next
// interruption, false = ask again at once (stay awake).
bool mayDoze() {
  return steadyMode == 0 || (steadyMode < 0 && !outputsOn);
}

// Free memory in the chip itself (the Bluetooth and Wi-Fi stacks can only use that kind), for the log.
void printHeap(const char *when) {
  Serial.printf("memory %s: %u free (largest piece %u), %u free PSRAM\n", when, (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL),
                (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL), (unsigned)ESP.getFreePsram());
}

// Things one part needs from a part further down.
void noteActivity();
bool linkReady();
void linkSendState();
void linkSendCard(const char *uid, bool have);
void startServer();
void napWakeSound();
void napBetweenLooks();
extern volatile bool deepSleepWanted, readerParked;

#include "settings.h"
#include "sdcard.h"
#include "codec.h"
#include "player.h"
#include "knobs.h"
#include "hotspot.h"
#include "http.h"
#include "link.h"
#include "reader.h"
#include "power.h"

// ---------------------------------------------------------------- a try at Bluetooth headphones

// Only to find out whether sound for Bluetooth headphones fits beside everything else. Built in
// with BOOPBOX_HEADPHONE_TEST 1 (see the top of this file); "headphones" on the serial port then
// starts that part of Bluetooth, says what memory it took, and lists the headphones and
// loudspeakers it can hear for a few seconds. It plays nothing through them.
#if BOOPBOX_HEADPHONE_TEST
void headphoneHeard(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t *param) {
  if (event == ESP_BT_GAP_DISC_STATE_CHANGED_EVT) {
    Serial.printf("headphones: %s\n", param->disc_st_chg.state == ESP_BT_GAP_DISCOVERY_STARTED ? "looking round..." : "done looking");
    if (param->disc_st_chg.state != ESP_BT_GAP_DISCOVERY_STARTED) printHeap("after looking");
    return;
  }
  if (event != ESP_BT_GAP_DISC_RES_EVT) return;
  char name[64] = "";
  for (int i = 0; i < param->disc_res.num_prop; i++) {
    esp_bt_gap_dev_prop_t *p = &param->disc_res.prop[i];
    uint8_t *text = nullptr;
    uint8_t len = 0;
    if (p->type == ESP_BT_GAP_DEV_PROP_BDNAME) {
      text = (uint8_t *)p->val;
      len = (uint8_t)min(p->len, 63);
    } else if (p->type == ESP_BT_GAP_DEV_PROP_EIR && !name[0]) {
      text = esp_bt_gap_resolve_eir_data((uint8_t *)p->val, ESP_BT_EIR_TYPE_CMPL_LOCAL_NAME, &len);
      if (!text) text = esp_bt_gap_resolve_eir_data((uint8_t *)p->val, ESP_BT_EIR_TYPE_SHORT_LOCAL_NAME, &len);
      if (len > 63) len = 63;
    }
    if (text && len) {
      memcpy(name, text, len);
      name[len] = 0;
    }
  }
  const uint8_t *a = param->disc_res.bda;
  Serial.printf("headphones: heard %02X:%02X:%02X:%02X:%02X:%02X  %s\n", a[0], a[1], a[2], a[3], a[4], a[5], name[0] ? name : "(no name given)");
}

void headphoneAudioEvent(esp_a2d_cb_event_t event, esp_a2d_cb_param_t *) {
  Serial.printf("headphones: sound event %d\n", (int)event);
}

void headphoneTest() {
  printHeap("before the headphone part of Bluetooth");
  int gap = esp_bt_gap_register_callback(headphoneHeard);
  int remote = esp_avrc_ct_init();
  int events = esp_a2d_register_callback(headphoneAudioEvent);
  int source = esp_a2d_source_init();
  delay(800);
  printHeap("with it started");
  int looking = esp_bt_gap_start_discovery(ESP_BT_INQ_MODE_GENERAL_INQUIRY, 8, 0);
  Serial.printf("headphones: started (0 = fine): listening %d, remote control %d, sound events %d, sound source %d, looking round %d\n", gap, remote,
                events, source, looking);
}
#endif

// ---------------------------------------------------------------- serial commands

void command(String line) {
  line.trim();
  noteActivity();
  if (line == "status") {
    Serial.printf("name: %s%s\n", settings.name[0] ? settings.name : apName.c_str(), settings.name[0] ? "" : " (none given in the app)");
    Serial.printf("sd: %s, %u MB free\n", !sdOk ? "none" : cardFast ? "ok" : "ok, the slow way (SPI)", (unsigned)sdFreeMb);
    Serial.printf("reader: %s, card on it: %s, last card: %s\n", readerFound ? "ok" : "NO ANSWER",
                  cardOnReader[0] ? cardOnReader : "none", lastCard[0] ? lastCard : "none");
    {
      PlayerGuard g;
      if (!trackLoaded) Serial.println("play: nothing");
      else
        Serial.printf("play: %s %s (%d of %d)%s, %u s in, card %s\n", trackPaused ? "paused" : "playing", tracks[trackIndex].c_str(),
                      trackIndex + 1, (int)tracks.size(), trackFromPhone ? " from the phone" : "", (unsigned)audio.getAudioCurrentTime(),
                      playingCard[0] ? playingCard : "none");
    }
    Serial.printf("volume: %d of 33, limit %d%s\n", settings.volume, volumeLimit(), bedtimeNow() ? " (bedtime)" : "");
    Serial.printf("earphones: %s\n", earphones ? "plugged in" : "out");
    Serial.printf("knobs: pins %d%d %d%d (11 = resting), clicks so far: volume %d, song %d\n", digitalRead(KNOB_PINS[0][0]),
                  digitalRead(KNOB_PINS[0][1]), digitalRead(KNOB_PINS[1][0]), digitalRead(KNOB_PINS[1][1]), (int)volumeTurns, (int)songTurns);
    if (clockKnown) Serial.printf("clock: %02d:%02d\n", minutesNow() / 60, minutesNow() % 60);
    else Serial.println("clock: not known yet (the phone sets it)");
    Serial.printf("phone: Bluetooth %s, %s, %s\n", linkUp ? "on" : "off", linkReady() ? "a phone is signed in" : linkConnected ? "connected, not signed in" : "nothing connected",
                  settings.paired ? "paired" : "never paired");
    if (hotspot) Serial.printf("hotspot: \"%s\" open (Bluetooth is off meanwhile), %d phone(s) on it\n", apName.c_str(), WiFi.softAPgetStationNum());
    else Serial.println("hotspot: closed");
    Serial.printf("power: %s, idle %u s, naps after %u min, off after %u min; slept %u times between looks (%u refused)\n",
                  napping ? "napping" : "awake", (unsigned)((millis() - lastActiveMs) / 1000), settings.napAfterMin,
                  settings.deepAfterMin, (unsigned)napSleeps, (unsigned)napSleepRefused);
    printHeap("now");
    Serial.printf("memory: least ever free %u; unused stack: player %u, reader %u, knobs %u, main %u\n",
                  (unsigned)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL), (unsigned)uxTaskGetStackHighWaterMark(playerTaskHandle),
                  (unsigned)uxTaskGetStackHighWaterMark(readerTaskHandle), (unsigned)uxTaskGetStackHighWaterMark(knobTaskHandle),
                  (unsigned)uxTaskGetStackHighWaterMark(nullptr));
  } else if (line.startsWith("card ")) {
    String uid = line.substring(5);
    uid.trim();
    uid.toUpperCase();
    simulatedCard = uid != "OFF";
    cardChanged(simulatedCard ? uid.c_str() : "");
  } else if (line.startsWith("play ")) {
    String path = line.substring(5);
    path.trim();
    playerPlayFile(path);
  } else if (line.startsWith("cp ")) {
    // For the bench, where the computer can't write to the SD card.
    int space = line.indexOf(' ', 3);
    String from = line.substring(3, space < 0 ? line.length() : space), to = space < 0 ? "" : line.substring(space + 1);
    to.trim();
    File in = CARD.open(from);
    if (!in || in.isDirectory() || !to.startsWith("/")) {
      Serial.println("cp: cp <file> <new file>, both starting with /");
    } else {
      playerReleaseFile(to);
      makeParents(to);
      File out = CARD.open(to, FILE_WRITE);
      static uint8_t buf[4096];
      size_t n, total = 0;
      while (out && (n = in.read(buf, sizeof buf)) > 0 && out.write(buf, n) == n) total += n;
      Serial.printf("cp: %u of %u bytes to %s\n", (unsigned)total, (unsigned)in.size(), to.c_str());
      if (out) out.close();
    }
    if (in) in.close();
  } else if (line.startsWith("rm ")) {
    String path = line.substring(3);
    path.trim();
    if (!allowedPath(path) || path == "/cards") {
      Serial.println("rm: only inside /cards, or /test.*");
    } else {
      playerReleaseCard(cardOfPath(path));
      Serial.printf("rm: %s %s\n", path.c_str(), removeTree(path) ? "deleted" : "is not there");
      measureFreeSpace();
    }
  } else if (line == "stop") {
    playerStop();
    Serial.println("play: stopped");
  } else if (line == "pause") {
    playerPause();
  } else if (line == "resume") {
    playerResume();
  } else if (line == "next" || line == "prev") {
    playerSkip(line == "next" ? 1 : -1);
  } else if (line.startsWith("vol ")) {
    setVolume((int)line.substring(4).toInt());
    Serial.printf("volume %d of 33 (limit %d)\n", settings.volume, volumeLimit());
  } else if (line == "hotspot on") {
    hotspotOpen();
    Serial.printf("hotspot: password %s\n", hotspotPassword().c_str());
  } else if (line == "hotspot off") {
    hotspotClose();
  } else if (line == "secret") {
    Serial.printf("secret: %s\n", toHex(settings.secret, sizeof settings.secret).c_str());
  } else if (line == "unpair") {
    settings.haveSecret = false;
    settings.paired = false;
    settingsEnsureSecret();
    settingsSave();
    Serial.println("pair: new secret made. Tap the phone on the box again.");
  } else if (line == "nap now") {
    enterNap();
  } else if (line == "deep now") {
    enterDeepSleep();
  } else if (line.startsWith("nap ") || line.startsWith("deep ")) {
    uint16_t minutes = (uint16_t)line.substring(line.indexOf(' ') + 1).toInt();
    if (line.startsWith("nap")) settings.napAfterMin = minutes;
    else settings.deepAfterMin = minutes;
    settingsSave();
    Serial.printf("power: naps after %u min, off after %u min (0 = never)\n", settings.napAfterMin, settings.deepAfterMin);
  } else if (line.startsWith("say ")) {
    // What a phone would say over Bluetooth, typed here instead; the answers are printed.
    String answer;
    linkHttpAnswer = &answer;
    linkHandle(line.substring(4));
    linkHttpAnswer = nullptr;
    Serial.print(answer);
  } else if (line == "quiet") {
    audioChatty = !audioChatty;
    Serial.printf("decoder messages %s\n", audioChatty ? "on" : "off");
  } else if (line == "field pulse" || line == "field steady") {
    fieldPulsed = line == "field pulse";
    Serial.printf("reader: its radio field %s\n", fieldPulsed ? "goes off between looks (the old way)" : "stays on between looks");
  } else if (line == "reader off" || line == "reader on") {
    readerPaused = line == "reader off";
    Serial.printf("reader: %s\n", readerPaused ? "left alone, its radio field off (cards are not noticed until \"reader on\")" : "looking for cards again");
  } else if (line.startsWith("look ")) {
    restingGapMs = constrain(line.substring(5).toInt(), 50, 5000);
    Serial.printf("reader: a card that rests on it is asked every %u ms\n", restingGapMs);
  } else if (line.startsWith("pace ")) {
    linkQuietMs = constrain(line.substring(5).toInt(), 50, 4000);
    linkAdvPace = -1;
    linkConnPace = -1;
    Serial.printf("link: while sound plays, Bluetooth speaks every %u ms\n", linkQuietMs);
  } else if (line.startsWith("rfpower ")) {
    wantedFieldStrength = constrain(line.substring(8).toInt(), 1, 63);
  } else if (line == "bt off" || line == "bt on") {
    if (line == "bt off") linkEnd();
    else linkBegin();
    Serial.printf("link: Bluetooth %s\n", linkUp ? "on" : "off");
  } else if (line == "steady on" || line == "steady off" || line == "steady auto") {
    steadyMode = line == "steady on" ? 1 : line == "steady off" ? 0 : -1;
    Serial.printf("power: the processor %s\n", steadyMode == 1 ? "always stays awake (even current)" : steadyMode == 0 ? "always dozes between jobs (whines in earphones)"
                                                                                                    : "stays awake while the sound outputs are on");
#if BOOPBOX_HEADPHONE_TEST
  } else if (line == "headphones") {
    headphoneTest();
#endif
  } else if (line == "amp off" || line == "amp on") {
    digitalWrite(PIN_AMP_ENABLE, line == "amp on" ? HIGH : LOW);
    Serial.printf("sound: the loudspeaker amplifier is %s (until the sound next starts or stops)\n", line == "amp on" ? "on" : "off");
  } else if (line == "outputs hold" || line == "outputs auto") {
    outputsHeld = line == "outputs hold";
    Serial.printf("sound: the outputs %s\n", outputsHeld ? "stay on when nothing plays" : "go off when nothing plays");
  } else if (line.startsWith("ls")) {
    String path = line.length() > 3 ? line.substring(3) : "/";
    path.trim();
    listFolder(path);
  } else if (line.length()) {
    Serial.println("commands: status | ls [folder] | cp <file> <new file> | rm <path> | card <UID> | card off | play <file> | stop | pause | resume | "
                   "next | prev | vol <0-33> | hotspot on|off | secret | unpair | nap <min>|now | deep <min>|now | say <json> | quiet | field pulse|steady | look <ms> | pace <ms> | rfpower <1-63> | reader off|on | bt off|on | amp off|on | steady on|off|auto | outputs hold|auto");
  }
}

// ---------------------------------------------------------------- main

void setup() {
  Serial.begin(115200);
  delay(300);
  Serial.println();
  Serial.printf("BoopBox firmware, stage %d (%s)\n", FIRMWARE_VERSION, wakeReason());
  pinMode(PIN_EARPHONE_SWITCH, INPUT);
  esp_register_freertos_idle_hook_for_cpu(mayDoze, 0);
  esp_register_freertos_idle_hook_for_cpu(mayDoze, 1);
  uint64_t mac = ESP.getEfuseMac();  // the chip's factory address: the same on every start
  char id[5];
  snprintf(id, sizeof id, "%02X%02X", (uint8_t)(mac >> 32), (uint8_t)(mac >> 40));
  boxId = id;
  apName = "BoopBox-" + boxId;
  // The chip's own memory (about 175 KB free at this point) is what the Bluetooth and Wi-Fi
  // stacks, task stacks and the sound output must have; everything else can live in the 4 MB of
  // PSRAM. By default only pieces of 4 KB and more go there: send the small ones there too.
  heap_caps_malloc_extmem_enable(128);
  // Twice the receive buffers for the Wi-Fi radio (8, not the 4 this library picks to save
  // memory): about 6 KB, for songs arriving from the phone. Has to be said before Wi-Fi first starts.
  WiFi.useStaticBuffers(true);
  printHeap("at start");
  settingsLoad();
  sdOk = mountCard();
  printHeap("with the SD card");
  Serial.printf("sd: %s\n", !sdOk ? "NOT FOUND" : cardFast ? "mounted" : "mounted the slow way (SPI): unplug the box and plug it back in for fast uploads");
  if (sdOk && !CARD.exists("/cards")) CARD.mkdir("/cards");
  measureFreeSpace();
  startPlayer();
  printHeap("with the player");
  startKnobs();
  xTaskCreatePinnedToCore(readerTask, "reader", 4608, nullptr, 2, &readerTaskHandle, 1);
  printHeap("with knobs and reader");
  linkBegin();
  printHeap("with Bluetooth");
  lastActiveMs = millis();
}

void loop() {
  servicePower();
  serviceLink();
  serviceHotspot();
  servicePlayer();
  serviceSettings();
  if (hotspot) server.handleClient();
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
