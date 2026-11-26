// Saving power when nothing is going on.
//
//   Awake    everything on.
//   Napping  after settings.napAfterMin minutes with nothing playing: Bluetooth, Wi-Fi, the sound
//            chip and the amplifier are off and the processor sleeps between looks at the card
//            reader (twice a second). Putting a card on, turning a knob or typing on the serial
//            port wakes it; what was paused is still there.
//   Off      after settings.deepAfterMin minutes: deep sleep, the reader powered down too. Only
//            a turn of knob 2 wakes it (its pin is the one knob pin the sleeping chip can watch),
//            and waking is a fresh start.
#pragma once

const uint32_t NAP_LOOK_MS = 500;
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
  esp_sleep_enable_timer_wakeup((uint64_t)NAP_LOOK_MS * 1000);
  uart_set_wakeup_threshold(UART_NUM_0, 3);
  esp_sleep_enable_uart_wakeup(UART_NUM_0);
  Serial.flush();
  esp_err_t slept = esp_light_sleep_start();
  for (int i = 0; i < 2; i++)
    for (int j = 0; j < 2; j++) gpio_wakeup_disable((gpio_num_t)KNOB_PINS[i][j]);
  if (slept != ESP_OK) {  // something still has the radio on: just wait instead
    napSleepRefused++;
    vTaskDelay(pdMS_TO_TICKS(NAP_LOOK_MS));
    return;
  }
  napSleeps++;
  esp_sleep_wakeup_cause_t cause = esp_sleep_get_wakeup_cause();
  if (cause == ESP_SLEEP_WAKEUP_GPIO || cause == ESP_SLEEP_WAKEUP_UART) wakeWanted = true;
}

void enterDeepSleep() {
  Serial.println("power: switching off. Turn knob 2 to wake the box.");
  if (settingsDirtyMs) settingsSave();
  playerStop();
  linkEnd();
  hotspotClose();
  soundPower(false);
  deepSleepWanted = true;  // the reader task powers the reader down
  wakeWanted = true;       // (out of its nap first)
  uint32_t start = millis();
  while (!readerParked && millis() - start < 2500) delay(10);
  if (cardFast) SD_MMC.end();
  else SD.end();
  // Knob 2's second pin (IO36) is the one pin of the knobs that deep sleep can watch. (The nap's
  // own wake-ups are cleared first: its half-second timer would wake the box straight away.)
  esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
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
  if (settings.deepAfterMin && idleMs > settings.deepAfterMin * 60000UL) enterDeepSleep();
}

const char *wakeReason() {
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
