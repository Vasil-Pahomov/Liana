#include <new>
#include <NeoPixelBus.h>
#include "color.h"
#include "palette.h"
#include "anim.h"
#include "brightness.h"
#include "config.h"
#include "settings.h"
#include "NeoPixelWrapper.h"
#include "math.h"
#include "hw_led.h"
#include "timeutil.h"
#include "map_codec.h"
#include "ledmap.h"
#include "paint.h"

NeoPixelWrapper * strip;

Anim anim;

// gamma correction (BRI table) and global brightness
static inline RgbColor toStripColor(const Color& c, int brightness) {
    byte r = (int)pgm_read_byte_near(BRI + c.r) * brightness / 256;
    byte g = (int)pgm_read_byte_near(BRI + c.g) * brightness / 256;
    byte b = (int)pgm_read_byte_near(BRI + c.b) * brightness / 256;
    return RgbColor(r, g, b);
}

// heap left to WiFi, TCP, the web server and JSON after the engine buffers are reallocated at runtime
#define HEAP_RESERVE 4096

static size_t freeHeap() { return ESP.getFreeHeap(); }

static size_t largestFreeBlock() {
#if defined(ESP8266)
    return ESP.getMaxFreeBlockSize();
#else
    return ESP.getMaxAllocHeap();
#endif
}

// bytes per LED in the buffer of the strip driver; RGBW strips take 4
static size_t stripBytesPerLed(int type) {
    return (type == NeoPixelType_Rgbw || type == NeoPixelType_Grbw) ? 4 : 3;
}

// buffers of the strip driver: the ESP32 RMT method keeps a second one for sending, the ESP8266 UART method one
#if defined(ESP32)
#define STRIP_BUFFERS 2
#else
#define STRIP_BUFFERS 1
#endif

// whether the engine for this strip leaves HEAP_RESERVE free; checked before a runtime reallocation,
// so that the unit keeps working (or restarts on purpose) rather than running out of memory later
static bool enoughHeapFor(int leds, int type) {
    size_t total = (size_t)leds * (sizeof(LedPos) + 2 * (2 * sizeof(Color) + sizeof(int)))
                 + STRIP_BUFFERS * (size_t)leds * stripBytesPerLed(type) + sizeof(NeoPixelWrapper);
    return freeHeap() >= total + HEAP_RESERVE;
}

void Anim::begin()
{
    if (initialized) return;

    // A regular effect id may have no effect in this build, and the player skips what cannot play. The one
    // it falls back on must be there and need no LED map, or there would be nothing left to play.
    const EffectInfo* standIn = findEffect(NIGHT_ANIMATION_INDEX);
    if (standIn == nullptr || standIn->needsMap) {
        Serial.println(F("NIGHT_ANIMATION_INDEX must be an effect that needs no LED map"));
    }

    outBrightness = settings.brightness;
    if (!allocate(settings.leds, settings.neofeature)) {
        Serial.println(F("Not enough memory for the LED buffers"));
    }
    nextFrameMs = millis();
}

bool Anim::allocate(int leds, int type)
{
    // The strip driver goes first, while the largest free blocks are still there. NeoPixelWrapper checks the
    // pixel buffer before using it; the second (sending) buffer of the ESP32 RMT method is not visible from
    // outside, so room for both is required up front (+64: allocator headers and the small bus objects).
#if STRIP_BUFFERS > 1
    if (largestFreeBlock() < STRIP_BUFFERS * (size_t)leds * stripBytesPerLed(type) + 64) {
        release();
        return false;
    }
#endif
    strip = new (std::nothrow) NeoPixelWrapper();
    if (strip == nullptr || !strip->Begin(type, leds, LED_PIN)) {
        release();
        return false;
    }

    // positions of the LEDs; filled below, once everything is there
    geoPos = new (std::nothrow) LedPos[leds];
    if (geoPos == nullptr) {
        release();
        return false;
    }

    for (int s = 0; s < 2; s++) {
        EffectContext& ctx = slots[s].ctx;
        ctx.leds = new (std::nothrow) Color[leds];
        ctx.tmp = new (std::nothrow) Color[leds];
        ctx.seq = new (std::nothrow) int[leds]();
        if (ctx.leds == nullptr || ctx.tmp == nullptr || ctx.seq == nullptr) {
            release();
            return false;
        }
        ctx.ledsNum = leds;
        ctx.palette = PALETTES[0].palette;
        ctx.geo = &geo;
    }

    ledsNum = leds;
    stripType = type;
    loadGeometry();
    initialized = true;
    return true;
}

void Anim::loadGeometry()
{
    bool axisFitted = false;
    const char* error = ledmapLoadGeometry(geoPos, ledsNum, axisFitted);
    if (error != nullptr) {
        // "nomap" is the usual case and says nothing new; anything else is a map that is there and not used
        if (strcmp(error, "nomap") != 0) {
            Serial.printf(PSTR("LED map not used: %s\n"), error);
        }
        geoFillCone(geoPos, ledsNum);
    } else {
        Serial.printf(PSTR("LED map loaded: %d LEDs\n"), ledsNum);
    }
    geoFinish(geo, geoPos, ledsNum, error == nullptr, axisFitted);
}

void Anim::reloadGeometry()
{
    if (!initialized) return;
    // An effect that draws by the positions has made its own numbers of them in setUp() and must not go on
    // with other ones. One that is fading out goes at once; the current one is the caller's to replace.
    const EffectInfo* outgoing = slots[1 - cur].info;
    if (outgoing != nullptr && outgoing->needsMap) cutTransition();
    loadGeometry();
}

void Anim::cutTransition()
{
    dropEffect(slots[1 - cur]);
    transitioning = false;
}

void Anim::release()
{
    for (int s = 0; s < 2; s++) {
        dropEffect(slots[s]);
        EffectContext& ctx = slots[s].ctx;
        delete[] ctx.leds;
        delete[] ctx.tmp;
        delete[] ctx.seq;
        ctx.leds = nullptr;
        ctx.tmp = nullptr;
        ctx.seq = nullptr;
        ctx.ledsNum = 0;
        ctx.geo = nullptr;
    }
    transitioning = false;

    delete[] geoPos;
    geoPos = nullptr;
    geo = LedGeometry();

    // NeoPixelBus waits in its destructor until the last frame has been sent
    delete strip;
    strip = nullptr;

    ledsNum = 0;
    initialized = false;
}

void Anim::blank()
{
    if (strip == nullptr) return;
    for (int i = 0; i < ledsNum; i++) {
        strip->SetPixelColor(i, RgbColor(0));
    }
    strip->Show();
}

bool Anim::reconfigure(int leds, int type)
{
    if (initialized && leds == ledsNum && type == stripType) return true;

    // a shorter strip would leave the LEDs past its end lit with the last frame, a different color
    // order would show garbage there; the old driver turns the whole old strip off first
    blank();
    release();

    // The picture is a color per LED: it means nothing on a strip of another length, and its memory may be
    // what the new strip needs. No effect reads it any more, release() has dropped them.
    if (leds != pictureLeds) {
        delete[] picture;
        picture = nullptr;
        pictureLeds = 0;
    }

    if (!enoughHeapFor(leds, type)) {
        Serial.printf("Not enough memory for %d LEDs: free %u, largest block %u\n",
            leds, (unsigned)freeHeap(), (unsigned)largestFreeBlock());
        return false;
    }
    if (!allocate(leds, type)) {
        Serial.printf("Failed to allocate the buffers for %d LEDs\n", leds);
        return false;
    }
    nextFrameMs = millis();
    Serial.printf("Strip reconfigured: %d LEDs, type %d\n", leds, type);
    return true;
}

void Anim::setBrightness(int value)
{
    if (value < 0) value = 0;
    if (value > 255) value = 255;
    outBrightness = value;
}

void Anim::dropEffect(Slot& s)
{
    delete s.effect;
    s.effect = nullptr;
    s.info = nullptr;
}

void Anim::select(int effectId, int palInd)
{
    if (!initialized) return;
    const EffectInfo* info = findEffect(effectId);
    if (info == nullptr) info = findEffect(ANIMATION_OFF_INDEX);
    if (palInd < 0 || palInd >= PALETTE_COUNT) palInd = 0;

    // the outgoing slot may still hold an effect from an unfinished crossfade; it's dropped,
    // then the current effect becomes the outgoing one and the new effect takes the freed slot
    dropEffect(slots[1 - cur]);
    cur = 1 - cur;

    Slot& s = slots[cur];
    s.info = info;
    s.ctx.palette = PALETTES[palInd].palette;
    for (int i = 0; i < ledsNum; i++) {
        s.ctx.leds[i] = Color(0);
    }
    s.effect = info->create();
    s.effect->attach(s.ctx);
    s.effect->setUp();
    if (info->id == ANIMATION_SOLID_INDEX) {
        static_cast<EffectSolid*>(s.effect)->setParams(solid, false);
    } else if (info->id == ANIMATION_PAINT_INDEX) {
        static_cast<EffectPaint*>(s.effect)->setPicture(picture);
    }

    transitioning = (slots[1 - cur].effect != nullptr);
    transEndMs = millis() + TRANSITION_MS;

    if (info->id == ANIMATION_MAP_INDEX) {
        // Nothing fades into the mapping mode: run() stops drawing, so the outgoing effect would stay frozen on
        // the strip (and in memory) until the first frame command. It goes at once and the strip turns dark.
        cutTransition();
        blank();
    }

    if (effectId == ANIMATION_OFF_INDEX) {
        ledTurnOff();
    } else {
        ledTurnOn();
    }
    Serial.print('('); Serial.print(info->name); Serial.print(')');
}

void Anim::setPalette(int palInd)
{
    if (palInd < 0 || palInd >= PALETTE_COUNT) return;
    Slot& s = slots[cur];
    if (s.effect == nullptr) return;
    if (s.info->restartOnPaletteChange) {
        select(s.info->id, palInd);
    } else {
        s.ctx.palette = PALETTES[palInd].palette;
        s.effect->setPalette(s.ctx.palette);
    }
}

void Anim::run()
{
    if (!initialized || !timeReached(nextFrameMs)) {
        return;
    }
    nextFrameMs = millis() + FRAME_MS;

    // the pixels belong to directFrame(): a frame of the engine would wipe the pattern that is being filmed
    if (directMode()) return;

    Slot& c = slots[cur];
    Slot& o = slots[1 - cur];

    if (c.effect != nullptr) {
        c.effect->run();
    }

    // crossfade coefficient: 1 at the start of a transition, 0 at its end
    float mix = 0;
    if (transitioning) {
        mix = (float)(long)(transEndMs - millis()) / TRANSITION_MS;
        if (mix <= 0 || o.effect == nullptr) {
            transitioning = false;
            dropEffect(o);
            mix = 0;
        }
    }

    int brightness = outBrightness;
    if (mix > 0) {
        // the outgoing effect keeps animating while it fades out
        o.effect->run();
        for (int i = 0; i < ledsNum; i++) {
            Color col = c.ctx.leds[i].interpolate(o.ctx.leds[i], mix);
            strip->SetPixelColor(i, toStripColor(col, brightness));
        }
    } else {
        for (int i = 0; i < ledsNum; i++) {
            strip->SetPixelColor(i, toStripColor(c.ctx.leds[i], brightness));
        }
    }

    strip->Show();
}

bool Anim::directFrame(const uint8_t* mask, size_t maskLen, uint8_t level)
{
    // release() drops the effects, so a strip that is being reallocated (or failed to be) is not in the mode
    if (!initialized || strip == nullptr || !directMode()) return false;
    if (mask == nullptr || maskLen < mapMaskBytes(ledsNum)) return false;

    const RgbColor lit(level, level, level);
    const RgbColor dark(0);
    for (int i = 0; i < ledsNum; i++) {
        strip->SetPixelColor(i, mapMaskBit(mask, i) ? lit : dark);
    }
    // Not gated by CanShow(): it is false forever for a strip type without a driver. Show() itself waits for
    // the previous frame where the driver needs that, and nothing else draws while the mode is on.
    strip->Show();
    return true;
}

int Anim::directShowMs() const
{
#if defined(ESP32)
    // the RMT driver returns from Show() when the transmission has started and sends in the background
    return mapFrameMs(ledsNum, (int)stripBytesPerLed(stripType));
#else
    // the UART driver returns from Show() when the frame is out, all but the last bytes in its FIFO (320 us)
    return 1;
#endif
}

void Anim::setMagicParams(byte ind, byte position, byte color, bool isBoom)
{
    Slot& s = slots[cur];
    if (s.effect != nullptr && s.info->id == ANIMATION_MAGIC_INDEX) {
        static_cast<EffectMagic*>(s.effect)->setParams(ind, position, color, isBoom);
    }
}

void Anim::setSolidParams(const SolidParams& p)
{
    solid = p;
    Slot& s = slots[cur];
    if (s.effect != nullptr && s.info->id == ANIMATION_SOLID_INDEX) {
        static_cast<EffectSolid*>(s.effect)->setParams(solid, true);
    }
}

const char* Anim::paint(const uint8_t* msg, size_t len)
{
    if (!initialized) return "nostrip";
    if (!paintValid(msg, len, ledsNum)) return "format";
    if (picture == nullptr) {
        size_t need = (size_t)ledsNum * sizeof(Color);
        if (freeHeap() < need + HEAP_RESERVE) return "memory";
        picture = new (std::nothrow) Color[ledsNum]; // black
        if (picture == nullptr) return "memory";
        pictureLeds = ledsNum;
        for (Slot& s : slots) {
            if (s.effect != nullptr && s.info->id == ANIMATION_PAINT_INDEX) {
                static_cast<EffectPaint*>(s.effect)->setPicture(picture);
            }
        }
    }
    paintApply(msg, len, picture);
    return nullptr;
}

void Anim::paintClear()
{
    if (picture == nullptr) return;
    for (int i = 0; i < pictureLeds; i++) {
        picture[i] = Color(0);
    }
}
