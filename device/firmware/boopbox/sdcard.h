// The SD card: mounting it, and the few file jobs the rest needs.
#pragma once

bool mountCard() {
  pinMode(PIN_SD_CS, INPUT_PULLUP);  // the card's fourth data line: held high, it stays out of SPI mode
  if (SD_MMC.begin("/sdcard", true)) {  // true = one data line
    card = &SD_MMC;
    cardFast = true;
    return true;
  }
  SD_MMC.end();
  // A card that was once spoken to over SPI stays in SPI mode until its power is cut, and a
  // restart of the ESP32 alone does not cut it. So: SPI now, the fast way from the next power-up.
  card = &SD;
  cardFast = false;
  SPI.begin(PIN_SD_CLK, PIN_SD_MISO, PIN_SD_MOSI, PIN_SD_CS);
  return SD.begin(PIN_SD_CS, SPI, 20000000);
}

bool allowedPath(const String &p) {
  if (p.indexOf("..") >= 0 || p.indexOf('\\') >= 0) return false;
  return p == "/cards" || p.startsWith("/cards/") || p.startsWith("/test.");
}

// Makes every folder above `path`.
void makeParents(const String &path) {
  int slash = 0;
  while ((slash = path.indexOf('/', slash + 1)) > 0) {
    String dir = path.substring(0, slash);
    File there = CARD.open(dir);
    bool isFile = there && !there.isDirectory();
    if (there) there.close();
    if (isFile) CARD.remove(dir);  // a file where the folder should be (an older firmware's uploads left those)
    if (!CARD.exists(dir)) CARD.mkdir(dir);
  }
}

bool removeTree(const String &path) {
  File f = CARD.open(path);
  if (!f) return false;
  bool isDir = f.isDirectory();
  if (!isDir) {
    f.close();
    return CARD.remove(path);
  }
  for (File e = f.openNextFile(); e; e = f.openNextFile()) {
    String child = path + "/" + e.name();
    e.close();
    removeTree(child);
  }
  f.close();
  return CARD.rmdir(path);
}

String jsonEscape(const String &s) {
  String out;
  for (char c : s) {
    if (c == '"' || c == '\\') out += '\\';
    out += c;
  }
  return out;
}

// Counting the free space reads the card's whole table the first time (seconds on a big card),
// so it is done at start-up and after changes, not while someone waits for an answer.
void measureFreeSpace() {
  uint64_t total = cardFast ? SD_MMC.totalBytes() : SD.totalBytes();
  uint64_t used = cardFast ? SD_MMC.usedBytes() : SD.usedBytes();
  sdFreeMb = sdOk ? (uint32_t)((total - used) >> 20) : 0;
}

// "04A1B2C3" from "/cards/04A1B2C3/001.mp3" (or from "/cards/04A1B2C3"); "" for any other path.
String cardOfPath(const String &path) {
  if (!path.startsWith("/cards/")) return "";
  int end = path.indexOf('/', 7);
  return end < 0 ? path.substring(7) : path.substring(7, end);
}

void listFolder(const String &path) {
  File dir = CARD.open(path);
  if (!dir || !dir.isDirectory()) {
    Serial.printf("ls: no folder %s\n", path.c_str());
    return;
  }
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    Serial.printf("  %s%s  %u\n", e.name(), e.isDirectory() ? "/" : "", (unsigned)e.size());
    e.close();
  }
  dir.close();
}
