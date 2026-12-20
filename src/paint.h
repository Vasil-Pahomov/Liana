#ifndef PAINT_H
#define PAINT_H

#include <stddef.h>
#include <stdint.h>
#include "color.h"

// The message of the painting page (data/paint.js) with the new colors of some of the LEDs: a binary WebSocket
// message, see src/websocket.cpp. The page works out which LEDs a stroke of the brush touches and how the paint
// mixes there, so what comes is the final color of every LED that has changed; a repeated message does no harm.
//  0  u8  PAINT_MSG_TYPE
//  1  records of PAINT_RECORD_SIZE bytes: u16 number of the LED (little-endian), u8 r, u8 g, u8 b
// Binary and not JSON like the rest of the protocol: while a finger moves it comes 20 times a second, and the
// heap of an ESP8266 with a long strip has no room for a document with hundreds of colors.
// Header-only and Arduino-free so it can be unit tested on the host.

#define PAINT_MSG_TYPE 0x50 // 'P'
#define PAINT_RECORD_SIZE 5

// whether it is a message for a strip of `leds` LEDs: the type, at least one record and only whole ones, and no
// LED past the end of the strip
inline bool paintValid(const uint8_t* msg, size_t len, int leds) {
    if (msg == nullptr || len <= 1 || msg[0] != PAINT_MSG_TYPE) return false;
    if ((len - 1) % PAINT_RECORD_SIZE != 0) return false;
    for (size_t at = 1; at < len; at += PAINT_RECORD_SIZE) {
        if (((int)msg[at] | ((int)msg[at + 1] << 8)) >= leds) return false;
    }
    return true;
}

// puts the colors of a message that paintValid() has accepted into the picture, one color per LED
inline void paintApply(const uint8_t* msg, size_t len, Color* picture) {
    for (size_t at = 1; at < len; at += PAINT_RECORD_SIZE) {
        picture[(int)msg[at] | ((int)msg[at + 1] << 8)] = Color(msg[at + 2], msg[at + 3], msg[at + 4]);
    }
}

#endif
