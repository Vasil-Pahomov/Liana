#include "effects.h"
#include "sweep.h"

// The effects that draw by the positions of the LEDs from the stored LED map (docs/mapping.md, section 9.4).
// Each is one pattern that repeats along a direction of the garland and moves along it; the math is in
// sweep.h. All of them need the map (EffectInfo::needsMap), so the positions never change under them and the
// places found in setUp() hold for every frame. The palette is read in every frame: a new one needs no restart.

// The phase added in one frame (FRAME_MS), of SWEEP_PERIOD. All of them divide the period, so the picture
// repeats exactly.
#define SWEEP_RINGS_STEP 256 // the palette passes a LED in 256 frames, 5.1 s
#define SWEEP_WAVE_STEP 256
#define SWEEP_SPIN_STEP 128  // a turn in 512 frames, 10.2 s: at the foot of a tree about as fast as the rings climb
#define SWEEP_RISE_STEP 512  // for each ring over the height: a ring climbs the garland in 128 frames, 2.6 s

// "rings", "wave" and "spin": the palette laid along the height, across, or round the axis, moving either way
class EffectSweep : public Effect {
    const SweepKind kind;
    uint16_t phase = 0; // how far the palette has moved within a period
    int step = 0;       // added to the phase in a frame; the sign is the direction

public:
    explicit EffectSweep(SweepKind k) : kind(k) {}

    void setUp() override {
        int twist = 0;
        switch (kind) {
            case SWEEP_WAVE:
                step = SWEEP_WAVE_STEP;
                break;
            case SWEEP_SPIN:
                step = SWEEP_SPIN_STEP;
                twist = (int)(rngb() % 3) - 1; // upright bands, or a helix that climbs one way or the other
                break;
            default:
                step = SWEEP_RINGS_STEP;
                break;
        }
        if (rngb() & 0x01) step = -step;
        phase = 0;
        sweepField(*geo, kind, twist, seq, ledsNum);
    }

    void run() override {
        sweepPalette(seq, ledsNum, phase, *palette, leds);
        phase = (uint16_t)(phase + step);
    }
};

// "rise": rings of the colours of the palette, one after another, climb a dark garland
class EffectRise : public Effect {
    int rings = 1;      // rings over the height at a time
    uint16_t phase = 0; // how far the rings have risen within a period
    uint32_t ring = 0;  // the periods they have risen before that: the number of the colour of the top ring

public:
    void setUp() override {
        rings = sweepRiseRings(*geo);
        phase = 0;
        ring = 0;
        sweepRiseField(*geo, rings, seq, ledsNum);
    }

    void run() override {
        sweepRise(seq, ledsNum, rings, phase, ring, *palette, leds);
        // the same time to climb the garland, whether one ring is in sight or two
        uint32_t next = (uint32_t)phase + (uint32_t)(SWEEP_RISE_STEP * rings);
        ring += next >> 16;
        phase = (uint16_t)next;
    }
};

Effect* createEffectRings() { return new EffectSweep(SWEEP_RINGS); }
Effect* createEffectWave() { return new EffectSweep(SWEEP_WAVE); }
Effect* createEffectSpin() { return new EffectSweep(SWEEP_SPIN); }
Effect* createEffectRise() { return new EffectRise(); }
