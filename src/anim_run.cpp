#include "effects.h"
#include "sweep.h"

// The palette runs through the garland, moving either way. With a stored LED map it lies along the height:
// horizontal bands, one turn of the palette from the lowest LED to the highest. Without one, or on a garland
// that has no height, it lies along the wire, a random number of LEDs long (32 to 256).
// The effect needs no map, so the positions may change under it: they are read anew in every frame. The math
// is in sweep.h.
class EffectRun : public Effect {
    int inc = 1;     // along the wire: 1/256 of the palette from a LED to the next one; the sign is the direction
    bool up = false; // by the height: the bands move up or down
    byte pos = 0;    // how far the palette has moved, 1/256 of it a frame: it passes a LED in 5.1 s

public:
    void setUp() override {
        pos = 0;
        inc = 1 + (rngb() >> 5);
        if (random(10) > 5) {
            inc = -inc;
        }
        up = rngb() & 0x01;
    }

    void run() override {
        const uint16_t moved = (uint16_t)(pos * 256);
#if SUPPORT_MAP_EFFECTS
        if (sweepHasHeight(*geo)) {
            sweepField(*geo, SWEEP_RINGS, 0, seq, ledsNum);
            sweepPalette(seq, ledsNum, up ? moved : (uint16_t)-moved, *palette, leds);
        } else
#endif
        {
            sweepWireField(inc, seq, ledsNum);
            sweepPalette(seq, ledsNum, (uint16_t)-moved, *palette, leds);
        }
        pos++;
    }
};

Effect* createEffectRun() { return new EffectRun(); }
