#include "effects.h"
#include "fire.h"

// "fire": tongues of flame rush from the foot of the garland to its top and die out on the way; the math is in
// fire.h. It needs the map (EffectInfo::needsMap), so the places found in setUp() hold for every frame.
// It burns in the colours of a fire whatever palette is chosen: flames of the other ones are no fire. PalFire
// goes from black, no heat, to yellow, which is what it needs.
class EffectFire : public Effect {
    Fire fire;

public:
    void setUp() override {
        fireLight(fire, firePlaces(*geo, seq, ledsNum));
    }

    void run() override {
        fireDraw(fire, seq, ledsNum, PalFire, leds);
        fireRise(fire);
    }
};

Effect* createEffectFire() { return new EffectFire(); }
