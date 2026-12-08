// Saving power when nothing is going on. The box runs from a battery and has no switch, so this
// is all the switching off there is.
//
//   Awake    everything on.
//   Napping  after settings.napAfterMin minutes (1) with nothing playing: Bluetooth, Wi-Fi, the
//            sound chip and the amplifier are off and the processor sleeps between looks at the
//            card reader (every settings.napLookMs, twice a second). Putting a card on, turning a
//            knob or typing on the serial port wakes it, and a card starts playing at once; what
//            was paused is still there. The phone can't reach a napping box.
//   Off      after settings.deepAfterMin minutes (5). As the box is set up, "off" is the same
//            nap with rarer looks (every settings.offLookMs, 2 seconds; "offlook <ms>" on the
//            serial port, "offLook" from the phone): a card still wakes the box, within that
//            time, and so does a knob. The reader stays powered whatever the chip does and draws
//            far more than the sleeping chip, so the rare looks cost next to nothing more.
//            With offLookMs 0 the box is really off: cards are not noticed any more, only a
//            knob wakes it, and waking is a fresh start (a card that continues has its place on
//            the SD card, lift.h). Two ways of being really off:
//              - light sleep (the usual one): the chip keeps its memory and its pins, and a turn
//                of either knob wakes it. The chip itself draws about 1 mA so.
//              - deep sleep (settings.offDeep, "off deep" on the serial port, "offDeep":1 from
//                the phone): the chip draws next to nothing, but only knob 2 wakes it. Its second
//                pin (IO36) is the one knob pin the chip can watch in deep sleep; the other
//                three (IO5, IO19, IO22) are not on that part of the chip.
//            Either way the rest of the board (regulator, sound chip, reader and SD card in
//            their own sleep) goes on drawing what it draws: measure at the battery.
//
// Why the looks: the reader (PN532) has no way of noticing a card without switching its radio
// field on and asking, so a card can only wake the box if the box keeps asking.
#pragma once

bool slowNap = false;  // "off" as a nap with rarer looks (settings.offLookMs)

RTC_NOINIT_ATTR uint32_t wokenByKnob;  // survives the restart that follows waking from "off"
const uint32_t WOKEN_BY_KNOB = 0xB00BB0C5;
volatile uint32_t lastActiveMs = 0;
volatile bool wakeWanted = false;        // something happened during a nap: the main loop wakes the rest up
volatile bool deepSleepWanted = false;   // the reader task powers the reader down and parks itself
volatile bool readerParked = false;
bool napSoundOn = true;
uint32_t napSleeps = 0, napSleepRefused = 0;  // how often the processor really slept between looks, for "status"

// Anything that counts as "in use" calls this. Cheap: it is called a thousand times a second
// while a song plays.
void noteActivity() {
  lastActiveMs = millis();
  if (napping) wakeWanted = true;
}

// The sound comes back at once (a card that wakes the box starts playing straight away); the
// rest follows from the main loop.
void napWakeSound() {
  if (napSoundOn) return;
  soundPower(true);
  napSoundOn = true;
}

void enterNap() {
  Serial.println("power: nothing is going on, napping (a card or a knob wakes the box)");
  if (settingsDirtyMs) settingsSave();
  linkEnd();
  hotspotClose();
  soundPower(false);
  napSoundOn = false;
  wakeWanted = false;
  napping = true;
}

void exitNap() {
  napping = false;
  slowNap = false;
  wakeWanted = false;
  napWakeSound();
  linkBegin();
  lastActiveMs = millis();
  Serial.println("power: awake");
}

// Called by the reader task after each look while napping: sleeps until the next look, or until
// a knob moves or something arrives on the serial port.
void napBetweenLooks() {
  if (wakeWanted) {
    vTaskDelay(pdMS_TO_TICKS(50));
    return;
  }
  for (int i = 0; i < 2; i++)
    for (int j = 0; j < 2; j++) {
      gpio_num_t pin = (gpio_num_t)KNOB_PINS[i][j];
      gpio_wakeup_enable(pin, digitalRead(pin) ? GPIO_INTR_LOW_LEVEL : GPIO_INTR_HIGH_LEVEL);
    }
  esp_sleep_enable_gpio_wakeup();
  uint32_t lookMs = slowNap && settings.offLookMs ? constrain(settings.offLookMs, 500, 10000) : constrain(settings.napLookMs, 100, 5000);
  esp_sleep_enable_timer_wakeup((uint64_t)lookMs * 1000);
  uart_set_wakeup_threshold(UART_NUM_0, 3);
  esp_sleep_enable_uart_wakeup(UART_NUM_0);
  Serial.flush();
  esp_err_t slept = esp_light_sleep_start();
  for (int i = 0; i < 2; i++)
    for (int j = 0; j < 2; j++) gpio_wakeup_disable((gpio_num_t)KNOB_PINS[i][j]);
  if (slept != ESP_OK) {  // something still has the radio on: just wait instead
    napSleepRefused++;
    vTaskDelay(pdMS_TO_TICKS(lookMs));
    return;
  }
  napSleeps++;
  esp_sleep_wakeup_cause_t cause = esp_sleep_get_wakeup_cause();
  if (cause == ESP_SLEEP_WAKEUP_GPIO || cause == ESP_SLEEP_WAKEUP_UART) wakeWanted = true;
}

void enterDeepSleep() {
  Serial.printf("power: switching off. Turn %s to wake the box.\n", settings.offDeep ? "knob 2" : "a knob");
  if (settingsDirtyMs) settingsSave();
  playerStop();  // (a card that continues gets its place written to the SD card here)
  linkEnd();
  hotspotClose();
  soundPower(false);
  deepSleepWanted = true;  // the reader task powers the reader down
  wakeWanted = true;       // (out of its nap first)
  uint32_t start = millis();
  while (!readerParked && millis() - start < 2500) delay(10);
  if (cardFast) SD_MMC.end();
  else SD.end();
  // (The nap's own wake-ups are cleared first: its timer would wake the box straight away.)
  esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
  if (!settings.offDeep) {
    // Light sleep until any of the four knob pins changes, then a fresh start.
    if (knobTaskHandle) vTaskSuspend(knobTaskHandle);
    for (int i = 0; i < 2; i++)
      for (int j = 0; j < 2; j++) {
        gpio_num_t pin = (gpio_num_t)KNOB_PINS[i][j];
        gpio_wakeup_enable(pin, digitalRead(pin) ? GPIO_INTR_LOW_LEVEL : GPIO_INTR_HIGH_LEVEL);
      }
    esp_sleep_enable_gpio_wakeup();
    Serial.flush();
    if (esp_light_sleep_start() == ESP_OK) {
      wokenByKnob = WOKEN_BY_KNOB;
      ESP.restart();
    }
    // Refused (something still had a radio on): the deep sleep below it is, then.
    Serial.println("power: the light sleep was refused, sleeping deeply instead (knob 2 wakes the box)");
    for (int i = 0; i < 2; i++)
      for (int j = 0; j < 2; j++) gpio_wakeup_disable((gpio_num_t)KNOB_PINS[i][j]);
    esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
  }
  // Knob 2's second pin (IO36) is the one pin of the knobs that deep sleep can watch. The
  // amplifier's switch is held off through it: a sleeping chip lets go of its pins otherwise.
  gpio_hold_en((gpio_num_t)PIN_AMP_ENABLE);
  gpio_deep_sleep_hold_en();
  esp_sleep_enable_ext0_wakeup((gpio_num_t)KNOB_PINS[1][1], digitalRead(KNOB_PINS[1][1]) ? 0 : 1);
  Serial.flush();
  esp_deep_sleep_start();
}

// Call from the loop.
void servicePower() {
  static uint32_t lastMs = 0;
  if (napping && wakeWanted) exitNap();
  if (millis() - lastMs < 1000) return;
  lastMs = millis();
  bool busy = (trackLoaded && !trackPaused) || hotspot || incoming.active;
  if (busy) lastActiveMs = millis();
  uint32_t idleMs = millis() - lastActiveMs;
  if (!napping && settings.napAfterMin && idleMs > settings.napAfterMin * 60000UL) enterNap();
  if (settings.deepAfterMin && idleMs > settings.deepAfterMin * 60000UL) {
    if (!settings.offLookMs) enterDeepSleep();
    else if (!slowNap) {
      if (!napping) enterNap();
      slowNap = true;
      Serial.printf("power: off, as a nap with a look every %u ms (a card or a knob wakes the box)\n", settings.offLookMs);
    }
  }
}

const char *wakeReason() {
  // (Read once, at start-up: the mark is used up.)
  bool knob = esp_reset_reason() == ESP_RST_SW && wokenByKnob == WOKEN_BY_KNOB;
  wokenByKnob = 0;
  if (knob) return "woken by a knob";
  switch (esp_sleep_get_wakeup_cause()) {
    case ESP_SLEEP_WAKEUP_EXT0: return "woken by knob 2";
    case ESP_SLEEP_WAKEUP_TIMER: return "woken by its timer";
    default: break;
  }
  switch (esp_reset_reason()) {
    case ESP_RST_POWERON: return "power switched on";
    case ESP_RST_SW: return "restarted by software";
    case ESP_RST_BROWNOUT: return "BROWN-OUT: the supply voltage dipped";
    case ESP_RST_PANIC: return "CRASH";
    case ESP_RST_INT_WDT:
    case ESP_RST_TASK_WDT:
    case ESP_RST_WDT: return "WATCHDOG: something hung";
    default: return "reset";
  }
}
