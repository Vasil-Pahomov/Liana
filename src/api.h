#ifndef API_H
#define API_H

#include <ArduinoJson.h>

// JSON views shared by the HTTP API (/api/state, /api/catalog, /api/info) and the WebSocket "state" message

// current player state: anim, pal, on, disabledAnims, disabledPals, brightness (of the strip now), night,
// ledsOk (false: not enough memory for the strip, nothing plays), restarting (a restart that applies
// the settings is scheduled; the strip is stopped on purpose until then), mapping (the LED mapping mode
// is on; anim is ANIMATION_MAP_INDEX then), mapUsable (the effects have the positions of the LEDs from the
// stored LED map), solid: {color, flicker, sparks} (the input of the "solid color" effect)
void stateToJson(JsonObject obj);

// Effects and palettes with ids, names, UI titles and palette colors; of an effect also kind, cyclable and
// needsMap (it can be selected only while mapUsable of the state is true, and a cyclable one takes part in
// cycling only then). A unit that has no LED map and no room for one leaves the effects with needsMap out,
// and a build with SUPPORT_MAP_EFFECTS=0 has none. The titles are in one language, Russian or English.
void catalogToJson(JsonObject obj, bool english);

// What the LED mapper app asks before anything else (docs/mapping.md 2.2): device ("liana"), api, name (the
// host name), fw, leds, maxLeds, brightness (the configured one: the highest level of a mapping frame), ws
// (the WebSocket port), mapping, map: {present, count, maxCount, usable (as mapUsable of the state)}.
// Firmware without the mapping mode does not answer 200 to this URL, which is how the app tells.
void infoToJson(JsonObject obj);

#endif
