#include <Arduino.h>
#include "backup.h"
#include "backup_codec.h"
#include "config.h"
#include "fs_compat.h"
#include "ledmap.h"
#include "settings.h"

#if defined(ESP8266)
#include <flash_hal.h>
#elif defined(ESP32)
#include <Preferences.h>
#endif

enum ReadResult {
    READ_OK,
    READ_NONE,   // there is no copy, or not a whole one
    READ_FAILED  // there may be one, but it could not be read now
};

// --- the place of the copy: how many bytes it can take, whether it holds exactly this image, write, read ---
// storeRead() gives the image in memory of its own, to be released with free().

#if defined(ESP8266)

static const uint32_t STORE_SIZE = 4096; // one erase sector

static uint32_t storeAddress() { return (uint32_t)EEPROM_start - 0x40200000; }

static uint32_t storeRoom() { return STORE_SIZE; }

static bool storeHolds(const uint8_t* image, uint32_t size) {
    uint32_t buf[16];
    for (uint32_t at = 0; at < size; at += sizeof(buf)) {
        uint32_t len = size - at < sizeof(buf) ? size - at : sizeof(buf);
        if (!ESP.flashRead(storeAddress() + at, buf, len) || memcmp(buf, image + at, len) != 0) return false;
    }
    return true;
}

// A power loss in the middle leaves a broken copy, which the CRC tells; the files are whole then, and the next
// start writes the copy again
static bool storeWrite(const uint8_t* image, uint32_t size) {
    // malloc() aligns the image, backupSize() rounds its size up to a word
    return ESP.flashEraseSector(storeAddress() / STORE_SIZE)
        && ESP.flashWrite(storeAddress(), reinterpret_cast<const uint32_t*>(image), size)
        && storeHolds(image, size);
}

static ReadResult storeRead(uint8_t*& image, uint32_t& size) {
    uint32_t header[BACKUP_HEADER_SIZE / 4];
    if (!ESP.flashRead(storeAddress(), header, sizeof(header))) return READ_FAILED;
    size = backupHeaderSize(reinterpret_cast<const uint8_t*>(header), STORE_SIZE);
    if (size == 0) return READ_NONE;
    image = (uint8_t*)malloc(size);
    if (image == nullptr) return READ_FAILED;
    if (ESP.flashRead(storeAddress(), reinterpret_cast<uint32_t*>(image), size)) return READ_OK;
    free(image);
    return READ_FAILED;
}

#elif defined(ESP32)

static const char* const NVS_NAMESPACE = "liana";
static const char* const NVS_KEY = "backup";
static const uint32_t NVS_ENTRY = 32; // bytes; NVS keeps a blob in entries of this size
// Entries left free: a page of 126 that NVS needs for itself and counts as free, and some for WiFi, which
// keeps the network and its password in the same partition
static const uint32_t NVS_RESERVE = 126 + 64;

static uint32_t storeRoom() {
    Preferences prefs;
    if (!prefs.begin(NVS_NAMESPACE, false)) return 0;
    // the new copy takes the place of the old one
    uint32_t entries = prefs.freeEntries() + prefs.getBytesLength(NVS_KEY) / NVS_ENTRY;
    prefs.end();
    return entries > NVS_RESERVE ? (entries - NVS_RESERVE) * NVS_ENTRY : 0;
}

static ReadResult storeRead(uint8_t*& image, uint32_t& size) {
    Preferences prefs;
    if (!prefs.begin(NVS_NAMESPACE, true)) return READ_NONE; // nothing has ever been written
    ReadResult result = READ_NONE;
    size = prefs.getBytesLength(NVS_KEY);
    if (size > 0) {
        image = (uint8_t*)malloc(size);
        if (image != nullptr && prefs.getBytes(NVS_KEY, image, size) == size) {
            result = READ_OK;
        } else {
            free(image);
            result = READ_FAILED;
        }
    }
    prefs.end();
    return result;
}

static bool storeHolds(const uint8_t* image, uint32_t size) {
    uint8_t* stored;
    uint32_t storedSize;
    if (storeRead(stored, storedSize) != READ_OK) return false;
    bool same = storedSize == size && memcmp(stored, image, size) == 0;
    free(stored);
    return same;
}

static bool storeWrite(const uint8_t* image, uint32_t size) {
    Preferences prefs;
    if (!prefs.begin(NVS_NAMESPACE, false)) return false;
    bool ok = prefs.putBytes(NVS_KEY, image, size) == size;
    if (!ok) {
        // NVS writes the new blob before it drops the old one, and there may be no room for two
        prefs.remove(NVS_KEY);
        ok = prefs.putBytes(NVS_KEY, image, size) == size;
    }
    prefs.end();
    return ok;
}

#else
#error "Unsupported board class"
#endif

// --- the files ---

// 0 when there is no such file
static uint32_t fileSize(const char* path) {
    if (!LIANA_FS.exists(path)) return 0;
    File file = LIANA_FS.open(path, "r");
    if (!file) return 0;
    uint32_t size = file.size();
    file.close();
    return size;
}

static bool fileRead(const char* path, uint8_t* to, uint32_t size) {
    File file = LIANA_FS.open(path, "r");
    if (!file) return false;
    int got = (int)file.read(to, size); // short or negative when it failed, see mapFileCount() in ledmap.cpp
    file.close();
    return got == (int)size;
}

// --- both together ---

// `image` has the files in it, see backupSeal()
static bool store(uint8_t* image, uint32_t configSize, uint32_t mapSize) {
    backupSeal(image, configSize, mapSize);
    uint32_t size = backupSize(configSize, mapSize);
    if (storeHolds(image, size)) return true;
    if (!storeWrite(image, size)) return false;
    Serial.printf(PSTR("Settings backed up, %u bytes\n"), (unsigned)size);
    return true;
}

static bool frozen = false;

void backupFreeze() {
    frozen = true;
}

void backupUpdate() {
    if (frozen) return;
    uint32_t configSize = fileSize(CONFIG_FILE_NAME);
    if (configSize == 0) return;
    uint32_t mapSize = ledmapStoredCount() > 0 ? fileSize(LEDMAP_FILE_NAME) : 0;

    uint32_t room = storeRoom();
    if (mapSize > 0 && backupSize(configSize, mapSize) > room) {
        Serial.println(F("LED map is too large to be backed up"));
        mapSize = 0;
    }
    bool ok = false;
    if (backupSize(configSize, mapSize) <= room) {
        uint8_t* image = (uint8_t*)malloc(backupSize(configSize, mapSize));
        if (image != nullptr) {
            uint8_t* config = image + BACKUP_HEADER_SIZE;
            if (fileRead(CONFIG_FILE_NAME, config, configSize)
                && (mapSize == 0 || fileRead(LEDMAP_FILE_NAME, config + configSize, mapSize))) {
                ok = store(image, configSize, mapSize) || (mapSize > 0 && store(image, configSize, 0));
            }
            free(image);
        }
    }
    // the next save or start tries again
    if (!ok) Serial.println(F("Failed to back up the settings"));
}

// Puts the map of the copy into the file system, the way an upload over HTTP does
static void restoreMap(const uint8_t* map, uint32_t size) {
    int count = 0;
    ledmapUploadBegin(true);
    ledmapUploadWrite(map, size);
    ledmapUploadEnd();
    const char* error = ledmapUploadFinish(count);
    if (error == nullptr) Serial.printf(PSTR("LED map restored: %d LEDs\n"), count);
    else Serial.printf(PSTR("LED map not restored: %s\n"), error);
}

void backupBegin() {
    if (settings.load()) {
        // A firmware without the copy has run here before, or the power went off between a save and its copy
        backupUpdate();
        return;
    }

    uint8_t* image;
    uint32_t size;
    ReadResult result = storeRead(image, size);
    if (result == READ_FAILED) {
        // the defaults for this time; not saved, as that would replace the copy
        Serial.println(F("Failed to read the settings backup"));
        return;
    }
    if (result == READ_OK) {
        if (backupValid(image, size)) {
            uint32_t configSize = backupGet32(image + 8);
            uint32_t mapSize = backupGet32(image + 12);
            const uint8_t* config = image + BACKUP_HEADER_SIZE;
            // The map goes first: once there is a config.json the files are the master again, and a map they
            // lack is one the user has removed. A power loss before that only repeats all of this.
            if (mapSize > 0 && ledmapStoredCount() == 0) restoreMap(config + configSize, mapSize);
            if (settings.loadFrom(reinterpret_cast<const char*>(config), configSize)) {
                Serial.println(F("Settings restored from the backup"));
            }
        }
        free(image);
    }
    // Restored or default. A config.json from the first start on also keeps the count of the room for a map
    // right (lmapMaxCount): on esp01s the block of the file decides whether there is any.
    settings.save();
}
