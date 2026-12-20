#include "effects.h"

// The picture painted on the 3D model of the garland on the web page (data/paint.htm): every LED has the color
// it was given there and keeps it. The picture belongs to Anim (Anim::paint()); it is read in every frame, so
// the garland follows the brush.

void EffectPaint::setUp() {
}

void EffectPaint::run() {
    for (int i=0;i<ledsNum;i++) {
        leds[i] = picture != nullptr ? picture[i] : Color(0,0,0);
    }
}

Effect* createEffectPaint() { return new EffectPaint(); }
