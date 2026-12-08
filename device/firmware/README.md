# BoopBox firmware (stage 3)

The sketch in `boopbox/` runs on the ESP32 Audio Kit V2.2 wired as in [the wiring plan](../WIRING.md)
("As built"): one PN532 reader and two turn knobs. What it does, and which file does it:

| | File |
|---|---|
| A card on the reader plays its folder on the SD card | `player.h`, `reader.h` |
| A card's two rules: lifting it stops, pauses or keeps playing (a card that is only tapped); touching the box with it again continues or starts over | `lift.h`, `player.h` |
| The phone asks which cards the box has, sets a card's rules, has a card forgotten | `cards.h`, `link.h` |
| Knob 1 = volume, knob 2 = next song / back | `knobs.h` |
| Bluetooth link to the phone app: state, playback, volume, bedtime, sleep timer | `link.h` |
| Hotspot, open only while the phone sends songs; the file server on it | `hotspot.h`, `http.h` |
| A card the box has not got: ask the phone, play from the phone at once, keep the files | `player.h`, `link.h` |
| Pairing: hold the phone (BoopBox app) on the reader | `reader.h` |
| Battery, no switch: nap after 1 minute with nothing playing (a card wakes it), off after 5 (a knob wakes it) | `power.h` |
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

## Battery, and no switch

`power.h` says it in full. In short: after a minute with nothing playing the box naps (radios,
sound chip and amplifier off, the processor asleep between looks at the reader twice a second);
a card wakes it and plays at once. After five minutes it is off, which as set up is the same
nap with a look only every two seconds: a card still wakes it, within two seconds, and so does
a knob.

* **Off is a slower nap** (`offlook <ms>` on the serial port, `"offLook"` from the phone;
  500-10000). The reader is powered the whole time anyway and draws far more than the sleeping
  chip, so the rare looks cost next to nothing more. `offlook 0` makes off really off: no
  looks, only a knob wakes the box, with a fresh start. The next two points are about that.
* **Really off is a light sleep unless told otherwise**, so that either knob wakes the box. The chip's
  deepest sleep can only watch one of the four knob pins (IO36, knob 2); `off deep` on the
  serial port (`"offDeep":1` from the phone) chooses that instead. The chip itself draws about
  1 mA more in the light sleep; what the whole board draws either way has not been measured.
* **A card cannot wake a box that is really off.** The reader only notices a card by switching
  its field on and asking, so a card can only wake a box that keeps looking.
* **A card that continues keeps its place on the SD card** (`/cards/<UID>/place`), so it survives
  the box being off and other cards in between.
* The phone cannot reach a napping box (Bluetooth is off). Every command from the phone counts
  as use, so an app that wants the box to stay awake asks for its state now and then.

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

Checked on the kit from the serial port (2026-12-08): a card that is only tapped and starts over
when tapped again; a card that pauses and continues, with another card played in between (its
place came back from the SD card); `cards`, `cardget`, `cardset`, `cardrm` (typed after `say`);
the volume at nothing pausing and turned up carrying on; the nap after a minute and waking from
it; going off as a light sleep (it stayed asleep, the serial port does not wake it).

Also on 2026-12-08: off as a slower nap (a look every two seconds), reached after the off time
and woken by a card, which played.

Not checked yet: waking the box that is off with each knob (and whether knob pins left
unconnected wake it by themselves); off as a deep sleep; the card commands over Bluetooth itself;
what the board draws from the battery in each state.

Built but never run on the kit (2026-12-08): the phone starting a card (`{"c":"card"}`), cards
with no sticker ("shelf..." names) living on the box, a card's shuffle and its own sleep timer
(the fourth and fifth word of its `lift` file), and `cardset` setting a card's place.

Not checked yet: waking the switched-off box with knob 2; the headphones' buttons; headphones
together with a card fetch over Wi-Fi (memory is thin then); M4A audiobooks through headphones.
