// BoopBox device test 5 (no expander): two knobs wired straight to the kit, turning only.
//
// Knob 1 (volume):          CLK -> IO22, DT -> IO5,  + -> 3V3, GND -> GND, SW not connected
// Knob 2 (back / forward):  CLK -> IO19, DT -> IO36 (wire soldered to KEY1), + -> 3V3, GND -> GND,
//                           SW not connected
// IO19 and IO36 are also the kit's KEY3 and KEY1. Don't press those buttons during the test.
// Serial Monitor at 115200.
//
// PASS: each click prints "Knob 1: +1 (total 1)" or "-1", same for knob 2, and nothing prints
//       while the knobs are still. A knob that counts the wrong way has CLK and DT swapped.
// FAIL: "both low at rest" -> check + goes to 3V3 and GND to GND.

const int PINS[2][2] = {{22, 5}, {19, 36}};  // {CLK, DT} per knob

struct Knob {
  uint8_t state;
  int8_t travel;
  int32_t total;
};
Knob knobs[2];

uint8_t readState(int i) {
  return (digitalRead(PINS[i][0]) << 1) | digitalRead(PINS[i][1]);
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println();
  Serial.println("BoopBox test 5: two knobs, no expander");
  for (int i = 0; i < 2; i++) {
    pinMode(PINS[i][0], INPUT);  // the KY-040 board has its own pull-ups (IO36 has none inside)
    pinMode(PINS[i][1], INPUT);
    knobs[i].state = readState(i);
    Serial.printf("Knob %d at rest: CLK=%d DT=%d %s\n", i + 1, knobs[i].state >> 1, knobs[i].state & 1,
                  knobs[i].state == 3 ? "(both high, as it should)"
                  : knobs[i].state == 0 ? "-> both low: check + goes to 3V3 and GND to GND"
                                        : "(between clicks? turn it to the next click)");
  }
  Serial.println("Turn the knobs...");
}

void loop() {
  // Which way one quarter-step went, indexed by (previous state << 2) | new state.
  static const int8_t QUARTER[16] = {0, -1, 1, 0, 1, 0, 0, -1, -1, 0, 0, 1, 0, 1, -1, 0};
  for (int i = 0; i < 2; i++) {
    Knob &k = knobs[i];
    uint8_t s = readState(i);
    if (s == k.state) continue;
    k.travel += QUARTER[(k.state << 2) | s];
    k.state = s;
    if (s == 3) {  // both contacts open: resting in a click position
      int step = k.travel >= 2 ? 1 : k.travel <= -2 ? -1 : 0;
      k.travel = 0;
      if (step) {
        k.total += step;
        Serial.printf("Knob %d: %+d (total %ld)\n", i + 1, step, (long)k.total);
      }
    }
  }
  delayMicroseconds(500);
}
