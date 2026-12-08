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
//   Card taken away         -> stop, pause or keep playing, as the phone app says for that card
//                              (lift.h); a card the app said nothing about pauses
//   Same card back          -> carries on where it paused; another card starts from its beginning
//   A card the box has not got -> the box asks the phone for it over Bluetooth. The phone
//                              answers with where the songs can be had, the box plays the first
//                              one from the phone at once, and the phone copies the whole card
//                              to the SD card meanwhile, so next time the box needs no phone.
// Knobs (knobs.h): knob 1 = volume, knob 2 = next song / back. The volume turned down to nothing
//   pauses; turned up again it carries on (player.h).
// Phone (link.h): Bluetooth LE, always on while the box is awake. Wi-Fi (hotspot.h, http.h) is
//   off until the phone asks for the box's hotspot to send songs, and closes again afterwards.
// Pairing (reader.h): hold the phone, with the BoopBox app, on the reader.
// Power (power.h): the box runs from a battery and has no switch. It naps after a minute with
//   nothing playing (a card or a knob wakes it) and switches off after five (a knob wakes it).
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
//   off light | off deep   how the box is off: light = either knob wakes it, deep = least current, only knob 2 wakes it
//   naplook <ms>           how often a napping box looks at the reader (100-5000; longer = less current, a card starts later)
//   offlook <ms>           "off" is a nap with a look this often, so a card still wakes the box (500-10000; 0 = really off, only a knob wakes it)
//   cards                  the cards on the SD card, with their rules (cards.h)
//   rule <UID> [stop|pause|keep] [continue|restart]   a card's rules (lift.h), e.g. rule 04A1B2C3 keep restart
//   say <json>             a command as the phone would send it over Bluetooth (link.h)
//   quiet                  start / stop printing what the sound decoder says
//   field pulse | field steady   the reader's radio field off between looks (ticks in earphones) or left on
//   look <ms>              how often a card resting on the reader is asked whether it is still there
//   pace <ms>              how often Bluetooth speaks while sound plays (each time is a tick in earphones)
//   rfpower <1-63>         how strong the reader's radio field is (63 = full; until the next restart)
//   steady on|off|auto     the processor stays awake instead of dozing between jobs (an even current,
//                          no whine in earphones); auto = while the sound outputs are on
//   amp off|on             the loudspeaker amplifier alone (the earphone socket stays as it is)
//   reader sleep | reader wake | reader soak <n> | reader sleeprestart   trying the reader's own power-down (reader.h)
//   reader powerdown on|off   whether a box that is off sends the reader there (kept)
//   wake clock 0|1 | wake poke 0|1|2 | wake pause <ms> | wake patience <ms> | wake show   how the reader is woken (until power is cut)
//   reader off|on, bt off|on, outputs hold|auto   switch one thing off at a time to hear what
//                          it adds to the sound (outputs hold = left on when nothing plays)

#include <WiFi.h>
#include <esp_wifi.h>
#include <esp_phy_init.h>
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

// 1 = build in Bluetooth headphones (headphones.h). A box that has never been given headphones
// pays nothing for it: the memory they need is only kept once they have been asked for.
// Measured 2026-11-26, memory free with a phone signed in: 55.8 KB without headphones; with
// them asked for 38 KB, connected 31 KB, a song playing through them 29 KB (lowest seen 24 KB).
#define BOOPBOX_HEADPHONES 1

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
volatile bool wifiAwake = false;  // Wi-Fi is on or coming on (hotspot.h): a dozing processor answers a network too late
bool mayDoze() {
  if (wifiAwake && steadyMode != 0) return false;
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
#include "lift.h"
#include "player.h"
#include "cards.h"
#include "knobs.h"
#include "hotspot.h"
#include "http.h"
#include "link.h"
#include "reader.h"
#include "power.h"
#if BOOPBOX_HEADPHONES
#include "headphones.h"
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
      else if (trackWaiting)
        Serial.printf("play: waiting for %s (%d of %d) to come from the phone%s, card %s\n", tracks[trackIndex].c_str(), trackIndex + 1,
                      (int)tracks.size(), trackPaused ? " (paused)" : "", playingCard[0] ? playingCard : "none");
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
    Serial.printf("wifi: %d network(s) known", netCount);
    for (int i = 0; i < netCount; i++) Serial.printf("%s \"%s\"", i ? "," : ":", nets[i].ssid);
    Serial.println();
    if (wifiHome) Serial.printf("wifi: on the home network \"%s\" as %s (Bluetooth is off meanwhile)\n", WiFi.SSID().c_str(), WiFi.localIP().toString().c_str());
    else if (hotspot) Serial.printf("hotspot:\"%s\" open (Bluetooth is off meanwhile), %d phone(s) on it\n", apName.c_str(), WiFi.softAPgetStationNum());
    else Serial.println("hotspot: closed");
    String offHow = settings.offLookMs ? "a nap with a look every " + String(settings.offLookMs) + " ms: a card or a knob wakes it"
                                       : String(settings.offDeep ? "deep: knob 2 wakes it" : "light: either knob wakes it");
    Serial.printf("power: %s, idle %u s, naps after %u min (a look every %u ms), off after %u min (%s); slept %u times between looks (%u refused)\n",
                  slowNap ? "off (napping slowly)" : napping ? "napping" : "awake", (unsigned)((millis() - lastActiveMs) / 1000), settings.napAfterMin, settings.napLookMs,
                  settings.deepAfterMin, offHow.c_str(), (unsigned)napSleeps,
                  (unsigned)napSleepRefused);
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
  } else if (line == "home") {  // try the home network with no phone: it should get as far as "calling the phone"
    phoneAt.ip = IPAddress(192, 0, 2, 1);
    phoneAt.port = 9;
    strlcpy(phoneAt.key, "serial-test", sizeof phoneAt.key);
    homeBegin();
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
  } else if (line == "off light" || line == "off deep") {
    settings.offDeep = line == "off deep";
    settingsSave();
    Serial.printf("power: off is %s\n", settings.offDeep ? "the deep sleep (least current, only knob 2 wakes the box)" : "the light sleep (either knob wakes the box)");
  } else if (line.startsWith("naplook ")) {
    settings.napLookMs = constrain(line.substring(8).toInt(), 100, 5000);
    settingsSave();
    Serial.printf("power: a napping box looks at the reader every %u ms\n", settings.napLookMs);
  } else if (line.startsWith("offlook ")) {
    long ms = line.substring(8).toInt();
    settings.offLookMs = ms <= 0 ? 0 : constrain(ms, 500, 10000);
    settingsSave();
    if (settings.offLookMs) Serial.printf("power: off is a nap with a look at the reader every %u ms (a card or a knob wakes the box)\n", settings.offLookMs);
    else Serial.println("power: off is really off (only a knob wakes the box)");
  } else if (line == "cards") {
    String answer;
    linkHttpAnswer = &answer;
    cardsList("");
    linkHttpAnswer = nullptr;
    Serial.print(answer);
  } else if (line.startsWith("rule ")) {
    // rule <UID> [stop|pause|keep] [continue|restart]
    String rest = line.substring(5), uid, mode, again;
    rest.trim();
    int space = rest.indexOf(' ');
    uid = space < 0 ? rest : rest.substring(0, space);
    uid.toUpperCase();
    while (space >= 0) {
      int next = rest.indexOf(' ', space + 1);
      String word = rest.substring(space + 1, next < 0 ? rest.length() : next);
      if (liftModeOf(word) >= 0) mode = word;
      else if (againOf(word) >= 0) again = word;
      space = next;
    }
    PlayerGuard g;
    if (!liftSet(uid.c_str(), mode, -1, again)) Serial.println("rule: rule <UID> [stop|pause|keep] [continue|restart]");
    else Serial.println(cardJson(uid.c_str(), false));
  } else if (line.startsWith("nap ") || line.startsWith("deep ")) {
    uint16_t minutes = (uint16_t)line.substring(line.indexOf(' ') + 1).toInt();
    if (line.startsWith("nap")) settings.napAfterMin = minutes;
    else settings.deepAfterMin = minutes;
    settingsSave();
    Serial.printf("power: naps after %u min, off after %u min (0 = never)\n", settings.napAfterMin, settings.deepAfterMin);
  } else if (line.startsWith("say ")) {
    // What a phone would say over Bluetooth, typed here instead; the answers are printed. (No
    // sign-in is asked for: whoever has the serial port can read the secret anyway. "hi" and
    // "auth" themselves go through as they are, to try the sign-in.)
    String said = line.substring(4), c = jsonStr(said, "c"), answer;
    bool wasAuthed = linkAuthed, signingIn = c == "hi" || c == "auth";
    linkHttpAnswer = &answer;
    if (!signingIn) linkAuthed = true;
    linkHandle(said);
    if (!signingIn) linkAuthed = wasAuthed;
    linkHttpAnswer = nullptr;
    Serial.print(answer);
  } else if (line == "quiet") {
    audioChatty = !audioChatty;
    Serial.printf("decoder messages %s\n", audioChatty ? "on" : "off");
  } else if (line == "field pulse" || line == "field steady") {
    fieldPulsed = line == "field pulse";
    Serial.printf("reader: its radio field %s\n", fieldPulsed ? "goes off between looks (the old way)" : "stays on between looks");
  } else if (line == "reader sleep" || line == "reader wake" || line == "reader sleeprestart" || line.startsWith("reader soak")) {
    readerSoakTimes = constrain(line.substring(11).toInt(), 1, 500);
    readerTest = line == "reader sleep" ? RTEST_SLEEP : line == "reader wake" ? RTEST_WAKE : line == "reader sleeprestart" ? RTEST_SLEEP_RESTART : RTEST_SOAK;
  } else if (line == "reader powerdown on" || line == "reader powerdown off") {
    settings.readerSleeps = line.endsWith("on");
    settingsSave();
    Serial.printf("reader: when the box is off it %s\n", settings.readerSleeps ? "is sent to its own power-down" : "only has its radio field off");
  } else if (line.startsWith("wake ")) {
    // wake clock 0|1 | wake poke 0|1|2 | wake pause <ms> | wake patience <ms> | wake show
    wakeWaysEnsure();
    long n = line.substring(line.lastIndexOf(' ') + 1).toInt();
    if (line.startsWith("wake clock ")) wakeWays.clockAlways = n != 0;
    else if (line.startsWith("wake poke ")) wakeWays.poke = constrain(n, 0, 2);
    else if (line.startsWith("wake pause ")) wakeWays.pauseMs = constrain(n, 0, 2000);
    else if (line.startsWith("wake patience ")) wakeWays.patienceMs = constrain(n, 10, 5000);
    Serial.printf("reader: woken with clock-by-hand %d, call %d (0 none, 1 address, 2 command), pause %u ms, patience %u ms; power-down when off: %s\n",
                  wakeWays.clockAlways, wakeWays.poke, wakeWays.pauseMs, wakeWays.patienceMs, settings.readerSleeps ? "yes" : "no");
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
  } else if (line == "radio recal") {
    // The radio's own tuning is worked out once and kept; if it was worked out badly (a sagging
    // supply at that moment, say) the box hears and is heard poorly ever after. This throws the
    // kept tuning away and restarts: the radio is tuned afresh as it comes up.
    linkEnd();
    esp_err_t gone = esp_phy_erase_cal_data_in_nvs();
    Serial.printf("radio: kept tuning thrown away (%s), restarting\n", gone == ESP_OK ? "ok" : esp_err_to_name(gone));
    Serial.flush();
    delay(200);
    ESP.restart();
  } else if (line == "bt off" || line == "bt on") {
    if (line == "bt off") linkEnd();
    else linkBegin();
    Serial.printf("link: Bluetooth %s\n", linkUp ? "on" : "off");
  } else if (line == "steady on" || line == "steady off" || line == "steady auto") {
    steadyMode = line == "steady on" ? 1 : line == "steady off" ? 0 : -1;
    Serial.printf("power: the processor %s\n", steadyMode == 1 ? "always stays awake (even current)" : steadyMode == 0 ? "always dozes between jobs (whines in earphones)"
                                                                                                    : "stays awake while the sound outputs are on");
#if BOOPBOX_HEADPHONES
  } else if (line == "headphones") {
    headphonesLook();
  } else if (line == "headphones forget") {
    headphonesForget();
  } else if (line == "headphones connect") {
    headphonesTries = 0;
    headphonesTry();
  } else if (line == "headphones status") {
    headphonesReport();
  } else if (line.startsWith("headphones ")) {
    uint8_t address[6];
    if (headphoneAddressFrom(line.substring(11), address)) headphonesPick(address, "");
    else Serial.println("headphones: that is not an address (AA:BB:CC:DD:EE:FF)");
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
                   "next | prev | vol <0-33> | hotspot on|off | secret | unpair | nap <min>|now | deep <min>|now | off light|deep | naplook <ms> | offlook <ms> | cards | rule <UID> [stop|pause|keep] [continue|restart] | say <json> | quiet | field pulse|steady | look <ms> | pace <ms> | rfpower <1-63> | reader off|on | bt off|on | amp off|on | steady on|off|auto | outputs hold|auto");
  }
}

// ---------------------------------------------------------------- main

void setup() {
  Serial.begin(115200);
  delay(300);
  Serial.println();
  Serial.printf("BoopBox firmware, stage %d (%s)\n", FIRMWARE_VERSION, wakeReason());
  pinMode(PIN_EARPHONE_SWITCH, INPUT);
  gpio_hold_dis((gpio_num_t)PIN_AMP_ENABLE);  // (held off through a deep sleep: power.h)
  gpio_deep_sleep_hold_dis();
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
  soundsEnsure();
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
#if BOOPBOX_HEADPHONES
  serviceHeadphones();
#endif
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
