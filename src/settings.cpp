#include <ArduinoJson.h>
#include "backup.h"
#include "fs_compat.h"
#include "settings.h"
#include "palette.h"
#include "effects.h"
#include "enable_mask.h"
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

// Brings an older config file to the layout of SETTINGS_VERSION, one version after another. The file itself gets
// it with the next save.
static void upgradeConfig(JsonDocument& doc) {
    int version = intOr(doc["version"], 0);
    if (version < 1) {
        upgradeHour(doc, "nightStartHour", "nightStart");
        upgradeHour(doc, "nightEndHour", "nightEnd");
    }
    // written by a newer firmware: the keys known here are read, the rest is lost with the next save
    if (version > SETTINGS_VERSION) Serial.printf(PSTR("Config is of a newer version: %d\n"), version);
}

void Settings::validate() {
    if (leds > MAXLEDS || leds <= 0) leds = 100;
    if (brightness > 255 || brightness < 0) brightness = 100;
    if (neofeature > 255 || neofeature < 0) neofeature = 0;
    if (cycleSeconds < CYCLE_SECONDS_MIN || cycleSeconds > CYCLE_SECONDS_MAX) cycleSeconds = CYCLE_SECONDS;
    if (mqttPort < 0 || mqttPort > 65535) mqttPort = 0;
    if (nightStart < 0 || nightStart >= MINUTES_PER_DAY) nightStart = NIGHT_START_MINUTE;
    if (nightEnd < 0 || nightEnd >= MINUTES_PER_DAY) nightEnd = NIGHT_END_MINUTE;
    // The start animation (0) is not a night effect: it lasts START_ANIMATION_MS and is never cycled.
    // Nor is an id this build has no effect for (SUPPORT_MAP_EFFECTS): nothing could ever play it.
    // An effect that waits for the LED map is kept: Player::nightAnim() finds a stand-in meanwhile.
    if (nightAnim <= ANIMATION_START_INDEX || nightAnim >= ANIM_COUNT || findEffect(nightAnim) == nullptr) {
        nightAnim = NIGHT_ANIMATION_INDEX;
    }
    if (nightBrightness < 0 || nightBrightness > 255) nightBrightness = NIGHT_BRIGHTNESS;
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
    s.brightness = intOr(doc["brightness"], s.brightness);
    s.neofeature = intOr(doc["neofeature"], s.neofeature);
    s.cycleSeconds = intOr(doc["cycleSeconds"], s.cycleSeconds);

    s.disabledAnims = (uint16_t)intOr(doc["disabledAnims"], s.disabledAnims);
    s.disabledPals = (uint16_t)intOr(doc["disabledPals"], s.disabledPals);

    s.mqttHost = stringOr(doc["mqttHost"], "");
    s.mqttPort = intOr(doc["mqttPort"], s.mqttPort);
    s.mqttClientId = stringOr(doc["mqttClientId"], "");
    s.mqttLogin = stringOr(doc["mqttLogin"], "");
    s.mqttPass = stringOr(doc["mqttPass"], "");
    s.mqttTopic = stringOr(doc["mqttTopic"], "");

    s.nightEnabled = intOr(doc["nightEnabled"], s.nightEnabled ? 1 : 0) != 0;
    s.nightStart = timeOr(doc["nightStart"], s.nightStart);
    s.nightEnd = timeOr(doc["nightEnd"], s.nightEnd);
    s.nightAnim = intOr(doc["nightAnim"], s.nightAnim);
    s.nightBrightness = intOr(doc["nightBrightness"], s.nightBrightness);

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
    doc["brightness"] = brightness;
    doc["neofeature"] = neofeature;
    doc["cycleSeconds"] = cycleSeconds;
    doc["disabledAnims"] = disabledAnims;
    doc["disabledPals"] = disabledPals;
    doc["mqttHost"] = mqttHost;
    doc["mqttPort"] = mqttPort;
    doc["mqttClientId"] = mqttClientId;
    doc["mqttLogin"] = mqttLogin;
    doc["mqttPass"] = mqttPass;
    doc["mqttTopic"] = mqttTopic;
    doc["nightEnabled"] = nightEnabled ? 1 : 0;
    doc["nightStart"] = timeString(nightStart);
    doc["nightEnd"] = timeString(nightEnd);
    doc["nightAnim"] = nightAnim;
    doc["nightBrightness"] = nightBrightness;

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

int Settings::enabledPalsCount() const { return enabledCount(disabledPals, PALETTE_COUNT); }

bool Settings::isPalEnabled(int index) const { return isEnabled(disabledPals, index, PALETTE_COUNT); }

void Settings::setAnimEnabled(int id, bool enabled) { disabledAnims = withEnabled(disabledAnims, id, ANIM_COUNT, enabled); }
void Settings::setPalEnabled(int index, bool enabled) { disabledPals = withEnabled(disabledPals, index, PALETTE_COUNT, enabled); }

String Settings::get(const String& key) const {
    if (key == "leds") return String(leds);
    if (key == "brightness") return String(brightness);
    if (key == "neofeature") return String(neofeature);
    if (key == "cycleSeconds") return String(cycleSeconds);
    if (key == "mqttHost") return mqttHost;
    if (key == "mqttPort") return mqttPort > 0 ? String(mqttPort) : String();
    if (key == "mqttClientId") return mqttClientId;
    if (key == "mqttLogin") return mqttLogin;
    if (key == "mqttPass") return mqttPass;
    if (key == "mqttTopic") return mqttTopic;
    if (key == "nightEnabled") return String(nightEnabled ? 1 : 0);
    if (key == "nightStart") return timeString(nightStart);
    if (key == "nightEnd") return timeString(nightEnd);
    if (key == "nightAnim") return String(nightAnim);
    if (key == "nightBrightness") return String(nightBrightness);
    return String();
}
