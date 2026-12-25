#ifndef anim_h
#define anim_h
#include "palette.h"
#include "config.h"
#include "effects.h"

// Animation engine: owns the LED buffers, runs the current effect (and the outgoing one while
// crossfading), applies gamma and brightness and pushes the frame to the strip.
// What to play and when to change it is decided by Player.
class Anim {
public:
    // allocates buffers for settings.leds LEDs and initialises the strip; call once after the settings are loaded
    void begin();

    // changes the number of LEDs and the color order (NeoPixelType) of a running engine: blanks the strip,
    // drops the running effects, frees the buffers and the strip driver and creates them anew. Nothing plays
    // afterwards until select() is called. Returns false when there is not enough memory; the engine then
    // stays stopped and only a restart (with the saved settings) brings the strip back.
    bool reconfigure(int leds, int stripType);

    // false while the engine has no buffers: the allocation at start or in reconfigure() failed
    bool ready() const { return initialized; }

    // starts the effect with the given palette; the previous effect keeps running and fades out over TRANSITION_MS.
    // The only way to change the palette, too: the same effect is started anew with it, so the colors never jump.
    void select(int effectId, int palInd);

    // renders one frame once FRAME_MS has elapsed since the previous one; nothing while the mapping mode is on
    void run();

    // LED mapping mode (docs/mapping.md): on while the "map" stub is the current effect, that is from
    // select(ANIMATION_MAP_INDEX), which also turns the strip dark, until the next select() or reconfigure().
    bool directMode() const { return slots[cur].info != nullptr && slots[cur].info->id == ANIMATION_MAP_INDEX; }
    // Shows a raw frame at once: LED i gets R = G = B = level when bit (i & 7) of mask[i >> 3] is set and is
    // off otherwise. No gamma table and no global brightness, the caller limits the level. Returns false and
    // leaves the strip alone outside the mapping mode, without a strip, or when the mask is shorter than
    // one bit per LED.
    bool directFrame(const uint8_t* mask, size_t maskLen, uint8_t level);
    // how long after directFrame() has returned every LED has taken the frame, ms
    int directShowMs() const;

    // LEDs of the running strip, 0 without one
    int leds() const { return ledsNum; }

    // Positions of the LEDs for the effects (led_geometry.h). They are read from the stored LED map whenever
    // the buffers are allocated: at the start and in reconfigure(). A map of another number of LEDs, or no
    // map, leaves the guess of a conic tree.
    // true while the positions are those of the stored map
    bool mapped() const { return geo.mapped; }
    // true while those positions are of a garland that goes round a tree (searchlightFits()): the effects with
    // EffectInfo::needsTree play only then
    bool tree() const { return geoTree; }
    // Reads the stored map anew, after it has been replaced or removed. The positions change in place, under
    // the running effects. An effect that needs the map (EffectInfo::needsMap) must not run on positions other
    // than those it was set up with: one that is fading out is dropped here, and if the current one is such,
    // the caller selects it or another effect anew and cuts the crossfade (Player::syncGeometry()).
    void reloadGeometry();
    // Ends the crossfade at once: the outgoing effect is dropped without running again, the strip shows the
    // current effect alone from the next frame.
    void cutTransition();

    // output brightness 0..255, applied to every frame after the gamma correction; set by Player
    void setBrightness(int value);
    int brightness() const { return outBrightness; }

    // input for the "magic" effect; ignored when it is not the current effect
    void setMagicParams(byte ind, byte position, byte color, bool isBoom);

    // input for the "solid color" effect. It is kept here: the effect starts with it whenever it is selected,
    // and if it is the current effect, the change is crossfaded in
    void setSolidParams(const SolidParams& p);
    const SolidParams& solidParams() const { return solid; }

    // The picture of the "paint" effect, one color per LED, black where nothing is painted. It is kept here: in
    // memory only, until the unit restarts or the strip gets another number of LEDs. The memory is taken when
    // the first color comes (3 bytes per LED), so a unit nobody paints on does without it.
    // Takes the colors of a message of the painting page (src/paint.h), whether the effect plays or not. Returns
    // nullptr, or why nothing has changed: "format" (not a message for this strip), "nostrip" (no memory for
    // the strip), "memory" (none for the picture).
    const char* paint(const uint8_t* msg, size_t len);
    // makes the whole picture black
    void paintClear();
    // the colors, leds() of them; nullptr when nothing has been painted yet
    const Color* painted() const { return ledsNum > 0 ? picture : nullptr; }

private:
    struct Slot {
        Effect* effect = nullptr;
        const EffectInfo* info = nullptr;
        EffectContext ctx;
    };

    Slot slots[2];
    int cur = 0;                  // slots[cur] is the current effect, slots[1-cur] the outgoing one
    int ledsNum = 0;
    int stripType = 0;            // NeoPixelType of the strip driver
    bool initialized = false;     // buffers and the strip driver exist
    LedPos* geoPos = nullptr;     // position of every LED, what `geo` describes
    LedGeometry geo;              // the effects of both slots read it through EffectContext::geo
    bool geoTree = false;         // see tree()
    int outBrightness = 255;
    SolidParams solid;            // input of the "solid color" effect, see setSolidParams()
    Color* picture = nullptr;     // colors of the "paint" effect, see paint()
    int pictureLeds = 0;          // how many of them

    unsigned long nextFrameMs = 0;
    unsigned long transEndMs = 0; // when the current crossfade ends
    bool transitioning = false;

    void dropEffect(Slot& s);
    // allocates the strip driver and the buffers; on failure frees whatever was allocated and returns false
    bool allocate(int leds, int type);
    // drops the effects, frees the buffers and the strip driver
    void release();
    // fills geoPos and geo from the stored map, or with the conic guess when the map cannot be used
    void loadGeometry();
    // turns off every LED of the current strip
    void blank();
};

extern Anim anim;

#endif
