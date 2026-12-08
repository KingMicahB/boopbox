// The file server on the SD card (open only while the hotspot is): how the phone app puts a
// card's songs on the box.
//
//   GET    /info                  {"name":..,"sd":..,"sdFreeMB":..,"card":UID on the reader,..}
//   GET    /files?path=/cards     the folder's entries, as JSON
//   PUT    /files/cards/04A1B2C3/001.mp3   body = the file; parent folders are made. The path
//                                 is part of the address here: the web server library only
//                                 reads "?path=" after an upload's body has already arrived.
//   DELETE /files?path=...        a file, or a folder and everything in it
//   POST   /cmd                   body = one command, as over Bluetooth (link.h); the answer is
//                                 what the box would have said back, one JSON object per line,
//                                 ending with the state
//   GET    /state                 {"e":"state",...}
// Paths must start with /cards/ or be /test.* and may not contain "..".
#pragma once

String linkHandleHttp(const String &m);
String playerStateJson();

String uploadPath;
File uploadFile;
size_t uploadBytes = 0;
volatile bool uploadFailed = false;
uint32_t uploadStartMs = 0;

// An upload's bytes go from the network into a big buffer, and a task of its own writes them to
// the SD card in large blocks. Writing each small network packet straight to the card made the
// phone wait for the card after every packet.
const size_t UPLOAD_QUEUE_BYTES = 256 * 1024;  // in the PSRAM
const size_t UPLOAD_BLOCK_BYTES = 32 * 1024;   // one write to the card
StreamBufferHandle_t uploadQueue = nullptr;
uint8_t *uploadBlock = nullptr;
enum : uint8_t { WRITER_IDLE, WRITER_TAKING, WRITER_FINISHING, WRITER_DROPPING };
volatile uint8_t writerState = WRITER_IDLE;  // set by the web server, back to idle by the writer task
volatile uint32_t writerMs = 0;              // time spent writing to the card, for the log

void uploadWriterTask(void *) {
  for (;;) {
    uint8_t state = writerState;
    if (state == WRITER_IDLE) {
      vTaskDelay(pdMS_TO_TICKS(5));
      continue;
    }
    size_t waiting = xStreamBufferBytesAvailable(uploadQueue);
    if (state == WRITER_DROPPING) {
      xStreamBufferReset(uploadQueue);
      writerState = WRITER_IDLE;
    } else if (waiting >= UPLOAD_BLOCK_BYTES || (state == WRITER_FINISHING && waiting > 0)) {
      size_t n = xStreamBufferReceive(uploadQueue, uploadBlock, UPLOAD_BLOCK_BYTES, 0);
      uint32_t t = millis();
      if (!uploadFailed && uploadFile.write(uploadBlock, n) != n) uploadFailed = true;
      writerMs = writerMs + (millis() - t);
      vTaskDelay(1);  // over SPI a write keeps the processor busy: leave room for everything else
    } else if (state == WRITER_FINISHING) {
      writerState = WRITER_IDLE;  // everything is on the card
    } else {
      vTaskDelay(1);
    }
  }
}

// Tells the writer task to finish (or drop) what it has, and waits for it.
void uploadWriterStop(uint8_t how) {
  if (writerState == WRITER_IDLE) return;
  writerState = how;
  uint32_t start = millis();
  while (writerState != WRITER_IDLE && millis() - start < 30000) delay(1);
  if (writerState != WRITER_IDLE) uploadFailed = true;
}

bool uploadWriterBegin() {
  if (!uploadQueue) {
    static StaticStreamBuffer_t control;
    uint8_t *storage = (uint8_t *)ps_malloc(UPLOAD_QUEUE_BYTES + 1);
    uploadBlock = (uint8_t *)ps_malloc(UPLOAD_BLOCK_BYTES);
    if (!storage || !uploadBlock) return false;
    uploadQueue = xStreamBufferCreateStatic(UPLOAD_QUEUE_BYTES + 1, 1, storage, &control);
    xTaskCreatePinnedToCore(uploadWriterTask, "sdwriter", 4096, nullptr, 2, nullptr, 1);
  }
  xStreamBufferReset(uploadQueue);
  writerMs = 0;
  writerState = WRITER_TAKING;
  return true;
}

// On the home network other devices can reach the box too: only the phone that asked for this
// visit is listened to (its address, and the key it made up, in the header X-Box-Key). On the
// hotspot whoever got in knew its password, which is the sign-in there.
bool callerAllowed() {
  if (!wifiHome) return true;
  return server.client().remoteIP() == phoneAt.ip && phoneAt.key[0] && server.header("X-Box-Key") == phoneAt.key;
}

void sendError(int code, const char *why) {
  server.send(code, "application/json", String("{\"error\":\"") + why + "\"}");
}

void handleInfo() {
  if (!callerAllowed()) return sendError(403, "not for you");
  noteActivity();
  server.send(200, "application/json",
              String("{\"name\":\"BoopBox-") + boxId + "\",\"ip\":\"" + WiFi.softAPIP().toString() + "\",\"mode\":\"hotspot\",\"sd\":" +
                  (sdOk ? "true" : "false") + ",\"sdFreeMB\":" + String(sdFreeMb) + ",\"reader\":" + (readerFound ? "true" : "false") +
                  ",\"card\":\"" + cardOnReader + "\",\"lastCard\":\"" + lastCard + "\",\"playing\":\"" + playingCard + "\"}");
}

void handleList() {
  if (!callerAllowed()) return sendError(403, "not for you");
  noteActivity();
  String path = server.hasArg("path") ? server.arg("path") : "/cards";
  if (!sdOk) return sendError(503, "no SD card");
  if (!allowedPath(path)) return sendError(400, "path not allowed");
  File dir = CARD.open(path);
  if (!dir || !dir.isDirectory()) return sendError(404, "no such folder");
  String out = "[";
  for (File e = dir.openNextFile(); e; e = dir.openNextFile()) {
    if (out.length() > 1) out += ",";
    out += String("{\"name\":\"") + jsonEscape(e.name()) + "\",\"dir\":" + (e.isDirectory() ? "true" : "false") +
           ",\"size\":" + String((uint32_t)e.size()) + "}";
    e.close();
  }
  dir.close();
  server.send(200, "application/json", out + "]");
}

void handleDelete() {
  if (!callerAllowed()) return sendError(403, "not for you");
  noteActivity();
  String path = server.arg("path");
  if (!sdOk) return sendError(503, "no SD card");
  if (!allowedPath(path) || path == "/cards") return sendError(400, "path not allowed");
  if (!CARD.exists(path)) return sendError(404, "not found");
  if (path == "/cards/" + cardOfPath(path)) playerReleaseCard(cardOfPath(path));  // the whole card
  else playerReleaseFile(path);
  if (!removeTree(path)) return sendError(500, "could not delete");
  measureFreeSpace();
  server.send(200, "application/json", "{\"ok\":true}");
}

// Called while a PUT body streams in.
void handleUploadData() {
  HTTPRaw &raw = server.raw();
  hotspotUsedMs = millis();
  noteActivity();
  if (raw.status == RAW_START) {
    uploadPath = WebServer::urlDecode(server.uri().substring(6));  // what follows "/files"
    uploadBytes = 0;
    uploadFailed = !callerAllowed() || !sdOk || !allowedPath(uploadPath) || uploadPath.endsWith("/");
    if (!uploadFailed) {
      playerReleaseFile(uploadPath);
      makeParents(uploadPath);
      String part = uploadPath + ".part";  // renamed when complete, so a cut-off upload never looks finished
      CARD.remove(part);
      uploadFile = CARD.open(part, FILE_WRITE);
      uploadFailed = !uploadFile || !uploadWriterBegin();
      uploadStartMs = millis();
    }
  } else if (raw.status == RAW_WRITE) {
    // Waits here while the buffer is full, which is what slows the phone down to the card's pace.
    if (!uploadFailed && xStreamBufferSend(uploadQueue, raw.buf, raw.currentSize, pdMS_TO_TICKS(10000)) != raw.currentSize) uploadFailed = true;
    uploadBytes += raw.currentSize;
  } else if (raw.status == RAW_END) {
    uploadWriterStop(WRITER_FINISHING);
    if (uploadFile) uploadFile.close();
    if (!uploadFailed) {
      CARD.remove(uploadPath);
      uploadFailed = !CARD.rename(uploadPath + ".part", uploadPath);
    }
  } else if (raw.status == RAW_ABORTED) {
    uploadWriterStop(WRITER_DROPPING);
    if (uploadFile) uploadFile.close();
    CARD.remove(uploadPath + ".part");
    uploadFailed = true;
  }
}

void handleUploadDone() {
  if (uploadFailed) return sendError(500, "upload failed (path, SD card full, or no card)");
  uint32_t ms = max((uint32_t)1, (uint32_t)(millis() - uploadStartMs));
  Serial.printf("upload: %s, %u bytes in %u ms (%u KB/s; the card took %u ms)\n", uploadPath.c_str(), (unsigned)uploadBytes,
                (unsigned)ms, (unsigned)(uploadBytes / 1024 * 1000 / ms), (unsigned)writerMs);
  measureFreeSpace();
  server.send(200, "application/json", String("{\"ok\":true,\"bytes\":") + String((uint32_t)uploadBytes) + "}");
}

void handleCommand() {
  if (!callerAllowed()) return sendError(403, "not for you");
  hotspotUsedMs = millis();
  server.send(200, "application/json", linkHandleHttp(server.arg("plain")));
}

void handleState() {
  if (!callerAllowed()) return sendError(403, "not for you");
  hotspotUsedMs = millis();
  server.send(200, "application/json", playerStateJson());
}

void startServer() {
  static const char *wanted[] = {"X-Box-Key"};
  server.collectHeaders(wanted, 1);
  server.on("/cmd", HTTP_POST, handleCommand);
  server.on("/state", HTTP_GET, handleState);
  server.on("/info", HTTP_GET, handleInfo);
  server.on("/files", HTTP_GET, handleList);
  server.on("/files", HTTP_DELETE, handleDelete);
  server.on(UriGlob("/files/*"), HTTP_PUT, handleUploadDone, handleUploadData);
  server.onNotFound([] { sendError(404, "unknown address"); });
  server.begin();
}

