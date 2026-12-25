#include "effects.h"

// Place of the LED mapping mode in the effect registry (docs/mapping.md). It draws nothing: while it is the
// current effect, Anim::run() leaves the strip alone and the pixels are set by Anim::directFrame().
// Being an effect is what makes the mode end like any other one, by the next Player::select().
// Its frame stays black, so the effect that follows fades in from black.
class EffectMap : public Effect {
public:
    void setUp() override {
        for (int i=0;i<ledsNum;i++) {
            leds[i] = Color(0,0,0);
        }
    }

    void run() override {
    }
};

Effect* createEffectMap() { return new EffectMap(); }
