#include "effects.h"
#include "rain.h"

// "circles" and "drops": balls of light on a dark garland, their colours added up where they overlap; the math
// is in rain.h. Both need the map (EffectInfo::needsMap), so the positions never change under them.
// Either starts as it looks after a while: before the first frame its balls live unseen, the circles through
// one life and the drops through two (the first drop is born at once, and is gone after two).

// "circles": spots of the colours of the palette appear at random LEDs, spread and go dim
class EffectCircles : public Effect {
    RainCircle circles[RAIN_CIRCLES];

public:
    void setUp() override {
        rainCirclesBegin(circles);
        for (int k = 0; k < RAIN_CIRCLE_LIFE; k++) rainCirclesStep(circles, *geo, ledsNum, *palette);
    }

    void run() override {
        rainCirclesDraw(circles, geo->pos, ledsNum, leds);
        rainCirclesStep(circles, *geo, ledsNum, *palette);
    }
};

// "drops": drops of the colours of the palette run down the garland from its top, faster and faster
class EffectDrops : public Effect {
    RainDrop drops[RAIN_DROPS];
    RainSlope slope;

public:
    void setUp() override {
        slope = rainSlope(*geo, ledsNum);
        rainDropsBegin(drops);
        for (int k = 0; k < 2 * RAIN_DROP_LIFE; k++) rainDropsStep(drops, *geo, slope, ledsNum, *palette);
    }

    void run() override {
        rainDropsDraw(drops, *geo, ledsNum, leds);
        rainDropsStep(drops, *geo, slope, ledsNum, *palette);
    }
};

Effect* createEffectCircles() { return new EffectCircles(); }
Effect* createEffectDrops() { return new EffectDrops(); }
