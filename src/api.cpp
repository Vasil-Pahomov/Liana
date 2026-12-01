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
    JsonObject solid = obj["solid"].to<JsonObject>();
    solid["color"] = colorToHex(s.solid.color);
    solid["flicker"] = s.solid.flicker;
    solid["sparks"] = s.solid.sparks;
}

static const char* effectKind(int id)
{
    if (id == ANIMATION_MAGIC_INDEX) return "magic";
    if (id == ANIMATION_SOLID_INDEX) return "solid";
    if (id == ANIMATION_OTA_INDEX) return "ota";
    // not "regular": the web page must not draw a button for the mapping mode
    if (id == ANIMATION_MAP_INDEX) return "map";
    if (id == ANIMATION_OFF_INDEX) return "off";
    return "regular";
}

void catalogToJson(JsonObject obj)
{
    JsonArray effects = obj["effects"].to<JsonArray>();
    for (int i = 0; i < EFFECT_COUNT; i++) {
        const EffectInfo& info = EFFECTS[i];
        JsonObject e = effects.add<JsonObject>();
        e["id"] = info.id;
        e["name"] = info.name;
        e["title"] = info.title;
        e["kind"] = effectKind(info.id);
        // regular effects except the start one take part in random cycling and can be excluded by the user
        e["cyclable"] = (info.id > ANIMATION_START_INDEX && info.id < ANIM_COUNT);
    }

    JsonArray palettes = obj["palettes"].to<JsonArray>();
    for (int i = 0; i < PALETTE_COUNT; i++) {
        const PaletteInfo& info = PALETTES[i];
        JsonObject p = palettes.add<JsonObject>();
        p["id"] = i;
        p["name"] = info.name;
        p["title"] = info.title;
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
}
