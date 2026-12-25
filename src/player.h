#ifndef PLAYER_H
#define PLAYER_H

#include <Arduino.h>
#include <functional>
#include "config.h"
#include "effects.h"
#include "schedule.h"

struct Settings;

// What the UI and MQTT see
struct PlayerState {
    int anim;               // current effect id; ANIMATION_OFF_INDEX when the strip is off
    int palette;
    bool on;
    int interval;           // the interval of the schedule it is now, an index into settings.schedule
    uint32_t disabledAnims; // effects this interval excludes from random cycling, bits 0..ANIM_COUNT-1
    uint16_t disabledPals;
    int brightness;         // brightness of the strip now, or once it is on (set by the schedule or by MQTT)
    bool ledsOk;            // false when there was not enough memory for the strip and nothing plays
    SolidParams solid;      // color and switches of the "solid color" effect, whether it plays or not
    bool mapping;           // the LED mapping mode is on (anim is ANIMATION_MAP_INDEX then)
    bool mapUsable;         // the effects have the positions of the LEDs from the stored LED map
    bool mapTree;           // ...and by them the garland goes round a tree (EffectInfo::needsTree)
};

// Owns "what is playing": the current effect and palette, the deadline of the next automatic change,
// random cycling and the daily schedule. Every input (web, WebSocket, MQTT, button) goes through it,
// and every change is reported through onChange() so that WebSocket clients stay in sync.
//
// The schedule (schedule.h). When a border between two intervals comes, what is playing finishes first: it ends by
// its deadline, which nothing postpones any more, one cycling interval after the border at the latest. Then the new
// interval takes effect: its brightness, on or off, and the next effect and palette out of its sets. A garland that
// is off has nothing to finish and follows the new interval at once. So whatever is chosen by hand or over MQTT (an
// effect, on/off, the brightness) lasts until the next border; what is chosen after the border while the last
// effect still finishes belongs to the new interval already.
// Until the time is known the garland goes by one of the intervals, see scheduleUntimed(). When it becomes known
// and another interval is on, that is not a border for what has been chosen by hand since the start.
class Player {
public:
    typedef std::function<void()> ChangeHandler;

    // starts the start animation with the first enabled palette, the schedule takes over after it; call after
    // anim.begin()
    void begin();
    // automatic cycling and the schedule; call from loop()
    void tick();

    // explicit selection (any registered effect id but the mapping mode, a palette index); keeps playing for
    // a full interval. Ends the mapping mode if it is on (reason "player"): the last explicit command wins.
    // An effect that is not available() is not selected: nothing changes. Returns whether the effect was selected.
    // The painted picture (ANIMATION_PAINT_INDEX) outlives the interval: cycling never replaces it. The next
    // border of the schedule does, like any other effect chosen by hand.
    bool select(int animId, int palInd);
    // Whether the effect can play now: it is registered, and if it draws by the positions of the LEDs
    // (EffectInfo::needsMap), the engine has them from the stored LED map. A map that has just been stored or
    // removed counts from the next tick() or select().
    // The player never picks an effect that is not available by itself: random cycling skips it. When nothing the
    // user has left in the interval can play, NIGHT_ANIMATION_INDEX plays alone.
    bool available(int animId) const;
    // during the mapping mode the palette is only remembered for the effect that follows it
    void setPalette(int palInd);
    void turnOn();
    void turnOff();
    bool isOn() const;

    // Postpones the next automatic change by the given time, except for the one that follows a border of the
    // schedule. The watchdog of the mapping mode is not touched.
    void holdFor(unsigned long ms);

    // --- LED mapping mode (docs/mapping.md): the "map" stub is the current effect, the engine draws nothing
    // and the pixels are set with Anim::directFrame(). Who may send frames is the business of the caller
    // (src/websocket.cpp); here is what plays before and after, and the watchdog. ---

    // Enters the mode, remembering what was playing, and starts the watchdog; harmless when the mode is on
    // already. Returns nullptr, or why the mode cannot begin: "ota" (a firmware update is running or awaited:
    // the OTA effect is current), "nostrip" (no memory for the strip, or it is stopped until a restart).
    const char* mapBegin();
    // restarts the watchdog: the mode ends MAP_TIMEOUT_MS after the last call
    void mapTouch();
    // Leaves the mode: the effect that was playing returns ("off" if the strip was off, another one if it needs a
    // LED map that is gone), fading in from black. If a border of the schedule has come meanwhile, the new
    // interval takes effect instead. `reason` must be a string literal: "client", "timeout", "settings".
    // Does nothing outside the mode.
    void mapEnd(const char* reason);
    bool mapping() const { return animInd == ANIMATION_MAP_INDEX; }
    // The highest level of a frame, the highest brightness of the schedule (scheduleMaxBrightness()): a pixel is
    // never brighter than solid white is at that brightness. It limits one pixel, not the current of the supply, which is the business of the app.
    int mapMaxLevel() const;
    // why the mode ended the last time: "client", "timeout", "settings", or "player" (another input selected
    // an effect, switched the strip off or started OTA); "" if it has never been on
    const char* mapEndReason() const { return lastMapEnd; }

    // brightness 0..255 set at runtime (MQTT), not persisted: it lasts until the next border of the schedule
    void setBrightness(int brightness);
    int brightness() const { return wantedBrightness; }

    // color and switches of the "solid color" effect, not persisted. Applied at once (with a crossfade) if the
    // effect is playing, otherwise it starts with them when it is selected. Does not select the effect.
    // Unlike other changes it is reported through onChange() with a delay, once for a series of changes:
    // SOLID_NOTIFY_MS after the last one.
    void setSolid(const SolidParams& p);
    const SolidParams& solid() const;

    // Excluding effects/palettes from random cycling in the interval of the schedule it is now, persisted. The
    // last enabled one cannot be disabled; of the effects that is the last one that is enabled and can play now
    // (the start animation does not count: it is not cycled).
    void setAnimEnabled(int id, bool enabled);
    void setPalEnabled(int index, bool enabled);

    enum ApplyResult {
        APPLIED,        // everything took effect
        NEEDS_RESTART,  // the strip could not be reallocated at runtime, the engine is stopped; a restart
                        // (on a fresh heap, with the saved settings) should bring it up
        NO_MEMORY       // the engine did not fit at start with this strip either, a restart would not help
    };

    // Brings the running state in line with settings changed at runtime (the setup page), without a restart:
    // the strip is reallocated for a new number of LEDs or color order (or when it failed to start), and a new
    // cycling interval counts from now. `before` is a copy of the settings taken before the change. Not for the
    // schedule. The LED mapping mode, if it is on, ends first (reason "settings").
    ApplyResult applySettings(const Settings& before);
    // The same for a new settings.schedule, `before` is the old one. Changes nothing but what differs between the
    // interval the garland went by and the one it is now by the new schedule: a new brightness, on or off take
    // effect at once, and an effect or a palette that is not in the new sets gives way at once.
    void applySchedule(const Schedule& before);
    // the local time in minutes since midnight, -1 while it is not known
    int minuteNow() const;

    PlayerState state() const;
    int currentAnim() const { return animInd; }
    int currentPalette() const { return paletteInd; }

    void onChange(ChangeHandler handler) { changeHandler = handler; }

private:
    int animInd = ANIMATION_START_INDEX;
    int paletteInd = 0;
    unsigned long deadline = 0;   // millis() of the next automatic change

    int interval = 0;             // the interval of the schedule it is now
    // It has not taken effect yet: what was playing at its border finishes. Also after the start.
    bool intervalDue = false;
    bool brightnessByHand = false; // wantedBrightness has been set by MQTT since the last border
    bool timed = false;           // the time was known when `interval` was found
    bool chosen = false;          // something has been selected by hand since the start, on and off included
    int wantedBrightness = 0;     // brightness of the strip whenever it is on
    unsigned long lastScheduleCheckMs = 0; // millis() of the last check for a border

    bool solidDirty = false;      // the solid color input has changed and the change has not been reported yet
    unsigned long solidChangedMs = 0;     // millis() of its last change

    // Mapping mode. Its watchdog is not `deadline`: an open web page postpones that one every 5 s ("info"),
    // and so do MQTT "duration=" and a new cycling interval, which would keep an abandoned mode on for ever.
    unsigned long mapDeadline = 0;        // millis() when the mode ends unless mapTouch() comes first
    int mapPrevAnim = ANIMATION_START_INDEX; // what was playing when the mode began
    const char* lastMapEnd = "";          // see mapEndReason()

    unsigned geoVersion = 0;      // ledmapVersion() of the stored LED map the engine has read

    ChangeHandler changeHandler;

    // Brings the engine in line with the stored LED map when that has been replaced or removed since the
    // engine read it: the positions are read anew, and a current effect that needs the map starts over on
    // them or, when there is no usable map any more, gives way to fallbackAnim(). Notifies if anything was read.
    void syncGeometry();
    const ScheduleInterval& current() const; // the settings of the interval it is now
    // bit set: the effect 1..ANIM_COUNT-1 cannot play now, see available()
    uint32_t unavailableMask() const;
    // The mask random cycling goes by: the effects excluded in this interval and those that cannot play now.
    // When that leaves none, NIGHT_ANIMATION_INDEX alone (cyclingMask() in cycling.h).
    uint32_t cycleMask() const;
    // a random effect of cycleMask() other than `exclude` (-1: any); -1 when there is none
    int pickAnim(int exclude) const;
    // what plays in place of an effect that cannot: a random effect of cycleMask()
    int fallbackAnim() const;

    void start(int animId, int palInd);   // makes the effect current for a full interval, see select()
    void apply();                 // pushes animInd/paletteInd to the engine and notifies
    void notify();
    void pushBrightness();        // wantedBrightness to the engine, unless the strip is off
    bool pickNext();              // changes the effect, the palette or both at random; false: nothing to change
    int intervalNow() const;      // by the time and settings.schedule
    void checkSchedule();         // notices a border
    void limitDeadline();         // one cycling interval from now at the latest
    void adoptInterval();         // the brightness of the interval that is due; the caller sees to what plays
    void enterInterval();         // the interval takes effect, whatever is playing
};

extern Player player;

#endif
