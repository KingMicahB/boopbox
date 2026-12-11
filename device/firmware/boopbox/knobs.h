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

// How touchy a knob is, set from the app (settings.h): `per` clicks make one step, and with a
// "burst" time, clicks that follow one another faster than that count as one click, in the
// direction of the first. So a quick flick is one song however far the hand went, and a small
// child who spins the knob does not race through the whole card.
//
// Or (`quick`) a quick turn is something of its own, and only a slow turn steps: two clicks faster
// than the burst time are a "flick". The first click of a flick has been acted on as a slow one by
// then (nobody knows yet that another follows), so the steps it gave are handed back to be undone.
struct KnobUse {
  int32_t seen = 0;          // the clicks that have been dealt with
  int32_t carry = 0;         // clicks counted towards the next step
  uint32_t lastClickMs = 0;  // when the last click came (0 = none yet)
  int run = 0;               // clicks in the quick turn that is going on
  int given = 0;             // steps given out during it
  bool flicked = false;      // it has been told as a flick: the rest of it is nothing
};
struct KnobDid {
  int steps = 0;  // slow steps to take
  int flick = 0;  // a flick this way (1 / -1)
  int undo = 0;   // steps given earlier that belonged to the flick: to be taken back
};

// The clicks that have come in on a knob since the last look, as what to do about them.
KnobDid knobRead(KnobUse &use, int32_t turns, int per, uint32_t burstMs, bool quick) {
  KnobDid did;
  int32_t clicks = turns - use.seen;
  if (!clicks) return did;
  use.seen = turns;
  uint32_t now = millis() | 1;
  bool running = use.lastClickMs && now - use.lastClickMs < burstMs;  // still the same quick turn
  bool stale = use.lastClickMs && now - use.lastClickMs > 1500;       // half-counted clicks from a while ago
  use.lastClickMs = now;
  int way = clicks > 0 ? 1 : -1;
  if (!running) {
    use.run = use.given = 0;
    use.flicked = false;
  }
  if (burstMs && !quick) {
    if (running) return did;
    clicks = way;
  }
  if (burstMs && quick) {
    use.run += abs(clicks);
    if (use.flicked) return did;
    if (use.run >= 2) {
      use.flicked = true;
      did.flick = way;
      did.undo = use.given;
      use.given = use.carry = 0;
      return did;
    }
  }
  if (stale || (use.carry > 0) != (clicks > 0)) use.carry = 0;  // a new start, or the other way now
  use.carry += clicks;
  did.steps = use.carry / per;
  use.carry -= did.steps * per;
  use.given += did.steps;
  return did;
}

const int KNOB_SCRUB_SEC = 10;  // a slow click of the song knob, when a quick turn is the next song

// Acts on the clicks. Called by the player task (which has the stack for starting a song) about
// thirty times a second.
void serviceKnobs() {
  static KnobUse volumeUse, songUse;
  if (volumeTurns != volumeUse.seen || songTurns != songUse.seen) noteActivity();
  KnobDid v = knobRead(volumeUse, volumeTurns, settings.knobVolPer, settings.knobVolBurstMs, settings.knobVolQuick);
  if (v.steps || v.undo) {
    setVolume(settings.volume + v.steps - v.undo);
    Serial.printf("volume %d of 33 (limit %d)\n", settings.volume, volumeLimit());
  }
  if (v.flick) {
    Serial.println(v.flick > 0 ? "knob: quick turn up, play" : "knob: quick turn down, pause");
    if (v.flick > 0) playerResume();
    else playerPause();
  }
  KnobDid s = knobRead(songUse, songTurns, settings.knobSongPer, settings.knobSongBurstMs, settings.knobSongQuick);
  if (s.flick) s.steps = s.flick;  // (what a slow click moved within the song does not matter any more)
  if (s.steps && settings.knobSongQuick && settings.knobSongBurstMs && !s.flick) {
    Serial.printf("knob: %d s %s in the song\n", abs(s.steps) * KNOB_SCRUB_SEC, s.steps > 0 ? "on" : "back");
    playerSeekBy(s.steps * KNOB_SCRUB_SEC);
  } else if (s.steps) {
    // One song per look, however many steps came in.
    Serial.println(s.steps > 0 ? "knob: next song" : "knob: back");
    playerSkip(s.steps > 0 ? 1 : -1);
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
