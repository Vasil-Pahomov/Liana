#ifndef PLAYER_H
#define PLAYER_H

#include <Arduino.h>
#include <functional>
#include "config.h"
#include "effects.h"

struct Settings;

// What the UI and MQTT see
struct PlayerState {
    int anim;               // current effect id; ANIMATION_OFF_INDEX when the strip is off
    int palette;
    bool on;
    uint16_t disabledAnims; // effects excluded from random cycling
    uint16_t disabledPals;
    int brightness;         // brightness of the strip now (night and MQTT included)
    bool nightActive;
    bool ledsOk;            // false when there was not enough memory for the strip and nothing plays
    SolidParams solid;      // color and switches of the "solid color" effect, whether it plays or not
};

// Owns "what is playing": the current effect and palette, the deadline of the next automatic change,
// random cycling and night mode. Every input (web, WebSocket, MQTT, button) goes through it,
// and every change is reported through onChange() so that WebSocket clients stay in sync.
class Player {
public:
    typedef std::function<void()> ChangeHandler;

    // starts the start animation with the first enabled palette; call after anim.begin()
    void begin();
    // automatic cycling and night mode; call from loop()
    void tick();

    // explicit selection (any registered effect id, a palette index); keeps playing for a full interval
    void select(int animId, int palInd);
    void setPalette(int palInd);
    void turnOn();
    void turnOff();
    bool isOn() const;

    // postpones the next automatic change by the given time
    void holdFor(unsigned long ms);

    // runtime brightness (MQTT), not persisted: settings.brightness is applied again at the next start.
    // At night it changes the night brightness until the night is over.
    void setBrightness(int brightness);
    int brightness() const { return outBrightness; }

    // color and switches of the "solid color" effect, not persisted. Applied at once (with a crossfade) if the
    // effect is playing, otherwise it starts with them when it is selected. Does not select the effect.
    // Unlike other changes it is reported through onChange() with a delay, once for a series of changes:
    // SOLID_NOTIFY_MS after the last one.
    void setSolid(const SolidParams& p);
    const SolidParams& solid() const;

    // excluding effects/palettes from random cycling, persisted; the last enabled one cannot be disabled
    void setAnimEnabled(int id, bool enabled);
    void setPalEnabled(int index, bool enabled);

    enum ApplyResult {
        APPLIED,        // everything took effect
        NEEDS_RESTART,  // the strip could not be reallocated at runtime, the engine is stopped; a restart
                        // (on a fresh heap, with the saved settings) should bring it up
        NO_MEMORY       // the engine did not fit at start with this strip either, a restart would not help
    };

    // Brings the running state in line with settings changed at runtime (the setup page), without a restart:
    // the strip is reallocated for a new number of LEDs or color order (or when it failed to start), the
    // brightness and night brightness of the form take effect at once (replacing a brightness set by MQTT),
    // a new night window is checked at once, a new night effect replaces the old one if it is playing, and
    // a new cycling interval counts from now. `before` is a copy of the settings taken before the change.
    ApplyResult applySettings(const Settings& before);

    PlayerState state() const;
    int currentAnim() const { return animInd; }
    int currentPalette() const { return paletteInd; }

    void onChange(ChangeHandler handler) { changeHandler = handler; }

private:
    int animInd = ANIMATION_START_INDEX;
    int paletteInd = 0;
    unsigned long deadline = 0;   // millis() of the next automatic change

    bool nightActive = false;
    int outBrightness = 0;        // brightness of the strip now
    int dayBrightness = 0;        // brightness outside the night: settings.brightness, or the last one set by MQTT
    unsigned long lastNightCheckMs = 0;   // millis() of the last night mode check

    bool solidDirty = false;      // the solid color input has changed and the change has not been reported yet
    unsigned long solidChangedMs = 0;     // millis() of its last change

    ChangeHandler changeHandler;

    void apply();                 // pushes animInd/paletteInd to the engine and notifies
    void notify();
    void setOutputBrightness(int brightness); // to the engine, without notifying
    void pickNext();              // changes either the effect or the palette at random
    void nightModeUpdate();
    void setNight(bool night);
};

extern Player player;

#endif
