#ifndef MAP_CODEC_H
#define MAP_CODEC_H

#include <stddef.h>
#include <stdint.h>

// Formats of the LED mapping mode (docs/mapping.md, sections 2 and 3): the base64 text of a frame mask, the
// mask itself, the header of the map file and the room rule for storing it.
// Header-only and Arduino-free so it can be unit tested on the host.

// ---------- base64 ----------

// value of a character of the standard alphabet (A-Z a-z 0-9 + /), -1 for anything else
inline int b64Value(char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

// Strict base64 decoder. Accepted: the standard alphabet, with or without the '=' padding. Everything else is
// an error: other characters (white space and the URL-safe alphabet included), padding that does not complete
// a group of four, a single character left over, and left-over bits that are not zero.
// Returns the number of bytes written to `out`, or -1 on an error or when they do not fit into `cap` bytes;
// the content of `out` is undefined then. Unlike libb64 of the Arduino cores, which skips what it does not
// know and has no output bound.
inline int b64Decode(const char* in, size_t len, uint8_t* out, size_t cap) {
    if (in == nullptr || out == nullptr) return -1;

    size_t pad = 0;
    while (pad < 2 && len > 0 && in[len - 1] == '=') {
        len--;
        pad++;
    }
    size_t tail = len % 4;
    if (tail == 1) return -1;                      // 6 bits do not make a byte
    if (pad > 0 && (len + pad) % 4 != 0) return -1; // padding is all or nothing

    size_t bytes = len / 4 * 3 + (tail == 0 ? 0 : tail - 1);
    if (bytes > cap) return -1;

    uint32_t acc = 0;
    int bits = 0;
    size_t n = 0;
    for (size_t i = 0; i < len; i++) {
        int v = b64Value(in[i]);
        if (v < 0) return -1; // also a '=' in the middle
        acc = (acc << 6) | (uint32_t)v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out[n++] = (uint8_t)(acc >> bits);
        }
    }
    if ((acc & ((1u << bits) - 1u)) != 0) return -1;
    return (int)n;
}

// ---------- frame mask ----------

// bytes of the mask of a strip of `leds` LEDs: one bit per LED
inline size_t mapMaskBytes(size_t leds) {
    return (leds + 7) / 8;
}

// LED i is lit when bit (i & 7) of byte (i >> 3) is set, the lowest bit first
inline bool mapMaskBit(const uint8_t* mask, size_t i) {
    return ((mask[i >> 3] >> (i & 7)) & 1) != 0;
}

// Time for a whole frame to reach the strip once it has been started, ms, rounded up: 10 us per byte at
// 800 kbit/s, then 300 us of idle line for the LEDs to latch (the newer WS2812B need that long)
inline int mapFrameMs(int leds, int bytesPerLed) {
    return (int)(((long)leds * bytesPerLed * 10L + 300L + 999L) / 1000L);
}

// ---------- map file (ledmap.bin) ----------
//  0  char[4] "LMAP"
//  4  u8      version = 1
//  5  u8      flags
//  6  u16     count, little-endian
//  8  u16     record size = 8, little-endian
// 10  u8[6]   reserved
// 16  count records of 8 bytes

#define LMAP_HEADER_SIZE 16
#define LMAP_RECORD_SIZE 8
#define LMAP_VERSION 1

// size of a map file of `count` LEDs
inline uint32_t lmapFileSize(uint32_t count) {
    return (uint32_t)LMAP_HEADER_SIZE + (uint32_t)LMAP_RECORD_SIZE * count;
}

// Checks the header of a map file: the magic, version 1, record size 8, 1 <= count <= maxCount. Read byte by
// byte, so the result does not depend on the byte order or the struct layout of the machine. The flags and
// the reserved bytes are not looked at. Returns the number of LEDs, 0 when the header is not valid (or `len`,
// the number of bytes at `header`, is less than LMAP_HEADER_SIZE); the file is lmapFileSize(count) bytes long.
inline uint32_t lmapHeaderCount(const uint8_t* header, size_t len, uint32_t maxCount) {
    if (header == nullptr || len < LMAP_HEADER_SIZE) return 0;
    if (header[0] != 'L' || header[1] != 'M' || header[2] != 'A' || header[3] != 'P') return 0;
    if (header[4] != LMAP_VERSION) return 0;
    uint32_t count = (uint32_t)header[6] | ((uint32_t)header[7] << 8);
    uint32_t recordSize = (uint32_t)header[8] | ((uint32_t)header[9] << 8);
    if (recordSize != LMAP_RECORD_SIZE) return 0;
    if (count < 1 || count > maxCount) return 0;
    return count;
}

// flags of the header, byte 5
#define LMAP_FLAG_Z_UP 0x01   // +Z is up
#define LMAP_FLAG_Z_AXIS 0x02 // the Z axis is the fitted axis of the garland; otherwise it goes through its centre

// flags of a header that lmapHeaderCount() has accepted
inline uint8_t lmapHeaderFlags(const uint8_t* header) {
    return header[5];
}

// A record: i16 x, i16 y, i16 z (little-endian), u8 quality, u8 views. The coordinates are the canonical
// ones times 32767: one scale on every axis, +Z up, the Z axis is the axis of the garland, the front faces -Y.
#define LMAP_QUALITY_NONE 0 // the LED has no coordinates: they are zero and mean nothing

// coordinate of a record: axis 0 is x, 1 is y, 2 is z
inline int32_t lmapRecordCoord(const uint8_t* record, int axis) {
    int32_t v = (int32_t)record[2 * axis] | ((int32_t)record[2 * axis + 1] << 8);
    return v >= 32768 ? v - 65536 : v;
}

inline uint8_t lmapRecordQuality(const uint8_t* record) {
    return record[6];
}

// A file system smaller than this has no room for the old map and the new one at once (esp01s: 64 KB with
// two free blocks), so there the new map is written in place of the old one instead of next to it
#define LMAP_SMALL_FS_BYTES (256UL * 1024UL)
// Blocks an upload leaves free: saving the settings writes a temporary copy of config.json, and the file
// system needs spare blocks to compact its metadata
#define LMAP_RESERVE_BLOCKS 2

inline bool lmapWritesInPlace(uint32_t fsTotal) {
    return fsTotal < LMAP_SMALL_FS_BYTES;
}

// Bytes of data a LittleFS file holds in `blocks` blocks of its own. Every block but the first begins with
// pointers to earlier blocks of the file, ctz(n) + 1 pointers of 4 bytes in block n (littlefs, lfs_ctz_index),
// 2 (blocks - 1) - popcount(blocks - 1) of them in all: two blocks of 4096 hold 8188 bytes, not 8192.
inline uint32_t lfsBlocksCapacity(uint32_t blocks, uint32_t blockSize) {
    if (blocks == 0) return 0;
    uint32_t last = blocks - 1;
    uint32_t ones = 0;
    for (uint32_t v = last; v != 0; v &= v - 1) ones++;
    uint32_t pointers = 2 * last - ones;
    uint64_t bytes = (uint64_t)blocks * blockSize;
    return bytes > 4ull * pointers ? (uint32_t)(bytes - 4ull * pointers) : 0;
}

// Blocks of its own a LittleFS file of `size` bytes takes. A file of at most `inlineMax` bytes takes none: it
// is kept in its directory entry (littlefs inlines files up to min(cache_size, block_size / 8) bytes).
inline uint32_t lfsFileBlocks(uint32_t size, uint32_t blockSize, uint32_t inlineMax) {
    if (size <= inlineMax || blockSize == 0) return 0;
    uint32_t blocks = size / blockSize;
    while (lfsBlocksCapacity(blocks, blockSize) < size) blocks++;
    return blocks;
}

// The largest map, in LEDs, that may be uploaded now; 0 when there is no room for any.
// fsTotal, fsUsed, blockSize: of the file system, bytes; existingSize: of the stored map, 0 when there is
// none; inlineMax: the largest file the file system keeps without a block of its own. Written in place, the
// new map also gets the blocks of the old one. The room is counted in whole blocks, LMAP_RESERVE_BLOCKS of
// them are left alone, and a map is as long as the rest can hold with the pointers of LittleFS.
inline uint32_t lmapMaxCount(uint32_t fsTotal, uint32_t fsUsed, uint32_t blockSize, uint32_t existingSize,
                             uint32_t maxLeds, uint32_t inlineMax = 0) {
    if (blockSize == 0 || fsUsed > fsTotal) return 0;
    uint32_t freeBlocks = (fsTotal - fsUsed) / blockSize;
    if (lmapWritesInPlace(fsTotal)) {
        freeBlocks += lfsFileBlocks(existingSize, blockSize, inlineMax);
    }
    if (freeBlocks <= (uint32_t)LMAP_RESERVE_BLOCKS) return 0;
    uint32_t room = lfsBlocksCapacity(freeBlocks - LMAP_RESERVE_BLOCKS, blockSize);
    if (room < (uint32_t)(LMAP_HEADER_SIZE + LMAP_RECORD_SIZE)) return 0;
    uint32_t count = (room - LMAP_HEADER_SIZE) / LMAP_RECORD_SIZE;
    return count < maxLeds ? count : maxLeds;
}

#endif
