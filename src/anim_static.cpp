#include "effects.h"

// Palette gradient along the height of the garland, with a glow and random sparks. The heights are those of
// the stored LED map, or, without one, of a strip wound evenly up a conic tree.
class EffectStatic : public Effect {
    int inc = 0; // >0 bottom to top smooth, <0 top to bottom smooth, 0 bottom to top hard
    Glow glow;

public:
    void setUp() override {
        glow.setUp();
        inc = random(3)-1;
    }

    void run() override {
        for (int i=0;i<ledsNum;i++) {
            Color c;
            byte h = geo->height(i);
            if (inc>0) {
                c = palette->getPalColor((float)h/255.0);
            } else if (inc<0) {
                c = palette->getPalColor(1.0-(float)h/255.0);
            } else {
                // the top of a mapped garland is at 255, where the conic guess never gets
                c = palette->getPalStep(h);
            }
            leds[i] = glow.apply(c, i);
        }

        glow.advance();

        if (random(SPARK_PROB) == 0) {
            int i = (int)rngb() * ledsNum / 256;
            leds[i] = sparkleColor;
        }
    }
};

Effect* createEffectStatic() { return new EffectStatic(); }
