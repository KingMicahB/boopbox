// Bluetooth headphones (or a Bluetooth loudspeaker): the box sends them what it plays, and their
// buttons steer the box.
//
// Memory. Headphones speak the older half of Bluetooth ("classic"). Keeping that half alive costs
// about 17 KB of the chip's own memory from the moment the box starts, used or not, and what is
// thrown away at start cannot be taken back while the box runs. So the box keeps it only if
// headphones have been asked for (the saved setting "hpOn", read by btClassicInUse() below before
// anything else starts). Asking for headphones the first time therefore restarts the box once,
// and so does forgetting them.
//
// How the sound gets there. Nothing changes in how the box plays: the sound library decodes the
// song and feeds the sound chip at exactly the right pace, as always. On the way it lets this
// file look at every block of sound (audio_process_i2s). While headphones are playing, the block
// is copied here, brought to the 44,100 samples a second that Bluetooth's encoder wants (the
// songs are mostly at 48,000), turned down to the box's volume, and put in a waiting line; the
// block itself is then silenced, so the wired output and the loudspeaker say nothing. Bluetooth
// takes from the waiting line when it wants more (headphoneWants). The sound chip keeps setting
// the pace.
//
// Wi-Fi. Bluetooth is off while the hotspot is open (hotspot.h), so headphones fall silent for as
// long as a card is being fetched from the phone, and are found again afterwards.
//
// The phone, over the link (link.h), "do" being one of:
//   {"c":"hp","do":"state"}                        -> {"e":"hp",...} (below)
//   {"c":"hp","do":"look"}                         look round for 10 s; each find comes as
//                                                  {"e":"hp","found":1,"addr":"AA:..","name":".."}
//                                                  (first time: the box restarts, see Memory)
//   {"c":"hp","do":"pick","addr":"AA:..","name":".."}   these are the box's headphones from now on
//   {"c":"hp","do":"connect"}                      try them now
//   {"c":"hp","do":"forget"}                       no headphones any more (restarts the box)
// The box says, whenever it changes:
//   {"e":"hp","kept":1,"chosen":1,"addr":"AA:..","name":"WH-1000XM4","conn":1,"play":1,"looking":0}
//   {"e":"hp","restart":1}                         the box is about to restart; ask again after
//
// On the serial port: headphones (look round) | headphones AA:BB:CC:DD:EE:FF (pick and connect) |
// headphones connect | headphones forget | headphones status
#pragma once

#include <atomic>
#include <nvs.h>
#include <esp_gap_bt_api.h>
#include <esp_a2dp_api.h>
#include <esp_a2dp_legacy_api.h>
#include <esp_avrc_api.h>

bool headphonesKept = false;                // the classic half of Bluetooth is alive in this run
bool headphonesChosen = false;              // the box has headphones of its own
uint8_t headphonesAddress[6] = {0};
char headphonesName[40] = "";
bool headphonesStarted = false;             // the headphone part of Bluetooth is up
volatile bool headphonesConnecting = false;
volatile bool headphonesConnected = false;
volatile bool headphonesPlaying = false;    // the sound goes to them
volatile bool headphonesLooking = false;
volatile bool headphonesChanged = true;     // tell the phone (from the loop)
volatile int headphonesKey = -1;            // a button on the headphones, for the loop to act on
volatile bool headphonesNameNew = false;    // their name has just been learnt: save it (from the loop)
uint32_t headphonesRestartMs = 0;           // restart the box at this time (0 = no)
uint32_t headphonesTryMs = 0;               // when to try connecting next (0 = not waiting to)
uint8_t headphonesTries = 0;
bool headphonesLoaded = false;

// Asked by the system once, before anything else starts: keep the classic half of Bluetooth?
// (The answer cannot be changed later in the same run.)
extern "C" bool btClassicInUse(void) {
  nvs_handle_t saved;
  uint8_t on = 0;
  if (nvs_open("boopbox", NVS_READONLY, &saved) == ESP_OK) {
    nvs_get_u8(saved, "hpOn", &on);
    nvs_close(saved);
  }
  headphonesKept = on != 0;
  return headphonesKept;
}

String headphoneAddressText(const uint8_t *a) {
  char text[18];
  snprintf(text, sizeof text, "%02X:%02X:%02X:%02X:%02X:%02X", a[0], a[1], a[2], a[3], a[4], a[5]);
  return text;
}

bool headphoneAddressFrom(const String &text, uint8_t *a) {
  unsigned int part[6];
  if (sscanf(text.c_str(), "%x:%x:%x:%x:%x:%x", &part[0], &part[1], &part[2], &part[3], &part[4], &part[5]) != 6) return false;
  for (int i = 0; i < 6; i++) a[i] = (uint8_t)part[i];
  return true;
}

void headphonesSave() {
  prefs.putBool("hpOn", headphonesChosen || headphonesKept);
  if (headphonesChosen) {
    prefs.putBytes("hpAddr", headphonesAddress, 6);
    prefs.putString("hpName", headphonesName);
  } else {
    prefs.remove("hpAddr");
    prefs.remove("hpName");
  }
}

// ---------------------------------------------------------------- the waiting line

// Sound waiting for Bluetooth: pairs of left and right, 44,100 pairs a second. One side writes
// (the player), one side reads (Bluetooth), so two counters are all the care it needs.
const uint32_t HEADPHONE_LINE = 65536;     // pairs (a power of two): a second and a half
const uint32_t HEADPHONE_CUSHION = 13230;  // what should be waiting: 0.3 s. The player delivers in bursts
int16_t *headphoneLine = nullptr;          // in the PSRAM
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
  beepMix(block, words);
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

// What was heard while looking round, on its way to the phone (the loop sends it).
struct HeadphoneFound {
  uint8_t address[6];
  char name[40];
};
QueueHandle_t headphoneFinds = nullptr;

// Looking round, and pairing. (Headphones have no keys or screen: whatever they ask is agreed
// to, and an old pair that wants a PIN gets the one they all use.) Runs in Bluetooth's own task:
// it only takes notes, the loop acts on them.
void headphoneNearby(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t *param) {
  if (event == ESP_BT_GAP_DISC_STATE_CHANGED_EVT) {
    headphonesLooking = param->disc_st_chg.state == ESP_BT_GAP_DISCOVERY_STARTED;
    headphonesChanged = true;
    Serial.printf("headphones: %s\n", headphonesLooking ? "looking round (10 s)..." : "done looking");
  } else if (event == ESP_BT_GAP_DISC_RES_EVT) {
    HeadphoneFound found = {};
    uint32_t kind = 0;
    for (int i = 0; i < param->disc_res.num_prop; i++) {
      esp_bt_gap_dev_prop_t *p = &param->disc_res.prop[i];
      uint8_t *text = nullptr;
      uint8_t len = 0;
      if (p->type == ESP_BT_GAP_DEV_PROP_COD) {
        kind = *(uint32_t *)p->val;
      } else if (p->type == ESP_BT_GAP_DEV_PROP_BDNAME) {
        text = (uint8_t *)p->val;
        len = (uint8_t)min(p->len, (int)sizeof found.name - 1);
      } else if (p->type == ESP_BT_GAP_DEV_PROP_EIR && !found.name[0]) {
        text = esp_bt_gap_resolve_eir_data((uint8_t *)p->val, ESP_BT_EIR_TYPE_CMPL_LOCAL_NAME, &len);
        if (!text) text = esp_bt_gap_resolve_eir_data((uint8_t *)p->val, ESP_BT_EIR_TYPE_SHORT_LOCAL_NAME, &len);
        if (len > sizeof found.name - 1) len = sizeof found.name - 1;
      }
      if (text && len) {
        memcpy(found.name, text, len);
        found.name[len] = 0;
      }
    }
    bool sound = esp_bt_gap_get_cod_major_dev(kind) == ESP_BT_COD_MAJOR_DEV_AV;
    Serial.printf("headphones: heard %s  %s%s\n", headphoneAddressText(param->disc_res.bda).c_str(), found.name[0] ? found.name : "(no name given)",
                  sound ? "  <- plays sound" : "");
    if (sound && headphoneFinds) {  // (the phone is only told about things that play sound)
      memcpy(found.address, param->disc_res.bda, 6);
      xQueueSend(headphoneFinds, &found, 0);
    }
  } else if (event == ESP_BT_GAP_CFM_REQ_EVT) {
    esp_bt_gap_ssp_confirm_reply(param->cfm_req.bda, true);
  } else if (event == ESP_BT_GAP_PIN_REQ_EVT) {
    esp_bt_pin_code_t pin = {'0', '0', '0', '0'};
    esp_bt_gap_pin_reply(param->pin_req.bda, true, 4, pin);
  } else if (event == ESP_BT_GAP_AUTH_CMPL_EVT) {
    bool ok = param->auth_cmpl.stat == ESP_BT_STATUS_SUCCESS;
    Serial.printf("headphones: pairing with \"%s\" %s\n", (const char *)param->auth_cmpl.device_name, ok ? "done" : "FAILED");
    // The box's own headphones, picked without a name (from the serial port, or they gave none
    // while looking): they say it now.
    if (ok && headphonesChosen && !headphonesName[0] && param->auth_cmpl.device_name[0] && memcmp(param->auth_cmpl.bda, headphonesAddress, 6) == 0) {
      strlcpy(headphonesName, (const char *)param->auth_cmpl.device_name, sizeof headphonesName);
      headphonesNameNew = true;
    }
  }
}

// The connection, and the sound over it. (Also in Bluetooth's own task.)
void headphoneNews(esp_a2d_cb_event_t event, esp_a2d_cb_param_t *param) {
  if (event == ESP_A2D_CONNECTION_STATE_EVT) {
    esp_a2d_connection_state_t state = param->conn_stat.state;
    if (state == ESP_A2D_CONNECTION_STATE_CONNECTING) {
      headphonesConnecting = true;
    } else if (state == ESP_A2D_CONNECTION_STATE_CONNECTED) {
      headphonesConnecting = false;
      // Only the box's own headphones are played to; anything else that connects is let go again.
      if (headphonesChosen && memcmp(headphonesAddress, param->conn_stat.remote_bda, 6) != 0) {
        esp_a2d_source_disconnect(param->conn_stat.remote_bda);
        return;
      }
      headphonesConnected = true;
      Serial.printf("headphones: connected to %s\n", headphoneAddressText(param->conn_stat.remote_bda).c_str());
      printHeap("with headphones connected");
      esp_a2d_media_ctrl(ESP_A2D_MEDIA_CTRL_CHECK_SRC_RDY);  // "ready to send?"; the answer comes below
    } else if (state == ESP_A2D_CONNECTION_STATE_DISCONNECTED) {
      bool was = headphonesConnected;
      headphonesConnecting = false;
      headphonesConnected = false;
      headphonesPlaying = false;
      if (was) Serial.printf("headphones: %s\n", param->conn_stat.disc_rsn == ESP_A2D_DISC_RSN_NORMAL ? "disconnected" : "lost (out of reach, or switched off)");
    }
    headphonesChanged = true;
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
        headphonesChanged = true;
      }
    }
  } else if (event == ESP_A2D_AUDIO_STATE_EVT) {
    if (param->audio_stat.state == ESP_A2D_AUDIO_STATE_SUSPEND && headphonesPlaying) {
      headphonesPlaying = false;
      headphonesChanged = true;
      Serial.println("headphones: they stopped taking the sound");
    }
  }
}

// A button on the headphones. Noted when it is let go; the loop acts on it.
void headphoneButton(esp_avrc_tg_cb_event_t event, esp_avrc_tg_cb_param_t *param) {
  if (event == ESP_AVRC_TG_PASSTHROUGH_CMD_EVT && param->psth_cmd.key_state == ESP_AVRC_PT_CMD_STATE_RELEASED) {
    headphonesKey = param->psth_cmd.key_code;
  }
}

// ---------------------------------------------------------------- start, look, connect

// The sound part of Bluetooth says whether it is up. (Not what this file remembers: Bluetooth is
// switched off and on again by the nap and by the hotspot, and what survives that is its business.)
bool headphonePartUp() {
  esp_a2d_profile_status_t now = {};
  return esp_a2d_get_profile_status(&now) == ESP_OK && now.a2d_src_inited;
}

// Takes the headphone part of Bluetooth down in good order. Called (from link.h) just before
// Bluetooth is switched off for the nap or the hotspot: left standing, it would still call itself
// "up" afterwards while nothing in it worked any more.
void headphonesStop() {
  headphonesPlaying = false;
  if (!headphonePartUp()) return;
  if (headphonesConnected) {
    esp_a2d_source_disconnect(headphonesAddress);
    for (int i = 0; i < 80 && headphonesConnected; i++) delay(10);
  }
  esp_a2d_source_deinit();
  for (int i = 0; i < 80 && headphonePartUp(); i++) delay(10);
  esp_avrc_tg_deinit();
  esp_avrc_ct_deinit();
  delay(60);
  headphonesStarted = false;
  headphonesConnected = false;
  headphonesConnecting = false;
  headphonesLooking = false;
  headphonesChanged = true;
}

bool headphonesStart() {
  if (headphonesStarted && (!linkUp || !headphonePartUp())) {
    headphonesStarted = false;
    headphonesConnected = false;
    headphonesConnecting = false;
    headphonesPlaying = false;
    headphonesLooking = false;
    headphonesChanged = true;
  }
  if (headphonesStarted) return true;
  if (!headphonesKept || !linkUp) return false;
  static uint32_t triedMs = 0;  // (if it will not start, not again at once: this is called from the loop)
  if (triedMs && millis() - triedMs < 10000) return false;
  triedMs = millis() | 1;
  if (!headphoneLine) headphoneLine = (int16_t *)ps_malloc(HEADPHONE_LINE * 2 * sizeof(int16_t));
  if (!headphoneFinds) headphoneFinds = xQueueCreate(8, sizeof(HeadphoneFound));
  if (!headphoneLine || !headphoneFinds) return false;
  esp_bt_io_cap_t noKeysNoScreen = ESP_BT_IO_CAP_NONE;
  esp_bt_gap_register_callback(headphoneNearby);
  esp_bt_gap_set_security_param(ESP_BT_SP_IOCAP_MODE, &noKeysNoScreen, sizeof noKeysNoScreen);
  esp_bt_gap_set_device_name(apName.c_str());
  // Anything still standing from before Bluetooth was last off (headphonesStop() should have
  // seen to it) is a shell that no longer works: down with it first, then a fresh start.
  bool wasUp = headphonePartUp();
  if (wasUp) headphonesStop();
  // The headphones' own buttons (these have to come before the sound part): play/pause, next,
  // back and stop are taken; their volume buttons they keep to themselves.
  esp_avrc_ct_init();
  esp_avrc_tg_init();
  esp_avrc_tg_register_callback(headphoneButton);
  esp_avrc_psth_bit_mask_t buttons = {};
  for (esp_avrc_pt_cmd_t key : {ESP_AVRC_PT_CMD_PLAY, ESP_AVRC_PT_CMD_PAUSE, ESP_AVRC_PT_CMD_STOP, ESP_AVRC_PT_CMD_FORWARD, ESP_AVRC_PT_CMD_BACKWARD}) {
    esp_avrc_psth_bit_mask_operation(ESP_AVRC_BIT_MASK_OP_SET, &buttons, key);
  }
  esp_avrc_tg_set_psth_cmd_filter(ESP_AVRC_PSTH_FILTER_SUPPORTED_CMD, &buttons);
  esp_a2d_register_callback(headphoneNews);
  esp_a2d_source_register_data_callback(headphoneWants);
  esp_a2d_source_init();
  for (int i = 0; i < 60 && !headphonePartUp(); i++) delay(10);  // (it comes up a moment after being asked)
  // Headphones that know the box may come back by themselves; nobody needs to find the box.
  esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_NON_DISCOVERABLE);
  headphonesStarted = headphonePartUp();
  Serial.printf("headphones: that half of Bluetooth %s\n", headphonesStarted ? (wasUp ? "is up (started afresh)" : "is up") : "did NOT start (trying again in 10 s)");
  if (!headphonesStarted) return false;
  triedMs = 0;
  printHeap("with the headphone half of Bluetooth");
  headphonesTries = 0;
  headphonesTryMs = (millis() + 1500) | 1;
  return true;
}

// The first time headphones are wanted the box has to start afresh, keeping that half of Bluetooth.
// True = that is what is about to happen.
bool headphonesNeedRestart() {
  if (headphonesKept) return false;
  prefs.putBool("hpOn", true);
  headphonesRestartMs = (millis() + 800) | 1;
  Serial.println("headphones: restarting the box to make room for them (once)");
  return true;
}

void headphonesLook() {
  if (headphonesNeedRestart() || !headphonesStart()) return;
  esp_bt_gap_start_discovery(ESP_BT_INQ_MODE_GENERAL_INQUIRY, 8, 0);  // 8 x 1.28 s
}

void headphonesTry() {
  if (!headphonesChosen || !headphonesStart() || headphonesConnected || headphonesConnecting) return;
  if (headphonesLooking) esp_bt_gap_cancel_discovery();
  headphonesConnecting = true;
  esp_a2d_source_connect(headphonesAddress);
}

void headphonesPick(const uint8_t *address, const String &name) {
  if (headphonesConnected && memcmp(address, headphonesAddress, 6) != 0) esp_a2d_source_disconnect(headphonesAddress);
  memcpy(headphonesAddress, address, 6);
  strlcpy(headphonesName, name.c_str(), sizeof headphonesName);
  headphonesChosen = true;
  headphonesSave();
  headphonesChanged = true;
  Serial.printf("headphones: the box's are now %s \"%s\"\n", headphoneAddressText(address).c_str(), headphonesName);
  if (headphonesNeedRestart()) return;
  headphonesTries = 0;
  headphonesTry();
}

void headphonesForget() {
  if (headphonesConnected) esp_a2d_source_disconnect(headphonesAddress);
  headphonesPlaying = false;
  headphonesChosen = false;
  headphonesName[0] = 0;
  bool wasKept = headphonesKept;
  headphonesKept = false;  // (for what is saved: not kept at the next start)
  headphonesSave();
  headphonesKept = wasKept;
  headphonesChanged = true;
  Serial.println("headphones: forgotten");
  if (wasKept) headphonesRestartMs = (millis() + 1500) | 1;  // and the memory comes back with a fresh start
}

String headphonesStateJson() {
  return String("{\"e\":\"hp\",\"kept\":") + (headphonesKept ? 1 : 0) + ",\"chosen\":" + (headphonesChosen ? 1 : 0) + ",\"addr\":\"" +
         (headphonesChosen ? headphoneAddressText(headphonesAddress) : String("")) + "\",\"name\":\"" + jsonEscape(headphonesName) + "\",\"conn\":" +
         (headphonesConnected ? 1 : 0) + ",\"play\":" + (headphonesPlaying ? 1 : 0) + ",\"looking\":" + (headphonesLooking ? 1 : 0) + "}";
}

// What the phone says about headphones (called from link.h).
void headphonesCommand(const String &m) {
  String what = jsonStr(m, "do");
  if (what == "look") {
    if (headphonesKept) {
      headphonesLook();
      linkReply(m, true, "");
    } else {
      linkSend("{\"e\":\"hp\",\"restart\":1}");
      headphonesNeedRestart();
    }
  } else if (what == "pick") {
    uint8_t address[6];
    if (!headphoneAddressFrom(jsonStr(m, "addr"), address)) return linkReply(m, false, "not an address");
    if (!headphonesKept) linkSend("{\"e\":\"hp\",\"restart\":1}");
    headphonesPick(address, jsonStr(m, "name"));
    linkReply(m, true, "");
  } else if (what == "connect") {
    headphonesTries = 0;
    headphonesTry();
    linkReply(m, true, "");
  } else if (what == "forget") {
    if (headphonesKept) linkSend("{\"e\":\"hp\",\"restart\":1}");
    headphonesForget();
    linkReply(m, true, "");
  } else if (what != "state") {
    return linkReply(m, false, "unknown command");
  }
  headphonesChanged = true;
}

// From the loop: everything that the notes taken in Bluetooth's task call for.
void serviceHeadphones() {
  if (!headphonesLoaded) {
    headphonesLoaded = true;
    headphonesChosen = prefs.getBytes("hpAddr", headphonesAddress, 6) == 6;
    if (headphonesChosen && prefs.isKey("hpName")) prefs.getString("hpName", headphonesName, sizeof headphonesName);
    if (headphonesKept) {
      Serial.printf("headphones: %s\n", !headphonesChosen ? "none chosen yet" : headphonesName[0] ? headphonesName : headphoneAddressText(headphonesAddress).c_str());
    }
  }
  if (headphonesNameNew) {
    headphonesNameNew = false;
    headphonesSave();
    headphonesChanged = true;
  }
  if (headphonesRestartMs && (int32_t)(millis() - headphonesRestartMs) >= 0) {
    settingsSave();
    Serial.println("headphones: restarting");
    delay(100);
    ESP.restart();
  }
  if (!headphonesKept) return;
  if (!linkUp) {  // Bluetooth is off (nap, hotspot): everything of this went with it
    if (headphonesStarted || headphonesConnected) {
      headphonesStarted = false;
      headphonesConnected = false;
      headphonesConnecting = false;
      headphonesPlaying = false;
      headphonesLooking = false;
      headphonesChanged = true;
    }
    return;
  }
  if (!headphonesStarted) headphonesStart();

  // A button on the headphones. They say "play" or "pause" by their own idea of what is going
  // on, which may be wrong, so either one flips between the two.
  int key = headphonesKey;
  if (key >= 0) {
    headphonesKey = -1;
    noteActivity();
    if (key == ESP_AVRC_PT_CMD_PLAY || key == ESP_AVRC_PT_CMD_PAUSE) {
      if (trackLoaded && trackPaused) playerResume();
      else if (trackLoaded) playerPause();
    } else if (key == ESP_AVRC_PT_CMD_STOP) {
      playerPause();
    } else if (key == ESP_AVRC_PT_CMD_FORWARD || key == ESP_AVRC_PT_CMD_BACKWARD) {
      playerSkip(key == ESP_AVRC_PT_CMD_FORWARD ? 1 : -1);
    }
  }

  // The box's own headphones are looked for by themselves: a few times soon after Bluetooth comes
  // up, then once a minute, and at once when a card is put on. (Each try takes the radio for a
  // few seconds, so not more often than that.)
  static bool cardWasOn = false;
  bool cardOn = cardOnReader[0] != 0;
  if (cardOn && !cardWasOn && !headphonesConnected) headphonesTryMs = millis() | 1;
  cardWasOn = cardOn;
  if (headphonesConnected) {
    headphonesTries = 0;
    headphonesTryMs = 0;
  } else if (headphonesChosen && headphonesStarted && !headphonesConnecting && !headphonesLooking) {
    if (!headphonesTryMs) headphonesTryMs = (millis() + (headphonesTries < 4 ? 20000 : 60000)) | 1;
    if ((int32_t)(millis() - headphonesTryMs) >= 0) {
      headphonesTryMs = 0;
      if (headphonesTries < 250) headphonesTries++;
      headphonesTry();
    }
  }

  // To the phone: what was found, and how things stand.
  HeadphoneFound found;
  while (headphoneFinds && linkReady() && xQueueReceive(headphoneFinds, &found, 0) == pdTRUE) {
    linkSend(String("{\"e\":\"hp\",\"found\":1,\"addr\":\"") + headphoneAddressText(found.address) + "\",\"name\":\"" + jsonEscape(found.name) + "\"}");
  }
  if (headphonesChanged && linkReady()) {
    headphonesChanged = false;
    linkSend(headphonesStateJson());
  }
}

// For the serial port.
void headphonesReport() {
  Serial.printf("headphones: %s; the box's: %s%s%s\n", headphonesKept ? (headphonesStarted ? "Bluetooth for them is up" : "Bluetooth for them is not up")
                                                                      : "not in use (no memory kept for them)",
                headphonesChosen ? headphonesName : "none", headphonesChosen ? " " : "", headphonesChosen ? headphoneAddressText(headphonesAddress).c_str() : "");
  if (!headphonesConnected) return;
  uint32_t waiting = headphoneIn.load() - headphoneOut.load();
  Serial.printf("headphones: %s; waiting sound %u ms (lowest %u, highest %u), ran dry %u times, overflowed %u\n",
                headphonesPlaying ? "playing through them" : "connected, not playing", (unsigned)(waiting * 1000 / 44100),
                (unsigned)(headphoneLowest == 0xFFFFFFFF ? 0 : headphoneLowest * 1000 / 44100), (unsigned)(headphoneHighest * 1000 / 44100),
                (unsigned)headphoneRanDry, (unsigned)headphoneOverflowed);
  headphoneLowest = 0xFFFFFFFF;  // (lowest and highest: since the last time this was asked)
  headphoneHighest = 0;
}
