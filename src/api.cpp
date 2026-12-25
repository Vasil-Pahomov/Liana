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
    // the interval of the schedule it is now, for which disabledAnims and disabledPals are; without its borders
    // when it is the whole day
    const Schedule& schedule = settings.schedule;
    obj["interval"] = s.interval;
    if (schedule.count > 1) {
        obj["from"] = schedule.at[s.interval].start;
        obj["to"] = scheduleEnd(schedule, s.interval);
    }
    obj["ledsOk"] = s.ledsOk;
    obj["restarting"] = restartPending();
    obj["mapping"] = s.mapping;
    obj["mapUsable"] = s.mapUsable;
    obj["mapTree"] = s.mapTree;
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
        // "needsMap") and can be excluded from it in every interval of the schedule
        e["cyclable"] = (info.id > ANIMATION_START_INDEX && info.id < ANIM_COUNT);
        // can be selected only while "mapUsable" of the state is true
        e["needsMap"] = info.needsMap;
        // ...and "mapTree" as well
        if (info.needsTree) e["needsTree"] = true;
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

void scheduleToJson(JsonObject obj)
{
    // the page draws the time by itself from here on
    obj["now"] = player.minuteNow();
    obj["max"] = SCHEDULE_MAX;
    JsonArray rows = obj["intervals"].to<JsonArray>();
    for (int i = 0; i < settings.schedule.count; i++) {
        const ScheduleInterval& row = settings.schedule.at[i];
        JsonObject o = rows.add<JsonObject>();
        o["from"] = row.start;
        o["on"] = row.on;
        o["brightness"] = row.brightness;
        // without the bits of the effects there are not yet (scheduleSeal()): they are of no use to a page
        o["disabledAnims"] = row.disabledAnims & (((uint32_t)1 << ANIM_COUNT) - 1);
        o["disabledPals"] = row.disabledPals;
    }
}

// an integer of the range, or false
static bool readInt(JsonVariantConst v, int min, int max, int& to)
{
    if (!v.is<int>()) return false;
    to = v.as<int>();
    return to >= min && to <= max;
}

bool scheduleFromJson(JsonVariantConst doc, Schedule& schedule)
{
    JsonArrayConst rows = doc["intervals"];
    if (rows.isNull() || rows.size() < 1 || rows.size() > SCHEDULE_MAX) return false;
    schedule.count = 0;
    for (JsonVariantConst o : rows) {
        int from, brightness, anims, pals;
        if (!readInt(o["from"], 0, MINUTES_PER_DAY - 1, from) || !o["on"].is<bool>()
            || !readInt(o["brightness"], 1, 255, brightness)
            || !readInt(o["disabledAnims"], 0, (int)(((uint32_t)1 << ANIM_COUNT) - 1), anims)
            || !readInt(o["disabledPals"], 0, 0xFFFF, pals)) return false;
        ScheduleInterval& row = schedule.at[schedule.count++];
        row.start = (int16_t)from;
        row.on = o["on"].as<bool>();
        row.brightness = (uint8_t)brightness;
        row.disabledAnims = (uint32_t)anims;
        row.disabledPals = (uint16_t)pals;
    }
    return true;
}

void infoToJson(JsonObject obj)
{
    obj["device"] = "liana";
    obj["api"] = MAP_API_VERSION;
    obj["name"] = deviceHostName();
    obj["fw"] = FIRMWARE_ID;
    obj["leds"] = settings.leds;
    obj["maxLeds"] = MAXLEDS;
    obj["brightness"] = scheduleMaxBrightness(settings.schedule);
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
