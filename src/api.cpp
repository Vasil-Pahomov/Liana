#include "api.h"
#include "player.h"
#include "effects.h"
#include "palette.h"
#include "config.h"
#include "settings.h"
#include "ledmap.h"
#include "liana_wifi.h"
#include "restart_later.h"

// The firmware has no version number; the date this file was compiled tells one build from another
// (a release is a clean build, so there it is the build date)
static const char FIRMWARE_ID[] = __DATE__;

// "#RRGGBB"; colorFromHex() in color.h reads it back
static String colorToHex(const Color& c)
{
    char buf[8];
    snprintf(buf, sizeof(buf), "#%02X%02X%02X", c.r, c.g, c.b);
    return String(buf);
}

void stateToJson(JsonObject obj)
{
    PlayerState s = player.state();
    obj["anim"] = s.anim;
    obj["pal"] = s.palette;
    obj["on"] = s.on;
    obj["disabledAnims"] = s.disabledAnims;
    obj["disabledPals"] = s.disabledPals;
    obj["brightness"] = s.brightness;
    obj["night"] = s.nightActive;
    obj["ledsOk"] = s.ledsOk;
    obj["restarting"] = restartPending();
    obj["mapping"] = s.mapping;
    obj["mapUsable"] = s.mapUsable;
    JsonObject solid = obj["solid"].to<JsonObject>();
    solid["color"] = colorToHex(s.solid.color);
    solid["flicker"] = s.solid.flicker;
    solid["sparks"] = s.solid.sparks;
}

static const char* effectKind(int id)
{
    if (id == ANIMATION_MAGIC_INDEX) return "magic";
    if (id == ANIMATION_SOLID_INDEX) return "solid";
    if (id == ANIMATION_PAINT_INDEX) return "paint";
    if (id == ANIMATION_OTA_INDEX) return "ota";
    // not "regular": the web page must not draw a button for the mapping mode
    if (id == ANIMATION_MAP_INDEX) return "map";
    if (id == ANIMATION_OFF_INDEX) return "off";
    return "regular";
}

void catalogToJson(JsonObject obj, bool english)
{
    // A unit that has no LED map and no room for one (docs/mapping.md, section 2.2) never gets the positions
    // of the LEDs. The effects that draw by them are left out there: nobody could ever select them. (The build
    // for esp01s has no such effects at all, SUPPORT_MAP_EFFECTS; this covers any other small file system.)
    LedmapInfo stored = ledmapInfo();
    bool mapPossible = stored.present || stored.maxCount > 0;

    JsonArray effects = obj["effects"].to<JsonArray>();
    for (int i = 0; i < EFFECT_COUNT; i++) {
        const EffectInfo& info = EFFECTS[i];
        if (info.needsMap && !mapPossible) continue;
        JsonObject e = effects.add<JsonObject>();
        e["id"] = info.id;
        e["name"] = info.name;
        e["title"] = english ? info.titleEn : info.title;
        e["kind"] = effectKind(info.id);
        // regular effects except the start one take part in random cycling (while they can play, see
        // "needsMap"), can be excluded from it by the user and can be the night effect
        e["cyclable"] = (info.id > ANIMATION_START_INDEX && info.id < ANIM_COUNT);
        // can be selected only while "mapUsable" of the state is true
        e["needsMap"] = info.needsMap;
    }

    JsonArray palettes = obj["palettes"].to<JsonArray>();
    for (int i = 0; i < PALETTE_COUNT; i++) {
        const PaletteInfo& info = PALETTES[i];
        JsonObject p = palettes.add<JsonObject>();
        p["id"] = i;
        p["name"] = info.name;
        p["title"] = english ? info.titleEn : info.title;
        JsonArray colors = p["colors"].to<JsonArray>();
        for (int c = 0; c < info.palette->numColors; c++) {
            colors.add(colorToHex(info.palette->colors[c]));
        }
    }
}

void infoToJson(JsonObject obj)
{
    obj["device"] = "liana";
    obj["api"] = MAP_API_VERSION;
    obj["name"] = deviceHostName();
    obj["fw"] = FIRMWARE_ID;
    obj["leds"] = settings.leds;
    obj["maxLeds"] = MAXLEDS;
    obj["brightness"] = settings.brightness;
    obj["ws"] = WS_PORT;
    obj["mapping"] = player.mapping();
    LedmapInfo info = ledmapInfo();
    JsonObject map = obj["map"].to<JsonObject>();
    map["present"] = info.present;
    map["count"] = info.count;
    map["maxCount"] = info.maxCount;
    // the effects have the positions of the LEDs from the stored map: it is there, it is of this strip and
    // it has coordinates (as "mapUsable" of the state)
    map["usable"] = player.state().mapUsable;
}
