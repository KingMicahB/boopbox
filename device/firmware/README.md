# BoopBox firmware (stage 3)

The sketch in `boopbox/` runs on the ESP32 Audio Kit V2.2 wired as in [the wiring plan](../WIRING.md)
("As built"): one PN532 reader and two turn knobs. What it does, and which file does it:

| | File |
|---|---|
| A card on the reader plays its folder on the SD card | `player.h`, `reader.h` |
| Lifting a card stops, pauses or keeps playing, as the app says for that card | `lift.h`, `player.h` |
| Knob 1 = volume, knob 2 = next song / back | `knobs.h` |
| Bluetooth link to the phone app: state, playback, volume, bedtime, sleep timer | `link.h` |
| Hotspot, open only while the phone sends songs; the file server on it | `hotspot.h`, `http.h` |
| A card the box has not got: ask the phone, play from the phone at once, keep the files | `player.h`, `link.h` |
| Pairing: hold the phone (BoopBox app) on the reader | `reader.h` |
| Nap when nothing plays, switch off later | `power.h` |
| Bluetooth headphones: found, remembered, played to, their buttons obeyed | `headphones.h` |
| What survives a power cut, the clock, bedtime | `settings.h` |

Each file starts with a description of its part; `link.h` lists every message of the phone link,
and `boopbox.ino` every serial command.

## Building

```
arduino-cli compile --fqbn esp32:esp32:esp32:PSRAM=enabled,PartitionScheme=huge_app --build-property upload.maximum_size=4063232 --upload -p COM5 device/firmware/boopbox
```

esp32 core 4.0.0 and the library ESP32-audioI2S 4.0.1.

The kit's 4 MB of flash is shared out by `boopbox/partitions.csv`, which the build picks up by
itself and which gives the program 3.875 MB (the toolkit's own "huge_app" layout gives 3 MB and
keeps 0.9 MB for files the box never has). `upload.maximum_size` tells the build that size, so
that it still refuses a program that is too big; without it the build checks against 3 MB. The
program fills about 74% of it. There is one copy of the program: no updates over the air on a
4 MB chip.

While the live view (`device/tools/monitor.ps1`) is open it holds the serial port: make the file
`device/tools/.monitor-pause`, flash, delete the file.

## Things worth knowing

* **Memory decides the design.** The chip has about 175 KB of its own memory free at start. The
  sound output takes 50 KB of it, Bluetooth 82 KB, Wi-Fi about 45 KB. So Bluetooth and Wi-Fi are
  never on together: while the hotspot is open, the phone speaks to the box over Wi-Fi instead
  (`POST /cmd`, same words). Small allocations are sent to the PSRAM as well
  (`heap_caps_malloc_extmem_enable(128)`), which is what leaves 58 KB free with Bluetooth on.
* **Wired earphones hear everything.** The radio, the processor and the sound chip share one
  3.3 V rail on this kit, and the earphone output plays what happens on it. What was found by ear:
  a whine from the processor dozing and waking a thousand times a second (cured: it stays awake
  while the sound outputs are on); fast ticking from Bluetooth speaking 20 to 50 times a second
  (now about once a second while sound comes out of earphones, which leaves one faint click a
  second that software cannot remove); a crack when the outputs came on (cured: they come on
  muted and turned down). The outputs are off while nothing plays. Through the loudspeaker none
  of it is heard, and Bluetooth stays brisk. Serial switches for listening tests are listed at
  the top of `boopbox.ino`.
* **Bluetooth headphones need the older half of Bluetooth,** about 17 KB that the toolkit gives
  away at start unless told to keep it, and cannot give back later. The box keeps it only once
  headphones have been asked for (a saved setting, read before anything starts), so that asking
  restarts the box once. With them: 38 KB free, 30 KB with them connected, lowest seen 24 KB
  while playing. After any Wi-Fi use about 21 KB less until the next restart: thin, with
  headphones. That part of Bluetooth has to be taken down before Bluetooth is switched off
  (nap, hotspot) and started afresh after, or it comes back as a shell that calls itself up.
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

Checked since with the phone and by hand (2026-11-26): the knobs; pairing by tap; the phone's
side of the link (sign-in, next from the phone, renaming the box); a card fetched from the phone
after the one-time approval on the phone; the earphone socket's switch; Bluetooth headphones
(Sony WH-1000XM4): set up, found again after a restart and after a nap, a card played through
them, smooth.

Not checked yet: waking the switched-off box with knob 2; the headphones' buttons; headphones
together with a card fetch over Wi-Fi (memory is thin then); M4A audiobooks through headphones.
