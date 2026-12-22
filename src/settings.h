#ifndef SETTINGS_H
#define SETTINGS_H

#include <Arduino.h>
#include "config.h"

// Version of the layout of the config file, its "version" key; files from before it have none and count as 0.
// A new setting does not need a new version: a key missing in the file means the default. Raise it when what is
// already stored changes its meaning or its key, and convert the old value in upgradeConfig() (settings.cpp).
#define SETTINGS_VERSION 1

// Runtime settings, persisted as JSON in CONFIG_FILE_NAME on the flash file system, with a copy outside it that
// outlives an upload of the file system image (backup.h).
// The initializers below are the defaults; they apply to keys missing in the file.
// Changes made at runtime take effect without a restart: Player::applySettings() and mqttApplySettings().
struct Settings {
    int leds = 100;          // number of LEDs in the strip, 1..MAXLEDS
    // configured (daytime) brightness, 0..255; night mode and MQTT change only the brightness of the strip
    // (Player::brightness()), never this value, so it is what the strip starts with
    int brightness = 100;
    int neofeature = 0;      // color order of the strip, see NeoPixelType in NeoPixelWrapper.h

    // how long an effect/palette plays before random cycling changes it, CYCLE_SECONDS_MIN..CYCLE_SECONDS_MAX
    int cycleSeconds = CYCLE_SECONDS;

    // bit masks of effects/palettes excluded from random cycling (bit set = excluded)
    uint16_t disabledAnims = 0;
    uint16_t disabledPals = 0;

    // MQTT client; empty host disables MQTT
    String mqttHost;
    int mqttPort = 0;
    String mqttClientId;
    String mqttLogin;
    String mqttPass;
    String mqttTopic;

    // night mode: a fixed effect with reduced brightness from nightStart till nightEnd (local time);
    // stored in config.json as "HH:MM"
    bool nightEnabled = (NIGHT_MODE_ENABLED != 0);
    int nightStart = NIGHT_START_MINUTE;   // minutes since midnight, 0..1439
    int nightEnd = NIGHT_END_MINUTE;       // minutes since midnight, 0..1439
    // A cyclable effect id, 1..ANIM_COUNT-1, that this build has an effect for. It may be one that cannot
    // play now for want of the LED map: what plays at night then is told by Player::nightAnim().
    int nightAnim = NIGHT_ANIMATION_INDEX;
    int nightBrightness = NIGHT_BRIGHTNESS;

    // clamps all fields to valid ranges
    void validate();
    // reads the file; on any error keeps the defaults and returns false
    bool load();
    // the same from a config file that is in memory
    bool loadFrom(const char* json, size_t size);
    // validates and writes the file (through a temporary copy, so a failed write keeps the old file);
    // returns false when the file could not be written; updates the copy (backup.h) as well
    bool save();

    unsigned long cycleMs() const { return (unsigned long)cycleSeconds * 1000UL; }

    // Of the effects only the mask is kept here: which of them take part in cycling depends on what can
    // play as well, and that is the business of Player (Player::setAnimEnabled(), cycleMask()).
    int enabledPalsCount() const;
    bool isPalEnabled(int index) const;
    void setAnimEnabled(int id, bool enabled);
    void setPalEnabled(int index, bool enabled);

    // value of a setting by its JSON key, for {{key}} placeholders in pages; "" for unknown keys
    String get(const String& key) const;
};

extern Settings settings;

#endif
