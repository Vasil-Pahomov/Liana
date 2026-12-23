#ifndef SWEEP_H
#define SWEEP_H

#include <stdint.h>
#include "color.h"
#include "palette.h"
#include "led_geometry.h"

// The math of the effects "run", "wave", "spin" and "rise" (docs/mapping.md, section 9.4): a pattern
// that repeats along one direction of the garland and moves along it. The place of every LED along that
// direction is found once, when the effect starts (by "run", which may lose the map while it plays, in every
// frame: a multiplication per LED); a frame then costs a subtraction and a colour per LED,
// in whole numbers and with no division per LED (the rise takes a remainder for each ring in sight, two or
// three a frame): an ESP8266 has neither an FPU nor a divider, and there may be 1024 LEDs at 50 frames a
// second.
// The shape of the garland, sweepShape(), is what the fire (fire.h) goes by as well.
// Header-only and Arduino-free so it can be unit tested on the host. Nothing here is random: the direction
// and the twist are arguments.

// One period of the pattern in units of the phase: a whole palette, or the distance between two rings
#define SWEEP_PERIOD 65536L

// An extent of the box of the positions below this is the noise of the map, not a dimension of the
// garland: a straight garland is never mapped as exactly straight, and a pattern laid along such an extent
// would be a ripple of unrelated colours. The box of the noise spans 4-6 times its spread (the extreme LEDs
// of many): 20 of 255 holds a spread of 1% of the largest extent for up to 300 LEDs, and for 96% of maps
// of 1024 (a good map is within 1.5% of the height as a median, docs/mapping.md, section 8). A garland
// thinner than 8% of its height, a pole say, is an upright line for these effects; one lower than 8% of
// its length (5.5% when it runs at 45 degrees to the axes of the map), icicles with short drops or shallow
// swags, has no height: the run goes along its wire instead, and the rise changes its colour as a whole.
#define SWEEP_MIN_EXTENT 20

enum SweepKind {
    SWEEP_RINGS, // the palette by the height: horizontal bands that move up or down (the effect "run")
    SWEEP_WAVE,  // the palette across, by x: upright bands that move to the right or to the left
    SWEEP_SPIN   // the palette round the axis, by the azimuth; with a twist the bands are a helix
};

// ---------- the place of a LED ----------

// `value` of `extent` as a place: 0 at the start of the extent, the last unit of a period at its end.
// 0 for a garland that has no such extent, so that it changes colour as a whole.
inline int32_t sweepShare(int32_t value, int32_t extent) {
    if (extent < SWEEP_MIN_EXTENT) return 0;
    return value * (SWEEP_PERIOD - 1) / extent;
}

// the height of LED i as a place: 0 at the lowest LED, the last unit of a period at the highest
inline int32_t sweepHeight(const LedGeometry& geo, int i) {
    if (geo.zMax < SWEEP_MIN_EXTENT) return 0;
    return (int32_t)geo.height(i) * 257; // LedGeometry has done the division
}

// Whether the palette can be laid along the height: the positions are those of a map, and the garland has one
inline bool sweepHasHeight(const LedGeometry& geo) {
    return geo.mapped && geo.zMax >= SWEEP_MIN_EXTENT;
}

// How the wire goes round the axis of the garland from its first LED to its last, in 1/256 of a turn:
// the steps of the azimuth along the wire, summed. A steady winding counts within a few per cent (the
// topmost turns, with fewer than two LEDs each, are lost); a garland next to its axis counts the noise of
// the map, and so does one that crosses the axis, a zigzag on a wall: half a turn per crossing, one way or
// the other as the noise of the map in depth has it, so the crossings mostly cancel. The only use is the
// choice of one ring or two, and both are acceptable on such garlands.
inline int32_t sweepTurns(const LedGeometry& geo) {
    int32_t sum = 0;
    for (int i = 1; i < geo.count; i++) {
        sum += geoAzimuthDiff(geo.pos[i].az, geo.pos[i - 1].az);
    }
    return sum < 0 ? -sum : sum;
}

inline int32_t sweepRound(float v) { return (int32_t)floorf(v + 0.5f); }

// How points spread in a plane, given the sums of squares of their coordinates about the mean (suu, svv)
// and of the products (suv): the direction in which they spread the most, as a unit vector (cu, cv), and
// the sums of squares along it and across it. The direction points to +u, or to +v when it is closer to v
// than to u (on the diagonal between +u and -v, to +u): seen from above, to the right of a viewer at the front,
// or to the back; in an upright plane, to the right, or up. Floating point, once, when an effect starts.
// No sine or cosine: on an ESP8266 their tables would take a kilobyte of RAM.
struct SweepSpread {
    float cu, cv;
    float along, across;
};
inline SweepSpread sweepSpread(float suu, float svv, float suv) {
    SweepSpread s;
    const float half = (suu + svv) / 2, d = sqrtf((suu - svv) * (suu - svv) / 4 + suv * suv);
    s.along = half + d;
    s.across = half - d;
    s.cu = 1; // the same spread every way, or none: any direction
    s.cv = 0;
    if (d > 0) {
        // An eigenvector of the greater spread: the row of the greater of suu and svv in the matrix less
        // `across`. Its own entry, (suu - svv) / 2 + d or the other way round, is at least d, which is at
        // least |suv|, the other entry: the vector is never (0, 0), and it points as said above.
        float eu = suv, ev = (svv - suu) / 2 + d;
        if (suu >= svv) {
            eu = (suu - svv) / 2 + d;
            ev = suv;
        }
        const float norm = sqrtf(eu * eu + ev * ev);
        s.cu = eu / norm;
        s.cv = ev / norm;
    }
    return s;
}

// ---------- the shape of the garland ----------

// What the garland looks like to a pattern that goes round it. A garland that does not go round its axis has
// two azimuths about it, one for each half: a pattern laid by the azimuth would show two halves, each the
// same all over. So the effects first look at how the garland spreads about its middle (the standard
// deviation): seen from above, along its main direction and across it, and in the upright plane through
// that direction. The front of the map is the first view of the mapping, which need not face the garland,
// so the directions are found from the positions, not from the axes of the map.
enum SweepShapeKind {
    SWEEP_SHAPE_UPRIGHT, // an upright line, a pole, a single point: no extent seen from above
    SWEEP_SHAPE_LINE,    // a line with a height: slanted, sagging, swaying, leaning
    SWEEP_SHAPE_LEVEL,   // a level line: flat seen from above, and no height
    SWEEP_SHAPE_WALL,    // flat seen from above, with a height
    SWEEP_SHAPE_VOLUME   // anything else, a tree
};

struct SweepShape {
    SweepShapeKind kind = SWEEP_SHAPE_UPRIGHT;
    float cu = 1, cv = 0;   // seen from above, the main direction (SweepSpread), of (x, y)
    float lo = 0, hi = 0;   // along() of the first LED and of the last one on it
    int32_t extent = 0;     // from the first to the last, in whole units
    SweepSpread plane = { 1, 0, 0, 0 }; // in the upright plane through it, of (along(), z); not for UPRIGHT

    // the place of a LED on the main direction
    float along(const LedPos& p) const { return p.x * cu + p.y * cv; }
};

inline SweepShape sweepShape(const LedGeometry& geo, int count) {
    SweepShape s;
    if (count <= 0) return s;
    // The sums of the coordinates, of their squares and of their products: one pass, in whole numbers and exact
    int64_t sx = 0, sy = 0, sz = 0, sxx = 0, syy = 0, szz = 0, sxy = 0, sxz = 0, syz = 0;
    for (int i = 0; i < count; i++) {
        const int32_t x = geo.pos[i].x, y = geo.pos[i].y, z = geo.pos[i].z;
        sx += x;
        sy += y;
        sz += z;
        sxx += x * x;
        syy += y * y;
        szz += z * z;
        sxy += x * y;
        sxz += x * z;
        syz += y * z;
    }
    // ...and so the sums of squares and of products about the mean, times count
    const int64_t n = count;
    const float cxz = (float)(n * sxz - sx * sz), cyz = (float)(n * syz - sy * sz);

    // Seen from above: the main direction
    const SweepSpread top = sweepSpread((float)(n * sxx - sx * sx), (float)(n * syy - sy * sy),
                                        (float)(n * sxy - sx * sy));
    s.cu = top.cu;
    s.cv = top.cv;
    s.lo = 1e30f;
    s.hi = -1e30f;
    for (int i = 0; i < count; i++) {
        const float a = s.along(geo.pos[i]);
        if (a < s.lo) s.lo = a;
        if (a > s.hi) s.hi = a;
    }
    s.extent = sweepRound(s.hi - s.lo);
    if (s.extent < SWEEP_MIN_EXTENT) return s; // SWEEP_SHAPE_UPRIGHT

    // In the upright plane through the main direction: the main direction there
    s.plane = sweepSpread(top.along, (float)(n * szz - sz * sz), top.cu * cxz + top.cv * cyz);
    // Flat: seen from above, it spreads across its main direction less than a quarter as far as along it
    // (the sums of squares are 16 times apart), as a wall does while the noise of its depth stays below
    // about 7% of its width. The spread weighs every LED, and the farther a part lies apart, the smaller a
    // share of them changes the shape: a fifth two diameters of a tree off its edge, a tenth three (a coil
    // of spare LEDs on the floor); a lone LED far off does not, unless the garland has only a few dozen.
    // A line: in the plane it spreads across its main direction less than a quarter as far as along it;
    // unless it is flat, less than a sixteenth as far, both in the plane and across it. A tree, even a slim
    // one, is far thicker than that; an upright line that leans a little is not, though seen from above its
    // lean and the noise of its map may be about as large.
    const bool flat = top.across * 16 < top.along;
    const bool line = flat ? s.plane.across * 16 < s.plane.along
                           : s.plane.across * 256 < s.plane.along && top.across * 256 < s.plane.along;
    const bool level = geo.zMax < SWEEP_MIN_EXTENT;
    if (line && !level) s.kind = SWEEP_SHAPE_LINE;
    else if (!flat) s.kind = SWEEP_SHAPE_VOLUME;
    else s.kind = level ? SWEEP_SHAPE_LEVEL : SWEEP_SHAPE_WALL;
    return s;
}

// Fills field[0..count) with the place of every LED along the sweep of the kind, in units of the phase.
// `twist` is for SWEEP_SPIN only: the periods the pattern is turned by from the bottom to the top, -1, 0
// or 1; 0 for bands that stand upright.
//
// SWEEP_SPIN goes by the shape of the garland:
// - A line, upright, level, slanted, sagging or swaying, has nothing to turn in: the palette goes along it.
// - A wall has the pattern turn in its plane, about its middle, without a twist.
// - Anything else, a tree, has it turn round its axis.
inline void sweepField(const LedGeometry& geo, SweepKind kind, int twist, int* field, int count) {
    if (kind == SWEEP_RINGS) {
        for (int i = 0; i < count; i++) field[i] = sweepHeight(geo, i);
        return;
    }
    if (kind == SWEEP_WAVE) {
        const int32_t width = (int32_t)geo.xMax - geo.xMin;
        for (int i = 0; i < count; i++) field[i] = sweepShare((int32_t)geo.pos[i].x - geo.xMin, width);
        return;
    }

    const SweepShape shape = sweepShape(geo, count);
    switch (shape.kind) {
        case SWEEP_SHAPE_UPRIGHT:
            // next to the axis the azimuth is noise
            for (int i = 0; i < count; i++) field[i] = sweepHeight(geo, i);
            return;

        case SWEEP_SHAPE_LINE: {
            // the palette along the line: to the right, or up for a line closer to upright than to level
            auto on = [&geo, &shape](int i) {
                return shape.along(geo.pos[i]) * shape.plane.cu + geo.pos[i].z * shape.plane.cv;
            };
            float lo = 1e30f, hi = -1e30f;
            for (int i = 0; i < count; i++) {
                const float s = on(i);
                if (s < lo) lo = s;
                if (s > hi) hi = s;
            }
            // plane.along, the spread along the line, is above 0: it is at least half the sum of the spreads in
            // the plane, and the heights do spread (zMax >= SWEEP_MIN_EXTENT); so hi > lo
            const float scale = (float)(SWEEP_PERIOD - 1) / (hi - lo);
            for (int i = 0; i < count; i++) field[i] = sweepRound((on(i) - lo) * scale);
            return;
        }

        case SWEEP_SHAPE_LEVEL:
            // as the wave does, along its main direction
            for (int i = 0; i < count; i++) {
                field[i] = sweepShare(sweepRound(shape.along(geo.pos[i]) - shape.lo), shape.extent);
            }
            return;

        case SWEEP_SHAPE_WALL: {
            // The azimuth in the plane of the wall about its middle, in units of its box, so that a wall much
            // wider than it is tall has its colours round its middle as evenly as a square one. It grows
            // counter-clockwise for a viewer who has along() to the right: at the front, or on the right side
            // (+X) of a wall that is turned from the X axis of the map by more than 45 degrees. Both products
            // stay below 2 * 255 * 361.
            const float mid = (shape.lo + shape.hi) / 2;
            for (int i = 0; i < count; i++) {
                int32_t ax = sweepRound(2 * (shape.along(geo.pos[i]) - mid) * (float)geo.zMax);
                int32_t az = (2 * (int32_t)geo.pos[i].z - geo.zMax) * shape.extent;
                field[i] = (int32_t)geoAzimuth(ax, az) * (SWEEP_PERIOD / 256);
            }
            return;
        }

        case SWEEP_SHAPE_VOLUME:
            for (int i = 0; i < count; i++) {
                field[i] = (int32_t)geo.pos[i].az * (SWEEP_PERIOD / 256) + twist * sweepHeight(geo, i);
            }
            return;
    }
}

// The places along the wire, for a garland whose shape is not known: `inc` is the way from a LED to the next
// one in 1/256 of a period, negative to lay the pattern from the last LED to the first
inline void sweepWireField(int inc, int* field, int count) {
    for (int i = 0; i < count; i++) field[i] = i * inc * (int)(SWEEP_PERIOD / 256);
}

// ---------- the palette kinds ----------

// A frame: the palette lies along the sweep, one cycle to a period, and has moved by `phase` towards the
// greater places: up (SWEEP_RINGS), to the right of a viewer at the front (SWEEP_WAVE), counter-clockwise
// for a viewer above a garland that goes round its axis (SWEEP_SPIN; for a wall and a line see
// sweepField()), which at its front is to the right as well. The bands of a twisted spin climb when the
// twist and the step of the phase have the same sign.
inline void sweepPalette(const int* field, int count, uint16_t phase, Palette& palette, Color* out) {
    for (int i = 0; i < count; i++) {
        // a place may be negative (a spin twisted the other way): the conversion wraps it into the period
        out[i] = palette.getPalColorCycle16((uint16_t)(field[i] - phase));
    }
}

// ---------- rings of colour that rise on a dark garland ----------

// A ring has to be wider than the step between two turns of the wire, or it is not a ring but a spot that
// runs along the turn it happens to cross. So the rings are wide, half of the way from one to the next,
// and a garland of few turns gets one ring over its height at a time, not two.
#define SWEEP_RISE_MAX_RINGS 2
#define SWEEP_RISE_TWO_RINGS_TURNS 7 // the turns of the wire from which there are two rings over the height
// From the middle of a ring to its edge, of SWEEP_PERIOD. A power of two: no division per LED.
#define SWEEP_RISE_HALF_WIDTH 16384
// A colour of the palette whose brightest channel is below this is no colour for a ring: after the gamma
// table (src/brightness.h) it is next to nothing, and the ring would be a gap in the rhythm. Of the palettes
// in src/palette.cpp that is the black of "rainbow with stripes" and the first two colours of "fire".
#define SWEEP_RISE_DARK 64

// rings over the height of the garland at a time: 1 or 2
inline int sweepRiseRings(const LedGeometry& geo) {
    return sweepTurns(geo) >= SWEEP_RISE_TWO_RINGS_TURNS * 256 ? 2 : 1;
}

// the place of every LED for sweepRise(): `rings` periods over the height
inline void sweepRiseField(const LedGeometry& geo, int rings, int* field, int count) {
    for (int i = 0; i < count; i++) field[i] = sweepHeight(geo, i) * rings;
}

inline bool sweepIsLit(const Color& c) {
    return c.r >= SWEEP_RISE_DARK || c.g >= SWEEP_RISE_DARK || c.b >= SWEEP_RISE_DARK;
}

inline bool sweepSameColor(const Color& a, const Color& b) {
    return a.r == b.r && a.g == b.g && a.b == b.b;
}

// The n-th colour a ring can have, counting round and round: the colours of the palette that are seen
// (sweepIsLit), each one different from the one before it, and the last left out when it is the first
// again, so that two rings in a row never have one colour. Black when the palette has none.
inline Color sweepLitColor(const Palette& palette, uint32_t n) {
    uint32_t count = 0;
    int first = -1, last = -1;
    for (int i = 0; i < palette.numColors; i++) {
        const Color& c = palette.colors[i];
        if (!sweepIsLit(c) || (last >= 0 && sweepSameColor(palette.colors[last], c))) continue;
        if (first < 0) first = i;
        last = i;
        count++;
    }
    if (count == 0) return Color();
    if (count > 1 && sweepSameColor(palette.colors[last], palette.colors[first])) count--;
    uint32_t left = n % count;
    last = -1;
    for (int i = 0; i < palette.numColors; i++) {
        const Color& c = palette.colors[i];
        if (!sweepIsLit(c) || (last >= 0 && sweepSameColor(palette.colors[last], c))) continue;
        if (left == 0) return c;
        left--;
        last = i;
    }
    return Color();
}

// A frame of the rings. `field` is of sweepRiseField() with the same `rings`. `phase` is how far the rings
// have risen within a period and `ring` how many periods they have risen before that: the ring that enters
// at the bottom gets the next colour of the palette (sweepLitColor), and every ring keeps its colour all the
// way up. A ring is brightest in its middle and falls to nothing at its edges by a parabola: the gamma table
// applied to every frame narrows what is seen of it, and of a linear fall it leaves a third.
inline void sweepRise(const int* field, int count, int rings, uint16_t phase, uint32_t ring,
                      const Palette& palette, Color* out) {
    // The rings in sight, the highest first. A place is less than `rings` periods, so `e` below is at least
    // one period and less than rings + 2 of them.
    Color colors[SWEEP_RISE_MAX_RINGS + 1];
    for (int k = 0; k <= rings; k++) {
        colors[k] = sweepLitColor(palette, ring + (uint32_t)k);
    }
    for (int i = 0; i < count; i++) {
        // whole periods: the number of the ring the LED is in; the rest: how far it is below the upper
        // edge of that ring. The ring is the upper half of its period, the lower half is dark.
        uint32_t e = (uint32_t)phase + (uint32_t)(rings + 1) * SWEEP_PERIOD - (uint32_t)field[i];
        int32_t d = (int32_t)(e & 0xFFFF) - SWEEP_RISE_HALF_WIDTH;
        if (d < 0) d = -d;
        if (d >= SWEEP_RISE_HALF_WIDTH) {
            out[i] = Color();
            continue;
        }
        uint32_t level = 256 - ((uint32_t)(d * d) >> 20); // 256 in the middle, 1 next to the edge
        const Color& c = colors[(e >> 16) - 1];
        out[i] = Color((uint8_t)((c.r * level) >> 8), (uint8_t)((c.g * level) >> 8), (uint8_t)((c.b * level) >> 8));
    }
}

#endif
