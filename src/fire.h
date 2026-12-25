#ifndef FIRE_H
#define FIRE_H

#include <stdint.h>
#include <math.h>
#include "color.h"
#include "palette.h"
#include "led_geometry.h"
#include "sweep.h"

// The math of the "fire" effect (docs/mapping.md, section 9.4): tongues of flame that rush from the foot of
// the garland to its top and die out on the way.
//
// The flame is a field of random heat, smooth between its cells, that climbs the garland, and the higher it
// gets, the more of the heat is taken away. So a hot spot at the foot becomes a tongue that narrows as it
// climbs, and goes out: a weak one near the foot, a strong one at the top. There are two such fields. The
// broad one makes the tongues; the fine one is twice as fine and climbs faster, so the tongues never keep
// their shape and their edges flicker.
//
// The place of every LED is found once, when the effect starts. A frame is whole numbers with no division per
// LED: an ESP8266 has neither an FPU nor a divider.
// Header-only and Arduino-free so it can be unit tested on the host. The random numbers come from rngb().

// The cells of the fields lie in rows, one above another. A row enters at the foot and climbs as a whole.
#define FIRE_BROAD_ROWS 3  // rows over the height of the garland
#define FIRE_FINE_ROWS 6
#define FIRE_ROWS 8        // rows kept, a power of two; at least two more than there are over the height
#define FIRE_MAX_CELLS 16  // in a row of the broad field
#define FIRE_MAX_FINE (2 * FIRE_MAX_CELLS)

// How far the rows climb in a frame (FRAME_MS), in 1/256 of a row; less than a row
#define FIRE_BROAD_STEP 8  // the height of the garland in 96 frames, 1.9 s
#define FIRE_FINE_STEP 24  // in 64 frames, 1.3 s

// A cell of the broad field is this part of the height of the garland wide, so that a tongue is taller than wide;
// wider on a garland so long and low that it would take more than FIRE_MAX_CELLS
#define FIRE_CELLS_PER_HEIGHT 4

#define FIRE_BROAD_SHARE 170 // of 256: the broad field in the heat, the fine one has the rest
// The heat at the foot is twice the mean of the two fields, 0..510, less this: 0 (dark) .. 255 (the hottest)
#define FIRE_COLD 48
// what is taken away at the top, evenly less below it
#define FIRE_COOLING 290
// The LEDs of a garland without a height (SWEEP_MIN_EXTENT) all burn as those at this height do, of 255: as
// embers that flare up and go dim
#define FIRE_EMBERS 90

// The heat at which a flame has the first colour of the palette in full, unless the palette starts with black;
// see fireColor()
#define FIRE_GLOW 96

struct Fire {
    uint8_t broad[FIRE_ROWS][FIRE_MAX_CELLS];
    uint8_t fine[FIRE_ROWS][FIRE_MAX_FINE];
    uint8_t cells = 1; // in a row of the broad field, round the garland or along it; twice as many in the fine one
    // How far the fields have climbed, in 1/256 of a row. The high byte is the number of the row that is at
    // the foot or has just left it; the next one is on its way in. Rows are kept by their number modulo FIRE_ROWS.
    uint16_t broadRise = 0;
    uint16_t fineRise = 0;
};

// ---------- the place of a LED ----------

// How many cells of the broad field, 1 to FIRE_MAX_CELLS, there are over `length`, the way round a garland or
// along it, when it is `height` high
inline int fireCells(int32_t length, int32_t height) {
    if (height < SWEEP_MIN_EXTENT) return FIRE_MAX_CELLS;
    const int32_t n = (length * FIRE_CELLS_PER_HEIGHT + height / 2) / height;
    return n < 1 ? 1 : n > FIRE_MAX_CELLS ? FIRE_MAX_CELLS : (int)n;
}

// How wide a garland that goes round its axis is. A few LEDs that lie far off, as the start of the wire on the
// floor does, must not make the tongues of the whole tree narrow, so it is not the extent alone but also what the
// mean distance from the axis makes of it: on a cone wound evenly that is a third of the width at the foot.
// On a column it is a half, and the extent is the smaller one.
inline int32_t fireWidth(const LedGeometry& geo, const SweepShape& shape, int count) {
    float sum = 0;
    for (int i = 0; i < count; i++) {
        const float x = (float)((int)geo.pos[i].x - GEO_AXIS), y = (float)((int)geo.pos[i].y - GEO_AXIS);
        sum += sqrtf(x * x + y * y);
    }
    const int32_t wide = sweepRound(3 * sum / (float)count);
    return wide < shape.extent ? wide : shape.extent;
}

// Fills place[0..count) with where every LED is in the flame, and returns the cells in a row of the broad field.
// A place is the height, 0..255, in the low byte, and above it the way round the garland (a tree) or along it
// (a wall, a line: sweepShape()) in 1/256 of a cell of the broad field. An upright line is one tongue: next to
// the axis the azimuth is noise.
inline int firePlaces(const LedGeometry& geo, int* place, int count) {
    const SweepShape shape = sweepShape(geo, count);
    const bool round = shape.kind == SWEEP_SHAPE_VOLUME;
    int cells = 1;
    if (round) {
        cells = fireCells(fireWidth(geo, shape, count) * 22 / 7, geo.zMax);
    } else if (shape.kind != SWEEP_SHAPE_UPRIGHT) {
        // a row closes on itself, as a tree does; a wall does not and has a cell at either end, one more than
        // there are steps between them, so that its ends burn apart
        cells = fireCells(shape.extent, geo.zMax) + 1;
        if (cells > FIRE_MAX_CELLS) cells = FIRE_MAX_CELLS;
    }
    for (int i = 0; i < count; i++) {
        int32_t side;
        if (round) {
            side = (int32_t)geo.pos[i].az * cells;
        } else { // 0 all over an upright line, with its one cell
            side = (sweepShare(sweepRound(shape.along(geo.pos[i]) - shape.lo), shape.extent) * (cells - 1)) >> 8;
        }
        const int height = geo.zMax < SWEEP_MIN_EXTENT ? FIRE_EMBERS : geo.height(i);
        place[i] = (int)(side << 8) | height;
    }
    return cells;
}

// ---------- the fields ----------

// Lights the fire, with the cells of firePlaces(): it burns at its full height at once
inline void fireLight(Fire& fire, int cells) {
    fire.cells = (uint8_t)cells;
    fire.broadRise = 0;
    fire.fineRise = 0;
    for (int r = 0; r < FIRE_ROWS; r++) {
        for (int c = 0; c < FIRE_MAX_CELLS; c++) fire.broad[r][c] = rngb();
        for (int c = 0; c < FIRE_MAX_FINE; c++) fire.fine[r][c] = rngb();
    }
}

// The next frame. When a row has entered as a whole, the one that comes after it takes the place of the
// oldest, which is above the garland by then.
inline void fireRise(Fire& fire) {
    const uint8_t broadRow = (uint8_t)(fire.broadRise >> 8), fineRow = (uint8_t)(fire.fineRise >> 8);
    fire.broadRise = (uint16_t)(fire.broadRise + FIRE_BROAD_STEP);
    fire.fineRise = (uint16_t)(fire.fineRise + FIRE_FINE_STEP);
    if ((uint8_t)(fire.broadRise >> 8) != broadRow) {
        uint8_t* row = fire.broad[(broadRow + 2) & (FIRE_ROWS - 1)];
        for (int c = 0; c < FIRE_MAX_CELLS; c++) row[c] = rngb();
    }
    if ((uint8_t)(fire.fineRise >> 8) != fineRow) {
        uint8_t* row = fire.fine[(fineRow + 2) & (FIRE_ROWS - 1)];
        for (int c = 0; c < FIRE_MAX_FINE; c++) row[c] = rngb();
    }
}

// 0..255 to 0..255, level at both ends: a field has no creases at the edges of its cells
inline uint32_t fireSmooth(uint32_t t) {
    return (t * t * (768 - 2 * t)) >> 16;
}

// A field between its cells: `side` cells round (each row of `cols` closes on itself) and `row` rows, both in
// 1/256, side < cols * 256
inline uint32_t fireField(const uint8_t* cells, int stride, int cols, uint32_t side, uint16_t row) {
    const uint32_t c0 = side >> 8;
    const uint32_t c1 = c0 + 1 < (uint32_t)cols ? c0 + 1 : 0;
    const uint32_t s = fireSmooth(side & 0xFF), r = fireSmooth(row & 0xFF);
    const uint8_t* a = cells + ((row >> 8) & (FIRE_ROWS - 1)) * stride;
    const uint8_t* b = cells + (((row >> 8) + 1) & (FIRE_ROWS - 1)) * stride;
    return ((a[c0] * (256 - s) + a[c1] * s) * (256 - r) + (b[c0] * (256 - s) + b[c1] * s) * r) >> 16;
}

// the heat at a place of firePlaces(), 0..255
inline uint8_t fireHeat(const Fire& fire, int place) {
    const uint32_t height = (uint32_t)place & 0xFF, side = (uint32_t)place >> 8;
    const uint32_t broad = fireField(fire.broad[0], FIRE_MAX_CELLS, fire.cells, side,
                                     (uint16_t)(fire.broadRise - height * FIRE_BROAD_ROWS));
    const uint32_t fine = fireField(fire.fine[0], FIRE_MAX_FINE, 2 * fire.cells, 2 * side,
                                    (uint16_t)(fire.fineRise - height * FIRE_FINE_ROWS));
    const uint32_t mean2 = (broad * FIRE_BROAD_SHARE + fine * (256 - FIRE_BROAD_SHARE)) >> 7;
    return geoClamp8((int32_t)mean2 - FIRE_COLD - (int32_t)((height * FIRE_COOLING) >> 8));
}

// ---------- a frame ----------

// The colour of the heat: black at 0, the last colour of the palette at 255; two colours at least.
// A flame needs the dark, or there are no tongues, only a garland lit all over. A palette that starts with
// black, as "fire" does, has it and is laid over all of the heat. For any other one the heat up to FIRE_GLOW
// is a way out of the dark to its first colour, and the palette is laid over the rest.
inline Color fireColor(const Palette& palette, uint8_t heat) {
    if (heat == 255) return palette.colors[palette.numColors - 1];
    const Color& first = palette.colors[0];
    uint32_t s;
    if (first.r == 0 && first.g == 0 && first.b == 0) {
        s = (uint32_t)heat * (65536 / 255);
    } else if (heat < FIRE_GLOW) {
        const uint32_t k = (uint32_t)heat * (65536 / FIRE_GLOW);
        return Color((uint8_t)((first.r * k) >> 16), (uint8_t)((first.g * k) >> 16), (uint8_t)((first.b * k) >> 16));
    } else {
        s = (uint32_t)(heat - FIRE_GLOW) * (65536 / (255 - FIRE_GLOW));
    }
    // the number of the colour in the high 16 bits, the way from it to the next one in the low 16
    s *= (uint32_t)(palette.numColors - 1);
    const Color& a = palette.colors[s >> 16];
    const Color& b = palette.colors[(s >> 16) + 1];
    const uint32_t t = s & 0xFFFF, u = 65536 - t;
    return Color((uint8_t)((a.r * u + b.r * t) >> 16), (uint8_t)((a.g * u + b.g * t) >> 16),
                 (uint8_t)((a.b * u + b.b * t) >> 16));
}

inline void fireDraw(const Fire& fire, const int* place, int count, const Palette& palette, Color* out) {
    for (int i = 0; i < count; i++) {
        out[i] = fireColor(palette, fireHeat(fire, place[i]));
    }
}

#endif
