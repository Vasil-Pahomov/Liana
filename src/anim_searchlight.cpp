#include "effects.h"
#include "searchlight.h"

// "searchlight": two or three spots of light wander over the side of the tree, their colours added up where
// they overlap; the math is in searchlight.h. It needs the map of a garland that goes round a tree
// (EffectInfo::needsMap, needsTree), so the positions never change under it.
class EffectSearchlight : public Effect {
    Searchlight light;

public:
    void setUp() override {
        searchlightBegin(light, *geo, ledsNum, *palette);
    }

    void run() override {
        searchlightDraw(light, geo->pos, ledsNum, leds);
        searchlightStep(light, *palette);
    }
};

Effect* createEffectSearchlight() { return new EffectSearchlight(); }
