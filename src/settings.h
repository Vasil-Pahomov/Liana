#ifndef SETTINGS_H
#define SETTINGS_H

#include <Arduino.h>
#include "config.h"
#include "schedule.h"

// Version of the layout of the config file, its "version" key; files from before it have none and count as 0.
// A new setting does not need a new version: a key missing in the file means the default. Raise it when what is
// already stored changes its meaning or its key, and convert the old value in upgradeConfig() (settings.cpp).
#define SETTINGS_VERSION 2

// Runtime settings, persisted as JSON in CONFIG_FILE_NAME on the flash file system, with a copy outside it that
// outlives an upload of the file system image (backup.h).
// The initializers below are the defaults; they apply to keys missing in the file.
// Changes made at runtime take effect without a restart: Player::applySettings(),
// Player::applySchedule() and mqttApplySettings().
struct Settings {
    int leds = 100;          // number of LEDs in the strip, 1..MAXLEDS
    int neofeature = 0;      // color order of the strip, see NeoPixelType in NeoPixelWrapper.h

    // how long an effect/palette plays before random cycling changes it, CYCLE_SECONDS_MIN..CYCLE_SECONDS_MAX
    int cycleSeconds = CYCLE_SECONDS;

    // MQTT client; empty host disables MQTT
    String mqttHost;
    int mqttPort = 0;
    String mqttClientId;
    String mqttLogin;
    String mqttPass;
    String mqttTopic;

    // The daily schedule: when the garland is on, how bright, and what takes part in random cycling. Always valid
    // (scheduleRepair()). What is changed at runtime by hand or over MQTT does not get here, except for the effects
    // and the palettes excluded on the main page (Player::setAnimEnabled(), setPalEnabled()).
    Schedule schedule = scheduleOfNight(ScheduleInterval(), DAY_BRIGHTNESS, NIGHT_MODE_ENABLED != 0,
        NIGHT_START_MINUTE, NIGHT_END_MINUTE, NIGHT_ANIMATION_INDEX, NIGHT_BRIGHTNESS);

    // clamps all fields to valid ranges; returns whether the schedule was right as it was
    bool validate();
    // reads the file; on any error keeps the defaults and returns false
    bool load();
    // the same from a config file that is in memory
    bool loadFrom(const char* json, size_t size);
    // validates and writes the file (through a temporary copy, so a failed write keeps the old file);
    // returns false when the file could not be written; updates the copy (backup.h) as well
    bool save();

    unsigned long cycleMs() const { return (unsigned long)cycleSeconds * 1000UL; }

    // value of a setting by its JSON key, for {{key}} placeholders in pages; "" for unknown keys
    String get(const String& key) const;
};

extern Settings settings;

#endif
