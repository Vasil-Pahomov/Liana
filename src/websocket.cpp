#include <utility>
#include <stdarg.h>
#include <WebSocketsServer.h>
#include <ArduinoJson.h>

#include "websocket.h"
#include "anim.h"
#include "player.h"
#include "effects.h"
#include "palette.h"
#include "api.h"
#include "config.h"
#include "settings.h"
#include "map_codec.h"
#include "liana_wifi.h"

// The library server with changes that keep a misbehaving client from blocking loop(), which freezes the strip.
//
// Clients that have silently gone (a phone out of WiFi range, no FIN). The library keeps such a client connected
// until lwIP gives up on it, which takes minutes, and every write to it blocks loop() for 5 to 10 s once its
// TCP send buffer is full.
// - A write that did not complete means the client takes no data: its connection is closed, so it blocks
//   loop() once rather than on every state broadcast: for about WS_WRITE_TIMEOUT_MS on ESP8266, for 10 s on
//   ESP32 (WiFiClient::write() waits 10 times 1 s there). The heartbeat (see wsSetup) does not cover this
//   case: the library counts a missed pong only after a ping it managed to write.
// - Disconnecting does not wait for the client to acknowledge what was sent to it (2 * 300 ms on ESP8266,
//   which a client that is gone never does); lwIP still delivers pending data and the FIN to a live one.
//
// Clients that send an incomplete line of the HTTP request that opens a WebSocket (a port scanner, a TLS
// handshake, a request whose second TCP segment is late). The library reads the request with
// Stream::readStringUntil(), which blocks loop() until the line ends or its timeout expires:
// WEBSOCKETS_TCP_TIMEOUT, that is 5 s on ESP8266, and 5000 s on ESP32, where WiFiClient::setTimeout() takes
// seconds.
// - loop() below reads the request itself and never waits: what has arrived of a line is kept until the
//   rest comes. A client that does not finish its request is disconnected by the heartbeat.
class LianaWsServer : public WebSocketsServer {
public:
  explicit LianaWsServer(uint16_t port) : WebSocketsServer(port) {}

  // The library leaves the count of missed pongs of the previous client in the slot, so the new one would
  // be disconnected after fewer misses than WS_PONG_MISSES. Called when a client has connected.
  void resetPongMisses(uint8_t num) {
    if (num < WEBSOCKETS_SERVER_CLIENT_MAX) _clients[num].pongTimeoutCount = 0;
  }

  // Replaces WebSocketsServer::loop() and the WebSocketsServerCore::handleClientData() it ends up in: the same
  // steps in the same order, except that the HTTP request of a new client is read by readHeaderLine().
  void loop() {
    if (!_runnning) return;
    handleNewClients();
    for (uint8_t i = 0; i < WEBSOCKETS_SERVER_CLIENT_MAX; i++) {
      WSclient_t * client = &_clients[i];
      if (clientIsConnected(client)) {
        if (client->status == WSC_HEADER) {
          readHeaderLine(client);
        } else if (client->tcp->available() > 0) {
          if (client->status == WSC_CONNECTED) {
            WebSockets::handleWebsocket(client);
          } else {
            WebSockets::clientDisconnect(client, 1002);
          }
        }
        // both are safe for a client that has just been disconnected above, as in the library
        handleHBPing(client);
        handleHBTimeout(client);
      }
      WEBSOCKETS_YIELD();
    }
  }

protected:
  // Takes what has arrived of the HTTP request, up to the end of one line (one line per call, as in the
  // library), and hands a complete line to the library. Never waits for more.
  void readHeaderLine(WSclient_t * client) {
    String & line = headerLines[client->num];
    // Only what was there on entry, and not more than WS_HEADER_READ_MAX of it: on ESP32 the network stack runs
    // in another task and refills the socket meanwhile, so a client that floods the port with bytes that have
    // no newline would otherwise keep loop() here, out of reach of the heartbeat that is to drop it.
    int n = client->tcp->available();
    if (n > WS_HEADER_READ_MAX) n = WS_HEADER_READ_MAX;
    while (n-- > 0) {
      int c = client->tcp->read();
      if (c < 0) return;
      if (c == '\n') {
        // Moved out, not copied: no allocation that could fail and leave an empty string, which handleHeader()
        // would take for the end of the request. And handleHeader() may disconnect the client, upon which
        // clientDisconnect() below clears the stored line.
        String complete = std::move(line);
        handleHeader(client, &complete);
        return;
      }
      // The rest of a line that is too long is dropped. The headers the library looks at are short; a long
      // one is a cookie or the like, and it is ignored anyway.
      if (line.length() < WS_HEADER_LINE_MAX) line += (char)c;
    }
  }

  size_t write(WSclient_t * client, uint8_t * out, size_t n) override {
    if (client == nullptr || out == nullptr) return 0;
#if defined(ESP8266)
    // WiFiClient::write() returns when everything is written or nothing has been acknowledged for the timeout.
    // The loop of the library around it would wait for the same timeout once more after a partial write,
    // and with the timeout of the library (WEBSOCKETS_TCP_TIMEOUT) that made 10 s.
    if (client->tcp == nullptr || !client->tcp->connected()) return 0;
    client->tcp->setTimeout(WS_WRITE_TIMEOUT_MS);
    size_t sent = client->tcp->write((const uint8_t *)out, n);
#else
    size_t sent = WebSocketsServer::write(client, out, n);
#endif
    if (sent != n) {
      // the slot is freed, with WStype_DISCONNECTED, by the next webSocket.loop()
      closeTcp(client);
    }
    return sent;
  }

  void clientDisconnect(WSclient_t * client) override {
    closeTcp(client);
    client->pongTimeoutCount = 0; // the library leaves the count of the previous client in the slot
    // an unfinished request line must not reach the next client of the slot; the temporary takes its memory away
    String(std::move(headerLines[client->num]));
    WebSocketsServer::clientDisconnect(client);
  }

private:
  // the line of the HTTP request that is being received, per client slot; empty once the WebSocket is open
  String headerLines[WEBSOCKETS_SERVER_CLIENT_MAX];

  static void closeTcp(WSclient_t * client) {
    if (client->tcp == nullptr || !client->tcp->connected()) return;
#if defined(ESP8266)
    client->tcp->stop(1); // 1 ms for the acknowledgement instead of the default 300
#else
    client->tcp->stop();
#endif
  }
};

LianaWsServer webSocket(WS_PORT);

/* Messages are JSON objects.
 * Server -> client:  {"type":"state", "anim":N, "pal":N, "on":bool, "disabledAnims":mask, "disabledPals":mask, "brightness":N, "interval":N, "from":minute, "to":minute, "ledsOk":bool, "restarting":bool,
 *                     "mapping":bool, "mapUsable":bool, "mapTree":bool, "solid":{"color":"#RRGGBB", "flicker":bool, "sparks":bool}}
 *                    "mapUsable": the effects have the positions of the LEDs from the stored LED map; an effect with
 *                    "needsMap" of /api/catalog can be selected only then, otherwise "set" with it changes nothing.
 *                    "mapTree": by those positions the garland goes round a tree; the same for "needsTree"
 * Client -> server:  {"cmd":"info"}                                   - request the state; also postpones automatic cycling
 *                    {"cmd":"set", "anim":N, "pal":N}                  - select effect and palette (anim 255 = off)
 *                    {"cmd":"enable", "kind":"anim"|"pal", "index":N, "enabled":bool}
 *                    {"cmd":"point", "pos":0..255, "color":0..255, "boom":bool} - input for the "magic" effect
 *                    {"cmd":"solid", "color":"#RRGGBB", "flicker":bool, "sparks":bool} - input for the "solid color" effect;
 *                                                                       every field is optional, a missing one keeps its value
 *                    {"cmd":"paint", "op":"clear"}                     - make the whole picture of the "paint" effect black
 * The state is sent to every client after any change; a change of "solid" is sent SOLID_NOTIFY_MS after the last one of a series.
 * Every client is pinged (WebSocket ping frames) and disconnected if it does not answer, see WS_PING_INTERVAL_MS.
 *
 * Painting (docs/mapping.md, section 9.5). The colors of the picture come as binary messages, the only ones of the protocol:
 * byte 0x50, then 5 bytes for every LED that has changed: number (u16, little-endian), r, g, b; see src/paint.h. The colors are
 * kept whatever effect plays and show at once if it is "paint" (105). They are not answered and not told to the other clients;
 * the whole picture is at GET /api/paint. When the colors were not taken, their sender gets
 * Server -> client:  {"type":"paint", "error":"format"|"nostrip"|"memory"}
 *
 * LED mapping mode (docs/mapping.md, section 2.1, is the reference). While it is on, "anim" of the state is 103, "mapping" is
 * true and the strip shows what the frame commands say. Unlike the commands above, each of these is answered, to its sender only:
 * Client -> server:  {"cmd":"map", "op":"begin"}                       - enter the mode and become its owner
 *                    {"cmd":"map", "op":"frame", "seq":N, "level":0..255, "mask":"<base64>"} - light the LEDs of the mask, the others off
 *                    {"cmd":"map", "op":"hold"}                        - keep the mode on without changing the strip
 *                    {"cmd":"map", "op":"end"}                         - leave the mode
 * Server -> client:  {"type":"map", "op":"begin", "ok":true, "leds":N, "maxLevel":N, "showMs":N, "timeoutMs":N}
 *                    {"type":"map", "op":"begin", "ok":false, "error":"ota"|"nostrip"}
 *                    {"type":"map", "op":"frame", "seq":N, "ok":true}  - sent when the strip driver has taken the frame;
 *                                                                       "showMs" later every LED shows it
 *                    {"type":"map", "op":"frame", "seq":N, "ok":false, "error":"inactive"|"owner"|"mask"}
 *                    {"type":"map", "op":"hold", "ok":true}
 *                    {"type":"map", "op":"hold"|"end", "ok":false, "error":"inactive"|"owner"}
 *                    {"type":"map", "op":"end", "reason":"client"|"timeout"|"player"|"preempted"|"settings"}
 *                    {"type":"map", "ok":false, "error":"op"}          - unknown "op"
 * "mask" is base64 of ceil(leds / 8) bytes, LED i is bit (i & 7) of byte (i >> 3); a mask of another length is the error "mask".
 * "level" is R = G = B of the lit LEDs, without the gamma table; above "maxLevel" (the configured brightness) it is cut to it.
 * The owner is the client that sent "begin". "begin" of another client takes the mode over, and the previous owner gets "end" with
 * the reason "preempted". "frame", "hold" and "end" of anybody else are the error "owner", outside the mode the error "inactive".
 * The mode ends when the owner has sent no valid command for MAP_TIMEOUT_MS ("timeout"), when anything selects an effect, turns
 * the strip off or starts OTA ("player"), when the strip settings are saved ("settings") and when the connection of the owner
 * closes. The owner gets "end" with the reason whenever the mode ends while it is connected, also when it has not asked.
 * A command may be repeated when its answer did not come: a frame is simply shown again.
 */

//sends the current state to connection num, or to all connections if num is -1
void wsNotify(int num) {
  JsonDocument doc;
  JsonObject obj = doc.to<JsonObject>();
  obj["type"] = "state";
  stateToJson(obj);
  String out;
  serializeJson(doc, out);
  if (num >= 0) {
    webSocket.sendTXT(num, out);
  } else {
    webSocket.broadcastTXT(out);
  }
}

// A web page is there, so automatic cycling is postponed ("reset" duration for any animation except start,
// which has a fixed one). The page repeats "info" every 5 s; a cycling interval shorter than WS_HOLD_MIN_MS
// would expire between two of them, so the hold is at least that long.
static void wsHoldCycling() {
  if (player.currentAnim() == ANIMATION_START_INDEX) return;
  unsigned long ms = settings.cycleMs();
  player.holdFor(ms < WS_HOLD_MIN_MS ? WS_HOLD_MIN_MS : ms);
}

// ---------- LED mapping mode ----------

// number of the client that owns the mapping mode; -1 while the mode is off, and from the moment the
// connection of the owner closes until wsRun() ends the mode, see wsMapClientGone()
static int wsMapOwner = -1;
// whether the mode was on at the last change of the player, see wsOnPlayerChange()
static bool wsMapWasOn = false;

// Formats a message on the stack and sends it to one client. Not a JsonDocument: a frame is answered up to
// 10 times a second, and the heap of an ESP8266 with a long strip has little room for churn. The format is
// a PSTR(): on ESP8266 a plain string literal takes RAM. The longest message, the answer to "begin", is
// under 100 characters.
static void wsSendf(int num, PGM_P format, ...) {
  char text[128];
  va_list args;
  va_start(args, format);
  vsnprintf_P(text, sizeof(text), format, args);
  va_end(args);
  webSocket.sendTXT((uint8_t)num, (const char*)text);
}

static void wsMapSendError(int num, const char* op, const char* error) {
  wsSendf(num, PSTR("{\"type\":\"map\",\"op\":\"%s\",\"ok\":false,\"error\":\"%s\"}"), op, error);
}

static void wsMapSendEnd(int num, const char* reason) {
  wsSendf(num, PSTR("{\"type\":\"map\",\"op\":\"end\",\"reason\":\"%s\"}"), reason);
}

// Every change of the player comes here. The mapping mode has many ways out, and all of them go through
// Player: the command of the owner and its lost connection, the watchdog, a save of the settings, and any
// input that selects an effect (web page, MQTT, button, OTA). So this is the one place that sees the mode
// begin and end, whoever did it.
static void wsOnPlayerChange() {
  bool on = player.mapping();
  if (on != wsMapWasOn) {
    wsMapWasOn = on;
    // modem sleep delays every command by up to a beacon interval; restored on the way out
    wifiSetLowLatency(on);
    if (!on && wsMapOwner >= 0) {
      // the owner learns that its frames are no longer shown, also when it has not asked for the end
      int owner = wsMapOwner;
      wsMapOwner = -1;
      wsMapSendEnd(owner, player.mapEndReason());
    }
  }
  wsNotify(-1);
}

// {"cmd":"map"}: every command is answered, see the protocol above
static void wsHandleMap(uint8_t num, JsonObjectConst msg) {
  const char* op = msg["op"] | "";

  if (strcmp(op, "begin") == 0) {
    // The sender is the owner before anything is sent: a send may find the connection of its client closed,
    // and that is reported from within the send, see wsMapClientGone(). The previous owner going at this
    // very moment must not take the mode with it, and a sender that has gone itself must not keep it.
    int previous = wsMapOwner;
    wsMapOwner = num;
    const char* refused = player.mapBegin(); // also restarts the watchdog of a mode that is on
    if (refused != nullptr) {
      wsMapOwner = previous; // refused before anything was sent
      wsMapSendError(num, op, refused);
      return;
    }
    if (previous >= 0 && previous != num) {
      // "The last explicit command wins", as for effects. Refusing would lock out an app that reconnects
      // after a WiFi glitch: its old connection stays the owner until the heartbeat drops it.
      wsMapSendEnd(previous, "preempted");
    }
    wsSendf(num,
      PSTR("{\"type\":\"map\",\"op\":\"begin\",\"ok\":true,\"leds\":%d,\"maxLevel\":%d,\"showMs\":%d,\"timeoutMs\":%d}"),
      anim.leds(), player.mapMaxLevel(), anim.directShowMs(), (int)MAP_TIMEOUT_MS);
    return;
  }

  bool isFrame = strcmp(op, "frame") == 0;
  if (!isFrame && strcmp(op, "hold") != 0 && strcmp(op, "end") != 0) {
    wsSendf(num, PSTR("{\"type\":\"map\",\"ok\":false,\"error\":\"op\"}"));
    return;
  }

  // frame, hold and end are for the owner of a mode that is on
  const char* error = nullptr;
  if (!player.mapping()) error = "inactive";
  else if (num != wsMapOwner) error = "owner";

  if (isFrame) {
    // echoed as it came, so that the client can match the answer to its command
    long seq = msg["seq"] | 0L;
    if (error == nullptr) {
      // The mask must be exactly one bit per LED (spare bits of the last byte are ignored): a mask made for
      // another number of LEDs would light the wrong ones. Anything else leaves the strip as it is.
      uint8_t mask[(MAXLEDS + 7) / 8];
      // the whole string as JSON gave it: one with "\u0000" inside is not base64, strlen() would stop there
      JsonString text = msg["mask"].as<JsonString>();
      int bytes = !text.isNull() ? b64Decode(text.c_str(), text.size(), mask, sizeof(mask)) : -1;
      int level = msg["level"] | 0;
      if (level < 0) level = 0;
      if (level > player.mapMaxLevel()) level = player.mapMaxLevel();
      if (bytes < 0 || (size_t)bytes != mapMaskBytes(anim.leds())) {
        error = "mask";
      } else if (!anim.directFrame(mask, bytes, (uint8_t)level)) {
        error = "inactive"; // the engine is not in the mode although the player is; it does not happen
      }
    }
    if (error == nullptr) {
      player.mapTouch();
      // sent after Show() has returned: the client counts "showMs" from this message
      wsSendf(num, PSTR("{\"type\":\"map\",\"op\":\"frame\",\"seq\":%ld,\"ok\":true}"), seq);
    } else {
      wsSendf(num, PSTR("{\"type\":\"map\",\"op\":\"frame\",\"seq\":%ld,\"ok\":false,\"error\":\"%s\"}"), seq, error);
    }

  } else if (error != nullptr) {
    wsMapSendError(num, op, error);

  } else if (strcmp(op, "hold") == 0) {
    player.mapTouch();
    wsSendf(num, PSTR("{\"type\":\"map\",\"op\":\"hold\",\"ok\":true}"));

  } else {
    // the answer, "end" with the reason "client", is sent by wsOnPlayerChange() like any other end
    player.mapEnd("client");
  }
}

// A connection has closed. The library reports that for slots that never became WebSocket clients too (a port
// scan, a failed handshake), so the number must be the one of the owner, which is set only while the mode is on.
// The mode is not ended here but by wsMapEndIfOwnerGone(): the library checks the connection of every client
// it is about to send to, so this may run inside a state broadcast or inside the answer to another client's
// command. Ending the mode from in there broadcasts the new state in the middle of the old one, which the
// clients further down the list then get last, and ends a mode that another client is just taking over.
// Forgetting the owner at once is enough to keep the next client of the slot from being taken for it.
static void wsMapClientGone(uint8_t num) {
  if (num == wsMapOwner) wsMapOwner = -1;
}

// The mode is on and nobody owns it: the connection of its owner has closed (nobody is left to tell), and no
// other client has taken the mode over since. Called from wsRun(), outside any send.
static void wsMapEndIfOwnerGone() {
  if (wsMapOwner < 0 && player.mapping()) player.mapEnd("client");
}

#if SUPPORT_MAP_EFFECTS
// new colors of the picture of the "paint" effect, see the protocol above
static void wsHandlePaint(uint8_t num, const uint8_t* msg, size_t len) {
  const char* error = anim.paint(msg, len);
  if (error != nullptr) {
    wsSendf(num, PSTR("{\"type\":\"paint\",\"error\":\"%s\"}"), error);
  }
}
#endif

static void wsHandleCommand(uint8_t num, JsonObjectConst msg) {
  const char* cmd = msg["cmd"] | "";

  if (strcmp(cmd, "map") == 0) {
    wsHandleMap(num, msg);

  } else if (strcmp(cmd, "info") == 0) {
    wsNotify(num);
    wsHoldCycling();

  } else if (strcmp(cmd, "set") == 0) {
    int animId = msg["anim"] | -1;
    int palInd = msg["pal"] | player.currentPalette();
    if (!isValidAnimIndex(animId) || palInd < 0 || palInd >= PALETTE_COUNT) {
      Serial.printf("WS set rejected: anim=%d, pal=%d\n", animId, palInd);
      return;
    }
    // the first "info" after this may be 5 s away; a selection that was refused (an effect that needs the LED
    // map) changes nothing, the time of the next automatic change included
    if (player.select(animId, palInd)) wsHoldCycling();

  } else if (strcmp(cmd, "enable") == 0) {
    const char* kind = msg["kind"] | "";
    int index = msg["index"] | -1;
    bool enabled = msg["enabled"] | true;
    if (strcmp(kind, "anim") == 0) {
      player.setAnimEnabled(index, enabled);
    } else if (strcmp(kind, "pal") == 0) {
      player.setPalEnabled(index, enabled);
    }
    wsNotify(-1); //clients that sent a rejected change get the real state back

  } else if (strcmp(cmd, "point") == 0) {
    if (player.currentAnim() == ANIMATION_MAGIC_INDEX) {
      int pos = msg["pos"] | 0;
      int color = msg["color"] | 0;
      bool boom = msg["boom"] | false;
      anim.setMagicParams(num, (byte)pos, (byte)color, boom);
    }

  } else if (strcmp(cmd, "solid") == 0) {
    // kept even while another effect plays: the "solid color" effect starts with it when selected
    SolidParams p = player.solid();
    JsonVariantConst color = msg["color"];
    if (!color.isNull() && !colorFromHex(color.as<const char*>(), p.color)) {
      Serial.println(F("WS solid rejected: color is not #RRGGBB"));
      return;
    }
    p.flicker = msg["flicker"] | p.flicker;
    p.sparks = msg["sparks"] | p.sparks;
    player.setSolid(p); // the clients get the new state once the changes stop coming, see SOLID_NOTIFY_MS

#if SUPPORT_MAP_EFFECTS
  } else if (strcmp(cmd, "paint") == 0) {
    if (strcmp(msg["op"] | "", "clear") == 0) anim.paintClear();
#endif

  } else {
    Serial.printf("Unknown WS command: %s\n", cmd);
  }
}

void wsRun()
{
  webSocket.loop();
  wsMapEndIfOwnerGone();
}

void webSocketEvent(uint8_t num, WStype_t type, uint8_t * payload, size_t length) {
  switch (type) {
    case WStype_DISCONNECTED:             // if the websocket is disconnected
      Serial.printf("[%u] Disconnected!\n", num);
      wsMapClientGone(num);
      break;
    case WStype_CONNECTED: {              // if a new websocket connection is established
        webSocket.resetPongMisses(num);
        IPAddress ip = webSocket.remoteIP(num);
        Serial.printf("[%u] Connected from %d.%d.%d.%d url: %s\n", num, ip[0], ip[1], ip[2], ip[3], payload);
      }
      break;
    case WStype_TEXT: {                   // if new text data is received
        JsonDocument doc;
        DeserializationError err = deserializeJson(doc, (const char*)payload, length);
        if (err) {
          Serial.printf("WS message is not JSON: %s\n", err.c_str());
        } else {
          wsHandleCommand(num, doc.as<JsonObjectConst>());
        }
      }
      break;
#if SUPPORT_MAP_EFFECTS
    case WStype_BIN:
      wsHandlePaint(num, payload, length);
      break;
#endif
    case WStype_PING:                     // the library has answered it already
    case WStype_PONG:                     // answer to a heartbeat ping, counted by the library
      break;
    default:
      Serial.printf("[%u] Unknown message type: %d", num, type);
      break;
  }
}

void wsSetup()
{
  webSocket.begin();
  // clients that have silently gone are disconnected, see WS_PING_INTERVAL_MS
  webSocket.enableHeartbeat(WS_PING_INTERVAL_MS, WS_PONG_TIMEOUT_MS, WS_PONG_MISSES);
  webSocket.onEvent(webSocketEvent);
  player.onChange(wsOnPlayerChange);
}
