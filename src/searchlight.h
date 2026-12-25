#ifndef SEARCHLIGHT_H
#define SEARCHLIGHT_H

#include <stdint.h>
#include <math.h>
#include "color.h"
#include "palette.h"
#include "led_geometry.h"
#include "sweep.h"
#include "rain.h"

// The math of the effect "searchlight" (docs/mapping.md, section 9.4): two or three spots of light that wander
// over the side of a tree, as the spots of searchlights do over a wall. It is the effect "flights" of a small
// LED screen (its bright mode), laid on the tree: the screen is the side of the tree unrolled, the height up
// the screen and the way round the trunk across it.
//
// - A spot is a circle on the side: brightest in its middle, falling to nothing at its radius by a parabola of
//   the distance. The distance is the one along the side: the height apart, counted along the slant, and the
//   arc round the trunk at the height halfway between the LED and the middle of the spot. Where the tree is
//   thinner than a spot is wide, near its top, the spot goes all the way round it. How deep in the branches a
//   LED is does not count.
// - Where spots overlap, their colours add up, each of red, green and blue by itself, until it is full.
// - A spot runs after an aim of its own. The aim moves at a steady speed: round the trunk for ever one way, and
//   up and down between the foot and the top. The spot changes its speed by a step at a time towards where the
//   aim is, round the trunk by the shorter way, so it swings about the aim and at times past the top or the
//   foot of the tree.
// - The colour of a spot goes evenly from one place of the gradient of the palette, taken by chance, to another
//   in SEARCH_COLOR_FRAMES, then on to the next. The spots do so out of step.
//
// A frame is whole numbers with no division per LED. An ESP8266 has neither an FPU nor a divider; what happens
// once for a spot in a frame may divide.
// Header-only and Arduino-free so it can be unit tested on the host. The random numbers come from rng().

#define SEARCH_SPOTS_MAX 3
// the radius of a spot, where its light is nothing, in % of the height of the tree: 2.8 points of a screen 9
// to 11 points tall
#define SEARCH_RADIUS 30
// The speed is whole steps, this many at most, either way, round the trunk and up
#define SEARCH_SPEED_MAX 4
// A step of the speed is the height of the tree in this many frames. The fastest spot does 0.8 of the height in
// a second: a third of what the screen had.
#define SEARCH_STEP_FRAMES 250
// A spot changes its speed once in this many frames, by a step: three times the 5 of the screen, as everything
// here is three times slower
#define SEARCH_SPEED_FRAMES 15
// the colour of a spot goes to the next one in this many frames, 10 s
#define SEARCH_COLOR_FRAMES 500
// the colours next to nothing after the gamma table are passed by, when another is found in this many tries
#define SEARCH_COLOR_TRIES 8

// The side of the tree, and what is made of it once
struct SearchSide {
    int32_t at = 0;      // how far from the axis the side is at the foot, in 1/16 of a unit of LedPos
    int32_t by = 0;      // ...and how much farther for a unit of height, in 1/256 of a unit: below zero for a cone
    int32_t slant = 256; // the way along the side for a way up, in 1/256
    int32_t radius = 0;  // of a spot, in 1/16 of a unit
    int32_t height = 0;  // of the tree, in units
};

struct SearchSpot {
    uint16_t turn = 0;   // where its middle is round the trunk: 65536 to a turn, LedPos::az times 256
    int32_t z = 0;       // ...and how high, in 1/256 of a unit; it may be above the top or below the foot
    int8_t vTurn = 0;    // its speed round the trunk and up, in steps
    int8_t vZ = 0;
    uint16_t aimTurn = 0; // the aim it runs after, the same way
    int32_t aimZ = 0;
    int8_t aimVTurn = 1;
    int8_t aimVZ = 1;
    Color from;          // its colour goes from this one...
    Color to;            // ...to this one
    uint16_t frame = 0;  // ...and has gone for this many frames of SEARCH_COLOR_FRAMES
};

struct Searchlight {
    SearchSide side;
    SearchSpot spots[SEARCH_SPOTS_MAX];
    uint8_t count = 0;   // spots, 2 or 3
    uint8_t tick = 0;    // frames since the speeds were changed
};

// Whether the garland is a tree to the effect: it goes round its axis and has a height (a column will do).
// Nothing else has a side to unroll. The player does not play the effect elsewhere (EffectInfo::needsTree).
inline bool searchlightFits(const LedGeometry& geo, int count) {
    return geo.mapped && count > 0 && geo.zMax >= SWEEP_MIN_EXTENT
           && sweepShape(geo, count).kind == SWEEP_SHAPE_VOLUME;
}

// The side: the line of least squares the drops run down (rainSlope()), upright where the garland does not
// narrow. A side as steep as an odd map can make it is kept within the numbers of a frame.
inline SearchSide searchSide(const LedGeometry& geo, int count) {
    SearchSide side;
    const RainSlope slope = rainSlope(geo, count);
    const float by = slope.by < -7 ? -7 : slope.by > 7 ? 7 : slope.by;
    const float at = slope.at < -4000 ? -4000 : slope.at > 4000 ? 4000 : slope.at;
    side.at = sweepRound(at * RAIN_SUB);
    side.by = sweepRound(by * 256);
    side.slant = sweepRound(sqrtf(1 + by * by) * 256);
    side.height = geo.zMax;
    side.radius = (int32_t)geo.zMax * RAIN_SUB * SEARCH_RADIUS / 100;
    return side;
}

// How far from the axis the side is at a height given in 1/16 of a unit, in 1/16 of a unit: not less than
// nothing, above the top of a cone, and not more than 4095
inline int32_t searchSideAt(const SearchSide& side, int32_t z) {
    const int32_t r = side.at + ((side.by * z) >> 8);
    return r < 0 ? 0 : r > 4095 ? 4095 : r;
}

// What a way along the side round the trunk, `move` in 1/256 of a unit, is in parts of a turn (65536 to one),
// at a height given in 1/256 of a unit. Where the tree is thinner than half the radius of a spot, the way
// counts as round a trunk that thick: a spot at the very top would spin otherwise.
inline int32_t searchTurn(const SearchSide& side, int32_t z, int32_t move) {
    const int32_t top = side.height * 256;
    int32_t r = searchSideAt(side, (z < 0 ? 0 : z > top ? top : z) >> 4);
    if (r < side.radius / 2) r = side.radius / 2;
    if (r < 1) r = 1;
    // 65536 / (2 * pi) = 10430; `move` is within 4 * 261, and r in 1/16 of a unit
    return move * 10430 / (r * 16);
}

// A colour for a spot: any place of the gradient of the palette, from its first colour to its last. A place
// that is next to nothing after the gamma table (sweepIsLit()) would be a spot nobody sees for 20 s, so another
// is tried; when the palette has none to be seen, the brightest that was found.
inline Color searchColor(Palette& palette) {
    Color best;
    int most = -1;
    for (int k = 0; k < SEARCH_COLOR_TRIES; k++) {
        const Color c = palette.getPalColor((float)rainRandom16() / 65536.0f);
        if (sweepIsLit(c)) return c;
        const int light = c.r > c.g ? (c.r > c.b ? c.r : c.b) : (c.g > c.b ? c.g : c.b);
        if (light > most) {
            most = light;
            best = c;
        }
    }
    return best;
}

// the colour of a spot in this frame
inline Color searchSpotColor(const SearchSpot& p) {
    const uint32_t t = (uint32_t)p.frame * 256 / SEARCH_COLOR_FRAMES, u = 256 - t;
    return Color((uint8_t)((p.from.r * u + p.to.r * t) >> 8), (uint8_t)((p.from.g * u + p.to.g * t) >> 8),
                 (uint8_t)((p.from.b * u + p.to.b * t) >> 8));
}

// a speed of an aim: -4..3 steps, and not 0
inline int8_t searchAimSpeed() {
    int v;
    do {
        v = rainRandomBelow(2 * SEARCH_SPEED_MAX) - SEARCH_SPEED_MAX;
    } while (v == 0);
    return (int8_t)v;
}

// Two or three spots, anywhere on the side and at rest, each with an aim anywhere. The changes of their colours
// are apart by equal shares of SEARCH_COLOR_FRAMES, so the first spot has a colour of the gradient and the
// others are on their way from one to another.
inline void searchlightBegin(Searchlight& s, const LedGeometry& geo, int count, Palette& palette) {
    s.side = searchSide(geo, count);
    s.count = (uint8_t)(2 + rainRandomBelow(SEARCH_SPOTS_MAX - 1));
    s.tick = 0;
    const int top = s.side.height * 256;
    for (int k = 0; k < s.count; k++) {
        SearchSpot& p = s.spots[k];
        p.turn = (uint16_t)rainRandom16();
        p.z = rainRandomBelow(top + 1);
        p.vTurn = p.vZ = 0;
        p.aimTurn = (uint16_t)rainRandom16();
        p.aimZ = rainRandomBelow(top + 1);
        p.aimVTurn = searchAimSpeed();
        p.aimVZ = searchAimSpeed();
        p.from = searchColor(palette);
        p.to = searchColor(palette);
        p.frame = (uint16_t)(k * SEARCH_COLOR_FRAMES / s.count);
    }
}

// A frame goes by: the spots move, change their speeds once in SEARCH_SPEED_FRAMES, the aims move, the colours
// go on
inline void searchlightStep(Searchlight& s, Palette& palette) {
    const int32_t top = s.side.height * 256, step = top / SEARCH_STEP_FRAMES;
    for (int k = 0; k < s.count; k++) {
        SearchSpot& p = s.spots[k];
        p.z += p.vZ * step;
        p.turn = (uint16_t)(p.turn + searchTurn(s.side, p.z, p.vTurn * step));
        if (s.tick == 0) {
            // round the trunk by the shorter way: the difference of the two as a number with a sign
            if ((int16_t)(uint16_t)(p.turn - p.aimTurn) > 0) {
                if (p.vTurn > -SEARCH_SPEED_MAX) p.vTurn--;
            } else {
                if (p.vTurn < SEARCH_SPEED_MAX) p.vTurn++;
            }
            if (p.z > p.aimZ) {
                if (p.vZ > -SEARCH_SPEED_MAX) p.vZ--;
            } else {
                if (p.vZ < SEARCH_SPEED_MAX) p.vZ++;
            }
        }
        p.aimZ += p.aimVZ * step;
        p.aimTurn = (uint16_t)(p.aimTurn + searchTurn(s.side, p.aimZ, p.aimVTurn * step));
        if (p.aimZ < 0 && p.aimVZ < 0) p.aimVZ = (int8_t)-p.aimVZ;
        if (p.aimZ > top && p.aimVZ > 0) p.aimVZ = (int8_t)-p.aimVZ;

        if (++p.frame >= SEARCH_COLOR_FRAMES) {
            p.frame = 0;
            p.from = p.to;
            p.to = searchColor(palette);
        }
    }
    if (++s.tick >= SEARCH_SPEED_FRAMES) s.tick = 0;
}

// The frame: the light of all the spots, added up, in out[0..count)
inline void searchlightDraw(const Searchlight& s, const LedPos* pos, int count, Color* out) {
    rainDark(out, count);
    const SearchSide& side = s.side;
    if (side.radius <= 0) return; // nothing to light, and nothing to divide by
    const int32_t radius = side.radius;
    // The square of the distance, q, is below rr where it is used, so q * inv is below 2^32: q / rr in 1/2^32.
    // The radius is 1224 at most, so `inv` is 2866 or more.
    const uint32_t rr = (uint32_t)(radius * radius), inv = 0xFFFFFFFFu / rr;
    int32_t z[SEARCH_SPOTS_MAX];
    uint32_t kr[SEARCH_SPOTS_MAX], kg[SEARCH_SPOTS_MAX], kb[SEARCH_SPOTS_MAX];
    for (int k = 0; k < s.count; k++) {
        const Color c = searchSpotColor(s.spots[k]);
        z[k] = s.spots[k].z >> 4; // 1/16 of a unit
        // a channel of the colour in the middle, in 1/256; times `u` below, 65536 at most, it stays below 2^32
        kr[k] = (uint32_t)c.r << 8;
        kg[k] = (uint32_t)c.g << 8;
        kb[k] = (uint32_t)c.b << 8;
    }
    for (int i = 0; i < count; i++) {
        const int32_t zi = (int32_t)pos[i].z << RAIN_SUB_SHIFT;
        const uint16_t turn = (uint16_t)(pos[i].az << 8);
        uint32_t r = 0, g = 0, b = 0;
        for (int k = 0; k < s.count; k++) {
            // along the side, up or down
            int32_t up = ((zi - z[k]) * side.slant) >> 8;
            if (up < 0) up = -up;
            if (up >= radius) continue;
            // round the trunk, the shorter way, at the height halfway between the two: parts of a turn times
            // the distance from the axis times 2 * pi / 65536, which is 402 / 2^22
            int32_t round = (int16_t)(uint16_t)(turn - s.spots[k].turn);
            if (round < 0) round = -round;
            const uint32_t arc = ((((uint32_t)round * (uint32_t)searchSideAt(side, (zi + z[k]) >> 1)) >> 8) * 402) >> 14;
            if (arc >= (uint32_t)radius) continue;
            const uint32_t q = arc * arc + (uint32_t)(up * up);
            if (q >= rr) continue;
            const uint32_t u = 65536 - ((q * inv) >> 16); // 65536 in the middle of the spot, nothing at its edge
            r += (kr[k] * u) >> 24;
            g += (kg[k] * u) >> 24;
            b += (kb[k] * u) >> 24;
        }
        out[i] = Color((uint8_t)(r > 255 ? 255 : r), (uint8_t)(g > 255 ? 255 : g), (uint8_t)(b > 255 ? 255 : b));
    }
}

#endif
