#ifndef palette_h
#define palette_h

#include "color.h"


struct Palette
{
    int numColors;
    Color *colors;

    /**
    * Get the interpolated color from the palette.
    * The argument is a floating number between 0 and 1
    */
    Color getPalColor(float i) {
        if (i<1) {
            int i0 = (int)(i*(numColors-1));
            float t0 = i*(numColors-1) - truncf(i*(numColors-1));
            return colors[i0].interpolate(colors[i0+1], t0);
        }
        else {return colors[numColors-1];} //avoid t0==0 when i==1
    }

    /**
    * Get the color of the palette without interpolation: the range 0..255 is cut into numColors
    * equal steps, one per color. 255 itself belongs to the last step.
    */
    Color getPalStep(byte level) {
        int k = level*numColors/255;
        return colors[k < numColors ? k : numColors-1];
    }

    /**
     * Gets the interpolated color with smooth cycling.
     * That is, color for i=0 is equal to color for i=1,
     * but between these values color go across all the palette.
     */
        Color getPalColorCycle(float i)
    {
        int i0 = (int)(i*numColors)%(numColors);
        int i1 = (int)(i*numColors+1)%(numColors);

        // decimal part is used to interpolate between the two colors
        float t0 = i*numColors - trunc(i*numColors);

        return colors[i0].interpolate(colors[i1], t0);
    }

    /**
     * The same as getPalColorCycle() in whole numbers, for the effects that ask for a color of every LED
     * in every frame: i is 0..65535 for one turn through the palette, 65536 being 0 again.
     * It gives the colors of getPalColorCycle(i / 65536.0f), bit for bit.
     */
    Color getPalColorCycle16(uint16_t i)
    {
        // the number of the color in the high 16 bits, the way from it to the next one in the low 16
        uint32_t s = (uint32_t)i*(uint32_t)numColors;
        uint32_t i0 = s >> 16;
        uint32_t i1 = i0+1 < (uint32_t)numColors ? i0+1 : 0; // no division: an ESP8266 has no divider
        uint32_t t = s & 0xFFFF;
        uint32_t u = 65536 - t;
        const Color& a = colors[i0];
        const Color& b = colors[i1];
        return Color((uint8_t)((a.r*u + b.r*t) >> 16), (uint8_t)((a.g*u + b.g*t) >> 16), (uint8_t)((a.b*u + b.b*t) >> 16));
    }

    /**
     * Finds random color from the palette that is visually different from given color
     */
    Color getDifferentColor(Color c) {
        Color newColor = c;
        int cycle = 10;
        while (cycle-- > 0)
        {
            Color c2 = getPalColor((float)rngb()/256);
            if (c.colorDiff(c2) > c.colorDiff(newColor)) {
                newColor = c2;
            }
        }
        return newColor;
    }

};

////////////////////////////////////////////////////////////////////////////////
// Palette registry: the index in PALETTES[] is the palette id used by the UI, WebSocket, MQTT and the config mask
////////////////////////////////////////////////////////////////////////////////
struct PaletteInfo
{
    const char* name;   // short technical name
    const char* title;  // label shown in the UI
    Palette* palette;
};

extern const PaletteInfo PALETTES[];
extern const int PALETTE_COUNT;

extern Palette PalFire; // the one the "fire" effect always burns with

#endif
