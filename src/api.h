#ifndef API_H
#define API_H

#include <ArduinoJson.h>
#include "schedule.h"

// JSON views shared by the HTTP API (/api/state, /api/catalog, /api/schedule, /api/info) and the WebSocket "state" message

// current player state: anim, pal, on, disabledAnims, disabledPals (of the interval of the schedule it is now),
// brightness (of the strip now, or once it is on), interval (its index), from, to (its borders, minutes since
// midnight; neither when it is the whole day),
// ledsOk (false: not enough memory for the strip, nothing plays), restarting (a restart that applies
// the settings is scheduled; the strip is stopped on purpose until then), mapping (the LED mapping mode
// is on; anim is ANIMATION_MAP_INDEX then), mapUsable (the effects have the positions of the LEDs from the
// stored LED map), mapTree (...and by them the garland goes round a tree), solid: {color, flicker, sparks} (the
// input of the "solid color" effect)
void stateToJson(JsonObject obj);

// Effects and palettes with ids, names, UI titles and palette colors; of an effect also kind, cyclable and
// needsMap (it can be selected only while mapUsable of the state is true, and a cyclable one takes part in
// cycling only then) and, where it is true, needsTree (the same with mapTree). A unit that has no LED map and no room for one leaves the effects with needsMap out,
// and a build with SUPPORT_MAP_EFFECTS=0 has none. The titles are in one language, Russian or English.
void catalogToJson(JsonObject obj, bool english);

// The daily schedule: now (minutes since midnight, -1 while the time is not known), max (how many intervals there
// can be), intervals: [{from (minutes since midnight), on, brightness 1..255, disabledAnims, disabledPals}], ordered
// by from; an interval lasts to the start of the next one, the last one over midnight to the first. There is one
// interval, the whole day, or 2 to max.
void scheduleToJson(JsonObject obj);
// Reads the intervals of the same object, all the fields of each. false: it is not one, and `schedule` may be
// changed in part. Whether the intervals make a schedule is left to Settings::validate().
bool scheduleFromJson(JsonVariantConst doc, Schedule& schedule);

// What the LED mapper app asks before anything else (docs/mapping.md 2.2): device ("liana"), api, name (the
// host name), fw, leds, maxLeds, brightness (the highest one of the schedule: the highest level of a mapping frame), ws
// (the WebSocket port), mapping, map: {present, count, maxCount, usable (as mapUsable of the state)}.
// Firmware without the mapping mode does not answer 200 to this URL, which is how the app tells.
void infoToJson(JsonObject obj);

#endif
