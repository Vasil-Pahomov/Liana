#include "effects.h"

#define SOLID_FADE_FRAMES (SOLID_FADE_MS / FRAME_MS > 0 ? SOLID_FADE_MS / FRAME_MS : 1)
// step of glowAmount per frame: the flicker comes and goes in about SOLID_FADE_MS
#define SOLID_GLOW_STEP (255 / SOLID_FADE_FRAMES > 0 ? 255 / SOLID_FADE_FRAMES : 1)

// One color for the whole strip, picked on the color wheel of the web page (see data/main.js), with the glow
// and the random sparks of the static effect, each of which can be switched off.
// setParams() is called by Anim: once when the effect is created and then for every change made by the user.

void EffectSolid::setUp() {
    glow.setUp();
}

Color EffectSolid::shown() {
    if (fadeFrame >= SOLID_FADE_FRAMES) return to;
    return from.interpolate(to, (float)fadeFrame / SOLID_FADE_FRAMES);
}

void EffectSolid::setParams(const SolidParams& p, bool fade) {
    if (!fade) {
        from = to = p.color;
        fadeFrame = SOLID_FADE_FRAMES;
        glowAmount = p.flicker ? 255 : 0;
    } else if (p.color.r != to.r || p.color.g != to.g || p.color.b != to.b) {
        // starts from the color shown now, which is somewhere in between if the previous crossfade is still going:
        // dragging over the color wheel restarts it many times a second, and the strip follows smoothly
        from = shown();
        to = p.color;
        fadeFrame = 0;
    }
    flicker = p.flicker;
    sparks = p.sparks;
}

void EffectSolid::run() {
    if (fadeFrame < SOLID_FADE_FRAMES) fadeFrame++;
    Color c = shown();

    if (flicker) {
        glowAmount += SOLID_GLOW_STEP;
        if (glowAmount > 255) glowAmount = 255;
    } else {
        glowAmount -= SOLID_GLOW_STEP;
        if (glowAmount < 0) glowAmount = 0;
    }

    if (glowAmount == 0) {
        for (int i=0;i<ledsNum;i++) {
            leds[i] = c;
        }
    } else if (glowAmount == 255) {
        for (int i=0;i<ledsNum;i++) {
            leds[i] = glow.apply(c, i);
        }
    } else {
        float amount = (float)glowAmount / 255.0;
        for (int i=0;i<ledsNum;i++) {
            leds[i] = c.interpolate(glow.apply(c, i), amount);
        }
    }

    // keeps running while switched off, so that the flicker comes back without a jump of the phase
    glow.advance();

    if (sparks && random(SPARK_PROB) == 0) {
        int i = (int)rngb() * ledsNum / 256;
        leds[i] = sparkleColor;
    }
}

Effect* createEffectSolid() { return new EffectSolid(); }
