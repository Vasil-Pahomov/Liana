#ifndef API_H
#define API_H

#include <ArduinoJson.h>

// JSON views shared by the HTTP API (/api/state, /api/catalog) and the WebSocket "state" message

// current player state: anim, pal, on, disabledAnims, disabledPals, brightness (of the strip now), night,
// ledsOk (false: not enough memory for the strip, nothing plays), restarting (a restart that applies
// the settings is scheduled; the strip is stopped on purpose until then)
void stateToJson(JsonObject obj);

// effects and palettes with ids, names, UI titles and palette colors
void catalogToJson(JsonObject obj);

#endif
