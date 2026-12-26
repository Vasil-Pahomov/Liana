#ifndef RAIN_H
#define RAIN_H

#include <stdint.h>
#include <math.h>
#include "color.h"
#include "palette.h"
#include "led_geometry.h"
#include "sweep.h"

// The math of the effects "circles" and "drops" (docs/mapping.md, section 9.4): balls of light on a dark
// garland. A ball has a centre in space, a radius and a colour, and lights every LED inside it: the most at
// its centre, nothing at its edge. Where balls overlap, their colours add up, each of red, green and blue by
// itself, until it is full.
//
// - "circles": a ball appears where a LED is, with no radius, and grows while it goes dim. On the surface of
//   a tree that is a circle that spreads.
// - "drops": a ball of one size runs down the garland from its top to its foot, faster and faster.
// The sizes of the balls are shares of the height of the garland (rainSize()).
//
// The distance is the straight one, through the garland: on a tree a circle is what a ball that grows from a
// point of the surface cuts out of it. That needs no notion of the surface, so it holds for a wall and a line
// as well, and a LED deep in the branches is lit as the ones around it are.
//
// A frame is whole numbers with no division per LED: for every ball, a comparison for a LED above or below it,
// three multiplications for one beside it and eight for one inside. An ESP8266 has neither an FPU nor a
// divider. What happens once for a ball in a frame may divide, and the birth of a drop, a few times a
// second, uses floating point and looks at every LED once.
// Header-only and Arduino-free so it can be unit tested on the host. The random numbers come from rng().

// A place is counted in 1/16 of a unit of LedPos: a ball that grows or moves by less than a unit in a frame
// would otherwise do so in jumps
#define RAIN_SUB_SHIFT 4
#define RAIN_SUB (1 << RAIN_SUB_SHIFT)

#define RAIN_FRAMES_PER_SECOND 50 // 1000 / FRAME_MS of config.h, which needs a board to be included

// ---------- random numbers ----------

// 0..65535. Not the lowest bits of rng(): those of the generator of the tests repeat after a few numbers
inline uint32_t rainRandom16() {
    return (rng() >> 8) & 0xFFFF;
}

// 0..n-1, each as likely as another; n up to 65536
inline int rainRandomBelow(int n) {
    return (int)((rainRandom16() * (uint32_t)n) >> 16);
}

// whether something that happens `perSecond` times a second on average happens in this frame
inline bool rainChance(int perSecond) {
    return rainRandom16() < (uint32_t)(perSecond * 65536 / RAIN_FRAMES_PER_SECOND);
}

// A colour of the palette for a ball: one of its own colours, any of them as likely as another, and not a
// mixture of two neighbours. A mixture of red and green is a dim yellow, and two such balls that overlap
// show nothing new; a red ball and a green one show yellow where they do. The colours that are next to
// nothing after the gamma table are left out, as the rings of "rise" leave them out (sweepLitColor()): such a
// ball would be a gap in the rhythm. Black when the palette has no colour to be seen.
inline Color rainColor(const Palette& palette) {
    return sweepLitColor(palette, rainRandom16());
}

// ---------- the garland ----------

// What the sizes of the balls are shares of, in units of LedPos: the height of the garland, but not less than
// half its largest extent. A garland much wider than tall, a curtain, icicles, a wire that sags between its
// hooks, would have balls smaller than the way from a LED to the next one; and one that has no height at all
// (SWEEP_MIN_EXTENT) has nothing else to go by.
inline int32_t rainSize(const LedGeometry& geo) {
    return geo.zMax > GEO_UNITS / 2 ? geo.zMax : GEO_UNITS / 2;
}

// ---------- a ball ----------

// Adds the light of a ball to out[0..count): the centre (cx, cy, cz) and the radius are in 1/16 of a unit,
// `peak` is the brightness at the centre, 0..256. The brightness falls to nothing at the radius: by a parabola
// of the distance, or, for a `solid` ball, by its fourth power, so that the ball is bright nearly to its edge.
// The centre may be outside the garland, up to 32767 from zero either way. The radius is 4095 at most, 16 times
// the extent of the map, and that of a solid ball 2978: the division below is in whole numbers, and of a larger
// ball it would leave light at the edge. The effects ask for 1730 at most, and for 408 for a solid one.
inline void rainBall(const LedPos* pos, int count, int32_t cx, int32_t cy, int32_t cz, uint32_t radius,
                     uint32_t peak, bool solid, const Color& color, Color* out) {
    if (radius == 0 || peak == 0) return; // nothing to light, and nothing to divide by
    // The heights the ball reaches, in whole units. Most of the LEDs are above or below them, and those are
    // passed by with no multiplication.
    const int32_t lo = cz - (int32_t)radius, hi = cz + (int32_t)radius;
    if (hi < 0 || lo > (GEO_UNITS << RAIN_SUB_SHIFT)) return;
    const uint32_t zLo = lo <= 0 ? 0 : (uint32_t)lo >> RAIN_SUB_SHIFT;
    const uint32_t zSpan = (hi >= (GEO_UNITS << RAIN_SUB_SHIFT) ? GEO_UNITS : (uint32_t)hi >> RAIN_SUB_SHIFT) - zLo;
    const uint32_t rr = radius * radius;
    // The square of the distance, q, is below rr where it is used, so q * inv is below 2^32: q / rr in 1/2^32,
    // short by less than one part in `inv`, which is 256 or more
    const uint32_t inv = 0xFFFFFFFFu / rr;
    // a channel of the colour at the centre, in 1/256; times `u` below, 65536 at most, it stays below 2^32
    const uint32_t kr = color.r * peak, kg = color.g * peak, kb = color.b * peak;
    for (int i = 0; i < count; i++) {
        if ((uint32_t)pos[i].z - zLo > zSpan) continue; // below zLo the difference wraps to a huge number
        const int32_t dx = ((int32_t)pos[i].x << RAIN_SUB_SHIFT) - cx;
        const int32_t dy = ((int32_t)pos[i].y << RAIN_SUB_SHIFT) - cy;
        const int32_t dz = ((int32_t)pos[i].z << RAIN_SUB_SHIFT) - cz;
        const uint32_t q = (uint32_t)(dx * dx) + (uint32_t)(dy * dy) + (uint32_t)(dz * dz);
        if (q >= rr) continue;
        const uint32_t t = (q * inv) >> 16;                           // 0..65535 from the centre to the edge
        const uint32_t u = 65536 - (solid ? (t * t) >> 16 : t);       // 65536 at the centre
        Color& c = out[i];
        const uint32_t r = c.r + ((kr * u) >> 24), g = c.g + ((kg * u) >> 24), b = c.b + ((kb * u) >> 24);
        c.r = r > 255 ? 255 : (uint8_t)r;
        c.g = g > 255 ? 255 : (uint8_t)g;
        c.b = b > 255 ? 255 : (uint8_t)b;
    }
}

inline void rainDark(Color* out, int count) {
    for (int i = 0; i < count; i++) out[i] = Color();
}

// ---------- circles ----------

#define RAIN_CIRCLES_PER_SECOND 5
// A circle lives this many frames, 1.6 s: it grows evenly from nothing, and goes dim from full to nothing
// slowly at first and fast at the end, by the cube of its age: half way it still has 7/8 of its brightness,
// and it has half of it after four fifths of its life.
#define RAIN_CIRCLE_LIFE 80
// Its radius half way through its life, in % of the size of the garland (rainSize()): of a circle at the foot
// and of one at the top, evenly between them. The radius of a circle is where its light is half of what it is
// at its centre, and not where it ends: after the gamma table what is next to its edge is hardly seen, and a
// circle measured by its edge would look smaller than its size.
#define RAIN_CIRCLE_FOOT 15
#define RAIN_CIRCLE_TOP 5
// The edge of a circle, where its light ends, is this many times, in 1/128, its radius: the square root of
// two, as the light falls by a parabola
#define RAIN_CIRCLE_EDGE 181
// Circles at a time: there are 8 on average. A circle that finds no room is not born: about once a week.
#define RAIN_CIRCLES 24

struct RainCircle {
    uint16_t x, y, z;   // the centre, in 1/16 of a unit
    uint16_t reach;     // the radius at the end of the life, in 1/16 of a unit
    uint8_t age;        // frames lived; RAIN_CIRCLE_LIFE: none, the place is free
    Color color;
};

// The last radius, in 1/16 of a unit, of a circle born where LED i is: twice the radius half way through its life.
// On a garland without a height every circle is as one half way up.
inline uint32_t rainCircleReach(const LedGeometry& geo, int i) {
    const int32_t h = geo.zMax >= SWEEP_MIN_EXTENT ? geo.height(i) : 128;
    return (uint32_t)(rainSize(geo) * (2 * RAIN_SUB) * (RAIN_CIRCLE_FOOT * (255 - h) + RAIN_CIRCLE_TOP * h)
                      / (100 * 255));
}

// the radius in 1/16 of a unit and the brightness at the centre, 0..256, of a circle at an age
inline uint32_t rainCircleRadius(const RainCircle& c) {
    return (uint32_t)c.reach * c.age / RAIN_CIRCLE_LIFE;
}
// its edge, in 1/16 of a unit from the centre: 1730 at most, on a garland 255 tall
inline uint32_t rainCircleEdge(const RainCircle& c) {
    return rainCircleRadius(c) * RAIN_CIRCLE_EDGE / 128;
}
inline uint32_t rainCirclePeak(const RainCircle& c) {
    const uint32_t life = RAIN_CIRCLE_LIFE, age = c.age;
    return 256 - 256 * age * age * age / (life * life * life); // the cube of 80 times 256 is below 2^27
}

inline void rainCirclesBegin(RainCircle* circles) {
    for (int k = 0; k < RAIN_CIRCLES; k++) circles[k].age = RAIN_CIRCLE_LIFE;
}

// A circle is born where LED i is, when there is room for it. Returns whether it was.
inline bool rainCircleBorn(RainCircle* circles, const LedGeometry& geo, int i, const Color& color) {
    for (int k = 0; k < RAIN_CIRCLES; k++) {
        RainCircle& c = circles[k];
        if (c.age < RAIN_CIRCLE_LIFE) continue;
        c.x = (uint16_t)(geo.pos[i].x << RAIN_SUB_SHIFT);
        c.y = (uint16_t)(geo.pos[i].y << RAIN_SUB_SHIFT);
        c.z = (uint16_t)(geo.pos[i].z << RAIN_SUB_SHIFT);
        c.reach = (uint16_t)rainCircleReach(geo, i);
        c.age = 0;
        c.color = color;
        return true;
    }
    return false;
}

// The next frame: the circles grow older, and a new one may be born at a random LED
inline void rainCirclesStep(RainCircle* circles, const LedGeometry& geo, int count, const Palette& palette) {
    for (int k = 0; k < RAIN_CIRCLES; k++) {
        if (circles[k].age < RAIN_CIRCLE_LIFE) circles[k].age++;
    }
    if (count > 0 && rainChance(RAIN_CIRCLES_PER_SECOND)) {
        const int i = rainRandomBelow(count);
        rainCircleBorn(circles, geo, i, rainColor(palette));
    }
}

inline void rainCirclesDraw(const RainCircle* circles, const LedPos* pos, int count, Color* out) {
    rainDark(out, count);
    for (int k = 0; k < RAIN_CIRCLES; k++) {
        const RainCircle& c = circles[k];
        if (c.age >= RAIN_CIRCLE_LIFE) continue;
        rainBall(pos, count, c.x, c.y, c.z, rainCircleEdge(c), rainCirclePeak(c), false, c.color, out);
    }
}

// ---------- drops ----------

#define RAIN_DROPS_PER_SECOND 3
// A drop is this many frames on its way, 1 s: from where it touches the first LED on it to where it has left the
// last one. Down a tree that is from above its top to below its foot.
#define RAIN_DROP_LIFE 50
#define RAIN_DROP_RADIUS 10 // % of the height of the garland
// The garland never waits longer than this many frames for a drop: births by chance alone would leave it dark
// for a second or longer every two minutes. With it there are 3.3 drops a second, one in eleven born so.
#define RAIN_DROP_WAIT 40
// Drops at a time: there are 3 on average. A drop that finds no room is not born: once in some hours.
#define RAIN_DROPS 12
// A drop passes the LED it is born for no farther off than this share of its radius, in 1/4: there the LED
// still gets two thirds of the light of the drop
#define RAIN_DROP_NEAR 3
// On a tree the side is let out for a LED outside it, so that its drop passes it, but no more than this many
// times, in 1/16: the drop of a LED farther out falls straight down through it, and not along a side that would
// leave the tree far behind
#define RAIN_DROP_OUT 24
// A line is straight when no more than one in this many of its LEDs is farther from it than RAIN_DROP_NEAR
#define RAIN_DROP_STRAY 16

// the radius of a drop, in 1/16 of a unit
inline uint32_t rainDropRadius(const LedGeometry& geo) {
    return (uint32_t)(rainSize(geo) * RAIN_SUB * RAIN_DROP_RADIUS / 100);
}

inline int16_t rainClamp16(float v) {
    return v < -32767.0f ? (int16_t)-32767 : v > 32767.0f ? (int16_t)32767 : (int16_t)sweepRound(v);
}

// What the drops find their way by
struct RainSlope {
    // How far from the axis the LEDs are at a height, in units of LedPos: the straight line through all of
    // them, at + by * z. A cone has `by` below zero, a column and a wall have none.
    float at = 0;
    float by = 0;
    // The garland goes round its axis (SWEEP_SHAPE_VOLUME), has a height and narrows or widens by it, a tree:
    // the drops run down its side
    bool round = false;
    // The garland is one straight line that slants, the rail of a staircase: the drops run down along it, all
    // of them one way, from way[0..2] to way[3..5] (x, y and z, in 1/16 of a unit)
    bool line = false;
    int16_t way[6] = { 0, 0, 0, 0, 0, 0 };
};

// The sums the line is found by, over the LEDs at the height `from` and above. Whole numbers, the distance
// from the axis in 1/16 of a unit: what is left of them where the LEDs are all at one height or all as far
// from the axis is nothing, and not what floating point rounds to.
struct RainSums {
    int64_t n = 0, sr = 0, sz = 0, szr = 0, szz = 0, srr = 0;
};
inline RainSums rainSums(const LedGeometry& geo, int count, int from) {
    RainSums s;
    for (int i = 0; i < count; i++) {
        if (geo.pos[i].z < from) continue;
        const float x = (float)((int)geo.pos[i].x - GEO_AXIS), y = (float)((int)geo.pos[i].y - GEO_AXIS);
        const int32_t r = sweepRound(sqrtf(x * x + y * y) * RAIN_SUB), z = geo.pos[i].z;
        s.n++;
        s.sr += r;
        s.sz += z;
        s.szr += z * r;
        s.szz += z * z;
        s.srr += (int64_t)r * r;
    }
    return s;
}

// The side of a tree is a line of least squares. Two things would bend it away:
// - LEDs that lie on the floor, the start of the wire or a coil of spare LEDs: they are far from the axis at no
//   height, and the line would cross the axis below the top of the tree. So the lowest eighth of the height
//   is left out; a cone loses nothing by that.
// - The noise of the map on a garland that does not narrow: it has a slope of chance. So there is a slope only
//   when it explains a tenth of how the distances spread, as the side of any tree does many times over;
//   otherwise the line is upright, at the mean distance.
inline RainSlope rainSlope(const LedGeometry& geo, int count) {
    RainSlope s;
    if (count <= 0) return s;
    const bool tall = geo.zMax >= SWEEP_MIN_EXTENT;
    const RainSums m = rainSums(geo, count, tall ? geo.zMax / 8 : 0); // the highest LED is always among them
    const float covar = (float)(m.n * m.szr - m.sz * m.sr), spread = (float)(m.n * m.szz - m.sz * m.sz);
    const float spreadR = (float)(m.n * m.srr - m.sr * m.sr);
    float by = 0; // in 1/16 of a unit, as the distances are
    if (tall && spread > 0 && covar * covar >= 0.1f * spread * spreadR) by = covar / spread;
    s.by = by / RAIN_SUB;
    s.at = ((float)m.sr - by * (float)m.sz) / (float)m.n / RAIN_SUB;
    const SweepShape shape = sweepShape(geo, count);
    // A column or a net under a ceiling goes round its axis too, but has no side that slants: there a drop
    // falls through its LED, as on a wall
    s.round = tall && shape.kind == SWEEP_SHAPE_VOLUME && by != 0;
    if (shape.kind != SWEEP_SHAPE_LINE || !tall) return s;

    // A line with a height. Its middle and its direction in space, upwards: the main direction of the shape
    // seen from above, and in the upright plane through that.
    int32_t sx = 0, sy = 0, sz = 0;
    for (int i = 0; i < count; i++) {
        sx += geo.pos[i].x;
        sy += geo.pos[i].y;
        sz += geo.pos[i].z;
    }
    const float mx = (float)sx / (float)count, my = (float)sy / (float)count, mz = (float)sz / (float)count;
    float ux = shape.cu * shape.plane.cu, uy = shape.cv * shape.plane.cu, uz = shape.plane.cv;
    if (uz < 0) {
        ux = -ux;
        uy = -uy;
        uz = -uz;
    }
    // Where its LEDs are along it, and how many are off it. One that sags or sways is no straight line, nor
    // is one with a bend; a few LEDs the map has put elsewhere do not make it one of those.
    const float radius = (float)rainDropRadius(geo) / RAIN_SUB, reach = radius * RAIN_DROP_NEAR / 4;
    float lo = 1e30f, hi = -1e30f;
    int stray = 0;
    for (int i = 0; i < count; i++) {
        const float px = (float)geo.pos[i].x - mx, py = (float)geo.pos[i].y - my, pz = (float)geo.pos[i].z - mz;
        const float t = px * ux + py * uy + pz * uz;
        if (px * px + py * py + pz * pz - t * t > reach * reach) {
            stray++;
            continue;
        }
        if (t < lo) lo = t;
        if (t > hi) hi = t;
    }
    // ...and it slants: a level line that one LED far above it has given a height has nowhere to run down
    if (stray * RAIN_DROP_STRAY > count || (hi - lo) * uz < (float)SWEEP_MIN_EXTENT) return s;
    s.line = true;
    // from where a drop touches its upper end to where it has left its lower one
    hi += radius;
    lo -= radius;
    s.way[0] = rainClamp16((mx + ux * hi) * RAIN_SUB);
    s.way[1] = rainClamp16((my + uy * hi) * RAIN_SUB);
    s.way[2] = rainClamp16((mz + uz * hi) * RAIN_SUB);
    s.way[3] = rainClamp16((mx + ux * lo) * RAIN_SUB);
    s.way[4] = rainClamp16((my + uy * lo) * RAIN_SUB);
    s.way[5] = rainClamp16((mz + uz * lo) * RAIN_SUB);
    return s;
}

struct RainDrop {
    int16_t ax, ay, az; // where it starts, in 1/16 of a unit
    int16_t bx, by, bz; // where it ends
    uint8_t age;        // frames lived; RAIN_DROP_LIFE: none, the place is free
    Color color;
};

// The way of a drop born for LED j: a straight line from above the top of the garland to below its foot, far
// enough for the drop to be out of it at both ends; rainDropTrim() then cuts it to where the drop lights LEDs.
// But for a straight line that slants, the drop passes LED j no farther off than RAIN_DROP_NEAR, whatever the
// garland, so every LED is lit by the drops born for it.
// - On a tree it runs down the side where LED j is seen from the axis, as far from the axis as the LEDs are
//   at every height (RainSlope): where a LED deep in the branches would send its own drop, lower down, there
//   may be no LED to light. For a LED that is too far from the side, in the branches or out of them, the side
//   is drawn in or let out just as much as brings the drop near enough.
// - On a straight line that slants it runs along the line, whatever the LED. The few LEDs that are off the
//   line (RAIN_DROP_STRAY) get what light reaches them, or none.
// - On any other garland it falls straight down through LED j.
inline void rainDropWay(RainDrop& d, const LedGeometry& geo, const RainSlope& slope, int j) {
    if (slope.line) {
        d.ax = slope.way[0];
        d.ay = slope.way[1];
        d.az = slope.way[2];
        d.bx = slope.way[3];
        d.by = slope.way[4];
        d.bz = slope.way[5];
        return;
    }
    const float radius = (float)rainDropRadius(geo) / RAIN_SUB;
    const float x = (float)((int)geo.pos[j].x - GEO_AXIS), y = (float)((int)geo.pos[j].y - GEO_AXIS);
    const float top = (float)geo.zMax + radius, foot = -radius;
    float xTop = x, yTop = y, xFoot = x, yFoot = y; // straight down through the LED
    if (slope.round) {
        const float r = sqrtf(x * x + y * y), here = slope.at + slope.by * (float)geo.pos[j].z;
        const float reach = radius * RAIN_DROP_NEAR / 4;
        // how far from the axis the drop passes at the height of the LED: where the side is, if that is near enough
        const float pass = here < r - reach ? r - reach : here > r + reach ? r + reach : here;
        // The side at the top and at the foot of the way. Above a top that is a point it goes on to the other
        // side of the axis. Where the side is none at the height of the LED, would have to be let out too far,
        // or is so steep on an odd map that it leaves the numbers, the drop falls straight down.
        const float atTop = slope.at + slope.by * top, atFoot = slope.at + slope.by * foot;
        const float limit = (float)GEO_UNITS;
        if (here > 0 && pass * 16 <= RAIN_DROP_OUT * here && atTop >= -limit && atTop <= limit && atFoot >= -limit
            && atFoot <= limit) {
            // the direction of the LED from the axis; one on the axis has none, any will do
            const float k = pass / here, ux = r > 0 ? x / r : 1, uy = r > 0 ? y / r : 0;
            xTop = ux * k * atTop;
            yTop = uy * k * atTop;
            xFoot = ux * k * atFoot;
            yFoot = uy * k * atFoot;
        }
    }
    d.ax = rainClamp16((GEO_AXIS + xTop) * RAIN_SUB);
    d.ay = rainClamp16((GEO_AXIS + yTop) * RAIN_SUB);
    d.az = rainClamp16(top * RAIN_SUB);
    d.bx = rainClamp16((GEO_AXIS + xFoot) * RAIN_SUB);
    d.by = rainClamp16((GEO_AXIS + yFoot) * RAIN_SUB);
    d.bz = rainClamp16(foot * RAIN_SUB);
}

// Cuts the way of a drop to the stretch on which it lights LEDs: from where it touches the first LED on its way
// to where it has left the last one. Down a wall that changes nothing, and down a tree next to nothing: the
// way ends where the drop leaves the lowest turn of the wire on its side. On a garland that has nothing above
// most of its LEDs, a net that hangs aslant, a wire that sags, a ball, a drop from above the top would be in
// the air for most of its second, and the garland dark for half of the time: there it falls past its LED and
// the ones next to it alone.
// Once for a drop. Whole numbers for every LED, nine multiplications of 32 bits and two to four of 64: which
// LEDs the drop passes, and how far along the way the first and the last of them are. Floating point, to the
// sixteenth of a unit, for the LEDs near those two alone, a seventh of the LEDs of a tree: the drop passes a
// quarter of them. By the count of the operations that is 3 to 4 ms for 500 LEDs on an ESP8266; not measured.
inline void rainDropTrim(RainDrop& d, const LedGeometry& geo, int count) {
    // Whole units to sort the LEDs by, with a way that has its ends rounded to them
    const int32_t ax = d.ax >> RAIN_SUB_SHIFT, ay = d.ay >> RAIN_SUB_SHIFT, az = d.az >> RAIN_SUB_SHIFT;
    const int32_t ux = (d.bx >> RAIN_SUB_SHIFT) - ax, uy = (d.by >> RAIN_SUB_SHIFT) - ay;
    const int32_t uz = (d.bz >> RAIN_SUB_SHIFT) - az;
    // each of ux, uy, uz is within 4096, and a LED within 2303 of the start: the sums below stay within 32 bits
    const int32_t length2 = ux * ux + uy * uy + uz * uz;
    const float dx = (float)(d.bx - d.ax), dy = (float)(d.by - d.ay), dz = (float)(d.bz - d.az);
    const float length = sqrtf(dx * dx + dy * dy + dz * dz); // in 1/16 of a unit, as all the floats here
    if (length2 == 0 || length <= 0) return;
    // The rounding is worth less than three units. A LED no farther from the line of the way than the radius
    // and three units may be in the drop, and one within the radius less three units is in it for sure.
    const int32_t units = (int32_t)(rainDropRadius(geo) >> RAIN_SUB_SHIFT), lengthUnits = (int32_t)sqrtf((float)length2) + 1;
    const int32_t reach = (units + 3) * (units + 3), sure = units > 3 ? (units - 3) * (units - 3) : 0;
    const int32_t spare = 3 * lengthUnits;
    // How far along the way, times its length, the LEDs are that the drop passes for sure: from `low` to `high`
    int32_t low = 0, high = 0;
    bool any = false, some = false;
    for (int i = 0; i < count; i++) {
        const LedPos& p = geo.pos[i];
        const int32_t px = (int32_t)p.x - ax, py = (int32_t)p.y - ay, pz = (int32_t)p.z - az;
        const int32_t along = px * ux + py * uy + pz * uz;
        const int32_t far2 = px * px + py * py + pz * pz; // the LED from the start of the way, squared
        // the LED from the line of the way, squared, is far2 - along^2 / length2: most are not within its reach
        const int64_t along2 = (int64_t)along * along;
        if (far2 > reach && (int64_t)(far2 - reach) * length2 > along2) continue;
        any = true;
        // for sure: near the line, and beside the way itself, not beyond one of its ends
        if (along < spare || along > length2 - spare) continue;
        if (far2 > sure && (int64_t)(far2 - sure) * length2 > along2) continue;
        if (!some || along < low) low = along;
        if (!some || along > high) high = along;
        some = true;
    }
    if (!any) return; // a way that lights nothing: as it is
    // The first LED the drop touches is no farther along the way than the radius after the one at `low`, and
    // the last no earlier than the radius before the one at `high`: the LEDs between are left out. Where no
    // LED is passed for sure, all that may be in the drop are gone through.
    const int32_t window = (units + 6) * lengthUnits;
    const float radius = (float)rainDropRadius(geo), sx = (float)d.ax, sy = (float)d.ay, sz = (float)d.az;
    const float wx = dx / length, wy = dy / length, wz = dz / length;
    float first = 0, last = 0; // how far along the way the drop comes to its first LED and leaves the last
    any = false;
    for (int i = 0; i < count; i++) {
        const LedPos& p = geo.pos[i];
        const int32_t px = (int32_t)p.x - ax, py = (int32_t)p.y - ay, pz = (int32_t)p.z - az;
        const int32_t along = px * ux + py * uy + pz * uz;
        if (some && along > low + window && along < high - window) continue;
        const int32_t far2 = px * px + py * py + pz * pz;
        if (far2 > reach && (int64_t)(far2 - reach) * length2 > (int64_t)along * along) continue;
        // To the sixteenth of a unit: where on the way the drop is nearest to the LED, how far from it the LED
        // is, and with that the chord of the drop the LED is in
        const float fx = (float)((int32_t)p.x * RAIN_SUB) - sx, fy = (float)((int32_t)p.y * RAIN_SUB) - sy;
        const float fz = (float)((int32_t)p.z * RAIN_SUB) - sz;
        const float at = fx * wx + fy * wy + fz * wz;
        const float ox = fx - at * wx, oy = fy - at * wy, oz = fz - at * wz;
        const float chord2 = radius * radius - (ox * ox + oy * oy + oz * oz);
        // out of the drop, or so near its edge (beyond 0.998 of the radius) that it gets no light of it
        if (chord2 <= radius * radius / 256) continue;
        const float chord = sqrtf(chord2);
        if (at + chord <= 0 || at - chord >= length) continue; // beyond an end of the way: never reached
        if (!any || at - chord < first) first = at - chord;
        if (!any || at + chord > last) last = at + chord;
        any = true;
    }
    if (!any) return;
    float from = first / length, to = last / length;
    if (from < 0) from = 0;
    if (to > 1) to = 1;
    if (from >= to) return;
    d.ax = rainClamp16(sx + dx * from);
    d.ay = rainClamp16(sy + dy * from);
    d.az = rainClamp16(sz + dz * from);
    d.bx = rainClamp16(sx + dx * to);
    d.by = rainClamp16(sy + dy * to);
    d.bz = rainClamp16(sz + dz * to);
}

// Where a drop is at its age, in 1/16 of a unit: it starts at rest and gains speed evenly, so the share of
// the way it has run is the square of the share of its time
inline int32_t rainDropAt(int32_t from, int32_t to, int age) {
    return from + (to - from) * (age * age) / (RAIN_DROP_LIFE * RAIN_DROP_LIFE);
}

inline void rainDropsBegin(RainDrop* drops) {
    for (int k = 0; k < RAIN_DROPS; k++) drops[k].age = RAIN_DROP_LIFE;
}

// A drop that passes LED j of `count` is born, when there is room for it. Returns whether it was.
inline bool rainDropBorn(RainDrop* drops, const LedGeometry& geo, const RainSlope& slope, int count, int j,
                         const Color& color) {
    for (int k = 0; k < RAIN_DROPS; k++) {
        RainDrop& d = drops[k];
        if (d.age < RAIN_DROP_LIFE) continue;
        rainDropWay(d, geo, slope, j);
        if (!slope.line) rainDropTrim(d, geo, count); // the way along a line is cut to it as it is
        d.age = 0;
        d.color = color;
        return true;
    }
    return false;
}

// The next frame: the drops run on, and a new one may be born on the way through a random LED: by chance, or
// because the last one was born RAIN_DROP_WAIT frames ago
inline void rainDropsStep(RainDrop* drops, const LedGeometry& geo, const RainSlope& slope, int count,
                          const Palette& palette) {
    int youngest = RAIN_DROP_LIFE;
    for (int k = 0; k < RAIN_DROPS; k++) {
        if (drops[k].age < RAIN_DROP_LIFE) drops[k].age++;
        if (drops[k].age < youngest) youngest = drops[k].age;
    }
    const bool chance = rainChance(RAIN_DROPS_PER_SECOND); // a number of rng() in every frame, born or not
    if (count > 0 && (chance || youngest >= RAIN_DROP_WAIT)) {
        const int j = rainRandomBelow(count);
        rainDropBorn(drops, geo, slope, count, j, rainColor(palette));
    }
}

inline void rainDropsDraw(const RainDrop* drops, const LedGeometry& geo, int count, Color* out) {
    rainDark(out, count);
    const uint32_t radius = rainDropRadius(geo);
    for (int k = 0; k < RAIN_DROPS; k++) {
        const RainDrop& d = drops[k];
        if (d.age >= RAIN_DROP_LIFE) continue;
        rainBall(geo.pos, count, rainDropAt(d.ax, d.bx, d.age), rainDropAt(d.ay, d.by, d.age),
                 rainDropAt(d.az, d.bz, d.age), radius, 256, true, d.color, out);
    }
}

#endif
