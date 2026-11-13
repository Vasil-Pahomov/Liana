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

    // starts the effect with the given palette; the previous effect keeps running and fades out over TRANSITION_MS
    void select(int effectId, int palInd);

    // changes the palette of the running effect, restarting it with a crossfade if the effect requires that
    void setPalette(int palInd);

    // renders one frame once FRAME_MS has elapsed since the previous one
    void run();

    // output brightness 0..255, applied to every frame after the gamma correction; set by Player
    void setBrightness(int value);
    int brightness() const { return outBrightness; }

    // input for the "magic" effect; ignored when it is not the current effect
    void setMagicParams(byte ind, byte position, byte color, bool isBoom);

    // input for the "solid color" effect. It is kept here: the effect starts with it whenever it is selected,
    // and if it is the current effect, the change is crossfaded in
    void setSolidParams(const SolidParams& p);
    const SolidParams& solidParams() const { return solid; }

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
    byte* heightTable = nullptr;
    int outBrightness = 255;
    SolidParams solid;            // input of the "solid color" effect, see setSolidParams()

    unsigned long nextFrameMs = 0;
    unsigned long transEndMs = 0; // when the current crossfade ends
    bool transitioning = false;

    void dropEffect(Slot& s);
    // allocates the strip driver and the buffers; on failure frees whatever was allocated and returns false
    bool allocate(int leds, int type);
    // drops the effects, frees the buffers and the strip driver
    void release();
    // turns off every LED of the current strip
    void blank();
};

extern Anim anim;

#endif
