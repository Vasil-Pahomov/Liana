#if defined(ESP8266)
#include <ESP8266WebServer.h>
ESP8266WebServer webServer(80);
#elif defined(ESP32)
#include <WebServer.h>
WebServer webServer(80);
#else
#error "Unsupported board class"
#endif
#include <ezTime.h>
#include <ArduinoJson.h>
#include "fs_compat.h"
#include "web.h"
#include "config.h"
#include "settings.h"
#include "ota.h"
#include "api.h"
#include "time_of_day.h"
#include "player.h"
#include "mqtt.h"
#include "restart_later.h"
#include "websocket.h"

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

  bool useTemplate = path.endsWith(".htm") || path.endsWith(".html");
  String contentType = contentTypeFor(path);

  //a minified version is preferred when present (myscript.min.js)
  int lastPeriod = path.lastIndexOf('.');
  if (lastPeriod >= 0) {
    String minPath = path.substring(0, lastPeriod) + ".min" + path.substring(lastPeriod);
    if (LIANA_FS.exists(minPath)) path = minPath;
  }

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

//time of day form field "HH:MM"; a missing or unparsable field keeps the current value
static int argTime(const char* name, int current) {
  int t = parseTimeOfDay(webServer.arg(name).c_str());
  return t >= 0 ? t : current;
}

static void sendJson(void (*fill)(JsonObject)) {
  JsonDocument doc;
  fill(doc.to<JsonObject>());
  String out;
  serializeJson(doc, out);
  webServer.sendHeader("Cache-Control", "no-cache");
  webServer.send(200, "application/json", out);
}

void webOnOTA(){
  otaBegin();
  webServer.send(200, "text/html", "OTA is beginning <a href='/'>Home</a>");
}

//the setup page: saved to the flash and applied to the running strip, no restart needed
void webOnSetup() {
  Settings before = settings;
  settings.leds = argInt("leds", settings.leds);
  settings.brightness = argInt("brightness", settings.brightness);
  settings.neofeature = argInt("neofeature", settings.neofeature);
  settings.cycleSeconds = argInt("cycleSeconds", settings.cycleSeconds);
  settings.nightEnabled = webServer.hasArg("nightEnabled"); //an unchecked checkbox is not sent at all
  settings.nightStart = argTime("nightStart", settings.nightStart);
  settings.nightEnd = argTime("nightEnd", settings.nightEnd);
  settings.nightAnim = argInt("nightAnim", settings.nightAnim);
  settings.nightBrightness = argInt("nightBrightness", settings.nightBrightness);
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
  Serial.printf("Setup %s: leds=%d, brightness=%d, neofeature=%d, cycle=%ds, night=%d, applied=%d\n",
    saved ? "saved" : "NOT saved", settings.leds, settings.brightness, settings.neofeature,
    settings.cycleSeconds, settings.nightEnabled, (int)applied);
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

//diagnostics: local time as the night mode sees it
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
  webServer.on("/api/catalog", HTTP_GET, []() { sendJson(catalogToJson); });

  webServer.begin();
  Serial.println("WebServer setuped");
}
