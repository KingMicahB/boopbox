// Bluetooth headphones (or a Bluetooth loudspeaker): the box sends them what it plays.
//
// Built in only with BOOPBOX_HEADPHONES 1 (boopbox.ino), because it keeps the older half of
// Bluetooth ("classic", the one headphones speak) alive, which costs about 17 KB of the chip's
// own memory all the time.
//
// How the sound gets there. Nothing changes in how the box plays: the sound library decodes the
// song and feeds the sound chip at exactly the right pace, as always. On the way it lets this
// file look at every block of sound (audio_process_i2s). While headphones are playing, the block
// is copied here, brought to the 44,100 samples a second that Bluetooth's encoder wants (the
// songs are mostly at 48,000), turned down to the box's volume, and put in a waiting line; the
// block itself is then silenced, so the wired output and the loudspeaker say nothing. Bluetooth
// takes from the waiting line when it wants more (headphoneWants). The sound chip keeps setting
// the pace, and since it and Bluetooth run off the same clock, the line neither fills nor empties.
//
// On the serial port:
//   headphones                    start that half of Bluetooth and list what can be heard
//                                 (put the headphones in pairing mode first)
//   headphones AA:BB:CC:DD:EE:FF  connect to that one and play through it
//   headphones off                let go of them
#pragma once

#include <atomic>
#include <esp_gap_bt_api.h>
#include <esp_a2dp_api.h>
#include <esp_a2dp_legacy_api.h>
#include <esp_avrc_api.h>

bool headphonesStarted = false;                 // that half of Bluetooth is up
volatile bool headphonesConnected = false;      // headphones are connected
volatile bool headphonesPlaying = false;        // and the sound goes to them
uint8_t headphonesAddress[6] = {0};
esp_a2d_conn_hdl_t headphonesHandle = 0;

// ---------------------------------------------------------------- the waiting line

// Sound waiting for Bluetooth: pairs of left and right, 44,100 pairs a second. One side writes
// (the player), one side reads (Bluetooth), so two counters are all the care it needs.
const uint32_t HEADPHONE_LINE = 65536;   // pairs (a power of two): a second and a half
const uint32_t HEADPHONE_CUSHION = 13230;  // what should be waiting: 0.3 s. The player delivers in bursts
int16_t *headphoneLine = nullptr;        // in the PSRAM
std::atomic<uint32_t> headphoneIn{0}, headphoneOut{0};
volatile bool headphoneLineReady = false;  // the cushion has filled: start handing it out
// For "status": how the line is doing.
volatile uint32_t headphoneLowest = 0xFFFFFFFF, headphoneHighest = 0, headphoneRanDry = 0, headphoneOverflowed = 0;

// Bluetooth asks for `len` bytes of sound. (-1 = "throw away what you have".)
int32_t headphoneWants(uint8_t *buf, int32_t len) {
  if (len < 0) {
    headphoneOut.store(headphoneIn.load());
    headphoneLineReady = false;
    return 0;
  }
  if (!buf || len == 0) return 0;
  uint32_t in = headphoneIn.load(std::memory_order_acquire), out = headphoneOut.load(std::memory_order_relaxed);
  uint32_t waiting = in - out, wanted = (uint32_t)len / 4;
  // Not handing out the first little bit as it arrives: the player delivers in bursts, and a line
  // that starts empty would run dry between them (heard as the sound cutting in and out).
  if (!headphoneLineReady && waiting >= HEADPHONE_CUSHION) headphoneLineReady = true;
  uint32_t give = headphoneLineReady ? min(waiting, wanted) : 0;
  if (headphoneLineReady) {
    if (waiting < headphoneLowest) headphoneLowest = waiting;
    if (waiting > headphoneHighest) headphoneHighest = waiting;
  }
  int16_t *to = (int16_t *)buf;
  for (uint32_t i = 0; i < give; i++) {
    uint32_t at = ((out + i) & (HEADPHONE_LINE - 1)) * 2;
    to[2 * i] = headphoneLine[at];
    to[2 * i + 1] = headphoneLine[at + 1];
  }
  if (give < wanted) {
    memset(to + 2 * give, 0, (wanted - give) * 4);  // nothing more: silence
    if (headphoneLineReady) {  // ran dry (paused, between songs, or the cushion was too thin): fill up again first
      headphoneLineReady = false;
      headphoneRanDry = headphoneRanDry + 1;
    }
  }
  headphoneOut.store(out + give, std::memory_order_release);
  return len;
}

// The sound library shows every block here on its way to the sound chip: `words` numbers, left
// and right in turn, each a sample in the upper half of a 32-bit number.
void audio_process_i2s(int32_t *block, int16_t words, bool *) {
  if (!headphonesPlaying || !headphoneLine) return;
  static uint32_t place = 0;  // where the next outgoing sample lies between the last incoming pair and this one, in 65536ths
  static int16_t lastL = 0, lastR = 0;
  uint32_t rate = audio.getSampleRate();
  if (rate < 8000 || rate > 96000) rate = 44100;
  uint32_t step = (uint32_t)(((uint64_t)rate << 16) / 44100);  // incoming pairs per outgoing pair
  // The box's volume, 0..33, as loudness: a square curve, the way the ear hears it.
  uint32_t v = settings.volume > 33 ? 33 : settings.volume;
  int32_t gain = (int32_t)(v * v * 32768 / (33 * 33));
  uint32_t in = headphoneIn.load(std::memory_order_relaxed), out = headphoneOut.load(std::memory_order_acquire);
  // The sound chip's pace and Bluetooth's are only nearly the same. So the line is steered: more
  // waiting than the cushion and the sound is made a hair faster (fewer samples go in), less and
  // it is made a hair slower. Half a percent at the very most, which nobody hears.
  if (headphoneLineReady) {
    int32_t over = (int32_t)(in - out) - (int32_t)HEADPHONE_CUSHION;
    over = constrain(over, -(int32_t)HEADPHONE_CUSHION, (int32_t)HEADPHONE_CUSHION);
    step = (uint32_t)((int64_t)step + (int64_t)step * over / ((int64_t)HEADPHONE_CUSHION * 200));
  }
  for (int i = 0; i + 1 < words; i += 2) {
    int16_t l = (int16_t)(block[i] >> 16), r = (int16_t)(block[i + 1] >> 16);
    while (place < 65536) {
      if (in - out >= HEADPHONE_LINE - 1) {
        headphoneOverflowed = headphoneOverflowed + 1;  // full: this bit of sound is dropped
      } else {
        int32_t mixL = lastL + (int32_t)(((int64_t)(l - lastL) * place) >> 16);
        int32_t mixR = lastR + (int32_t)(((int64_t)(r - lastR) * place) >> 16);
        uint32_t at = (in & (HEADPHONE_LINE - 1)) * 2;
        headphoneLine[at] = (int16_t)((mixL * gain) >> 15);
        headphoneLine[at + 1] = (int16_t)((mixR * gain) >> 15);
        in++;
      }
      place += step;
    }
    place -= 65536;
    lastL = l;
    lastR = r;
    block[i] = 0;  // and nothing for the wired output
    block[i + 1] = 0;
  }
  headphoneIn.store(in, std::memory_order_release);
}

// ---------------------------------------------------------------- what Bluetooth reports

String headphoneAddressText(const uint8_t *a) {
  char text[18];
  snprintf(text, sizeof text, "%02X:%02X:%02X:%02X:%02X:%02X", a[0], a[1], a[2], a[3], a[4], a[5]);
  return text;
}

// Looking round, and pairing. (Headphones have no keys or screen: whatever they ask is agreed
// to, and an old pair that wants a PIN gets the one they all use.)
void headphoneNearby(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t *param) {
  if (event == ESP_BT_GAP_DISC_STATE_CHANGED_EVT) {
    bool started = param->disc_st_chg.state == ESP_BT_GAP_DISCOVERY_STARTED;
    Serial.printf("headphones: %s\n", started ? "looking round (10 s)..." : "done looking");
    if (!started) printHeap("after looking");
  } else if (event == ESP_BT_GAP_DISC_RES_EVT) {
    char name[64] = "";
    uint32_t kind = 0;
    for (int i = 0; i < param->disc_res.num_prop; i++) {
      esp_bt_gap_dev_prop_t *p = &param->disc_res.prop[i];
      uint8_t *text = nullptr;
      uint8_t len = 0;
      if (p->type == ESP_BT_GAP_DEV_PROP_COD) {
        kind = *(uint32_t *)p->val;
      } else if (p->type == ESP_BT_GAP_DEV_PROP_BDNAME) {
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
    bool sound = esp_bt_gap_get_cod_major_dev(kind) == ESP_BT_COD_MAJOR_DEV_AV;
    Serial.printf("headphones: heard %s  %s%s\n", headphoneAddressText(param->disc_res.bda).c_str(), name[0] ? name : "(no name given)",
                  sound ? "  <- plays sound" : "");
  } else if (event == ESP_BT_GAP_CFM_REQ_EVT) {
    esp_bt_gap_ssp_confirm_reply(param->cfm_req.bda, true);
  } else if (event == ESP_BT_GAP_PIN_REQ_EVT) {
    esp_bt_pin_code_t pin = {'0', '0', '0', '0'};
    esp_bt_gap_pin_reply(param->pin_req.bda, true, 4, pin);
  } else if (event == ESP_BT_GAP_AUTH_CMPL_EVT) {
    Serial.printf("headphones: pairing with \"%s\" %s\n", (const char *)param->auth_cmpl.device_name,
                  param->auth_cmpl.stat == ESP_BT_STATUS_SUCCESS ? "done" : "FAILED");
  }
}

// The connection, and the sound over it.
void headphoneNews(esp_a2d_cb_event_t event, esp_a2d_cb_param_t *param) {
  if (event == ESP_A2D_CONNECTION_STATE_EVT) {
    esp_a2d_connection_state_t state = param->conn_stat.state;
    if (state == ESP_A2D_CONNECTION_STATE_CONNECTED) {
      headphonesHandle = param->conn_stat.conn_hdl;
      memcpy(headphonesAddress, param->conn_stat.remote_bda, 6);
      headphonesConnected = true;
      Serial.printf("headphones: connected to %s\n", headphoneAddressText(headphonesAddress).c_str());
      printHeap("with headphones connected");
      esp_a2d_media_ctrl(ESP_A2D_MEDIA_CTRL_CHECK_SRC_RDY);  // "ready to send?"; the answer comes below
    } else if (state == ESP_A2D_CONNECTION_STATE_DISCONNECTED) {
      bool was = headphonesConnected;
      headphonesConnected = false;
      headphonesPlaying = false;
      Serial.printf("headphones: %s\n", was ? (param->conn_stat.disc_rsn == ESP_A2D_DISC_RSN_NORMAL ? "disconnected" : "lost (out of reach, or switched off)")
                                             : "could not connect (are they in pairing mode, or switched on?)");
    }
  } else if (event == ESP_A2D_MEDIA_CTRL_ACK_EVT) {
    bool ok = param->media_ctrl_stat.status == ESP_A2D_MEDIA_CTRL_ACK_SUCCESS;
    if (param->media_ctrl_stat.cmd == ESP_A2D_MEDIA_CTRL_CHECK_SRC_RDY && ok) {
      esp_a2d_media_ctrl(ESP_A2D_MEDIA_CTRL_START);
    } else if (param->media_ctrl_stat.cmd == ESP_A2D_MEDIA_CTRL_START) {
      Serial.printf("headphones: %s\n", ok ? "the sound goes to them now" : "they would not take the sound");
      if (ok) {
        headphoneOut.store(headphoneIn.load());
        headphoneLineReady = false;
        headphonesPlaying = true;
        printHeap("with sound going to headphones");
      }
    }
  } else if (event == ESP_A2D_AUDIO_STATE_EVT) {
    if (param->audio_stat.state == ESP_A2D_AUDIO_STATE_SUSPEND && headphonesPlaying) {
      headphonesPlaying = false;
      Serial.println("headphones: they stopped taking the sound");
    }
  }
}

// ---------------------------------------------------------------- start, connect, let go

bool headphonesStart() {
  // Bluetooth is switched off and on again by the nap and by the hotspot, and comes back
  // without this part: ask it, don't trust what was true before.
  esp_a2d_profile_status_t now = {};
  if (headphonesStarted && (!linkUp || esp_a2d_get_profile_status(&now) != ESP_OK || !now.a2d_src_inited)) {
    headphonesStarted = false;
    headphonesConnected = false;
    headphonesPlaying = false;
  }
  if (headphonesStarted) return true;
  if (!linkUp) {
    Serial.println("headphones: Bluetooth is off (the hotspot is open, or the box naps)");
    return false;
  }
  if (!headphoneLine) headphoneLine = (int16_t *)ps_malloc(HEADPHONE_LINE * 2 * sizeof(int16_t));
  if (!headphoneLine) return false;
  printHeap("before the headphone half of Bluetooth");
  esp_bt_io_cap_t noKeysNoScreen = ESP_BT_IO_CAP_NONE;
  int e = esp_bt_gap_register_callback(headphoneNearby);
  e |= esp_bt_gap_set_security_param(ESP_BT_SP_IOCAP_MODE, &noKeysNoScreen, sizeof noKeysNoScreen);
  e |= esp_bt_gap_set_device_name(apName.c_str());
  e |= esp_avrc_ct_init();  // (the headphones' own buttons; has to come before the sound part)
  e |= esp_a2d_register_callback(headphoneNews);
  e |= esp_a2d_source_register_data_callback(headphoneWants);
  e |= esp_a2d_source_init();
  // Headphones that know the box may come back by themselves; nobody needs to find the box.
  e |= esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
  delay(300);
  headphonesStarted = e == 0;
  Serial.printf("headphones: that half of Bluetooth %s\n", headphonesStarted ? "is up" : "did NOT start");
  printHeap("with it up");
  return headphonesStarted;
}

void headphonesLook() {
  if (!headphonesStart()) return;
  esp_bt_gap_start_discovery(ESP_BT_INQ_MODE_GENERAL_INQUIRY, 8, 0);  // 8 x 1.28 s
}

void headphonesConnect(const String &address) {
  uint8_t a[6];
  unsigned int part[6];
  if (sscanf(address.c_str(), "%x:%x:%x:%x:%x:%x", &part[0], &part[1], &part[2], &part[3], &part[4], &part[5]) != 6) {
    Serial.println("headphones: that is not an address (AA:BB:CC:DD:EE:FF)");
    return;
  }
  for (int i = 0; i < 6; i++) a[i] = (uint8_t)part[i];
  if (!headphonesStart()) return;
  esp_bt_gap_cancel_discovery();
  Serial.printf("headphones: connecting to %s...\n", headphoneAddressText(a).c_str());
  esp_a2d_source_connect(a);
}

void headphonesOff() {
  headphonesPlaying = false;
  if (headphonesConnected) esp_a2d_source_disconnect(headphonesAddress);
}

// For "status".
void headphonesReport() {
  if (!headphonesConnected) {
    Serial.printf("headphones: %s\n", headphonesStarted ? "none connected" : "that half of Bluetooth is not started");
    return;
  }
  uint32_t waiting = headphoneIn.load() - headphoneOut.load();
  Serial.printf("headphones: %s, %s; waiting sound %u ms (lowest %u, highest %u), ran dry %u times, overflowed %u\n",
                headphoneAddressText(headphonesAddress).c_str(), headphonesPlaying ? "playing through them" : "connected, not playing",
                (unsigned)(waiting * 1000 / 44100), (unsigned)(headphoneLowest == 0xFFFFFFFF ? 0 : headphoneLowest * 1000 / 44100),
                (unsigned)(headphoneHighest * 1000 / 44100), (unsigned)headphoneRanDry, (unsigned)headphoneOverflowed);
  headphoneLowest = 0xFFFFFFFF;  // (lowest and highest: since the last time this was asked)
  headphoneHighest = 0;
}
