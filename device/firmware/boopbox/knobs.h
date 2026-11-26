// The two turn knobs (KY-040, straight on the kit's pins): knob 1 is the volume, knob 2 goes to
// the next song (clockwise) or the one before.
#pragma once

struct Knob {
  uint8_t state;
  int8_t travel;
};
Knob knobs[2];
// Counted up by the knob task, used up by the controls task.
volatile int32_t volumeTurns = 0, songTurns = 0;

uint8_t knobState(int i) {
  return (digitalRead(KNOB_PINS[i][0]) << 1) | digitalRead(KNOB_PINS[i][1]);
}

// Reads the knobs a thousand times a second, whatever else is busy: a slower look misses clicks.
void knobTask(void *) {
  // Which way one quarter-step went, indexed by (previous state << 2) | new state.
  static const int8_t QUARTER[16] = {0, -1, 1, 0, 1, 0, 0, -1, -1, 0, 0, 1, 0, 1, -1, 0};
  for (;;) {
    for (int i = 0; i < 2; i++) {
      Knob &k = knobs[i];
      uint8_t s = knobState(i);
      if (s == k.state) continue;
      k.travel += QUARTER[(k.state << 2) | s];
      k.state = s;
      if (s == 3) {  // both contacts open: the knob is resting in a click position
        int direction = k.travel >= 2 ? 1 : k.travel <= -2 ? -1 : 0;
        k.travel = 0;
        if (direction && i == 0) volumeTurns = volumeTurns + direction;
        if (direction && i == 1) songTurns = songTurns + direction;
      }
    }
    vTaskDelay(1);
  }
}

// Acts on the clicks. Called by the player task (which has the stack for starting a song) about
// thirty times a second.
void serviceKnobs() {
  static int32_t volumeSeen = 0, songSeen = 0;
  int32_t v = volumeTurns, s = songTurns;
  if (v != volumeSeen) {
    noteActivity();
    setVolume(settings.volume + (int)(v - volumeSeen));
    volumeSeen = v;
    Serial.printf("volume %d of 33 (limit %d)\n", settings.volume, volumeLimit());
  }
  if (s != songSeen) {
    noteActivity();
    // One song per look, however many clicks came in: a spin of the knob is one "next".
    int direction = s > songSeen ? 1 : -1;
    songSeen = s;
    Serial.println(direction > 0 ? "knob: next song" : "knob: back");
    playerSkip(direction);
  }
}

void startKnobs() {
  for (int i = 0; i < 2; i++) {
    pinMode(KNOB_PINS[i][0], INPUT);  // the KY-040 boards have their own pull-ups
    pinMode(KNOB_PINS[i][1], INPUT);
    knobs[i].state = knobState(i);
    knobs[i].travel = 0;
  }
  xTaskCreatePinnedToCore(knobTask, "knobs", 1792, nullptr, 3, &knobTaskHandle, 1);
}
