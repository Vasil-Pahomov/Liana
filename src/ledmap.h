#ifndef LEDMAP_H
#define LEDMAP_H

#include <Arduino.h>
#include "led_geometry.h"

// The map of LED positions made by the mapper app (docs/mapping.md, sections 2.2 and 3), a file on the flash
// file system. The firmware keeps it, gives it back and reads the positions of the LEDs from it for the
// effects (section 9).
// The format, its checks and the room rule are in map_codec.h, what the effects get of the map is in
// led_geometry.h; the host tests reach both.

struct LedmapInfo {
    bool present;   // a valid map is stored
    int count;      // LEDs in it, 0 without a map
    int maxCount;   // the largest map there is room for now, in LEDs; 0: this unit cannot store one
};

LedmapInfo ledmapInfo();

// LEDs of the stored map; 0 when there is none, or the file is not a valid map
int ledmapStoredCount();

// removes the map and whatever an unfinished upload has left
void ledmapRemove();

// A number that changes whenever the stored map does: it has been replaced or removed, by any of the calls
// here. Whoever has read the map (Player, for the engine) compares it with the number it has read the map at.
unsigned ledmapVersion();

// Reads the positions of the LEDs of a strip of `leds` LEDs from the stored map into `out` (`leds` entries).
// Returns nullptr, and whether the map has a fitted axis in `axisFitted`, or why there is nothing to use:
// "nomap" (no map is stored) or one of the reasons of geoLoad() in led_geometry.h ("format", "count", "up",
// "empty", "read"). `out` holds nothing of use then.
const char* ledmapLoadGeometry(LedPos* out, int leds, bool& axisFitted);

// Upload of a new map, received in pieces. A file system of LMAP_SMALL_FS_BYTES or more gets the new map next
// to the old one and then swaps them, so a failed upload keeps the old map; a smaller one (esp01s) gets it
// written in place of the old map, which is gone then even when the upload fails: the app keeps the master copy.
//
// ledmapUploadBegin(), any number of ledmapUploadWrite(), then ledmapUploadEnd() when the last piece has come
// or ledmapUploadAbort() when the sender has gone; ledmapUploadFinish() tells the outcome. All of them may be
// called in any state: what does not fit the state is ignored, and a begin drops an upload left unfinished.

// accepted = false: the upload is not what is expected (the wrong form field); its data is thrown away
void ledmapUploadBegin(bool accepted);
void ledmapUploadWrite(const uint8_t* data, size_t len);
void ledmapUploadEnd();
void ledmapUploadAbort();
// Stores the uploaded map. Returns nullptr and its number of LEDs in `count`, or the reason it was not
// stored: "format" (no upload at all, a bad header, fewer bytes than the header says), "size" (more bytes
// than the header says), "space" (no room, or the file system failed to write). Nothing of a failed upload
// stays on the flash.
const char* ledmapUploadFinish(int& count);

#endif
