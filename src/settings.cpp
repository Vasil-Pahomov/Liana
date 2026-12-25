#include <ArduinoJson.h>
#include "backup.h"
#include "fs_compat.h"
#include "settings.h"
#include "palette.h"
#include "effects.h"
#include "time_of_day.h"

Settings settings;

// integer value of a JSON field; older config files stored numbers as strings
static int intOr(JsonVariantConst v, int def) {
    if (v.is<int>()) return v.as<int>();
    if (v.is<const char*>()) {
        const char* s = v.as<const char*>();
        if (s != nullptr && *s != '\0') return atoi(s);
    }
    return def;
}

static String stringOr(JsonVariantConst v, const char* def) {
    const char* s = v | def;
    return String(s);
}

// time of day stored as "HH:MM"
static int timeOr(JsonVariantConst v, int def) {
    if (!v.is<const char*>()) return def;
    int t = parseTimeOfDay(v.as<const char*>());
    return t >= 0 ? t : def;
}

static String timeString(int minutes) {
    char buf[6];
    formatTimeOfDay(minutes, buf);
    return String(buf);
}

// a whole hour under its old key becomes "HH:MM" under the new one, unless that is there already
static void upgradeHour(JsonDocument& doc, const char* oldKey, const char* key) {
    int hour = intOr(doc[oldKey], -1);
    if (hour >= 0 && hour <= 23 && !doc[key].is<const char*>()) doc[key] = timeString(hour * 60);
}

// An interval is an array to keep the file short, as its copy shares 4 KB with the LED map (backup.h):
// ["HH:MM" it starts at, on, brightness, disabledAnims, disabledPals]
static void scheduleToJson(const Schedule& s, JsonArray rows) {
    for (int i = 0; i < s.count; i++) {
        const ScheduleInterval& row = s.at[i];
        JsonArray a = rows.add<JsonArray>();
        a.add(timeString(row.start));
        a.add(row.on ? 1 : 0);
        a.add(row.brightness);
        a.add(row.disabledAnims);
        a.add(row.disabledPals);
    }
}

// Whatever is wrong in it is put right by validate()
static Schedule scheduleFromJson(JsonArrayConst rows) {
    Schedule s = {};
    for (JsonVariantConst a : rows) {
        if (s.count == SCHEDULE_MAX) break;
        ScheduleInterval& row = s.at[s.count++];
        row.start = (int16_t)timeOr(a[0], -1);
        row.on = intOr(a[1], 1) != 0;
        row.brightness = (uint8_t)constrain(intOr(a[2], DAY_BRIGHTNESS), 1, 255);
        row.disabledAnims = (uint32_t)intOr(a[3], 0);
        row.disabledPals = (uint16_t)intOr(a[4], 0);
    }
    return s;
}

// Before version 3 the masks of the effects were 16 bits wide, for the effects 0..15. An interval that played
// one of them alone goes on doing so: it gets the bits of the effects that have come since (scheduleSeal()).
static void upgradeMasks(JsonDocument& doc) {
    for (JsonVariant row : doc["schedule"].as<JsonArray>()) {
        if (row.size() > 3) row[3] = scheduleSeal((uint32_t)intOr(row[3], 0) & 0xFFFF, 16);
    }
}

// Before version 2 there were one brightness, one set of effects and palettes, and the night mode
static void upgradeNight(JsonDocument& doc) {
    int brightness = intOr(doc["brightness"], DAY_BRIGHTNESS);
    if (brightness < 0 || brightness > 255) brightness = DAY_BRIGHTNESS;
    ScheduleInterval day = {};
    day.disabledAnims = (uint16_t)intOr(doc["disabledAnims"], 0); // 16 bits then, see upgradeMasks()
    day.disabledPals = (uint16_t)intOr(doc["disabledPals"], 0);

    int nightAnim = intOr(doc["nightAnim"], NIGHT_ANIMATION_INDEX);
    // Not one this build has no effect for: nothing could ever play it. One that waits for the LED map is kept,
    // the player finds a stand-in meanwhile.
    if (nightAnim <= ANIMATION_START_INDEX || nightAnim >= ANIM_COUNT || findEffect(nightAnim) == nullptr) {
        nightAnim = NIGHT_ANIMATION_INDEX;
    }
    int nightBrightness = intOr(doc["nightBrightness"], NIGHT_BRIGHTNESS);
    if (nightBrightness < 0 || nightBrightness > 255) nightBrightness = NIGHT_BRIGHTNESS;

    Schedule s = scheduleOfNight(day, brightness, intOr(doc["nightEnabled"], NIGHT_MODE_ENABLED) != 0,
        timeOr(doc["nightStart"], NIGHT_START_MINUTE), timeOr(doc["nightEnd"], NIGHT_END_MINUTE),
        nightAnim, nightBrightness);
    scheduleToJson(s, doc["schedule"].to<JsonArray>());
}

// Brings an older config file to the layout of SETTINGS_VERSION, one version after another. The file itself gets
// it with the next save.
static void upgradeConfig(JsonDocument& doc) {
    int version = intOr(doc["version"], 0);
    if (version < 1) {
        upgradeHour(doc, "nightStartHour", "nightStart");
        upgradeHour(doc, "nightEndHour", "nightEnd");
    }
    if (version < 2) upgradeNight(doc);
    if (version < 3) upgradeMasks(doc);
    // written by a newer firmware: the keys known here are read, the rest is lost with the next save
    if (version > SETTINGS_VERSION) Serial.printf(PSTR("Config is of a newer version: %d\n"), version);
}

bool Settings::validate() {
    if (leds > MAXLEDS || leds <= 0) leds = 100;
    if (neofeature > 255 || neofeature < 0) neofeature = 0;
    if (cycleSeconds < CYCLE_SECONDS_MIN || cycleSeconds > CYCLE_SECONDS_MAX) cycleSeconds = CYCLE_SECONDS;
    if (mqttPort < 0 || mqttPort > 65535) mqttPort = 0;
    // The start animation (0) is not cycled, so an interval must have another one that is in this build
    // (SUPPORT_MAP_EFFECTS). One that waits for the LED map will do: Player::cycleMask() finds a stand-in meanwhile.
    uint32_t anims = 0;
    for (int id = ANIMATION_START_INDEX + 1; id < ANIM_COUNT; id++) {
        if (findEffect(id) != nullptr) anims |= (uint32_t)1 << id;
    }
    return scheduleRepair(schedule, anims, (uint16_t)((1u << PALETTE_COUNT) - 1), ANIM_COUNT);
}

// takes over a config file that has been parsed; on an error the settings stay as they are, only validated
static bool takeConfig(Settings& s, JsonDocument& doc, DeserializationError error) {
    if (error) {
        Serial.print(F("Config read error: ")); Serial.println(error.f_str());
        s.validate();
        return false;
    }
    upgradeConfig(doc);

    s.leds = intOr(doc["leds"], s.leds);
    s.neofeature = intOr(doc["neofeature"], s.neofeature);
    s.cycleSeconds = intOr(doc["cycleSeconds"], s.cycleSeconds);

    if (doc["schedule"].is<JsonArrayConst>()) s.schedule = scheduleFromJson(doc["schedule"]);

    s.mqttHost = stringOr(doc["mqttHost"], "");
    s.mqttPort = intOr(doc["mqttPort"], s.mqttPort);
    s.mqttClientId = stringOr(doc["mqttClientId"], "");
    s.mqttLogin = stringOr(doc["mqttLogin"], "");
    s.mqttPass = stringOr(doc["mqttPass"], "");
    s.mqttTopic = stringOr(doc["mqttTopic"], "");

    s.validate();
    Serial.println(F("Config loaded"));
    return true;
}

bool Settings::loadFrom(const char* json, size_t size) {
    JsonDocument doc;
    DeserializationError error = deserializeJson(doc, json, size);
    return takeConfig(*this, doc, error);
}

bool Settings::load() {
    File file = LIANA_FS.open(CONFIG_FILE_NAME, "r");
    if (!file) {
        Serial.println(F("Config file not found, using defaults"));
        validate();
        return false;
    }
    JsonDocument doc;
    DeserializationError error = deserializeJson(doc, file);
    file.close();
    return takeConfig(*this, doc, error);
}

bool Settings::save() {
    validate();

    JsonDocument doc;
    doc["version"] = SETTINGS_VERSION;
    doc["leds"] = leds;
    doc["neofeature"] = neofeature;
    doc["cycleSeconds"] = cycleSeconds;
    scheduleToJson(schedule, doc["schedule"].to<JsonArray>());
    doc["mqttHost"] = mqttHost;
    doc["mqttPort"] = mqttPort;
    doc["mqttClientId"] = mqttClientId;
    doc["mqttLogin"] = mqttLogin;
    doc["mqttPass"] = mqttPass;
    doc["mqttTopic"] = mqttTopic;

    // written to a temporary file that then replaces the config, so that a power loss or a full flash
    // while writing leaves the previous config intact rather than a truncated one; a temporary file left
    // by a power loss is simply overwritten by the next save
    File file = LIANA_FS.open(CONFIG_TMP_FILE_NAME, "w");
    if (!file) {
        Serial.println(F("Failed to create config file"));
        return false;
    }
    size_t expected = measureJson(doc);
    bool ok = serializeJson(doc, file) == expected;
    file.close();
    if (!ok) {
        Serial.println(F("Failed to write config file"));
        LIANA_FS.remove(CONFIG_TMP_FILE_NAME);
        return false;
    }

    // LittleFS (lfs_rename, on both platforms) replaces an existing file atomically: afterwards there is
    // either the old config or the new one. A failure here is a file system error, the old file stays.
    if (!LIANA_FS.rename(CONFIG_TMP_FILE_NAME, CONFIG_FILE_NAME)) {
        Serial.println(F("Failed to replace config file"));
        LIANA_FS.remove(CONFIG_TMP_FILE_NAME);
        return false;
    }
    backupUpdate();
    return true;
}

String Settings::get(const String& key) const {
    if (key == "leds") return String(leds);
    if (key == "neofeature") return String(neofeature);
    if (key == "cycleSeconds") return String(cycleSeconds);
    if (key == "mqttHost") return mqttHost;
    if (key == "mqttPort") return mqttPort > 0 ? String(mqttPort) : String();
    if (key == "mqttClientId") return mqttClientId;
    if (key == "mqttLogin") return mqttLogin;
    if (key == "mqttPass") return mqttPass;
    if (key == "mqttTopic") return mqttTopic;
    return String();
}
