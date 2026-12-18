#ifndef LED_GEOMETRY_H
#define LED_GEOMETRY_H

#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include "map_codec.h"

// Where every LED is in space, as the effects see it (docs/mapping.md, section 9): the map made by the mapper
// app reduced to four bytes a LED, or, without a usable map, the guess of a conic tree, which gives a height
// and nothing else.
// Header-only and Arduino-free so it can be unit tested on the host.

// ---------- what the effects read ----------

// x, y and z have one scale: GEO_UNITS is the largest extent of the garland, its height or its width about
// the axis (twice the largest distance of a LED from the axis along X or along Y), whichever is larger.
struct LedPos {
    uint8_t x;  // across: GEO_AXIS on the axis of the garland, grows to the right of a viewer at the front
    uint8_t y;  // depth: GEO_AXIS on the axis, grows from a viewer at the front to the back
    uint8_t z;  // height above the lowest LED
    uint8_t az; // azimuth about the axis, 256 to a turn: 0 is +X, 64 is +Y (the back), 128 is -X, 192 is -Y
                // (the front); it grows counter-clockwise for a viewer above the garland
};

#define GEO_UNITS 255
#define GEO_AXIS 128

struct LedGeometry {
    const LedPos* pos = nullptr; // one entry per LED of the strip
    int count = 0;
    bool mapped = false;         // the positions are those of the stored map; false: the conic guess
    bool axisFitted = false;     // the map says the Z axis is the fitted axis of the garland (LMAP_FLAG_Z_AXIS)
    // The box of the positions. Without a map it is that of the guess: every LED on the axis, heights up to 255.
    uint8_t xMin = GEO_AXIS, xMax = GEO_AXIS;
    uint8_t yMin = GEO_AXIS, yMax = GEO_AXIS;
    uint8_t zMax = 255;          // the lowest LED is always at 0
    uint32_t heightMul = 65536;  // see height()

    // Height of LED i as a share of the height of the garland: 0 at the lowest LED, 255 at the highest.
    // z itself reaches 255 only when the garland is taller than it is wide.
    uint8_t height(int i) const {
        return (uint8_t)(((uint32_t)pos[i].z * heightMul + 32768u) >> 16);
    }
};

// ---------- numbers ----------

// value * GEO_UNITS / extent rounded to the nearest whole, halves up, for either sign of `value`; extent > 0
inline int32_t geoScale(int32_t value, int32_t extent) {
    int32_t num = 2 * GEO_UNITS * value + extent;
    int32_t den = 2 * extent;
    int32_t q = num / den;
    if (num % den < 0) q--; // the division rounds towards zero, this makes it a floor
    return q;
}

inline uint8_t geoClamp8(int32_t v) {
    return v < 0 ? 0 : v > 255 ? 255 : (uint8_t)v;
}

// azimuth of the direction (x, y), see LedPos::az; 0 for a point on the axis, which has none
inline uint8_t geoAzimuth(int32_t x, int32_t y) {
    if (x == 0 && y == 0) return 0;
    float a = atan2f((float)y, (float)x) * (128.0f / 3.14159265358979f); // -128..128
    int v = (int)floorf(a + 0.5f);
    if (v < 0) v += 256;
    return (uint8_t)(v & 255);
}

// the way from azimuth `from` to azimuth `to` by the shorter arc, -128..127
inline int geoAzimuthDiff(uint8_t to, uint8_t from) {
    int d = (int)to - (int)from;
    if (d > 127) d -= 256;
    if (d < -128) d += 256;
    return d;
}

// a + (b - a) * k / n rounded to the nearest whole; 0 <= k <= n, n > 0
inline uint8_t geoLerp8(uint8_t a, uint8_t b, int k, int n) {
    return (uint8_t)(((int32_t)a * (n - k) + (int32_t)b * k + n / 2) / n);
}

// Brightness 0..255 of a soft band at `distance` from its middle: full in the middle, falling evenly to
// nothing at `halfWidth`
inline uint8_t geoBand(int32_t distance, int32_t halfWidth) {
    if (distance < 0) distance = -distance;
    if (halfWidth <= 0 || distance >= halfWidth) return 0;
    return (uint8_t)(255 - distance * 255 / halfWidth);
}

// ---------- pass 1 over the records: the extent of the garland ----------

struct GeoBounds {
    int32_t zMin = 32767;  // of the LEDs with coordinates, in units of the file
    int32_t zMax = -32768;
    int32_t xyMax = 0;     // the largest |x| or |y| among them
    uint32_t known = 0;    // LEDs with coordinates
    int32_t first[3] = { 0, 0, 0 }; // where the first of them is
    bool apart = false;    // some other one is somewhere else
};

inline void geoBoundsAdd(GeoBounds& b, const uint8_t* record) {
    if (lmapRecordQuality(record) == LMAP_QUALITY_NONE) return;
    int32_t x = lmapRecordCoord(record, 0);
    int32_t y = lmapRecordCoord(record, 1);
    int32_t z = lmapRecordCoord(record, 2);
    if (b.known == 0) {
        b.first[0] = x;
        b.first[1] = y;
        b.first[2] = z;
    } else if (x != b.first[0] || y != b.first[1] || z != b.first[2]) {
        b.apart = true;
    }
    if (x < 0) x = -x;
    if (y < 0) y = -y;
    if (x > b.xyMax) b.xyMax = x;
    if (y > b.xyMax) b.xyMax = y;
    if (z < b.zMin) b.zMin = z;
    if (z > b.zMax) b.zMax = z;
    b.known++;
}

// the length that becomes GEO_UNITS, in units of the file; 0 without LEDs
inline int32_t geoExtent(const GeoBounds& b) {
    if (b.known == 0) return 0;
    int32_t height = b.zMax - b.zMin;
    int32_t width = 2 * b.xyMax;
    return height > width ? height : width;
}

// A map tells where the LEDs are when two of its LEDs with coordinates are in different places. How good it
// is beyond that is the business of the app.
// Two LEDs apart also make the extent more than zero: they differ in height, or one of them is off the axis.
inline bool geoBoundsUsable(const GeoBounds& b) {
    return b.apart;
}

// ---------- pass 2: the positions ----------

// position of a record with coordinates
inline LedPos geoQuantize(const uint8_t* record, int32_t zMin, int32_t extent) {
    int32_t x = lmapRecordCoord(record, 0);
    int32_t y = lmapRecordCoord(record, 1);
    int32_t z = lmapRecordCoord(record, 2);
    LedPos p;
    p.x = geoClamp8(GEO_AXIS + geoScale(x, extent));
    p.y = geoClamp8(GEO_AXIS + geoScale(y, extent));
    p.z = geoClamp8(geoScale(z - zMin, extent));
    p.az = geoAzimuth(x, y); // from the coordinates of the file, which are finer than x and y
    return p;
}

// Takes the records in the order of the LEDs and writes their positions. A LED without coordinates
// (LMAP_QUALITY_NONE) gets a place on the straight line between its nearest neighbours along the wire that
// have them, in proportion to its number; its azimuth is that of the place it got, so of the rounded x and
// y: coarse next to the axis, and 0 on it. Before the first such neighbour and after the last one it is a
// copy of that neighbour, azimuth included, so that the two light up together.
struct GeoBuilder {
    LedPos* out = nullptr;
    int count = 0;
    int next = 0;       // records taken
    int lastKnown = -1; // the last LED with coordinates among them
    int32_t zMin = 0;
    int32_t extent = 1;
};

// `bounds` must be usable (geoBoundsUsable) and come from the same records
inline void geoBuildBegin(GeoBuilder& g, const GeoBounds& bounds, LedPos* out, int count) {
    g.out = out;
    g.count = count;
    g.next = 0;
    g.lastKnown = -1;
    g.zMin = bounds.zMin;
    g.extent = geoExtent(bounds);
}

// records past `count` are ignored
inline void geoBuildAdd(GeoBuilder& g, const uint8_t* record) {
    if (g.next >= g.count) return;
    int i = g.next++;
    if (lmapRecordQuality(record) == LMAP_QUALITY_NONE) return; // placed when the next neighbour comes

    LedPos p = geoQuantize(record, g.zMin, g.extent);
    g.out[i] = p;
    if (g.lastKnown < 0) {
        for (int j = 0; j < i; j++) g.out[j] = p;
    } else {
        const LedPos a = g.out[g.lastKnown];
        int n = i - g.lastKnown;
        for (int k = 1; k < n; k++) {
            LedPos& q = g.out[g.lastKnown + k];
            q.x = geoLerp8(a.x, p.x, k, n);
            q.y = geoLerp8(a.y, p.y, k, n);
            q.z = geoLerp8(a.z, p.z, k, n);
            q.az = geoAzimuth((int32_t)q.x - GEO_AXIS, (int32_t)q.y - GEO_AXIS);
        }
    }
    g.lastKnown = i;
}

// Places the LEDs after the last one with coordinates. Returns false when fewer than `count` records have
// come or none of them had coordinates; the positions mean nothing then.
inline bool geoBuildEnd(GeoBuilder& g) {
    if (g.next != g.count || g.lastKnown < 0) return false;
    for (int j = g.lastKnown + 1; j < g.count; j++) g.out[j] = g.out[g.lastKnown];
    return true;
}

// ---------- without a map ----------

// The guess the firmware has always made: the strip is wound evenly up a cone, so LED i of `count` is at the
// height 1 - sqrt(1 - i / count) of it. Every LED is put on the axis: the guess tells nothing about the sides.
inline void geoFillCone(LedPos* out, int count) {
    for (int i = 0; i < count; i++) {
        out[i].x = GEO_AXIS;
        out[i].y = GEO_AXIS;
        out[i].z = (uint8_t)floorf(255.0 * (1.0 - sqrtf(1.0 - (float)i / (float)count)));
        out[i].az = 0;
    }
}

// ---------- the description of the positions ----------

// Fills `g` for the `count` positions at `pos`: of a map (mapped) or of geoFillCone() (not mapped).
// Of a map the box is measured. The guess keeps the box it is made for, so that its height() is its z:
// the top of the cone is at 255, though the last LED is a little below it.
inline void geoFinish(LedGeometry& g, const LedPos* pos, int count, bool mapped, bool axisFitted) {
    g = LedGeometry();
    g.pos = pos;
    g.count = count;
    g.mapped = mapped && count > 0;
    g.axisFitted = g.mapped && axisFitted;
    if (g.mapped) {
        g.xMin = g.xMax = pos[0].x;
        g.yMin = g.yMax = pos[0].y;
        g.zMax = pos[0].z;
        for (int i = 1; i < count; i++) {
            if (pos[i].x < g.xMin) g.xMin = pos[i].x;
            if (pos[i].x > g.xMax) g.xMax = pos[i].x;
            if (pos[i].y < g.yMin) g.yMin = pos[i].y;
            if (pos[i].y > g.yMax) g.yMax = pos[i].y;
            if (pos[i].z > g.zMax) g.zMax = pos[i].z;
        }
    }
    // rounded so that zMax gives exactly 255; a garland with all its LEDs at one height has height 0 everywhere
    g.heightMul = g.zMax == 0 ? 0 : (255u * 65536u + g.zMax / 2u) / g.zMax;
}

// ---------- reading a map file ----------

// Reads the map of a strip of `leds` LEDs into `out` (`leds` entries). `source` gives the bytes of the file:
//     bool read(uint32_t offset, uint8_t* to, size_t len); // true when all `len` bytes have been read
// `size` is the size of the file; `buf` is working room of at least LMAP_HEADER_SIZE bytes, the file is read
// through it in two passes, so the map never has to be in memory as a whole.
// Returns nullptr, and whether the map has a fitted axis in `axisFitted`, or why the map cannot be used:
//   "format"  not a map file: a bad header, or a size other than the one the header gives
//   "count"   a map of another number of LEDs
//   "up"      the map does not say that +Z is up
//   "empty"   fewer than two of its LEDs have coordinates, or all of them are in one place
//   "read"    the source failed
// `out` holds nothing of use then: the caller fills it anew.
template <typename Source>
inline const char* geoLoad(Source& source, uint32_t size, LedPos* out, int leds,
                           uint8_t* buf, size_t bufLen, bool& axisFitted) {
    axisFitted = false;
    if (out == nullptr || buf == nullptr || bufLen < LMAP_HEADER_SIZE || leds < 1) return "format";
    if (size < LMAP_HEADER_SIZE) return "format";
    if (!source.read(0, buf, LMAP_HEADER_SIZE)) return "read";

    uint32_t count = lmapHeaderCount(buf, LMAP_HEADER_SIZE, 0xFFFF);
    if (count == 0 || size != lmapFileSize(count)) return "format";
    if (count != (uint32_t)leds) return "count";
    uint8_t flags = lmapHeaderFlags(buf);
    if ((flags & LMAP_FLAG_Z_UP) == 0) return "up";

    const uint32_t chunkRecords = (uint32_t)(bufLen / LMAP_RECORD_SIZE);

    GeoBounds bounds;
    for (uint32_t done = 0; done < count; ) {
        uint32_t n = count - done < chunkRecords ? count - done : chunkRecords;
        if (!source.read(lmapFileSize(done), buf, n * LMAP_RECORD_SIZE)) return "read";
        for (uint32_t i = 0; i < n; i++) geoBoundsAdd(bounds, buf + i * LMAP_RECORD_SIZE);
        done += n;
    }
    if (!geoBoundsUsable(bounds)) return "empty";

    GeoBuilder builder;
    geoBuildBegin(builder, bounds, out, leds);
    for (uint32_t done = 0; done < count; ) {
        uint32_t n = count - done < chunkRecords ? count - done : chunkRecords;
        if (!source.read(lmapFileSize(done), buf, n * LMAP_RECORD_SIZE)) return "read";
        for (uint32_t i = 0; i < n; i++) geoBuildAdd(builder, buf + i * LMAP_RECORD_SIZE);
        done += n;
    }
    // false only if the file has changed between the passes
    if (!geoBuildEnd(builder)) return "empty";

    axisFitted = (flags & LMAP_FLAG_Z_AXIS) != 0;
    return nullptr;
}

#endif
