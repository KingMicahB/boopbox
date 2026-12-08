// The card reader (PN532 over I2C, as in bench test 4): which card lies on it, and pairing with
// a phone that is held to it.
//
// Pairing: the BoopBox app answers the reader like a contactless smart card would (Android "host
// card emulation"). The box selects the app by its ID, then hands over its name and its secret:
//   box    00 A4 04 00 07 F0 42 4F 4F 50 42 58 00         select "BOOPBX"
//   phone  "BOOP" 01 .. 90 00
//   box    80 10 00 00 1A <box id, 4 letters> <secret, 16 bytes> <Bluetooth address, 6 bytes>
//   phone  90 00
// From then on the phone can find the box and sign in over Bluetooth. A phone is never taken
// for a card.
#pragma once

const uint8_t PN532_ACK[6] = {0x00, 0x00, 0xFF, 0x00, 0xFF, 0x00};
const uint8_t PN532_NACK[6] = {0x00, 0x00, 0xFF, 0xFF, 0x00, 0x00};
volatile bool simulatedCard = false;  // the "card" serial command put a card on: don't take it off again
uint32_t pairedAtMs = 0;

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
  uint8_t raw[96];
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
  uint8_t frame[80], data[80];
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

// One look for a card. True with its UID if one is there; `smart` = it speaks the smart card
// protocol (ISO-DEP), as a phone does.
bool readCard(uint8_t *uid, uint8_t &uidLen, bool &smart) {
  static const uint8_t findCard[] = {0x4A, 0x01, 0x00};  // one ISO 14443-A card
  uint8_t answer[40];
  int n = readerCommand(findCard, sizeof findCard, answer, sizeof answer, 400);
  // answer: count, target number, SENS_RES (2), SEL_RES, UID length, UID...
  if (n < 6 || answer[0] != 1) return false;
  smart = (answer[4] & 0x20) != 0;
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

// How strong the reader's radio field is: 63 = full (what the reader starts with), less = weaker
// and less current. The other ten values are the reader's own for this kind of card. Asked for
// with "rfpower <n>" on the serial port; the reader task sets it before its next look.
volatile int wantedFieldStrength = -1;

bool readerFieldStrength(uint8_t strength) {
  uint8_t cmd[] = {0x32, 0x0A, 0x59, 0xF4, (uint8_t)(strength & 0x3F), 0x11, 0x4D, 0x85, 0x61, 0x6F, 0x26, 0x62, 0x87};
  uint8_t answer[4];
  return readerCommand(cmd, sizeof cmd, answer, sizeof answer, 200) >= 0;
}

// Sends one smart card command to what lies on the reader. Returns the answer's length (with
// its two status bytes at the end), or -1.
int readerExchange(const uint8_t *apdu, uint8_t n, uint8_t *answer, int maxAnswer) {
  uint8_t cmd[72], back[72];
  if (n + 2 > (int)sizeof cmd) return -1;
  cmd[0] = 0x40;  // InDataExchange
  cmd[1] = 0x01;  // with target 1
  memcpy(cmd + 2, apdu, n);
  int got = readerCommand(cmd, n + 2, back, sizeof back, 1500);
  if (got < 1 || back[0] != 0x00) return -1;  // first byte: the reader's own "it went through"
  int copy = got - 1 < maxAnswer ? got - 1 : maxAnswer;
  memcpy(answer, back + 1, copy);
  return copy;
}

// Something that speaks the smart card protocol is on the reader: if it is the BoopBox app,
// hand it the box's name and secret. True = it was the app (paired or not).
bool pairWithPhone() {
  static const uint8_t select[] = {0x00, 0xA4, 0x04, 0x00, 0x07, 0xF0, 0x42, 0x4F, 0x4F, 0x50, 0x42, 0x58, 0x00};
  uint8_t answer[40];
  int n = readerExchange(select, sizeof select, answer, sizeof answer);
  if (n < 6 || memcmp(answer, "BOOP", 4) != 0 || answer[n - 2] != 0x90 || answer[n - 1] != 0x00) return false;
  if (pairedAtMs && millis() - pairedAtMs < 5000) return true;  // still the phone that was just paired
  settingsEnsureSecret();
  uint8_t pair[5 + 4 + 16 + 6] = {0x80, 0x10, 0x00, 0x00, 4 + 16 + 6};
  memcpy(pair + 5, boxId.c_str(), 4);
  memcpy(pair + 9, settings.secret, 16);
  esp_read_mac(pair + 25, ESP_MAC_BT);
  n = readerExchange(pair, sizeof pair, answer, sizeof answer);
  if (n >= 2 && answer[n - 2] == 0x90 && answer[n - 1] == 0x00) {
    pairedAtMs = millis() | 1;
    settings.paired = true;
    settingsChanged();
    noteActivity();
    Serial.println("pair: a phone was tapped on the box and is paired now");
  } else {
    Serial.println("pair: the phone's app did not take the pairing");
  }
  return true;
}

// The card on the reader changed: `uid` is the new one, "" = none. The player task acts on it.
void cardChanged(const char *uid) {
  strlcpy(wantedCard, uid, sizeof wantedCard);
  if (uid[0]) noteActivity();
}

bool fieldPulsed = false;  // "field pulse" on the serial port: the old way, to hear the difference
volatile bool readerPaused = false;  // "reader off": the reader is left alone (a card that was on stays "on")

// Every look at the reader is heard in wired earphones as a tick (it comes through the power
// wires, not through the air). So a card that rests on the reader is not searched for a dozen
// times a second: it is asked for a few of its bytes now and then, which is one short message.
uint16_t restingGapMs = 400;  // how often ("look <ms>" on the serial port changes it, to listen)
uint16_t readerGapMs = 50;    // the wait before the next look, set by each look

// The card that the last full look found is still selected: does it answer? (A READ of its first
// page, which every sticker and card of the usual kind, "type 2", answers.)
bool cardStillThere() {
  static const uint8_t readFirstPage[] = {0x30, 0x00};
  uint8_t answer[20];
  return readerExchange(readFirstPage, sizeof readFirstPage, answer, sizeof answer) >= 16;
}

// One look at the reader, acting on what changed.
void readerPoll() {
  static uint8_t misses = 0;
  static bool resting = false;      // the card in wantedCard is selected: ask it, don't search
  static bool answersReads = true;  // (false: this card is of a kind that doesn't answer the question)
  static uint8_t askFails = 0;      // questions in a row that the resting card did not answer
  bool askFailed = false;
  readerGapMs = 50;
  if (resting && wantedCard[0] && !simulatedCard && !napping && !fieldPulsed) {
    if (cardStillThere()) {
      misses = 0;
      askFails = 0;
      readerGapMs = restingGapMs;
      return;
    }
    // Gone, or a hiccup: the full look below tells. It starts from a field that was off, because
    // a card left in the middle of a conversation does not answer a search.
    resting = false;
    askFailed = true;
    readerFieldOff();
  }
  uint8_t raw[10], len = 0;
  bool smart = false, phone = false;
  bool present = readCard(raw, len, smart);
  if (present && smart) {
    // A phone (its card number is made up afresh on every tap, starting with 08) is never a card.
    phone = pairWithPhone() || (len == 4 && raw[0] == 0x08);
    if (phone) present = false;
  }
  if (!simulatedCard) {
    if (present) {
      misses = 0;
      char uid[24];
      for (uint8_t i = 0; i < len; i++) snprintf(uid + 2 * i, 3, "%02X", raw[i]);
      if (strcmp(uid, wantedCard) != 0) {
        cardChanged(uid);
        answersReads = true;  // a new card: find out
        askFails = 0;
      } else if (askFailed && ++askFails >= 2) {
        answersReads = false;  // there all along, so it is the question it does not answer: search for it, slowly
      }
      resting = !smart && answersReads;
      if (!napping) readerGapMs = restingGapMs;  // it is there: no hurry to look again
    } else if (wantedCard[0] && ++misses >= 3) {  // three empty looks in a row = really gone
      misses = 0;
      resting = false;
      cardChanged("");
    }
  }
  // The radio field stays on only where that is safe: while waiting for a card with none on
  // (a card that arrives answers a search), and over a resting card that is being asked rather
  // than searched for. Everywhere else it goes off, so the next search starts afresh: after a
  // miss, over a card that does not answer the question, over a phone, and in the nap (seconds
  // between looks) to save power.
  bool keepField = !napping && !fieldPulsed && !phone && (simulatedCard || (present ? resting : !wantedCard[0]));
  if (!keepField) readerFieldOff();
}

// A reader that was cut off in the middle of an answer (the ESP32 restarted) keeps holding the
// data line and answers nothing more. Clocking it by hand lets it finish and let go.
//
// Only when the data line really is held: the clocking ends in a start and a stop with nothing
// between them, and a reader that is in its power-down may take that for a call, begin to wake,
// and hang with the clock line held low (seen 2026-12-08; only cutting its power cured it).
// A clock line that is held low is the reader still waking: it is given time, nothing else helps.

// How the reader is woken, kept through a restart by software so that ways can be tried from
// the serial port without building anew ("wake ..." commands, boopbox.ino).
RTC_NOINIT_ATTR struct WakeWays {
  uint32_t magic;
  uint8_t clockAlways;  // 1 = clock the bus by hand at every start, as the box used to
  uint8_t poke;         // 0 = no wake call, 1 = its address alone, 2 = a whole command (SAMConfiguration), unanswered
  uint16_t pauseMs;     // the wait after the wake call
  uint16_t patienceMs;  // how long the reader may hold the clock line during the wake call
} wakeWays;
const uint32_t WAKE_WAYS_SET = 0x3A4E5357;

void wakeWaysEnsure() {
  if (wakeWays.magic == WAKE_WAYS_SET) return;
  wakeWays.magic = WAKE_WAYS_SET;
  wakeWays.clockAlways = 0;
  wakeWays.poke = 1;
  wakeWays.pauseMs = 20;
  wakeWays.patienceMs = 1000;
}

void readerBusFree() {
  wakeWaysEnsure();
  Wire1.end();
  pinMode(PIN_READER_SDA, INPUT_PULLUP);
  pinMode(PIN_READER_SCL, INPUT_PULLUP);
  delay(2);
  uint32_t start = millis();
  while (!digitalRead(PIN_READER_SCL) && millis() - start < 1500) delay(5);
  if (!wakeWays.clockAlways && digitalRead(PIN_READER_SDA)) {  // nothing is held: nothing to free
    Wire1.begin(PIN_READER_SDA, PIN_READER_SCL, 100000);
    Wire1.setTimeOut(50);
    return;
  }
  pinMode(PIN_READER_SCL, OUTPUT_OPEN_DRAIN);
  digitalWrite(PIN_READER_SCL, HIGH);
  for (int i = 0; i < 18; i++) {
    digitalWrite(PIN_READER_SCL, LOW);
    delayMicroseconds(10);
    digitalWrite(PIN_READER_SCL, HIGH);
    delayMicroseconds(10);
  }
  // a stop: data rises while the clock is high
  pinMode(PIN_READER_SDA, OUTPUT_OPEN_DRAIN);
  digitalWrite(PIN_READER_SDA, LOW);
  delayMicroseconds(10);
  digitalWrite(PIN_READER_SDA, HIGH);
  delayMicroseconds(10);
  Wire1.begin(PIN_READER_SDA, PIN_READER_SCL, 100000);
  Wire1.setTimeOut(50);
}

// Wakes a reader that may be in its power-down: it wakes when it is called by its address, and
// holds the clock line while it comes round. It is given a long time for that (cut short, it
// hangs), and a pause before the first real command.
void readerWake() {
  wakeWaysEnsure();
  if (!wakeWays.poke) return;
  Wire1.setTimeOut(wakeWays.patienceMs);
  if (wakeWays.poke == 2) {
    static const uint8_t samFrame[] = {0x00, 0x00, 0xFF, 0x05, 0xFB, 0xD4, 0x14, 0x01, 0x14, 0x01, 0x02, 0x00};
    readerSend(samFrame, sizeof samFrame);
  } else {
    Wire1.beginTransmission(PN532_I2C_ADDR);
    Wire1.endTransmission();
  }
  delay(wakeWays.pauseMs);
  Wire1.setTimeOut(50);
}

// The reader's own power-down (it wakes when called by its address). True = it said yes.
bool readerPowerDown() {
  static const uint8_t powerDown[] = {0x16, 0x80};
  uint8_t answer[4];
  readerFieldOff();
  return readerCommand(powerDown, sizeof powerDown, answer, sizeof answer, 200) >= 0;
}

// Trying the power-down from the serial port (boopbox.ino): "reader sleep", "reader wake",
// "reader soak <n>" (n times down and up again), "reader sleeprestart" (down, then the box
// restarts, as it does when a knob wakes it from "off").
enum : uint8_t { RTEST_NONE, RTEST_SLEEP, RTEST_WAKE, RTEST_SOAK, RTEST_SLEEP_RESTART };
volatile uint8_t readerTest = RTEST_NONE;
volatile uint16_t readerSoakTimes = 0;
bool readerAsleep = false;  // sent to its power-down by a test: it is left alone until "reader wake"

bool readerTestWake() {
  uint32_t start = millis();
  readerBusFree();
  readerWake();
  bool ok = readerBegin();
  readerAsleep = false;
  readerFound = ok;
  Serial.printf("reader: %s after %u ms (lines: data %d, clock %d)\n", ok ? "awake and answering" : "NO ANSWER after its power-down",
                (unsigned)(millis() - start), digitalRead(PIN_READER_SDA), digitalRead(PIN_READER_SCL));
  return ok;
}

void readerRunTest() {
  uint8_t test = readerTest;
  readerTest = RTEST_NONE;
  if (test == RTEST_SLEEP || test == RTEST_SLEEP_RESTART) {
    bool ok = readerPowerDown();
    readerAsleep = true;
    Serial.printf("reader: power-down %s\n", ok ? "taken" : "NOT taken");
    if (test == RTEST_SLEEP_RESTART) {
      Serial.println("reader: restarting the box with the reader asleep");
      Serial.flush();
      delay(300);
      ESP.restart();
    }
  } else if (test == RTEST_WAKE) {
    readerTestWake();
  } else if (test == RTEST_SOAK) {
    int good = 0, times = readerSoakTimes;
    for (int i = 0; i < times; i++) {
      if (!readerPowerDown()) {
        Serial.printf("reader: soak %d: the power-down was not taken\n", i + 1);
        break;
      }
      vTaskDelay(pdMS_TO_TICKS(300));
      if (!readerTestWake()) break;
      good++;
      vTaskDelay(pdMS_TO_TICKS(150));
    }
    Serial.printf("reader: soak done, %d of %d came back\n", good, times);
  }
}

void readerTask(void *) {
  readerBusFree();
  readerWake();
  bool complained = false;
  // The box went off with the reader in its power-down (the mark is in the flash): does it come back?
  bool cameFromSleep = prefs.getBool("rdSlept", false);
  for (;;) {
    if (readerTest != RTEST_NONE) readerRunTest();
    if (readerAsleep) {
      vTaskDelay(pdMS_TO_TICKS(100));
      continue;
    }
    if (!readerFound) {
      readerFound = readerBegin();
      if (cameFromSleep) {
        cameFromSleep = false;
        prefs.putBool("rdSlept", false);
        if (readerFound) {
          Serial.println("reader: back from its power-down");
        } else {
          // It did not: never again, until someone says otherwise ("reader powerdown on").
          settings.readerSleeps = false;
          prefs.putBool("rdSleeps", false);
          Serial.println("reader: DID NOT COME BACK from its power-down. It will not be sent there again; cut the box's power once (battery and USB) to bring it back.");
        }
      }
      if (!readerFound) {
        if (!complained) {
          Serial.printf("reader: NO ANSWER (its lines read data %d, clock %d; check its wires and switches; trying again every 5 s)\n",
                        digitalRead(PIN_READER_SDA), digitalRead(PIN_READER_SCL));
        }
        complained = true;
        vTaskDelay(pdMS_TO_TICKS(5000));
        readerBusFree();
        continue;
      }
      if (complained) Serial.println("reader: answering again");
      complained = false;
    }
    if (deepSleepWanted) {
      // The box is switching off: the reader's radio field goes off. Its own power-down (far
      // less current) only if settings.readerSleeps says so: on 2026-12-08 the reader came out
      // of it hung once, holding the clock line low, and only cutting its power brought it back,
      // which a box on a battery with no switch never does. (Its reset pin is not wired: no pin
      // left for it.) A mark in the flash lets the next start see whether it came back.
      if (settings.readerSleeps && readerFound) {
        prefs.putBool("rdSlept", true);
        readerPowerDown();
      } else {
        readerFieldOff();
      }
      readerParked = true;
      vTaskSuspend(nullptr);
    }
    if (wantedFieldStrength >= 0) {
      int strength = wantedFieldStrength;
      wantedFieldStrength = -1;
      Serial.printf("reader: radio field strength %d of 63%s\n", strength, readerFieldStrength(strength) ? "" : " (the reader refused)");
    }
    if (readerPaused) {  // "reader off" on the serial port: no looks, no radio field (to hear what it adds to the sound)
      static bool fieldIsOff = false;
      if (!fieldIsOff) readerFieldOff();
      fieldIsOff = true;
      vTaskDelay(pdMS_TO_TICKS(200));
      if (!readerPaused) fieldIsOff = false;
      continue;
    }
    if (radioChanging) {  // Bluetooth and Wi-Fi are changing places: a look now would get no answer
      vTaskDelay(pdMS_TO_TICKS(40));
      continue;
    }
    readerPoll();
    if (napping) napBetweenLooks();  // low power: sleep until the next look (see power.h)
    else vTaskDelay(pdMS_TO_TICKS(readerGapMs));
  }
}
