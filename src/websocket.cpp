#include <utility>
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

LianaWsServer webSocket(81);

/* Messages are JSON objects.
 * Server -> client:  {"type":"state", "anim":N, "pal":N, "on":bool, "disabledAnims":mask, "disabledPals":mask, "brightness":N, "night":bool, "ledsOk":bool, "restarting":bool,
 *                     "solid":{"color":"#RRGGBB", "flicker":bool, "sparks":bool}}
 * Client -> server:  {"cmd":"info"}                                   - request the state; also postpones automatic cycling
 *                    {"cmd":"set", "anim":N, "pal":N}                  - select effect and palette (anim 255 = off)
 *                    {"cmd":"enable", "kind":"anim"|"pal", "index":N, "enabled":bool}
 *                    {"cmd":"point", "pos":0..255, "color":0..255, "boom":bool} - input for the "magic" effect
 *                    {"cmd":"solid", "color":"#RRGGBB", "flicker":bool, "sparks":bool} - input for the "solid color" effect;
 *                                                                       every field is optional, a missing one keeps its value
 * The state is sent to every client after any change; a change of "solid" is sent SOLID_NOTIFY_MS after the last one of a series.
 * Every client is pinged (WebSocket ping frames) and disconnected if it does not answer, see WS_PING_INTERVAL_MS.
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

static void wsHandleCommand(uint8_t num, JsonObjectConst msg) {
  const char* cmd = msg["cmd"] | "";

  if (strcmp(cmd, "info") == 0) {
    wsNotify(num);
    wsHoldCycling();

  } else if (strcmp(cmd, "set") == 0) {
    int animId = msg["anim"] | -1;
    int palInd = msg["pal"] | player.currentPalette();
    if (!isValidAnimIndex(animId) || palInd < 0 || palInd >= PALETTE_COUNT) {
      Serial.printf("WS set rejected: anim=%d, pal=%d\n", animId, palInd);
      return;
    }
    player.select(animId, palInd);
    wsHoldCycling(); // the first "info" after this may be 5 s away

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

  } else {
    Serial.printf("Unknown WS command: %s\n", cmd);
  }
}

void wsRun()
{
  webSocket.loop();
}

void webSocketEvent(uint8_t num, WStype_t type, uint8_t * payload, size_t length) {
  switch (type) {
    case WStype_DISCONNECTED:             // if the websocket is disconnected
      Serial.printf("[%u] Disconnected!\n", num);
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
  player.onChange([]() { wsNotify(-1); });
}
