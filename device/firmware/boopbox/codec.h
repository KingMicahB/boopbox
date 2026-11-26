// The ES8388 sound chip and the amplifier's switch (same start-up values as the bench tests).
#pragma once

bool codecWrite(uint8_t reg, uint8_t value) {
  Wire.beginTransmission(ES8388_ADDR);
  Wire.write(reg);
  Wire.write(value);
  return Wire.endTransmission() == 0;
}

uint8_t codecLoudness = 18;  // the volume last set, 0..33

// The chip's quietest step is still sound (45 dB down), so volume 0 is its mute instead.
bool codecVolume(uint8_t v) {
  if (v > 33) v = 33;
  codecLoudness = v;
  bool ok = true;
  for (uint8_t reg = 0x2E; reg <= 0x31; reg++) ok &= codecWrite(reg, v);
  ok &= codecWrite(0x19, v == 0 ? 0x04 : 0x00);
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
  ok &= codecWrite(0x19, volume == 0 ? 0x04 : 0x00);
  return ok;
}

// The outputs (earphone socket and amplifier) are switched off while nothing plays. Left on,
// wired earphones let every small disturbance on the board through as ticking and hiss.
bool outputsOn = true;
bool outputsHeld = false;  // "outputs hold" on the serial port: left on when nothing plays, to listen for noise

// Earphones are in the socket (its switch pulls the pin low; servicePlayer keeps this up to
// date). The loudspeaker's amplifier is off then, and Bluetooth goes easy (link.h).
bool earphones = false;

void ampSet() {
  digitalWrite(PIN_AMP_ENABLE, outputsOn && !earphones ? HIGH : LOW);
}

void soundOutputs(bool on) {
  if (on == outputsOn) return;
  outputsOn = on;
  // Switching on is done gently, or earphones crack: the stages come on while the sound is
  // muted and turned right down, get a moment to settle, and only then is the sound let through.
  // (Off means the output stages only: the converters behind them stay powered, because
  // powering those up is the loudest crack of all.)
  if (on) {
    codecWrite(0x19, 0x04);
    for (uint8_t reg = 0x2E; reg <= 0x31; reg++) codecWrite(reg, 0);
    codecWrite(0x04, 0x3C);  // output stages on
    delay(40);
    for (uint8_t reg = 0x2E; reg <= 0x31; reg++) codecWrite(reg, codecLoudness);
    codecWrite(0x19, codecLoudness == 0 ? 0x04 : 0x00);  // heard (unless the volume is at 0)
    ampSet();
  } else {
    digitalWrite(PIN_AMP_ENABLE, LOW);
    codecWrite(0x19, 0x04);  // mute first, so switching off makes no click
    codecWrite(0x04, 0x00);  // output stages off, converters left on
  }
}

// Amplifier and sound chip off (for the low power modes) and back on.
void soundPower(bool on) {
  outputsOn = on;
  if (on) {
    codecBegin(settings.volume);
    ampSet();
  } else {
    digitalWrite(PIN_AMP_ENABLE, LOW);
    codecWrite(0x19, 0x04);  // mute the outputs
    codecWrite(0x04, 0xC0);  // output stages off
    codecWrite(0x02, 0xFF);  // the chip's own low power state
  }
}
