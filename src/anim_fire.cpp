#include "effects.h"
#include "fire.h"

// "fire": tongues of flame rush from the foot of the garland to its top and die out on the way; the math is in
// fire.h. It needs the map (EffectInfo::needsMap), so the places found in setUp() hold for every frame.
// It burns in the colours of the chosen palette: the first one at the tips of the tongues, the last one where it
// is the hottest. The palette "fire" gives the colours of a real fire.
class EffectFire : public Effect {
    Fire fire;

public:
    void setUp() override {
        fireLight(fire, firePlaces(*geo, seq, ledsNum));
    }

    void run() override {
        fireDraw(fire, seq, ledsNum, *palette, leds);
        fireRise(fire);
    }
};

Effect* createEffectFire() { return new EffectFire(); }
