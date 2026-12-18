#include "ledmap.h"
#include "fs_compat.h"
#include "config.h"
#include "map_codec.h"

// total and used bytes and the block size of the file system; all zero when it is not mounted
static void fsUsage(uint32_t& total, uint32_t& used, uint32_t& blockSize)
{
#if defined(ESP8266)
    FSInfo info;
    if (LittleFS.info(info)) {
        total = info.totalBytes;
        used = info.usedBytes;
        blockSize = info.blockSize;
    } else {
        total = used = blockSize = 0;
    }
#else
    total = LittleFS.totalBytes();
    used = LittleFS.usedBytes();
    blockSize = 4096; // esp_littlefs uses the erase sector of the flash and has no call to ask for it
#endif
}

// The largest file LittleFS keeps in its directory entry, without a block of its own: min(cache_size,
// block_size / 8). The ESP8266 core sets cache_size 64 (LittleFS.h); esp_littlefs of the ESP32 core has
// CONFIG_LITTLEFS_CACHE_SIZE 512 and blocks of 4096. Counted the other way, a stored map of that size would
// add a block to the room of an upload in place that removing it does not free.
#if defined(ESP8266)
static const uint32_t FS_INLINE_MAX = 64;
#else
static const uint32_t FS_INLINE_MAX = 512;
#endif

// LEDs of the map file at `path`: its header is valid and its size is the one the header gives. 0 otherwise.
static int mapFileCount(const char* path)
{
    if (!LIANA_FS.exists(path)) return 0;
    File file = LIANA_FS.open(path, "r");
    if (!file) return 0;
    uint8_t header[LMAP_HEADER_SIZE];
    // a failed read is a short count on both cores; the ESP32 one gives (size_t)-1 for a file that is not open
    int got = (int)file.read(header, sizeof(header));
    size_t size = file.size();
    file.close();
    uint32_t count = lmapHeaderCount(header, got > 0 ? (size_t)got : 0, MAXLEDS);
    return (count > 0 && size == lmapFileSize(count)) ? (int)count : 0;
}

// room for a new map, in LEDs, and whether it would be written in place of the stored one
static int maxUploadCount(bool& inPlace)
{
    uint32_t total, used, blockSize;
    fsUsage(total, used, blockSize);
    inPlace = lmapWritesInPlace(total);

    uint32_t existing = 0;
    if (LIANA_FS.exists(LEDMAP_FILE_NAME)) {
        File file = LIANA_FS.open(LEDMAP_FILE_NAME, "r");
        if (file) {
            existing = file.size();
            file.close();
        }
    }
    return (int)lmapMaxCount(total, used, blockSize, existing, MAXLEDS, FS_INLINE_MAX);
}

int ledmapStoredCount()
{
    return mapFileCount(LEDMAP_FILE_NAME);
}

// see ledmapVersion()
static unsigned mapVersion = 0;

unsigned ledmapVersion()
{
    return mapVersion;
}

// the stored map as the source of geoLoad(), which reads it front to back, twice
struct MapFileSource {
    File& file;
    uint32_t at; // where the next read of the file starts

    bool read(uint32_t offset, uint8_t* to, size_t len) {
        if (offset != at && !file.seek(offset)) return false;
        int got = (int)file.read(to, len); // short or negative when it failed, see mapFileCount()
        at = offset + (got > 0 ? (uint32_t)got : 0);
        return got == (int)len;
    }
};

const char* ledmapLoadGeometry(LedPos* out, int leds, bool& axisFitted)
{
    axisFitted = false;
    if (!LIANA_FS.exists(LEDMAP_FILE_NAME)) return "nomap";
    File file = LIANA_FS.open(LEDMAP_FILE_NAME, "r");
    if (!file) return "nomap";

    // Not on the stack: this may run below a handler of WebSocket or MQTT (Player::select()), where less of
    // it is left. Small, because the map is read rarely: at the start and when it has changed.
    static uint8_t buf[8 * LMAP_RECORD_SIZE];
    MapFileSource source = { file, 0 };
    const char* error = geoLoad(source, (uint32_t)file.size(), out, leds, buf, sizeof(buf), axisFitted);
    file.close();
    return error;
}

LedmapInfo ledmapInfo()
{
    LedmapInfo info;
    info.count = ledmapStoredCount();
    info.present = info.count > 0;
    bool inPlace;
    info.maxCount = maxUploadCount(inPlace);
    return info;
}

// The upload that is being received. One at a time: the web server handles a request to its end before it
// looks at the next one.
static struct {
    File file;
    bool active = false;        // between begin and finish or abort
    bool opened = false;        // the file of this upload exists on the flash
    bool ended = false;         // its last piece has come
    bool inPlace = false;       // written to LEDMAP_FILE_NAME itself, not to the temporary file
    const char* error = nullptr; // the first thing that went wrong; the rest of the data is dropped then
    uint32_t received = 0;      // bytes written
    uint32_t expected = 0;      // size the header gives; 0 until the header has come
    int count = 0;              // LEDs the header gives
    int maxCount = 0;           // room there was at the start
} upload;

static const char* uploadPath()
{
    return upload.inPlace ? LEDMAP_FILE_NAME : LEDMAP_TMP_FILE_NAME;
}

// closes the file of the upload and removes it from the flash
static void uploadDiscard()
{
    if (upload.file) upload.file.close();
    if (upload.opened) {
        LIANA_FS.remove(uploadPath());
        // written in place, it was the file of the stored map for whoever read that meanwhile
        if (upload.inPlace) mapVersion++;
    }
    upload.opened = false;
}

static void uploadFail(const char* error)
{
    upload.error = error;
    uploadDiscard();
}

void ledmapRemove()
{
    uploadDiscard();
    upload.active = false;
    if (LIANA_FS.exists(LEDMAP_TMP_FILE_NAME)) LIANA_FS.remove(LEDMAP_TMP_FILE_NAME);
    if (LIANA_FS.exists(LEDMAP_FILE_NAME)) {
        LIANA_FS.remove(LEDMAP_FILE_NAME);
        mapVersion++;
    }
}

void ledmapUploadBegin(bool accepted)
{
    uploadDiscard(); // an upload that was never finished
    upload.active = true;
    upload.ended = false;
    upload.inPlace = false;
    upload.error = nullptr;
    upload.received = 0;
    upload.expected = 0;
    upload.count = 0;
    upload.maxCount = 0;

    // left by a power loss in the middle of an upload; removed before the room is measured
    if (LIANA_FS.exists(LEDMAP_TMP_FILE_NAME)) LIANA_FS.remove(LEDMAP_TMP_FILE_NAME);

    if (!accepted) {
        upload.error = "format";
        return;
    }
    upload.maxCount = maxUploadCount(upload.inPlace);
    if (upload.maxCount == 0) {
        upload.error = "space"; // the stored map, if any, is not touched
        return;
    }
    // Written in place, the new map needs the blocks of the old one, and they are free only once the old
    // file is gone: opening it for writing would keep them until the new content is committed.
    if (upload.inPlace && LIANA_FS.exists(LEDMAP_FILE_NAME)) {
        LIANA_FS.remove(LEDMAP_FILE_NAME);
        mapVersion++; // the old map is gone whatever becomes of this upload
    }
    upload.file = LIANA_FS.open(uploadPath(), "w");
    if (!upload.file) {
        upload.error = "space";
        return;
    }
    upload.opened = true;
}

void ledmapUploadWrite(const uint8_t* data, size_t len)
{
    if (!upload.active || upload.ended || upload.error != nullptr || len == 0) return;

    if (upload.expected == 0) {
        // The web server hands over full buffers of 1.4 KB or more, so the first piece holds the whole header
        // unless the whole file is shorter than a header
        uint32_t count = lmapHeaderCount(data, len, MAXLEDS);
        if (count == 0) {
            uploadFail("format");
            return;
        }
        if (count > (uint32_t)upload.maxCount) {
            uploadFail("space");
            return;
        }
        upload.count = (int)count;
        upload.expected = lmapFileSize(count);
    }
    // also the cap of the whole upload: the header check has limited `expected` to a map of MAXLEDS LEDs
    if (upload.received + len > upload.expected) {
        uploadFail("size");
        return;
    }
    if (upload.file.write(data, len) != len) {
        uploadFail("space");
        return;
    }
    upload.received += len;
}

void ledmapUploadEnd()
{
    if (!upload.active) return;
    if (upload.file) upload.file.close();
    upload.ended = true;
}

void ledmapUploadAbort()
{
    uploadDiscard();
    upload.active = false;
}

const char* ledmapUploadFinish(int& count)
{
    count = 0;
    if (!upload.active) return "format"; // the request had no file
    upload.active = false;

    const char* error = upload.error;
    if (error == nullptr && (!upload.ended || upload.expected == 0 || upload.received != upload.expected)) {
        error = "format"; // empty, or cut short
    }
    // The file system may report a full flash as late as when the file is closed, which returns nothing,
    // so what has got to the flash is read back and checked rather than trusted
    if (error == nullptr && mapFileCount(uploadPath()) != upload.count) {
        error = "space";
    }
    // LittleFS replaces an existing file atomically (see Settings::save): the old map or the new one stays
    if (error == nullptr && !upload.inPlace && !LIANA_FS.rename(LEDMAP_TMP_FILE_NAME, LEDMAP_FILE_NAME)) {
        error = "space";
    }
    if (error != nullptr) {
        uploadDiscard();
        return error;
    }
    upload.opened = false; // it is the map now
    mapVersion++;
    count = upload.count;
    return nullptr;
}
