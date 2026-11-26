# BoopBox firmware (stage 3)

The sketch in `boopbox/` runs on the ESP32 Audio Kit V2.2 wired as in [the wiring plan](../WIRING.md)
("As built"): one PN532 reader and two turn knobs. What it does, and which file does it:

| | File |
|---|---|
| A card on the reader plays its folder on the SD card, lifting it pauses | `player.h`, `reader.h` |
| Knob 1 = volume, knob 2 = next song / back | `knobs.h` |
| Bluetooth link to the phone app: state, playback, volume, bedtime, sleep timer | `link.h` |
| Hotspot, open only while the phone sends songs; the file server on it | `hotspot.h`, `http.h` |
| A card the box has not got: ask the phone, play from the phone at once, keep the files | `player.h`, `link.h` |
| Pairing: hold the phone (BoopBox app) on the reader | `reader.h` |
| Nap when nothing plays, switch off later | `power.h` |
| What survives a power cut, the clock, bedtime | `settings.h` |

Each file starts with a description of its part; `link.h` lists every message of the phone link,
and `boopbox.ino` every serial command.

## Building

```
arduino-cli compile --fqbn esp32:esp32:esp32:PSRAM=enabled,PartitionScheme=huge_app --upload -p COM5 device/firmware/boopbox
```

esp32 core 4.0.0 and the library ESP32-audioI2S 4.0.1. The program fills 94% of the 3 MB it may
use on the kit's 4 MB flash.

## Things worth knowing

* **Memory decides the design.** The chip has about 175 KB of its own memory free at start. The
  sound output takes 50 KB of it, Bluetooth 82 KB, Wi-Fi about 45 KB. So Bluetooth and Wi-Fi are
  never on together: while the hotspot is open, the phone speaks to the box over Wi-Fi instead
  (`POST /cmd`, same words). Small allocations are sent to the PSRAM as well
  (`heap_caps_malloc_extmem_enable(128)`), which is what leaves 58 KB free with Bluetooth on.
* **The SD card is on the ESP32's SD controller** (one data line), not SPI: card writes went from
  0.67 to about 2.3 MB/s. A card that was once spoken to over SPI stays in SPI mode until its
  power is cut, so after flashing over an older firmware the box says "mounted the slow way"
  until it is unplugged once.
* **Uploads top out near 600 KB/s.** That is the ESP32's Wi-Fi intake (measured with nothing but
  a socket reading and throwing away: 640 KB/s on one connection, 780 KB/s on three), not the
  card and not the web server.
* **The web server library does not read `?path=` on an upload** until the body has arrived:
  uploads carry their path in the address (`PUT /files/cards/<UID>/001.mp3`).
* **The secret.** The box makes 16 random bytes once. A phone gets them when it is held on the
  reader, proves it knows them on every Bluetooth connection (HMAC both ways), and the hotspot's
  password is made from them. `unpair` on the serial port makes a new secret.

## Checked, and not yet

Checked on the kit from a computer (serial port, and Bluetooth LE from Windows): playing, next /
back, pause; the whole phone link including sign-in, live state, bedtime limit, sleep timer; the
box asking for a card it has not got; the swap from Bluetooth to hotspot and back, three times
while playing; nap (the processor really sleeps between looks at the reader) and waking; switching
off and waking by reset.

Not checked yet, because they need a hand or the phone next to the box: turning the knobs,
waking the switched-off box with knob 2, pairing by tap, the phone's side of the link, and
playing from the phone while a card is copied.
