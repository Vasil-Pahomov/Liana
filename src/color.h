#ifndef color_h
#define color_h

// Arduino-free except for println(), so that the color math can be unit tested on the host
#ifdef ARDUINO
#include <Arduino.h>
#else
#include <stdint.h>
#include <stdlib.h>
typedef uint8_t byte;
#endif

// pseudo random numbers, defined in Liana.cpp (tests provide their own)
unsigned int rng();

byte rngb();


struct Color
{
    union
    {
        struct
        {
            byte r;
            byte g;
            byte b;
        };
        byte raw[3];
    };

    inline Color() __attribute__((always_inline)) : r(0), g(0), b(0) {}

    // allow construction from R, G, B
    inline Color( uint8_t ir, uint8_t ig, uint8_t ib)  __attribute__((always_inline))
    : r(ir), g(ig), b(ib)
    {
    }

    // allow construction from 32-bit (really 24-bit) bit 0xRRGGBB color code
    inline Color( uint32_t colorcode)  __attribute__((always_inline))
    : r((colorcode >> 16) & 0xFF), g((colorcode >> 8) & 0xFF), b((colorcode >> 0) & 0xFF)
    {
    }

    //interpolates between this color and provided.
    //x is from 0 to 1, 0 gives this color, 1 gives provided color, values between give interpolation
    Color interpolate(Color color, float x)
    {
        int r0 = x*(color.r - r) + r;
        int g0 = x*(color.g - g) + g;
        int b0 = x*(color.b - b) + b;
        return Color(r0, g0, b0);
    }

    //creates color with decreased brightness
    Color brightness(byte k) {
        int r0 = r * (int)k / 255;
        int g0 = g * (int)k / 255;
        int b0 = b * (int)k / 255;
        return Color(r0, g0, b0);
    }

    //fades (decreases all RGB channels brightness) this color by k
    void fade(byte k)
    {
      if (r>=k) { r=r-k; } else { r=0; }
      if (g>=k) { g=g-k; } else { g=0; }
      if (b>=k) { b=b-k; } else { b=0; }
    }

    //fades color separately for each channel
    void fade3(byte dr, byte dg, byte db)
    {
      if (r>=dr) { r=r-dr; } else { r=0; }
      if (g>=dg) { g=g-dg; } else { g=0; }
      if (b>=db) { b=b-db; } else { b=0; }
    }

    //adds another color up to saturation
    void addSaturate(Color color)
    {
      r = ( (r + color.r) <= 255) ? (r + color.r) : 255;
      g = ( (g + color.g) <= 255) ? (g + color.g) : 255;
      b = ( (b + color.b) <= 255) ? (b + color.b) : 255;
    }

    //returns visual difference between colors (a kind of)
    int colorDiff(Color c) {
      return abs(r-c.r) + abs(g-c.g) + abs(b-c.b);
    }

#ifdef ARDUINO
    void println() {
        Serial.print(F("r="));Serial.print(r);
        Serial.print(F("g="));Serial.print(g);
        Serial.print(F("b="));Serial.println(b);
    }
#endif
} ;

// Parses "#RRGGBB" (the form colors have in the JSON API). Returns false and leaves `out` alone for anything else.
inline bool colorFromHex(const char* s, Color& out)
{
    if (s == nullptr || s[0] != '#') return false;
    uint32_t code = 0;
    for (int i = 1; i <= 6; i++) {
        char ch = s[i];
        int digit;
        if (ch >= '0' && ch <= '9') digit = ch - '0';
        else if (ch >= 'a' && ch <= 'f') digit = ch - 'a' + 10;
        else if (ch >= 'A' && ch <= 'F') digit = ch - 'A' + 10;
        else return false; // includes the end of a string that is too short
        code = (code << 4) | (uint32_t)digit;
    }
    if (s[7] != '\0') return false;
    out = Color(code);
    return true;
}

#endif
