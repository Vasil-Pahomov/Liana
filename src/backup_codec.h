#ifndef BACKUP_CODEC_H
#define BACKUP_CODEC_H

#include <stddef.h>
#include <stdint.h>
#include <string.h>

// Format of the copy of config.json and ledmap.bin that is kept outside the file system (backup.h).
// Arduino-free, so that the host tests reach it. All numbers are little-endian:
//
//  0  char[4]  "LBKP"
//  4  u8       version = 1
//  5  u8[3]    zeros
//  8  u32      size of config.json
// 12  u32      size of ledmap.bin, 0 without a map
// 16  u32      CRC-32 of everything but this field
// 20  config.json, ledmap.bin, zeros up to a multiple of 4 (the flash of ESP8266 is written in words)
//
// Both files are kept as they are, so a change of their own formats needs nothing here: they have versions of
// their own (SETTINGS_VERSION in settings.h, the header in map_codec.h). A copy of another version is taken for
// none, and the next save replaces it: a firmware that raises BACKUP_VERSION has to read the old one as well.
#define BACKUP_VERSION 1
#define BACKUP_HEADER_SIZE 20

inline uint32_t backupGet32(const uint8_t* p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

inline void backupPut32(uint8_t* p, uint32_t v) {
    for (int i = 0; i < 4; i++) p[i] = (uint8_t)(v >> (8 * i));
}

// CRC-32 (that of zip) of one more piece of data; the first one starts with crc = 0
inline uint32_t backupCrc(uint32_t crc, const uint8_t* data, size_t len) {
    crc = ~crc;
    while (len-- > 0) {
        crc ^= *data++;
        for (int bit = 0; bit < 8; bit++) crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
    }
    return ~crc;
}

// bytes of a copy that holds files of these sizes
inline uint32_t backupSize(uint32_t configSize, uint32_t mapSize) {
    return (BACKUP_HEADER_SIZE + configSize + mapSize + 3u) & ~3u;
}

inline uint32_t backupImageCrc(const uint8_t* image, uint32_t size) {
    uint32_t crc = backupCrc(0, image, BACKUP_HEADER_SIZE - 4);
    return backupCrc(crc, image + BACKUP_HEADER_SIZE, size - BACKUP_HEADER_SIZE);
}

// Writes the header and the padding of a copy; the files are in `image` already, config.json at
// BACKUP_HEADER_SIZE and the map right after it. `image` has backupSize() bytes.
inline void backupSeal(uint8_t* image, uint32_t configSize, uint32_t mapSize) {
    uint32_t size = backupSize(configSize, mapSize);
    uint32_t end = BACKUP_HEADER_SIZE + configSize + mapSize;
    memset(image + end, 0, size - end);
    memset(image, 0, BACKUP_HEADER_SIZE);
    memcpy(image, "LBKP", 4);
    image[4] = BACKUP_VERSION;
    backupPut32(image + 8, configSize);
    backupPut32(image + 12, mapSize);
    backupPut32(image + 16, backupImageCrc(image, size));
}

// Bytes of the copy that begins with this header; 0 when it is none, or larger than `capacity`
inline uint32_t backupHeaderSize(const uint8_t* header, uint32_t capacity) {
    if (memcmp(header, "LBKP", 4) != 0 || header[4] != BACKUP_VERSION) return 0;
    uint32_t configSize = backupGet32(header + 8);
    uint32_t mapSize = backupGet32(header + 12);
    // one by one first: the sum of two broken sizes may wrap around
    if (configSize == 0 || configSize > capacity || mapSize > capacity) return 0;
    uint32_t size = backupSize(configSize, mapSize);
    return size <= capacity ? size : 0;
}

// whether `image` of `size` bytes is a whole copy
inline bool backupValid(const uint8_t* image, uint32_t size) {
    return size >= BACKUP_HEADER_SIZE && backupHeaderSize(image, size) == size
        && backupGet32(image + 16) == backupImageCrc(image, size);
}

#endif
