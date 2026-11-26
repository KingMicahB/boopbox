// The ES8388 sound chip and the amplifier's switch (same start-up values as the bench tests).
#pragma once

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

// The outputs (earphone socket and amplifier) are switched off while nothing plays. Left on,
// wired earphones let every small disturbance on the board through as ticking and hiss.
bool outputsOn = true;

void soundOutputs(bool on) {
  if (on == outputsOn) return;
  outputsOn = on;
  if (on) {
    codecWrite(0x04, 0x3C);  // output stages on
    codecWrite(0x19, 0x00);  // and heard
    digitalWrite(PIN_AMP_ENABLE, HIGH);
  } else {
    digitalWrite(PIN_AMP_ENABLE, LOW);
    codecWrite(0x19, 0x04);  // mute first, so switching off makes no click
    codecWrite(0x04, 0xC0);  // output stages off
  }
}

// Amplifier and sound chip off (for the low power modes) and back on.
void soundPower(bool on) {
  outputsOn = on;
  if (on) {
    codecBegin(settings.volume);
    digitalWrite(PIN_AMP_ENABLE, HIGH);
  } else {
    digitalWrite(PIN_AMP_ENABLE, LOW);
    codecWrite(0x19, 0x04);  // mute the outputs
    codecWrite(0x04, 0xC0);  // output stages off
    codecWrite(0x02, 0xFF);  // the chip's own low power state
  }
}
