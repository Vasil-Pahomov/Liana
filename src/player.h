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
    bool mapping;           // the LED mapping mode is on (anim is ANIMATION_MAP_INDEX then)
    bool mapUsable;         // the effects have the positions of the LEDs from the stored LED map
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

    // explicit selection (any registered effect id but the mapping mode, a palette index); keeps playing for
    // a full interval. Ends the mapping mode if it is on (reason "player"): the last explicit command wins.
    // An effect that is not available() is not selected: nothing changes. Returns whether the effect was selected.
    // The painted picture (ANIMATION_PAINT_INDEX) outlives the interval: cycling never replaces it. At night it
    // gives way to the night effect like any other effect chosen by hand.
    bool select(int animId, int palInd);
    // Whether the effect can play now: it is registered, and if it draws by the positions of the LEDs
    // (EffectInfo::needsMap), the engine has them from the stored LED map. A map that has just been stored or
    // removed counts from the next tick() or select().
    // The player never picks an effect that is not available by itself: random cycling skips it, and at night
    // NIGHT_ANIMATION_INDEX plays in place of a night effect that waits for the map (and gives way to it as
    // soon as the map is there). When nothing the user has left in cycling can play, NIGHT_ANIMATION_INDEX
    // plays alone.
    bool available(int animId) const;
    // during the mapping mode the palette is only remembered for the effect that follows it
    void setPalette(int palInd);
    void turnOn();
    void turnOff();
    bool isOn() const;

    // postpones the next automatic change by the given time; the watchdog of the mapping mode is not touched
    void holdFor(unsigned long ms);

    // --- LED mapping mode (docs/mapping.md): the "map" stub is the current effect, the engine draws nothing
    // and the pixels are set with Anim::directFrame(). Who may send frames is the business of the caller
    // (src/websocket.cpp); here is what plays before and after, and the watchdog. ---

    // Enters the mode, remembering what was playing, and starts the watchdog; harmless when the mode is on
    // already. Returns nullptr, or why the mode cannot begin: "ota" (a firmware update is running or awaited:
    // the OTA effect is current), "nostrip" (no memory for the strip, or it is stopped until a restart),
    // "dark" (the configured brightness is 0, so no level would light a LED).
    const char* mapBegin();
    // restarts the watchdog: the mode ends MAP_TIMEOUT_MS after the last call
    void mapTouch();
    // Leaves the mode: the effect that was playing returns (the night effect if the night has begun meanwhile,
    // "off" if the strip was off, another one if it needs a LED map that is gone), fading in from black. `reason` must be a string literal: "client",
    // "timeout", "settings". Does nothing outside the mode.
    void mapEnd(const char* reason);
    bool mapping() const { return animInd == ANIMATION_MAP_INDEX; }
    // The highest level of a frame, the configured brightness: a pixel is never brighter than solid white is
    // at that brightness. It limits one pixel, not the current of the supply, which is the business of the app.
    int mapMaxLevel() const;
    // why the mode ended the last time: "client", "timeout", "settings", or "player" (another input selected
    // an effect, switched the strip off or started OTA); "" if it has never been on
    const char* mapEndReason() const { return lastMapEnd; }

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

    // Excluding effects/palettes from random cycling, persisted. The last enabled one cannot be disabled;
    // of the effects that is the last one that is enabled and can play now (the start animation does not
    // count: it is not cycled).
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
    // a new night window is checked at once, a new night effect replaces the old one if it is playing (as
    // does the one the night gets when the new strip brings the stored LED map into use or out of it), and
    // a new cycling interval counts from now. `before` is a copy of the settings taken before the change.
    // The LED mapping mode, if it is on, ends first (reason "settings").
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

    // Mapping mode. Its watchdog is not `deadline`: an open web page postpones that one every 5 s ("info"),
    // and so do MQTT "duration=" and a new cycling interval, which would keep an abandoned mode on for ever.
    unsigned long mapDeadline = 0;        // millis() when the mode ends unless mapTouch() comes first
    int mapPrevAnim = ANIMATION_START_INDEX; // what was playing when the mode began
    bool mapPrevNight = false;            // whether it was night then
    const char* lastMapEnd = "";          // see mapEndReason()

    unsigned geoVersion = 0;      // ledmapVersion() of the stored LED map the engine has read

    ChangeHandler changeHandler;

    // Brings the engine in line with the stored LED map when that has been replaced or removed since the
    // engine read it: the positions are read anew, and a current effect that needs the map starts over on
    // them or, when there is no usable map any more, gives way to fallbackAnim(). The night effect that is
    // playing gives way to the one the night has now, see nightAnim(). Notifies if anything was read.
    void syncGeometry();
    // bit set: the effect 1..ANIM_COUNT-1 cannot play now, see available()
    uint16_t unavailableMask() const;
    // The mask random cycling goes by: the effects the user has excluded and those that cannot play now.
    // When that leaves none, NIGHT_ANIMATION_INDEX alone (cyclingMask() in cycling.h).
    uint16_t cycleMask() const;
    // a random effect of cycleMask() other than `exclude` (-1: any); -1 when there is none
    int pickAnim(int exclude) const;
    // what plays at night: settings.nightAnim, or NIGHT_ANIMATION_INDEX while that one cannot play
    int nightAnim() const;
    // what plays in place of an effect that cannot: the night effect at night, otherwise a random effect
    // of cycleMask()
    int fallbackAnim() const;

    void start(int animId, int palInd);   // makes the effect current for a full interval, see select()
    void apply();                 // pushes animInd/paletteInd to the engine and notifies
    void notify();
    void setOutputBrightness(int brightness); // to the engine, without notifying
    void pickNext();              // changes either the effect or the palette at random
    void nightModeUpdate();
    void setNight(bool night);
};

extern Player player;

#endif
