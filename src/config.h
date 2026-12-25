#ifndef CONFIG_H
#define CONFIG_H

// Compile-time configuration. Every value guarded by #ifndef can be overridden with a build flag,
// e.g. build_flags = -DSUPPORT_BUTTON=1 -DBUTTON_ON_OFF_PIN=5 in platformio_local.ini.
// Runtime settings (number of LEDs, cycling interval, MQTT, daily schedule) live in settings.h / config.json.

#define CONFIG_FILE_NAME "/config.json"
#define CONFIG_TMP_FILE_NAME CONFIG_FILE_NAME ".tmp" // written first, then renamed over CONFIG_FILE_NAME

// --------------
// Hardware config
// --------------
// -DSUPPORT_BUTTON=1 if you have an on/off button
#ifndef BUTTON_ON_OFF_PIN
#define BUTTON_ON_OFF_PIN 21
#endif

// -DSUPPORT_LED_ON_OFF=1 if you have an indicator LED
#ifndef LED_ON_OFF_PIN
#define LED_ON_OFF_PIN 2
#endif

// data pin of the strip
#ifndef LED_PIN
  #if defined(ESP8266)
  #define LED_PIN 2
  #elif defined(ESP32)
  #define LED_PIN 14
  #else
  #error "Unsupported board class"
  #endif
#endif

// --------------
// Animation config
// --------------
// Number of regular animations (indices 0..ANIM_COUNT-1); 0 is the start animation, 1..ANIM_COUNT-1 are cycled
// randomly. Not every index has an effect (see SUPPORT_MAP_EFFECTS), and not every effect can play at every
// moment (EffectInfo::needsMap, needsTree): Player::available() tells. At most 31: the masks of the effects
// excluded from cycling are 32 bits wide, and the API takes one as an int.
#define ANIM_COUNT 17
// The effects that draw by the positions of the LEDs from the stored LED map (docs/mapping.md, section 9):
// regular effects 10..16, the map test, ANIMATION_MAPTEST_INDEX, and painting on the 3D model,
// ANIMATION_PAINT_INDEX, with its commands and GET /api/paint. 0 leaves them out of the firmware; their
// ids stay reserved and are unknown to such a unit. Tested by its value, unlike the SUPPORT_* flags above.
// It is 0 for esp01s, whose file system has no room for a LED map: set in platformio.ini, [env:esp01s].
#ifndef SUPPORT_MAP_EFFECTS
#define SUPPORT_MAP_EFFECTS 1
#endif
// how long an effect/palette plays before random cycling changes it; runtime value is cycleSeconds in config.json
#define CYCLE_SECONDS 30
#define CYCLE_SECONDS_MIN 5
#define CYCLE_SECONDS_MAX 3600
#define START_ANIMATION_MS 10000 // the start animation has a fixed duration, msec

#define MAXLEDS 1024 // maximum number of LEDs in the strip (buffers are allocated for the configured number)

#define FRAME_MS 20 // frame period, ms; all effects are tuned to it
#define TRANSITION_MS 1000 // crossfade time between animations, ms; both animations run during it

// special animation indices (outside 0..ANIM_COUNT-1)
#define ANIMATION_MAGIC_INDEX 100
#define ANIMATION_OTA_INDEX 101
#define ANIMATION_SOLID_INDEX 102
#define ANIMATION_MAP_INDEX 103 // LED mapping mode: the effect is a stub, see below
#define ANIMATION_MAPTEST_INDEX 104 // shows the stored LED map on the garland, see src/anim_maptest.cpp; SUPPORT_MAP_EFFECTS
#define ANIMATION_PAINT_INDEX 105 // the picture painted on the 3D model (data/paint.htm), see src/anim_paint.cpp; SUPPORT_MAP_EFFECTS

// LED mapping mode (docs/mapping.md): the companion app shows binary patterns on the strip through the unit and
// films them to find the position of every LED. It is entered and driven over WebSocket ({"cmd":"map"}),
// never selected like an effect; while it is on, the engine draws nothing.
// The mode ends by itself when its owner has sent no valid command for this long, ms: the app may crash or
// walk out of WiFi range with the strip showing a pattern
#define MAP_TIMEOUT_MS 15000
// the map of LED positions the app stores in the unit (GET/POST/DELETE /api/ledmap)...
#define LEDMAP_FILE_NAME "/ledmap.bin"
// ...and the upload that is being received, renamed over the map once it is complete and valid
#define LEDMAP_TMP_FILE_NAME "/ledmap.tmp"
#define MAP_API_VERSION 1 // "api" of GET /api/info and of the mDNS service

// "solid color" effect: the color and the two switches come from the web page (see EffectSolid)
#define SOLID_DEFAULT_COLOR 0xFF9020 // the color until the user picks one
#define SOLID_FADE_MS 500 // crossfade time from one color to the next, and of the flicker when it is switched, ms
// The clients are told about a new color or switch once nothing has changed for this long, ms: a finger moving
// over the color wheel sends 10 colors a second, and a state broadcast for each of them would fill the TCP send
// buffer of a client that has silently gone (it takes about 5 states) in half a second and then block loop()
#define SOLID_NOTIFY_MS 300

#define HTTP_PORT 80
#define WS_PORT 81 // the web page (data/main.js) connects to this port; the mapper app reads it from /api/info

// While a web page is open it repeats {"cmd":"info"} every 5 s, and each one postpones automatic cycling.
// The hold is never shorter than this, otherwise a short cycling interval would expire between two of them.
#define WS_HOLD_MIN_MS 15000

// WebSocket heartbeat: every client is pinged, and one that does not answer is disconnected. A client that has
// silently gone (a phone out of WiFi range) otherwise stays connected for many minutes, and every state
// broadcast blocks loop() for seconds once the TCP send buffer of such a client is full. Browsers answer pings
// by themselves. A client is gone at most WS_PING_INTERVAL_MS + WS_PONG_MISSES * WS_PONG_TIMEOUT_MS after it
// vanished; a page disconnected by mistake reconnects in a second (data/main.js). A client whose send buffer
// has filled up before a ping could be written is dropped by LianaWsServer in src/websocket.cpp instead.
#define WS_PING_INTERVAL_MS 5000
#define WS_PONG_TIMEOUT_MS 2000 // must be shorter than WS_PING_INTERVAL_MS, or a missing pong is never noticed
// Missed pongs in a row before the disconnect. Not 1: a single lost packet is retransmitted by TCP after
// 2.5-3 s, which is later than WS_PONG_TIMEOUT_MS, and the second ping gives such a client another chance.
#define WS_PONG_MISSES 2
// ESP8266: a client that has not acknowledged a single byte for this long while a message is being written to it
// is taken for gone and disconnected. loop() is blocked meanwhile, so the strip freezes for about this long,
// once per such client. A live client acknowledges within a fraction of a second.
#define WS_WRITE_TIMEOUT_MS 2000
// Characters kept of one line of the HTTP request that opens a WebSocket; the rest of a longer line is dropped.
// The headers that matter (Upgrade, Connection, Sec-WebSocket-*) are far shorter, a long one is a cookie.
// See LianaWsServer::readHeaderLine() in src/websocket.cpp.
#define WS_HEADER_LINE_MAX 512
// Bytes of that request read from one client in one pass of loop(); a browser's whole request is shorter
#define WS_HEADER_READ_MAX 1460

// 0 - start animation, 255 - off
#define POWERON_ANIMATION_ID 0
#define ANIMATION_START_INDEX 0
#define ANIMATION_OFF_INDEX 255

// brigthness animation amplitude shift. true BrA amplitude is calculated as (0..127) value shifted right by this amount
#define BRA_AMP_SHIFT 1
// brigthness animation amplitude offset
#define BRA_OFFSET (222-64)

//probability of spark when in idle plase
#define SPARK_PROB 3

// --------------
// WiFi config
// --------------
// Both names get "-" + the last 3 bytes of the unit's MAC appended, so that several units don't clash:
// the setup access point is "Liana-A1B2C3", the mDNS / DHCP host name is "liana-a1b2c3" (liana-a1b2c3.local).
#ifndef WIFI_AP_SSID
#define WIFI_AP_SSID "Liana"
#endif
#define WIFI_CONNECTION_TIMEOUT 10000  //Timeout (in milliseconds) of waiting for WiFi connection
#ifndef MDNS_NAME
#define MDNS_NAME "liana"
#endif

// --------------
// Time and schedule config
// --------------
// POSIX timezone rule; applied without network access (this one is Europe/Warsaw)
#ifndef TIMEZONE_POSIX
#define TIMEZONE_POSIX "CET-1CEST,M3.5.0,M10.5.0/3"
#endif
// The default schedule: a day with every effect and a night with one; the schedule of the unit lives in config.json.
// With -DNIGHT_MODE_ENABLED=0 the default is one interval, the whole day.
#ifndef NIGHT_MODE_ENABLED
#define NIGHT_MODE_ENABLED 1
#endif
#define DAY_BRIGHTNESS 100
#define NIGHT_START_MINUTE (21 * 60) // local time, minutes since midnight (21:00)
#define NIGHT_END_MINUTE (6 * 60)    // 06:00
// The default night effect, stars. It is also what the player falls back on when nothing else can play: when
// every effect the user has left in an interval of the schedule waits for the LED map (Player::cycleMask()). So it
// must be an effect of every build that needs no LED map. The docs name it by its title, «Звёзды» ("Stars").
#define NIGHT_ANIMATION_INDEX 5
#define NIGHT_BRIGHTNESS 50

#endif
