#include "config.h"
#if defined(ESP8266)
#include <ESP8266WebServer.h>
ESP8266WebServer webServer(HTTP_PORT);
#elif defined(ESP32)
#include <WebServer.h>
#include <lwip/sockets.h>
WebServer webServer(HTTP_PORT);
#else
#error "Unsupported board class"
#endif
#include <ezTime.h>
#include <ArduinoJson.h>
#include "fs_compat.h"
#include "web.h"
#include "settings.h"
#include "backup.h"
#include "ota.h"
#include "api.h"
#include "player.h"
#include "anim.h"
#include "mqtt.h"
#include "restart_later.h"
#include "websocket.h"
#include "ledmap.h"

extern Timezone tz;

//time for the redirect and the home page to load before a restart that applies the settings
#define RESTART_DELAY_MS 3000

static constexpr const char *redirectStr = "<script>window.location='/'</script>Not found. <a href='/'>Home</a>";

//escapes characters that are special in HTML text and attribute values
static String htmlEscape(const String& s) {
  String out;
  out.reserve(s.length());
  for (unsigned int i = 0; i < s.length(); i++) {
    char c = s[i];
    switch (c) {
      case '&':  out += F("&amp;"); break;
      case '<':  out += F("&lt;"); break;
      case '>':  out += F("&gt;"); break;
      case '"':  out += F("&quot;"); break;
      case '\'': out += F("&#39;"); break;
      default:   out += c;
    }
  }
  return out;
}

//value of a {{key}} placeholder: query argument first, then a setting; "" when unknown
static String templateValue(const String& key) {
  if (webServer.hasArg(key)) {
    return htmlEscape(webServer.arg(key));
  }
  return htmlEscape(settings.get(key));
}

//streams an HTML file to the client replacing {{key}} placeholders (chunked response)
static void sendTemplate(File& file) {
  webServer.setContentLength(CONTENT_LENGTH_UNKNOWN);
  webServer.send(200, "text/html", "");

  String out;
  out.reserve(1024);
  String key;
  enum { TEXT, OPEN, KEY, CLOSE } state = TEXT;

  while (file.available()) {
    char c = (char)file.read();
    switch (state) {
      case TEXT:
        if (c == '{') state = OPEN; else out += c;
        break;
      case OPEN:
        if (c == '{') { state = KEY; key = ""; }
        else { out += '{'; out += c; state = TEXT; }
        break;
      case KEY:
        if (c == '}') state = CLOSE; else key += c;
        break;
      case CLOSE:
        if (c == '}') { out += templateValue(key); state = TEXT; }
        else { key += '}'; key += c; state = KEY; }
        break;
    }
    if (out.length() >= 1024) {
      webServer.sendContent(out);
      out = "";
    }
  }
  //unterminated placeholder at the end of file is sent as is
  if (state == OPEN) out += '{';
  else if (state == KEY || state == CLOSE) { out += "{{"; out += key; if (state == CLOSE) out += '}'; }
  if (out.length() > 0) webServer.sendContent(out);
  webServer.sendContent("");
}

static String contentTypeFor(const String& path) {
  if (path.endsWith(".htm") || path.endsWith(".html")) return "text/html";
  if (path.endsWith(".css")) return "text/css";
  if (path.endsWith(".js")) return "application/javascript";
  if (path.endsWith(".png")) return "image/png";
  if (path.endsWith(".gif")) return "image/gif";
  if (path.endsWith(".jpg")) return "image/jpeg";
  if (path.endsWith(".ico")) return "image/x-icon";
  if (path.endsWith(".xml")) return "text/xml";
  if (path.endsWith(".json")) return "application/json";
  if (path.endsWith(".gz")) return "application/x-gzip";
  return "text/plain";
}

//serves a file from the file system; .htm files go through the template processor
bool webFileRead(String path) {
  if (path.endsWith("/")) path += "index.htm";
  //the config file holds the MQTT password, never serve it: neither its temporary copy (see Settings::save)
  //nor a path the file system resolves to it ("//config.json", "/./config.json")
  if (path.indexOf(CONFIG_FILE_NAME + 1) >= 0) return false;
  //the LED map goes out through GET /api/ledmap only, which never lets it be cached (this handler allows
  //2 days); an upload that is being received is nobody's business
  if (path.indexOf(LEDMAP_FILE_NAME + 1) >= 0 || path.indexOf(LEDMAP_TMP_FILE_NAME + 1) >= 0) return false;

  bool useTemplate = path.endsWith(".htm") || path.endsWith(".html");
  String contentType = contentTypeFor(path);

  //a minified version is preferred when present (myscript.min.js)
  int lastPeriod = path.lastIndexOf('.');
  if (lastPeriod >= 0) {
    String minPath = path.substring(0, lastPeriod) + ".min" + path.substring(lastPeriod);
    if (LIANA_FS.exists(minPath)) path = minPath;
  }

  //the scripts and the styles are compressed in the image for a small file system (tools/fs_small.py);
  //streamFile() tells the browser so when it sees the ".gz" of the name
  if (!useTemplate && LIANA_FS.exists(path + ".gz")) path += ".gz";

  if (!LIANA_FS.exists(path)) {
    Serial.printf("Not found: '%s'\n", path.c_str());
    return false;
  }

  //pages go through the template processor and carry current settings, so they must never come from the
  //browser cache: a stale page shows old values and, when saved, writes them back (or drops new fields)
  if (useTemplate || webServer.uri().indexOf("nocache") >= 0)
    webServer.sendHeader("Cache-Control", "no-store");
  else
    webServer.sendHeader("Cache-Control", " max-age=172800");

  File file = LIANA_FS.open(path, "r");
  if (useTemplate) {
    sendTemplate(file);
  } else {
    webServer.streamFile(file, contentType);
  }
  file.close();
  return true;
}

//after a settings form: back to the home page, which shows the outcome (see SAVE_MESSAGES in main.js):
//"ok" - saved and applied, "unsaved" - applied but not written to the flash,
//"restart" - saved, no memory for the new strip at runtime, the unit restarts,
//"restartold" - neither saved nor applied, the unit restarts with the old settings,
//"nomem" - saved, but the strip does not fit in memory even at start, "nomemunsaved" - the same, not saved
static void redirectHomeAfterSave(const char* outcome) {
  webServer.sendHeader("Location", String("/?saved=") + outcome);
  webServer.sendHeader("Cache-Control", "no-store");
  webServer.send(303, "text/html", "<a href='/'>Home</a>");
}

//integer form field; a missing or empty field keeps the current value
static int argInt(const char* name, int current) {
  if (!webServer.hasArg(name)) return current;
  String value = webServer.arg(name);
  value.trim();
  return value.length() > 0 ? value.toInt() : current;
}

static void sendJson(void (*fill)(JsonObject)) {
  JsonDocument doc;
  fill(doc.to<JsonObject>());
  String out;
  // Short of memory the document drops what does not fit, and the String stops growing: the page would get
  // a JSON that is valid but incomplete, or one cut in the middle. An error instead (the main page asks
  // again, the schedule page offers to). The size is that of the String itself:
  // serializeJson() counts what its writer reports, and the writer of a String reports a character it
  // could not add as written when the character came in a run (a number, true, false, null); its last
  // flush, in its destructor, comes after the count.
  size_t need = measureJson(doc);
  serializeJson(doc, out);
  if (doc.overflowed() || out.length() != need) {
    webServer.send(503, "text/plain", "no memory");
    return;
  }
  webServer.sendHeader("Cache-Control", "no-cache");
  webServer.send(200, "application/json", out);
}

void webOnOTA(){
  otaBegin();
  //the texts are translated by lang.js, as in the pages of data/
  webServer.send(200, "text/html", String(F("<!DOCTYPE html><html><head><meta charset='utf-8'>"
    "<meta name='viewport' content='width=device-width, initial-scale=1'>"
    "<link rel='stylesheet' href='/s.css?v8'><script src='/lang.js?v1'></script></head><body>"
    "<p data-ru='Модуль ждёт новую прошивку'>The unit is waiting for the new firmware</p>"
    "<a href='/' data-ru='Домой'>Home</a></body></html>")));
}

//the setup page: saved to the flash and applied to the running strip, no restart needed
void webOnSetup() {
  Settings before = settings;
  settings.leds = argInt("leds", settings.leds);
  settings.neofeature = argInt("neofeature", settings.neofeature);
  settings.cycleSeconds = argInt("cycleSeconds", settings.cycleSeconds);
  settings.validate();

  bool saved = settings.save();
  //fails only for lack of memory for the new strip (number of LEDs, color order)
  Player::ApplyResult applied = player.applySettings(before);
  if (restartPending()) {
    //a save within RESTART_DELAY_MS of one that needed a restart (a double click, back and submit again):
    //the engine was released for that restart, so failing again says nothing about this strip; a strip
    //that fits now makes the restart unnecessary
    if (applied == Player::APPLIED) cancelRestart();
    else applied = Player::NEEDS_RESTART;
  }
  //the engine is stopped; after the restart it comes up with the saved settings, or the old ones if not saved
  if (applied == Player::NEEDS_RESTART) restartLater(RESTART_DELAY_MS);
  //applySettings() has notified before the restart was (un)scheduled; "restarting" in the state tells
  //the other open pages that the stopped strip is not a lack of memory to report
  wsNotify(-1);
  Serial.printf("Setup %s: leds=%d, neofeature=%d, cycle=%ds, applied=%d\n",
    saved ? "saved" : "NOT saved", settings.leds, settings.neofeature,
    settings.cycleSeconds, (int)applied);
  const char* outcome;
  switch (applied) {
    case Player::NEEDS_RESTART: outcome = saved ? "restart" : "restartold"; break;
    case Player::NO_MEMORY:     outcome = saved ? "nomem" : "nomemunsaved"; break;
    default:                    outcome = saved ? "ok" : "unsaved"; break;
  }
  redirectHomeAfterSave(outcome);
}

//the MQTT page: saved to the flash, the client reconnects with the new settings
void webOnMqttSettings() {
  settings.mqttHost = webServer.arg("mqttHost");
  settings.mqttHost.trim();
  settings.mqttPort = webServer.arg("mqttPort").toInt(); //empty: the default port
  settings.mqttClientId = webServer.arg("mqttClientId");
  settings.mqttLogin = webServer.arg("mqttLogin");
  settings.mqttPass = webServer.arg("mqttPass");
  settings.mqttTopic = webServer.arg("mqttTopic");
  settings.validate();

  bool saved = settings.save();
  mqttApplySettings();
  Serial.printf("MQTT settings %s: host=%s, port=%d\n",
    saved ? "saved" : "NOT saved", settings.mqttHost.c_str(), settings.mqttPort);
  redirectHomeAfterSave(saved ? "ok" : "unsaved");
}

// --- the map of the LED mapper: GET / POST / DELETE /api/ledmap (docs/mapping.md 2.2) ---

static void sendApiError(int code, const char* error) {
  char body[32];
  snprintf_P(body, sizeof(body), PSTR("{\"error\":\"%s\"}"), error);
  webServer.sendHeader("Cache-Control", "no-store");
  webServer.send(code, "application/json", body);
}

//the schedule page: the whole schedule as GET /api/schedule gives it, saved and applied at once
static void webOnSchedulePost() {
  JsonDocument doc;
  Settings before = settings;
  //the servers of both cores keep a body that is not a form under this name
  if (deserializeJson(doc, webServer.arg("plain")) || !scheduleFromJson(doc, settings.schedule) || !settings.validate()) {
    settings = before;
    sendApiError(400, "format");
    return;
  }
  bool saved = settings.save();
  player.applySchedule(before.schedule);
  Serial.printf(PSTR("Schedule %s: %d intervals\n"), saved ? "saved" : "NOT saved", settings.schedule.count);
  webServer.sendHeader("Cache-Control", "no-store");
  webServer.send(200, "application/json", saved ? "{\"ok\":true}" : "{\"ok\":true,\"unsaved\":true}");
}

static void webOnLedmapGet() {
  File file = ledmapStoredCount() > 0 ? LIANA_FS.open(LEDMAP_FILE_NAME, "r") : File();
  if (!file) {
    sendApiError(404, "nomap");
    return;
  }
  webServer.sendHeader("Cache-Control", "no-store");
  webServer.streamFile(file, "application/octet-stream");
  file.close();
}

static void webOnLedmapDelete() {
  ledmapRemove();
  backupUpdate(); //or the map would come back with the next upload of the file system image
  webServer.sendHeader("Cache-Control", "no-store");
  webServer.send(200, "application/json", "{\"ok\":true}");
}

//who is sending the map that is being received: tells the upload of this request from one whose request
//never got to webOnLedmapPost() (the ESP32 server gives up on a form with too many fields after the file)
static IPAddress mapUploadIp;
static uint16_t mapUploadPort = 0;

//A phone that leaves WiFi in the middle of an upload sends no FIN, and the server reads the file part in a
//loop that only ends when the client is no longer connected: without this, loop() would never return and
//the unit would hang until its power is cycled. With keep-alive probes the connection is dropped about
//9 s after the last byte (5 s idle, then 2 probes 2 s apart) and the upload is aborted.
static void keepUploadClientAlive() {
#if defined(ESP8266)
  webServer.client().keepAlive(5, 2, 2);
#else
  WiFiClient client = webServer.client(); //a copy that shares the socket
  int on = 1, idle = 5, interval = 2, count = 2;
  client.setSocketOption(SOL_SOCKET, SO_KEEPALIVE, &on, sizeof(on));
  client.setOption(TCP_KEEPIDLE, &idle);
  client.setOption(TCP_KEEPINTVL, &interval);
  client.setOption(TCP_KEEPCNT, &count);
#endif
}

//Called by the web server for every piece of the file of POST /api/ledmap, while it reads the request.
//All the file work is here, because for an upload that breaks off (UPLOAD_FILE_ABORTED) the server calls
//nothing else: webOnLedmapPost() does not run and no response is sent.
static void webOnLedmapUpload() {
#if defined(ESP32)
  //The ESP32 server also calls this for a body that is not multipart at all ("raw" mode: any POST to a URL
  //that has an upload handler), and webServer.upload() refers to nothing then: `curl -d x` would crash the
  //unit. The same test as the server makes to choose the mode.
  if (!webServer.header("Content-Type").startsWith("multipart/")) return;
#endif
  HTTPUpload& up = webServer.upload();
  switch (up.status) {
    case UPLOAD_FILE_START:
      mapUploadIp = webServer.client().remoteIP();
      mapUploadPort = webServer.client().remotePort();
      keepUploadClientAlive();
      ledmapUploadBegin(up.name == "map");
      break;
    case UPLOAD_FILE_WRITE:
      //The server (of both cores) knows two headers of a part, Content-Disposition and Content-Type, and
      //takes the line after them for the empty one that ends the headers: a third header of the part (the
      //Content-Length of OkHttp's MultipartBody) would put the real empty line in front of the file, which
      //then fails the header check. docs/mapping.md 2.2 asks the clients for those two headers only.
      ledmapUploadWrite(up.buf, up.currentSize);
      break;
    case UPLOAD_FILE_END:
      ledmapUploadEnd();
      break;
    case UPLOAD_FILE_ABORTED:
      ledmapUploadAbort();
      break;
  }
}

//runs after the whole request has been read; the file, if the request had one, is on the flash by now
static void webOnLedmapPost() {
  bool mine = mapUploadPort != 0 && mapUploadPort == webServer.client().remotePort()
    && mapUploadIp == webServer.client().remoteIP();
  mapUploadPort = 0;
  if (!mine) ledmapUploadAbort(); //left by an earlier request; this one had no file part
  int count = 0;
  const char* error = ledmapUploadFinish(count);
  if (error != nullptr) {
    Serial.printf(PSTR("LED map upload failed: %s\n"), error);
    sendApiError(strcmp(error, "size") == 0 ? 413 : strcmp(error, "space") == 0 ? 507 : 400, error);
    return;
  }
  Serial.printf(PSTR("LED map stored: %d LEDs\n"), count);
  backupUpdate();
  char body[40];
  snprintf_P(body, sizeof(body), PSTR("{\"ok\":true,\"count\":%d}"), count);
  webServer.sendHeader("Cache-Control", "no-store");
  webServer.send(200, "application/json", body);
}

#if SUPPORT_MAP_EFFECTS
//The picture of the "paint" effect for the painting page (docs/mapping.md 9.5): 3 bytes (r, g, b) for every LED
//of the strip; 204 when nothing has been painted yet. It is written over WebSocket, see src/websocket.cpp
static void webOnPaintGet() {
  static_assert(sizeof(Color) == 3, "the picture is sent as it lies in memory");
  const Color* picture = anim.painted();
  webServer.sendHeader("Cache-Control", "no-store");
  if (picture == nullptr) {
    webServer.send(204);
    return;
  }
  //send_P() takes a pointer and a length on both cores, and reads RAM as well as flash
  webServer.send_P(200, "application/octet-stream", (PGM_P)picture, (size_t)anim.leds() * sizeof(Color));
}
#endif

//diagnostics: local time as the schedule sees it
void webOnCurrentTime() {
  String resp = tz.dateTime();
  resp += (timeStatus() == timeSet) ? F(" (time synced)") : F(" (time NOT synced)");
  webServer.send(200, "text/plain", resp);
}

void webSetup() {
  Serial.println("WebServer is setuping");
  webServer.onNotFound([&]() {
      Serial.println("NF: " + webServer.uri());
      if (!webFileRead(webServer.uri())) {
        webServer.sendHeader("Cache-Control", " max-age=172800");
        webServer.send(302, "text/html", redirectStr);
      }
  });

  webServer.on("/setup", HTTP_POST, webOnSetup);
  webServer.on("/mqtt", HTTP_POST, webOnMqttSettings);
  webServer.on("/ota", HTTP_POST, webOnOTA);
  webServer.on("/time", HTTP_GET, webOnCurrentTime);
  webServer.on("/api/state", HTTP_GET, []() { sendJson(stateToJson); });
  //the pages ask for the titles in their language, ?lang=en or ?lang=ru; Russian for a client that does not
  webServer.on("/api/catalog", HTTP_GET, []() {
    sendJson([](JsonObject obj) { catalogToJson(obj, webServer.arg("lang") == "en"); });
  });
  webServer.on("/api/schedule", HTTP_GET, []() { sendJson(scheduleToJson); });
  webServer.on("/api/schedule", HTTP_POST, webOnSchedulePost);
  webServer.on("/api/info", HTTP_GET, []() { sendJson(infoToJson); });
  webServer.on("/api/ledmap", HTTP_GET, webOnLedmapGet);
  webServer.on("/api/ledmap", HTTP_POST, webOnLedmapPost, webOnLedmapUpload);
  webServer.on("/api/ledmap", HTTP_DELETE, webOnLedmapDelete);
#if SUPPORT_MAP_EFFECTS
  webServer.on("/api/paint", HTTP_GET, webOnPaintGet);
#endif
#if defined(ESP32)
  //webOnLedmapUpload() needs it; the server keeps only the headers it is asked for
  static const char* collected[] = { "Content-Type" };
  webServer.collectHeaders(collected, 1);
#endif

  webServer.begin();
  Serial.println("WebServer setuped");
}
