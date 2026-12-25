#ifndef EFFECTS_H
#define EFFECTS_H

#include <Arduino.h>
#include "color.h"
#include "palette.h"
#include "config.h"
#include "led_geometry.h"

// Working buffers of one engine slot. An effect renders into them; two slots exist so that
// the outgoing and the incoming effect can run at the same time during a crossfade.
struct EffectContext {
    Color* leds = nullptr;            // output frame of this slot
    Color* tmp = nullptr;             // scratch colors, one per LED
    int* seq = nullptr;               // scratch ints, one per LED
    int ledsNum = 0;
    Palette* palette = nullptr;
    // Where the LEDs are: the stored LED map, or the guess of a conic tree without one (then only height()
    // tells anything). Shared, read-only, one position per LED of the strip. The positions may change under
    // a running effect when the map is replaced or removed. An effect that needs the map (EffectInfo::needsMap)
    // never sees that: it is dropped first, so what it has computed from the positions in setUp() holds for
    // every run(). Any other effect must read them anew in every frame.
    const LedGeometry* geo = nullptr;
};

// "Breathing" brightness modulation (BrA) used by several effects
struct Glow {
    byte phase = 0;
    byte phaseSpd = 5;
    byte freq = 150;

    // randomises speed and spatial frequency
    void setUp();
    // modulates the color of LED i
    Color apply(Color c, int i) const;
    // advances the phase; call once per frame
    void advance();
};

// Base class of all effects. An instance is created when the effect is selected and
// destroyed when it has faded out, so per-effect state lives in the instance.
class Effect {
public:
    virtual ~Effect() {}

    // binds the effect to the slot buffers; called once before setUp()
    void attach(const EffectContext& ctx);

    virtual void setUp() = 0;
    virtual void run() = 0;

protected:
    Color* leds = nullptr;
    Color* ledstmp = nullptr;
    int* seq = nullptr;
    int ledsNum = 0;
    Palette* palette = nullptr;
    const LedGeometry* geo = nullptr; // see EffectContext::geo
    const Color sparkleColor = Color(0xFFFFFF);
};

// The "magic" effect is driven by device orientation sent over WebSocket, so it's public
#define MAGIC_MAX_SPOTS 5 // maximum number of spots (one per WebSocket client) to track
class EffectMagic : public Effect {
public:
    void setUp() override;
    void run() override;
    void setParams(byte ind, byte spotPosRel, byte spotCol, bool isBoom);
private:
    struct Spot {
        byte boomPhase;     // "boom" phase, 0 when idle
        byte color;         // spot color index
        int lb, ub;         // current lower and upper bounds of the spot
        int prevlb, prevub; // previous bounds
        int boomPos;        // boom position
    };
    Spot spots[MAGIC_MAX_SPOTS];
    int boomWidth = 0;
};

// Input of the "solid color" effect. Kept by Anim rather than by the effect, so that it survives the effect:
// whenever the effect is selected, it starts with the last color and switches.
struct SolidParams {
    Color color = Color(SOLID_DEFAULT_COLOR);
    bool flicker = true; // "breathing" of the brightness along the strip, as in the static effect
    bool sparks = true;  // random white sparks, as in the static effect
};

// The "solid color" effect is driven by the color wheel of the web page, so it's public.
// The whole strip has one color; a new color is crossfaded in over SOLID_FADE_MS.
class EffectSolid : public Effect {
public:
    void setUp() override;
    void run() override;
    // fade = false: the color and the flicker are there at once (the effect has just been created);
    // fade = true: they are crossfaded in from what the strip shows now
    void setParams(const SolidParams& p, bool fade);
private:
    Glow glow;
    Color from;            // the color the current crossfade started with
    Color to;              // the color it ends with: the one the user picked
    int fadeFrame = 0;     // frames of the crossfade done, up to SOLID_FADE_FRAMES
    int glowAmount = 0;    // how much of the flicker is mixed in, 0..255; follows the switch gradually
    bool flicker = false;
    bool sparks = false;

    Color shown();         // the color of this frame
};

// The picture painted on the 3D model of the garland on the web page, one color per LED. The picture is kept by
// Anim rather than by the effect, so that it survives the effect; see Anim::paint().
class EffectPaint : public Effect {
public:
    void setUp() override;
    void run() override;
    // nullptr: nothing has been painted yet, the garland is dark
    void setPicture(const Color* p) { picture = p; }
private:
    const Color* picture = nullptr;
};

typedef Effect* (*EffectFactory)();

struct EffectInfo {
    uint8_t id;                  // index used by the UI, WebSocket, MQTT and the config masks
    const char* name;            // short technical name
    const char* title;           // label shown in the UI, in Russian...
    const char* titleEn;         // ...and in English
    EffectFactory create;
    // true: the effect draws by the positions of the LEDs and can be selected only while the engine has them
    // from a stored LED map (Player::available()), so setUp() and run() always see geo->mapped. Even then the
    // garland may have no width, depth or height (xMin == xMax, yMin == yMax, zMax == 0: all the LEDs on one
    // line or at one height), so an effect must not divide by an extent of the box without checking it.
    // A regular effect (1..ANIM_COUNT-1) may need the map as well: the player never picks by itself what
    // cannot play (random cycling, see Player::available()). The web page shows an effect
    // excluded from cycling and one without a map alike, and tells below the list which ones wait for the map.
    bool needsMap;
    // true, with needsMap: the effect is for a garland that goes round a tree, and can be selected only while
    // the stored LED map is of such a one (Anim::tree()). The web page tells so below the list.
    bool needsTree;
};

// The registry. Regular effects have ids 0..ANIM_COUNT-1, special ones use ANIMATION_*_INDEX. An id may have
// no effect: those that draw by the LED map are left out with SUPPORT_MAP_EFFECTS=0.
// NIGHT_ANIMATION_INDEX is always there and needs no map: the player falls back on it.
extern const EffectInfo EFFECTS[];
extern const int EFFECT_COUNT;

// nullptr when there is no effect with such id
const EffectInfo* findEffect(int id);

// true if the id denotes an effect the user may select: anything registered except OTA and the mapping mode,
// which are entered by their own commands (otaBegin(), Player::mapBegin()). An effect that needs the LED map
// is valid here; whether it can play now is told by Player::available(), and Player::select() checks that.
bool isValidAnimIndex(int animIndex);

// factories, one per effect source file (anim_sweep.cpp has three, anim_rain.cpp two)
Effect* createEffectStart();
Effect* createEffectRun();
Effect* createEffectPixieDust();
Effect* createEffectSparkr();
Effect* createEffectRandCyc();
Effect* createEffectStars();
Effect* createEffectSpread();
Effect* createEffectFly();
Effect* createEffectPulse();
Effect* createEffectStatic();
Effect* createEffectWave();
Effect* createEffectSpin();
Effect* createEffectRise();
Effect* createEffectFire();
Effect* createEffectCircles();
Effect* createEffectDrops();
Effect* createEffectSearchlight();
Effect* createEffectMagic();
Effect* createEffectSolid();
Effect* createEffectOTA();
Effect* createEffectMap();
Effect* createEffectMapTest();
Effect* createEffectPaint();
Effect* createEffectOff();

#endif
